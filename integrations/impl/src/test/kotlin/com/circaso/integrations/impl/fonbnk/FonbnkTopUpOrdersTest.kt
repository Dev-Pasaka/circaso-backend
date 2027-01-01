package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.integrations.impl.text
import com.circaso.shared.Network
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.ConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.circaso.integrations.impl.fonbnk.FonbnkSamples as samples
import com.circaso.integrations.impl.fonbnk.TopUpSamples as topUps

/** The four calls that must never be sent twice, on the way in. */
class FonbnkTopUpOrdersTest {
    private val main = Network.MAINNET
    private val calls: Map<String, suspend (TopUpPartner) -> PartnerReply<TopUpOrder>> =
        mapOf(
            "create" to { it.create(main, topUps.newOrder()) },
            "prompt" to { it.prompt(main, samples.ORDER_ID) },
            "confirm" to { it.confirm(main, samples.ORDER_ID) },
            "cancel" to { it.cancel(main, samples.ORDER_ID) },
        )

    private suspend fun each(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        check: (String, PartnerReply<TopUpOrder>) -> Unit,
    ) {
        for ((name, call) in calls) {
            val clients = FakeHttpClients(handler)
            check(name, call(samples.partner(clients).topUps))
            assertEquals(1, clients.requests.size, "$name is sent once, whatever comes back")
        }
    }

    @Test
    fun `a create carries the payer's number, the carrier and the person's own wallet`() =
        runTest {
            val clients = FakeHttpClients { json(topUps.created()) }
            val reply = samples.partner(clients).topUps.create(main, topUps.newOrder())
            val order = assertIs<PartnerReply.Accepted<TopUpOrder>>(reply).value
            assertEquals(true to samples.ORDER_ID, order.isQuoteHonoured to order.partnerOrderId)
            assertEquals("/api/v2/order", clients.last.url.encodedPathAndQuery)
            assertEquals(
                """{"quoteId":"quote-1","userEmail":"${samples.EMAIL}","userCountryIsoCode":"KE",""" +
                    """"userIp":"${samples.IP}",""" +
                    """"deposit":{"paymentChannel":"mobile_money","currencyType":"fiat","currencyCode":"KES",""" +
                    """"countryIsoCode":"KE","carrierCode":"ke_safaricom","amount":650},""" +
                    """"payout":{"paymentChannel":"crypto","currencyType":"crypto","currencyCode":"BASE_USDC"},""" +
                    """"fieldsToCreateOrder":{"phoneNumber":"254700000001",""" +
                    """"blockchainWalletAddress":"${samples.WALLET}","carrierCode":"ke_safaricom"},""" +
                    """"orderParams":"${samples.REFERENCE}"}""",
                clients.last.text(),
            )
        }

    @Test
    fun `the carrier goes along only when the quote asked for it`() =
        runTest {
            val clients = FakeHttpClients { json(topUps.created()) }
            samples.partner(clients).topUps.create(main, topUps.newOrder(needs = topUps.allNeeds - TopUpNeed.CARRIER))
            val fields = clients.last.text().substringAfter("\"fieldsToCreateOrder\"")
            assertFalse("carrierCode" in fields, fields)
        }

    @Test
    fun `prompt, confirm and cancel name the order and nothing else`() =
        runTest {
            val clients = FakeHttpClients { json(topUps.order()) }
            val partner = samples.partner(clients).topUps
            assertIs<PartnerReply.Accepted<TopUpOrder>>(partner.prompt(main, samples.ORDER_ID))
            assertEquals("/api/v2/order/intermediate-action", clients.last.url.encodedPathAndQuery)
            assertEquals("""{"orderId":"${samples.ORDER_ID}"}""", clients.last.text())
            assertIs<PartnerReply.Accepted<TopUpOrder>>(partner.confirm(main, samples.ORDER_ID))
            assertEquals("/api/v2/order/confirm", clients.last.url.encodedPathAndQuery)
            assertEquals("""{"orderId":"${samples.ORDER_ID}","fieldsToConfirmOrder":{}}""", clients.last.text())
            assertIs<PartnerReply.Accepted<TopUpOrder>>(partner.cancel(main, samples.ORDER_ID))
            assertEquals("/api/v2/order/cancel", clients.last.url.encodedPathAndQuery)
            assertEquals("""{"orderId":"${samples.ORDER_ID}"}""", clients.last.text())
        }

    @Test
    fun `a created order that differs from ours is answered as it is, for the caller to refuse`() =
        runTest {
            val other = "0x00000000000000000000000000000000000000ff"
            val odd = topUps.order(pay = "651", receive = "4.84", contract = other, wallet = other)
            val reply = samples.partner { json(topUps.created(odd, "false")) }.topUps.create(main, topUps.newOrder())
            val order = assertIs<PartnerReply.Accepted<TopUpOrder>>(reply).value
            assertEquals(false, order.isQuoteHonoured)
            assertEquals(65_100L, order.pay?.amountMinor)
            assertEquals(other to other, order.walletAddress to order.tokenAddress)
            val foreign = samples.partner { json(topUps.created(topUps.order(coin = "BASE_USDT"))) }
            val mixed = foreign.topUps.create(main, topUps.newOrder())
            assertTrue(assertIs<PartnerReply.Accepted<TopUpOrder>>(mixed).value.isOtherMoney)
        }

    @Test
    fun `an answer that can't be trusted is unknown`() =
        runTest {
            for (body in listOf("", "{}", "<html>", topUps.order(id = "another"))) {
                each({ json(body) }) { name, reply -> assertEquals(PartnerReply.Unknown, reply, "$name: $body") }
            }
            for (body in listOf(topUps.created(quoteUsed = "null"), topUps.created(topUps.order(reference = "x")))) {
                val reply = samples.partner { json(body) }.topUps.create(main, topUps.newOrder())
                assertEquals(PartnerReply.Unknown, reply, body)
            }
        }

    @Test
    fun `what never left is not sent, what may have left is unknown, a clear no is a refusal`() =
        runTest {
            each({ throw ConnectException("refused") }) { name, reply ->
                assertEquals(PartnerReply.NotSent, reply, name)
            }
            val lost = listOf(HttpRequestTimeoutException("https://x", 30_000), IOException("Connection reset"))
            for (failure in lost) {
                each({ throw failure }) { name, reply -> assertEquals(PartnerReply.Unknown, reply, name) }
            }
            for (status in listOf(302, 408, 429, 500, 503)) {
                each({ json("{}", status) }) { name, reply -> assertEquals(PartnerReply.Unknown, reply, name) }
            }
            each({ json("""{"errorCode":"AMOUNT_ABOVE_MAXIMUM"}""", 400) }) { name, reply ->
                assertEquals(PartnerReply.Refused(PartnerRefusal.ABOVE_MAXIMUM), reply, name)
            }
        }

    @Test
    fun `without keys, on the test network, off the route or for a foreign number, nothing is sent`() =
        runTest {
            for (call in calls.values) assertEquals(PartnerReply.NotSent, call(FonbnkPartner(null).topUps))
            val clients = FakeHttpClients { json("{}") }
            val partner = samples.partner(clients).topUps
            val test = Network.TESTNET
            assertEquals(PartnerReply.NotSent, partner.create(test, topUps.newOrder()))
            assertEquals(PartnerReply.NotSent, partner.prompt(test, "o"))
            assertEquals(PartnerReply.NotSent, partner.confirm(test, "o"))
            assertEquals(PartnerReply.NotSent, partner.cancel(test, "o"))
            val elsewhere = topUps.pay650.copy(route = samples.route.copy(carrier = null))
            assertEquals(PartnerReply.NotSent, partner.create(main, topUps.newOrder(ask = elsewhere)))
            assertEquals(PartnerReply.NotSent, partner.create(main, topUps.newOrder(payer = "+256700000001")))
            assertTrue(clients.requests.isEmpty())
        }

    @Test
    fun `nothing about the person, the money or the keys is ever logged or printed`() =
        runTest {
            val quoting = """{"message":"${samples.EMAIL} 254700000001","errorCode":"${samples.EMAIL}"}"""
            val answers = mutableListOf<PartnerReply<TopUpOrder>>()
            val logs =
                samples.logsOf {
                    for (call in calls.values) {
                        call(samples.partner { json(quoting, 400) }.topUps)
                        call(samples.partner { json(quoting, 500) }.topUps)
                        call(samples.partner { json(quoting) }.topUps)
                        call(samples.partner { throw IOException(quoting) }.topUps)
                        answers += call(samples.partner { json(topUps.created()) }.topUps)
                    }
                }
            assertTrue("create_top_up" in logs && "prompt_top_up" in logs, logs)
            val body = readOrNull(CreateTopUpReply.serializer(), topUps.created())
            val printed = "$logs $answers ${topUps.newOrder()} $body"
            val secrets =
                listOf("example.com", "254700000001", samples.IP, samples.WALLET, "4.85", samples.API_SECRET, "650")
            for (secret in secrets) assertFalse(secret in printed, "'$secret' in:\n$printed")
            assertNull(body?.quoteUsed.takeIf { it == false })
        }
}
