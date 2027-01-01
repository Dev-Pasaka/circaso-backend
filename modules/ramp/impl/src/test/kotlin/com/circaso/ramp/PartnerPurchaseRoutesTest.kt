package com.circaso.ramp

import com.circaso.payments.api.PaymentErrorCodes
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.RampState
import com.circaso.ramp.presentation.controllers.partnerPurchaseController
import com.circaso.ramp.presentation.controllers.rampController
import com.circaso.ramp.presentation.dto.AmountDto
import com.circaso.ramp.presentation.dto.MpesaCodeRequest
import com.circaso.ramp.presentation.dto.OrderResponse
import com.circaso.ramp.presentation.dto.QuoteRequest
import com.circaso.ramp.presentation.dto.QuoteResponse
import com.circaso.ramp.presentation.dto.RampStatusResponse
import com.circaso.ramp.presentation.dto.StartOnRampRequest
import com.circaso.shared.CircasoJson
import com.circaso.shared.DeviceId
import com.circaso.shared.Network
import com.circaso.shared.Scope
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
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Buying through a payment partner on the app's routes (2027-01-01), as `docs/mobile-integration.md` has it. */
class PartnerPurchaseRoutesTest {
    private val ramp = Harness()
    private val payments = FakeTopUps(ramp.amina).also { ramp.partnerTopUps = it }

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
                        rampController(ramp.rampService())
                        partnerPurchaseController(ramp.partnerPurchaseService)
                    }
                }
            }
            test()
        }

    private suspend fun ApplicationTestBuilder.read(path: String): HttpResponse =
        client.get("/v1/ramp$path") { header("X-Wallet-Network", "TESTNET") }

    private suspend fun ApplicationTestBuilder.tap(path: String): HttpResponse =
        client.post("/v1/ramp$path") { header("X-Wallet-Network", "TESTNET") }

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

    private suspend fun ApplicationTestBuilder.quote(acceptsPartner: Boolean = true): HttpResponse {
        val ask =
            QuoteRequest("ON_RAMP", "BASE-SEPOLIA", AmountDto(amount = "1300"), acceptsPartner = acceptsPartner)
        return send("/quotes", QuoteRequest.serializer(), ask)
    }

    private suspend fun ApplicationTestBuilder.buy(quoteId: String, phone: String? = null): HttpResponse =
        send("/onramp/orders", StartOnRampRequest.serializer(), StartOnRampRequest(quoteId, phone))

    private suspend fun ApplicationTestBuilder.status() = read("").data(RampStatusResponse.serializer())

    @Test
    fun `R1 says who sells, the live limits and whether anything known stands in the way`() =
        app {
            val onRamp = assertNotNull(status().onRamp)
            assertEquals(Triple("PARTNER", true, true), Triple(onRamp.route, onRamp.open, onRamp.canBuy))
            val limits = assertNotNull(onRamp.partner?.limits)
            assertEquals(
                listOf("200", "60000", "1"),
                listOf(limits.payMin, limits.payMax, limits.payStep).map { it?.amount },
            )

            payments.canBuy = false
            assertEquals(false, status().onRamp?.canBuy)
            payments.canBuy = true
            payments.limits = null
            val down = status()
            assertNull(down.onRamp?.partner?.limits)
            assertEquals(listOf(false, false), listOf(down.canTrade, down.onRamp?.canBuy), "no merchant instead")

            payments.isOpen = false
            val merchants = assertNotNull(status().onRamp)
            assertEquals("MERCHANT" to null, merchants.route to merchants.partner)
        }

    @Test
    fun `R1 names a purchase that ended unsettled, on either route, but not beside an open order`() =
        app {
            assertNull(status().onRamp?.unsettledOrder)
            val ended = payments.order("EXPIRED").also { payments.unsettled = it }

            val shown = assertNotNull(status().onRamp?.unsettledOrder)
            assertEquals(ended.orderId.toString(), shown.orderId)
            assertEquals(Triple("EXPIRED", "UNKNOWN", "1300"), Triple(shown.state, shown.charge, shown.pay.amount))
            assertEquals(ended.createdAt.toString(), shown.createdAt)
            assertEquals(true, status().onRamp?.canBuy, "it stops nothing")

            payments.isOpen = false
            assertEquals(shown, status().onRamp?.unsettledOrder, "the money is no less open with the merchants")
            ramp.cashOut = FakeCashOut(ramp.amina).also { it.orders += it.order("AWAITING_TRANSFER") }
            assertNull(status().onRamp?.unsettledOrder)
        }

    @Test
    fun `R1 answers somebody who can only buy from the partner, and nobody else`() =
        app {
            ramp.settingsRows.set(Network.TESTNET) { it.copy(state = RampState.OFF) }
            ramp.book.invalidate()
            val open = status()
            assertTrue(open.onRamp?.canBuy == true)
            assertFalse(open.canTrade, "the older field is about merchants")
            payments.isOpen = false
            assertEquals(403 to "ramp.unavailable", read("").failure())
        }

    @Test
    fun `R2 gives the partner's price to an app that can take it, and a merchant's only to other people`() =
        app {
            val quote = quote().data(QuoteResponse.serializer())
            assertEquals(Triple("PARTNER", "Fonbnk", "130.260522"), Triple(quote.route, quote.partnerName, quote.rate))
            assertEquals("1300" to "9.98", quote.pay.amount to quote.receive.amount)
            assertEquals("0" to "0", quote.fee.amount to quote.providerFee?.amount)
            assertEquals("+254 7•• ••• 678", quote.maskedPhone)
            assertEquals(
                130_000L,
                payments.asked
                    .single()
                    .pay
                    ?.amountMinor,
            )

            assertEquals(502 to "ramp.partner_unavailable", quote(acceptsPartner = false).failure())
            payments.isOpen = false
            for (accepts in listOf(true, false)) {
                val merchants = quote(accepts).data(QuoteResponse.serializer())
                assertEquals("MERCHANT" to null, merchants.route to merchants.maskedPhone)
            }
            assertEquals(1, payments.asked.size)
        }

    @Test
    fun `nobody on the partner's route gets a merchant's price, whatever the partner answers`() =
        app {
            val words =
                mapOf(
                    PaymentErrorCodes.PARTNER_UNAVAILABLE to (502 to "ramp.partner_unavailable"),
                    PaymentErrorCodes.PARTNER_KYC_REQUIRED to (403 to "ramp.partner_kyc_required"),
                    PaymentErrorCodes.PARTNER_KYC_REFUSED to (403 to "ramp.partner_kyc_refused"),
                    PaymentErrorCodes.LIMIT_EXCEEDED to (400 to "ramp.limit_exceeded"),
                    PaymentErrorCodes.PHONE_UNSUPPORTED to (400 to "ramp.phone_unsupported"),
                    PaymentErrorCodes.BLOCKED to (403 to "ramp.blocked"),
                )
            for ((code, expected) in words) {
                payments.refusal = code
                assertEquals(expected, quote().failure())
            }
        }

    @Test
    fun `a merchant's price from before the switch buys nothing any more, but finds the order it made`() =
        app {
            payments.isOpen = false
            val (used, unused) = List(2) { quote().data(QuoteResponse.serializer()).quoteId }
            val bought = buy(used, "+254712345678").data(OrderResponse.serializer())
            payments.isOpen = true
            assertEquals(409 to "ramp.quote_expired", buy(unused, "+254712345678").failure())
            assertEquals(bought.orderId, buy(used, "+254712345678").data(OrderResponse.serializer()).orderId)
            assertTrue(payments.started.isEmpty())
        }

    @Test
    fun `R3 orders from the partner without a phone, and never falls back to a merchant`() =
        app {
            val quoteId = quote().data(QuoteResponse.serializer()).quoteId
            val order = buy(quoteId, phone = "+254700000099").data(OrderResponse.serializer())
            assertEquals("203.0.113.9", payments.started.single().ipAddress)
            assertEquals(listOf("PARTNER", "ON_RAMP", "NONE"), listOf(order.route, order.direction, order.charge))
            assertEquals(true, order.actions?.sendPrompt)
            assertEquals(order, read("/orders/${order.orderId}").data(OrderResponse.serializer()))
            assertEquals(false, order.actions?.noPrompt)
            payments.orders.replaceAll { it.copy(actions = it.actions.copy(sendPrompt = false, noPrompt = true)) }
            val stuck = read("/orders/${order.orderId}").data(OrderResponse.serializer())
            assertEquals(true, stuck.actions?.noPrompt)

            val words =
                mapOf(
                    PaymentErrorCodes.PARTNER_UNAVAILABLE to (502 to "ramp.partner_unavailable"),
                    PaymentErrorCodes.PARTNER_KYC_REQUIRED to (403 to "ramp.partner_kyc_required"),
                    PaymentErrorCodes.PRICE_CHANGED to (409 to "ramp.price_changed"),
                    PaymentErrorCodes.QUOTE_EXPIRED to (409 to "ramp.quote_expired"),
                    PaymentErrorCodes.ORDER_IN_PROGRESS to (409 to "ramp.order_in_progress"),
                )
            for ((code, expected) in words) {
                payments.refusal = code
                assertEquals(expected, buy(quoteId).failure())
            }
            val others = UUID.randomUUID().also { payments.othersQuotes += it }
            assertEquals(404 to "ramp.quote_not_found", buy("$others").failure())
            assertTrue(ramp.orders.rows.isEmpty(), "no merchant was asked")
        }

    @Test
    fun `a merchant's purchase needs its phone as before`() =
        app {
            payments.isOpen = false
            val quoteId = quote().data(QuoteResponse.serializer()).quoteId
            assertEquals(400 to "request.malformed", buy(quoteId).failure())
            assertEquals(400 to "request.malformed", buy(quoteId, "0712").failure())
            assertTrue(payments.started.isEmpty())
        }

    @Test
    fun `the prompt, the confirmation, the code and the cancel reach the partner's order only`() =
        app {
            val open = payments.order("AWAITING_PAYMENT").also { payments.orders += it }
            val path = "/orders/${open.orderId}"
            assertEquals("AWAITING_PAYMENT", tap("$path/prompt").data(OrderResponse.serializer()).state)
            assertEquals("CHECKING", tap("$path/confirm").data(OrderResponse.serializer()).state)
            val code = send("$path/mpesa-code", MpesaCodeRequest.serializer(), MpesaCodeRequest("QWE1234567"))
            assertEquals("CHECKING", code.data(OrderResponse.serializer()).state)
            assertEquals("CANCELLED", tap("$path/cancel").data(OrderResponse.serializer()).state)
            assertEquals(listOf("prompt", "confirm", "code QWE1234567", "cancel"), payments.sent)

            val merchants = ramp.completed()
            for (order in listOf(merchants.orderId.toString(), UUID.randomUUID().toString())) {
                assertEquals(404 to "ramp.order_not_found", tap("/orders/$order/prompt").failure())
                assertEquals(404 to "ramp.order_not_found", tap("/orders/$order/confirm").failure())
            }
            val refusals =
                mapOf(
                    PaymentErrorCodes.PROMPT_NOT_AVAILABLE to "ramp.prompt_not_available",
                    PaymentErrorCodes.CONFIRM_NOT_AVAILABLE to "ramp.confirm_not_available",
                    PaymentErrorCodes.MPESA_CODE_NOT_NEEDED to "ramp.mpesa_code_not_needed",
                    PaymentErrorCodes.ORDER_NOT_CANCELLABLE to "ramp.order_not_cancellable",
                )
            for ((refusal, expected) in refusals) {
                payments.refusal = refusal
                assertEquals(409 to expected, tap("$path/prompt").failure())
            }
            payments.refusal = PaymentErrorCodes.MPESA_CODE_INVALID
            assertEquals(400 to "ramp.mpesa_code_invalid", tap("$path/prompt").failure())
        }

    @Test
    fun `R5 has purchases through the partner among the others`() =
        runTest {
            val merchants = ramp.completed()
            val partners =
                payments
                    .order(
                        "COMPLETED",
                        merchants.createdAt.plusSeconds(60),
                    ).also { payments.orders += it }
            val first = ramp.listOrders(ramp.amina, Network.TESTNET, 1, null).getOrNull().orEmpty()
            assertEquals(listOf(partners.orderId), first.map { it.id })
            val cursor = PageCursor(first.single().createdAt, first.single().id)
            val second = ramp.listOrders(ramp.amina, Network.TESTNET, 1, cursor).getOrNull().orEmpty()
            assertEquals(listOf(merchants.orderId.value), second.map { it.id })
        }

    @Test
    fun `a move and the question whether they paid are told with the ramp's frame`() =
        runTest {
            val order = payments.order("AWAITING_PAYMENT")
            ramp.partnerPurchaseService.moved(order)
            ramp.partnerPurchaseService.didYouPay(order)
            assertEquals(listOf("AWAITING_PAYMENT", "AWAITING_PAYMENT?"), ramp.frames.purchases)
        }
}
