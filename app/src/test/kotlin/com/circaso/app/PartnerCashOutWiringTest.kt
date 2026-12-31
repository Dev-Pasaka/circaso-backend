package com.circaso.app

import com.circaso.infrastructure.api.DatabaseModuleSpec
import com.circaso.infrastructure.impl.config.EnvConfig
import com.circaso.infrastructure.impl.config.EnvSecrets
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.SmsGateway
import com.circaso.integrations.impl.dev.FakeSms
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.api.PaymentOrdersAdmin
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull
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
import kotlinx.coroutines.delay
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.ktor.ext.getKoin
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Selling through a payment partner, with the whole app booted for real as on a developer's machine (E3, decision
 * 2026-12-31): the `local` partner, the `log` custody and every module, their events and jobs in between. Only the
 * app's own routes are called, as `docs/mobile-integration.md` describes them.
 */
class PartnerCashOutWiringTest {
    private companion object {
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

    private fun HttpRequestBuilder.asBuyer(buyer: Buyer, body: String? = null) {
        header("Authorization", "Bearer ${buyer.token}")
        header("X-Client-Version", "android/1.0.0")
        header("X-Wallet-Network", "TESTNET")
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
        }
}
