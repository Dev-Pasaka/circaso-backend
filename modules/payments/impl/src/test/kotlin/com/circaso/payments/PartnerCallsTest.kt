package com.circaso.payments

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.data.repositories.DatabaseTransactor
import com.circaso.payments.data.repositories.PartnerCallRepositoryImpl
import com.circaso.payments.di.paymentsDatabaseSpec
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CallSettlement
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.ports.PartnerCallOutcomes
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.payments.domain.support.PartnerCallResult
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.usecases.HandlePartnerOrderChange
import com.circaso.payments.domain.usecases.ReconcileCalls
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The record of requests that must never be sent twice, on PostgreSQL: one sender whatever happens around it, an
 * unknown outcome only ever read back, and a partner's doorbell.
 */
class PartnerCallsTest {
    private val database: Database = TestPostgres.database(paymentsDatabaseSpec)
    private val rows = PartnerCallRepositoryImpl(database)
    private val clock = MovableClock()
    private val alerts = RecordingAlerts()
    private val metrics = RecordingMetrics()
    private val outcomes = RecordingOutcomes()
    private val partner = FakePaymentPartner()
    private val partners = FakePartners("acme" to partner)
    private val calls = calls(rows)
    private val reconcile = reconcile { outcomes }
    private val orderId = PaymentOrderId.new()

    @BeforeTest
    fun clean() = runBlocking<Unit> { TestPostgres.truncate("payments") }

    private fun calls(repository: PartnerCallRepository) =
        PartnerCalls(repository, DatabaseTransactor(database), metrics, alerts, clock)

    private fun reconcile(told: () -> PartnerCallOutcomes?) =
        ReconcileCalls(rows, partners, alerts, metrics, clock, told)

    private fun key(
        kind: CallKind = CallKind.CREATE_ORDER,
        partner: String = "acme",
        partnerOrderId: String? = if (kind == CallKind.CREATE_ORDER) null else "po-1",
    ) = PartnerCallKey(orderId, kind, partner, Network.TESTNET, partnerOrderId)

    private suspend fun send(key: PartnerCallKey, reply: PartnerReply<PartnerOrder>): PartnerCallResult<PartnerOrder> =
        calls.once(key) { reply }

    private suspend fun row(kind: CallKind = CallKind.CREATE_ORDER): PartnerCall? = rows.find(orderId, kind)

    private fun accepted() = PartnerReply.Accepted(FakePaymentPartner.order(PartnerOrderStatus.AWAITING_DEPOSIT))

    // ---- sending once --------------------------------------------------------------------------------------

    @Test
    fun `of many callers at once exactly one sends`() =
        runBlocking {
            val sent = AtomicInteger()
            val results =
                List(20) {
                    async(Dispatchers.IO) {
                        calls.once(key()) {
                            sent.incrementAndGet()
                            accepted()
                        }
                    }
                }.awaitAll()
            assertEquals(1, sent.get())
            assertEquals(1, results.count { it is PartnerCallResult.Replied })
        }

    @Test
    fun `the claim is committed before anything is sent`() =
        runBlocking<Unit> {
            calls.once(key()) {
                // Read on another connection, so only what is committed shows.
                val seen = async(Dispatchers.IO) { row() }.await()
                assertEquals(CallOutcome.SENDING, seen?.outcome)
                accepted()
            }
        }

    @Test
    fun `each reply is recorded, and a second partner can't take the order over`() =
        runBlocking {
            assertIs<PartnerCallResult.Replied<PartnerOrder>>(send(key(), accepted()))
            val made = row()
            assertEquals(CallOutcome.ACCEPTED, made?.outcome)
            assertEquals("po-1", made?.key?.partnerOrderId)
            assertEquals(clock.now, made?.settledAt)
            val second = send(key(partner = "other"), accepted())
            assertEquals(CallOutcome.ACCEPTED, assertIs<PartnerCallResult.AlreadyMade>(second).outcome)

            send(key(CallKind.CONFIRM_DEPOSIT), PartnerReply.Refused(PartnerRefusal.WRONG_STATE))
            val refused = row(CallKind.CONFIRM_DEPOSIT)
            assertEquals(CallOutcome.REFUSED to PartnerRefusal.WRONG_STATE, refused?.let { it.outcome to it.reason })

            send(key(CallKind.CANCEL_ORDER), PartnerReply.Unknown)
            val unknown = row(CallKind.CANCEL_ORDER)
            assertEquals(CallOutcome.UNKNOWN, unknown?.outcome)
            assertNull(unknown?.settledAt)
            assertEquals(3, metrics.calls.size)
        }

    @Test
    fun `an exception while sending is an unknown outcome, and is never sent again`() =
        runBlocking {
            val result = calls.once<PartnerOrder>(key()) { error("the connection dropped") }
            assertEquals(PartnerReply.Unknown, assertIs<PartnerCallResult.Replied<PartnerOrder>>(result).reply)
            assertEquals(CallOutcome.UNKNOWN, row()?.outcome)
            assertTrue(alerts.lines.none { "connection" in it }, "only the exception's name is kept")
            assertEquals(CallOutcome.UNKNOWN, assertIs<PartnerCallResult.AlreadyMade>(send(key(), accepted())).outcome)
        }

    @Test
    fun `a caller that goes away doesn't cut the request short`() =
        runBlocking {
            val sending = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            val caller =
                launch(Dispatchers.IO) {
                    calls.once(key()) {
                        sending.complete(Unit)
                        answer.await()
                        accepted()
                    }
                }
            sending.await()
            val gone = launch { caller.cancelAndJoin() }
            answer.complete(Unit)
            gone.join()
            assertEquals(CallOutcome.ACCEPTED, row()?.outcome)
        }

    @Test
    fun `an answer that can't be written down still reaches the caller, and is read back later`() =
        runBlocking {
            val broken =
                object : PartnerCallRepository by rows {
                    override suspend fun settle(callId: UUID, settlement: CallSettlement): Boolean =
                        error("no database")
                }
            val result = calls(broken).once(key()) { accepted() }
            assertIs<PartnerReply.Accepted<*>>(assertIs<PartnerCallResult.Replied<PartnerOrder>>(result).reply)
            assertEquals(CallOutcome.SENDING, row()?.outcome)
            assertTrue(alerts.lines.single().startsWith("stuck record of call"))
        }

    @Test
    fun `a request that never left may go again only when it confirms a deposit`() =
        runBlocking {
            for (kind in CallKind.entries) send(key(kind), PartnerReply.NotSent)
            for (kind in listOf(CallKind.CREATE_ORDER, CallKind.CANCEL_ORDER)) {
                val again = send(key(kind), accepted())
                assertEquals(CallOutcome.NOT_SENT, assertIs<PartnerCallResult.AlreadyMade>(again).outcome)
            }
            val confirm = key(CallKind.CONFIRM_DEPOSIT)
            assertIs<PartnerCallResult.AlreadyMade>(send(confirm.copy(partner = "other"), accepted()))
            assertIs<PartnerCallResult.AlreadyMade>(send(confirm.copy(partnerOrderId = "po-2"), accepted()))

            val before = row(CallKind.CONFIRM_DEPOSIT)?.callId
            val sent = AtomicInteger()
            List(10) {
                async(Dispatchers.IO) {
                    calls.once(confirm) {
                        sent.incrementAndGet()
                        PartnerReply.Unknown
                    }
                }
            }.awaitAll()
            assertEquals(1, sent.get(), "one takes it over, and an unknown outcome isn't taken over again")
            val after = row(CallKind.CONFIRM_DEPOSIT)
            assertEquals(CallOutcome.UNKNOWN, after?.outcome)
            assertNotEquals(before, after?.callId)
        }

    @Test
    fun `only a request that never left is taken over`() =
        runBlocking {
            val confirm = key(CallKind.CONFIRM_DEPOSIT)
            for (outcome in CallOutcome.entries - CallOutcome.NOT_SENT) {
                TestPostgres.truncate("payments")
                val made = PartnerCall.claim(confirm, clock.now)
                rows.claim(made)
                rows.settle(made.callId, CallSettlement(outcome, null, null, null))
                val again = send(confirm, accepted())
                assertEquals(outcome, assertIs<PartnerCallResult.AlreadyMade>(again).outcome)
            }
        }

    // ---- reading back --------------------------------------------------------------------------------------

    /** Leaves a request open: `SENDING`, as after a crash, or `UNKNOWN`. */
    private suspend fun open(kind: CallKind, outcome: CallOutcome = CallOutcome.UNKNOWN): PartnerCall {
        val call = PartnerCall.claim(key(kind), clock.now)
        rows.claim(call)
        if (outcome != CallOutcome.SENDING) rows.settle(call.callId, CallSettlement(outcome, null, null, null))
        return call
    }

    @Test
    fun `a request a crashed server left is read back after two minutes, never sent again`() =
        runBlocking {
            open(CallKind.CREATE_ORDER, CallOutcome.SENDING)
            partner.finds(PartnerOrderStatus.AWAITING_DEPOSIT, orderId.toString())
            clock.pass(Duration.ofMinutes(2))
            assertEquals(0, reconcile(), "it may still be on its way")

            clock.pass(Duration.ofSeconds(1))
            assertEquals(1, reconcile())
            assertEquals(CallOutcome.ACCEPTED, row()?.outcome)
            assertEquals("po-1", row()?.key?.partnerOrderId)
            val (told, order) = outcomes.told.single()
            assertEquals(CallOutcome.ACCEPTED to "po-1", told.outcome to told.key.partnerOrderId)
            assertEquals("po-1", order?.partnerOrderId)
            assertEquals(0, reconcile())
            assertTrue(partner.posts.isEmpty())
        }

    @Test
    fun `an early none isn't believed, and an order found late is taken`() =
        runBlocking {
            open(CallKind.CREATE_ORDER)
            repeat(3) { assertEquals(0, reconcile()) }
            assertEquals(CallOutcome.UNKNOWN to 3, row()?.let { it.outcome to it.lookups })
            assertEquals(mapOf("acme" to 1), metrics.waiting)

            clock.pass(Duration.ofMinutes(9))
            partner.finds(PartnerOrderStatus.AWAITING_DEPOSIT, orderId.toString())
            assertEquals(1, reconcile())
            assertEquals(CallOutcome.ACCEPTED, row()?.outcome)
            assertEquals(emptyMap(), metrics.waiting)
        }

    @Test
    fun `an order the partner twice says it doesn't have is absent after ten minutes`() =
        runBlocking {
            open(CallKind.CREATE_ORDER)
            clock.pass(Duration.ofMinutes(10))
            assertEquals(0, reconcile(), "one answer isn't enough, however late")
            assertEquals(1, reconcile())
            assertEquals(CallOutcome.ABSENT, row()?.outcome)
            assertNull(outcomes.told.single().second)
        }

    @Test
    fun `an order with somebody else's reference is never taken for ours`() =
        runBlocking {
            open(CallKind.CREATE_ORDER)
            partner.finds(PartnerOrderStatus.AWAITING_DEPOSIT, PaymentOrderId.new().toString())
            clock.pass(Duration.ofMinutes(20))
            repeat(3) { assertEquals(0, reconcile()) }
            assertEquals(CallOutcome.UNKNOWN, row()?.outcome)
            assertEquals(1, alerts.lines.size, "said once")
        }

    @Test
    fun `a confirmation is settled by what the order became, and otherwise goes to staff`() =
        runBlocking {
            val takenUp =
                setOf(
                    PartnerOrderStatus.CHECKING_DEPOSIT,
                    PartnerOrderStatus.PAYING_OUT,
                    PartnerOrderStatus.PAYOUT_DELAYED,
                    PartnerOrderStatus.COMPLETED,
                    PartnerOrderStatus.REFUNDING,
                    PartnerOrderStatus.REFUNDED,
                    PartnerOrderStatus.DEPOSIT_INVALID,
                )
            assertSettledBy(CallKind.CONFIRM_DEPOSIT, takenUp)
        }

    @Test
    fun `a cancellation is settled once the order no longer waits, and otherwise goes to staff`() =
        runBlocking {
            val stillOpen = setOf(PartnerOrderStatus.AWAITING_DEPOSIT, PartnerOrderStatus.UNRECOGNISED)
            assertSettledBy(CallKind.CANCEL_ORDER, PartnerOrderStatus.entries.toSet() - stillOpen)
        }

    /** Every status: those in [done] settle [kind] at once; the others wait ten minutes and then need a person. */
    private suspend fun assertSettledBy(kind: CallKind, done: Set<PartnerOrderStatus>) {
        for (status in PartnerOrderStatus.entries) {
            TestPostgres.truncate("payments")
            alerts.lines.clear()
            val call = open(kind)
            partner.finds(status)
            assertEquals(if (status in done) 1 else 0, reconcile(), "$status")
            if (status in done) {
                assertEquals(CallOutcome.ACCEPTED, row(kind)?.outcome, "$status")
                assertTrue(alerts.lines.isEmpty(), "$status")
                continue
            }
            clock.pass(Duration.ofMinutes(10))
            assertEquals(1, reconcile(), "$status")
            assertEquals(CallOutcome.NEEDS_STAFF, row(kind)?.outcome, "$status")
            assertTrue("needs-staff ${call.callId}" in alerts.lines, "$status")
            assertEquals(status == PartnerOrderStatus.UNRECOGNISED, "unrecognised ${call.callId}" in alerts.lines)
        }
        assertTrue(partner.posts.isEmpty())
    }

    @Test
    fun `a read that fails changes nothing, and staff hear of it once at thirty minutes`() =
        runBlocking {
            val call = open(CallKind.CONFIRM_DEPOSIT)
            partner.found = Resource.error(IntegrationError.Unavailable("acme"))
            clock.pass(Duration.ofMinutes(29))
            reconcile()
            assertTrue(alerts.lines.isEmpty())
            clock.pass(Duration.ofMinutes(1))
            repeat(3) { reconcile() }
            assertEquals(listOf("unsettled ${call.callId}"), alerts.lines.toList())
            assertEquals(CallOutcome.UNKNOWN to 0, row(CallKind.CONFIRM_DEPOSIT)?.let { it.outcome to it.lookups })
        }

    @Test
    fun `a call stays open until the orders have heard how it ended`() =
        runBlocking {
            open(CallKind.CREATE_ORDER)
            partner.finds(PartnerOrderStatus.AWAITING_DEPOSIT, orderId.toString())
            assertEquals(0, reconcile { null }(), "nobody is there to hear")
            outcomes.answer = Resource.error(SharedError.Malformed("order", "busy"))
            assertEquals(0, reconcile())
            assertEquals(CallOutcome.UNKNOWN, row()?.outcome)
            outcomes.answer = Resource.success(Unit)
            assertEquals(1, reconcile())
            assertEquals(2, outcomes.told.size)
        }

    @Test
    fun `it reads back whatever the switch says, more than a page, and past one it can't read`() =
        runBlocking {
            // The settings table is empty, which is OFF.
            val count = ReconcileCalls.PAGE + 5
            repeat(count) {
                val other = PartnerCallKey(PaymentOrderId.new(), CallKind.CANCEL_ORDER, "acme", Network.TESTNET, "po-1")
                rows.claim(PartnerCall.claim(other, clock.now))
            }
            rows.claim(PartnerCall.claim(key(partner = "gone"), clock.now))
            partner.finds(PartnerOrderStatus.CANCELLED)
            clock.pass(Duration.ofMinutes(3))
            assertEquals(count, reconcile())
            assertEquals(mapOf("gone" to 1), metrics.waiting)
        }

    @Test
    fun `a late answer never overwrites a settled call`() =
        runBlocking {
            val call = open(CallKind.CREATE_ORDER)
            assertTrue(rows.settle(call.callId, CallSettlement(CallOutcome.ABSENT, null, null, clock.now)))
            assertTrue(!rows.settle(call.callId, CallSettlement(CallOutcome.ACCEPTED, null, "po-9", clock.now)))
            assertNull(rows.countLookup(call.callId))
            assertEquals(CallOutcome.ABSENT, row()?.outcome)
            assertTrue(rows.unsettled(clock.now, null, 10).isEmpty())
        }

    // ---- the doorbell --------------------------------------------------------------------------------------

    @Test
    fun `a ring for our order reaches the orders each time, and their failure asks for another`() =
        runBlocking {
            val bell = RecordingBell()
            val handle = HandlePartnerOrderChange(rows, alerts) { bell }
            open(CallKind.CREATE_ORDER)
            bell.answer = Resource.error(SharedError.Malformed("order", "busy"))
            assertIs<Resource.Error>(handle("acme", Network.TESTNET, "po-1", orderId.toString()))
            bell.answer = Resource.success(Unit)
            repeat(2) { assertIs<Resource.Success<*>>(handle("acme", Network.TESTNET, "po-1", orderId.toString())) }
            assertEquals(3, bell.rings.size)
            assertEquals(CallOutcome.UNKNOWN, row()?.outcome, "a ring settles nothing by itself")
        }

    @Test
    fun `a ring for an order we don't know is acknowledged and logged by id`() =
        runBlocking {
            val bell = RecordingBell()
            val handle = HandlePartnerOrderChange(rows, alerts) { bell }
            send(key(), accepted())
            val ours = orderId.toString()
            assertIs<Resource.Success<*>>(handle("acme", Network.TESTNET, "po-7", PaymentOrderId.new().toString()))
            assertIs<Resource.Success<*>>(handle("acme", Network.TESTNET, "po-7", "not-an-id"))
            assertIs<Resource.Success<*>>(handle("acme", Network.TESTNET, "po-7", ours))
            assertIs<Resource.Success<*>>(handle("acme", Network.MAINNET, "po-1", ours))
            assertIs<Resource.Success<*>>(handle("other", Network.TESTNET, "po-1", ours))
            assertTrue(bell.rings.isEmpty())
            assertEquals(5, alerts.lines.count { it.startsWith("unknown-order") })

            handle("acme", Network.TESTNET, "po-1", null)
            assertEquals(listOf("acme po-1"), bell.rings.toList(), "without our reference the orders decide")
            val nobodyHome = HandlePartnerOrderChange(rows, alerts) { null }
            assertIs<Resource.Success<*>>(nobodyHome("acme", Network.TESTNET, "po-1", ours))
        }
}
