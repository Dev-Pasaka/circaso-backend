package com.circaso.ramp

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.api.DatabaseException
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycCause
import com.circaso.integrations.api.KycCauseKind
import com.circaso.integrations.api.KycCheck
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycMatch
import com.circaso.integrations.api.KycProofs
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.data.repositories.BlockRepositoryImpl
import com.circaso.ramp.data.repositories.DatabaseTransactor
import com.circaso.ramp.data.repositories.MerchantRepositoryImpl
import com.circaso.ramp.data.repositories.PersonClearanceRepositoryImpl
import com.circaso.ramp.data.repositories.RecoveryCheckRepositoryImpl
import com.circaso.ramp.data.repositories.SettingsRepositoryImpl
import com.circaso.ramp.data.repositories.VerificationRepositoryImpl
import com.circaso.ramp.data.support.EnvelopeVault
import com.circaso.ramp.data.support.HmacIdentityKeys
import com.circaso.ramp.di.rampDatabaseSpec
import com.circaso.ramp.domain.models.ApprovalStanding
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.IdentityClaimLost
import com.circaso.ramp.domain.models.KycState
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.PersonClaim
import com.circaso.ramp.domain.models.PersonHold
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationChange
import com.circaso.ramp.domain.models.VerificationReason
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.models.VerifiedOutcome
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.support.HeldIdentities
import com.circaso.ramp.domain.support.PersonHolds
import com.circaso.ramp.domain.support.PersonKeys
import com.circaso.ramp.domain.support.SettingsBook
import com.circaso.ramp.domain.support.Verifications
import com.circaso.ramp.domain.usecases.BlockUser
import com.circaso.ramp.domain.usecases.RekeyIdentities
import com.circaso.ramp.domain.usecases.UnblockUser
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Identity verification on PostgreSQL (the ramp's own Flyway scripts, `V4__kyc.sql` among them): the row per subject
 * and environment, the guards outcomes move through, the unique index that lets one identity verify one account of
 * each kind, the block list's claims, and the settings the migration adds.
 */
class KycDataTest {
    private val database: Database = TestPostgres.database(rampDatabaseSpec)
    private val rows = VerificationRepositoryImpl(database)
    private val blocks = BlockRepositoryImpl(database)
    private val settingsRows = SettingsRepositoryImpl(database)
    private val transactor = DatabaseTransactor(database)
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)
    private val clock = TestClock(now)
    private val alerts = RecordingAlerts()
    private val frames = RecordingFrames()
    private val didit = FakeKycProvider(clock)
    private val kycProviders = FakeKycProviders(mapOf(DIDIT to didit))
    private val book = SettingsBook(settingsRows, alerts, FakeProviders(emptyMap()), kycProviders, clock)
    private val identities = HmacIdentityKeys { EnvelopeVault.masterKey(MASTER_KEY) }
    private val verifications =
        Verifications(
            rows,
            blocks,
            kycProviders,
            identities,
            book,
            transactor,
            frames,
            alerts,
            RecordingOutbox(),
            MemoryBus(),
            clock,
        )
    private val unblocking = UnblockUser(rows, blocks, transactor)
    private val barring = BlockUser(rows, blocks, kycProviders, identities, transactor, alerts, clock)
    private val personKeys = PersonKeys(rows, blocks, identities, transactor, kycProviders)

    @BeforeTest
    fun clean() =
        runBlocking<Unit> {
            TestPostgres.truncate("ramp")
            book.invalidate()
        }

    private fun sql(statement: String): Int =
        TestPostgres.superuser { connection -> connection.createStatement().use { it.executeUpdate(statement) } }

    private fun count(query: String): Int =
        TestPostgres.superuser { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }

    private fun pending(
        subject: Subject,
        environment: KycEnvironment = KycEnvironment.LIVE,
        sessionId: String = "session-${Uuid7.generate()}",
    ) = Verification(
        subject = subject,
        environment = environment,
        status = VerificationStatus.PENDING,
        reason = null,
        provider = DIDIT,
        sessionId = sessionId,
        sessionToken = "token",
        sessionUrl = "https://verify.test/session/token",
        sessionExpiresAt = now.plusSeconds(86_400),
        identityKey = null,
        attempts = 1,
        attemptDay = LocalDate.parse("2026-11-22"),
        attemptsOnDay = 1,
        startedAt = now,
        checkedAt = now,
        verifiedAt = null,
        createdAt = now,
        updatedAt = now,
    )

    private suspend fun started(subject: Subject, environment: KycEnvironment = KycEnvironment.LIVE): Verification =
        pending(subject, environment).also { rows.save(it) }

    private fun user() = Subject.user(UserId.new())

    @Test
    fun `a verification is one row per subject and environment, found by its session, written whole`() =
        runBlocking<Unit> {
            val amina = user()
            val live = started(amina)
            val sandbox = started(amina, KycEnvironment.SANDBOX)

            assertEquals(live, rows.find(amina, KycEnvironment.LIVE))
            assertEquals(sandbox, rows.bySession(sandbox.sessionId!!))
            assertEquals(
                listOf(KycEnvironment.SANDBOX, KycEnvironment.LIVE),
                rows.ofSubject(amina).map { it.environment },
            )
            assertNull(rows.find(user(), KycEnvironment.LIVE))
            assertNull(rows.bySession("nobody's"))

            // A new session replaces the row's session and counts; the first day it was made stays.
            val retried =
                live.copy(sessionId = "session-2", attempts = 2, attemptsOnDay = 2, createdAt = now.plusSeconds(60))
            rows.save(retried)
            val kept = rows.find(amina, KycEnvironment.LIVE)!!
            assertEquals("session-2" to 2, kept.sessionId to kept.attempts)
            assertEquals(now, kept.createdAt)
            assertNull(rows.bySession(live.sessionId!!), "the old session finds nobody now")
            assertEquals(2, count("SELECT count(*) FROM ramp.verifications"))
        }

    @Test
    fun `a move is guarded on the session, and only the caller that moved it is told`() =
        runBlocking<Unit> {
            val amina = user()
            val row = started(amina)
            val declined = VerificationChange(VerificationStatus.DECLINED, VerificationReason.FACE_MATCH)

            val moved = assertNotNull(rows.move(amina, row.environment, row.sessionId!!, declined, now.plusSeconds(5)))
            assertEquals(VerificationStatus.DECLINED to VerificationReason.FACE_MATCH, moved.status to moved.reason)
            assertEquals(now.plusSeconds(5), moved.checkedAt)
            assertNull(rows.move(amina, row.environment, row.sessionId!!, declined, now), "already exactly there")
            assertNull(rows.move(amina, row.environment, "another-session", declined, now), "not this row's session")
            assertNull(rows.move(amina, KycEnvironment.SANDBOX, row.sessionId!!, declined, now), "another environment")

            // The same status for another reason is a move; a status with no reason clears it.
            val other = VerificationChange(VerificationStatus.DECLINED, VerificationReason.DOCUMENT)
            assertEquals(
                VerificationReason.DOCUMENT,
                rows.move(amina, row.environment, row.sessionId!!, other, now)?.reason,
            )
            val review = VerificationChange(VerificationStatus.IN_REVIEW)
            assertNull(rows.move(amina, row.environment, row.sessionId!!, review, now)?.reason)
            assertNull(rows.move(amina, row.environment, row.sessionId!!, review, now))
            val resubmit = VerificationChange(VerificationStatus.PENDING, VerificationReason.RESUBMISSION_REQUESTED)
            assertNotNull(rows.move(amina, row.environment, row.sessionId!!, resubmit, now))
            assertNotNull(
                rows.move(amina, row.environment, row.sessionId!!, VerificationChange(VerificationStatus.PENDING), now),
            )
        }

    @Test
    fun `a decided check is counted once, and a new session keeps the count`() =
        runBlocking<Unit> {
            val amina = user()
            val row = started(amina)
            List(10) { async { rows.countFinished(amina, row.environment, row.sessionId!!) } }.awaitAll()
            rows.countFinished(amina, row.environment, "another-session")
            val counted = rows.find(amina, row.environment)!!
            assertEquals(1 to row.updatedAt, counted.finishedChecks to counted.updatedAt)

            rows.save(row.copy(sessionId = "session-2"))
            rows.countFinished(amina, row.environment, row.sessionId!!)
            assertEquals(1, rows.find(amina, row.environment)!!.finishedChecks, "the old session isn't the row's")
            rows.countFinished(amina, row.environment, "session-2")
            assertEquals(2, rows.find(amina, row.environment)!!.finishedChecks)

            rows.delete(amina, row.environment)
            rows.save(row)
            assertEquals(0, rows.find(amina, row.environment)!!.finishedChecks, "a reset starts over")
        }

    @Test
    fun `submitted is kept with the row, is a move of its own, and is cleared by every other outcome`() =
        runBlocking<Unit> {
            val amina = user()
            val row = started(amina)
            assertFalse(rows.find(amina, row.environment)!!.isSubmitted, "a started check is not a finished one")
            val submitted = VerificationChange(VerificationStatus.PENDING, isSubmitted = true)

            val moved = assertNotNull(rows.move(amina, row.environment, row.sessionId!!, submitted, now))
            assertTrue(moved.isSubmitted && moved.status == VerificationStatus.PENDING)
            assertNotNull(moved.sessionToken, "the link is kept: a step may be asked for again")
            assertNull(rows.move(amina, row.environment, row.sessionId!!, submitted, now), "already exactly there")
            assertTrue(rows.bySession(row.sessionId!!)!!.isSubmitted)

            // Back in the check is a move too; and any other outcome clears it.
            val pending = VerificationChange(VerificationStatus.PENDING)
            assertFalse(assertNotNull(rows.move(amina, row.environment, row.sessionId!!, pending, now)).isSubmitted)
            rows.move(amina, row.environment, row.sessionId!!, submitted, now)
            val review = VerificationChange(VerificationStatus.IN_REVIEW)
            assertFalse(assertNotNull(rows.move(amina, row.environment, row.sessionId!!, review, now)).isSubmitted)

            val bob = user()
            val bobs = started(bob)
            rows.move(bob, bobs.environment, bobs.sessionId!!, submitted, now)
            val verified = rows.verify(bob, bobs.environment, bobs.sessionId!!, "key-bob", null, now)
            assertFalse(assertIs<VerifiedOutcome.Moved>(verified).verification.isSubmitted)

            // Written whole by a new session: a new check starts unfinished.
            rows.move(amina, row.environment, row.sessionId!!, submitted, now)
            rows.save(row.copy(sessionId = "session-2"))
            assertFalse(rows.find(amina, row.environment)!!.isSubmitted)
        }

    @Test
    fun `racing outcomes for one session are applied once`() =
        runBlocking<Unit> {
            val amina = user()
            val row = started(amina)
            val declined = VerificationChange(VerificationStatus.DECLINED, VerificationReason.DOCUMENT)

            val moves =
                List(
                    10,
                ) { async { rows.move(amina, row.environment, row.sessionId!!, declined, now) } }.awaitAll()
            assertEquals(1, moves.count { it != null })

            val bob = user()
            val bobs = started(bob)
            val verifies =
                List(
                    10,
                ) { async { rows.verify(bob, bobs.environment, bobs.sessionId!!, "key-bob", null, now) } }.awaitAll()
            assertEquals(1, verifies.count { it is VerifiedOutcome.Moved })
            assertEquals(9, verifies.count { it == VerifiedOutcome.AlreadyThere })
        }

    @Test
    fun `verifying claims the identity, clears the link, and one identity verifies one account of each kind`() =
        runBlocking<Unit> {
            val amina = user()
            val row = started(amina)

            val outcome = rows.verify(amina, row.environment, row.sessionId!!, "identity-1", null, now.plusSeconds(9))

            val verified = assertIs<VerifiedOutcome.Moved>(outcome).verification
            assertEquals(VerificationStatus.VERIFIED to "identity-1", verified.status to verified.identityKey)
            assertEquals(now.plusSeconds(9), verified.verifiedAt)
            assertNull(verified.sessionToken)
            assertNull(verified.sessionUrl)
            assertNull(verified.sessionExpiresAt)
            assertEquals(row.sessionId, verified.sessionId, "the session stays: a later webhook still finds the row")

            // A second user with the same identity loses the claim, and nothing of theirs is written.
            val bob = user()
            val bobs = started(bob)
            assertEquals(
                VerifiedOutcome.IdentityInUse,
                rows.verify(bob, bobs.environment, bobs.sessionId!!, "identity-1", null, now),
            )
            val after = rows.find(bob, KycEnvironment.LIVE)!!
            assertEquals(VerificationStatus.PENDING, after.status)
            assertNull(after.identityKey)

            // A merchant is another kind, the sandbox another environment: neither collides.
            val merchant = Subject.merchant(MerchantId.new())
            val merchants = started(merchant)
            assertIs<VerifiedOutcome.Moved>(
                rows.verify(merchant, merchants.environment, merchants.sessionId!!, "identity-1", null, now),
            )
            val tester = started(bob, KycEnvironment.SANDBOX)
            assertIs<VerifiedOutcome.Moved>(
                rows.verify(bob, tester.environment, tester.sessionId!!, "identity-1", null, now),
            )

            // No key (the sandbox) claims nothing: any number of subjects verify.
            val carol = started(user(), KycEnvironment.SANDBOX)
            val dan = started(user(), KycEnvironment.SANDBOX)
            assertIs<VerifiedOutcome.Moved>(
                rows.verify(carol.subject, carol.environment, carol.sessionId!!, null, null, now),
            )
            assertIs<VerifiedOutcome.Moved>(rows.verify(dan.subject, dan.environment, dan.sessionId!!, null, null, now))
        }

    @Test
    fun `two accounts racing to verify one identity - exactly one wins`() =
        runBlocking<Unit> {
            val contenders = List(8) { started(user()) }

            val outcomes =
                contenders
                    .map {
                        async {
                            runCatching {
                                rows.verify(
                                    it.subject,
                                    it.environment,
                                    it.sessionId!!,
                                    "one-identity",
                                    null,
                                    now,
                                )
                            }
                        }
                    }.awaitAll()

            assertEquals(1, outcomes.count { it.getOrNull() is VerifiedOutcome.Moved })
            assertEquals(
                7,
                outcomes.count {
                    it.getOrNull() == VerifiedOutcome.IdentityInUse ||
                        it.exceptionOrNull() is IdentityClaimLost
                },
            )
            assertEquals(1, count("SELECT count(*) FROM ramp.verifications WHERE identity_key = 'one-identity'"))
        }

    @Test
    fun `a person key is claimed like the document's - once per kind, kept through a new session`() =
        runBlocking<Unit> {
            val amina = started(user())
            val bob = started(user())
            val merchant = started(Subject.merchant(MerchantId.new()))

            suspend fun verify(row: Verification, document: String) =
                rows.verify(row.subject, row.environment, row.sessionId!!, document, "person-1", now)

            assertIs<VerifiedOutcome.Moved>(verify(amina, "her-card"))
            assertEquals(VerifiedOutcome.IdentityInUse, verify(bob, "her-passport"))
            assertNull(rows.find(bob.subject, KycEnvironment.LIVE)!!.personKey)
            assertIs<VerifiedOutcome.Moved>(verify(merchant, "her-card"), "a merchant is another kind")
            assertEquals(amina.subject, rows.byPersonKey(SubjectKind.USER, KycEnvironment.LIVE, "person-1")?.subject)

            rows.save(pending(amina.subject, sessionId = "session-again"))
            assertEquals("person-1", rows.find(amina.subject, KycEnvironment.LIVE)!!.personKey)
        }

    /** [subject] verified, and then started again on a new session. */
    private suspend fun verifiedAgain(
        subject: Subject,
        identityKey: String,
        personKey: String?,
    ): Verification {
        val first = started(subject)
        rows.verify(subject, first.environment, first.sessionId!!, identityKey, personKey, now)
        return started(subject)
    }

    @Test
    fun `an account keeps the keys it holds unless the same person verifies it again`() =
        runBlocking<Unit> {
            suspend fun again(
                row: Verification,
                document: String,
                person: String?,
            ) = rows.verify(row.subject, row.environment, row.sessionId!!, document, person, now)

            suspend fun keys(row: Verification) =
                rows.find(row.subject, KycEnvironment.LIVE)!!.let { it.identityKey to it.personKey }

            val amina = verifiedAgain(user(), "card-1", "person-1")
            assertEquals(VerifiedOutcome.IdentityChanged, again(amina, "card-2", "person-2"))
            assertEquals(VerifiedOutcome.IdentityChanged, again(amina, "card-1", "person-2"))
            assertEquals("card-1" to "person-1", keys(amina))
            assertEquals(VerificationStatus.PENDING, rows.find(amina.subject, KycEnvironment.LIVE)!!.status)
            assertIs<VerifiedOutcome.Moved>(again(amina, "passport-1", "person-1"))
            assertEquals("passport-1" to "person-1", keys(amina))
            assertEquals(VerifiedOutcome.AlreadyThere, again(amina, "card-2", "person-2"), "verified already")

            val older = verifiedAgain(user(), "card-3", null)
            assertEquals(VerifiedOutcome.IdentityChanged, again(older, "card-4", "person-3"))
            assertIs<VerifiedOutcome.Moved>(again(older, "card-3", "person-3"))
            assertEquals("card-3" to "person-3", keys(older))
        }

    @Test
    fun `holding an account keeps the document it was verified with, and takes one where it has none`() =
        runBlocking<Unit> {
            val amina = verifiedAgain(user(), "card-1", "person-1")
            rows.hold(amina.subject, amina.environment, amina.sessionId!!, "unnumbered", now)
            val held = rows.find(amina.subject, KycEnvironment.LIVE)!!
            assertEquals("card-1" to "person-1", held.identityKey to held.personKey)
            assertEquals(VerificationReason.IDENTITY_UNCONFIRMED, held.reason)

            val bob = started(user())
            rows.hold(bob.subject, bob.environment, bob.sessionId!!, "unnumbered", now)
            assertEquals("unnumbered", rows.find(bob.subject, KycEnvironment.LIVE)!!.identityKey)
        }

    @Test
    fun `a held document of somebody never verified gives way to the next one, held or approved`() =
        runBlocking<Unit> {
            val bob = started(user())
            rows.hold(bob.subject, bob.environment, bob.sessionId!!, "passport", now)
            val again = started(bob.subject)
            rows.hold(again.subject, again.environment, again.sessionId!!, "other passport", now)
            assertEquals("other passport", rows.find(bob.subject, KycEnvironment.LIVE)!!.identityKey)

            val third = started(bob.subject)
            val verified = rows.verify(third.subject, third.environment, third.sessionId!!, "card", "person", now)
            assertEquals(listOf("card", "person"), assertIs<VerifiedOutcome.Moved>(verified).verification.identityKeys)
        }

    private suspend fun live(subject: Subject) = rows.find(subject, KycEnvironment.LIVE)!!

    @Test
    fun `the approved session outlives the checks started after it, and is forgotten once it is taken back`() =
        runBlocking<Unit> {
            val row = started(user())
            assertNull(live(row.subject).approvedSessionId)
            rows.verify(row.subject, row.environment, row.sessionId!!, "card-1", "person-1", now)
            assertEquals(row.sessionId, live(row.subject).approvedSessionId)

            val second = started(row.subject)
            val declined = VerificationChange(VerificationStatus.DECLINED, VerificationReason.DOCUMENT)
            rows.move(second.subject, second.environment, second.sessionId!!, declined, now)
            started(row.subject)
            assertEquals(row.sessionId, live(row.subject).approvedSessionId)

            val other = started(user())
            rows.verify(other.subject, other.environment, other.sessionId!!, "card-2", "person-2", now)
            rows.move(other.subject, other.environment, other.sessionId!!, declined, now)
            assertNull(live(other.subject).approvedSessionId, "a reviewer took it back")
            started(other.subject)
            assertNull(live(other.subject).approvedSessionId)
            assertTrue(live(other.subject).wasVerified, "and the account still keeps its person")
        }

    private val documentExpired =
        VerificationChange(VerificationStatus.EXPIRED, VerificationReason.DOCUMENT_EXPIRED)

    private fun named(subject: Subject): String? =
        text("SELECT approved_session_id FROM ramp.verifications WHERE subject_id = '${subject.id}'")

    @Test
    fun `a check held as somebody else never becomes the approved one, not even when its document expires`() =
        runBlocking<Unit> {
            val owner = started(user())
            rows.verify(owner.subject, owner.environment, owner.sessionId!!, "card-1", "person-1", now)
            rows.move(owner.subject, owner.environment, owner.sessionId!!, documentExpired, now)

            val thief = started(owner.subject)
            val refused = rows.verify(thief.subject, thief.environment, thief.sessionId!!, "card-2", "person-2", now)
            assertEquals(VerifiedOutcome.IdentityChanged, refused)
            val review = VerificationChange(VerificationStatus.IN_REVIEW, VerificationReason.IDENTITY_CHANGED)
            rows.move(thief.subject, thief.environment, thief.sessionId!!, review, now)
            rows.move(thief.subject, thief.environment, thief.sessionId!!, documentExpired, now)
            started(owner.subject)

            assertEquals(owner.sessionId, named(owner.subject))
            assertEquals(owner.sessionId, live(owner.subject).approvedSessionId)
        }

    @Test
    fun `a first try held for staff names no approved session when its document expires`() =
        runBlocking<Unit> {
            val bob = started(user())
            rows.hold(bob.subject, bob.environment, bob.sessionId!!, "passport", now)
            rows.move(bob.subject, bob.environment, bob.sessionId!!, documentExpired, now)
            started(bob.subject)

            assertNull(named(bob.subject))
            assertFalse(live(bob.subject).wasVerified)
        }

    private val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
    private val newCard = KycDocument("KEN", "Identity Card", "200000025", "10000008")

    private suspend fun liveSettings(): RampSettings {
        val current = book.of(TESTNET)
        val live = current.copy(kycRequired = true, kycEnvironment = KycEnvironment.LIVE, kycWorkflowUser = "wf-user")
        settingsRows.update(live, null, "staff", now)
        book.invalidate()
        return book.of(TESTNET)
    }

    /** Passed checks, the face linked to the account's checks in [sessions]; [hasEvery] false: the list is full. */
    private fun facesOf(
        subject: Subject,
        sessions: List<String?>,
        hasEvery: Boolean = true,
        isBlocklisted: Boolean? = false,
        isFaceMatched: Boolean = true,
    ): KycProofs {
        val faces = sessions.map { KycMatch(subject.reference, it, isBlocklisted) }
        return KycProofs(true, true, isFaceMatched, false, hasEvery, emptyList(), faces)
    }

    /** One whole check of [subject] over the real table: its approved document has expired, and [document] passes. */
    private suspend fun approvedAgain(
        subject: Subject,
        proofs: KycProofs?,
        document: KycDocument = newCard,
    ): String {
        rows.find(subject, KycEnvironment.LIVE)?.let { row ->
            rows.move(subject, KycEnvironment.LIVE, row.sessionId!!, documentExpired, now)
        }
        clock.advance(86_400)
        verifications.start(subject, liveSettings())
        val session = didit.sessionOf(subject)
        didit.set(session, KycStatus.APPROVED, document, proofs = proofs)
        verifications.refresh(rows.bySession(session)!!)
        assertTrue(verifications.isVerified(subject, KycEnvironment.LIVE), "nobody is refused for it")
        return session
    }

    @Test
    fun `a new approval becomes the approved session only when the face is linked to the one before`() =
        runBlocking<Unit> {
            val amina = user()
            val first = approvedAgain(amina, proofs = null, document = card)
            assertEquals(first, named(amina), "the first approval has nothing before it")

            val second = approvedAgain(amina, facesOf(amina, listOf(first)))
            assertEquals(second, named(amina))
            val third = approvedAgain(amina, facesOf(amina, listOf(first, second), hasEvery = false))
            assertEquals(third, named(amina), "a link that is there counts, however full the list")

            val forged = approvedAgain(amina, facesOf(amina, emptyList()))
            assertEquals(third, named(amina))
            assertEquals(third, live(amina).approvedSessionId, "though the row's own session was approved")
            approvedAgain(amina, facesOf(amina, listOf(forged)))
            assertEquals(third, named(amina), "linked to one that was never linked itself")
            val back = approvedAgain(amina, facesOf(amina, listOf(third)))
            assertEquals(back, named(amina), "the owner again")
        }

    @Test
    fun `whatever doesn't clearly link the face leaves the approved session as it was`() =
        runBlocking<Unit> {
            val amina = user()
            val first = approvedAgain(amina, proofs = null, document = card)
            val unlinked =
                listOf(
                    null,
                    facesOf(amina, emptyList(), hasEvery = false),
                    facesOf(amina, listOf(null)),
                    facesOf(amina, listOf(""), isBlocklisted = false),
                    facesOf(user(), listOf(first)),
                    facesOf(amina, listOf(first), isBlocklisted = null),
                    facesOf(amina, listOf(first), isBlocklisted = true),
                    facesOf(amina, listOf(first), isFaceMatched = false),
                )
            for (proofs in unlinked) {
                approvedAgain(amina, proofs)
                assertEquals(first, named(amina))
            }
        }

    @Test
    fun `an account whose approved session isn't known never gets one from a later approval`() =
        runBlocking<Unit> {
            for (unknown in listOf("''", "NULL")) {
                val amina = user()
                val first = approvedAgain(amina, proofs = null, document = card)
                rows.move(amina, KycEnvironment.LIVE, first, documentExpired, now)
                started(amina)
                sql("UPDATE ramp.verifications SET approved_session_id = $unknown WHERE subject_id = '${amina.id}'")

                approvedAgain(amina, facesOf(amina, listOf(first)))

                assertEquals("", named(amina))
                assertNull(live(amina).approvedSessionId)
                sql("DELETE FROM ramp.verifications")
            }
        }

    @Test
    fun `an approval taken back never stands again because its document expired`() =
        runBlocking<Unit> {
            val takenBack =
                listOf(
                    VerificationChange(VerificationStatus.DECLINED, VerificationReason.DOCUMENT),
                    VerificationChange(VerificationStatus.IN_REVIEW),
                    VerificationChange(VerificationStatus.PENDING, VerificationReason.RESUBMISSION_REQUESTED),
                )
            // As this server names the session, and as an older one leaves it.
            for (named in listOf(true, false)) {
                for (change in takenBack) {
                    val row = started(user())
                    val (subject, environment, session) = Triple(row.subject, row.environment, row.sessionId!!)
                    rows.verify(subject, environment, session, "card-$session", null, now)
                    if (!named) sql("UPDATE ramp.verifications SET approved_session_id = NULL")

                    rows.move(subject, environment, session, change, now)
                    rows.move(subject, environment, session, documentExpired, now)

                    assertNull(live(subject).approvedSessionId, "$change")
                    assertTrue(live(subject).wasVerified, "the account keeps its person")
                    val next = started(subject)
                    assertNull(live(subject).approvedSessionId, "$change")
                    val other = rows.verify(subject, environment, next.sessionId!!, "other", "somebody else", now)
                    assertEquals(VerifiedOutcome.IdentityChanged, other)
                }
            }
        }

    @Test
    fun `an approval an older server took back doesn't stand again either`() =
        runBlocking<Unit> {
            val row = started(user())
            rows.verify(row.subject, row.environment, row.sessionId!!, "card-1", "person-1", now)
            sql("UPDATE ramp.verifications SET status = 'DECLINED', reason = 'document'")

            rows.move(row.subject, row.environment, row.sessionId!!, documentExpired, now)

            assertNull(live(row.subject).approvedSessionId)
            assertTrue(live(row.subject).wasVerified)
        }

    @Test
    fun `a session put back by the same reviewer who took it away is the approved one again`() =
        runBlocking<Unit> {
            val amina = user()
            val first = approvedAgain(amina, proofs = null, document = card)
            val declined = VerificationChange(VerificationStatus.DECLINED, VerificationReason.DOCUMENT)
            rows.move(amina, KycEnvironment.LIVE, first, declined, now)
            assertNull(live(amina).approvedSessionId)
            verifications.refresh(live(amina))
            assertEquals(first, live(amina).approvedSessionId)
        }

    @Test
    fun `a row an older server verified keeps its approved session and its person`() =
        runBlocking<Unit> {
            val row = started(user())
            rows.verify(row.subject, row.environment, row.sessionId!!, "card-1", null, now)
            sql("UPDATE ramp.verifications SET approved_session_id = NULL")
            assertEquals(row.sessionId, live(row.subject).approvedSessionId)

            val next = started(row.subject)
            assertEquals(row.sessionId, live(row.subject).approvedSessionId)
            assertEquals(
                VerifiedOutcome.IdentityChanged,
                rows.verify(next.subject, next.environment, next.sessionId!!, "card-2", "person-2", now),
            )
        }

    @Test
    fun `the migration names the approved session where it is known and guards the accounts where it isn't`() =
        runBlocking<Unit> {
            val verified = VerificationStatus.VERIFIED to null
            val expired = VerificationStatus.EXPIRED to "document_expired"
            val rechecking = VerificationStatus.PENDING to null
            val held = VerificationStatus.IN_REVIEW to "identity_unconfirmed"
            val lapsed = VerificationStatus.EXPIRED to "session_expired"

            suspend fun older(
                state: Pair<VerificationStatus, String?>,
                key: String?,
                environment: KycEnvironment = KycEnvironment.LIVE,
                wasApproved: Boolean = state == verified || state == expired,
            ): Pair<Verification, () -> String?> {
                val row = started(user(), environment)
                val reason = state.second?.let { "'$it'" } ?: "NULL"
                val identity = key?.let { "'$it'" } ?: "NULL"
                val at = if (wasApproved) "now()" else "NULL"
                sql(
                    "UPDATE ramp.verifications SET status = '${state.first}', reason = $reason, " +
                        "identity_key = $identity, verified_at = $at WHERE session_id = '${row.sessionId}'",
                )
                val query = "SELECT approved_session_id FROM ramp.verifications WHERE session_id = '${row.sessionId}'"
                return row to { text(query) }
            }
            val named = listOf(older(verified, "k1"), older(expired, "k2"))
            val guarded =
                listOf(
                    older(rechecking, "k3"),
                    older(lapsed, "k4"),
                    older(expired, "k6", wasApproved = false),
                )
            val neither =
                listOf(older(rechecking, null), older(held, "k5"), older(verified, null, KycEnvironment.SANDBOX))

            backfill().forEach { sql(it) }

            named.forEach { (row, approved) -> assertEquals(row.sessionId, approved()) }
            guarded.forEach { (row, approved) ->
                assertEquals("", approved())
                assertNull(rows.bySession(row.sessionId!!)!!.approvedSessionId, "which one isn't known")
                assertTrue(rows.bySession(row.sessionId!!)!!.wasVerified)
            }
            neither.forEach { (_, approved) -> assertNull(approved()) }
        }

    @Test
    fun `the migration and the code agree on which approvals stand, in every state`() =
        runBlocking<Unit> {
            val reasons = listOf("NULL", "'document_expired'", "'session_expired'", "'identity_changed'")
            for (status in VerificationStatus.entries) {
                for (reason in reasons) {
                    for (at in listOf("NULL", "now()")) {
                        val row = started(user())
                        sql(
                            "UPDATE ramp.verifications SET status = '$status', reason = $reason, verified_at = $at, " +
                                "identity_key = '${row.sessionId}' WHERE session_id = '${row.sessionId}'",
                        )
                    }
                }
            }
            val expected = allRows().associate { it.subject to it.approvedSessionId.orEmpty() }

            backfill().forEach { sql(it) }

            assertEquals(expected, expected.mapValues { named(it.key) })
            assertTrue(expected.values.any { it.isEmpty() } && expected.values.any { it.isNotEmpty() })
        }

    // Staff settling a held account

    private val outbox = RecordingOutbox()
    private val held =
        HeldIdentities(rows, kycProviders, identities, verifications, transactor, outbox, alerts, MemoryBus(), clock)
    private val stranger = KycDocument("KEN", "Identity Card", "200000066", "10000032")

    private val identityChanged =
        VerificationChange(VerificationStatus.IN_REVIEW, VerificationReason.IDENTITY_CHANGED)

    /** Somebody else is approved on [subject]'s account over the real table; its row before that. */
    private suspend fun takenOver(subject: Subject): Verification {
        approvedAgain(subject, proofs = null, document = card)
        val first = live(subject)
        didit.set(first.sessionId!!, KycStatus.DOCUMENT_EXPIRED, card)
        verifications.refresh(first)
        val owners = live(subject)
        clock.advance(86_400)
        verifications.start(subject, liveSettings())
        didit.approve(didit.sessionOf(subject), stranger)
        verifications.refresh(live(subject))
        assertTrue(live(subject).isHeldFromOwner)
        return owners
    }

    private suspend fun keep(row: Verification) = held.keepOwner(row.subject, row.environment, row.updatedAt)

    @Test
    fun `keeping the owner writes back their session, date and keys, and nothing of the newcomer's`() =
        runBlocking<Unit> {
            val owners = takenOver(user())
            val before = live(owners.subject)

            assertIs<Resource.Success<Verification>>(keep(before))

            val kept = live(owners.subject)
            assertEquals(VerificationStatus.EXPIRED to VerificationReason.DOCUMENT_EXPIRED, kept.status to kept.reason)
            assertEquals(owners.identityKeys to owners.sessionId, kept.identityKeys to kept.sessionId)
            assertEquals(owners.verifiedAt, kept.verifiedAt)
            assertEquals(owners.sessionId, kept.approvedSessionId)
            assertNull(kept.startedAt ?: kept.sessionToken ?: kept.sessionUrl ?: kept.sessionExpiresAt)
            assertEquals(before.attempts, kept.attempts)
            assertNull(rows.bySession(before.sessionId!!), "a webhook for the dropped session finds nobody")
            assertEquals(1, outbox.written.size)
        }

    @Test
    fun `a date is kept for the approved session alone, through every check started after it`() =
        runBlocking<Unit> {
            val row = started(user())
            rows.verify(row.subject, row.environment, row.sessionId!!, "card-1", "person-1", now)
            assertEquals(now, live(row.subject).approvedSessionAt)
            repeat(2) {
                started(row.subject)
                assertEquals(now, live(row.subject).approvedSessionAt)
            }
            val linked = live(row.subject)
            val later = now.plusSeconds(60)
            val own = setOf(row.sessionId)
            rows.verify(row.subject, row.environment, linked.sessionId!!, "card-1", "person-1", later, own)
            assertEquals(later, live(row.subject).approvedSessionAt)
            started(row.subject)
            assertEquals(
                linked.sessionId to later,
                live(row.subject).let { it.approvedSessionId to it.approvedSessionAt },
            )

            // Verified again with nothing to link the face: the older session stays, and so does its date.
            val unlinked = live(row.subject)
            rows.verify(row.subject, row.environment, unlinked.sessionId!!, "card-1", "person-1", later.plusSeconds(60))
            assertEquals(later, live(row.subject).approvedSessionAt)
            started(row.subject)
            assertEquals(
                linked.sessionId to later,
                live(row.subject).let { it.approvedSessionId to it.approvedSessionAt },
            )
        }

    private fun approvedAt(subject: Subject): String? =
        text("SELECT approved_at FROM ramp.verifications WHERE subject_id = '${subject.id}'")

    @Test
    fun `a date never outlives the session it is for, so an older server can't bring it back`() =
        runBlocking<Unit> {
            val row = started(user())
            rows.verify(row.subject, row.environment, row.sessionId!!, "card-1", "person-1", now)
            val second = started(row.subject)
            assertNotNull(approvedAt(row.subject))
            val later = now.plusSeconds(60)
            val own = setOf(row.sessionId)
            rows.verify(row.subject, row.environment, second.sessionId!!, "card-1", "person-1", later, own)
            assertNull(approvedAt(row.subject), "the row's own session is the reference: verified_at says it")

            // An older server starts a check: it knows neither column, and leaves both.
            sql(
                "UPDATE ramp.verifications SET session_id = 'older-${row.subject.id}', verified_at = NULL, " +
                    "status = 'PENDING' WHERE subject_id = '${row.subject.id}'",
            )
            assertEquals(second.sessionId, live(row.subject).approvedSessionId)
            assertNull(live(row.subject).approvedSessionAt, "unknown, which counts as recent, not the first date")
        }

    @Test
    fun `a check without an ID number on a verified account survives the reset and goes back to the owner`() =
        runBlocking<Unit> {
            for (subject in listOf(user(), Subject.merchant(MerchantId.new()))) {
                val first = started(subject)
                rows.verify(subject, first.environment, first.sessionId!!, "card-1", "person-1", now)
                rows.move(subject, first.environment, first.sessionId!!, documentExpired, now)
                val second = started(subject)
                rows.hold(subject, second.environment, second.sessionId!!, "unnumbered", now.plusSeconds(1))
                val before = live(subject)

                assertIs<Resource.Error>(verifications.reset(subject, KycEnvironment.LIVE))
                assertEquals(before, live(subject))
                assertIs<Resource.Success<Verification>>(keep(before))
                assertEquals(listOf("card-1", "person-1"), live(subject).identityKeys)
            }
            val newcomer = started(user())
            rows.hold(newcomer.subject, newcomer.environment, newcomer.sessionId!!, "first try", now)
            assertIs<Resource.Success<Boolean>>(verifications.reset(newcomer.subject, KycEnvironment.LIVE))
        }

    @Test
    fun `a row is settled once, only while it is held and only as it was read`() =
        runBlocking<Unit> {
            val row = started(user())
            assertNull(rows.settleHeld(row.subject, row.environment, row.updatedAt) { it }, "not held")
            val heldRow =
                rows.move(
                    row.subject,
                    row.environment,
                    row.sessionId!!,
                    identityChanged,
                    now.plusSeconds(1),
                )!!
            val earlier = heldRow.updatedAt.minusSeconds(1)
            assertNull(rows.settleHeld(row.subject, row.environment, earlier) { it }, "moved since")
            assertNull(rows.settleHeld(row.subject, KycEnvironment.SANDBOX, heldRow.updatedAt) { it })

            val settled =
                List(10) {
                    async(Dispatchers.Default) {
                        rows.settleHeld(row.subject, row.environment, heldRow.updatedAt) {
                            it.keptForOwner(ApprovalStanding.NONE, now.plusSeconds(2))
                        }
                    }
                }.awaitAll()
            assertEquals(1, settled.count { it != null })
        }

    @Test
    fun `keeping the owner while the webhook, the sweep and another admin arrive always ends with the owner`() =
        runBlocking<Unit> {
            repeat(20) {
                val owners = takenOver(user())
                val before = live(owners.subject)

                val answers =
                    listOf(
                        async(Dispatchers.Default) { keep(before) },
                        async(Dispatchers.Default) { verifications.refresh(before) },
                        async(
                            Dispatchers.Default,
                        ) { rows.bySession(before.sessionId!!)?.let { verifications.refresh(it) } },
                        async(Dispatchers.Default) { keep(before) },
                    ).awaitAll()

                assertEquals(1, answers.count { it is Resource.Success<*> })
                verifications.refresh(before)
                val kept = live(owners.subject)
                assertEquals(VerificationReason.DOCUMENT_EXPIRED, kept.reason)
                assertEquals(owners.identityKeys to owners.sessionId, kept.identityKeys to kept.sessionId)
                rows.delete(owners.subject, KycEnvironment.LIVE)
            }
        }

    @Test
    fun `a check the provider takes back at the same moment ends declined or with the owner, never in between`() =
        runBlocking<Unit> {
            repeat(20) {
                val owners = takenOver(user())
                val before = live(owners.subject)
                didit.decline(before.sessionId!!)

                val kept = async(Dispatchers.Default) { keep(before) }
                val declined = async(Dispatchers.Default) { verifications.refresh(before) }
                declined.await()

                val after = live(owners.subject)
                val session = if (kept.await() is Resource.Success) owners.sessionId else before.sessionId
                val expected =
                    if (kept.await() is Resource.Success) VerificationStatus.EXPIRED else VerificationStatus.DECLINED
                assertEquals(expected to session, after.status to after.sessionId)
                assertEquals(owners.identityKeys to owners.sessionId, after.identityKeys to after.approvedSessionId)
                rows.delete(owners.subject, KycEnvironment.LIVE)
            }
        }

    @Test
    fun `a reset never erases a held account, whichever of the two arrives first`() =
        runBlocking<Unit> {
            repeat(20) {
                val subject = user()
                approvedAgain(subject, proofs = null, document = card)
                rows.move(subject, KycEnvironment.LIVE, live(subject).sessionId!!, documentExpired, now)
                clock.advance(86_400)
                verifications.start(subject, liveSettings())
                didit.approve(didit.sessionOf(subject), stranger)
                val pending = live(subject)

                val reset =
                    async(Dispatchers.Default) {
                        verifications.resetVerified(subject, KycEnvironment.LIVE, pending.updatedAt)
                    }
                val holding = async(Dispatchers.Default) { verifications.refresh(pending) }
                val isHeld = holding.await().verification.isHeldFromOwner

                assertEquals(isHeld, reset.await() is Resource.Error, "a hold that came first is never erased")
                assertEquals(isHeld, rows.find(subject, KycEnvironment.LIVE)?.isHeldFromOwner ?: false)
                rows.delete(subject, KycEnvironment.LIVE)
            }
        }

    @Test
    fun `one admin never resets a person who is being verified in that moment`() =
        runBlocking<Unit> {
            repeat(20) {
                val subject = user()
                verifications.start(subject, liveSettings())
                didit.approve(didit.sessionOf(subject), card)
                val pending = live(subject)

                val reset = async(Dispatchers.Default) { verifications.reset(subject, KycEnvironment.LIVE) }
                val approving = async(Dispatchers.Default) { verifications.refresh(pending) }
                approving.await()

                val after = rows.find(subject, KycEnvironment.LIVE)
                assertEquals(
                    reset.await() is Resource.Error,
                    after != null,
                    "erased before the approval, or not at all",
                )
                if (after != null) assertEquals(VerificationStatus.VERIFIED, after.status)
                rows.delete(subject, KycEnvironment.LIVE)
            }
        }

    @Test
    fun `the instant staff read is the row's version to the microsecond`() =
        runBlocking<Unit> {
            val row = started(user())
            val at = Instant.parse("2027-01-01T08:00:00.123456Z")
            rows.verify(row.subject, row.environment, row.sessionId!!, "card-1", "person-1", at)
            val early = verifications.resetVerified(row.subject, KycEnvironment.LIVE, at.minusNanos(1_000))
            assertIs<Resource.Error>(early)
            val sent = Instant.parse(live(row.subject).updatedAt.toString())
            assertIs<Resource.Success<Boolean>>(verifications.resetVerified(row.subject, KycEnvironment.LIVE, sent))
            assertNull(rows.find(row.subject, KycEnvironment.LIVE))
        }

    private suspend fun allRows(): List<Verification> = rows.withoutPersonKey(KycEnvironment.LIVE, null, 1_000)

    /** The migration's own updates, run again over rows as an older server left them. */
    private fun backfill(): List<String> =
        javaClass
            .getResource("/db/ramp/V22__recovery_checks.sql")!!
            .readText()
            .lines()
            .joinToString("\n") { it.substringBefore("--") }
            .split(";")
            .map { it.trim() }
            .filter { it.startsWith("UPDATE ramp.verifications") }
            .also { assertEquals(2, it.size) }

    private fun text(query: String): String? =
        TestPostgres.superuser { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { result ->
                    result.next()
                    result.getString(1)
                }
            }
        }

    @Test
    fun `two people approved on one account at the same moment - the first is kept, never replaced`() =
        runBlocking<Unit> {
            repeat(20) { turn ->
                val row = started(user())
                val outcomes =
                    List(6) { index ->
                        async(Dispatchers.Default) {
                            val person = "person-$turn-$index"
                            rows.verify(row.subject, row.environment, row.sessionId!!, "card-$person", person, now)
                        }
                    }.awaitAll()

                val winner = outcomes.filterIsInstance<VerifiedOutcome.Moved>().single().verification
                val kept = rows.find(row.subject, KycEnvironment.LIVE)!!
                assertEquals(winner.identityKeys, kept.identityKeys)
            }
        }

    @Test
    fun `an older row is given its person key once, and only while it is still the row that was read`() =
        runBlocking<Unit> {
            val older = List(3) { started(user()) }
            older.forEachIndexed { index, row ->
                rows.verify(row.subject, row.environment, row.sessionId!!, "document-$index", null, now)
            }
            val unkeyed = rows.withoutPersonKey(KycEnvironment.LIVE, null, 10)
            assertEquals(older.map { it.subject }.toSet(), unkeyed.map { it.subject }.toSet())
            assertEquals(unkeyed.drop(1), rows.withoutPersonKey(KycEnvironment.LIVE, unkeyed.first().subject.id, 10))

            val (first, second, third) = unkeyed
            assertEquals(PersonClaim.CLAIMED, rows.claimPerson(first, "person-1"))
            assertEquals(PersonClaim.TAKEN, rows.claimPerson(second, "person-1"), "another account of the same person")
            val changed = third.copy(identityKey = "another document")
            assertEquals(PersonClaim.CHANGED, rows.claimPerson(changed, "person-3"))

            assertEquals("person-1", rows.find(first.subject, KycEnvironment.LIVE)!!.personKey)
            assertEquals(listOf(second, third), rows.withoutPersonKey(KycEnvironment.LIVE, null, 10))
        }

    @Test
    fun `an identity survives a new session, and a reset frees it for another account`() =
        runBlocking<Unit> {
            val amina = user()
            val row = started(amina)
            rows.verify(amina, row.environment, row.sessionId!!, "identity-1", null, now)

            // Her document expired and she starts again: the row keeps her identity while the new check runs.
            rows.save(pending(amina, sessionId = "session-again"))
            val again = rows.find(amina, KycEnvironment.LIVE)!!
            assertEquals(VerificationStatus.PENDING to "identity-1", again.status to again.identityKey)

            val bob = started(user())
            assertEquals(
                VerifiedOutcome.IdentityInUse,
                rows.verify(bob.subject, bob.environment, bob.sessionId!!, "identity-1", null, now),
            )
            assertEquals(again, rows.delete(amina, KycEnvironment.LIVE))
            assertNull(rows.delete(amina, KycEnvironment.LIVE))
            assertIs<VerifiedOutcome.Moved>(
                rows.verify(bob.subject, bob.environment, bob.sessionId!!, "identity-1", null, now),
            )
        }

    @Test
    fun `the sweep's read is the unfinished rows the provider wasn't asked about lately, oldest first`() =
        runBlocking<Unit> {
            val old = started(user()).also { rows.touch(it.subject, it.environment, now.minusSeconds(900)) }
            val older = started(user()).also { rows.touch(it.subject, it.environment, now.minusSeconds(1_800)) }
            val fresh = started(user())
            val reviewed = started(user()).also { rows.touch(it.subject, it.environment, now.minusSeconds(900)) }
            rows.move(
                reviewed.subject,
                reviewed.environment,
                reviewed.sessionId!!,
                VerificationChange(VerificationStatus.IN_REVIEW),
                now.minusSeconds(900),
            )
            val done =
                started(
                    user(),
                ).also { rows.verify(it.subject, it.environment, it.sessionId!!, null, null, now.minusSeconds(900)) }

            val stale = rows.stale(setOf(VerificationStatus.PENDING), now.minusSeconds(300), 10)

            assertEquals(listOf(older.subject, old.subject), stale.map { it.subject })
            assertEquals(
                listOf(
                    older.subject,
                ),
                rows.stale(setOf(VerificationStatus.PENDING), now.minusSeconds(300), 1).map {
                    it.subject
                },
            )
            assertEquals(
                listOf(reviewed.subject),
                rows.stale(setOf(VerificationStatus.IN_REVIEW), now.minusSeconds(300), 10).map { it.subject },
            )
            assertTrue(fresh.subject !in stale.map { it.subject } && done.subject !in stale.map { it.subject })
        }

    @Test
    fun `the table refuses a status, an environment or a kind the code doesn't know`() {
        runBlocking { started(user()) }

        assertFailsWith<SQLException> { sql("UPDATE ramp.verifications SET status = 'NONE'") }
        assertFailsWith<SQLException> { sql("UPDATE ramp.verifications SET environment = 'STAGING'") }
        assertFailsWith<SQLException> { sql("UPDATE ramp.verifications SET subject_kind = 'STAFF'") }
    }

    // Blocks

    private fun block(
        userId: UserId? = null,
        identityKey: String? = null,
        source: UserId? = null,
        at: Instant = now,
    ) = Block(Uuid7.generate(at), userId, identityKey, BlockReason.OPS, "why", source, "staff-1", at)

    @Test
    fun `a block is one claim per user and per identity, looked up either way`() =
        runBlocking<Unit> {
            val amina = UserId.new()
            val bob = UserId.new()

            assertTrue(blocks.add(block(userId = amina)))
            assertFalse(blocks.add(block(userId = amina)), "already barred")
            assertTrue(blocks.add(block(identityKey = "identity-1", source = amina)))
            assertFalse(blocks.add(block(identityKey = "identity-1")))

            assertEquals("why", blocks.ofUser(amina)?.note)
            assertNull(blocks.ofUser(bob))
            assertTrue(blocks.isBlocked(amina, emptyList()))
            assertFalse(blocks.isBlocked(bob, emptyList()))
            assertTrue(blocks.isBlocked(bob, listOf("identity-1")), "another account, the barred identity")
            assertFalse(blocks.isBlocked(bob, listOf("identity-2")))
            assertEquals(amina, blocks.ofIdentity(listOf("identity-2", "identity-1"))?.sourceUserId)
            assertNull(blocks.ofIdentity(listOf("identity-2")))
            assertNull(blocks.ofIdentity(emptyList()))
        }

    @Test
    fun `lifting a user's block lifts the identity blocks that came from it, and no one else's`() =
        runBlocking<Unit> {
            val amina = UserId.new()
            val bob = UserId.new()
            blocks.add(block(userId = amina))
            blocks.add(block(identityKey = "aminas", source = amina))
            blocks.add(block(userId = bob))
            blocks.add(block(identityKey = "bobs", source = bob))

            assertEquals(2, blocks.removeUser(amina))

            assertFalse(blocks.isBlocked(amina, listOf("aminas")))
            assertTrue(blocks.isBlocked(bob, emptyList()) && blocks.ofIdentity(listOf("bobs")) != null)
            assertEquals(0, blocks.removeUser(amina))
        }

    @Test
    fun `the list is barred users, newest first, a page at a time - never an identity's own row`() =
        runBlocking<Unit> {
            val users = List(5) { UserId.new() }
            users.forEachIndexed {
                index,
                userId,
                ->
                blocks.add(block(userId = userId, at = now.plusSeconds(index.toLong())))
            }
            blocks.add(block(identityKey = "identity-1", source = users.first(), at = now.plusSeconds(60)))

            val first = blocks.users(null, 2)
            val second = blocks.users(PageCursor(first.last().createdAt, first.last().blockId), 2)
            val third = blocks.users(PageCursor(second.last().createdAt, second.last().blockId), 2)

            assertEquals(users.reversed(), (first + second + third).map { it.userId })
            assertTrue((first + second + third).none { it.identityKey != null })
        }

    @Test
    fun `a block row names a user or an identity, never both and never neither`() {
        val id = Uuid7.generate()
        val both =
            "INSERT INTO ramp.blocks (block_id, user_id, identity_key, reason, created_by, created_at) " +
                "VALUES ('$id', '${Uuid7.generate()}', 'k', 'OPS', 's', now())"
        val neither =
            "INSERT INTO ramp.blocks (block_id, reason, created_by, created_at) VALUES ('$id', 'OPS', 's', now())"
        val unknown =
            "INSERT INTO ramp.blocks (block_id, identity_key, reason, created_by, created_at) " +
                "VALUES ('$id', 'k', 'BECAUSE', 's', now())"

        assertFailsWith<SQLException> { sql(both) }
        assertFailsWith<SQLException> { sql(neither) }
        assertFailsWith<SQLException> { sql(unknown) }
    }

    // The whole path on PostgreSQL

    @Test
    fun `a block and an approval that meet never leave the person's keys unbarred`() =
        runBlocking<Unit> {
            settingsRows.update(
                book.of(TESTNET).copy(
                    kycRequired = true,
                    kycEnvironment = KycEnvironment.LIVE,
                    kycWorkflowUser = "wf-user",
                ),
                null,
                "staff",
                now,
            )
            book.invalidate()
            val settings = book.of(TESTNET)
            repeat(20) { turn ->
                val person = Subject.user(UserId.new())
                // Every other one gives no ID number and is held.
                val document =
                    KycDocument(
                        "KEN",
                        "Passport",
                        "ZZ00000$turn",
                        "${20_000_000 + turn}".takeIf {
                            turn % 2 ==
                                0
                        },
                    )
                verifications.start(person, settings)
                val session = didit.sessionOf(person)
                didit.approve(session, document)
                val row = rows.bySession(session)!!

                listOf(
                    async(Dispatchers.Default) { verifications.refresh(row) },
                    async(Dispatchers.Default) { barring(person.userId!!, BlockReason.OPS, "why", "staff-1") },
                ).awaitAll()

                val keys = rows.find(person, KycEnvironment.LIVE)!!.identityKeys
                assertEquals(if (turn % 2 == 0) 2 else 1, keys.size)
                keys.forEach { assertEquals(person.userId, blocks.ofIdentity(listOf(it))?.sourceUserId) }
            }
        }

    @Test
    fun `one person approved on two accounts at the same moment - one is verified, the other told so`() =
        runBlocking<Unit> {
            settingsRows.update(
                book.of(TESTNET).copy(
                    kycRequired = true,
                    kycEnvironment = KycEnvironment.LIVE,
                    kycWorkflowUser = "wf-user",
                ),
                null,
                "staff",
                now,
            )
            book.invalidate()
            val settings = book.of(TESTNET)
            repeat(20) { turn ->
                val people = List(2) { Subject.user(UserId.new()) }
                val checks =
                    people.mapIndexed { index, person ->
                        verifications.start(person, settings)
                        val session = didit.sessionOf(person)
                        didit.approve(session, KycDocument("KEN", "Passport", "ZZ$turn$index", "${30_000_000 + turn}"))
                        rows.bySession(session)!!
                    }

                checks.map { async(Dispatchers.Default) { verifications.refresh(it) } }.awaitAll()

                val after = people.map { rows.find(it, KycEnvironment.LIVE)!! }.map { it.status to it.reason }
                assertEquals(
                    setOf(
                        VerificationStatus.VERIFIED to null,
                        VerificationStatus.DECLINED to VerificationReason.IDENTITY_IN_USE,
                    ),
                    after.toSet(),
                )
            }
        }

    @Test
    fun `re-keying on the database bars the person's other account and reports what is gone`() =
        runBlocking<Unit> {
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            settingsRows.update(
                book.of(TESTNET).copy(
                    kycRequired = true,
                    kycEnvironment = KycEnvironment.LIVE,
                    kycWorkflowUser = "wf-user",
                ),
                null,
                "staff",
                now,
            )
            book.invalidate()
            val settings = book.of(TESTNET)
            val people = listOf(UserId.new(), UserId.new())
            people.zip(listOf(card, passport)).forEach { (userId, document) ->
                val person = Subject.user(userId)
                verifications.start(person, settings)
                val session = didit.sessionOf(person)
                didit.approve(session, document)
                rows.verify(person, KycEnvironment.LIVE, session, identities.of(document), null, now)
            }
            val (barred, other) = people
            barring(barred, BlockReason.OPS, "why", "staff-1")
            val gone = UserId.new()
            blocks.add(block(identityKey = "a reset one's", source = gone))
            val offered = FakeKycProviders(mapOf("didit" to didit))
            val rekey = RekeyIdentities(rows, blocks, offered, identities, transactor, clock)

            val dry = rekey(apply = false)
            assertFalse(verifications.isBlocked(other, KycEnvironment.LIVE))
            val done = rekey(apply = true)

            assertEquals(dry, done)
            assertEquals(listOf(other), done.newlyBarred)
            assertEquals(listOf(gone), done.barredWithoutVerification)
            assertEquals(1, done.keyed)
            assertTrue(verifications.isBlocked(other, KycEnvironment.LIVE))
        }

    @Test
    fun `a person key filled by two servers at once is written once, and never to two accounts`() =
        runBlocking<Unit> {
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            val keys = personKeys
            val current =
                book.of(TESTNET).copy(
                    kycRequired = true,
                    kycEnvironment = KycEnvironment.LIVE,
                    kycWorkflowUser = "wf-user",
                )
            settingsRows.update(current, null, "staff", now)
            book.invalidate()
            val settings = book.of(TESTNET)

            suspend fun older(document: KycDocument): Pair<Verification, KycDecision> {
                val person = Subject.user(UserId.new())
                verifications.start(person, settings)
                val session = didit.sessionOf(person)
                rows.verify(person, KycEnvironment.LIVE, session, identities.of(document), null, now)
                val said = KycDecision(KycStatus.APPROVED, person.reference, document, null, null, null, null)
                return rows.find(person, KycEnvironment.LIVE)!! to said
            }

            suspend fun keyOf(row: Verification) = rows.find(row.subject, KycEnvironment.LIVE)?.personKey

            suspend fun together(vararg asked: Pair<Verification, KycDecision>) =
                coroutineScope {
                    asked
                        .map { (row, said) ->
                            async(Dispatchers.IO) { keys.fill(row, said) }
                        }.awaitAll()
                }

            val first = older(card)
            assertEquals(List(4) { PersonKeys.Filled.Keyed }, together(first, first, first, first))
            assertEquals(identities.ofPerson(card), keyOf(first.first))

            val second = older(passport)
            val clash = PersonKeys.Filled.Clash("other_account", first.first.subject.userId)
            assertEquals(clash, keys.fill(second.first, second.second))
            assertNull(keyOf(second.first))

            // Both accounts of one person, in the same instant: one of them gets it, whichever.
            val others =
                listOf(card, passport).map {
                    older(KycDocument(it.issuingCountry, it.type, it.number + "1", "10000009"))
                }
            val filled = together(*others.toTypedArray())
            assertEquals(1, filled.count { it == PersonKeys.Filled.Keyed })
            assertEquals(1, others.count { keyOf(it.first) != null })

            assertFalse(blocks.hasUnknownPersons())
            val third = older(KycDocument("KEN", "Identity Card", "300000017", "10000010"))
            barring(
                others
                    .first()
                    .first.subject.userId!!,
                BlockReason.OPS,
                "",
                "s",
            )
            val barred = UserId.new()
            blocks.add(block(identityKey = "a document's", source = barred))
            assertTrue(blocks.hasUnknownPersons(), "one key: whose it is, nobody knows")
            assertEquals(
                PersonKeys.Filled.Clash("a_block_names_no_person"),
                keys.fill(third.first, third.second),
            )
            assertNull(keyOf(third.first))
            blocks.add(block(identityKey = "a person's", source = barred))
        }

    /** Somebody verified with [document] before the person key. */
    private suspend fun verifiedBefore(document: KycDocument, settings: RampSettings): UserId {
        val userId = UserId.new()
        val person = Subject.user(userId)
        verifications.start(person, settings)
        val session = didit.sessionOf(person)
        didit.approve(session, document)
        rows.verify(person, KycEnvironment.LIVE, session, identities.of(document), null, now)
        return userId
    }

    private suspend fun filled(userId: UserId, document: KycDocument): PersonKeys.Filled {
        val row = rows.find(Subject.user(userId), KycEnvironment.LIVE)!!
        return personKeys.fill(row, KycDecision(KycStatus.APPROVED, row.subject.reference, document))
    }

    private val namesNobody = PersonKeys.Filled.Clash("a_block_names_no_person")

    @Test
    fun `barring a person's second account holds nobody else, and outlives the block on the first`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            val license = KycDocument("KEN", "Passport", "ZZ0000002", "10000008")
            val stranger = KycDocument("KEN", "Identity Card", "300000017", "10000010")
            val (first, second, third) = listOf(card, passport, license).map { verifiedBefore(it, settings) }
            val other = verifiedBefore(stranger, settings)

            barring(first, BlockReason.OPS, "why", "staff-1")
            assertEquals(PersonKeys.Filled.Clash("person_barred", first), filled(second, passport))
            barring(second, BlockReason.OPS, "the same person", "staff-1")

            assertFalse(blocks.hasUnknownPersons())
            assertEquals(PersonKeys.Filled.Keyed, filled(other, stranger))

            // The person stays barred while either account is.
            blocks.removeUser(first)
            assertFalse(blocks.hasUnknownPersons())
            assertEquals(PersonKeys.Filled.Clash("person_barred", second), filled(third, license))
            assertTrue(blocks.isBlocked(UserId.new(), listOfNotNull(identities.ofPerson(card))))
            blocks.removeUser(second)
            assertEquals(PersonKeys.Filled.Keyed, filled(third, license))
        }

    @Test
    fun `an account the re-key barred is barred in its own right once staff bar it`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            val (first, second) = listOf(card, passport).map { verifiedBefore(it, settings) }
            val person = listOfNotNull(identities.ofPerson(card))
            barring(first, BlockReason.OPS, "why", "staff-1")
            val offered = FakeKycProviders(mapOf("didit" to didit))
            RekeyIdentities(rows, blocks, offered, identities, transactor, clock)(apply = true)
            assertEquals(first, blocks.ofIdentity(listOfNotNull(identities.of(passport)))?.sourceUserId)

            // Also while nobody can read who they are: the row knows it already.
            didit.decisionFailure = IntegrationError.Unavailable("didit")
            barring(second, BlockReason.OPS, "the same person", "staff-1")
            didit.decisionFailure = null
            unblocking(first)

            assertFalse(blocks.hasUnknownPersons())
            assertTrue(blocks.isBlocked(UserId.new(), person), "the person stays barred")
            assertTrue(blocks.isBlocked(UserId.new(), listOfNotNull(identities.of(passport))))
            unblocking(second)
            val keys = person + listOfNotNull(identities.of(passport), identities.of(card))
            assertFalse(blocks.isBlocked(UserId.new(), keys))
        }

    @Test
    fun `a block lifted while the person is being read leaves no identity barred behind it`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val barred = verifiedBefore(card, settings)
            val elsewhere = CoroutineScope(Dispatchers.IO)
            var lifting: Deferred<*>? = null
            // Lifted just after the person's transaction read the block, and before it writes.
            val watched =
                object : BlockRepository by blocks {
                    override suspend fun ofUser(userId: UserId): Block? =
                        blocks.ofUser(userId).also {
                            if (lifting == null) {
                                lifting = elsewhere.async { unblocking(userId) }
                                withTimeoutOrNull(1_000) { lifting?.join() }
                            }
                        }
                }

            BlockUser(rows, watched, kycProviders, identities, transactor, alerts, clock)(
                barred,
                BlockReason.OPS,
                "why",
                "staff-1",
            )
            lifting?.await()

            assertNull(blocks.ofUser(barred))
            assertEquals(0, count("SELECT count(*) FROM ramp.blocks"))
        }

    @Test
    fun `while the provider can't name them a block knows a document only, and barring again settles it`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val barred = verifiedBefore(card, settings)
            val stranger = KycDocument("KEN", "Identity Card", "300000017", "10000010")
            val other = verifiedBefore(stranger, settings)
            didit.decisionFailure = IntegrationError.Unavailable("didit")

            val block = barring(barred, BlockReason.OPS, "why", "staff-1")
            assertEquals(barred, blocks.ofUser(barred)?.userId, "barred all the same")
            assertEquals(listOf("person_unknown"), alerts.stuck.toList())
            assertEquals(namesNobody, filled(other, stranger))

            didit.decisionFailure = null
            val again = barring(barred, BlockReason.OPS, "again", "staff-1")
            assertEquals(1, blocks.users(null, 10).size)
            assertEquals(block.toString(), again.toString(), "the block there was")
            assertEquals(PersonKeys.Filled.Keyed, filled(other, stranger))
        }

    @Test
    fun `two documents under one block are still nobody's name`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            val second = verifiedBefore(passport, settings)
            val barred = UserId.new()
            blocks.add(block(userId = barred))
            listOf("a card", "a passport").forEach { blocks.add(block(identityKey = it, source = barred)) }

            assertTrue(blocks.hasUnknownPersons())
            assertEquals(namesNobody, filled(second, passport))
        }

    @Test
    fun `an open check that was another person's doesn't name the barred one`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            val stranger = KycDocument("KEN", "Identity Card", "300000017", "10000010")
            val barred = verifiedBefore(card, settings)
            val second = verifiedBefore(passport, settings)
            val person = Subject.user(barred)
            val expired = VerificationChange(VerificationStatus.EXPIRED, VerificationReason.DOCUMENT_EXPIRED)
            val session = didit.sessionOf(person)
            rows.move(person, KycEnvironment.LIVE, session, expired, now)
            // Their own approval can't be read any more, so nothing ever says who they are.
            didit.forget(session)
            verifications.start(person, settings)
            barring(barred, BlockReason.OPS, "why", "staff-1")

            val open = didit.sessionOf(person)
            didit.approve(open, stranger)
            val after = verifications.refresh(rows.bySession(open)!!).verification

            assertEquals(VerificationReason.IDENTITY_CHANGED, after.reason)
            assertTrue(blocks.isBlocked(UserId.new(), listOfNotNull(identities.ofPerson(stranger))))
            assertTrue(blocks.hasUnknownPersons(), "the stranger is named, the barred one isn't")
            assertEquals(namesNobody, filled(second, passport))
        }

    @Test
    fun `a document barred before its person was known is named by the next approval that shows both`() =
        runBlocking<Unit> {
            val settings = liveSettings()
            val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
            val barred = UserId.new()
            blocks.add(block(userId = barred))
            blocks.add(block(identityKey = identities.of(card), source = barred))
            assertTrue(blocks.hasUnknownPersons())

            val person = Subject.user(UserId.new())
            verifications.start(person, settings)
            val session = didit.sessionOf(person)
            didit.approve(session, card)
            val refused = verifications.refresh(rows.bySession(session)!!).verification

            assertEquals(VerificationReason.BLOCKED, refused.reason)
            assertFalse(blocks.hasUnknownPersons())
            assertEquals(barred, blocks.ofIdentity(listOfNotNull(identities.of(card)))?.sourceUserId)
        }

    @Test
    fun `a clearing is kept for its approval, the newest counting, and refused to somebody just barred`() =
        runBlocking<Unit> {
            liveSettings()
            val userId = UserId.new()
            approvedAgain(Subject.user(userId), null, card)
            val session = didit.sessionOf(Subject.user(userId))
            val clearances = PersonClearanceRepositoryImpl(database)
            val recoveries = RecoveryCheckRepositoryImpl(database)
            val holds =
                PersonHolds(
                    rows,
                    blocks,
                    recoveries,
                    MerchantRepositoryImpl(database),
                    clearances,
                    kycProviders,
                    transactor,
                    clock,
                )
            val match = KycMatch("user:${Uuid7.generate()}", "theirs", false)

            fun say(vararg kinds: KycCauseKind) {
                val causes = kinds.map { KycCause(it, KycCheck.SELFIE, match = match) }
                val sharing = KycSharing.KNOWN_ELSEWHERE
                didit.set(session, KycStatus.APPROVED, card, sharing = sharing, causes = causes)
            }

            suspend fun hold() = assertIs<Resource.Success<PersonHold>>(holds.read(userId)).data
            say(KycCauseKind.DUPLICATE)
            assertIs<Resource.Success<PersonHold>>(holds.clear(userId, hold().version, "staff-1"))
            assertFalse(hold().isHeld)
            say(KycCauseKind.DUPLICATE, KycCauseKind.OTHER_IDENTITY)
            assertTrue(hold().isHeld)
            clock.advance(5)
            assertIs<Resource.Success<PersonHold>>(holds.clear(userId, hold().version, "staff-2"))
            assertEquals("staff-2", hold().clearance?.clearedBy)
            assertEquals(2, count("SELECT count(*) FROM ramp.person_clearances"))
            assertNull(clearances.latest(userId, "another session"))

            say(KycCauseKind.DUPLICATE, KycCauseKind.DUPLICATE)
            val version = hold().version
            didit.afterDecision = { runBlocking { barring(userId, BlockReason.OPS, "why", "staff-1") } }
            assertIs<Resource.Error>(holds.clear(userId, version, "staff-1"))
            assertEquals(2, count("SELECT count(*) FROM ramp.person_clearances"))
        }

    @Test
    fun `a live approval, a second account on the same identity, and a barred identity, end to end`() =
        runBlocking<Unit> {
            val current =
                book
                    .of(
                        TESTNET,
                    ).copy(kycRequired = true, kycEnvironment = KycEnvironment.LIVE, kycWorkflowUser = "wf-user")
            settingsRows.update(current, null, "staff", now)
            book.invalidate()
            val settings = book.of(TESTNET)
            val id = KycDocument("KEN", "Identity Card", "12345678", "12345678")
            val amina = UserId.new()
            val bob = UserId.new()

            suspend fun approve(userId: UserId, document: KycDocument) {
                verifications.start(Subject.user(userId), settings)
                val session = didit.sessionOf(Subject.user(userId))
                didit.approve(session, document)
                verifications.refresh(rows.bySession(session)!!)
            }

            approve(amina, id)
            assertTrue(verifications.isVerified(Subject.user(amina), KycEnvironment.LIVE))
            assertEquals(identities.of(id), rows.find(Subject.user(amina), KycEnvironment.LIVE)!!.identityKey)
            assertEquals(0, count("SELECT count(*) FROM ramp.verifications WHERE session_token IS NOT NULL"))

            approve(bob, KycDocument("ken", "identity card", "1234 5678", "12345678"))
            val refused = verifications.view(Subject.user(bob), settings)
            assertEquals(KycState.DECLINED to VerificationReason.IDENTITY_IN_USE, refused.state to refused.reason)
            assertFalse(verifications.isVerified(Subject.user(bob), KycEnvironment.LIVE))

            // Staff bar Amina: her identity is barred with her, and the same person on a new account is barred too.
            barring(amina, BlockReason.OPS, "reversed a payment", "staff-1")
            assertTrue(verifications.isBlocked(amina, KycEnvironment.LIVE))
            assertEquals(
                2,
                count("SELECT count(*) FROM ramp.blocks WHERE identity_key IS NOT NULL"),
                "document and person",
            )
            rows.delete(Subject.user(amina), KycEnvironment.LIVE)
            val carol = UserId.new()
            approve(carol, id)
            val barred = verifications.view(Subject.user(carol), settings)
            assertEquals(KycState.DECLINED to VerificationReason.BLOCKED, barred.state to barred.reason)
            assertTrue(verifications.isBlocked(carol, KycEnvironment.LIVE))
            assertEquals(BlockReason.IDENTITY, blocks.ofUser(carol)?.reason)
            assertEquals(
                listOf(KycState.VERIFIED, KycState.DECLINED, KycState.DECLINED),
                frames.kyc.filter { it.second == TESTNET }.map { it.third.state },
            )
        }

    // The migration's settings

    @Test
    fun `a network is seeded with its KYC settings, and staff's changes are kept`() =
        runBlocking<Unit> {
            val testnet = book.of(TESTNET)
            val mainnet = book.of(Network.MAINNET)
            assertEquals(DIDIT to KycEnvironment.SANDBOX, testnet.kycProvider to testnet.kycEnvironment)
            assertEquals(RampSettings.SANDBOX_WORKFLOW_USER, testnet.kycWorkflowUser)
            assertEquals(RampSettings.SANDBOX_WORKFLOW_MERCHANT, testnet.kycWorkflowMerchant)
            assertEquals(KycEnvironment.LIVE to "", mainnet.kycEnvironment to mainnet.kycWorkflowUser)
            assertEquals("https://merchants.circaso.com", mainnet.merchantPortalUrl)

            val changed =
                testnet.copy(
                    kycRequired = true,
                    kycEnvironment = KycEnvironment.LIVE,
                    kycWorkflowUser = "wf-live-user",
                    kycWorkflowRecovery = "wf-live-recovery",
                    kycWorkflowMerchant = "",
                    merchantPortalUrl = "https://merchants.test",
                    kycAttemptsPerDay = 5,
                    kycPendingHours = 48,
                )
            val saved = assertNotNull(settingsRows.update(changed, testnet.version, "staff", now))
            assertEquals(changed.copy(version = saved.version, updatedBy = "staff", updatedAt = now), saved)
            assertEquals(saved, settingsRows.load().getValue(TESTNET))
        }

    @Test
    fun `the table keeps the KYC settings within their ranges, and KYC on for mainnet`() =
        runBlocking<Unit> {
            val testnet = book.of(TESTNET)
            val mainnet = book.of(Network.MAINNET)

            assertFailsWith<DatabaseException> {
                settingsRows.update(
                    testnet.copy(kycAttemptsPerDay = 0),
                    null,
                    "s",
                    now,
                )
            }
            assertFailsWith<DatabaseException> {
                settingsRows.update(
                    testnet.copy(kycPendingHours = 673),
                    null,
                    "s",
                    now,
                )
            }
            assertFailsWith<DatabaseException> {
                settingsRows.update(
                    mainnet.copy(kycRequired = false),
                    null,
                    "s",
                    now,
                )
            }
            assertFailsWith<SQLException> { sql("UPDATE ramp.settings SET kyc_environment = 'STAGING'") }
        }

    @Test
    fun `a row written before the KYC columns existed gets working defaults - didit, live, three tries, a day`() {
        // What V4 does to a row that was already there: every new column has a default, so the row stays valid.
        sql(
            "INSERT INTO ramp.settings (network, state, chains, order_min_minor, order_max_minor, daily_limit_minor, " +
                "prompts_per_hour, fee_bps, merchant_share_bps, fee_settle_hour_utc, quote_seconds, " +
                "payment_window_seconds, kyc_required, callback_base_url, collections_provider, updated_at) " +
                "VALUES ('MAINNET', 'OFF', 'BASE', 1000, 500000, 2000000, 0, 150, 7000, 21, 60, 120, true, " +
                "'https://api.circaso.com', 'payhero', now())",
        )

        val row = runBlocking { settingsRows.load().getValue(Network.MAINNET) }

        assertEquals(DIDIT to KycEnvironment.LIVE, row.kycProvider to row.kycEnvironment)
        assertEquals("" to "", row.kycWorkflowUser to row.kycWorkflowMerchant)
        assertEquals("https://merchants.circaso.com", row.merchantPortalUrl)
        assertEquals(3 to 24, row.kycAttemptsPerDay to row.kycPendingHours)
    }
}
