package com.circaso.ops

import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.ops.data.repositories.ApprovalRepositoryImpl
import com.circaso.ops.data.repositories.StaffRepositoryImpl
import com.circaso.ops.di.opsDatabaseSpec
import com.circaso.ops.domain.errors.OpsError
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.models.Staff
import com.circaso.shared.Resource
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `ops.approvals` against PostgreSQL, where two admins, or one twice, act in the same moment. */
class ApprovalsDataTest {
    private val database = TestPostgres.database(opsDatabaseSpec)
    private val approvals = ApprovalRepositoryImpl(database)
    private val staff = StaffRepositoryImpl(database)
    private val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    private val until = now.plusSeconds(3_600)

    @AfterTest
    fun clean() = TestPostgres.truncate("ops")

    private fun admin(email: String) =
        Staff(Uuid7.generate(), email, StaffRole.ADMIN, true, "config", now, now).also {
            runBlocking { staff.insert(it) }
        }

    private fun Staff.step(at: Instant = now) = ApprovalStep(id, email, at, "why")

    private fun request(by: Staff, subject: ApprovalSubject = subject()) =
        Approval(Uuid7.generate(), subject, by.step(), null, until, ApprovalState.OPEN, null, null, null)

    private suspend fun open(request: Approval): Boolean = approvals.open { Resource.success(request) } != null

    private fun subject(target: String = UserId.new().toString()) =
        ApprovalSubject(ApprovalAction.RESET_USER_VERIFICATION, target, "LIVE", now)

    private suspend fun confirmed(asks: Staff, confirms: Staff): Approval {
        val asked = request(asks)
        assertTrue(open(asked))
        val answer = approvals.confirm(asked.id, confirms.step(), until) { _, _ -> null }
        return assertIs<Resource.Success<Approval>>(answer).data
    }

    @Test
    fun `a request is read back as it was written, and one target has one waiting at a time`() =
        runBlocking<Unit> {
            val (asks, confirms) = admin("a@circaso.com") to admin("b@circaso.com")
            val asked = request(asks)
            assertTrue(open(asked))
            assertEquals(asked, approvals.find(asked.id), "the reading to the microsecond")

            val racing = List(6) { async(Dispatchers.IO) { open(request(confirms, asked.subject)) } }
            assertTrue(racing.awaitAll().none { it })
            val sandbox = request(asks, asked.subject.copy(environment = "SANDBOX"))
            assertTrue(open(sandbox), "another environment is another decision")
            assertEquals(
                ApprovalState.WITHDRAWN,
                approvals.close(asked.id, ApprovalState.WITHDRAWN, asks.step())?.state,
            )
            val next = List(6) { async(Dispatchers.IO) { open(request(asks, asked.subject)) } }
            assertEquals(1, next.awaitAll().count { it }, "one of six at once")
        }

    @Test
    fun `an expired request can't be decided, and gives its place to the next`() =
        runBlocking<Unit> {
            val (asks, confirms) = admin("a@circaso.com") to admin("b@circaso.com")
            for (isConfirmed in listOf(false, true)) {
                val old = if (isConfirmed) confirmed(asks, confirms) else request(asks).also { open(it) }
                val late = until.plusSeconds(1)
                assertNull(approvals.confirm(old.id, confirms.step(late), late.plusSeconds(60)) { _, _ -> null })
                assertNull(approvals.close(old.id, ApprovalState.REFUSED, confirms.step(late)))
                assertTrue(approvals.list(true, late, null, 10).isEmpty())
                val next =
                    request(
                        asks,
                        old.subject,
                    ).copy(requested = asks.step(late), expiresAt = late.plusSeconds(60))
                assertTrue(open(next))
                assertEquals(ApprovalState.EXPIRED, approvals.find(old.id)?.state)
                assertEquals(listOf(next.id), approvals.list(true, late, null, 10).map { it.id })
                approvals.close(next.id, ApprovalState.WITHDRAWN, asks.step(late))
            }
        }

    @Test
    fun `of a confirmation, a refusal and a withdrawal at once, one happens`() =
        runBlocking<Unit> {
            val asks = admin("a@circaso.com")
            val others = List(3) { admin("other$it@circaso.com") }
            repeat(20) {
                val asked = request(asks).also { open(it) }
                val steps =
                    others.map {
                        async(Dispatchers.IO) {
                            val answer = approvals.confirm(asked.id, it.step(), until) { _, _ -> null }
                            (answer as? Resource.Success)?.data
                        }
                    } +
                        async(Dispatchers.IO) { approvals.close(asked.id, ApprovalState.REFUSED, others[0].step()) } +
                        async(Dispatchers.IO) { approvals.close(asked.id, ApprovalState.WITHDRAWN, asks.step()) }
                val won = steps.awaitAll().filterNotNull().single()
                assertEquals(won, approvals.find(asked.id))
            }
        }

    /** Runs [decide], and switches [who] off as soon as it holds the staff list: that must wait for the decision. */
    private suspend fun CoroutineScope.whileSwitchingOff(who: Staff, decide: suspend (() -> Unit) -> Unit) {
        lateinit var switching: Deferred<Boolean>
        var wasHeldBack = false
        decide {
            switching = async(Dispatchers.IO) { staff.update(who.copy(active = false)) }
            Thread.sleep(200)
            wasHeldBack = !switching.isCompleted
        }
        assertTrue(switching.await())
        assertTrue(wasHeldBack, "nobody's access changes while the decision is being written")
        assertEquals(false, staff.find(who.id)?.active)
    }

    @Test
    fun `nobody is removed while a request is made or confirmed, not even somebody who has no part in it`() =
        runBlocking<Unit> {
            val (asks, confirms) = admin("a@circaso.com") to admin("b@circaso.com")
            val third = admin("c@circaso.com")
            val asked = request(asks)
            whileSwitchingOff(third) { during ->
                approvals.open {
                    during()
                    Resource.success(asked)
                }
            }
            whileSwitchingOff(asks) { during ->
                val answer =
                    approvals.confirm(asked.id, confirms.step(), until) { _, rows ->
                        during()
                        OpsError.ApprovalRequesterGone.takeUnless { rows.first { it.id == asks.id }.active }
                    }
                assertIs<Resource.Success<Approval>>(answer)
            }
        }

    @Test
    fun `an objection leaves the request open`() =
        runBlocking<Unit> {
            val (asks, confirms) = admin("a@circaso.com") to admin("b@circaso.com")
            val asked = request(asks).also { open(it) }
            val answer = approvals.confirm(asked.id, confirms.step(), until) { _, _ -> OpsError.ApprovalRequesterGone }
            assertIs<Resource.Error>(answer)
            assertEquals(asked, approvals.find(asked.id))
        }

    @Test
    fun `an attempt that did it wins over one that found it gone, whichever is written first`() =
        runBlocking<Unit> {
            val (asks, confirms) = admin("a@circaso.com") to admin("b@circaso.com")
            repeat(20) {
                val row = confirmed(asks, confirms)
                listOf(
                    async(Dispatchers.IO) { approvals.notApplied(row.id, "ramp.verification_changed", true) },
                    async(Dispatchers.IO) { approvals.applied(row.id, now) },
                ).awaitAll()
                val settled = assertNotNull(approvals.find(row.id))
                assertEquals(ApprovalState.APPLIED to null, settled.state to settled.errorCode)
            }
            val waiting = confirmed(asks, confirms)
            val tried = approvals.notApplied(waiting.id, "internal.error", isFinal = false)
            assertEquals(ApprovalState.CONFIRMED to "internal.error", tried?.state to tried?.errorCode)
        }

    @Test
    fun `the table itself lets nobody confirm before the wait is over, and one person after it`() =
        runBlocking<Unit> {
            val asks = admin("a@circaso.com")
            val from = now.plusSeconds(60)
            val asked = request(asks).copy(waitsUntil = from).also { open(it) }
            val early = asks.step(from.minusMillis(1))
            assertTrue(runCatching { approvals.confirm(asked.id, early, until) { _, _ -> null } }.isFailure)
            val other = admin("b@circaso.com").step(from.minusMillis(1))
            assertTrue(runCatching { approvals.confirm(asked.id, other, until) { _, _ -> null } }.isFailure)
            assertEquals(ApprovalState.OPEN, approvals.find(asked.id)?.state)
            assertIs<Resource.Success<Approval>>(approvals.confirm(asked.id, asks.step(from), until) { _, _ -> null })
        }

    @Test
    fun `the table itself refuses one person as both`() =
        runBlocking<Unit> {
            val asks = admin("a@circaso.com")
            val asked = request(asks).also { open(it) }
            val twice = runCatching { approvals.confirm(asked.id, asks.step(), until) { _, _ -> null } }
            assertTrue(twice.isFailure)
            assertEquals(ApprovalState.OPEN, approvals.find(asked.id)?.state)
        }

    @Test
    fun `one process at a time tells people of a request, and a time once told stays`() =
        runBlocking<Unit> {
            val asks = admin("a@circaso.com")
            val asked = request(asks).copy(waitsUntil = now.plusSeconds(3_000)).also { open(it) }
            assertEquals(listOf(asked.id), approvals.untold(now, 10).map { it.id })
            val from = now.plusSeconds(60)
            val later = now.plusSeconds(30)
            val claims = List(6) { async(Dispatchers.IO) { approvals.claimNotices(asked.id, now, from, later) } }
            val claimed = claims.awaitAll().filterNotNull().single()
            assertEquals(from, claimed.notices.announcedFrom)
            assertTrue(approvals.untold(now, 10).isEmpty(), "not before its pause is over")

            val told = claimed.copy(waitsUntil = from, expiresAt = until.plusSeconds(60))
            val other = told.copy(notices = told.notices.copy(announcedFrom = from.plusSeconds(1)))
            assertNull(approvals.adminsTold(other, now), "another try's time")
            val written = approvals.adminsTold(told, now)
            assertEquals(told.copy(notices = told.notices.copy(adminsToldAt = now)), written)
            assertNull(approvals.adminsTold(told, now))
            assertEquals(1, approvals.untold(later, 10).size, "the owner is still missing")
            assertEquals(now, approvals.ownerTold(asked.id, now)?.notices?.ownerToldAt)
            assertTrue(approvals.untold(later, 10).isEmpty())
        }

    @Test
    fun `which admins were told of a request, and what, is kept for each`() =
        runBlocking<Unit> {
            val (asks, other) = admin("a@circaso.com") to admin("b@circaso.com")
            val (asked, another) = request(asks) to request(asks)
            open(asked)
            open(another)
            assertTrue(approvals.adminsAnnounced(asked.id).isEmpty())
            approvals.adminAnnounced(asked.id, asks.id, now)
            approvals.adminAnnounced(asked.id, other.id, now)
            approvals.adminAnnounced(asked.id, other.id, until)
            approvals.adminAnnounced(another.id, other.id, now)
            assertEquals(mapOf(asks.id to now, other.id to until), approvals.adminsAnnounced(asked.id))
        }

    @Test
    fun `a request that is decided is announced to nobody`() =
        runBlocking<Unit> {
            val asks = admin("a@circaso.com")
            val asked = request(asks).also { open(it) }
            val claimed = assertNotNull(approvals.claimNotices(asked.id, now, now, now))
            approvals.close(asked.id, ApprovalState.WITHDRAWN, asks.step())
            assertNull(approvals.adminsTold(claimed, now))
            assertNull(approvals.claimNotices(asked.id, now, now, now))
            assertTrue(approvals.untold(now, 10).isEmpty())
        }
}
