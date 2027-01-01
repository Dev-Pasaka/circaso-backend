package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerCoinFee
import com.circaso.integrations.api.PartnerFee
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpLimits
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPrompt
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.integrations.impl.text
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.circaso.integrations.impl.fonbnk.FonbnkSamples as samples
import com.circaso.integrations.impl.fonbnk.TopUpSamples as topUps

class FonbnkTopUpReadsTest {
    private val main = Network.MAINNET

    private fun answering(body: String, status: Int = 200) =
        FonbnkTopUps(clientOf(FakeHttpClients { json(body, status) }))

    private fun clientOf(clients: FakeHttpClients): (Network) -> FonbnkClient? =
        { network ->
            FonbnkClient(
                reads = clients.named(FonbnkClient.READS) { baseUrl = FonbnkClient.BASE_URL },
                orders = clients.named(FonbnkClient.ORDERS) { baseUrl = FonbnkClient.BASE_URL },
                clientId = samples.CLIENT_ID,
                signer = FonbnkSigner.of(samples.API_SECRET)!!,
                clock = samples.clock,
            ).takeIf { network == Network.MAINNET }
        }

    private fun refusalOf(result: Resource<*>): PartnerRefusal =
        assertIs<IntegrationError.PartnerRefused>(assertIs<Resource.Error>(result).error).reason

    private suspend fun read(body: String): TopUpOrder =
        assertIs<Resource.Success<TopUpOrder>>(answering(body).order(main, samples.ORDER_ID)).data

    @Test
    fun `the route is there only when shillings can go in from Safaricom and USDC can come out`() =
        runTest {
            assertEquals(Resource.success(listOf(samples.route)), answering(samples.currencies()).routes(main))
            // Whether Fonbnk takes USDC in or pays shillings out is the other way's business.
            val inOnly = samples.currencies(deposit = false, payout = false)
            assertEquals(Resource.success(listOf(samples.route)), answering(inOnly).routes(main))

            val closed =
                listOf(
                    samples.currencies(carriers = """[{"code":"ke_airtel"}]"""),
                    samples.currencies(contract = "null"),
                    samples.currencies().replace("\"isPayoutAllowed\":true}]}", "\"isPayoutAllowed\":false}]}"),
                    samples.currencies().replace(
                        "\"mobile_money\",\"isDepositAllowed\":true",
                        "\"mobile_money\",\"isDepositAllowed\":false",
                    ),
                )
            for (body in closed) assertEquals(Resource.success(emptyList()), answering(body).routes(main), body)
            assertIs<Resource.Error>(answering("<html>").routes(main))
        }

    @Test
    fun `limits are asked for shillings in and USDC out, and rounded inwards`() =
        runTest {
            val clients = FakeHttpClients { json(topUps.limits()) }
            val limits = FonbnkTopUps(clientOf(clients)).limits(main, samples.route)
            assertEquals(
                Resource.success(
                    TopUpLimits(
                        payMin = FiatAmount(13_000, "KES"),
                        payMax = FiatAmount(6_177_250, "KES"),
                        payStep = FiatAmount(100, "KES"),
                        receiveMin = Money(850_000, Asset.USDC),
                        receiveMax = Money(480_123_456, Asset.USDC),
                    ),
                ),
                limits,
            )
            val asked = clients.last.url.parameters
            assertEquals("mobile_money", asked["depositPaymentChannel"])
            assertEquals("KES", asked["depositCurrencyCode"])
            assertEquals("ke_safaricom", asked["depositCarrierCode"])
            assertEquals("BASE_USDC", asked["payoutCurrencyCode"])
        }

    @Test
    fun `limits that fit no amount, or can't be read, are no limits`() =
        runTest {
            val crossed = topUps.limits(deposit = """{"min":900,"max":100}""")
            assertEquals(
                PartnerRefusal.ROUTE_UNAVAILABLE,
                refusalOf(answering(crossed).limits(main, samples.route)),
            )
            val unsupported = """{"supported":false,"unsupportedReason":{"errorCode":"CARRIER_NOT_SUPPORTED"}}"""
            assertEquals(
                PartnerRefusal.ROUTE_UNAVAILABLE,
                refusalOf(answering(unsupported).limits(main, samples.route)),
            )
            // As the live server answers while Fonbnk hasn't opened the route for our account (2027-01-01).
            val closed =
                """{"deposit":{"min":0,"max":0},"payout":{"min":0,"max":0},"supported":false,""" +
                    """"unsupportedReason":{"errorCode":"QUOTE_REQUIRED"}}"""
            assertEquals(
                PartnerRefusal.ROUTE_CLOSED_TO_US,
                refusalOf(answering(closed).limits(main, samples.route)),
            )
            for (body in listOf("{}", topUps.limits(payout = """{"min":1}"""))) {
                assertIs<Resource.Error>(answering(body).limits(main, samples.route), body)
            }
        }

    @Test
    fun `a quote is asked with one amount, and says what is paid, what arrives and every fee`() =
        runTest {
            val clients = FakeHttpClients { json(topUps.quote()) }
            val partner = FonbnkTopUps(clientOf(clients))
            val quote = assertIs<Resource.Success<*>>(partner.quote(main, topUps.pay650)).data
            assertEquals(
                topUps.newOrder().quote.copy(
                    expiresAt = Instant.parse("2025-12-31T05:50:00Z"),
                    fees = listOf(PartnerFee("service_fee", FiatAmount(1_251, "KES"))),
                    coinFees = listOf(PartnerCoinFee("gas", Money(10_000, Asset.USDC))),
                    depositUsd = BigDecimal("5.0123"),
                    payoutUsd = BigDecimal("4.8511"),
                ),
                quote,
            )
            assertEquals(HttpMethod.Post, clients.last.method)
            assertEquals("/api/v2/quote", clients.last.url.encodedPathAndQuery)
            assertEquals(
                """{"deposit":{"paymentChannel":"mobile_money","currencyType":"fiat","currencyCode":"KES",""" +
                    """"countryIsoCode":"KE","carrierCode":"ke_safaricom","amount":650},""" +
                    """"payout":{"paymentChannel":"crypto","currencyType":"crypto","currencyCode":"BASE_USDC"}}""",
                clients.last.text(),
            )
            val receive = TopUpAmount.Receive(Money(4_850_000, Asset.USDC))
            partner.quote(main, topUps.pay650.copy(amount = receive))
            assertTrue(clients.last.text().endsWith(""""currencyCode":"BASE_USDC","amount":4.85}}"""))
        }

    @Test
    fun `a quote paid any other way than by a plain prompt closes the route`() =
        runTest {
            val odd =
                listOf(
                    topUps.quote(transferType = "manual"),
                    topUps.quote(transferType = null),
                    topUps.quote(
                        depositFields = """[{"key":"phoneNumber","required":true},{"key":"bvn","required":true}]""",
                    ),
                )
            for (body in odd) {
                assertEquals(
                    PartnerRefusal.ROUTE_UNAVAILABLE,
                    refusalOf(answering(body).quote(main, topUps.pay650)),
                    body,
                )
            }
        }

    @Test
    fun `a quote that asks the person for a one-time code says so`() =
        runTest {
            val asking =
                listOf(
                    topUps.quote(transferType = "otp_stk_push"),
                    topUps.quote(depositFields = """[{"key":"phoneNumber","required":true},{"key":"otpCode"}]"""),
                )
            for (body in asking) {
                assertEquals(PartnerRefusal.ONE_TIME_CODE, refusalOf(answering(body).quote(main, topUps.pay650)), body)
            }
        }

    @Test
    fun `whether the partner may ask for a one-time code is read from how shillings can go in`() =
        runTest {
            val expected =
                mapOf(
                    """"transferTypes":["stk_push"],""" to OneTimeCode.NOT_LISTED,
                    """"transferTypes":["stk_push","otp_stk_push"],""" to OneTimeCode.POSSIBLE,
                    """"transferTypes":["otp_stk_push"],""" to OneTimeCode.REQUIRED,
                    "" to OneTimeCode.UNKNOWN,
                )
            for ((ways, answer) in expected) {
                val body = samples.currencies().replace("\"mobile_money\",", "\"mobile_money\",$ways")
                assertEquals(Resource.success(answer), answering(body).oneTimeCode(main), ways)
            }
            assertEquals(Resource.success(OneTimeCode.UNKNOWN), answering("<html>").oneTimeCode(main))
            assertIs<Resource.Error>(answering("{}", status = 503).oneTimeCode(main))
        }

    @Test
    fun `a quote in other money, or with anything missing, is no price`() =
        runTest {
            val odd =
                listOf(
                    topUps.quote(contract = "0x00000000000000000000000000000000000000ff"),
                    topUps.quote(currency = "UGX"),
                    topUps.quote(pay = "650.005"),
                    topUps.quote(pay = "0"),
                    topUps.quote(receive = "null"),
                    topUps.quote(fees = """[{"id":"service_fee"}]"""),
                    topUps.quote(coinFees = """[{"id":"gas","amount":"free"}]"""),
                    topUps.quote(payoutFields = "[]"),
                )
            for (body in odd) {
                val error = assertIs<Resource.Error>(answering(body).quote(main, topUps.pay650), body).error
                assertIs<IntegrationError.Unavailable>(error, body)
            }
        }

    @Test
    fun `an order says what Fonbnk says, its wallet, contract and prompt included`() =
        runTest {
            val order = read(topUps.order(payoutMeta = """{"transactionHash":"${topUps.PAYOUT_HASH}"}"""))
            assertEquals(samples.REFERENCE, order.reference)
            assertEquals(PartnerOrderStatus.AWAITING_DEPOSIT, order.status)
            assertEquals(FiatAmount.ofWholeUnits(650, "KES"), order.pay)
            assertEquals(Money(4_850_000, Asset.USDC), order.receive)
            assertEquals(order.pay, order.promptAmount)
            assertEquals(samples.CONTRACT to samples.WALLET, order.tokenAddress to order.walletAddress)
            assertFalse(order.isOtherMoney)
            assertNull(order.isQuoteHonoured)
            assertEquals(Instant.parse("2025-12-31T05:51:40Z"), order.expiresAt)
            assertEquals(topUps.PAYOUT_HASH, order.payoutTxHash)
            val nextAt = Instant.parse("2025-12-31T05:47:40Z")
            assertEquals(TopUpPrompt(1, 3, true, false, nextAt, Duration.ofMinutes(1)), order.prompt)
            assertTrue(read(topUps.order(status = "refund_failed")).isRefundFailed)
            // Both ways Fonbnk wraps an order.
            assertEquals(samples.ORDER_ID, read("""{"order":${topUps.order()}}""").partnerOrderId)
        }

    @Test
    fun `what Fonbnk leaves out is null, and a prompt that asks for more is none`() =
        runTest {
            assertEquals(TopUpPrompt(null, null, false, null, null, null), read(topUps.order(prompt = "")).prompt)
            assertNull(read(topUps.order(type = "otp_stk_push")).prompt)
            assertNull(read(topUps.order(toConfirm = """[{"key":"otpCode","required":true}]""")).prompt)
            val bare = read("""{"_id":"${samples.ORDER_ID}","status":"failed","updatedAt":"2025-12-31T05:46:40Z"}""")
            assertEquals(
                listOf(null, null, null, null),
                listOf(bare.pay, bare.receive, bare.walletAddress, bare.prompt),
            )
        }

    @Test
    fun `an order in other money is still read, without amounts`() =
        runTest {
            for (body in listOf(topUps.order(currency = "UGX"), topUps.order(coin = "BASE_USDT"))) {
                val order = read(body)
                assertTrue(order.isOtherMoney)
                assertEquals(null to null, order.pay to order.receive)
            }
        }

    @Test
    fun `an order is found by our reference only, and none is not a failure`() =
        runTest {
            val found = answering(topUps.order()).orderByReference(main, samples.REFERENCE)
            assertEquals(samples.ORDER_ID, assertIs<Resource.Success<TopUpOrder?>>(found).data?.partnerOrderId)
            val none = answering("""{"errorCode":"ORDER_NOT_AVAILABLE"}""", 404)
            assertEquals(Resource.success(null), none.orderByReference(main, samples.REFERENCE))
            assertIs<Resource.Error>(answering(topUps.order(reference = "x")).orderByReference(main, samples.REFERENCE))
            assertIs<Resource.Error>(answering(topUps.order(id = "x")).order(main, samples.ORDER_ID))
        }

    @Test
    fun `on the test network nothing is asked`() =
        runTest {
            val clients = FakeHttpClients { json("{}") }
            val partner = FonbnkTopUps(clientOf(clients))
            val test = Network.TESTNET
            assertIs<Resource.Error>(partner.routes(test))
            assertIs<Resource.Error>(partner.limits(test, samples.route))
            assertIs<Resource.Error>(partner.quote(test, topUps.pay650))
            assertIs<Resource.Error>(partner.order(test, "o"))
            assertIs<Resource.Error>(partner.orderByReference(test, "r"))
            assertTrue(clients.requests.isEmpty())
        }
}
