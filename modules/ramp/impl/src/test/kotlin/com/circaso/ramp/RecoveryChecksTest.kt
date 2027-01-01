package com.circaso.ramp

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryCheckLink
import com.circaso.identity.api.RecoveryReason
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDeclineReason
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycMatch
import com.circaso.integrations.api.KycProofs
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.RecoveryCheck
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationReason
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Account recovery's identity check over in-memory fakes and a pretend provider (2026-12-31): starting one, every
 * answer it can come to, the last look before an account changes hands, and everything it must leave alone.
 */
class RecoveryChecksTest {
    private val ramp = Harness()
    private val amina get() = ramp.amina
    private val checks get() = ramp.recoveryChecks
    private val case = UUID.randomUUID()

    private val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
    private val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
    private val stranger = KycDocument("KEN", "Identity Card", "200000066", "10000032")

    private fun <T> Resource<T>.error() = (this as Resource.Error).error

    private fun <T> Resource<T>.value() = (this as Resource.Success).data

    /** Mainnet names a recovery workflow; the testnet verifies people in the live environment too. */
    private fun configured() {
        ramp.requireKyc { it.copy(kycEnvironment = KycEnvironment.LIVE) }
        ramp.settingsRows.set(Network.MAINNET) {
            it.copy(
                kycProvider = DIDIT,
                kycEnvironment = KycEnvironment.LIVE,
                kycWorkflowRecovery = "wf-recovery",
            )
        }
        ramp.book.invalidate()
    }

    private suspend fun verified(document: KycDocument = card, userId: UserId = amina) {
        configured()
        ramp.verified(userId, document)
    }

    private fun account(userId: UserId = amina) =
        ramp.verificationRows.rows[Subject.user(userId) to KycEnvironment.LIVE]!!

    private fun forgetPersonKey() {
        ramp.verificationRows.rows.replaceAll { _, row -> row.copy(personKey = null) }
    }

    private fun check() = ramp.recoveryRows.rows.getValue(case)

    private suspend fun start(userId: UserId = amina): RecoveryCheckLink = checks.start(case, userId).value()

    private fun match(
        subject: String? = "user:$amina",
        sessionId: String? = account().sessionId,
        isBlocklisted: Boolean? = false,
    ) = KycMatch(subject, sessionId, isBlocklisted)

    /** Everything passed, and the face is the one of the account's own check. */
    private fun proofs(
        document: Boolean = true,
        liveness: Boolean = true,
        faceMatch: Boolean = true,
        doubted: Boolean = false,
        everyMatch: Boolean = true,
        documents: List<KycMatch> = listOf(match()),
        faces: List<KycMatch> = listOf(match()),
    ) = KycProofs(document, liveness, faceMatch, doubted, everyMatch, documents, faces)

    private fun approve(
        document: KycDocument? = card,
        proofs: KycProofs? = proofs(),
        subject: String? = reference,
    ) = ramp.didit.set(check().sessionId!!, KycStatus.APPROVED, document, subject = subject, proofs = proofs)

    private val reference = "recovery:$case"

    private suspend fun read() = ramp.webhook(check().sessionId!!, KycEnvironment.LIVE)

    private suspend fun answer() = checks.result(case)!!.let { it.answer to it.reason }

    /** Starts the check, has it approved with [document] and [proofs], and answers what it came to. */
    private suspend fun answerOf(document: KycDocument? = card, proofs: KycProofs? = proofs()) =
        start().let {
            approve(document, proofs)
            read()
            answer()
        }

    private fun unsure(reason: RecoveryReason) = RecoveryAnswer.UNSURE to reason

    private val same = RecoveryAnswer.SAME to null

    // Whether there is anything to compare with

    @Test
    fun `an account can be checked while it holds a live key, an expired document's too`() =
        runTest {
            configured()
            assertFalse(checks.canBeChecked(amina), "never verified")
            verified()
            assertTrue(checks.canBeChecked(amina))
            ramp.didit.set(account().sessionId!!, KycStatus.DOCUMENT_EXPIRED)
            ramp.webhook(account().sessionId!!, KycEnvironment.LIVE)
            assertEquals(VerificationStatus.EXPIRED, account().status)
            assertTrue(checks.canBeChecked(amina))
        }

    @Test
    fun `the sandbox says nothing about who anybody is`() =
        runTest {
            ramp.requireKyc { it.copy(kycWorkflowRecovery = "wf-recovery") }
            ramp.verified(amina, card)

            assertFalse(checks.canBeChecked(amina))
            assertEquals(RampError.KycNotConfigured, checks.start(case, amina).error(), "a sandbox workflow is none")
        }

    // Starting

    @Test
    fun `starting asks the live provider about the case, never about the account, and keeps no link`() =
        runTest {
            verified()

            val link = start()

            val asked = ramp.didit.started.last()
            assertEquals(
                Triple(KycEnvironment.LIVE, reference, "wf-recovery"),
                asked.run {
                    Triple(environment, subject, workflowId)
                },
            )
            assertNotNull(link.token)
            assertFalse(link.token!! in link.toString() || link.token!! in check().toString())
            assertFalse(
                RecoveryCheck::class.java.declaredFields.any {
                    "token" in it.name.lowercase() ||
                        "url" in it.name.lowercase()
                },
            )
            assertEquals(RecoveryAnswer.PENDING to null, answer())
            assertEquals(1, check().attempts)
        }

    @Test
    fun `without a recovery workflow nothing starts, nothing is written and nobody is asked`() =
        runTest {
            ramp.requireKyc { it.copy(kycEnvironment = KycEnvironment.LIVE) }
            ramp.verified(amina, card)
            val asked = ramp.didit.started.size

            assertEquals(RampError.KycNotConfigured, checks.start(case, amina).error())
            assertTrue(ramp.recoveryRows.rows.isEmpty())
            assertEquals(asked, ramp.didit.started.size)
            assertNull(checks.result(case))
            assertFalse(checks.stillMatches(case))
        }

    @Test
    fun `an account that was never verified has nothing to compare with`() =
        runTest {
            configured()
            assertEquals(RampError.RecoveryNothingToCompare, checks.start(case, amina).error())
            assertTrue(ramp.recoveryRows.rows.isEmpty())
        }

    @Test
    fun `an open check's link is asked for again, and is the same session and the same attempt`() =
        runTest {
            verified()
            val first = start()
            val again = start()

            assertEquals(first.token, again.token)
            assertEquals(1, check().attempts)
        }

    @Test
    fun `once the person has finished there is nothing to start`() =
        runTest {
            verified()
            start()
            ramp.didit.submit(check().sessionId!!)
            assertEquals(RampError.RecoveryCheckClosed, checks.start(case, amina).error())
            approve()
            assertEquals(RampError.RecoveryCheckClosed, checks.start(case, amina).error())
            assertEquals(same, answer())
            assertEquals(1, check().attempts)
        }

    @Test
    fun `a failed check may be started again, three in all`() =
        runTest {
            verified()
            repeat(3) { turn ->
                start()
                assertEquals(turn + 1, check().attempts)
                ramp.didit.decline(check().sessionId!!, KycDeclineReason.LIVENESS)
                read()
                assertEquals(RecoveryAnswer.FAILED to RecoveryReason.LIVENESS, answer())
            }
            assertEquals(RampError.RecoveryAttemptsExceeded, checks.start(case, amina).error())
            assertEquals(3, ramp.didit.started.count { it.subject == reference })
        }

    @Test
    fun `an attempt the provider never started isn't counted`() =
        runTest {
            verified()
            ramp.didit.failure = IntegrationError.Unavailable("fake")
            repeat(5) { assertEquals(RampError.KycUnavailable, checks.start(case, amina).error()) }
            assertTrue(ramp.recoveryRows.rows.isEmpty())

            ramp.didit.failure = null
            start()
            ramp.didit.decline(check().sessionId!!)
            read()
            ramp.didit.failure = IntegrationError.Unavailable("fake")
            assertEquals(RampError.KycUnavailable, checks.start(case, amina).error())
            assertEquals(1, check().attempts)
            assertEquals(
                RecoveryAnswer.FAILED to RecoveryReason.DOCUMENT,
                answer(),
                "the failed one is still the answer",
            )
        }

    @Test
    fun `an attempt is taken before the provider is asked, and one left halfway is taken over without counting`() =
        runTest {
            verified()
            val now = ramp.clock.instant()
            assertNotNull(ramp.recoveryRows.reserve(case, amina, DIDIT, now, now.minusSeconds(60)))

            assertEquals(RampError.KycUnavailable, checks.start(case, amina).error(), "another tap is starting it")
            ramp.clock.advance(61)
            start()

            assertEquals(1, check().attempts)
        }

    @Test
    fun `another session in place of the open one is another attempt`() =
        runTest {
            verified()
            start()
            val first = check().sessionId
            ramp.settingsRows.set(Network.MAINNET) { it.copy(kycWorkflowRecovery = "wf-recovery-2") }
            ramp.book.invalidate()

            start()

            assertTrue(first != check().sessionId)
            assertEquals(2, check().attempts)
        }

    @Test
    fun `a case is about one account`() =
        runTest {
            verified()
            val other = ramp.user("+254700000031")
            ramp.verified(other, stranger)
            start()

            assertEquals(RampError.RecoveryCheckClosed, checks.start(case, other).error())
            assertEquals(amina, check().account)
        }

    // The answers: every row of the design's matching table

    @Test
    fun `the same person, by the ID number, the document and the face of the account's own check`() =
        runTest {
            verified()
            assertEquals(same, answerOf())
            assertEquals(account().personKey, check().matchedKey)
            assertTrue(checks.stillMatches(case))
        }

    @Test
    fun `the same person with another document`() =
        runTest {
            verified()
            assertEquals(same, answerOf(passport, proofs(documents = emptyList())))
        }

    @Test
    fun `the same document of an account from before the person key`() =
        runTest {
            verified()
            forgetPersonKey()
            assertEquals(same, answerOf())
            assertEquals(account().identityKey, check().matchedKey)
            assertNull(account().personKey, "a recovery check gives an account no key")
        }

    @Test
    fun `the same document whose ID number can't be read`() =
        runTest {
            verified()
            assertEquals(same, answerOf(KycDocument(card.issuingCountry, card.type, card.number)))
            assertEquals(account().identityKey, check().matchedKey)
        }

    @Test
    fun `an older account with another document is compared with its old approval, which isn't written down`() =
        runTest {
            verified()
            forgetPersonKey()
            assertEquals(same, answerOf(passport))
            assertNull(account().personKey)
        }

    @Test
    fun `an older account whose old approval can't be read any more can't be compared with another document`() =
        runTest {
            verified()
            forgetPersonKey()
            val approved = account().sessionId!!
            start()
            approve(passport)
            ramp.didit.forget(approved)
            read()
            assertEquals(unsure(RecoveryReason.NOT_COMPARABLE), answer())
        }

    @Test
    fun `somebody else's document is somebody else, whatever their face is linked to`() =
        runTest {
            verified()
            assertEquals(RecoveryAnswer.DIFFERENT to null, answerOf(stranger))
            assertNull(check().matchedKey)
            assertFalse(checks.stillMatches(case))
            assertEquals(RampError.RecoveryCheckClosed, checks.start(case, amina).error())
        }

    @Test
    fun `another document without an ID number can't be compared`() =
        runTest {
            verified()
            val unread = KycDocument("KEN", "Passport", "ZZ0000009")
            assertEquals(unsure(RecoveryReason.NOT_COMPARABLE), answerOf(unread))
        }

    @Test
    fun `the same document read with another ID number is unclear`() =
        runTest {
            verified()
            val misread = KycDocument(card.issuingCountry, card.type, card.number, "10000009")
            assertEquals(unsure(RecoveryReason.KEYS_DISAGREE), answerOf(misread))
        }

    @Test
    fun `an approval without a readable document, or that doesn't say whose it is, is unclear`() =
        runTest {
            verified()
            assertEquals(unsure(RecoveryReason.DOCUMENT_UNREADABLE), answerOf(document = null))
            approve(subject = null)
            read()
            assertEquals(unsure(RecoveryReason.CHECKS_INCOMPLETE), answer())
        }

    @Test
    fun `every check must have passed and be there`() =
        runTest {
            verified()
            val incomplete = unsure(RecoveryReason.CHECKS_INCOMPLETE)
            assertEquals(incomplete, answerOf(proofs = null))
            for (missing in listOf(proofs(document = false), proofs(liveness = false), proofs(faceMatch = false))) {
                approve(proofs = missing)
                read()
                assertEquals(incomplete, answer())
            }
        }

    @Test
    fun `a doubt of the provider's own is unclear`() =
        runTest {
            verified()
            assertEquals(unsure(RecoveryReason.DOCUMENT_DOUBTED), answerOf(proofs = proofs(doubted = true)))
        }

    @Test
    fun `the right number without the account's own face is never the same person`() =
        runTest {
            verified()
            val unlinked = unsure(RecoveryReason.FACE_NOT_LINKED)
            assertEquals(unlinked, answerOf(proofs = proofs(faces = emptyList())))
            val others =
                listOf(
                    match(sessionId = "a-check-a-thief-ran-on-the-account"),
                    match(sessionId = null),
                    match(subject = reference),
                )
            for (other in others) {
                approve(proofs = proofs(faces = listOf(other)))
                read()
                assertEquals(unlinked, answer())
            }
        }

    @Test
    fun `a face the provider knows from elsewhere, a blocklist, or may not have named is unclear`() =
        runTest {
            verified()
            val elsewhere = unsure(RecoveryReason.KNOWN_ELSEWHERE)
            assertEquals(elsewhere, answerOf(proofs = proofs(faces = listOf(match(), match("user:another")))))
            val others =
                listOf(
                    proofs(everyMatch = false),
                    proofs(faces = listOf(match(isBlocklisted = true))),
                    proofs(faces = listOf(match(isBlocklisted = null))),
                    proofs(faces = listOf(match(), match(subject = null))),
                    proofs(faces = listOf(match(), match("recovery:${UUID.randomUUID()}"))),
                    proofs(faces = listOf(match(), match("merchant:${ramp.crynce.merchantId}"))),
                    proofs(faces = listOf(match(), match("merchant:not-an-id"))),
                    proofs(documents = listOf(match("user:another"))),
                )
            for (other in others) {
                approve(proofs = other)
                read()
                assertEquals(elsewhere, answer())
            }
        }

    @Test
    fun `the person's own merchant account and this case's earlier attempt are no surprise`() =
        runTest {
            verified()
            ramp.verified(ramp.crynce, passport)
            val known = listOf(match(), match("merchant:${ramp.crynce.merchantId}"), match(reference))
            assertEquals(same, answerOf(proofs = proofs(faces = known)))
        }

    /** Somebody at the owner's unlocked phone starts verifying the account again, and is approved as themselves. */
    private suspend fun takenOver(): String {
        val approved = account().sessionId!!
        ramp.didit.set(approved, KycStatus.DOCUMENT_EXPIRED)
        ramp.webhook(approved, KycEnvironment.LIVE)
        ramp.verified(amina, stranger)
        assertEquals(VerificationReason.IDENTITY_CHANGED, account().reason)
        return approved
    }

    @Test
    fun `the owner is still the owner after somebody else began verifying their account again`() =
        runTest {
            verified()
            val approved = takenOver()
            val theirs = account().sessionId

            assertEquals(same, answerOf(proofs = proofs(faces = listOf(match(sessionId = approved)))))
            assertTrue(checks.stillMatches(case))

            approve(proofs = proofs(faces = listOf(match(sessionId = theirs))))
            read()
            assertEquals(unsure(RecoveryReason.FACE_NOT_LINKED), answer(), "the thief's own check links nobody")
        }

    @Test
    fun `a forgery with the owner's number never makes the forger the owner`() =
        runTest {
            verified()
            val owners = account().sessionId!!
            ramp.didit.set(owners, KycStatus.DOCUMENT_EXPIRED)
            ramp.webhook(owners, KycEnvironment.LIVE)
            ramp.startKyc(amina, TESTNET)
            val forged = ramp.sessionOf(Subject.user(amina))
            val faces = listOf(match(sessionId = "another"))
            ramp.didit.set(forged, KycStatus.APPROVED, passport, proofs = proofs(faces = faces))
            ramp.webhook(forged, KycEnvironment.LIVE)
            assertEquals(VerificationStatus.VERIFIED, account().status, "nobody is refused for it")

            val byForger = proofs(faces = listOf(match(sessionId = forged)))
            assertEquals(unsure(RecoveryReason.FACE_NOT_LINKED), answerOf(passport, byForger))
            approve(proofs = proofs(faces = listOf(match(sessionId = owners))))
            read()
            assertEquals(same, answer(), "and the owner still is")
        }

    /** The account is approved again after its document expired, with nothing linking the face to the first check. */
    private suspend fun approvedAgain(): String {
        val before = account().sessionId!!
        ramp.didit.set(before, KycStatus.DOCUMENT_EXPIRED)
        ramp.webhook(before, KycEnvironment.LIVE)
        ramp.verified(amina, passport)
        assertEquals(VerificationStatus.VERIFIED, account().status)
        return before
    }

    @Test
    fun `an owner whose approved session is gone at the provider is unclear, by whichever check they are linked`() =
        runTest {
            verified()
            val gone = approvedAgain()
            ramp.didit.forget(gone)
            start()
            for (linked in listOf(gone, account().sessionId!!)) {
                approve(passport, proofs(faces = listOf(match(sessionId = linked))))
                read()
                assertEquals(unsure(RecoveryReason.FACE_NOT_LINKED), answer())
            }
        }

    @Test
    fun `an owner whose approved session was never known is unclear, though verified again since`() =
        runTest {
            verified()
            ramp.verificationRows.rows.replaceAll { _, row -> row.copy(approvedIn = Verification.UNKNOWN_SESSION) }
            val first = approvedAgain()
            start()
            for (linked in listOf(first, account().sessionId!!)) {
                approve(passport, proofs(faces = listOf(match(sessionId = linked))))
                read()
                assertEquals(unsure(RecoveryReason.FACE_NOT_LINKED), answer())
            }
        }

    @Test
    fun `an approval taken back after another check replaced it links nobody`() =
        runTest {
            verified()
            val approved = takenOver()
            val linked = proofs(faces = listOf(match(sessionId = approved)))
            start()
            approve(proofs = linked)
            ramp.didit.decline(approved)
            read()
            assertEquals(unsure(RecoveryReason.FACE_NOT_LINKED), answer())
        }

    /** An earlier case about [userId] that [end] ended, as the provider would match it. */
    private suspend fun earlierCase(userId: UserId = amina, end: suspend (String) -> Unit): KycMatch {
        val earlier = UUID.randomUUID()
        checks.start(earlier, userId).value()
        val session =
            ramp.recoveryRows.rows
                .getValue(earlier)
                .sessionId!!
        end(session)
        ramp.webhook(session, KycEnvironment.LIVE)
        return match("recovery:$earlier", session)
    }

    private fun ended(
        session: String,
        document: KycDocument = card,
        proofs: KycProofs = proofs(),
    ) {
        val subject =
            ramp.recoveryRows.rows.values
                .first { it.sessionId == session }
                .reference
        ramp.didit.set(session, KycStatus.APPROVED, document, subject = subject, proofs = proofs)
    }

    @Test
    fun `an earlier case of the same account that showed the owner, or simply failed, is no surprise`() =
        runTest {
            verified()
            val owner = earlierCase { ended(it) }
            val failed = earlierCase { ramp.didit.decline(it, KycDeclineReason.LIVENESS) }
            assertEquals(same, answerOf(proofs = proofs(faces = listOf(match(), owner, failed))))
        }

    @Test
    fun `an earlier case that showed somebody else, was unclear, isn't over or is another account's is`() =
        runTest {
            verified()
            val other = ramp.user("+254700000033")
            ramp.verified(other, stranger)
            val cases =
                listOf(
                    earlierCase { ended(it, stranger) },
                    earlierCase { ended(it, proofs = proofs(faces = emptyList())) },
                    earlierCase { ramp.didit.decline(it, KycDeclineReason.FACE_MATCH) },
                    earlierCase { ramp.didit.decline(it, KycDeclineReason.SCREENING) },
                    earlierCase { },
                    earlierCase(other) { ramp.didit.decline(it) },
                    match("recovery:not-an-id"),
                )
            start()
            for (earlier in cases) {
                approve(proofs = proofs(faces = listOf(match(), earlier)))
                read()
                assertEquals(unsure(RecoveryReason.KNOWN_ELSEWHERE), answer())
            }
        }

    @Test
    fun `a case that once showed somebody else is never made good by how it ended`() =
        runTest {
            verified()
            val earlier = earlierCase { ended(it, stranger) }
            ramp.didit.decline(earlier.sessionId!!)
            ramp.webhook(earlier.sessionId!!, KycEnvironment.LIVE)
            assertEquals(
                unsure(RecoveryReason.KNOWN_ELSEWHERE),
                answerOf(proofs = proofs(faces = listOf(match(), earlier))),
            )
        }

    @Test
    fun `an account whose verification staff reset meanwhile has nothing to compare with`() =
        runTest {
            verified()
            start()
            approve()
            ramp.verificationRows.rows.replaceAll { _, row -> row.copy(identityKey = null, personKey = null) }
            read()
            assertEquals(unsure(RecoveryReason.NOTHING_TO_COMPARE), answer())
        }

    @Test
    fun `what the provider declines or lets run out has failed, with our own reason`() =
        runTest {
            verified()
            val reasons =
                mapOf(
                    KycDeclineReason.DOCUMENT to RecoveryReason.DOCUMENT,
                    KycDeclineReason.DOCUMENT_EXPIRED to RecoveryReason.DOCUMENT_EXPIRED,
                    KycDeclineReason.LIVENESS to RecoveryReason.LIVENESS,
                    KycDeclineReason.FACE_MATCH to RecoveryReason.FACE_MATCH,
                    KycDeclineReason.SCREENING to RecoveryReason.NOT_APPROVED,
                    KycDeclineReason.REFUSED to RecoveryReason.NOT_APPROVED,
                    KycDeclineReason.OTHER to RecoveryReason.DECLINED,
                )
            start()
            for ((said, reason) in reasons) {
                ramp.didit.decline(check().sessionId!!, said)
                read()
                assertEquals(RecoveryAnswer.FAILED to reason, answer())
            }
            ramp.didit.set(check().sessionId!!, KycStatus.DOCUMENT_EXPIRED)
            read()
            assertEquals(RecoveryAnswer.FAILED to RecoveryReason.DOCUMENT_EXPIRED, answer())
            ramp.didit.set(check().sessionId!!, KycStatus.EXPIRED)
            read()
            assertEquals(RecoveryAnswer.FAILED to RecoveryReason.SESSION_EXPIRED, answer())
        }

    @Test
    fun `an answer for another subject is never taken`() =
        runTest {
            verified()
            start()
            approve(subject = "user:$amina")
            assertIs<Resource.Error>(read())
            assertEquals(RecoveryAnswer.PENDING, check().answer)
            assertTrue("subject_mismatch" in ramp.alerts.stuck)
        }

    // The last look

    @Test
    fun `still the same only while the provider can be asked and still says so`() =
        runTest {
            verified()
            answerOf()

            ramp.didit.failure = IntegrationError.Unavailable("fake")
            assertFalse(checks.stillMatches(case), "nobody to ask: later")
            assertEquals(same, answer(), "and the answer stands meanwhile")

            ramp.didit.failure = null
            assertTrue(checks.stillMatches(case))
            ramp.didit.decline(check().sessionId!!)
            assertFalse(checks.stillMatches(case), "a reviewer took it back")
            assertEquals(RecoveryAnswer.FAILED, check().answer)
        }

    @Test
    fun `no longer the same once the account holds another key`() =
        runTest {
            verified()
            answerOf(passport)
            ramp.verificationRows.rows.replaceAll { _, row -> row.copy(personKey = "another") }
            assertFalse(checks.stillMatches(case))
        }

    @Test
    fun `an unclear answer never still matches`() =
        runTest {
            verified()
            answerOf(proofs = proofs(faces = emptyList()))
            assertFalse(checks.stillMatches(case))
        }

    // What it leaves alone

    @Test
    fun `a check changes no verification, claims no identity and lifts no block`() =
        runTest {
            verified()
            ramp.blockUser(amina, BlockReason.OPS, "why", "staff-1")
            val rows = ramp.verificationRows.rows.toMap()

            assertEquals(same, answerOf())
            val flags = checks.result(case)!!.flags
            assertTrue(flags.isBarred)
            assertEquals(account().verifiedAt, flags.accountVerifiedAt)
            assertEquals(rows, ramp.verificationRows.rows.toMap())
            assertTrue(ramp.blocks.isBlocked(amina, account().identityKeys))

            approve(stranger)
            read()
            assertEquals(rows, ramp.verificationRows.rows.toMap())
        }

    @Test
    fun `the stranger's own account is untouched and still theirs to verify`() =
        runTest {
            verified()
            answerOf(stranger)
            val other = ramp.user("+254700000032")
            ramp.verified(other, stranger)
            assertEquals(VerificationStatus.VERIFIED, account(other).status)
        }

    // How the answer arrives

    @Test
    fun `a sandbox webhook can't speak for a recovery check`() =
        runTest {
            verified()
            start()
            approve()
            assertIs<Resource.Success<Unit>>(ramp.webhook(check().sessionId!!, KycEnvironment.SANDBOX))
            assertEquals(RecoveryAnswer.PENDING, check().answer)
            assertTrue("wrong_environment" in ramp.alerts.stuck)
        }

    @Test
    fun `a webhook is delivered again while the provider can't be asked`() =
        runTest {
            verified()
            start()
            ramp.didit.failure = IntegrationError.Unavailable("fake")
            assertEquals(RampError.KycUnavailable, read().error())
        }

    @Test
    fun `without a webhook, reading the result asks, but not every time`() =
        runTest {
            verified()
            start()
            approve()
            assertEquals(RecoveryAnswer.PENDING, answer().first, "asked a moment ago")
            ramp.clock.advance(6)
            assertEquals(same, answer())
        }

    @Test
    fun `the sweep reads what no webhook told, and ends what the person left`() =
        runTest {
            verified()
            start()
            val expiry = check().sessionExpiresAt!!
            approve()
            ramp.clock.advance(301)
            ramp.sweepRecoveries()
            assertEquals(RecoveryAnswer.SAME, check().answer)

            val left = UUID.randomUUID()
            checks.start(left, amina).value()
            ramp.clock.advance(expiry.epochSecond - ramp.clock.instant().epochSecond + 3_600)
            ramp.sweepRecoveries()
            val ended = ramp.recoveryRows.rows.getValue(left)
            assertEquals(RecoveryAnswer.FAILED to RecoveryReason.SESSION_EXPIRED, ended.answer to ended.reason)
        }

    @Test
    fun `one the provider still has, or doesn't speak about, isn't ended however late`() =
        runTest {
            verified()
            start()
            for (isSubmitted in listOf(true, null)) {
                ramp.didit.set(check().sessionId!!, KycStatus.PENDING, isSubmitted = isSubmitted)
                ramp.clock.advance(3 * 86_400)
                ramp.sweepRecoveries()
                assertEquals(RecoveryAnswer.PENDING, check().answer)
            }
        }

    @Test
    fun `the matched key is forgotten thirty days on`() =
        runTest {
            verified()
            answerOf()
            ramp.clock.advance(31 * 86_400)
            ramp.sweepRecoveries()
            assertNull(check().matchedKey)
            assertEquals(RecoveryAnswer.SAME, check().answer)
            assertFalse(checks.stillMatches(case))
        }

    @Test
    fun `a verification's own reasons are not a recovery check's`() {
        val shared = RecoveryReason.entries.mapNotNull { VerificationReason.of(it.code) }
        assertFalse(VerificationReason.IDENTITY_CHANGED in shared || VerificationReason.IDENTITY_IN_USE in shared)
    }
}
