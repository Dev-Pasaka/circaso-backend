package com.circaso.payments

import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpOrder
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.api.TopUpMoved
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** An order from its first prompt to the USDC in the wallet, and everything that can go wrong on the way. */
class TopUpFlowTest {
    private val h = TopUpHarness()
    private val minute: Duration = Duration.ofMinutes(1)

    @BeforeTest
    fun prepare() = runBlocking { h.reset() }

    private fun errorOf(result: Resource<*>) = assertIs<Resource.Error>(result).error

    private suspend fun prompt(order: TopUp) = h.prompt(h.person, order.orderId.value)

    private suspend fun confirm(order: TopUp) = h.confirm(h.person, order.orderId.value)

    private suspend fun cancel(order: TopUp) = h.cancel(h.person, order.orderId.value)

    // ---- the prompt ------------------------------------------------------------------------------------------------------

    @Test
    fun `however many taps, the first prompt goes out once`() =
        runBlocking<Unit> {
            val order = h.opened()
            assertTrue(h.partner.posts.toList() == listOf("create"), "making the order asks nobody for money")

            (1..8).map { async { prompt(order) } }.awaitAll()

            assertEquals(1, h.partner.posted("prompt"))
            val actions = h.view(order).actions
            assertFalse(actions.sendPrompt || actions.sendAgain)
            assertEquals(h.clock.now.plus(TopUpHarness.AGAIN_AFTER), actions.sendAgainAt)
        }

    @Test
    fun `another prompt waits for the partner's time, and its last one is never used`() =
        runBlocking<Unit> {
            val order = h.opened()
            prompt(order)
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))

            h.clock.pass(TopUpHarness.AGAIN_AFTER)
            assertNotNull(prompt(order).getOrNull())
            h.clock.pass(TopUpHarness.AGAIN_AFTER)

            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)), "a third of three would be the last")
            assertEquals(2, h.partner.posted("prompt"))
            assertFalse(h.view(order).actions.sendAgain)
        }

    @Test
    fun `a prompt whose answer is lost is never sent again, until the partner shows that it went`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.partner.prompting = { PartnerReply.Unknown }
            val view = assertNotNull(prompt(order).getOrNull())
            assertFalse(view.actions.sendPrompt || view.actions.sendAgain)
            assertNotNull(view.actions.confirmAt, "it may have arrived, so they may have paid")

            repeat(20) {
                h.clock.pass(minute)
                h.says { it }
                h.sweep()
                prompt(order)
            }
            assertEquals(1, h.partner.posted("prompt"))
            assertEquals(CallOutcome.ABSENT, h.callRows.find(order.orderId, CallKind.PROMPT_TOP_UP, 1)?.outcome)

            h.says { it.copy(prompt = promptOf(1, nextAt = h.clock.now)) }
            h.partner.prompting = { PartnerReply.Accepted(h.found()) }
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)), "they may be about to pay it")
            h.clock.pass(minute)
            assertNotNull(prompt(order).getOrNull())
            assertEquals(2, h.partner.posted("prompt"), "the next one is another request, with its own number")
        }

    @Test
    fun `a server that stops in the middle of a prompt leaves it sent as far as anybody knows`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.partner.prompting = { throw OutOfMemoryError("the server stops here") }
            runCatching { prompt(order) }
            h.partner.prompting = { error("never again") }

            repeat(3) {
                assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
                h.later(Duration.ofMinutes(3))
            }
            assertEquals(1, h.partner.posted("prompt"))
        }

    @Test
    fun `a prompt that never left this server may be tried again`() =
        runBlocking<Unit> {
            val order = h.opened()
            val sound = h.partner.prompting
            h.partner.prompting = { PartnerReply.NotSent }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(prompt(order)))
            h.partner.prompting = sound
            assertNotNull(prompt(order).getOrNull())
        }

    @Test
    fun `no prompt goes out while the partner can't be read, past the deadline, or for somebody barred or else`() =
        runBlocking<Unit> {
            val order = h.opened()
            val there = h.partner.found
            h.partner.found = Resource.error(IntegrationError.Unavailable("acme"))
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(prompt(order)))
            h.partner.found = there
            h.policy.standing = CashOutStanding.BLOCKED
            assertEquals(PaymentsError.Blocked, errorOf(prompt(order)))
            h.policy.standing = CashOutStanding.CLEAR
            assertEquals(PaymentsError.OrderNotFound, errorOf(h.prompt(UserId.new(), order.orderId.value)))
            h.says { it.copy(prompt = promptOf(isAvailable = false)) }
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
            h.says { it.copy(prompt = promptOf()) }
            h.clock.pass(TopUpHarness.DEADLINE)
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
            assertEquals(0, h.partner.posted("prompt"))
        }

    @Test
    fun `a prompt the partner sent by itself isn't followed by ours`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.says { it.copy(prompt = promptOf(1, nextAt = h.clock.now.plusSeconds(90))) }

            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
            assertNotNull(h.view(order).actions.confirmAt)
        }

    @Test
    fun `a partner that doesn't count its prompts gets one of them`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.says { it.copy(prompt = promptOf(attempts = null, most = null)) }
            h.partner.prompting = { PartnerReply.Accepted(h.found()) }
            assertNotNull(prompt(order).getOrNull())
            h.clock.pass(Duration.ofMinutes(10))
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
            assertEquals(1, h.partner.posted("prompt"))
        }

    @Test
    fun `another prompt is only offered beside I've paid, also when the partner would take one sooner`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.partner.prompting = {
                h.says { it.copy(prompt = promptOf(1, nextAt = h.clock.now.plusSeconds(10))) }
                PartnerReply.Accepted(h.found())
            }
            val asked = assertNotNull(prompt(order).getOrNull()).actions
            assertEquals(h.clock.now.plusSeconds(60), asked.sendAgainAt)
            assertEquals(asked.confirmAt, asked.sendAgainAt)

            h.clock.pass(Duration.ofSeconds(59))
            assertFalse(h.view(order).actions.sendAgain)
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
            h.clock.pass(Duration.ofSeconds(1))
            assertTrue(h.view(order).actions.let { it.sendAgain && it.confirm })
            assertEquals(1, h.partner.posted("prompt"))
        }

    @Test
    fun `a next time without a count means one may have gone, also once that time is past`() =
        runBlocking<Unit> {
            for (next in listOf(-30L, 90L)) {
                h.reset()
                h.partner.posts.clear()
                val order = h.opened()
                h.says {
                    it.copy(prompt = promptOf(attempts = null, most = null, nextAt = h.clock.now.plusSeconds(next)))
                }
                assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)), "$next")
                val actions = h.view(order).actions
                assertEquals(h.clock.now.plusSeconds(60), actions.confirmAt, "$next")
                assertFalse(actions.sendPrompt || actions.sendAgain, "$next")

                repeat(3) { h.later(minute) }
                assertTrue(h.view(order).actions.confirm, "$next")
                assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)), "$next")
                assertEquals(0, h.partner.posted("prompt"), "$next")
            }
            assertFalse(h.alerts.lines.any { "NO_PROMPT" in it }, "${h.alerts.lines}")
        }

    @Test
    fun `an M-Pesa code says they paid, so nobody is asked again though I've paid was taken back`() =
        runBlocking<Unit> {
            val order = h.prompted()
            val sound = h.partner.confirming
            h.partner.confirming = {
                assertNotNull(h.giveCode(h.person, order.orderId.value, "QWE1234567").getOrNull())
                PartnerReply.NotSent
            }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(confirm(order)))
            assertEquals(TopUpState.AWAITING_PAYMENT, h.row(order).state)

            h.clock.pass(TopUpHarness.AGAIN_AFTER)
            val actions = h.view(order).actions
            assertFalse(actions.sendPrompt || actions.sendAgain)
            assertNull(actions.sendAgainAt)
            assertTrue(actions.confirm)
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
            assertEquals(1, h.partner.posted("prompt"))

            h.partner.confirming = sound
            assertEquals("CHECKING", confirm(order).getOrNull()?.state)
        }

    @Test
    fun `I've paid or a cancellation from another phone stops a prompt that is about to go`() =
        runBlocking<Unit> {
            val elsewhere =
                mapOf<String, suspend (TopUp) -> Resource<*>>("confirm" to { confirm(it) }, "cancel" to { cancel(it) })
            for ((what, act) in elsewhere) {
                h.reset()
                h.partner.posts.clear()
                val order = h.prompted()
                h.clock.pass(TopUpHarness.AGAIN_AFTER)
                assertTrue(h.view(order).actions.sendAgain, what)
                h.policy.meanwhile = { act(order) }

                assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)), what)

                h.policy.meanwhile = {}
                assertEquals(1, h.partner.posted("prompt"), what)
                assertEquals(1, h.partner.posted(what))
            }
        }

    /** Whether some transaction waits for a row another one holds. */
    private fun isRowAwaited(): Boolean =
        TestPostgres.superuser { connection ->
            connection
                .createStatement()
                .executeQuery("SELECT 1 FROM pg_locks WHERE locktype IN ('transactionid', 'tuple') AND NOT granted")
                .next()
        }

    @Test
    fun `a prompt waits for whoever holds the order, and goes by what they made of it`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.clock.pass(TopUpHarness.AGAIN_AFTER)
            val isHeld = CompletableDeferred<Unit>()
            val isSaved = CompletableDeferred<Unit>()
            h.policy.meanwhile = {
                launch(Dispatchers.Default) {
                    h.database.tx("test.hold") {
                        val held = assertNotNull(h.orders.lock(order.orderId))
                        isHeld.complete(Unit)
                        withTimeout(10.seconds) { while (!isRowAwaited()) delay(10) }
                        h.orders.save(held.to(TopUpState.CHECKING).copy(saidPaidAt = h.clock.now), null)
                    }
                    isSaved.complete(Unit)
                }
                isHeld.await()
            }

            val answer = withTimeout(20.seconds) { prompt(order) }

            isSaved.await()
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(answer))
            assertEquals(1, h.partner.posted("prompt"), "the first one only")
        }

    /** How many prompts we send for an order whose partner takes [most] and had [used] of them sent by itself. */
    private suspend fun promptsSent(most: Int, used: Int): Int {
        h.reset()
        h.partner.posts.clear()
        h.partner.prompting = {
            val one = h.found().prompt?.attempts ?: 0
            check(one < most) { "the partner ends the order" }
            val next = h.clock.now.plus(TopUpHarness.AGAIN_AFTER)
            h.says { it.copy(prompt = promptOf(one + 1, most, nextAt = next)) }
            PartnerReply.Accepted(h.found())
        }
        val order = h.opened()
        val next =
            h.clock.now
                .plus(TopUpHarness.AGAIN_AFTER)
                .takeIf { used > 0 }
        h.says { it.copy(prompt = promptOf(used, most, nextAt = next)) }
        h.sweep()
        if (used > 0) assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)), "the partner's time first")
        repeat(4) {
            prompt(order)
            h.clock.pass(TopUpHarness.AGAIN_AFTER)
        }
        h.sweep()
        assertTrue(h.view(order).actions.confirm, "$most and $used: it can be paid")
        return h.partner.posted("prompt")
    }

    @Test
    fun `one prompt of ours may be the partner's last, and a repeat never is`() =
        runBlocking<Unit> {
            val sent = (1..3).associateWith { most -> promptsSent(most, used = 0) to promptsSent(most, used = 1) }

            assertEquals(mapOf(1 to (1 to 0), 2 to (1 to 1), 3 to (2 to 1)), sent)
            assertFalse(h.alerts.lines.any { "NO_PROMPT" in it }, "${h.alerts.lines}")
        }

    @Test
    fun `staff hear once of an order nobody can be asked to pay`() =
        runBlocking<Unit> {
            h.opened()
            h.says { it.copy(prompt = promptOf(isAvailable = false)) }
            repeat(3) { h.later(minute) }
            assertEquals(listOf("top-up NO_PROMPT"), h.alerts.lines.filter { it.startsWith("top-up") })
        }

    @Test
    fun `the person is told too, but not in a healthy order's first minute, and it can turn`() =
        runBlocking<Unit> {
            val order = h.opened()
            assertFalse(h.view(order).actions.noPrompt, "it can be asked for")
            h.says { it.copy(prompt = promptOf(isAvailable = false)) }
            h.later(Duration.ofSeconds(10))
            val early = h.view(order).actions
            assertFalse(early.sendPrompt || early.noPrompt, "it may still be opening")
            h.later(minute)
            val late = h.view(order).actions
            assertTrue(late.noPrompt && late.cancel)
            assertFalse(late.sendPrompt || late.sendAgain || late.confirm)
            assertEquals(null to null, late.sendAgainAt to late.confirmAt)
            h.says { it.copy(prompt = promptOf()) }
            h.later(Duration.ofSeconds(10))
            val open = h.view(order).actions
            assertTrue(open.sendPrompt && !open.noPrompt, "the partner opened it after all")
        }

    @Test
    fun `a partner that doesn't say whether one went out is for staff, and nobody is told to pay again`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.says { it.copy(prompt = promptOf(attempts = null, most = null, isAvailable = false)) }
            repeat(3) { h.later(minute) }

            val actions = h.view(order).actions
            assertFalse(actions.noPrompt, "one may be on the phone")
            assertFalse(actions.sendPrompt || actions.sendAgain)
            assertEquals(1, h.alerts.lines.count { it == "top-up NO_PROMPT" })
        }

    @Test
    fun `nobody is told to pay again on a reading from before the minute was over`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.says { it.copy(prompt = promptOf(isAvailable = false)) }
            h.later(Duration.ofSeconds(10))
            val there = h.partner.found
            h.partner.found = Resource.error(IntegrationError.Unavailable("acme"))
            repeat(3) { h.later(minute) }
            assertFalse(h.view(order).actions.noPrompt, "it may have sent one since")

            h.partner.found = there
            h.later(minute)
            assertTrue(h.view(order).actions.noPrompt)
        }

    @Test
    fun `a prompt the partner refused leaves the order without one, and a claimed one doesn't`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.partner.prompting = {
                assertFalse(h.view(order).actions.noPrompt, "on its way")
                PartnerReply.Refused(PartnerRefusal.OTHER)
            }
            prompt(order)
            assertFalse(h.view(order).actions.noPrompt, "the partner may still count it")
            h.later(minute)
            assertTrue(h.view(order).actions.let { it.noPrompt && it.cancel })
            cancel(order)
            assertFalse(h.view(h.only()).actions.noPrompt, "nothing is left to do")
        }

    @Test
    fun `a lost prompt is no such order until it is known that it never went`() =
        runBlocking<Unit> {
            val order = h.opened()
            h.partner.prompting = { PartnerReply.Unknown }
            prompt(order)
            h.later(minute)
            assertFalse(h.alerts.lines.any { "NO_PROMPT" in it })
            repeat(20) {
                h.says { it }
                h.later(minute)
            }
            assertEquals(1, h.alerts.lines.count { it == "top-up NO_PROMPT" })
        }

    // ---- "I've paid" -------------------------------------------------------------------------------------------------------

    @Test
    fun `I've paid can only be said once a prompt had its time, and is told once`() =
        runBlocking<Unit> {
            val order = h.opened()
            assertEquals(PaymentsError.ConfirmNotAvailable, errorOf(confirm(order)), "nothing to have paid")
            prompt(order)
            assertEquals(PaymentsError.ConfirmNotAvailable, errorOf(confirm(order)), "the prompt is still on the phone")
            h.clock.pass(Duration.ofSeconds(60))

            val answers = (1..8).map { async { confirm(order) } }.awaitAll()

            assertTrue(answers.all { it is Resource.Success })
            assertEquals(1, h.partner.posted("confirm"))
            assertEquals(TopUpState.CHECKING, h.row(order).state)
            assertEquals("UNKNOWN", h.view(order).charge)
            assertEquals(PaymentsError.OrderNotCancellable, errorOf(cancel(order)))
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
        }

    @Test
    fun `nothing but the person ever confirms`() =
        runBlocking<Unit> {
            h.prompted()
            repeat(40) { h.later(minute) }
            h.says(PartnerOrderStatus.EXPIRED)
            repeat(40) { h.later(minute) }
            assertEquals(0, h.partner.posted("confirm"))
        }

    @Test
    fun `a confirmation whose answer is lost is never repeated, and staff hear of it`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.partner.confirming = { PartnerReply.Unknown }
            assertEquals("CHECKING", confirm(order).getOrNull()?.state)

            repeat(15) {
                h.later(minute)
                confirm(order)
            }

            assertEquals(1, h.partner.posted("confirm"))
            assertEquals(TopUpState.CHECKING, h.row(order).state, "no answer is no payment and no failure")
            assertEquals(CallOutcome.NEEDS_STAFF, h.callRows.find(order.orderId, CallKind.CONFIRM_TOP_UP)?.outcome)
            assertTrue("top-up CHECKING_LONG" in h.alerts.lines)
        }

    @Test
    fun `a confirmation that never left is taken back, at once and after a crash`() =
        runBlocking<Unit> {
            val order = h.prompted()
            val sound = h.partner.confirming
            h.partner.confirming = { PartnerReply.NotSent }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(confirm(order)))
            assertEquals(TopUpState.AWAITING_PAYMENT, h.row(order).state)
            assertNull(h.row(order).saidPaidAt)

            h.partner.confirming = sound
            assertEquals("CHECKING", confirm(order).getOrNull()?.state)
            assertEquals(2, h.partner.posted("confirm"), "the first never left")
        }

    @Test
    fun `a partner that hasn't taken the payment up yet leaves the order in checking`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.partner.confirming = { PartnerReply.Accepted(h.found()) }
            confirm(order)
            repeat(5) { h.later(minute) }
            assertEquals(TopUpState.CHECKING, h.row(order).state)
        }

    @Test
    fun `I've paid is taken back with a newer time, and told, even when the clock didn't move`() =
        runBlocking<Unit> {
            val order = h.prompted()
            var said: TopUp? = null
            h.partner.confirming = {
                said = h.row(order)
                PartnerReply.NotSent
            }
            confirm(order)

            val before = assertNotNull(said)
            assertEquals(TopUpState.CHECKING, before.state)
            assertTrue(h.row(order).updatedAt.isAfter(before.updatedAt), "an app keeps the newest it has seen")
            val told = h.told.last()
            assertEquals("AWAITING_PAYMENT" to h.row(order).updatedAt, told.state to told.updatedAt)
        }

    @Test
    fun `I've paid that was noted and never claimed is taken back later, and a claimed one never is`() =
        runBlocking<Unit> {
            val order = h.prompted()
            val now = h.clock.now
            val noted = order.copy(state = TopUpState.CHECKING, saidPaidAt = now, stateSince = now, updatedAt = now)
            h.orders.save(noted, now)
            h.later(minute)
            assertEquals(TopUpState.CHECKING, h.row(order).state, "its sender may still be there")
            h.later(minute)
            assertEquals(TopUpState.AWAITING_PAYMENT, h.row(order).state)
            assertTrue(h.row(order).updatedAt.isAfter(now))

            h.orders.save(noted, now)
            val partnerOrderId = assertNotNull(order.partnerOrderId)
            val key = PartnerCallKey(order.orderId, CallKind.CONFIRM_TOP_UP, "acme", order.network, partnerOrderId)
            assertTrue(h.callRows.claim(PartnerCall.claim(key, now)))
            repeat(15) { h.later(minute) }
            assertEquals(TopUpState.CHECKING, h.row(order).state, "it may have arrived")
            assertEquals(0, h.partner.posted("confirm"))
        }

    @Test
    fun `while a prompt is on its way no device is offered another`() =
        runBlocking<Unit> {
            val order = h.opened()
            assertTrue(h.view(order).actions.sendPrompt)
            val sound = h.partner.prompting
            h.partner.prompting = {
                val meanwhile = h.view(order).actions
                assertFalse(meanwhile.sendPrompt || meanwhile.sendAgain)
                assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
                sound()
            }
            assertNotNull(prompt(order).getOrNull())

            h.clock.pass(TopUpHarness.AGAIN_AFTER)
            assertTrue(h.view(order).actions.sendAgain)
            h.says { it.copy(prompt = promptOf(1, nextAt = h.clock.now)) }
            assertNotNull(prompt(order).getOrNull(), "the second one, and its own row covers it in the same way")
            assertEquals(2, h.partner.posted("prompt"))
        }

    @Test
    fun `a request that may have arrived never answers that the partner is unavailable`() =
        runBlocking<Unit> {
            for (reply in listOf(PartnerReply.Unknown, PartnerReply.Refused(PartnerRefusal.OTHER))) {
                h.reset()
                val order = h.opened()
                h.partner.posts.clear()
                h.partner.prompting = { reply }
                h.partner.confirming = { reply }
                assertNotNull(prompt(order).getOrNull(), "$reply")
                assertEquals(PaymentsError.PromptNotAvailable, errorOf(prompt(order)))
                h.clock.pass(Duration.ofSeconds(60))
                assertEquals("CHECKING", confirm(order).getOrNull()?.state, "$reply")
                assertEquals("CHECKING", confirm(order).getOrNull()?.state, "$reply")
                assertEquals(listOf("prompt", "confirm"), h.partner.posts.toList())

                h.reset()
                val other = h.opened()
                h.partner.posts.clear()
                h.partner.cancelling = { reply }
                assertEquals("AWAITING_PAYMENT", cancel(other).getOrNull()?.state, "$reply")
                assertEquals(PaymentsError.OrderNotCancellable, errorOf(cancel(other)))
                assertEquals(listOf("cancel"), h.partner.posts.toList())
            }
        }

    @Test
    fun `with the partner unreadable, each request says unavailable and sends nothing`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.partner.posts.clear()
            h.partner.found = Resource.error(IntegrationError.Unavailable("acme"))
            for (answer in listOf(prompt(order), confirm(order), cancel(order))) {
                assertEquals(PaymentsError.PartnerUnavailable, errorOf(answer))
            }
            assertTrue(h.partner.posts.isEmpty())
            assertEquals(TopUpState.AWAITING_PAYMENT, h.row(order).state)
        }

    // ---- the money -----------------------------------------------------------------------------------------------------------

    private suspend fun checking(): TopUp {
        val order = h.prompted()
        confirm(order)
        return h.row(order)
    }

    @Test
    fun `paid, sent and seen in the wallet`() =
        runBlocking<Unit> {
            val order = checking()
            h.says(PartnerOrderStatus.PAYING_OUT)
            h.later(Duration.ofSeconds(10))
            assertEquals("PAID" to "CHARGED", h.view(order).let { it.state to it.charge })

            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            h.later(Duration.ofSeconds(10))
            assertEquals(TopUpState.COMPLETED, h.row(order).state)
            assertNull(h.row(order).deposit, "the partner's word alone")

            val deposit = h.lands(HASH)
            h.later(Duration.ofSeconds(10))
            assertEquals(deposit, h.row(order).deposit?.depositId)
            assertEquals(HASH, h.view(order).txHash)
            assertEquals(0, h.later(Duration.ofDays(1)), "it is over")
            assertEquals(
                listOf("AWAITING_PAYMENT", "CHECKING", "PAID", "COMPLETED"),
                h.told.map { it.state },
                "each move is told once",
            )
            assertEquals(4, h.bus.published.count { it.type == TopUpMoved.TYPE })
            assertFalse(h.alerts.lines.any { it.startsWith("top-up") }, "${h.alerts.lines}")
        }

    @Test
    fun `USDC that lands before the partner says so is matched once it does`() =
        runBlocking<Unit> {
            val order = checking()
            h.lands(HASH)
            h.later(Duration.ofSeconds(10))
            assertEquals(TopUpState.CHECKING, h.row(order).state, "an incoming payment alone completes nothing")

            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            h.later(Duration.ofSeconds(10))
            assertTrue(h.row(order).isOver)
        }

    @Test
    fun `USDC that never shows goes to a person, and finishes the order when it lands after all`() =
        runBlocking<Unit> {
            val order = checking()
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            repeat(29) { h.later(minute) }
            assertEquals(TopUpState.COMPLETED, h.row(order).state)
            repeat(3) { h.later(minute) }

            assertEquals(
                TopUpState.REVIEW to TopUpReason.USDC_NOT_SEEN,
                h.row(order).let { it.state to it.failureReason },
            )
            repeat(5) { h.later(minute) }
            assertEquals(TopUpState.REVIEW, h.row(order).state, "the partner saying it again changes nothing")
            assertEquals(1, h.alerts.lines.count { it == "top-up NEEDS_REVIEW usdc_not_seen" })

            h.lands(HASH)
            h.later(minute)
            assertEquals(TopUpState.COMPLETED, h.row(order).state)
            assertTrue(h.row(order).isOver)
        }

    @Test
    fun `a payment without the partner's transaction, or of another amount, is never taken for the payout`() =
        runBlocking<Unit> {
            val order = checking()
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = null) }
            h.lands("0xsomebody")
            h.later(minute)
            assertNull(h.row(order).deposit)

            h.says { it.copy(payoutTxHash = HASH) }
            h.lands(HASH, "9979999")
            h.later(minute)
            assertEquals(TopUpReason.PARTNER_MISMATCH, h.row(order).failureReason)
            repeat(3) { h.later(minute) }
            assertEquals(TopUpState.REVIEW, h.row(order).state)
        }

    @Test
    fun `one payment named for two orders finishes the first, and the other goes to a person`() =
        runBlocking<Unit> {
            h.lands(HASH)
            val first = checking()
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            h.later(Duration.ofSeconds(10))
            assertTrue(h.row(first).isOver)

            val second = checking()
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            repeat(3) { h.later(minute) }

            val row = h.row(second)
            assertEquals(TopUpState.REVIEW to TopUpReason.PARTNER_MISMATCH, row.state to row.failureReason)
            assertNull(row.deposit)
            assertTrue(h.row(first).isOver, "the first keeps its payment")
            assertEquals(1, h.alerts.lines.count { it == "top-up NEEDS_REVIEW partner_mismatch" })
            assertFalse(h.alerts.lines.any { it.startsWith("stuck") }, "${h.alerts.lines}")
        }

    @Test
    fun `delayed, given back, and a refund that failed`() =
        runBlocking<Unit> {
            val order = checking()
            h.says(PartnerOrderStatus.PAYOUT_DELAYED)
            repeat(32) { h.later(minute) }
            assertEquals(TopUpState.DELAYED, h.row(order).state)
            assertEquals(1, h.alerts.lines.count { it == "top-up PAYOUT_DELAYED" })
            h.says { it.copy(status = PartnerOrderStatus.REFUNDING, isRefundFailed = true) }
            h.later(minute)
            assertTrue("top-up REFUND_FAILED" in h.alerts.lines)
            assertEquals("CHARGED", h.view(order).charge)
            h.says { it.copy(status = PartnerOrderStatus.REFUNDED, isRefundFailed = false) }
            h.later(minute)
            assertEquals("REFUNDED" to "RETURNED", h.view(order).let { it.state to it.charge })
            assertEquals(0, h.later(Duration.ofDays(1)))
        }

    // ---- an ended order that isn't settled ------------------------------------------------------------------------------

    private suspend fun unsettled() = h.unsettled(h.person, TopUpHarness.NETWORK)

    @Test
    fun `an order that ended after a prompt is named for a week, and stops nobody`() =
        runBlocking<Unit> {
            for (ending in listOf(PartnerOrderStatus.EXPIRED, PartnerOrderStatus.CANCELLED)) {
                h.reset()
                val order = h.prompted()
                assertNull(unsettled(), "an open order is the app's openOrderId")
                h.says(ending)
                h.later(minute)

                val named = assertNotNull(unsettled(), "$ending")
                assertEquals(order.orderId.value to "UNKNOWN", named.orderId to named.charge)
                assertNull(h.unsettled(UserId.new(), TopUpHarness.NETWORK))
                h.clock.pass(Duration.ofDays(6))
                assertNotNull(unsettled())
                assertNotNull(h.quoted(), "nothing is refused for it")
                h.clock.pass(Duration.ofDays(1))
                assertNull(unsettled(), "a late payment isn't looked for any more")
            }
        }

    @Test
    fun `an order nobody was asked to pay isn't named, and one whose prompt may have gone is`() =
        runBlocking<Unit> {
            h.opened()
            h.says(PartnerOrderStatus.EXPIRED)
            h.later(minute)
            assertNull(unsettled())

            val order = h.opened()
            h.partner.prompting = { PartnerReply.Unknown }
            prompt(order)
            h.says(PartnerOrderStatus.EXPIRED)
            h.later(minute)
            assertEquals(order.orderId.value, unsettled()?.orderId)
        }

    @Test
    fun `an order in review is named for as long as it is there, and a newer settled one ends the question`() =
        runBlocking<Unit> {
            val order = checking()
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            repeat(32) { h.later(minute) }
            h.clock.pass(Duration.ofDays(30))
            assertEquals("REVIEW" to order.orderId.value, unsettled()?.let { it.state to it.orderId })

            val newer = checking()
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = "0xnewer") }
            h.lands("0xnewer")
            h.later(Duration.ofSeconds(10))
            assertTrue(h.row(newer).isOver)
            assertNull(unsettled())
        }

    // ---- late, missing and strange ------------------------------------------------------------------------------------------------

    @Test
    fun `a payment after the order expired is found for a week, and the place isn't taken back`() =
        runBlocking<Unit> {
            for (ending in listOf(PartnerOrderStatus.EXPIRED, PartnerOrderStatus.CANCELLED)) {
                val order = h.prompted()
                h.says(ending)
                h.later(minute)
                assertEquals("UNKNOWN", h.view(order).charge, "never said to be uncharged")
                assertNull(h.cashOuts.openIdOf(h.person))
                val late = h.partner.found
                val next = h.opened()

                h.partner.found = Resource.success(assertNotNull(late.getOrNull()).copy(updatedAt = h.clock.now))
                h.says(PartnerOrderStatus.CHECKING_DEPOSIT)
                h.later(minute)
                assertEquals(ending.name, h.row(order).state.name, "only looked at")
                h.says(PartnerOrderStatus.PAYING_OUT)
                h.later(Duration.ofHours(1))

                assertEquals(TopUpState.PAID, h.row(order).state)
                assertFalse(h.row(order).holdsSlot)
                assertEquals(next.orderId, h.cashOuts.openIdOf(h.person))
                h.partner.found = Resource.success(h.made(next.orderId.toString()).copy(status = ending))
                h.later(Duration.ofHours(1))
                h.allow(3)
            }
        }

    @Test
    fun `an order that ended is let go after a week`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.says(PartnerOrderStatus.EXPIRED)
            h.later(minute)
            repeat(8 * 24) { h.later(Duration.ofHours(1)) }
            assertEquals(TopUpState.EXPIRED, h.row(order).state)
            assertEquals(0, h.later(Duration.ofDays(1)))
        }

    @Test
    fun `an order that ends after I've paid wakes somebody`() =
        runBlocking<Unit> {
            val order = checking()
            h.says(PartnerOrderStatus.EXPIRED)
            h.later(minute)
            assertEquals(TopUpState.EXPIRED, h.row(order).state)
            assertTrue("top-up SAID_PAID_THEN_ENDED" in h.alerts.lines)
            assertTrue(h.view(order).actions.mpesaCode)
            val unsettled = h.orders.page(TopUpHarness.NETWORK, emptySet(), true, 10, null)
            assertEquals(listOf(order.orderId), unsettled.map { it.orderId })
        }

    @Test
    fun `an M-Pesa code for an order that ran out says they paid, also long after`() =
        runBlocking<Unit> {
            for (age in listOf(minute, Duration.ofDays(8))) {
                val order = h.prompted()
                h.says(PartnerOrderStatus.EXPIRED)
                h.later(minute)
                h.later(age)
                assertFalse("top-up SAID_PAID_THEN_ENDED" in h.alerts.lines)
                h.allow(3)
                assertTrue(saidPaid().none { it == order.orderId })

                assertNotNull(h.giveCode(h.person, order.orderId.value, "QWE1234567").getOrNull())
                h.later(minute)
                assertEquals(1, h.alerts.lines.count { it == "top-up SAID_PAID_THEN_ENDED" })
                assertTrue(order.orderId in saidPaid())
                h.alerts.lines.clear()
            }
        }

    private suspend fun saidPaid() = h.orders.page(TopUpHarness.NETWORK, emptySet(), true, 10, null).map { it.orderId }

    @Test
    fun `anything about the money that differs later goes to a person`() =
        runBlocking<Unit> {
            val other = "0xBad0000000000000000000000000000000000000"
            val changes =
                listOf<(TopUpOrder) -> TopUpOrder>(
                    { it.copy(pay = FakePaymentPartner.kes(1)) },
                    { it.copy(receive = FakePaymentPartner.usdc(1)) },
                    { it.copy(isOtherMoney = true, pay = null) },
                    { it.copy(tokenAddress = other) },
                    { it.copy(walletAddress = other) },
                    { it.copy(reference = "other") },
                )
            for (change in changes) {
                h.reset()
                h.allow(3)
                val order = checking()
                h.says { change(it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH)) }
                h.lands(HASH)
                h.later(minute)
                assertEquals(TopUpReason.PARTNER_MISMATCH, h.row(order).failureReason)
                repeat(3) { h.later(minute) }
                assertEquals(TopUpState.REVIEW, h.row(order).state)
            }
        }

    @Test
    fun `an unknown word, a bad deposit and steps backwards go to a person, and only a final word takes them back`() =
        runBlocking<Unit> {
            for (status in listOf(PartnerOrderStatus.UNRECOGNISED, PartnerOrderStatus.DEPOSIT_INVALID)) {
                h.reset()
                h.allow(3)
                val order = checking()
                h.says(status)
                h.later(minute)
                assertEquals(TopUpState.REVIEW, h.row(order).state, "$status")
                h.says(PartnerOrderStatus.PAYING_OUT)
                h.later(minute)
                assertEquals("REVIEW" to "CHARGED", h.view(order).let { it.state to it.charge })
                h.says(PartnerOrderStatus.REFUNDED)
                h.later(minute)
                assertEquals(TopUpState.REFUNDED, h.row(order).state, "$status")
            }
            h.reset()
            h.allow(3)
            val order = checking()
            h.says(PartnerOrderStatus.PAYING_OUT)
            h.later(minute)
            h.says(PartnerOrderStatus.AWAITING_DEPOSIT)
            h.later(minute)
            assertEquals(TopUpState.REVIEW, h.row(order).state)
        }

    @Test
    fun `a partner that no longer has the order is believed only after a while, and older news never`() =
        runBlocking<Unit> {
            val order = checking()
            val there = h.partner.found
            h.partner.found = Resource.success(null)
            repeat(3) { h.later(minute) }
            assertEquals(TopUpState.CHECKING, h.row(order).state)
            assertNotNull(h.row(order).missing)
            val updatedAt = h.row(order).updatedAt
            h.later(minute)
            assertEquals(updatedAt, h.row(order).updatedAt, "looking again is no change of the order")
            repeat(10) { h.later(minute) }
            assertEquals(TopUpReason.PARTNER_MISSING, h.row(order).failureReason)

            h.partner.found = there
            h.says { it.copy(status = PartnerOrderStatus.COMPLETED, payoutTxHash = HASH) }
            h.lands(HASH)
            h.later(minute)
            assertTrue(h.row(order).isOver)
        }

    @Test
    fun `a failed read changes nothing and the partner's wait is kept`() =
        runBlocking<Unit> {
            val order = checking()
            h.partner.found = Resource.error(IntegrationError.Unavailable("acme", retryAfterSeconds = 120))
            h.later(Duration.ofSeconds(10))
            val reads = h.partner.reads.size
            repeat(11) { h.later(Duration.ofSeconds(10)) }
            assertEquals(reads, h.partner.reads.size)
            assertEquals(TopUpState.CHECKING, h.row(order).state)
        }

    // ---- cancelling -------------------------------------------------------------------------------------------------------------------

    @Test
    fun `cancelled only on the partner's word, and asked once`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.partner.cancelling = { PartnerReply.Unknown }
            val view = assertNotNull(cancel(order).getOrNull())
            assertEquals("AWAITING_PAYMENT", view.state)
            assertFalse(view.actions.cancel || view.actions.sendAgain)
            assertTrue(view.actions.confirm, "they may have paid all the same")
            repeat(15) {
                h.later(minute)
                cancel(order)
            }
            assertEquals(1, h.partner.posted("cancel"))

            h.says(PartnerOrderStatus.CANCELLED)
            h.later(minute)
            assertEquals(TopUpState.CANCELLED, h.row(order).state)
        }

    @Test
    fun `an order that is being paid can't be cancelled`() =
        runBlocking<Unit> {
            val order = h.prompted()
            h.says(PartnerOrderStatus.CHECKING_DEPOSIT)
            assertEquals(PaymentsError.OrderNotCancellable, errorOf(cancel(order)))
            assertEquals(0, h.partner.posted("cancel"))
        }

    // ---- the bell, the reminder and the code -------------------------------------------------------------------------------------------

    @Test
    fun `the partner's bell is only a reason to look, and a cash-out's goes where it went before`() =
        runBlocking<Unit> {
            val order = checking()
            val partnerOrderId = checkNotNull(order.partnerOrderId)
            h.bell.rang("acme", TopUpHarness.NETWORK, partnerOrderId, null)
            assertEquals(TopUpState.CHECKING, h.row(order).state, "ringing alone proves nothing")
            h.says(PartnerOrderStatus.PAYING_OUT)
            (1..5).map { async { h.bell.rang("acme", TopUpHarness.NETWORK, partnerOrderId, null) } }.awaitAll()
            assertEquals(TopUpState.PAID, h.row(order).state)
            assertEquals(1, h.told.count { it.state == "PAID" })

            h.bell.rang("acme", TopUpHarness.NETWORK, "po-9", null)
            assertEquals(listOf("acme po-9"), h.cashOutBell.rings.toList())
        }

    @Test
    fun `did you pay is asked once, near the end, and only when a prompt went out`() =
        runBlocking<Unit> {
            h.opened()
            h.later(Duration.ofMinutes(29))
            assertTrue(h.reminded.isEmpty())
            h.says(PartnerOrderStatus.EXPIRED)
            h.later(minute)

            val order = h.prompted()
            h.later(Duration.ofMinutes(26))
            assertTrue(h.reminded.isEmpty())
            h.later(minute)
            h.later(Duration.ofSeconds(30))
            h.later(Duration.ofSeconds(20))
            assertEquals(listOf(order.orderId.value), h.reminded.map { it.orderId })
        }

    @Test
    fun `the M-Pesa code is kept for support and decides nothing`() =
        runBlocking<Unit> {
            val order = h.prompted()
            val id = order.orderId.value
            assertEquals(PaymentsError.MpesaCodeNotNeeded, errorOf(h.giveCode(h.person, id, "QWE1234567")))
            confirm(order)
            assertEquals(PaymentsError.MpesaCodeInvalid, errorOf(h.giveCode(h.person, id, "QWE-123456")))
            assertEquals(PaymentsError.OrderNotFound, errorOf(h.giveCode(UserId.new(), id, "QWE1234567")))

            assertEquals("CHECKING", h.giveCode(h.person, id, " qwe1234567 ").getOrNull()?.state)
            assertEquals("QWE1234567", h.row(order).mpesaCode)
        }

    @Test
    fun `two looks at once move the order once`() =
        runBlocking<Unit> {
            val order = checking()
            h.says(PartnerOrderStatus.PAYING_OUT)
            val gate = CompletableDeferred<Unit>()
            h.partner.reading = { gate.await() }
            val looks = (1..4).map { async { h.bell.rang("acme", TopUpHarness.NETWORK, order.partnerOrderId!!, null) } }
            gate.complete(Unit)
            looks.awaitAll()
            val history = h.orders.events(order.orderId).map { it.to }
            assertEquals(1, history.count { it == TopUpState.PAID })
        }

    private companion object {
        const val HASH = "0xfeed"
    }
}
