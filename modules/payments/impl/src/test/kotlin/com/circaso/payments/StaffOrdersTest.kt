package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.payments.CashOutHarness.Companion.ADDRESS
import com.circaso.payments.CashOutHarness.Companion.NETWORK
import com.circaso.payments.CashOutHarness.Companion.PAY
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.usecases.CheckCashOutNow
import com.circaso.payments.domain.usecases.CompareCashOuts
import com.circaso.payments.domain.usecases.GetStaffCashOut
import com.circaso.payments.domain.usecases.ListStaffCashOuts
import com.circaso.payments.presentation.api.PaymentOrdersAdminImpl
import com.circaso.payments.presentation.services.PaymentOrdersAdminService
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What staff see and may ask of people's cash-outs, and the regular comparison with the partner's records. */
class StaffOrdersTest {
    private val harness = CashOutHarness()
    private val staff =
        PaymentOrdersAdminImpl(
            PaymentOrdersAdminService(
                ListStaffCashOuts(harness.orders),
                GetStaffCashOut(harness.orders, harness.callRows),
                CheckCashOutNow(harness.orders, harness.clock),
            ),
        )
    private val compare = aServer()

    /** The comparison as one server has it, with nothing said yet. */
    private fun aServer() =
        CompareCashOuts(
            orders = harness.orders,
            partners = FakePartners("acme" to harness.partner),
            wallets = harness.wallets,
            alerts = harness.alerts,
            clock = harness.clock,
        )

    @BeforeTest
    fun clean() = runBlocking { harness.reset() }

    private suspend fun completed(): CashOut {
        val order = harness.paid(harness.opened())
        harness.partnerSays(PartnerOrderStatus.COMPLETED) { it.copy(payoutReference = "SGH7XYZ123") }
        harness.later(Duration.ofMinutes(1))
        return harness.row(order).also { assertEquals(CashOutState.COMPLETED, it.state) }
    }

    /** What one comparison says to staff. */
    private suspend fun said(): List<String> {
        harness.alerts.lines.clear()
        compare()
        return harness.alerts.lines.toList()
    }

    private fun changed(change: (PartnerOrder) -> PartnerOrder) =
        harness.partnerSays(PartnerOrderStatus.COMPLETED, change)

    @Test
    fun `staff see the orders with the money that is out, and one order's whole story`() =
        runBlocking {
            completed()
            val order = harness.paid(harness.opened())
            val page = assertNotNull(staff.orders(NETWORK, emptySet(), 50, null).getOrNull())
            assertEquals(listOf("FUNDED", "COMPLETED"), page.orders.map { it.state })
            assertEquals(1 to PAY, page.ordersAtRisk to page.atRisk)
            assertEquals(
                1,
                staff
                    .orders(NETWORK, setOf("COMPLETED"), 50, null)
                    .getOrNull()
                    ?.orders
                    ?.size,
            )
            assertIs<Resource.Error>(staff.orders(NETWORK, setOf("PAID"), 50, null))

            val story = assertNotNull(staff.order(order.orderId.value).getOrNull())
            assertEquals("CREATING" to null, story.events.first().to to story.events.first().from)
            assertEquals(listOf("CREATE_ORDER", "CONFIRM_DEPOSIT"), story.calls.map { it.kind })
            assertTrue("678" in story.order.maskedDestination && "712345678" !in story.toString())
            assertEquals(PaymentsError.OrderNotFound, assertIs<Resource.Error>(staff.order(UUID.randomUUID())).error)
        }

    @Test
    fun `check now has the job look at once, sends nothing twice, and an order that is over is refused`() =
        runBlocking {
            val order = harness.paid(harness.opened())
            harness.clock.pass(Duration.ofHours(80))
            harness.sweep()
            harness.partnerSays(PartnerOrderStatus.COMPLETED)
            harness.clock.pass(Duration.ofSeconds(1))
            assertEquals(0, harness.sweep(), "its own next look is an hour away")
            assertNotNull(staff.checkNow(order.orderId.value).getOrNull())
            assertEquals(1, harness.sweep())
            assertEquals(CashOutState.COMPLETED, harness.row(order).state)
            assertEquals(1, harness.partner.posts.count { it.startsWith("confirm") })
            val over = assertIs<Resource.Error>(staff.checkNow(order.orderId.value))
            assertEquals("payments.order_over", over.error.code)
        }

    @Test
    fun `an order both sides agree on is compared in silence, and each difference is told once`() =
        runBlocking {
            val order = completed()
            assertEquals(emptyList(), said())

            changed { it.copy(receive = FakePaymentPartner.kes(128_900)) }
            assertEquals(listOf("DIFFERS receive"), said())
            assertEquals(emptyList(), said(), "not every run")
            changed { it.copy(pay = FakePaymentPartner.usdc(9_000_000)) }
            assertEquals(listOf("DIFFERS pay"), said())
            changed { it.copy(depositTxHash = "0xanother") }
            assertEquals(listOf("DIFFERS deposit_hash"), said())
            changed { it.copy(depositAddress = ADDRESS) }
            assertEquals(listOf("DIFFERS deposit_address"), said())
            changed { it.copy(reference = "another") }
            assertEquals(listOf("DIFFERS reference"), said())
            harness.partnerSays(PartnerOrderStatus.REFUNDED)
            assertEquals(listOf("DIFFERS status"), said())
            harness.partner.found = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.NO_SUCH_ORDER))
            assertEquals(listOf("DIFFERS missing_at_partner"), said())
            harness.partner.found = Resource.error(IntegrationError.Unavailable("acme"))
            assertEquals(emptyList(), said(), "not known, so not said")

            harness.partnerSays(PartnerOrderStatus.COMPLETED)
            harness.wallets.transfers.clear()
            assertEquals(listOf("DIFFERS payment_missing"), said())
            assertEquals(order, harness.row(order), "it never moves an order")
        }

    @Test
    fun `money still out after a day is told, also when the order is weeks old`() =
        runBlocking {
            harness.paid(harness.opened())
            assertEquals(emptyList(), said())
            harness.clock.pass(Duration.ofHours(25))
            assertEquals(listOf("DIFFERS unfinished"), said())

            harness.clock.pass(Duration.ofDays(20))
            harness.alerts.lines.clear()
            assertEquals(1, aServer()())
            assertEquals(listOf("DIFFERS unfinished"), harness.alerts.lines.toList())
        }

    @Test
    fun `an order that ended here unpaid but has USDC at the partner is told, and one it never got is expected`() =
        runBlocking {
            harness.partner.creating = { asked ->
                PartnerReply.Accepted(harness.made(asked.reference).copy(depositAmount = FakePaymentPartner.usdc(1)))
            }
            harness.start(harness.startOf(harness.quoted().quoteId))
            harness.partnerSays(PartnerOrderStatus.AWAITING_DEPOSIT)
            assertEquals(emptyList(), said())
            harness.partnerSays(PartnerOrderStatus.CHECKING_DEPOSIT)
            assertEquals(listOf("DIFFERS paid_at_partner"), said())
        }

    @Test
    fun `USDC the partner sees before our wallet does is nothing to tell while the order still waits`() =
        runBlocking {
            harness.opened()
            harness.partnerSays(PartnerOrderStatus.CHECKING_DEPOSIT)
            assertEquals(emptyList(), said())
        }
}
