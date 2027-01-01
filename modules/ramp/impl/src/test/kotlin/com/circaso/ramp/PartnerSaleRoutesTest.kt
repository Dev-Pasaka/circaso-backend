package com.circaso.ramp

import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.api.PaymentErrorCodes
import com.circaso.ramp.api.QuoteId
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.RampState
import com.circaso.ramp.presentation.controllers.partnerConsentController
import com.circaso.ramp.presentation.controllers.rampController
import com.circaso.ramp.presentation.dto.AmountDto
import com.circaso.ramp.presentation.dto.ConsentRequest
import com.circaso.ramp.presentation.dto.ConsentResponse
import com.circaso.ramp.presentation.dto.OrderResponse
import com.circaso.ramp.presentation.dto.QuoteRequest
import com.circaso.ramp.presentation.dto.QuoteResponse
import com.circaso.ramp.presentation.dto.RampStatusResponse
import com.circaso.ramp.presentation.dto.StartOffRampRequest
import com.circaso.ramp.presentation.services.RampService
import com.circaso.shared.CircasoJson
import com.circaso.shared.DeviceId
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.Scope
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import com.circaso.web.CallPrincipal
import com.circaso.web.CallPrincipalKey
import com.circaso.web.installJson
import com.circaso.web.installRequestId
import com.circaso.web.installStatusPages
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Selling through a payment partner on the app's routes (E3, decision 2026-12-31), as `docs/mobile-integration.md` has
 * it: the same routes and words, never a merchant for somebody on that route, and nothing changed for anybody else.
 */
class PartnerSaleRoutesTest {
    private val ramp = Harness()
    private val payments = FakeCashOut(ramp.amina).also { ramp.cashOut = it }
    private val service =
        RampService(
            ramp.status,
            ramp.createQuote,
            ramp.startOnRamp,
            ramp.getOrder,
            ramp.listOrders,
            ramp.cancelOrder,
            ramp.startKyc,
            ramp.getKyc,
            ramp.startOffRamp,
            ramp.quotePartnerSale,
            ramp.startPartnerSale,
            ramp.getPartnerSale,
            ramp.cancelPartnerSale,
        )

    private fun errorCode(result: Resource<*>): String = assertIs<Resource.Error>(result).error.code

    private fun app(test: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                installRequestId()
                installJson()
                installStatusPages()
                intercept(ApplicationCallPipeline.Plugins) {
                    call.attributes.put(
                        CallPrincipalKey,
                        CallPrincipal(ramp.amina, DeviceId.new(), UUID.randomUUID(), Scope.APP),
                    )
                }
                routing {
                    route("/v1") {
                        rampController(service)
                        partnerConsentController(ramp.partnerSaleService)
                    }
                }
            }
            test()
        }

    private suspend fun ApplicationTestBuilder.read(path: String): HttpResponse =
        client.get("/v1/ramp$path") { header("X-Wallet-Network", "TESTNET") }

    private suspend fun <T> ApplicationTestBuilder.send(
        path: String,
        serializer: KSerializer<T>,
        body: T,
    ): HttpResponse =
        client.post("/v1/ramp$path") {
            contentType(ContentType.Application.Json)
            header("X-Wallet-Network", "TESTNET")
            header("CF-Connecting-IP", "203.0.113.9")
            setBody(CircasoJson.encodeToString(serializer, body))
        }

    private suspend fun HttpResponse.envelope(): JsonObject = CircasoJson.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun <T> HttpResponse.data(serializer: KSerializer<T>): T {
        assertEquals(200, status.value, bodyAsText())
        return CircasoJson.decodeFromJsonElement(serializer, envelope().getValue("data"))
    }

    private suspend fun HttpResponse.failure(): Pair<Int, String> =
        status.value to envelope().getValue("code").jsonPrimitive.content

    private suspend fun ApplicationTestBuilder.quote(phone: String? = ramp.phone.e164): HttpResponse =
        send(
            "/quotes",
            QuoteRequest.serializer(),
            QuoteRequest("OFF_RAMP", "BASE-SEPOLIA", fiat = AmountDto(amount = "1269"), phone = phone),
        )

    private suspend fun ApplicationTestBuilder.sell(quoteId: String): HttpResponse =
        send("/offramp/orders", StartOffRampRequest.serializer(), StartOffRampRequest(quoteId, ramp.phone.e164))

    @Test
    fun `R1 says who pays, its live limits and what is still missing, and an older app sees no selling`() =
        app {
            val closed = read("").data(RampStatusResponse.serializer())
            val offRamp = assertNotNull(closed.offRamp)
            assertEquals("PARTNER", offRamp.route)
            assertEquals("Fonbnk", offRamp.partner?.name)
            assertEquals("120" to "150000", offRamp.limits.minOrder.amount to offRamp.limits.maxOrder.amount)
            assertTrue(offRamp.open && offRamp.merchantOnline)
            assertTrue(assertNotNull(offRamp.partner).consent.required)
            assertFalse(offRamp.canSell || closed.offRampAvailable, "not before the person agreed")

            payments.agreedAt = FakeCashOut.LATER
            assertTrue(read("").data(RampStatusResponse.serializer()).offRampAvailable)
            payments.isEmailConfirmed = false
            assertFalse(read("").data(RampStatusResponse.serializer()).offRampAvailable)

            payments.limits = null
            val down = assertNotNull(read("").data(RampStatusResponse.serializer()).offRamp)
            assertEquals(false to "0", down.merchantOnline to down.limits.maxOrder.amount)
            assertNull(down.partner?.limits)
        }

    @Test
    fun `R1 answers with buying off and no merchant selling, and shows a partner's open order`() =
        app {
            ramp.settingsRows.set(Network.TESTNET) {
                it.copy(state = RampState.OFF)
            }
            ramp.book.invalidate()
            val open = payments.order("AWAITING_TRANSFER").also { payments.orders += it }
            assertEquals(open.orderId.toString(), read("").data(RampStatusResponse.serializer()).openOrderId)
            payments.isOpen = false
            assertEquals(403 to "ramp.unavailable", read("").failure())
        }

    @Test
    fun `R2 gives a price that adds up, with the partner's fees apart and nothing added`() =
        app {
            val quote = quote().data(QuoteResponse.serializer())
            assertEquals(Triple("PARTNER", "Fonbnk", "126.9"), Triple(quote.route, quote.partnerName, quote.rate))
            assertEquals("10" to "1269", quote.pay.amount to quote.receive.amount)
            assertEquals(
                BigDecimal(quote.receive.amount).compareTo(BigDecimal(quote.pay.amount) * BigDecimal(quote.rate)),
                0,
            )
            assertEquals(quote.receive, quote.worth)
            assertEquals("0" to "0", quote.fee.amount to quote.providerFee?.amount)
            assertEquals(listOf("KES" to "13", "USDC" to "0.1"), quote.partnerFees.map { it.unit to it.amount })
            assertEquals(ramp.phone, payments.asked.single().phone)

            quote(phone = "0712345678")
            assertNull(payments.asked.last().phone, "not a number: payments says which are paid")
        }

    @Test
    fun `R7 hands the partner the caller's address and answers what to pay, R4 and R6 find the order`() =
        app {
            val quoteId = quote().data(QuoteResponse.serializer()).quoteId
            val order = sell(quoteId).data(OrderResponse.serializer())
            assertEquals("203.0.113.9", payments.started.single().ipAddress)
            assertEquals("0xpartner" to "10000000", order.deposit?.address to order.deposit?.amountMinor)
            assertEquals(
                listOf("PARTNER", "Fonbnk", "Circaso"),
                listOf(order.route, order.partnerName, order.merchantName),
            )
            assertEquals(order, read("/orders/${order.orderId}").data(OrderResponse.serializer()))
            assertTrue(ramp.orders.rows.isEmpty(), "no merchant was asked")

            val cancelled =
                client.post(
                    "/v1/ramp/orders/${order.orderId}/cancel",
                ) { header("X-Wallet-Network", "TESTNET") }
            assertEquals("CANCELLED", cancelled.data(OrderResponse.serializer()).state)
        }

    @Test
    fun `payments' refusals come out in the words the app knows`() =
        app {
            val quoteId = quote().data(QuoteResponse.serializer()).quoteId
            val words =
                mapOf(
                    PaymentErrorCodes.CONSENT_REQUIRED to (403 to "ramp.consent_required"),
                    PaymentErrorCodes.EMAIL_UNCONFIRMED to (403 to "ramp.email_unconfirmed"),
                    PaymentErrorCodes.PRICE_CHANGED to (409 to "ramp.price_changed"),
                    PaymentErrorCodes.PARTNER_UNAVAILABLE to (502 to "ramp.partner_unavailable"),
                    PaymentErrorCodes.LIMIT_EXCEEDED to (400 to "ramp.limit_exceeded"),
                    PaymentErrorCodes.PHONE_UNSUPPORTED to (400 to "ramp.phone_unsupported"),
                    PaymentErrorCodes.UNAVAILABLE to (409 to "ramp.offramp_unavailable"),
                    PaymentErrorCodes.QUOTE_EXPIRED to (409 to "ramp.quote_expired"),
                    PaymentErrorCodes.BLOCKED to (403 to "ramp.blocked"),
                )
            for ((code, expected) in words) {
                payments.refusal = code
                assertEquals(expected, sell(quoteId).failure())
            }
            payments.refusal = PaymentErrorCodes.LIMIT_EXCEEDED
            assertEquals(
                "payments' own words",
                quote()
                    .envelope()
                    .getValue("message")
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `R10 shows the wording and records the version that was read`() =
        app {
            assertTrue(read("/offramp/consent").data(ConsentResponse.serializer()).required)
            val agreed =
                send("/offramp/consent", ConsentRequest.serializer(), ConsentRequest(FakeCashOut.VERSION))
                    .data(ConsentResponse.serializer())
            assertEquals(false to listOf("EMAIL"), agreed.required to agreed.shares)
            assertNotNull(agreed.agreedAt)
            val old = send("/offramp/consent", ConsentRequest.serializer(), ConsentRequest("2020-01-01"))
            assertEquals(409 to "ramp.consent_outdated", old.failure())
            ramp.cashOut = null
            assertEquals(409 to "ramp.offramp_unavailable", read("/offramp/consent").failure())
        }

    @Test
    fun `somebody on the partner route never gets a merchant, and everybody else always does`() =
        app {
            ramp.openSelling()
            payments.isOpen = false
            val merchants = quote().data(QuoteResponse.serializer())
            assertEquals("MERCHANT" to null, merchants.route to merchants.partnerName)
            assertTrue(merchants.partnerFees.isEmpty())
            val second = quote().data(QuoteResponse.serializer())
            val order = sell(merchants.quoteId).data(OrderResponse.serializer())
            assertEquals("MERCHANT", order.route)

            payments.isOpen = true
            assertEquals(order.orderId, sell(merchants.quoteId).data(OrderResponse.serializer()).orderId, "a retry")
            assertEquals(409 to "ramp.quote_expired", sell(second.quoteId).failure())
            assertEquals("MERCHANT", read("/orders/${order.orderId}").data(OrderResponse.serializer()).route)
        }

    @Test
    fun `R7 answers a price nobody has as expired and somebody else's as not found, like a merchant's`() =
        app {
            ramp.openSelling()
            val theirs = UUID.randomUUID().also { payments.othersQuotes += it }
            payments.isOpen = false
            val quoted = quote().data(QuoteResponse.serializer()).quoteId
            val id = QuoteId(UUID.fromString(quoted))
            ramp.quotes.rows[id] =
                ramp.quotes.rows
                    .getValue(id)
                    .copy(userId = UserId.new())
            for (isOpen in listOf(false, true)) {
                payments.isOpen = isOpen
                assertEquals(409 to "ramp.quote_expired", sell(UUID.randomUUID().toString()).failure())
                assertEquals(404 to "ramp.quote_not_found", sell(theirs.toString()).failure())
                assertEquals(404 to "ramp.quote_not_found", sell(quoted).failure())
            }
            assertTrue(payments.started.isEmpty())
        }

    @Test
    fun `an open order with a partner stands in the way of one with a merchant, either way of trading`() =
        runTest {
            ramp.openSelling()
            payments.isOpen = false
            payments.orders += payments.order("AWAITING_TRANSFER")
            assertEquals("ramp.order_in_progress", errorCode(ramp.sell()))
            assertEquals("ramp.order_in_progress", errorCode(ramp.buy()))
        }

    @Test
    fun `R5 has both kinds, newest first, and no order is skipped between pages`() =
        runTest {
            val start = ramp.clock.instant()
            val merchants =
                List(2) {
                    ramp.completed().also { ramp.clock.advance(600) }
                }
            val partners = List(3) { payments.order("COMPLETED", start.plusSeconds(60L + 420L * it)) }
            payments.orders += partners
            val all = (merchants.map { it.createdAt to it.orderId.value } + partners.map { it.createdAt to it.orderId })
            val expected = all.sortedByDescending { it.first }.map { it.second }

            val seen = mutableListOf<UUID>()
            var cursor: PageCursor? = null
            do {
                val page = ramp.listOrders(ramp.amina, Network.TESTNET, 2, cursor).getOrNull().orEmpty()
                seen += page.map { it.id }
                cursor = page.lastOrNull()?.let { PageCursor(it.createdAt, it.id) }
            } while (page.size == 2)
            assertEquals(expected, seen)
        }

    @Test
    fun `a transfer for a partner's order is no stranger's, and a move is told with the ramp's frame`() =
        runTest {
            val order = payments.order("FUNDED").also { payments.orders += it }
            ramp.saleTransfer(order.orderId, UUID.randomUUID())
            assertTrue(ramp.alerts.stuck.isEmpty())
            ramp.saleTransfer(UUID.randomUUID(), UUID.randomUUID())
            assertEquals(1, ramp.alerts.stuck.size)

            ramp.partnerSaleService.moved(order)
            assertEquals(listOf("FUNDED"), ramp.frames.sales)
        }

    @Test
    fun `payments learns who may trade from the ramp's own gate`() =
        runTest {
            assertEquals(CashOutStanding.CLEAR, ramp.partnerSaleService.standing(ramp.amina, Network.TESTNET))
            ramp.requireKyc()
            assertEquals(CashOutStanding.KYC_REQUIRED, ramp.partnerSaleService.standing(ramp.amina, Network.TESTNET))
            assertFalse(ramp.partnerSaleService.hasMerchantOrder(UserId.new()))
        }
}
