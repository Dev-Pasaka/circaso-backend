package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.OneTimeCode
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.PartnerCheck
import com.circaso.payments.domain.models.RouteClosure
import com.circaso.payments.domain.models.TopUpCheck
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.usecases.CheckPartner
import com.circaso.payments.domain.usecases.CheckTopUpNow
import com.circaso.payments.domain.usecases.GetStaffTopUp
import com.circaso.payments.domain.usecases.ListStaffTopUps
import com.circaso.payments.presentation.api.TopUpOrdersAdminImpl
import com.circaso.payments.presentation.services.TopUpOrdersAdminService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What staff see of top-ups, and of a partner's ways in before the first one. */
class TopUpStaffTest {
    private val h = TopUpHarness()
    private val staff =
        TopUpOrdersAdminImpl(
            TopUpOrdersAdminService(
                ListStaffTopUps(h.orders),
                GetStaffTopUp(h.orders, h.callRows),
                CheckTopUpNow(h.orders, h.clock),
            ),
        )

    @BeforeTest
    fun prepare() = runBlocking { h.reset() }

    private suspend fun page(states: Set<String> = emptySet(), saidPaid: Boolean = false) =
        assertNotNull(staff.orders(TopUpHarness.NETWORK, states, saidPaid, 50, null).getOrNull())

    @Test
    fun `an order says what was sent, what the partner has and that the wallet saw it`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.confirm(h.person, order.orderId.value)
            h.says(PartnerOrderStatus.PAYING_OUT)
            h.later(Duration.ofSeconds(10))
            assertEquals(1 to TopUpHarness.PAY, page().ordersAtRisk to page().atRisk)

            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = "0xfeed") }
            h.later(Duration.ofSeconds(10))
            assertEquals(0, page().ordersAtRisk)
            assertNull(page().orders.single().walletTransferId)
            h.lands("0xfeed")
            h.later(Duration.ofSeconds(10))

            val detail = assertNotNull(staff.order(order.orderId.value).getOrNull())
            assertNotNull(detail.order.walletTransferId)
            assertEquals(
                listOf("CREATE_TOP_UP" to null, "PROMPT_TOP_UP" to 1, "CONFIRM_TOP_UP" to null),
                detail.calls.map { it.kind to it.attempt },
            )
            assertEquals("COMPLETED", detail.events.last().to)
        }

    @Test
    fun `said paid lists every order without the partner's final word, whatever its age, and nothing else`() =
        runBlocking<Unit> {
            val late = h.prompted()
            h.confirm(h.person, late.orderId.value)
            h.says(PartnerOrderStatus.EXPIRED)
            h.later(Duration.ofMinutes(1))
            h.clock.pass(Duration.ofDays(60))
            h.allow(3)
            val done = h.prompted()
            h.confirm(h.person, done.orderId.value)
            h.says(PartnerOrderStatus.REFUNDED)
            h.later(Duration.ofMinutes(1))
            assertEquals(TopUpState.REFUNDED, h.row(done).state)

            assertEquals(listOf(late.orderId.value), page(saidPaid = true).orders.map { it.orderId })
            assertEquals(2, page().orders.size)
            assertTrue(page(setOf("REVIEW"), saidPaid = true).orders.isEmpty())
            assertIs<Resource.Error>(staff.orders(TopUpHarness.NETWORK, setOf("FUNDED"), false, 50, null))
        }

    @Test
    fun `check now has the order looked at, and one that is over isn't`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.sweep()
            assertEquals(0, h.sweep(), "not due yet")
            assertIs<Resource.Success<*>>(staff.checkNow(order.orderId.value))
            assertEquals(1, h.sweep())

            h.says(PartnerOrderStatus.REFUNDED)
            h.later(Duration.ofMinutes(1))
            val over = assertIs<Resource.Error>(staff.checkNow(order.orderId.value))
            assertEquals(PaymentsError.OrderOver, over.error)
            val nobody = assertIs<Resource.Error>(staff.checkNow(PaymentOrderId.new().value))
            assertEquals(PaymentsError.OrderNotFound, nobody.error)
        }

    // ---- the partner check -------------------------------------------------------------------------------------------

    private suspend fun check(): PartnerCheck {
        val contracts =
            RouteContracts(
                object : UsdcContracts {
                    override fun contractOn(network: Network, blockchain: String): String = FakePaymentPartner.USDC
                },
            )
        val checkPartner = CheckPartner(h.partners, PartnerReads(h.alerts, h.clock), contracts)
        return assertNotNull(checkPartner("acme", TopUpHarness.NETWORK).getOrNull())
    }

    private suspend fun topUps(): TopUpCheck = assertNotNull(check().topUps)

    @Test
    fun `the check reads the ways in, their live limits and the one-time code, and sends nothing`() =
        runBlocking<Unit> {
            h.partner.code = Resource.success(OneTimeCode.POSSIBLE)
            val airtel =
                FakePaymentPartner.route(CashOutHarness.CHAIN, operator = MobileOperator.AIRTEL)
            h.partner.routes = Resource.success(listOf(FakePaymentPartner.route(CashOutHarness.CHAIN), airtel))

            val check = topUps()

            assertEquals(OneTimeCode.POSSIBLE, check.oneTimeCode)
            assertEquals(listOf(null, RouteClosure.OPERATOR_NOT_USED), check.routes.map { it.check.closed })
            assertEquals(FakeTopUps.LIMITS, check.routes.first().limits)
            assertTrue(h.partner.posts.isEmpty() && "quote" !in h.partner.reads)
        }

    @Test
    fun `what can't be read is said and never taken for an answer`() =
        runBlocking<Unit> {
            h.partner.code = Resource.error(IntegrationError.Unavailable("acme"))
            h.partner.routes = Resource.error(IntegrationError.Unavailable("acme"))
            val check = topUps()
            assertEquals(OneTimeCode.UNKNOWN, check.oneTimeCode)
            assertNotNull(check.problem)
            assertTrue(check.routes.isEmpty())
        }

    @Test
    fun `a route the partner keeps closed to us is shown with exactly that reason`() =
        runBlocking<Unit> {
            h.partner.limits = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.ROUTE_CLOSED_TO_US))
            val route = topUps().routes.single()
            assertNull(route.limits)
            assertEquals("integrations.partner_refused:ROUTE_CLOSED_TO_US", route.check.problem)
        }

    @Test
    fun `a person's order isn't shown to another person`() =
        runBlocking<Unit> {
            val order = h.opened()
            assertNull(h.get(UserId.new(), order.orderId.value))
        }
}
