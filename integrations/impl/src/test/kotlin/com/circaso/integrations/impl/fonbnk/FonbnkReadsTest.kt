package com.circaso.integrations.impl.fonbnk

import com.circaso.infrastructure.api.CircuitOpenException
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerCoinFee
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.integrations.impl.text
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.ConnectException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FonbnkReadsTest {
    private val main = Network.MAINNET
    private val samples = FonbnkSamples

    private fun answering(body: String, status: Int = 200) = samples.partner { json(body, status) }

    private fun <T> Resource<T>.value(): T = assertIs<Resource.Success<T>>(this).data

    /** The failure, which must never come with a cause: causes are logged. */
    private fun Resource<*>.failure(): IntegrationError {
        val error = assertIs<Resource.Error>(this)
        assertNull(error.cause, "a failure must not carry the exception behind it")
        return assertIs<IntegrationError>(error.error)
    }

    private fun Resource<*>.reason(): PartnerRefusal = assertIs<IntegrationError.PartnerRefused>(failure()).reason

    private fun Resource<*>.unavailable() = assertIs<IntegrationError.Unavailable>(failure())

    // ---- Availability ----------------------------------------------------------------------------------------------

    @Test
    fun `without keys, and on the test network, nothing is sent and nothing is offered`() =
        runTest {
            val clients = FakeHttpClients { json("[]") }
            for ((partner, network) in listOf(
                FonbnkPartner(null) to main,
                samples.partner(clients) to Network.TESTNET,
            )) {
                assertFalse(partner.isAvailable(network))
                assertIs<IntegrationError.NotConfigured>(partner.payoutRoutes(network).failure())
                assertIs<IntegrationError.NotConfigured>(partner.limits(network, samples.route).failure())
                assertIs<IntegrationError.NotConfigured>(partner.quote(network, samples.receive500).failure())
                assertIs<IntegrationError.NotConfigured>(partner.order(network, "o").failure())
                assertIs<IntegrationError.NotConfigured>(partner.orderByReference(network, "r").failure())
            }
            assertTrue(samples.partner(clients).isAvailable(main))
            assertTrue(clients.requests.isEmpty())
        }

    // ---- Routes ----------------------------------------------------------------------------------------------------

    @Test
    fun `the M-Pesa route is offered with Fonbnk's own contract for the coin`() =
        runTest {
            val expected = listOf(samples.route)
            assertEquals(expected, answering(samples.currencies()).payoutRoutes(main).value())
            val plain = samples.currencies(carriers = """["ke_airtel","ke_safaricom"]""")
            assertEquals(expected, answering(plain).payoutRoutes(main).value(), "carriers as plain codes")
        }

    @Test
    fun `a route with anything missing or in a shape we don't know isn't offered`() =
        runTest {
            val closed =
                listOf(
                    samples.currencies(deposit = false),
                    samples.currencies(payout = false),
                    samples.currencies(contract = "null"),
                    samples.currencies(contract = "\"\""),
                    samples.currencies(carriers = """["ke_airtel"]"""),
                    samples.currencies(carriers = "[]"),
                    samples.currencies(carriers = "null"),
                    samples.currencies(carriers = """{"ke_safaricom":{"name":"Safaricom"}}"""),
                    samples.currencies(carriers = """[["ke_safaricom"]]"""),
                    samples.currencies(carriers = """[{"label":"ke_safaricom"}]"""),
                    samples.currencies().replace("\"countryIsoCode\":\"KE\"", "\"countryIsoCode\":\"XX\""),
                    "[]",
                )
            for (body in closed) assertEquals(emptyList(), answering(body).payoutRoutes(main).value(), body)
        }

    @Test
    fun `a currencies answer that isn't the documented list is unavailable, not empty`() =
        runTest {
            for (body in listOf("{}", "", "<html>", "[1]")) {
                assertFalse(answering(body).payoutRoutes(main).unavailable().isTransient, body)
            }
        }

    // ---- Limits ----------------------------------------------------------------------------------------------------

    @Test
    fun `limits are asked for the route and read digit for digit`() =
        runTest {
            val clients = FakeHttpClients { json(samples.limits()) }
            val limits = samples.partner(clients).limits(main, samples.route).value()

            assertEquals(Money(850_000, Asset.USDC), limits.payMin)
            assertEquals(Money(480_123_456, Asset.USDC), limits.payMax)
            assertEquals(FiatAmount(10_900, "KES"), limits.receiveMin)
            assertEquals(FiatAmount(6_177_200, "KES"), limits.receiveMax)
            assertEquals(FiatAmount(100, "KES"), limits.receiveStep)
            val query = clients.last.url.parameters
            assertEquals("/api/v2/order-limits", clients.last.url.encodedPath)
            assertEquals("BASE_USDC", query["depositCurrencyCode"])
            assertEquals("mobile_money", query["payoutPaymentChannel"])
            assertEquals("ke_safaricom", query["payoutCarrierCode"])
            assertEquals("KE", query["payoutCountryIsoCode"])
            assertNull(query["depositCountryIsoCode"], "a country goes with ordinary money only")
        }

    @Test
    fun `shilling bounds round inwards, and the step follows what Fonbnk says about decimals`() =
        runTest {
            suspend fun of(payout: String) =
                answering(samples.limits(payout = payout)).limits(main, samples.route).value()

            val rounded = of("""{"min":109.001,"max":500.999,"step":0,"supportsDecimals":true}""")
            assertEquals(10_901, rounded.receiveMin.amountMinor)
            assertEquals(50_099, rounded.receiveMax.amountMinor)
            assertNull(rounded.receiveStep)
            val whole = of("""{"min":109,"max":500,"step":0,"supportsDecimals":false}""")
            assertEquals(FiatAmount(100, "KES"), whole.receiveStep)
            val tens = of("""{"min":100,"max":500,"step":10,"supportsDecimals":false}""")
            assertEquals(FiatAmount(1_000, "KES"), tens.receiveStep)
        }

    @Test
    fun `USDC bounds with more than six decimals round inwards, and exact ones stay as they are`() =
        runTest {
            suspend fun of(deposit: String) =
                answering(samples.limits(deposit = deposit)).limits(main, samples.route).value()

            val rounded = of("""{"min":0.8412340001,"max":480.1234569999}""")
            assertEquals(Money(841_235, Asset.USDC), rounded.payMin, "up")
            assertEquals(Money(480_123_456, Asset.USDC), rounded.payMax, "down")
            val exact = of("""{"min":0.841234,"max":480.123456000}""")
            assertEquals(Money(841_234, Asset.USDC), exact.payMin)
            assertEquals(Money(480_123_456, Asset.USDC), exact.payMax)
            val one = of("""{"min":0.9999991,"max":1.0000009}""")
            assertEquals(one.payMin, one.payMax, "a single amount is still a range")
        }

    @Test
    fun `limits that no amount fits, once rounded or as sent, close the route`() =
        runTest {
            val bodies =
                listOf(
                    samples.limits(deposit = """{"min":1.0000001,"max":1.0000009}"""),
                    samples.limits(deposit = """{"min":0,"max":0.0000009}"""),
                    samples.limits(deposit = """{"min":10,"max":1}"""),
                    samples.limits(payout = """{"min":100.001,"max":100.009}"""),
                )
            for (body in bodies) {
                val reason = answering(body).limits(main, samples.route).reason()
                assertEquals(PartnerRefusal.ROUTE_UNAVAILABLE, reason, body)
            }
        }

    @Test
    fun `an unsupported route is a refusal whatever its figures say`() =
        runTest {
            val template = """{"deposit":{"min":0,"max":0},"payout":{"min":0,"max":0},"supported":false%s}"""
            val reasons =
                mapOf(
                    "" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    ""","unsupportedReason":{"errorCode":"ROUTE_NOT_AVAILABLE"}""" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    ""","unsupportedReason":{"errorCode":"SOMETHING_NEW"}""" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    ""","unsupportedReason":{"errorCode":"QUOTE_REQUIRED"}""" to PartnerRefusal.ROUTE_CLOSED_TO_US,
                )
            for ((reason, expected) in reasons) {
                assertEquals(expected, answering(template.format(reason)).limits(main, samples.route).reason())
            }
        }

    @Test
    fun `limits that can't be trusted are unavailable`() =
        runTest {
            val bodies =
                listOf(
                    """{"supported":true}""",
                    samples.limits(deposit = """{"min":-1,"max":10}"""),
                    samples.limits(deposit = """{"min":0,"max":0}"""),
                    samples.limits(payout = """{"min":100}"""),
                    samples.limits(payout = """{"min":100,"max":1e999999999}"""),
                    samples.limits(payout = """{"min":100,"max":500,"step":0.001}"""),
                )
            for (body in bodies) answering(body).limits(main, samples.route).unavailable()
        }

    // ---- Quotes ----------------------------------------------------------------------------------------------------

    @Test
    fun `a quote carries one amount, on the side the person typed, as an exact JSON number`() =
        runTest {
            val clients = FakeHttpClients { json(samples.quote()) }
            val partner = samples.partner(clients)
            val payout = """"paymentChannel":"mobile_money","currencyType":"fiat","currencyCode":"KES","""
            val place = """"countryIsoCode":"KE","carrierCode":"ke_safaricom""""
            val deposit = """"paymentChannel":"crypto","currencyType":"crypto","currencyCode":"BASE_USDC""""

            partner.quote(main, samples.receive500)
            assertEquals("""{"deposit":{$deposit},"payout":{$payout$place,"amount":500}}""", clients.last.text())
            partner.quote(main, PayoutAsk(samples.route, PayoutAmount.Pay(Money(12_345_678_901_234_567, Asset.USDC))))
            assertEquals(
                """{"deposit":{$deposit,"amount":12345678901.234567},"payout":{$payout$place}}""",
                clients.last.text(),
            )
            partner.quote(main, PayoutAsk(samples.route, PayoutAmount.Receive(FiatAmount(150_050, "KES"))))
            assertTrue(""""amount":1500.5}""" in clients.last.text())
        }

    @Test
    fun `a quote is read exactly, its shillings rounded down to the cent`() =
        runTest {
            val quote = answering(samples.quote(receive = "499.999")).quote(main, samples.receive500).value()

            assertEquals("quote-1", quote.partnerQuoteId)
            assertEquals(Instant.parse("2025-12-31T05:50:00Z"), quote.expiresAt)
            assertEquals(Money(4_012_345, Asset.USDC), quote.pay)
            assertEquals(FiatAmount(49_999, "KES"), quote.receive)
            assertEquals(listOf(PartnerFee("service_fee", FiatAmount(1_251, "KES"))), quote.fees)
            assertEquals(listOf(PartnerCoinFee("gas", Money(10_000, Asset.USDC))), quote.coinFees)
            assertEquals(setOf(PartnerNeed.PAYEE_PHONE), quote.needs)
        }

    @Test
    fun `fees are listed in the money they are taken in, rounded up, and change neither amount`() =
        runTest {
            val coinFees = """[{"id":"gas","amount":0.0100001},{"id":"provider_fee","amount":"0.25"}]"""
            val quote = answering(samples.quote(coinFees = coinFees)).quote(main, samples.receive500).value()

            val expected =
                listOf(
                    PartnerCoinFee("gas", Money(10_001, Asset.USDC)),
                    PartnerCoinFee("provider_fee", Money(250_000, Asset.USDC)),
                )
            assertEquals(expected, quote.coinFees)
            assertEquals(listOf("service_fee"), quote.fees.map { it.label }, "a coin's fee is not among the shillings'")
            assertEquals(Money(4_012_345, Asset.USDC), quote.pay, "the fees are inside it already")
            assertEquals(FiatAmount.ofWholeUnits(500, "KES"), quote.receive)
        }

    @Test
    fun `a quote with a fee that can't be read is no price at all, on either side`() =
        runTest {
            val gas = """{"id":"gas","amount":0.01}"""
            val unreadable =
                listOf(
                    """[$gas,{"id":"x","amount":"lots"}]""",
                    """[$gas,{"id":"x"}]""",
                    """[$gas,{"id":"x","amount":-7.77}]""",
                    """[$gas,{"amount":7.77}]""",
                    """[$gas,{"id":"x","amount":{"value":7.77}}]""",
                    """{"gas":7.77}""",
                )
            for (fees in unreadable) {
                val logs =
                    samples.logsOf {
                        answering(samples.quote(coinFees = fees)).quote(main, samples.receive500).unavailable()
                        answering(samples.quote(fees = fees)).quote(main, samples.receive500).unavailable()
                    }
                assertEquals(2, Regex("a fee that can't be read").findAll(logs).count(), logs)
                assertFalse("7.77" in logs || "lots" in logs, logs)
            }
        }

    @Test
    fun `a quote without fees has none, and nothing to warn about`() =
        runTest {
            val logs =
                samples.logsOf {
                    for (none in listOf("[]", "null")) {
                        val body = samples.quote(coinFees = none, fees = none)
                        val quote = answering(body).quote(main, samples.receive500).value()
                        assertTrue(quote.coinFees.isEmpty() && quote.fees.isEmpty())
                    }
                }
            assertFalse("fee" in logs, logs)
        }

    @Test
    fun `the refund address is a need when the quote names it, and an optional field we don't know is no obstacle`() =
        runTest {
            val fields =
                """[{"key":"phoneNumber"},{"key":"blockchainWalletAddress","required":false},""" +
                    """{"key":"nickname","required":false}]"""
            val quote = answering(samples.quote(fields = fields)).quote(main, samples.receive500).value()
            assertEquals(setOf(PartnerNeed.PAYEE_PHONE, PartnerNeed.REFUND_ADDRESS), quote.needs)
            for (name in listOf("id", "name")) {
                val renamed = samples.quote(fields = """[{"$name":"phoneNumber"}]""")
                assertEquals(
                    setOf(PartnerNeed.PAYEE_PHONE),
                    answering(renamed).quote(main, samples.receive500).value().needs,
                )
            }
        }

    @Test
    fun `a quote that needs what we can't give closes the route`() =
        runTest {
            val quotes =
                listOf(
                    samples.quote(fields = """[{"key":"phoneNumber"},{"key":"bankCode","required":true}]"""),
                    samples.quote(fields = """[{"key":"phoneNumber"},{"key":"bankCode"}]"""),
                    samples.quote(fields = """[{"label":"Phone number"}]"""),
                    samples.quote(transferType = "redirect"),
                )
            for (body in quotes) {
                assertEquals(
                    PartnerRefusal.ROUTE_UNAVAILABLE,
                    answering(body).quote(main, samples.receive500).reason(),
                )
            }
        }

    @Test
    fun `a quote that asks the person for a one-time code says so`() =
        runTest {
            val quotes =
                listOf(
                    samples.quote(fields = """[{"key":"phoneNumber"},{"key":"otpCode","required":true}]"""),
                    samples.quote(transferType = "otp_stk_push"),
                )
            for (body in quotes) {
                assertEquals(
                    PartnerRefusal.ONE_TIME_CODE,
                    answering(body).quote(main, samples.receive500).reason(),
                )
            }
        }

    @Test
    fun `a quote whose figures or fields can't be read is no price`() =
        runTest {
            val quotes =
                listOf(
                    samples.quote(pay = "4.0123456"),
                    samples.quote(pay = "0"),
                    samples.quote(pay = "\"lots\""),
                    samples.quote(receive = "-5"),
                    samples.quote(fields = "[]"),
                    samples.quote().replace("2025-12-31T05:50:00.000Z", "soon"),
                    samples.quote().replace("\"BASE_USDC\"", "\"BASE_USDT\""),
                    "{}",
                    "not json",
                )
            for (body in quotes) {
                assertFalse(answering(body).quote(main, samples.receive500).unavailable().isTransient, body)
            }
        }

    @Test
    fun `a quote names its coin by contract or by code, and whatever it names must be ours`() =
        runTest {
            val upper = samples.CONTRACT.uppercase().replace("0X", "0x")
            val named =
                listOf(
                    """"currencyDetails":{"contractAddress":"$upper"},""",
                    """"currencyCode":"BASE_USDC",""",
                    """"currencyDetails":{"currencyCode":"BASE_USDC"},""",
                )
            for (coin in named) {
                val quote = answering(samples.quote(coin = coin)).quote(main, samples.receive500)
                assertEquals("quote-1", quote.value().partnerQuoteId, coin)
            }
            val other = "0x00000000000000000000000000000000000000ff"
            val refused =
                mapOf(
                    "" to "UNNAMED",
                    """"currencyDetails":{"network":"BASE"},""" to "UNNAMED",
                    """"currencyCode":"BASE_USDC","currencyDetails":{"contractAddress":"$other"},""" to "DIFFERS",
                    """"currencyCode":"BASE_USDT","currencyDetails":{"contractAddress":"$upper"},""" to "DIFFERS",
                    """"currencyDetails":{"contractAddress":"$upper","currencyCode":"X"},""" to "DIFFERS",
                )
            for ((coin, why) in refused) {
                val logs =
                    samples.logsOf {
                        answering(samples.quote(coin = coin)).quote(main, samples.receive500).unavailable()
                    }
                assertTrue("currencies=$why" in logs, logs)
                assertFalse("4.012345" in logs || other in logs, logs)
            }
            val payout = samples.quote().replace("\"currencyCode\":\"KES\"", "\"currencyCode\":\"UGX\"")
            answering(payout).quote(main, samples.receive500).unavailable()
        }

    @Test
    fun `an order in other money isn't read, and one that names none is, with a warning`() =
        runTest {
            val others = listOf(""""currencyCode":"BASE_USDT",""", """"currencyDetails":{"currencyCode":"ETH"},""")
            for (coin in others) {
                answering(samples.order(coin = coin)).order(main, samples.ORDER_ID).unavailable()
            }
            for (coin in listOf("", """"currencyDetails":{"contractAddress":"${samples.CONTRACT}"},""")) {
                val logs =
                    samples.logsOf {
                        val order = answering(samples.order(coin = coin)).order(main, samples.ORDER_ID).value()
                        assertEquals(samples.DEPOSIT_ADDRESS, order.depositAddress)
                    }
                assertTrue("currencies=UNNAMED" in logs, logs)
            }
        }

    @Test
    fun `a deposit address that isn't one is absent, and so is its amount`() =
        runTest {
            for (address in listOf("0xdd", "base:${samples.DEPOSIT_ADDRESS}", samples.DEPOSIT_ADDRESS.drop(2))) {
                val order = answering(samples.order(address = address)).order(main, samples.ORDER_ID).value()
                assertNull(order.depositAddress, address)
                assertNull(order.depositAmount, address)
            }
        }

    @Test
    fun `only Fonbnk's own kinds of word are logged`() {
        val private = listOf(samples.WALLET, samples.EMAIL, "254700000001", "TAB1CD2EF3", "")
        for (text in private) {
            for (word in listOf(codeWord(text), statusWord(text), fieldWord(text), idWord(text))) {
                assertEquals("unprintable", word, text)
            }
        }
        assertEquals("ROUTE_NOT_AVAILABLE", codeWord("ROUTE_NOT_AVAILABLE"))
        assertEquals("payout_pending", statusWord("payout_pending"))
        assertEquals("bankCode", fieldWord("bankCode"))
        assertEquals(samples.ORDER_ID, idWord(samples.ORDER_ID))
        assertEquals("none", codeWord(null))
    }

    @Test
    fun `a route or an amount that isn't Fonbnk's is refused here, and nothing is sent`() =
        runTest {
            val clients = FakeHttpClients { json("{}") }
            val partner = samples.partner(clients)
            val others: List<PayoutRoute> =
                listOf(
                    samples.route.copy(carrier = "ke_airtel"),
                    samples.route.copy(countryIso = "UG"),
                    samples.route.copy(blockchain = "ETH"),
                    samples.route.copy(asset = Asset.USDT),
                )
            for (route in others) {
                assertEquals(PartnerRefusal.ROUTE_UNAVAILABLE, partner.limits(main, route).reason())
                val ask = samples.receive500.copy(route = route)
                assertEquals(PartnerRefusal.ROUTE_UNAVAILABLE, partner.quote(main, ask).reason())
            }
            val amounts =
                listOf(
                    PayoutAmount.Receive(FiatAmount(100, "UGX")),
                    PayoutAmount.Receive(FiatAmount(0, "KES")),
                    PayoutAmount.Pay(Money(1, Asset.USDT)),
                    PayoutAmount.Pay(Money(0, Asset.USDC)),
                )
            for (amount in amounts) {
                assertIs<IntegrationError.Rejected>(partner.quote(main, PayoutAsk(samples.route, amount)).failure())
            }
            assertTrue(clients.requests.isEmpty())
        }

    // ---- Orders ----------------------------------------------------------------------------------------------------

    @Test
    fun `an order is read by its id, on its own or inside order`() =
        runTest {
            for (body in listOf(samples.order(), """{"order":${samples.order()}}""")) {
                val clients = FakeHttpClients { json(body) }
                val order = samples.partner(clients).order(main, samples.ORDER_ID).value()

                assertEquals("/api/v2/order?orderId=${samples.ORDER_ID}", clients.last.url.encodedPathAndQuery)
                assertEquals(samples.ORDER_ID, order.partnerOrderId)
                assertEquals(samples.REFERENCE, order.reference)
                assertEquals(PartnerOrderStatus.AWAITING_DEPOSIT, order.status)
                assertEquals("deposit_awaiting", order.rawStatus)
                assertNull(order.isQuoteHonoured)
                assertEquals(Money(4_012_345, Asset.USDC), order.pay)
                assertEquals(FiatAmount.ofWholeUnits(500, "KES"), order.receive)
                assertEquals(samples.DEPOSIT_ADDRESS, order.depositAddress)
                assertEquals(Money(4_012_345, Asset.USDC), order.depositAmount)
                assertEquals(Instant.parse("2025-12-31T06:16:40Z"), order.expiresAt)
                assertEquals(Instant.parse("2025-12-31T05:46:40.123Z"), order.updatedAt)
                assertEquals(samples.TX_HASH, order.depositTxHash)
                assertNull(order.refundTxHash)
            }
        }

    @Test
    fun `every status is ours, and one we don't know is unrecognised and logged by its word`() =
        runTest {
            val statuses =
                mapOf(
                    "deposit_awaiting" to PartnerOrderStatus.AWAITING_DEPOSIT,
                    "deposit_validating" to PartnerOrderStatus.CHECKING_DEPOSIT,
                    "deposit_successful" to PartnerOrderStatus.PAYING_OUT,
                    "payout_pending" to PartnerOrderStatus.PAYING_OUT,
                    "payout_failed" to PartnerOrderStatus.PAYOUT_DELAYED,
                    "payout_successful" to PartnerOrderStatus.COMPLETED,
                    "refund_initiated" to PartnerOrderStatus.REFUNDING,
                    "refund_pending" to PartnerOrderStatus.REFUNDING,
                    "refund_failed" to PartnerOrderStatus.REFUNDING,
                    "refund_successful" to PartnerOrderStatus.REFUNDED,
                    "deposit_expired" to PartnerOrderStatus.EXPIRED,
                    "deposit_canceled" to PartnerOrderStatus.CANCELLED,
                    "deposit_invalid" to PartnerOrderStatus.DEPOSIT_INVALID,
                    "payout_teleported" to PartnerOrderStatus.UNRECOGNISED,
                )
            for ((word, expected) in statuses) {
                val order = answering(samples.order(status = word)).order(main, samples.ORDER_ID).value()
                assertEquals(expected, order.status, word)
                assertEquals(word, order.rawStatus)
            }
            val logs = samples.logsOf { answering(samples.order("payout_teleported")).order(main, samples.ORDER_ID) }
            assertTrue("payout_teleported" in logs, logs)
        }

    @Test
    fun `a payout's receipt is kept only when it is plainly an M-Pesa code`() =
        runTest {
            val receipts =
                mapOf(
                    """{"paymentChannelAdditionalInfo":"TAB1CD2EF3"}""" to "TAB1CD2EF3",
                    """{"paymentChannelAdditionalInfo":"0700000001"}""" to null,
                    """{"paymentChannelAdditionalInfo":"Paid to someone"}""" to null,
                    """{"paymentChannelAdditionalInfo":{"receipt":"TAB1CD2EF3"}}""" to null,
                    "{}" to null,
                )
            for ((meta, expected) in receipts) {
                val body = samples.order(status = "payout_successful", payoutMeta = meta)
                assertEquals(expected, answering(body).order(main, samples.ORDER_ID).value().payoutReference, meta)
            }
        }

    @Test
    fun `a refund's transaction is read, and a deposit that isn't a plain transfer has no address`() =
        runTest {
            val refund = ""","refund":{"transaction":{"meta":{"transactionHash":"0xfeed"}}}"""
            val refunded = answering(samples.order("refund_successful", extra = refund)).order(main, samples.ORDER_ID)
            assertEquals("0xfeed", refunded.value().refundTxHash)
            val redirect = answering(samples.order(transferType = "redirect")).order(main, samples.ORDER_ID).value()
            assertNull(redirect.depositAddress)
            assertNull(redirect.depositAmount)
        }

    @Test
    fun `an order that is another's, or can't be read exactly, is unavailable`() =
        runTest {
            val bodies =
                listOf(
                    samples.order(id = "another"),
                    samples.order(amountToSend = "\"4.0123451\""),
                    samples.order(amountToSend = "null"),
                    samples.order(status = ""),
                    samples.order().replace("2025-12-31T05:46:40.123Z", "today"),
                    samples.order().replace("\"amountAfterFees\":500", "\"amountAfterFees\":null"),
                    "{}",
                    "",
                )
            for (body in bodies) answering(body).order(main, samples.ORDER_ID).unavailable()
        }

    @Test
    fun `an order is none only when Fonbnk says so`() =
        runTest {
            val absent = """{"message":"x","errorCode":"ORDER_NOT_AVAILABLE"}"""
            assertNull(answering(absent, 404).orderByReference(main, samples.REFERENCE).value())
            assertEquals(PartnerRefusal.NO_SUCH_ORDER, answering(absent, 404).order(main, "o").reason())

            assertEquals(PartnerRefusal.OTHER, answering("not found", 404).orderByReference(main, "r").reason())
            answering(absent, 500).orderByReference(main, "r").unavailable()
            answering(samples.order(reference = "another")).orderByReference(main, samples.REFERENCE).unavailable()
            answering(samples.order(reference = null)).orderByReference(main, samples.REFERENCE).unavailable()
            val found = answering(samples.order()).orderByReference(main, samples.REFERENCE).value()
            assertEquals(samples.ORDER_ID, found?.partnerOrderId)
        }

    // ---- Errors ----------------------------------------------------------------------------------------------------

    @Test
    fun `every error code is our reason, and the message is never read`() =
        runTest {
            val codes =
                mapOf(
                    "AMOUNT_BELOW_MINIMUM" to PartnerRefusal.BELOW_MINIMUM,
                    "AMOUNT_ABOVE_MAXIMUM" to PartnerRefusal.ABOVE_MAXIMUM,
                    "AMOUNT_STEP_INVALID" to PartnerRefusal.AMOUNT_STEP,
                    "AMOUNT_NOT_COVERED" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    "ROUTE_NOT_AVAILABLE" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    "PAYMENT_CHANNEL_NOT_SUPPORTED" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    "CARRIER_NOT_SUPPORTED" to PartnerRefusal.ROUTE_UNAVAILABLE,
                    "QUOTE_REQUIRED" to PartnerRefusal.ROUTE_CLOSED_TO_US,
                    "ORDER_NOT_AVAILABLE" to PartnerRefusal.NO_SUCH_ORDER,
                    "SOMETHING_NEW" to PartnerRefusal.OTHER,
                )
            for ((code, expected) in codes) {
                val body = """{"message":"AMOUNT_BELOW_MINIMUM","errorCode":"$code","details":{"min":1}}"""
                assertEquals(expected, answering(body, 400).quote(main, samples.receive500).reason(), code)
            }
            val messageOnly = """{"message":"AMOUNT_BELOW_MINIMUM"}"""
            assertEquals(PartnerRefusal.OTHER, answering(messageOnly, 400).quote(main, samples.receive500).reason())
            assertEquals(PartnerRefusal.CREDENTIALS, answering("{}", 401).payoutRoutes(main).reason())
            assertEquals(PartnerRefusal.ACCESS_DENIED, answering("{}", 403).payoutRoutes(main).reason())
        }

    @Test
    fun `an overloaded or failing Fonbnk is unavailable, with its own Retry-After`() =
        runTest {
            for (status in listOf(408, 500, 502, 503)) {
                assertTrue(answering("{}", status).payoutRoutes(main).unavailable().isTransient, "$status")
            }
            val busy =
                samples.partner { respond("{}", HttpStatusCode.TooManyRequests, headersOf("Retry-After", "12")) }
            assertEquals(12, busy.payoutRoutes(main).unavailable().retryAfterSeconds)
            val open = samples.partner { throw CircuitOpenException("fonbnk") }
            assertFalse(open.payoutRoutes(main).unavailable().isTransient)
            val down = samples.partner { throw ConnectException("refused") }
            assertTrue(down.payoutRoutes(main).unavailable().isTransient)
        }

    @Test
    fun `a timeout whose URL holds an email leaves it out of the result, the cause and the logs`() =
        runTest {
            val url = "https://api.fonbnk.com/api/v2/order?orderParams=${samples.EMAIL}"
            val failures =
                listOf(
                    HttpRequestTimeoutException(url, 30_000),
                    IOException("reset by $url", IllegalStateException(url)),
                    CancellationException("gave up on $url", HttpRequestTimeoutException(url, 30_000)),
                )
            for (failure in failures) {
                val logs =
                    samples.logsOf {
                        val result = samples.partner { throw failure }.orderByReference(main, samples.EMAIL)
                        val error = result.unavailable()
                        assertFalse("example.com" in "$result ${error.message} ${error.details}")
                    }
                assertTrue("order_by_reference" in logs, "the failure is logged by its operation")
                assertFalse("example.com" in logs, logs)
                assertFalse("orderParams" in logs, logs)
            }
        }
}
