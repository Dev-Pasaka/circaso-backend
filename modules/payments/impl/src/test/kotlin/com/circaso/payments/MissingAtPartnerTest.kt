package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutState
import com.circaso.shared.Resource
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A partner that says it has no such order, about one whose USDC has left: who hears of it and when, and how the order
 * still ends once it is found.
 */
class MissingAtPartnerTest {
    private val harness = CashOutHarness()

    @BeforeTest
    fun clean() = runBlocking { harness.reset() }

    private fun confirms(): Int = harness.partner.posts.count { it.startsWith("confirm") }

    private fun said(line: String): Int = harness.alerts.lines.count { it == line }

    private fun forgotten() {
        harness.partner.found = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.NO_SUCH_ORDER))
    }

    private fun unreadable() {
        harness.partner.found = Resource.error(IntegrationError.Unavailable("acme"))
    }

    private suspend fun stands(order: CashOut): Pair<CashOutState, String?> =
        harness.row(order).let { it.state to it.failureReason?.code }

    /** Lets the job run every ten seconds for [time]. */
    private suspend fun during(time: Duration) = repeat((time.seconds / 10).toInt()) { harness.later(TEN_SECONDS) }

    @Test
    fun `staff hear within a minute or so, the order goes to them after ten, and nothing is sent`() =
        runBlocking<Unit> {
            val order = harness.opened()
            forgotten()
            harness.paid(order)
            during(Duration.ofSeconds(50))
            assertEquals(0, said(ALERT), "one odd answer is nothing yet")
            during(Duration.ofSeconds(10))
            assertEquals(1, said(ALERT))
            during(Duration.ofSeconds(530))
            assertEquals(CashOutState.FUNDED to null, stands(order))
            during(Duration.ofSeconds(10))
            assertEquals(CashOutState.REVIEW to "partner_missing", stands(order))
            harness.later(Duration.ofHours(1))
            assertEquals(CashOutState.REVIEW to "partner_missing", stands(order))
            assertEquals(listOf(1, 1), listOf(said(ALERT), said("NEEDS_REVIEW partner_missing")))
            assertEquals(0, confirms(), "the one confirmation is kept for when it is found")
        }

    @Test
    fun `found again, an order nobody confirmed is confirmed once and ends as the partner says`() =
        runBlocking<Unit> {
            val order = harness.opened()
            forgotten()
            harness.paid(order)
            during(Duration.ofMinutes(11))
            assertEquals(CashOutState.REVIEW, harness.row(order).state)

            harness.partnerSays(PartnerOrderStatus.AWAITING_DEPOSIT)
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutState.FUNDED to null, stands(order))
            assertEquals(1, confirms())
            harness.partnerSays(PartnerOrderStatus.COMPLETED)
            during(Duration.ofMinutes(1))
            assertEquals(CashOutState.COMPLETED to null, stands(order))
            assertEquals(1, confirms())
        }

    @Test
    fun `one being paid out that goes missing is with staff, and still ends paid only by the partner's word`() =
        runBlocking<Unit> {
            for (end in listOf(PartnerOrderStatus.COMPLETED, PartnerOrderStatus.REFUNDED)) {
                harness.partner.posts.clear()
                val order = harness.paid(harness.opened())
                harness.partnerSays(PartnerOrderStatus.PAYING_OUT)
                harness.later(TEN_SECONDS)
                assertEquals(CashOutState.PAYING_OUT, harness.row(order).state)
                forgotten()
                repeat(12) { harness.later(Duration.ofMinutes(1)) }
                assertEquals(CashOutState.REVIEW to "partner_missing", stands(order))
                harness.partnerSays(end)
                harness.later(Duration.ofMinutes(1))
                assertEquals(end.name, harness.row(order).state.name)
                assertEquals(1, confirms())
            }
        }

    @Test
    fun `one that comes back as unpaid after it was being paid out stays with staff`() =
        runBlocking<Unit> {
            val order = harness.paid(harness.opened())
            harness.partnerSays(PartnerOrderStatus.PAYING_OUT)
            harness.later(TEN_SECONDS)
            forgotten()
            repeat(12) { harness.later(Duration.ofMinutes(1)) }
            harness.partnerSays(PartnerOrderStatus.AWAITING_DEPOSIT)
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutState.REVIEW to "partner_mismatch", stands(order))
            assertEquals(1, confirms())
        }

    @Test
    fun `an answer the partner takes back starts the time over, and a failed read says nothing either way`() =
        runBlocking<Unit> {
            val order = harness.paid(harness.opened())
            repeat(5) {
                forgotten()
                during(Duration.ofSeconds(50))
                harness.partnerSays(PartnerOrderStatus.CHECKING_DEPOSIT)
                during(TEN_SECONDS)
            }
            assertEquals(0, said(ALERT))
            forgotten()
            harness.later(TEN_SECONDS)
            unreadable()
            repeat(15) { harness.later(Duration.ofMinutes(1)) }
            assertEquals(CashOutState.FUNDED to null, stands(order), "it was said once, and nobody could ask again")
            assertEquals(0, said(ALERT))
            forgotten()
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutState.REVIEW to "partner_missing", stands(order))
        }

    @Test
    fun `a partner that can no longer be read after it didn't know the order isn't told unread`() =
        runBlocking<Unit> {
            val order = harness.opened()
            forgotten()
            harness.paid(order)
            unreadable()
            during(Duration.ofMinutes(4))
            assertEquals(0, confirms())
            harness.partnerSays(PartnerOrderStatus.AWAITING_DEPOSIT)
            harness.later(TEN_SECONDS)
            assertEquals(1, confirms())
            assertEquals(CashOutState.FUNDED, harness.row(order).state)
        }

    private companion object {
        const val ALERT = "MISSING_AT_PARTNER"
        val TEN_SECONDS: Duration = Duration.ofSeconds(10)
    }
}
