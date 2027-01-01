package com.circaso.app

import com.circaso.infrastructure.api.DatabaseModuleSpec
import com.circaso.infrastructure.api.OpsJob
import com.circaso.infrastructure.api.ScheduledJob
import com.circaso.infrastructure.impl.config.EnvConfig
import com.circaso.infrastructure.impl.config.EnvSecrets
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.CustodyDirection
import com.circaso.integrations.api.CustodyNotifications
import com.circaso.integrations.api.CustodyTransaction
import com.circaso.integrations.api.CustodyTransactionState
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.SmsGateway
import com.circaso.integrations.impl.dev.FakeSms
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.api.OpsTopUp
import com.circaso.payments.api.PaymentOrdersAdmin
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.payments.api.TopUpOrdersAdmin
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import com.circaso.wallet.api.NetworkAdmin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.ktor.ext.getKoin
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName

/**
 * Selling through a payment partner, with the whole app booted for real as on a developer's machine (E3, decision
 * 2026-12-31): the `local` partner, the `log` custody and every module, their events and jobs in between. Only the
 * app's own routes are called, as `docs/mobile-integration.md` describes them.
 */
class PartnerCashOutWiringTest {
    private companion object {
        const val TOP_UP_ASK =
            """{"direction":"ON_RAMP","blockchain":"BASE-SEPOLIA","fiat":{"amount":"1000"},"acceptsPartner":true}"""
        val CAN_BUY = Regex("\"onRamp\":\\{\"open\":true,\"canBuy\":true,\"route\":\"PARTNER\"")
        val redis: GenericContainer<*> =
            GenericContainer(DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379).also { it.start() }

        init {
            koinApplication { modules(businessModules(EnvConfig(emptyMap()))) }
                .koin
                .getAll<DatabaseModuleSpec>()
                .forEach(TestPostgres::migrate)
        }
    }

    private val env =
        mapOf(
            "CIRCASO_ENV" to "local",
            "REDIS_URL" to "redis://${redis.host}:${redis.getMappedPort(6379)}",
            "INTEGRATIONS_SMS_PROVIDER" to "fake",
            "INTEGRATIONS_CUSTODY_LOG_PAYS" to "true",
            "RAMP_CREDENTIALS_MASTER_KEY" to "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
            "WARMUP_WORKERS" to "1",
            "WARMUP_ROUNDS" to "1",
        ) + TestPostgres.env().filterKeys { it.startsWith("DATABASE_") }

    private fun field(body: String, name: String): String =
        assertNotNull(Regex("\"$name\":\"([^\"]+)\"").find(body), "$name in $body").groupValues[1]

    private class Buyer(val token: String, val userId: String, val phone: String)

    /** A person signs up the way the app does: social sign-in, their phone verified by SMS, a device registered. */
    private suspend fun ApplicationTestBuilder.signUp(sms: FakeSms): Buyer {
        val deviceId = UUID.randomUUID().toString()
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val address = "198.51.100.${(1..254).random()}"
        val number = "+254712${(100000..999999).random()}"

        suspend fun call(
            path: String,
            body: String,
            token: String? = null,
        ) = client.post(path) {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-Client-Version", "android/1.0.0")
            header("CF-Connecting-IP", address)
            token?.let { header("Authorization", "Bearer $it") }
            setBody(body)
        }
        val nonce = field(call("/v1/auth/nonce", "{}").bodyAsText(), "nonce")
        val social =
            """{"provider":"google","idToken":"dev:${UUID.randomUUID()}:buyer@example.com:Buyer","nonce":"$nonce",""" +
                """"device":{"deviceId":"$deviceId","platform":"android","model":"Pixel","appVersion":"1.0.0"}}"""
        val onboarding = field(call("/v1/auth/social", social).bodyAsText(), "accessToken")
        val started = call("/v1/auth/phone/start", """{"phone":"$number"}""", onboarding).bodyAsText()
        val code = Regex("[0-9]{6}").find(sms.sent.last().text)!!.value
        val verify = """{"verificationId":"${field(started, "verificationId")}","code":"$code"}"""
        call("/v1/auth/phone/verify", verify, onboarding)
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
        val device =
            """{"deviceId":"$deviceId","publicKey":"$publicKey","keyAlgorithm":"ES256",""" +
                """"pushToken":"fcm:${UUID.randomUUID()}","model":"Pixel"}"""
        val registered = call("/v1/devices", device, onboarding).bodyAsText()
        return Buyer(field(registered, "accessToken"), field(registered, "userId"), number)
    }

    private fun HttpRequestBuilder.asBuyer(
        buyer: Buyer,
        body: String? = null,
        network: Network = Network.TESTNET,
    ) {
        header("Authorization", "Bearer ${buyer.token}")
        header("X-Client-Version", "android/1.0.0")
        header("X-Wallet-Network", network.name)
        body?.let {
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType(ContentType.Application.Json)
            setBody(it)
        }
    }

    private suspend fun ApplicationTestBuilder.read(buyer: Buyer, path: String): String =
        client.get(path) { asBuyer(buyer) }.bodyAsText()

    private suspend fun ApplicationTestBuilder.send(
        buyer: Buyer,
        path: String,
        body: String,
    ): String {
        val answer = client.post(path) { asBuyer(buyer, body) }
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        return answer.bodyAsText()
    }

    private suspend fun open(
        koin: Koin,
        state: String,
        allowed: Int,
    ) {
        val admin = koin.get<PaymentsAdmin>()
        val now = assertNotNull(admin.settings(Network.TESTNET).getOrNull())
        val update = OpsPaymentSettingsUpdate(Network.TESTNET, state, listOf("local"), now.version, allowed)
        assertIs<Resource.Success<*>>(admin.updateSettings(update, UUID.randomUUID()))
    }

    /** Sells for [shillings] as the app does, and waits for the order to reach one of [ends]. */
    private suspend fun ApplicationTestBuilder.sell(
        buyer: Buyer,
        shillings: Int,
        ends: Set<String>,
    ): String {
        val ask =
            """{"direction":"OFF_RAMP","blockchain":"BASE-SEPOLIA","fiat":{"amount":"$shillings"},""" +
                """"phone":"${buyer.phone}"}"""
        val quote = send(buyer, "/v1/ramp/quotes", ask)
        assertTrue("\"route\":\"PARTNER\"" in quote && "\"partnerName\":\"Test partner\"" in quote, quote)
        val order =
            send(
                buyer,
                "/v1/ramp/offramp/orders",
                """{"quoteId":"${field(quote, "quoteId")}","phone":"${buyer.phone}"}""",
            )
        assertEquals("AWAITING_TRANSFER", field(order, "state"))
        val orderId = field(order, "orderId")
        val deposit = Regex("\"deposit\":(\\{[^}]*})").find(order)!!.groupValues[1]

        val wrong = client.post("/v1/wallet/transfers") { pay(buyer, orderId, deposit, "1000000") }
        assertTrue("wallet.ramp_order_mismatch" in wrong.bodyAsText(), wrong.bodyAsText())
        val paid = client.post("/v1/wallet/transfers") { pay(buyer, orderId, deposit, field(deposit, "amountMinor")) }
        assertEquals(HttpStatusCode.OK, paid.status, paid.bodyAsText())
        var body = ""
        repeat(120) {
            body = read(buyer, "/v1/ramp/orders/$orderId")
            if (field(body, "state") in ends) return body
            delay(500)
        }
        return body
    }

    /** W4 naming the order, with the order's id as its key. */
    private fun HttpRequestBuilder.pay(
        buyer: Buyer,
        orderId: String,
        deposit: String,
        minor: String,
    ) {
        asBuyer(buyer)
        header("Idempotency-Key", if (minor == field(deposit, "amountMinor")) orderId else UUID.randomUUID().toString())
        contentType(ContentType.Application.Json)
        setBody(
            """{"blockchain":"BASE-SEPOLIA","to":{"address":"${field(deposit, "address")}"},""" +
                """"amount":{"asset":"USDC","amountMinor":"$minor"},"rampOrderId":"$orderId"}""",
        )
    }

    @Test
    fun `a person cashes out through the local partner, once paid and once with it running out first`() =
        testApplication {
            var started: Koin? = null
            application {
                circasoServe(AppConfig(), EnvConfig(env), EnvSecrets(env))
                started = getKoin()
            }
            client.get("/health/live")
            val koin = started!!
            val ramp = koin.get<RampAdmin>()
            val unverified = ramp.settings(Network.TESTNET).copy(kycRequired = false)
            assertIs<Resource.Success<*>>(ramp.updateSettings(unverified, UUID.randomUUID()))
            open(koin, "ON", allowed = 0)

            val buyer = signUp(koin.get<SmsGateway>() as FakeSms)
            client.post("/v1/wallet") { asBuyer(buyer, "{}") }
            assertTrue("\"status\":\"ACTIVE\"" in read(buyer, "/v1/wallet"))
            assertTrue("\"merchantOnline\":false" in read(buyer, "/v1/ramp"), "no orders are allowed yet")

            open(koin, "ON", allowed = 2)
            // Every server follows a change of the settings within ten seconds.
            var status = ""
            repeat(30) {
                if ("\"merchantOnline\":true" !in status) {
                    delay(500)
                    status = read(buyer, "/v1/ramp")
                }
            }
            assertTrue("\"route\":\"PARTNER\"" in status && "\"emailConfirmed\":true" in status, status)
            assertTrue("\"canSell\":false" in status, status)
            val version = field(read(buyer, "/v1/ramp/offramp/consent"), "version")
            send(buyer, "/v1/ramp/offramp/consent", """{"version":"$version"}""")
            assertTrue("\"canSell\":true" in read(buyer, "/v1/ramp"))

            val paid = sell(buyer, 1_000, setOf("COMPLETED", "REVIEW", "FAILED"))
            assertEquals("COMPLETED", field(paid, "state"), paid)
            assertTrue(field(paid, "receipt").startsWith("TEST"), paid)

            val late = sell(buyer, 1_003, setOf("COMPLETED", "REVIEW", "FAILED"))
            assertEquals("REVIEW" to "sent_after_expiry", field(late, "state") to field(late, "failureReason"))
            val list = read(buyer, "/v1/ramp/orders")
            assertEquals(2, Regex("\"orderId\"").findAll(list).count(), list)

            val staff = koin.get<PaymentOrdersAdmin>()
            val page = assertNotNull(staff.orders(Network.TESTNET, emptySet(), 10, null).getOrNull())
            assertEquals(1, page.ordersAtRisk, "the one a person must look at")
            open(koin, "OFF", allowed = 0)
            // Having agreed to cash out counts for nothing here.
            openTopUps(koin, "ON")
            agreeToTopUp(koin, buyer)
            openTopUps(koin, "OFF", allowed = 0)
        }

    private suspend fun openTopUps(koin: Koin, state: String, allowed: Int = 5) {
        val admin = koin.get<PaymentsAdmin>()
        val now = assertNotNull(admin.settings(Network.TESTNET).getOrNull())
        val update =
            OpsPaymentSettingsUpdate(
                network = Network.TESTNET,
                offRampState = "OFF",
                offRampPartners = listOf("local"),
                version = now.version,
                onRampState = state,
                onRampPartners = listOf("local"),
                onRampOrdersAllowed = allowed,
            )
        assertIs<Resource.Success<*>>(admin.updateSettings(update, UUID.randomUUID()))
    }

    /** A buyer with a wallet, once this server has followed the settings. */
    private suspend fun ApplicationTestBuilder.readyBuyer(koin: Koin): Buyer {
        val buyer = signUp(koin.get<SmsGateway>() as FakeSms)
        client.post("/v1/wallet") { asBuyer(buyer, "{}") }
        assertTrue("\"status\":\"ACTIVE\"" in read(buyer, "/v1/wallet"))
        var status = ""
        repeat(30) {
            if (!CAN_BUY.containsMatchIn(status)) {
                delay(500)
                status = read(buyer, "/v1/ramp")
            }
        }
        assertTrue(CAN_BUY.containsMatchIn(status), status)
        return buyer
    }

    /** A request with [key] as its Idempotency-Key; a new one by itself. */
    private suspend fun ApplicationTestBuilder.tap(
        buyer: Buyer,
        path: String,
        body: String? = null,
        key: String = UUID.randomUUID().toString(),
    ): Pair<HttpStatusCode, String> {
        val answer =
            client.post(path) {
                asBuyer(buyer)
                header("Idempotency-Key", key)
                body?.let {
                    contentType(ContentType.Application.Json)
                    setBody(it)
                }
            }
        return answer.status to answer.bodyAsText()
    }

    private suspend fun ApplicationTestBuilder.topUpPrice(buyer: Buyer): String {
        return """{"quoteId":"${field(send(buyer, "/v1/ramp/quotes", TOP_UP_ASK), "quoteId")}"}"""
    }

    /**
     * The gateway forgets an Idempotency-Key after a 500, so the repeat runs the whole request again: our own record
     * of what was sent, and nothing else, keeps the person from being asked for the money twice.
     */
    @Test
    fun `a top-up's request that ended in a 500 is never sent again, with the same key or a new one`() =
        testApplication {
            TestPostgres.truncate("payments")
            val falling = FallingServer()
            var started: Koin? = null
            application {
                falling.install(this)
                circasoServe(AppConfig(), EnvConfig(env), EnvSecrets(env))
                started = getKoin()
            }
            client.get("/health/live")
            val koin = started!!
            val ramp = koin.get<RampAdmin>()
            val unverified = ramp.settings(Network.TESTNET).copy(kycRequired = false)
            assertIs<Resource.Success<*>>(ramp.updateSettings(unverified, UUID.randomUUID()))
            openTopUps(koin, "ON")

            val buyer = readyBuyer(koin)
            val price = topUpPrice(buyer)
            val order = send(buyer, "/v1/ramp/onramp/orders", price)
            val path = "/v1/ramp/orders/${field(order, "orderId")}"
            assertEquals("AWAITING_PAYMENT", field(order, "state"))
            assertTrue("\"sendPrompt\":true" in order, order)

            falling.fallsAfter += "prompt"
            val promptKey = UUID.randomUUID().toString()
            assertEquals(HttpStatusCode.InternalServerError, tap(buyer, "$path/prompt", key = promptKey).first)
            for (key in listOf(promptKey, UUID.randomUUID().toString())) {
                val (status, body) = tap(buyer, "$path/prompt", key = key)
                assertEquals(HttpStatusCode.Conflict, status, body)
                assertTrue("ramp.prompt_not_available" in body, body)
            }
            val waiting = read(buyer, path)
            assertTrue("\"sendPrompt\":false" in waiting && "\"sendAgain\":false" in waiting, waiting)
            assertEquals(1, falling.posts.count { it == "prompt" })

            var now = waiting
            repeat(80) {
                if ("\"confirm\":true" !in now) {
                    delay(500)
                    now = read(buyer, path)
                }
            }
            falling.fallsAfter += "confirm"
            val confirmKey = UUID.randomUUID().toString()
            assertEquals(HttpStatusCode.InternalServerError, tap(buyer, "$path/confirm", key = confirmKey).first)
            for (key in listOf(confirmKey, UUID.randomUUID().toString())) {
                val (status, body) = tap(buyer, "$path/confirm", key = key)
                assertEquals(HttpStatusCode.OK, status, body)
                assertEquals("CHECKING", field(body, "state"))
            }
            assertEquals(1, falling.posts.count { it == "confirm" })

            val other = readyBuyer(koin)
            val otherPrice = topUpPrice(other)
            falling.fallsAfter += "create"
            val createKey = UUID.randomUUID().toString()
            val fallen = tap(other, "/v1/ramp/onramp/orders", otherPrice, createKey)
            assertEquals(HttpStatusCode.InternalServerError, fallen.first, fallen.second)
            val again =
                listOf(createKey, UUID.randomUUID().toString()).map { key ->
                    val (status, body) = tap(other, "/v1/ramp/onramp/orders", otherPrice, key)
                    assertEquals(HttpStatusCode.OK, status, body)
                    assertEquals("CREATING" to "UNKNOWN", field(body, "state") to field(body, "charge"))
                    field(body, "orderId")
                }
            assertEquals(1, again.toSet().size, "the same order for the same price")
            assertEquals(again.first(), field(read(other, "/v1/ramp"), "openOrderId"))
            assertEquals(listOf("create", "prompt", "confirm", "create"), falling.posts.toList())
            openTopUps(koin, "OFF")
        }

    /** Off and empty on both networks: what a deploy leaves, and what this test leaves behind. */
    private suspend fun assertSwitchedOff(koin: Koin) {
        for (network in Network.entries) {
            val settings = assertNotNull(koin.get<PaymentsAdmin>().settings(network).getOrNull())
            assertEquals("OFF" to "OFF", settings.offRampState to settings.onRampState, "$network")
            assertEquals(0 to 0, settings.ordersAllowed to settings.onRampOrdersAllowed, "$network")
        }
    }

    /**
     * R11 with the local partner, which checks nobody: until the person agrees there is no price, whatever they agreed
     * to for cashing out, and staff see where they stand.
     */
    private suspend fun ApplicationTestBuilder.agreeToTopUp(koin: Koin, buyer: Buyer) {
        val (refused, why) = tap(buyer, "/v1/ramp/quotes", TOP_UP_ASK)
        assertEquals(HttpStatusCode.Forbidden, refused, why)
        assertTrue("ramp.partner_kyc_required" in why, why)

        val shown = read(buyer, "/v1/ramp/partner-kyc")
        assertEquals("CONSENT", field(shown, "state"), shown)
        val agreed = send(buyer, "/v1/ramp/partner-kyc/consent", """{"version":"${field(shown, "version")}"}""")
        assertEquals("NOT_NEEDED", field(agreed, "state"), agreed)
        val buyerId = UserId(UUID.fromString(buyer.userId))
        val standing = koin.get<PaymentsAdmin>().partnerKyc(buyerId, Network.TESTNET).getOrNull()?.single()
        assertEquals("local" to "NOT_NEEDED", standing?.let { it.partner to it.state })
    }

    /** What the wallet hears from its custody when the partner's USDC lands; the local partner sends none. */
    private suspend fun usdcLands(koin: Koin, order: OpsTopUp) {
        val (walletId, circleUserId) =
            TestPostgres.superuser { connection ->
                connection
                    .prepareStatement(
                        "SELECT w.circle_wallet_id, c.circle_user_id::text FROM wallet.wallets w " +
                            "JOIN wallet.circle_users c ON c.user_id = w.user_id AND c.network = w.network " +
                            "WHERE w.user_id = ?::uuid AND w.blockchain = ?",
                    ).use { statement ->
                        statement.setString(1, order.userId.value.toString())
                        statement.setString(2, order.blockchain)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next(), "the buyer has a wallet")
                            rows.getString(1) to rows.getString(2)
                        }
                    }
            }
        val landed =
            CustodyTransaction(
                circleTxId = "payout-${order.orderId}",
                circleUserId = circleUserId,
                walletId = walletId,
                blockchain = order.blockchain,
                direction = CustodyDirection.IN,
                state = CustodyTransactionState.CONFIRMED,
                amount = order.receive,
                sourceAddress = "0x${"1".repeat(40)}",
                destinationAddress = order.walletAddress,
                refId = "",
                txHash = assertNotNull(order.payoutTxHash),
                failureReason = "",
                updatedAt = Instant.now(),
            )
        assertIs<Resource.Success<*>>(koin.get<CustodyNotifications>().onTransaction(landed))
    }

    /** What staff see of the order once [isThere], by the jobs alone; as it was last seen when that never comes. */
    private suspend fun seenByStaff(
        koin: Koin,
        orderId: String,
        isThere: (OpsTopUp) -> Boolean,
    ): OpsTopUp {
        val staff = koin.get<TopUpOrdersAdmin>()

        suspend fun now() = assertNotNull(staff.order(UUID.fromString(orderId)).getOrNull()).order
        var order = now()
        repeat(120) {
            if (isThere(order)) return order
            delay(500)
            order = now()
        }
        return order
    }

    private suspend fun ApplicationTestBuilder.topUp(koin: Koin, buyer: Buyer) {
        val order = send(buyer, "/v1/ramp/onramp/orders", topUpPrice(buyer))
        val orderId = field(order, "orderId")
        val path = "/v1/ramp/orders/$orderId"
        assertEquals("AWAITING_PAYMENT" to "UNKNOWN", field(order, "state") to field(order, "charge"), order)

        val (prompted, answer) = tap(buyer, "$path/prompt")
        assertEquals(HttpStatusCode.OK, prompted, answer)
        var waiting = read(buyer, path)
        repeat(80) {
            if ("\"confirm\":true" !in waiting) {
                delay(500)
                waiting = read(buyer, path)
            }
        }
        val (confirmed, said) = tap(buyer, "$path/confirm")
        assertEquals(HttpStatusCode.OK, confirmed, said)
        // Saying so proves nothing: only the partner's word makes it paid.
        assertEquals("CHECKING" to "UNKNOWN", field(said, "state") to field(said, "charge"), said)

        // The partner sends the USDC ten seconds after it has the shillings, so its job has to run oftener than it does.
        val staff = koin.get<TopUpOrdersAdmin>()
        val sweep = koin.getAll<ScheduledJob>().single { it.name == "payments.top-ups" }
        var look = ""
        repeat(20) {
            if (look != "PAID") {
                delay(1_000)
                assertIs<Resource.Success<*>>(staff.checkNow(UUID.fromString(orderId)))
                sweep.job()
                look = assertNotNull(staff.order(UUID.fromString(orderId)).getOrNull()).order.state
            }
        }
        assertEquals("PAID", look)
        val sent = seenByStaff(koin, orderId) { it.state != "PAID" }
        assertEquals("COMPLETED", sent.state)
        assertEquals(null, sent.walletTransferId, "only the partner's word so far")
        usdcLands(koin, sent)
        val seen = seenByStaff(koin, orderId) { it.walletTransferId != null }
        assertEquals("COMPLETED" to null, seen.state to seen.failureReason)
        val deposit = assertNotNull(seen.walletTransferId, "the USDC was found in the wallet").toString()
        assertTrue(deposit in read(buyer, "/v1/wallet/transactions"), "the very payment the person sees")

        val done = read(buyer, path)
        assertEquals("COMPLETED" to "CHARGED", field(done, "state") to field(done, "charge"), done)
        assertEquals(sent.payoutTxHash, field(done, "txHash"))
        val calls = assertNotNull(staff.order(UUID.fromString(orderId)).getOrNull()).calls
        assertEquals(
            listOf("CONFIRM_TOP_UP", "CREATE_TOP_UP", "PROMPT_TOP_UP"),
            calls.map { it.kind }.sorted(),
            "each asked once",
        )
    }

    /** The whole release in one go, as the app drives it: nothing until staff open it, then both ways, then off. */
    @Test
    fun `a person tops up and cashes out through the local partner once staff open each way`() =
        testApplication {
            TestPostgres.truncate("payments")
            var started: Koin? = null
            application {
                circasoServe(AppConfig(), EnvConfig(env), EnvSecrets(env))
                started = getKoin()
            }
            client.get("/health/live")
            val koin = started!!
            assertSwitchedOff(koin)
            val ramp = koin.get<RampAdmin>()
            val unverified = ramp.settings(Network.TESTNET).copy(kycRequired = false)
            assertIs<Resource.Success<*>>(ramp.updateSettings(unverified, UUID.randomUUID()))

            openTopUps(koin, "ON")
            val buyer = readyBuyer(koin)
            agreeToTopUp(koin, buyer)
            topUp(koin, buyer)
            val after = assertNotNull(koin.get<PaymentsAdmin>().settings(Network.TESTNET).getOrNull())
            assertEquals(4, after.onRampOrdersAllowed, "one of the five staff allowed is used")
            openTopUps(koin, "OFF", allowed = 0)

            open(koin, "ON", allowed = 1)
            var status = ""
            repeat(30) {
                if ("\"merchantOnline\":true" !in status) {
                    delay(500)
                    status = read(buyer, "/v1/ramp")
                }
            }
            // Agreeing to top up said nothing about cashing out.
            assertTrue("\"canSell\":false" in status, status)
            val version = field(read(buyer, "/v1/ramp/offramp/consent"), "version")
            send(buyer, "/v1/ramp/offramp/consent", """{"version":"$version"}""")
            val sold = sell(buyer, 1_000, setOf("COMPLETED", "REVIEW", "FAILED"))
            assertEquals("COMPLETED", field(sold, "state"), sold)
            open(koin, "OFF", allowed = 0)
            assertSwitchedOff(koin)
        }

    /** What a deploy leaves: no staff member has touched payments, and Fonbnk's keys are already on the server. */
    private suspend fun assertOff(koin: Koin) {
        val admin = koin.get<PaymentsAdmin>()
        for (network in Network.entries) {
            val settings = assertNotNull(admin.settings(network).getOrNull())
            assertEquals("OFF", settings.offRampState, "$network")
            assertEquals(emptyList(), settings.offRampPartners, "$network")
            assertEquals(0, settings.ordersAllowed, "$network")
            assertEquals("OFF", settings.onRampState, "$network")
            assertEquals(emptyList(), settings.onRampPartners, "$network")
            assertEquals(0, settings.onRampOrdersAllowed, "$network")
            assertEquals(emptyList(), admin.previewAccess(network).getOrNull(), "$network")
        }
        val mainnet = assertNotNull(admin.settings(Network.MAINNET).getOrNull())
        assertTrue(mainnet.offered.single { it.name == "fonbnk" }.isAvailable, "the keys are there: only the switch is")
    }

    @Test
    fun `a server just deployed offers no partner, asks Fonbnk nothing, and sells to merchants as before`() =
        testApplication {
            TestPostgres.truncate("payments")
            val fonbnk = RecordedFonbnk()
            val deployed = env + fonbnk.keys
            var started: Koin? = null
            application {
                fonbnk.install(this)
                circasoServe(AppConfig(), EnvConfig(deployed), EnvSecrets(deployed))
                started = getKoin()
            }
            client.get("/health/live")
            val koin = started!!
            assertOff(koin)
            val ramp = koin.get<RampAdmin>()
            val seller = signUp(koin.get<SmsGateway>() as FakeSms)
            client.post("/v1/wallet") { asBuyer(seller, "{}") }
            assertTrue("\"status\":\"ACTIVE\"" in read(seller, "/v1/wallet"))
            val sellerId = UserId(UUID.fromString(seller.userId))
            koin.get<NetworkAdmin>().setAccess(sellerId, Network.MAINNET, true, UUID.randomUUID(), "test")
            openMainnet(koin, "PREVIEW")
            for (network in Network.entries) {
                val before = ramp.settings(network)
                // The mainnet never sells without an identity check, so there the merchants' route stops at that.
                val selling = before.copy(offRampState = "ON", kycRequired = network == Network.MAINNET)
                assertIs<Resource.Success<*>>(ramp.updateSettings(selling, UUID.randomUUID()))

                assertMerchantsOnly(seller, network)

                val now = ramp.settings(network)
                val back = before.copy(version = now.version)
                assertIs<Resource.Success<*>>(ramp.updateSettings(back, UUID.randomUUID()))
            }

            openMainnet(koin, "OFF")
            val jobs = koin.getAll<ScheduledJob>().filter { it.name.startsWith("payments.") }
            assertEquals(5, jobs.size, "${jobs.map { it.name }}")
            jobs.forEach { it.job() }
            assertEquals(emptyList(), fonbnk.calls.toList())

            // The recorder does see what the adapter sends, so the empty list above means something.
            koin.get<PaymentPartners>().named("fonbnk")!!.payoutRoutes(Network.MAINNET)
            assertTrue(fonbnk.calls.isNotEmpty())
        }

    /** Whether wallets may use the mainnet, where Fonbnk works. A developer's machine starts without it. */
    private suspend fun openMainnet(koin: Koin, state: String) {
        val admin = koin.get<NetworkAdmin>()
        val now = admin.settings().first { it.network == Network.MAINNET }
        assertIs<Resource.Success<*>>(admin.updateSettings(now.copy(state = state, appId = "test"), UUID.randomUUID()))
    }

    /** R1, R2 and R10 for a person on a server where nobody is on a partner's route. */
    private suspend fun ApplicationTestBuilder.assertMerchantsOnly(seller: Buyer, network: Network) {
        val status = client.get("/v1/ramp") { asBuyer(seller, network = network) }.bodyAsText()
        assertTrue("\"offRamp\":{\"open\":true" in status, status)
        assertTrue("\"route\":\"MERCHANT\"" in status && "\"partner\":null" in status, status)

        val chain = if (network == Network.MAINNET) "BASE" else "BASE-SEPOLIA"
        val ask =
            """{"direction":"OFF_RAMP","blockchain":"$chain","fiat":{"amount":"1000"},"phone":"${seller.phone}"}"""
        val quote = client.post("/v1/ramp/quotes") { asBuyer(seller, ask, network) }.bodyAsText()
        if (network == Network.MAINNET) {
            assertTrue("ramp.kyc_required" in quote, quote)
        } else {
            assertTrue("\"route\":\"MERCHANT\",\"partnerName\":null,\"partnerFees\":[]" in quote, quote)
            val order = """{"quoteId":"${field(quote, "quoteId")}","phone":"${seller.phone}"}"""
            val sold = client.post("/v1/ramp/offramp/orders") { asBuyer(seller, order, network) }.bodyAsText()
            assertTrue("ramp.no_merchant_available" in sold, "the merchants' own answer, none being online: $sold")
        }

        val wording = client.get("/v1/ramp/offramp/consent") { asBuyer(seller, network = network) }.bodyAsText()
        assertTrue("ramp.offramp_unavailable" in wording, wording)
        val agreed =
            client.post("/v1/ramp/offramp/consent") {
                asBuyer(seller, """{"version":"fonbnk-2026-12-31"}""", network)
            }
        assertTrue("ramp.offramp_unavailable" in agreed.bodyAsText(), agreed.bodyAsText())
        val check = client.get("/v1/ramp/partner-kyc") { asBuyer(seller, network = network) }.bodyAsText()
        assertTrue("\"state\":\"OFF\"" in check, check)
        val page = client.get("/v1/ramp/partner-kyc/page") { asBuyer(seller, network = network) }.bodyAsText()
        assertTrue("ramp.partner_kyc_closed" in page, page)
    }

    @Test
    fun `the staff process of a server just deployed asks Fonbnk nothing either`() =
        testApplication {
            TestPostgres.truncate("payments")
            val fonbnk = RecordedFonbnk()
            val deployed = env + fonbnk.keys
            var started: Koin? = null
            application {
                fonbnk.install(this)
                circasoOpsServe(EnvConfig(deployed), EnvSecrets(deployed))
                started = getKoin()
            }
            client.get("/health/live")
            val koin = started!!
            assertOff(koin)
            assertTrue(koin.getAll<OpsJob>().none { it.name.startsWith("payments.") })
            assertEquals(emptyList(), fonbnk.calls.toList())
        }
}
