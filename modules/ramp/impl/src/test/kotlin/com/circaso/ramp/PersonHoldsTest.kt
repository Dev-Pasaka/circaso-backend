package com.circaso.ramp

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycCause
import com.circaso.integrations.api.KycCauseKind
import com.circaso.integrations.api.KycCheck
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycMatch
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.HeldCause
import com.circaso.ramp.domain.models.PersonHold
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.shared.DomainError
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What holds a verified person back from a payment partner, and an admin clearing it. Invented people throughout. */
class PersonHoldsTest {
    private val ramp = Harness()
    private val amina = ramp.amina
    private val subject = Subject.user(amina)
    private val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
    private val merchant = Subject.merchant(MerchantId.new())

    private suspend fun verified(): String {
        ramp.requireKyc(Network.MAINNET) {
            it.copy(kycEnvironment = KycEnvironment.LIVE, kycWorkflowUser = "workflow")
        }
        ramp.book.invalidate()
        assertNotNull(ramp.startKyc(amina, Network.MAINNET).getOrNull())
        val session = ramp.sessionOf(subject)
        ramp.didit.approve(session, card)
        ramp.webhook(session, KycEnvironment.LIVE)
        return session
    }

    private fun match(
        of: Subject = merchant,
        session: String? = "their-session",
        check: KycCheck = KycCheck.SELFIE,
        isBlocklisted: Boolean? = false,
    ) = KycCause(KycCauseKind.DUPLICATE, check, match = KycMatch(of.reference, session, isBlocklisted))

    private fun risk(kind: KycCauseKind, code: String? = "A_CODE") = KycCause(kind, KycCheck.DOCUMENT, code)

    private fun said(session: String, vararg causes: KycCause) {
        val isElsewhere = causes.any { it.match != null }
        val sharing = if (isElsewhere) KycSharing.KNOWN_ELSEWHERE else KycSharing.SUSPECT
        ramp.didit.set(session, KycStatus.APPROVED, card, sharing = sharing, causes = causes.toList())
    }

    private suspend fun hold(): PersonHold = assertIs<Resource.Success<PersonHold>>(ramp.personHolds.read(amina)).data

    private suspend fun clear(version: String): Resource<PersonHold> = ramp.personHolds.clear(amina, version, "staff-1")

    private fun Resource<*>.refusal(): DomainError = assertIs<Resource.Error>(this).error

    private suspend fun standing(): PartnerKycStanding {
        ramp.clock.advance(seconds = 60)
        return ramp.partnerKycService.confirmed(amina, Network.MAINNET)
    }

    @Test
    fun `somebody who is a merchant too is held, shown why, and passes once an admin cleared it`() =
        runTest {
            val session = verified()
            said(session, match())
            assertEquals(PartnerKycStanding.UNDER_REVIEW, standing())

            val hold = hold()
            assertTrue(hold.isHeld)
            assertNull(hold.obstacle)
            assertEquals("seen_elsewhere", hold.problem?.code)
            assertEquals(
                merchant,
                hold.causes
                    .single()
                    .other
                    ?.subject,
            )

            val before = ramp.verificationRows.rows.toMap()
            val cleared = assertIs<Resource.Success<PersonHold>>(clear(hold.version)).data
            assertFalse(cleared.isHeld)
            assertEquals("staff-1", cleared.clearance?.clearedBy)
            assertEquals(before, ramp.verificationRows.rows.toMap(), "the verification and the badge are untouched")
            assertEquals(PartnerKycStanding.CLEAR, standing())
            assertEquals(RampError.PersonNotHeld, clear(hold.version).refusal(), "cleared already")
        }

    @Test
    fun `a new cause, a new match or a new session holds again, and one cause less doesn't`() =
        runTest {
            val session = verified()
            val suspicious = risk(KycCauseKind.SUSPICIOUS)
            said(session, match(), suspicious)
            clear(hold().version)
            assertEquals(PartnerKycStanding.CLEAR, standing())

            said(session, suspicious, match())
            assertEquals(PartnerKycStanding.CLEAR, standing(), "the order says nothing")
            said(session, match())
            assertEquals(PartnerKycStanding.CLEAR, standing())

            val news =
                listOf(
                    arrayOf(match(), suspicious, risk(KycCauseKind.SUSPICIOUS, "ANOTHER_CODE")),
                    arrayOf(match(), suspicious, suspicious),
                    arrayOf(match(session = "another-session"), suspicious),
                    arrayOf(match(), match(Subject.user(UserId.new())), suspicious),
                    arrayOf(match(check = KycCheck.DOCUMENT), suspicious),
                )
            for (causes in news) {
                said(session, *causes)
                assertEquals(PartnerKycStanding.UNDER_REVIEW, standing())
                assertTrue(hold().isHeld)
                assertNotNull(hold().clearance, "what was cleared before is still shown")
            }

            said(session, match(), suspicious)
            val row = ramp.verificationRows.rows.getValue(subject to KycEnvironment.LIVE)
            assertNotNull(ramp.clearances.latest(amina, session))
            assertNull(ramp.clearances.latest(amina, "the next session"))
            assertEquals(session, row.sessionId)
        }

    @Test
    fun `a match that doesn't name its session is counted, so one more is a new one`() =
        runTest {
            val session = verified()
            said(session, match(session = null))
            clear(hold().version)
            assertEquals(PartnerKycStanding.CLEAR, standing())
            said(session, match(session = null), match(session = null))
            assertEquals(PartnerKycStanding.UNDER_REVIEW, standing())
        }

    @Test
    fun `a blocklist, a proven attack, a screening and what can't be named are never cleared`() =
        runTest {
            val session = verified()
            val clearable = listOf(KycCauseKind.OTHER_IDENTITY, KycCauseKind.ATTACK_SIGN, KycCauseKind.SUSPICIOUS)
            val never = KycCauseKind.entries - clearable.toSet() - KycCauseKind.DUPLICATE
            val causes =
                never.map { risk(it) } +
                    KycCause(KycCauseKind.DUPLICATE, KycCheck.SELFIE, isWhole = false) +
                    match(isBlocklisted = null) +
                    KycCause(KycCauseKind.DUPLICATE, KycCheck.SELFIE, match = KycMatch(null, null, false))
            for (cause in causes) {
                said(session, match(), cause)
                assertEquals(RampError.PersonNotClearable, hold().obstacle, "${cause.kind}")
                assertEquals(RampError.PersonNotClearable, clear(hold().version).refusal(), "${cause.kind}")
            }
            said(session)
            assertEquals(RampError.PersonNotClearable, hold().obstacle, "nobody can say why")
            assertTrue(ramp.clearances.rows.isEmpty())

            for (kind in clearable) {
                said(session, risk(kind))
                assertIs<Resource.Success<PersonHold>>(clear(hold().version), "$kind")
            }
        }

    @Test
    fun `a clearing never goes around a block, before or after it`() =
        runTest {
            val session = verified()
            val other = ramp.user("+254700000031")
            said(session, match(Subject.user(other)))
            ramp.blockUser(other, BlockReason.OPS, "why", "staff-1")
            assertTrue(
                hold()
                    .causes
                    .single()
                    .other!!
                    .isBarred,
            )
            assertEquals(RampError.PersonBarred, clear(hold().version).refusal())
            assertTrue(ramp.blocks.rows.isNotEmpty())

            ramp.unblockUser(other)
            assertIs<Resource.Success<PersonHold>>(clear(hold().version))
            assertEquals(PartnerKycStanding.CLEAR, standing())
            ramp.blockUser(other, BlockReason.OPS, "why", "staff-1")
            assertEquals(PartnerKycStanding.UNDER_REVIEW, standing())
            assertEquals("person_barred $other", ramp.alerts.stuck.last())
            ramp.unblockUser(other)
            ramp.blockUser(amina, BlockReason.OPS, "why", "staff-1")
            assertEquals(PartnerKycStanding.BLOCKED, standing())
            assertEquals(RampError.PersonBarred, hold().obstacle)
        }

    @Test
    fun `only what was read is cleared, and nothing while nobody can be asked`() =
        runTest {
            assertEquals(RampError.PersonNotVerified, ramp.personHolds.read(amina).refusal())
            val session = verified()
            assertFalse(hold().isHeld)
            assertEquals(RampError.PersonNotHeld, clear(hold().version).refusal())

            said(session, match())
            val read = hold().version
            said(session, match(), risk(KycCauseKind.SUSPICIOUS))
            assertNotEquals(read, hold().version)
            assertEquals(RampError.PersonHoldChanged, clear(read).refusal())

            said(session, match())
            val key = subject to KycEnvironment.LIVE
            ramp.didit.afterDecision = {
                ramp.verificationRows.rows.computeIfPresent(key) { _, row -> row.copy(sessionId = "another") }
            }
            assertEquals(RampError.PersonHoldChanged, clear(read).refusal())
            ramp.verificationRows.rows.computeIfPresent(key) { _, row -> row.copy(sessionId = session) }

            ramp.didit.decisionFailure = IntegrationError.Unavailable("didit")
            assertEquals(RampError.VerificationUnreadable, clear(read).refusal())
            ramp.didit.decisionFailure = null
            ramp.didit.set(session, KycStatus.IN_REVIEW)
            assertEquals(RampError.PersonNotVerified, clear(read).refusal())
            assertEquals(VerificationStatus.VERIFIED, ramp.verificationRows.rows[key]?.status, "a look changes nothing")
            assertTrue(ramp.clearances.rows.isEmpty())
        }

    @Test
    fun `a session that isn't ours shows no account, and can be cleared only while it has a name`() =
        runTest {
            val session = verified()

            suspend fun cause(subject: String?, theirs: String?): HeldCause {
                val match = KycMatch(subject, theirs, false)
                said(session, KycCause(KycCauseKind.DUPLICATE, KycCheck.SELFIE, match = match))
                return hold().causes.single()
            }
            for (reference in listOf(null, "somebody", "user:not-an-id", "recovery:${UUID.randomUUID()}")) {
                val cause = cause(reference, "their-session")
                assertNull(cause.other)
                assertTrue(cause.isClearable)
            }
            assertFalse(cause(null, null).isClearable)
        }
}
