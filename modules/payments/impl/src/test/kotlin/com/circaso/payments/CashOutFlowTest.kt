package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.messaging.api.ChatId
import com.circaso.payments.CashOutHarness.Companion.ADDRESS
import com.circaso.payments.CashOutHarness.Companion.DEPOSIT
import com.circaso.payments.CashOutHarness.Companion.NETWORK
import com.circaso.payments.CashOutHarness.Companion.PAY
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.MoveSource
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import com.circaso.wallet.api.TransferSummary
import com.circaso.wallet.api.WalletAmount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An order from its payment to its end, on PostgreSQL: what moves it, what never does, and what goes to a person. */
class CashOutFlowTest {
    private val harness = CashOutHarness()

    @BeforeTest
    fun clean() = runBlocking { harness.reset() }

    private fun confirms(): Int = harness.partner.posts.count { it.startsWith("confirm") }

    private fun assertReview(reason: CashOutReason, order: CashOut) {
        assertEquals(CashOutState.REVIEW to reason, order.state to order.failureReason)
        assertTrue("NEEDS_REVIEW ${reason.code}" in harness.alerts.lines, harness.alerts.lines.toString())
    }

    /** A paid order, with the partner told. */
    private suspend fun funded(): CashOut = harness.paid(harness.opened())

    private suspend fun reads(
        order: CashOut,
        status: PartnerOrderStatus,
        change: (PartnerOrder) -> PartnerOrder = { it },
    ): CashOut {
        harness.partnerSays(status, change)
        harness.later(Duration.ofMinutes(1))
        return harness.row(order)
    }

    // ---- paying it -------------------------------------------------------------------------------------------

    @Test
    fun `the exact payment funds the order, the partner is told once and the payout ends it with a receipt`() =
        runBlocking {
            val order = harness.opened()
            val funded = harness.paid(order)
            assertEquals(CashOutState.FUNDED, funded.state)
            assertEquals("0xpaid-${order.orderId}", funded.funding?.txHash)
            val told = "po-${order.orderId}" to "0xpaid-${order.orderId}"
            assertEquals(listOf(told), harness.partner.confirmed.toList())

            assertEquals(CashOutState.PAYING_OUT, reads(order, PartnerOrderStatus.PAYING_OUT).state)
            val done = reads(order, PartnerOrderStatus.COMPLETED) { it.copy(payoutReference = "SGH7XYZ123") }
            assertEquals(CashOutState.COMPLETED, done.state)
            assertEquals("SGH7XYZ123", harness.views.of(done).receipt)
            assertNull(harness.views.of(done).depositAddress)
            assertEquals(1, confirms())
            assertEquals(0, harness.later(Duration.ofHours(1)), "a finished order is never looked at again")
            assertEquals(
                listOf("CREATING", "AWAITING_TRANSFER", "FUNDED", "FUNDED", "PAYING_OUT", "COMPLETED"),
                harness.orders.events(order.orderId).map { it.to.name },
            )
            assertEquals(
                listOf("AWAITING_TRANSFER", "FUNDED", "PAYING_OUT", "COMPLETED"),
                harness.told.map { it.state },
            )
            assertEquals(4, harness.bus.published.size)
            assertTrue(harness.alerts.lines.isEmpty(), harness.alerts.lines.toString())
        }

    @Test
    fun `an event heard many times over confirms once, and a lost event is made up for by the job`() =
        runBlocking {
            val order = harness.opened()
            val payment = harness.paymentOf(order)
            harness.wallets.transfers[payment.transferId] = payment
            List(8) {
                async(Dispatchers.IO) { harness.transferred(order.orderId.value, payment.transferId.value) }
            }.awaitAll()
            assertEquals(1, confirms())
            assertEquals(1, harness.orders.events(order.orderId).count { it.source == MoveSource.WALLET })

            harness.partnerSays(PartnerOrderStatus.COMPLETED)
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutState.COMPLETED, harness.row(order).state)
            val next = harness.opened()
            val lost = harness.paymentOf(next)
            harness.wallets.transfers[lost.transferId] = lost
            harness.later(Duration.ofSeconds(10))
            assertEquals(CashOutState.FUNDED, harness.row(next).state)
        }

    @Test
    fun `a payment that isn't exactly the order's never funds it`() =
        runBlocking {
            val wrong: List<(TransferSummary) -> TransferSummary> =
                listOf(
                    { it.copy(amount = WalletAmount("USDC", "9999999", "9.999999")) },
                    { it.copy(amount = WalletAmount("EURC", PAY.amountMinor.toString(), "10")) },
                    { it.copy(destinationAddress = ADDRESS) },
                    { it.copy(tokenAddress = DEPOSIT) },
                    { it.copy(tokenAddress = null) },
                    { it.copy(blockchain = "BASE") },
                    { it.copy(senderId = UserId.new()) },
                    { it.copy(signerId = UserId.new()) },
                    { it.copy(fromGroupId = ChatId.new()) },
                    { it.copy(rampOrderId = UUID.randomUUID()) },
                )
            harness.allow(wrong.size)
            for (change in wrong) {
                val order = harness.opened()
                assertReview(CashOutReason.TRANSFER_MISMATCH, harness.paid(order, change(harness.paymentOf(order))))
                assertNull(harness.row(order).funding)
                harness.later(Duration.ofMinutes(1))
                assertEquals(CashOutState.REVIEW, harness.row(order).state)
            }
            assertEquals(0, confirms())
            assertEquals(wrong.size, harness.alerts.lines.count { it.startsWith("DIFFERS transfer_") })
        }

    @Test
    fun `the wallet is told what pays an order only while it may be paid`() =
        runBlocking {
            val order = harness.opened()
            val deposit = assertNotNull(harness.deposit(order.orderId.value))
            assertEquals(DEPOSIT to 10_000_000L, deposit.address to deposit.amountMinor)
            harness.policy.standing = CashOutStanding.BLOCKED
            assertNull(harness.deposit(order.orderId.value))
            harness.policy.standing = CashOutStanding.CLEAR
            harness.clock.pass(Duration.ofMinutes(15))
            assertNull(harness.deposit(order.orderId.value))
        }

    @Test
    fun `a person barred after paying is still paid out, and staff hear of it`() =
        runBlocking {
            val order = harness.opened()
            harness.policy.standing = CashOutStanding.BLOCKED
            assertEquals(CashOutState.FUNDED, harness.paid(order).state)
            assertEquals(1, confirms())
            assertTrue("BARRED_PAYER" in harness.alerts.lines)
        }

    // ---- ending unpaid ---------------------------------------------------------------------------------------

    @Test
    fun `an order nobody paid expires, frees the person, and a payment that lands late still goes on`() =
        runBlocking {
            val order = harness.opened()
            harness.later(Duration.ofMinutes(15))
            val expired = harness.row(order)
            assertEquals(CashOutState.EXPIRED to CashOutReason.NEVER_FUNDED, expired.state to expired.failureReason)
            assertNull(harness.orders.openOf(harness.person))

            val late = harness.paid(order)
            assertEquals(CashOutState.FUNDED to null, late.state to late.failureReason)
            assertEquals(false, late.holdsSlot, "the person may have started another")
            assertEquals(1, confirms())
        }

    @Test
    fun `a payment on its way keeps the order from expiring or being cancelled`() =
        runBlocking {
            val order = harness.opened()
            val sent = harness.paymentOf(order, "SUBMITTED")
            harness.wallets.transfers[sent.transferId] = sent
            harness.later(Duration.ofMinutes(20))
            assertEquals(CashOutState.AWAITING_TRANSFER, harness.row(order).state)
            val refused = assertIs<Resource.Error>(harness.cancel(harness.person, order.orderId.value))
            assertEquals(PaymentsError.OrderNotCancellable, refused.error)
        }

    @Test
    fun `cancelling is ours alone, and the partner is never told`() =
        runBlocking {
            val order = harness.opened()
            val unsigned = harness.paymentOf(order, "AWAITING_SIGNATURE")
            harness.wallets.transfers[unsigned.transferId] = unsigned
            assertIs<Resource.Error>(harness.cancel(UserId.new(), order.orderId.value))
            assertEquals("CANCELLED", harness.cancel(harness.person, order.orderId.value).getOrNull()?.state)
            assertIs<Resource.Error>(harness.cancel(harness.person, order.orderId.value))
            assertTrue(harness.partner.posts.none { it.startsWith("cancel") })
            assertEquals(CashOutState.FUNDED, harness.paid(order).state, "it was signed after all")
        }

    @Test
    fun `USDC that reaches a partner which no longer waits goes to a person`() =
        runBlocking {
            val order = harness.opened()
            harness.partnerSays(PartnerOrderStatus.EXPIRED)
            assertReview(CashOutReason.SENT_AFTER_EXPIRY, harness.paid(order))
            assertEquals(0, confirms())
            // It may still give the USDC back, and its last word ends it.
            val back = reads(order, PartnerOrderStatus.REFUNDED) { it.copy(refundTxHash = "0xback") }
            assertEquals(CashOutState.REFUNDED to "0xback", back.state to harness.views.of(back).refundTxHash)
        }

    @Test
    fun `a partner that saw USDC we never sent goes to a person, and is never called paid`() =
        runBlocking {
            val order = harness.opened()
            assertEquals(CashOutState.AWAITING_TRANSFER, reads(order, PartnerOrderStatus.COMPLETED).state)
            harness.later(Duration.ofMinutes(15))
            assertReview(CashOutReason.PARTNER_MISMATCH, harness.row(order))
        }

    // ---- confirming ------------------------------------------------------------------------------------------

    @Test
    fun `a confirmation whose end nobody knows is never sent again, and one still waited for goes to a person`() =
        runBlocking {
            harness.partner.confirming = { PartnerReply.Unknown }
            val order = funded()
            harness.later(Duration.ofSeconds(30))
            assertEquals(CashOutState.FUNDED, harness.row(order).state)
            harness.later(Duration.ofMinutes(2))
            assertReview(CashOutReason.CONFIRM_UNRESOLVED, harness.row(order))
            assertEquals(1, confirms())
            assertEquals(CashOutState.FUNDED, reads(order, PartnerOrderStatus.CHECKING_DEPOSIT).state)
            assertEquals(1, confirms())
        }

    @Test
    fun `a confirmation that provably never left is sent again until it does`() =
        runBlocking {
            harness.partner.confirming = { PartnerReply.NotSent }
            val order = funded()
            harness.later(Duration.ofSeconds(10))
            harness.partner.confirming = { PartnerReply.Accepted(harness.says(PartnerOrderStatus.CHECKING_DEPOSIT)) }
            harness.later(Duration.ofSeconds(10))
            harness.later(Duration.ofSeconds(10))
            assertEquals(3, confirms())
            assertEquals(CashOutState.FUNDED, harness.row(order).state)
        }

    @Test
    fun `a refused confirmation is read back, and staff see one the partner still waits for`() =
        runBlocking {
            harness.partner.confirming = { PartnerReply.Refused(PartnerRefusal.OTHER) }
            val order = funded()
            harness.later(Duration.ofMinutes(10))
            harness.reconcile()
            assertReview(CashOutReason.CONFIRM_UNRESOLVED, harness.row(order))
            assertEquals(1, confirms())
        }

    private fun unreadable(retryAfterSeconds: Long? = null) {
        val error = IntegrationError.Unavailable("acme", retryAfterSeconds = retryAfterSeconds)
        harness.partner.found = Resource.error(error)
    }

    private fun said(line: String): Int = harness.alerts.lines.count { it == line }

    @Test
    fun `a partner that can't be read is told of the payment all the same, once, after a minute and a half`() =
        runBlocking {
            val order = harness.opened()
            // It asks to be left alone for longer than the person's USDC may go unannounced.
            unreadable(retryAfterSeconds = 600)
            harness.paid(order)
            harness.later(Duration.ofSeconds(10))
            harness.later(Duration.ofSeconds(79))
            assertEquals(0, confirms())
            harness.later(Duration.ofSeconds(1))
            assertEquals(listOf("po-${order.orderId}" to "0xpaid-${order.orderId}"), harness.partner.confirmed.toList())
            assertEquals(0, harness.later(Duration.ofSeconds(599)), "told, it is left alone as it asked")

            assertEquals(CashOutState.FUNDED, reads(order, PartnerOrderStatus.AWAITING_DEPOSIT).state)
            assertEquals(CashOutState.COMPLETED, reads(order, PartnerOrderStatus.COMPLETED).state)
            assertEquals(1, confirms())
            assertEquals(0, said("UNCONFIRMED"))
        }

    @Test
    fun `two servers that reach the unread confirmation together send one`() =
        runBlocking<Unit> {
            val order = harness.opened()
            unreadable()
            harness.paid(order)
            harness.clock.pass(Duration.ofSeconds(90))
            val arrived = AtomicInteger()
            val both = CompletableDeferred<Unit>()
            harness.partner.reading = {
                if (arrived.incrementAndGet() == 2) both.complete(Unit)
                withTimeout(30_000) { both.await() }
            }
            // The first is still being sent when the other server asks to send it.
            harness.partner.confirming = {
                delay(200)
                PartnerReply.Unknown
            }
            listOf(harness.sweep, harness.sweepOfNewServer())
                .map { sweep -> async(Dispatchers.IO) { sweep() } }
                .awaitAll()
            assertEquals(2, arrived.get(), "both looked at it")
            assertEquals(listOf("po-${order.orderId}" to "0xpaid-${order.orderId}"), harness.partner.confirmed.toList())
            harness.partner.reading = {}
            assertEquals(CashOutState.COMPLETED, reads(order, PartnerOrderStatus.COMPLETED).state)
            assertEquals(1, confirms())
        }

    @Test
    fun `a confirmation sent unread is never sent again, and only a partner seen to wait makes it one for a person`() =
        runBlocking {
            for (reply in listOf(PartnerReply.Refused(PartnerRefusal.OTHER), PartnerReply.Unknown)) {
                harness.partner.posts.clear()
                harness.partner.confirming = { reply }
                val order = harness.opened()
                unreadable()
                harness.paid(order)
                repeat(12) { harness.later(Duration.ofMinutes(1)) }
                assertEquals(CashOutState.FUNDED, harness.row(order).state, "nobody knows what it came to")
                assertReview(CashOutReason.CONFIRM_UNRESOLVED, reads(order, PartnerOrderStatus.AWAITING_DEPOSIT))
                assertEquals(1, confirms())
            }
        }

    @Test
    fun `a confirmation that never left goes again within a minute, though the partner asks not to be read`() =
        runBlocking {
            harness.partner.confirming = { PartnerReply.NotSent }
            val order = harness.opened()
            unreadable(retryAfterSeconds = 600)
            harness.paid(order)
            harness.later(Duration.ofSeconds(10))
            harness.later(Duration.ofSeconds(80))
            assertEquals(1, confirms())
            harness.partner.confirming = { PartnerReply.Unknown }
            harness.later(Duration.ofMinutes(1))
            assertEquals(2, confirms(), "the first provably never left")
            harness.later(Duration.ofMinutes(10))
            harness.later(Duration.ofMinutes(10))
            assertEquals(2, confirms(), "the second may have arrived")
        }

    @Test
    fun `a partner whose last word was that the order is over is told nothing unread, and staff hear of it`() =
        runBlocking {
            val order = harness.opened()
            harness.partnerSays(PartnerOrderStatus.EXPIRED)
            harness.later(Duration.ofMinutes(15))
            unreadable(retryAfterSeconds = 600)
            assertEquals(CashOutState.FUNDED, harness.paid(order).state)
            harness.later(Duration.ofSeconds(10))
            harness.later(Duration.ofSeconds(80))
            harness.later(Duration.ofSeconds(209))
            assertEquals(0, said("UNCONFIRMED"))
            harness.later(Duration.ofSeconds(1))
            assertEquals(1, said("UNCONFIRMED"), "within five minutes, whatever it asked")
            harness.later(Duration.ofMinutes(10))
            harness.later(Duration.ofMinutes(10))
            assertEquals(1, said("UNCONFIRMED"))
            assertEquals(0, confirms())
        }

    @Test
    fun `an order found with staff is said once by every server, also when the first stopped before saying it`() =
        runBlocking {
            val order = harness.opened()
            harness.partnerSays(PartnerOrderStatus.EXPIRED)
            assertReview(CashOutReason.SENT_AFTER_EXPIRY, harness.paid(order))
            repeat(3) { harness.later(Duration.ofMinutes(1)) }
            assertEquals(1, said("NEEDS_REVIEW sent_after_expiry"))

            harness.alerts.lines.clear()
            val sweep = harness.sweepOfNewServer()
            repeat(3) {
                harness.clock.pass(Duration.ofMinutes(1))
                assertEquals(1, sweep())
            }
            assertEquals(1, said("NEEDS_REVIEW sent_after_expiry"))
        }

    @Test
    fun `a payment that differs is said once, also for an order staff have for another reason`() =
        runBlocking {
            val order = harness.opened()
            reads(order, PartnerOrderStatus.COMPLETED)
            harness.later(Duration.ofMinutes(15))
            assertReview(CashOutReason.PARTNER_MISMATCH, harness.row(order))
            val wrong = harness.paymentOf(order).copy(destinationAddress = ADDRESS)
            harness.wallets.transfers[wrong.transferId] = wrong
            repeat(3) { harness.later(Duration.ofMinutes(1)) }
            assertEquals(1, said("DIFFERS transfer_address"))
        }

    @Test
    fun `an unresolved confirmation takes no order back that has gone on meanwhile`() =
        runBlocking {
            val stale = funded()
            assertEquals(CashOutState.PAYING_OUT, reads(stale, PartnerOrderStatus.PAYING_OUT).state)
            assertEquals(CashOutState.FUNDED, stale.state)
            val after = harness.driver.toReview(stale, CashOutReason.CONFIRM_UNRESOLVED)
            assertEquals(CashOutState.PAYING_OUT, after.state)
        }

    @Test
    fun `USDC that may be at the partner counts as money at risk, also without the wallet's proof`() =
        runBlocking {
            val order = harness.opened()
            assertEquals(0, harness.orders.atRisk(NETWORK).orders)
            harness.paid(order, harness.paymentOf(order).copy(tokenAddress = null))
            assertNull(harness.row(order).funding)
            val atRisk = harness.orders.atRisk(NETWORK)
            assertEquals(1 to PAY, atRisk.orders to atRisk.amount)
        }

    // ---- the partner's word ----------------------------------------------------------------------------------

    @Test
    fun `a payout that is late is said once, and a refund ends with its transaction`() =
        runBlocking {
            val order = funded()
            repeat(3) { assertEquals(CashOutState.PAYING_OUT, reads(order, PartnerOrderStatus.PAYOUT_DELAYED).state) }
            assertEquals(1, harness.alerts.lines.count { it == "PAYOUT_DELAYED" })
            assertEquals(CashOutState.REFUNDING, reads(order, PartnerOrderStatus.REFUNDING).state)
            assertEquals(CashOutState.REFUNDED, reads(order, PartnerOrderStatus.REFUNDED).state)
            assertTrue("REFUND_WITHOUT_HASH" in harness.alerts.lines)
        }

    @Test
    fun `an older answer, a failed read or a status we don't know changes no state`() =
        runBlocking {
            val order = funded()
            assertEquals(CashOutState.PAYING_OUT, reads(order, PartnerOrderStatus.PAYING_OUT).state)
            val old = reads(order, PartnerOrderStatus.REFUNDED) { it.copy(updatedAt = it.updatedAt.minusSeconds(600)) }
            assertEquals(CashOutState.PAYING_OUT, old.state)
            assertEquals(CashOutState.PAYING_OUT, reads(order, PartnerOrderStatus.UNRECOGNISED).state)
            assertTrue("UNRECOGNISED_STATUS" in harness.alerts.lines)
            harness.partner.found = Resource.error(IntegrationError.Unavailable("acme", retryAfterSeconds = 300))
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutState.PAYING_OUT, harness.row(order).state)
            assertEquals(0, harness.later(Duration.ofMinutes(1)), "it asked to be left alone for a while")
        }

    @Test
    fun `an answer about other money, or one that goes back, goes to a person`() =
        runBlocking {
            harness.allow(10)
            val other: List<Pair<PartnerOrderStatus, (PartnerOrder) -> PartnerOrder>> =
                listOf(
                    PartnerOrderStatus.COMPLETED to { it.copy(receive = FakePaymentPartner.kes(1_000)) },
                    PartnerOrderStatus.COMPLETED to { it.copy(pay = FakePaymentPartner.usdc(1)) },
                    PartnerOrderStatus.COMPLETED to { it.copy(reference = "another") },
                    PartnerOrderStatus.COMPLETED to { it.copy(depositTxHash = "0xanother") },
                    PartnerOrderStatus.CHECKING_DEPOSIT to { it },
                    PartnerOrderStatus.AWAITING_DEPOSIT to { it },
                )
            for ((status, change) in other) {
                val order = funded()
                assertEquals(CashOutState.PAYING_OUT, reads(order, PartnerOrderStatus.PAYING_OUT).state)
                harness.alerts.lines.clear()
                assertReview(CashOutReason.PARTNER_MISMATCH, reads(order, status, change))
            }
        }

    @Test
    fun `a deposit the partner calls invalid goes to a person`() =
        runBlocking {
            val order = funded()
            assertReview(CashOutReason.DEPOSIT_INVALID, reads(order, PartnerOrderStatus.DEPOSIT_INVALID))
        }

    @Test
    fun `nothing moves an order that is over`() =
        runBlocking {
            val order = funded()
            assertEquals(CashOutState.COMPLETED, reads(order, PartnerOrderStatus.COMPLETED).state)
            harness.partnerSays(PartnerOrderStatus.REFUNDED)
            harness.answers.rang("acme", NETWORK, checkNotNull(order.partnerOrderId), null)
            assertEquals(CashOutState.COMPLETED, harness.row(order).state)
        }

    @Test
    fun `a partner's bell is only a reason to read`() =
        runBlocking {
            val order = funded()
            harness.partnerSays(PartnerOrderStatus.COMPLETED)
            harness.answers.rang("acme", NETWORK, checkNotNull(order.partnerOrderId), null)
            assertEquals(CashOutState.COMPLETED, harness.row(order).state)
            harness.answers.rang("acme", NETWORK, "nobody's", null)
            assertEquals("unknown-order acme nobody's", harness.alerts.lines.last())
        }

    @Test
    fun `an order that goes nowhere is said once, and one that fails doesn't hold up the others`() =
        runBlocking {
            val order = funded()
            harness.partnerSays(PartnerOrderStatus.CHECKING_DEPOSIT)
            repeat(40) { harness.later(Duration.ofMinutes(1)) }
            assertEquals(1, harness.alerts.lines.count { it == "QUIET" })
            harness.later(Duration.ofHours(80))
            assertEquals(0, harness.later(Duration.ofMinutes(30)), "hourly after three days")
            assertEquals(1, harness.later(Duration.ofMinutes(31)))
            assertEquals(1, harness.orders.atRisk(NETWORK).orders)
            assertEquals(CashOutState.FUNDED, harness.row(order).state)
        }
}
