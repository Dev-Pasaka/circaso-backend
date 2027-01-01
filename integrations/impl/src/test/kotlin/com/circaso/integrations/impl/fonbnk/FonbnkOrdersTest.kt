package com.circaso.integrations.impl.fonbnk

import com.circaso.infrastructure.api.CircuitOpenException
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.integrations.impl.text
import com.circaso.shared.Asset
import com.circaso.shared.Money
import com.circaso.shared.Network
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The three calls that must never be made twice: what is sent, and what each way of ending means. */
class FonbnkOrdersTest {
    private val main = Network.MAINNET
    private val samples = FonbnkSamples

    private val calls: Map<String, suspend (FonbnkPartner) -> PartnerReply<PartnerOrder>> =
        mapOf(
            "create" to { it.createOrder(main, samples.newOrder()) },
            "confirm" to { it.confirmDeposit(main, samples.ORDER_ID, samples.TX_HASH) },
            "cancel" to { it.cancel(main, samples.ORDER_ID) },
        )

    /** Runs all three against [handler], checking that each sent at most one request. */
    private suspend fun each(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        check: (String, PartnerReply<PartnerOrder>) -> Unit,
    ) = calls.forEach { (name, call) ->
        val clients = FakeHttpClients(handler)
        check(name, call(samples.partner(clients)))
        assertEquals(1, clients.requests.size, "$name is sent once")
    }

    @Test
    fun `create sends the quote, the person, the same legs and our reference`() =
        runTest {
            val clients = FakeHttpClients { json(samples.created()) }
            val reply = samples.partner(clients).createOrder(main, samples.newOrder())

            val order = assertIs<PartnerReply.Accepted<PartnerOrder>>(reply).value
            assertEquals(true, order.isQuoteHonoured)
            assertEquals(samples.DEPOSIT_ADDRESS, order.depositAddress)
            assertEquals(Money(4_012_345, Asset.USDC), order.depositAmount)
            assertEquals(HttpMethod.Post, clients.last.method)
            assertEquals("/api/v2/order", clients.last.url.encodedPathAndQuery)
            assertEquals(
                "application/json",
                clients.last.body.contentType
                    ?.withoutParameters()
                    .toString(),
            )
            assertEquals(
                """{"quoteId":"quote-1","userEmail":"${samples.EMAIL}","userCountryIsoCode":"KE",""" +
                    """"userIp":"${samples.IP}","deposit":{"paymentChannel":"crypto","currencyType":"crypto",""" +
                    """"currencyCode":"BASE_USDC"},"payout":{"paymentChannel":"mobile_money",""" +
                    """"currencyType":"fiat","currencyCode":"KES","countryIsoCode":"KE",""" +
                    """"carrierCode":"ke_safaricom","amount":500},""" +
                    """"fieldsToCreateOrder":{"phoneNumber":"254700000001"},"orderParams":"${samples.REFERENCE}"}""",
                clients.last.text(),
            )
        }

    @Test
    fun `the refund address is sent only when the quote asked for it, and USDC typed goes on the deposit side`() =
        runTest {
            val clients = FakeHttpClients { json(samples.created()) }
            val ask = PayoutAsk(samples.route, PayoutAmount.Pay(Money(4_012_345, Asset.USDC)))
            val needs = setOf(PartnerNeed.PAYEE_PHONE, PartnerNeed.REFUND_ADDRESS)
            samples.partner(clients).createOrder(main, samples.newOrder(needs, ask))

            val sent = clients.last.text()
            assertTrue(""""blockchainWalletAddress":"${samples.WALLET}"""" in sent, sent)
            assertTrue(""""currencyCode":"BASE_USDC","amount":4.012345}""" in sent, sent)
            assertEquals(1, Regex("\"amount\"").findAll(sent).count(), "one amount, on one side")
        }

    @Test
    fun `a create says when the quote was not honoured, and one that doesn't say can't be trusted`() =
        runTest {
            suspend fun create(body: String) = samples.partner { json(body, 201) }.createOrder(main, samples.newOrder())

            val dropped = assertIs<PartnerReply.Accepted<PartnerOrder>>(create(samples.created(quoteUsed = "false")))
            assertEquals(false, dropped.value.isQuoteHonoured)
            val unechoed = samples.created(samples.order(reference = null))
            assertNull(assertIs<PartnerReply.Accepted<PartnerOrder>>(create(unechoed)).value.reference)

            assertEquals(PartnerReply.Unknown, create(samples.created(quoteUsed = "null")))
            assertEquals(PartnerReply.Unknown, create(samples.created(samples.order(reference = "another"))))
            assertEquals(PartnerReply.Unknown, create(samples.created(samples.order(amountToSend = "4.0000001"))))
        }

    @Test
    fun `a payee who isn't a Kenyan mobile is not sent, and both kinds of Kenyan mobile are`() =
        runTest {
            val clients = FakeHttpClients { json(samples.created()) }
            val partner = samples.partner(clients)
            for (phone in listOf("+256700000001", "+25470000001", "+2547000000012", "+254200000001", "+14155550100")) {
                assertEquals(PartnerReply.NotSent, partner.createOrder(main, samples.newOrder(phone = phone)), phone)
            }
            assertTrue(clients.requests.isEmpty())
            for (phone in listOf("+254700000001", "+254110000001")) {
                assertIs<PartnerReply.Accepted<PartnerOrder>>(
                    partner.createOrder(main, samples.newOrder(phone = phone)),
                )
            }
        }

    @Test
    fun `an order made in another coin than the quote's is unknown, and must be read back`() =
        runTest {
            fun details(contract: String) = """"currencyDetails":{"contractAddress":"$contract"},"""
            val ours = samples.created(samples.order(coin = details(samples.CONTRACT)))
            val other = samples.created(samples.order(coin = details(samples.WALLET)))
            assertIs<PartnerReply.Accepted<PartnerOrder>>(
                samples.partner { json(ours) }.createOrder(main, samples.newOrder()),
            )
            assertEquals(
                PartnerReply.Unknown,
                samples.partner { json(other) }.createOrder(main, samples.newOrder()),
            )
        }

    @Test
    fun `an order created without a usable deposit address is accepted, with a warning that has no figures`() =
        runTest {
            suspend fun logsOfCreate(order: String) =
                samples.logsOf {
                    val reply = samples.partner { json(samples.created(order)) }.createOrder(main, samples.newOrder())
                    assertIs<PartnerReply.Accepted<PartnerOrder>>(reply)
                }
            val warning = "created without a usable deposit address: order=${samples.ORDER_ID}"
            for (order in listOf(samples.order(address = "0x12dd"), samples.order(transferType = "redirect"))) {
                val logs = logsOfCreate(order)
                assertTrue(warning in logs, logs)
                for (hidden in listOf("0x12dd", "4.012345", "500")) assertFalse(hidden in logs, logs)
            }
            assertFalse(warning in logsOfCreate(samples.order()))
        }

    @Test
    fun `an order whose create doesn't name its coin has no address to pay into`() =
        runTest {
            for (coin in listOf("", """"currencyCode":"","currencyDetails":{},""")) {
                val logs =
                    samples.logsOf {
                        val body = samples.created(samples.order(coin = coin))
                        val reply = samples.partner { json(body) }.createOrder(main, samples.newOrder())
                        val order = assertIs<PartnerReply.Accepted<PartnerOrder>>(reply).value
                        assertNull(order.depositAddress)
                        assertEquals(samples.ORDER_ID, order.partnerOrderId, "kept for staff")
                        assertNotNull(order.depositAmount, "only the address is held back: the price is as agreed")
                    }
                assertTrue("currencies=UNNAMED" in logs, logs)
                assertFalse(samples.DEPOSIT_ADDRESS in logs, logs)
            }
        }

    @Test
    fun `confirm and cancel name the order, and answer what it has become`() =
        runTest {
            val clients = FakeHttpClients { json(samples.order(status = "deposit_validating")) }
            val partner = samples.partner(clients)

            val confirmed = partner.confirmDeposit(main, samples.ORDER_ID, samples.TX_HASH)
            assertEquals(
                PartnerOrderStatus.CHECKING_DEPOSIT,
                assertIs<PartnerReply.Accepted<PartnerOrder>>(confirmed).value.status,
            )
            assertEquals("/api/v2/order/confirm", clients.last.url.encodedPathAndQuery)
            assertEquals(
                """{"orderId":"${samples.ORDER_ID}",""" +
                    """"fieldsToConfirmOrder":{"blockchainTransactionHash":"${samples.TX_HASH}"}}""",
                clients.last.text(),
            )
            assertIs<PartnerReply.Accepted<PartnerOrder>>(partner.cancel(main, samples.ORDER_ID))
            assertEquals("/api/v2/order/cancel", clients.last.url.encodedPathAndQuery)
            assertEquals("""{"orderId":"${samples.ORDER_ID}"}""", clients.last.text())
        }

    @Test
    fun `an accepted answer that can't be read is unknown`() =
        runTest {
            for (body in listOf("", "{}", "<html>", """{"success":true}""", samples.order(id = "another"))) {
                each({ json(body) }) { name, reply -> assertEquals(PartnerReply.Unknown, reply, "$name: $body") }
            }
        }

    @Test
    fun `what never left is not sent`() =
        runTest {
            val failures =
                listOf(
                    ConnectException("refused"),
                    ConnectTimeoutException("slow", null),
                    UnknownHostException("api.fonbnk.com"),
                    NoRouteToHostException("no route"),
                    UnresolvedAddressException(),
                    CircuitOpenException("fonbnk-orders"),
                    IOException("wrapped", ConnectException("refused")),
                )
            for (failure in failures) {
                each({ throw failure }) { name, reply ->
                    assertEquals(PartnerReply.NotSent, reply, "$name: ${failure::class.simpleName}")
                }
            }
        }

    @Test
    fun `a timeout, a dropped connection, a 408, a 429, a 5xx and a redirect are all unknown`() =
        runTest {
            val failures =
                listOf(
                    HttpRequestTimeoutException("https://api.fonbnk.com", 30_000),
                    SocketTimeoutException("slow", null),
                    IOException("Connection reset"),
                )
            for (failure in failures) {
                each({ throw failure }) { name, reply ->
                    assertEquals(PartnerReply.Unknown, reply, "$name: ${failure::class.simpleName}")
                }
            }
            val refusalBody = """{"errorCode":"AMOUNT_BELOW_MINIMUM"}"""
            for (status in listOf(302, 408, 429, 500, 502, 503, 504)) {
                each({ json(refusalBody, status) }) { name, reply ->
                    assertEquals(PartnerReply.Unknown, reply, "$name: $status")
                }
            }
        }

    @Test
    fun `a clear no is a refusal, by status and then by code`() =
        runTest {
            val expected =
                mapOf(
                    (401 to "AMOUNT_BELOW_MINIMUM") to PartnerRefusal.CREDENTIALS,
                    (403 to "QUOTE_REQUIRED") to PartnerRefusal.ACCESS_DENIED,
                    (400 to "AMOUNT_ABOVE_MAXIMUM") to PartnerRefusal.ABOVE_MAXIMUM,
                    (400 to "QUOTE_REQUIRED") to PartnerRefusal.ROUTE_CLOSED_TO_US,
                    (404 to "ORDER_NOT_AVAILABLE") to PartnerRefusal.NO_SUCH_ORDER,
                    (409 to "CARRIER_NOT_SUPPORTED") to PartnerRefusal.ROUTE_UNAVAILABLE,
                    (422 to "SOMETHING_NEW") to PartnerRefusal.OTHER,
                )
            for ((answer, reason) in expected) {
                val (status, code) = answer
                each({ json("""{"message":"no","errorCode":"$code"}""", status) }) { name, reply ->
                    assertEquals(PartnerReply.Refused(reason), reply, "$name: $status $code")
                }
            }
            each({ json("no code at all", 400) }) { _, reply ->
                assertEquals(PartnerReply.Refused(PartnerRefusal.OTHER), reply)
            }
        }

    @Test
    fun `without keys, on the test network or off our route, nothing is sent`() =
        runTest {
            val clients = FakeHttpClients { json("{}") }
            val partner = samples.partner(clients)
            val test = Network.TESTNET
            assertEquals(PartnerReply.NotSent, partner.createOrder(test, samples.newOrder()))
            assertEquals(PartnerReply.NotSent, partner.confirmDeposit(test, "o", "0x1"))
            assertEquals(PartnerReply.NotSent, partner.cancel(test, "o"))
            for (call in calls.values) assertEquals(PartnerReply.NotSent, call(FonbnkPartner(null)))
            val elsewhere = samples.receive500.copy(route = samples.route.copy(carrier = null))
            assertEquals(PartnerReply.NotSent, partner.createOrder(main, samples.newOrder(ask = elsewhere)))
            assertTrue(clients.requests.isEmpty())
        }

    @Test
    fun `a caller that goes away is a cancellation, not an answer`() =
        runTest {
            val isSent = CompletableDeferred<Unit>()
            val partner =
                samples.partner {
                    isSent.complete(Unit)
                    awaitCancellation()
                }
            val call = async { partner.cancel(main, samples.ORDER_ID) }
            isSent.await()
            call.cancel()
            assertFailsWith<CancellationException> { call.await() }
        }

    @Test
    fun `nothing about the person, the payee, the money or the keys is ever logged`() =
        runTest {
            val quoting = """{"message":"${samples.EMAIL} 254700000001","errorCode":"${samples.EMAIL}"}"""
            val logs =
                samples.logsOf {
                    for (call in calls.values) {
                        call(samples.partner { json(quoting, 400) })
                        call(samples.partner { json(quoting, 500) })
                        call(samples.partner { json(quoting) })
                        call(samples.partner { json(samples.created()) })
                        call(samples.partner { throw IOException(quoting) })
                    }
                }
            assertTrue("create_order" in logs && "cancel_order" in logs, logs)
            val secrets =
                listOf(
                    "example.com",
                    "254700000001",
                    samples.IP,
                    samples.WALLET,
                    samples.DEPOSIT_ADDRESS,
                    samples.TX_HASH,
                    "4.012345",
                    samples.CLIENT_ID,
                    samples.API_SECRET,
                    "x-signature",
                )
            for (secret in secrets) assertFalse(secret in logs, "'$secret' was logged:\n$logs")
        }

    @Test
    fun `payloads don't print what they carry`() {
        val leg = Rail.legs(samples.receive500)!!
        val body = CreateOrderBody("q", samples.EMAIL, "KE", samples.IP, leg.deposit, leg.payout, fields, "ref")
        val order = readOrNull(OrderReply.serializer(), samples.order())
        val printed = "$body ${body.fieldsToCreateOrder} $leg $order ${order?.deposit} ${order?.payout}"
        for (hidden in listOf(samples.EMAIL, samples.IP, "254700000001", samples.WALLET, "500", "4.012345", "0x")) {
            assertFalse(hidden in printed, "'$hidden' in $printed")
        }
    }

    private val fields = OrderFields("254700000001", samples.WALLET)
}
