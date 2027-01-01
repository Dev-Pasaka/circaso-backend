package com.circaso.ramp

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryReason
import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.ramp.data.repositories.RecoveryCheckRepositoryImpl
import com.circaso.ramp.di.rampDatabaseSpec
import com.circaso.ramp.domain.models.RecoveryCheck
import com.circaso.ramp.domain.models.RecoveryVerdict
import com.circaso.shared.UserId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.sql.SQLException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recovery checks on PostgreSQL (`V22__recovery_checks.sql`): the attempt limit whoever races, and the guards. */
class RecoveryCheckDataTest {
    private val database: Database = TestPostgres.database(rampDatabaseSpec)
    private val rows = RecoveryCheckRepositoryImpl(database)
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)
    private val account = UserId.new()
    private val case = UUID.randomUUID()

    @BeforeTest
    fun clean() = TestPostgres.truncate("ramp")

    private fun sql(statement: String): Int =
        TestPostgres.superuser { connection -> connection.createStatement().use { it.executeUpdate(statement) } }

    private suspend fun reserve(
        caseId: UUID = case,
        at: Instant = now,
        userId: UserId = account,
    ) = rows.reserve(caseId, userId, DIDIT, at, at.minusSeconds(60))

    private suspend fun started(caseId: UUID = case, at: Instant = now): RecoveryCheck =
        rows.attach(reserve(caseId, at)!!, "session-${UUID.randomUUID()}", at.plusSeconds(86_400), at)!!

    private suspend fun fail(check: RecoveryCheck) =
        rows.settle(check.caseId, check.sessionId!!, failed(RecoveryReason.DOCUMENT), now)

    private fun failed(reason: RecoveryReason) = RecoveryVerdict(RecoveryAnswer.FAILED, reason)

    private val same = RecoveryVerdict(RecoveryAnswer.SAME, matchedKey = "key-1")

    @Test
    fun `a check is one row per case, written whole and found by its session`() =
        runBlocking<Unit> {
            assertNull(rows.find(case))
            val check = started()

            assertEquals(check, rows.find(case))
            assertEquals(check, rows.bySession(check.sessionId!!))
            assertEquals(1, check.attempts)
            val settled = assertNotNull(rows.settle(case, check.sessionId!!, same, now))
            assertEquals(settled, rows.find(case))
            assertEquals(
                Triple(RecoveryAnswer.SAME, "key-1", now),
                settled.run { Triple(answer, matchedKey, decidedAt) },
            )
        }

    @Test
    fun `callers racing for an attempt get one between them, and a case gets three`() =
        runBlocking<Unit> {
            suspend fun race() =
                List(12) { async(Dispatchers.Default) { reserve() } }.awaitAll().filterNotNull().single()

            repeat(RecoveryCheck.MAX_ATTEMPTS) { turn ->
                val reserved = race()
                assertEquals(turn + 1, reserved.attempts)
                fail(rows.attach(reserved, "session-$turn", null, now)!!)
            }

            val fourth = List(12) { async(Dispatchers.Default) { reserve() } }.awaitAll()
            assertTrue(fourth.all { it == null })
            assertEquals(RecoveryCheck.MAX_ATTEMPTS, rows.find(case)!!.attempts)
        }

    @Test
    fun `sessions replaced at the same moment count once each and never past three`() =
        runBlocking<Unit> {
            val check = started()
            val replaced =
                List(8) { index ->
                    async(Dispatchers.Default) { rows.replaceSession(check, "other-$index", null, now) }
                }.awaitAll().filterNotNull()
            assertEquals(2, replaced.single().attempts, "the others named a session that was gone")

            val last = rows.replaceSession(replaced.single(), "last", null, now)!!
            assertEquals(3, last.attempts)
            assertNull(rows.replaceSession(last, "one too many", null, now))
            assertEquals("last", rows.find(case)!!.sessionId)
        }

    @Test
    fun `an attempt is only for a check that failed, of the same account`() =
        runBlocking<Unit> {
            val check = started()
            assertNull(reserve(), "open")
            fail(check)
            assertNull(reserve(userId = UserId.new()), "another account")
            assertNotNull(reserve())

            for (verdict in listOf(same, RecoveryVerdict(RecoveryAnswer.DIFFERENT))) {
                val other = started(UUID.randomUUID())
                rows.settle(other.caseId, other.sessionId!!, verdict, now)
                assertNull(reserve(other.caseId))
            }
        }

    @Test
    fun `an attempt given back is not counted, and keeps why the one before it failed`() =
        runBlocking<Unit> {
            rows.release(reserve()!!, now)
            assertNull(rows.find(case))

            fail(started())
            rows.release(reserve()!!, now)
            val back = rows.find(case)!!
            assertEquals(
                Triple(RecoveryAnswer.FAILED, RecoveryReason.DOCUMENT, 1),
                back.run { Triple(answer, reason, attempts) },
            )
        }

    @Test
    fun `an abandoned attempt is taken over by one caller, and the first can no longer use it`() =
        runBlocking<Unit> {
            val first = reserve()!!
            val later = now.plusSeconds(61)
            assertNull(reserve(at = now.plusSeconds(30)), "it may still be asking")

            val taken = List(8) { async(Dispatchers.Default) { reserve(at = later) } }.awaitAll().filterNotNull()

            assertEquals(1, taken.single().attempts)
            assertNull(rows.attach(first, "too late", null, later))
            rows.release(first, later)
            assertNotNull(rows.attach(taken.single(), "session", null, later))
        }

    @Test
    fun `an answer moves only its own session, and only when it says something new`() =
        runBlocking<Unit> {
            val check = started()
            assertNull(rows.settle(case, "another session", same, now))
            assertNull(rows.settle(case, check.sessionId!!, RecoveryVerdict(RecoveryAnswer.PENDING), now))
            assertNotNull(rows.settle(case, check.sessionId!!, failed(RecoveryReason.DOCUMENT), now))
            assertNull(rows.settle(case, check.sessionId!!, failed(RecoveryReason.DOCUMENT), now))
            assertNotNull(rows.settle(case, check.sessionId!!, failed(RecoveryReason.LIVENESS), now))
            assertNotNull(rows.settle(case, check.sessionId!!, same, now))
            val back = assertNotNull(rows.settle(case, check.sessionId!!, RecoveryVerdict(RecoveryAnswer.PENDING), now))
            assertNull(back.matchedKey ?: back.reason ?: back.decidedAt)
        }

    @Test
    fun `a doubt once raised stays with the case, whatever its later readings say`() =
        runBlocking<Unit> {
            val check = started()
            assertFalse(fail(check)!!.hasRaisedDoubt)
            val session = check.sessionId!!
            assertTrue(rows.settle(case, session, RecoveryVerdict(RecoveryAnswer.DIFFERENT), now)!!.hasRaisedDoubt)
            assertTrue(fail(check)!!.hasRaisedDoubt)
            assertTrue(rows.settle(case, session, same, now)!!.hasRaisedDoubt)
        }

    @Test
    fun `the sweep's list is the open ones with a session, least recently asked first`() =
        runBlocking<Unit> {
            val (first, second, old, answered, starting) = List(5) { UUID.randomUUID() }
            started(first, now.minusSeconds(900))
            started(second, now.minusSeconds(1_800))
            started(old, now.minusSeconds(90_000))
            started(answered, now.minusSeconds(900)).let { rows.settle(it.caseId, it.sessionId!!, same, now) }
            reserve(starting, now.minusSeconds(900))

            suspend fun open(limit: Int = 10) =
                rows.open(now.minusSeconds(300), now.minusSeconds(86_400), limit).map { it.caseId }

            assertEquals(listOf(second, first), open())
            assertEquals(listOf(second), open(limit = 1))
            rows.touch(second, now)
            assertEquals(listOf(first), open())

            assertEquals(0, rows.forgetKeys(now))
            assertEquals(1, rows.forgetKeys(now.plusSeconds(1)))
            assertNull(rows.find(answered)!!.matchedKey)
        }

    @Test
    fun `the table itself refuses a fourth attempt, a key without a match, and an answer it doesn't know`() =
        runBlocking<Unit> {
            val check = started()
            assertFailsWith<SQLException> { sql("UPDATE ramp.recovery_checks SET attempts = 4") }
            assertFailsWith<SQLException> { sql("UPDATE ramp.recovery_checks SET matched_key = 'k'") }
            assertFailsWith<SQLException> { sql("UPDATE ramp.recovery_checks SET answer = 'VERIFIED'") }
            started(UUID.randomUUID())
            assertFailsWith<SQLException> {
                sql("UPDATE ramp.recovery_checks SET session_id = '${check.sessionId}'")
            }
        }

    @Test
    fun `the migration only adds - the settings of a server that doesn't know the column stay valid`() {
        val columns =
            TestPostgres.superuser { connection ->
                connection.createStatement().use { statement ->
                    statement
                        .executeQuery(
                            "SELECT is_nullable, column_default FROM information_schema.columns " +
                                "WHERE table_schema = 'ramp' AND table_name = 'settings' " +
                                "AND column_name = 'kyc_workflow_recovery'",
                        ).use { result ->
                            result.next()
                            result.getString(1) to result.getString(2)
                        }
                }
            }
        assertEquals("NO" to "''::text", columns)
    }
}
