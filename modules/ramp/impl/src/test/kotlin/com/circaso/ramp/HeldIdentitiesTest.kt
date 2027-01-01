package com.circaso.ramp

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.UserVerificationChanged
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.KycState
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationReason
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.usecases.ResetMerchantVerification
import com.circaso.ramp.presentation.api.toOps
import com.circaso.shared.Resource
import com.circaso.shared.decode
import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Staff settling an account that somebody was approved on who isn't known to be its owner (2027-01-01): the owner
 * keeps it, with the keys and the session their face is known from.
 */
class HeldIdentitiesTest {
    private val ramp = Harness()
    private val amina = ramp.user("+254700000001")
    private val subject = Subject.user(amina)
    private val card = KycDocument("KEN", "Identity Card", "200000017", "10000008")
    private val stranger = KycDocument("KEN", "Identity Card", "200000066", "10000032")

    private fun <T> Resource<T>.error() = (this as Resource.Error).error

    private fun <T> Resource<T>.value() = (this as Resource.Success).data

    private fun account(of: Subject = subject) = ramp.verificationRows.rows[of to KycEnvironment.LIVE]!!

    private fun live() = ramp.requireKyc { it.copy(kycEnvironment = KycEnvironment.LIVE) }

    /** The account is verified, its document expires, and somebody else is approved on it. The owner's row before. */
    private suspend fun takenOver(newcomer: KycDocument = stranger): Verification {
        live()
        ramp.verified(amina, card)
        ramp.clock.advance(YEAR)
        ramp.didit.set(account().sessionId!!, KycStatus.DOCUMENT_EXPIRED, card)
        ramp.webhook(account().sessionId!!, KycEnvironment.LIVE)
        val owners = account()
        ramp.clock.advance(60)
        ramp.verified(amina, newcomer)
        assertEquals(VerificationStatus.IN_REVIEW, account().status)
        ramp.clock.advance(60)
        return owners
    }

    private suspend fun keep(readAt: Instant = account().updatedAt) =
        ramp.keepOwner(subject, KycEnvironment.LIVE, readAt)

    /** A pass of the sweep long after any row was last asked about. */
    private suspend fun swept() {
        ramp.clock.advance(3_600)
        ramp.sweepVerifications()
    }

    // Keeping the owner

    @Test
    fun `keeping the owner gives back exactly what they had - keys, session, date and an expired document`() =
        runTest {
            val owners = takenOver()

            val kept = keep().value()

            assertEquals(kept, account())
            assertEquals(VerificationStatus.EXPIRED to VerificationReason.DOCUMENT_EXPIRED, kept.status to kept.reason)
            assertEquals(owners.identityKeys, kept.identityKeys)
            assertEquals(owners.sessionId, kept.sessionId)
            assertEquals(owners.sessionId, kept.approvedSessionId)
            assertEquals(owners.verifiedAt, kept.verifiedAt)
            assertNull(kept.sessionToken ?: kept.sessionUrl)
            assertEquals(ramp.clock.instant(), kept.updatedAt)
        }

    @Test
    fun `an owner whose approval the provider calls good again is verified, told so, and trades`() =
        runTest {
            val owners = takenOver()
            ramp.didit.approve(owners.sessionId!!, card)

            val kept = keep().value()

            assertEquals(VerificationStatus.VERIFIED to null, kept.status to kept.reason)
            assertEquals(owners.verifiedAt, kept.verifiedAt, "when they were verified, not when staff decided")
            assertTrue(ramp.verifications.isVerified(subject, KycEnvironment.LIVE))
            assertEquals(
                KycState.VERIFIED,
                ramp.frames.kyc
                    .last()
                    .third.state,
            )
            val event = ramp.bus.published.last()
            assertEquals(event, ramp.outbox.written.last(), "written with the change, published after it")
            val said = event.decode<UserVerificationChanged>()
            assertTrue(said.verified)
            assertEquals(owners.verifiedAt, said.verifiedAt)
        }

    @Test
    fun `an approval that shows another document than the account's key never verifies the owner`() =
        runTest {
            val owners = takenOver()
            ramp.didit.approve(owners.sessionId!!, stranger)
            assertEquals(VerificationStatus.EXPIRED, keep().value().status)
        }

    @Test
    fun `an owner whose approval no longer stands keeps their keys and verifies again, and only they can`() =
        runTest {
            val owners = takenOver()
            ramp.didit.decline(owners.sessionId!!)

            val kept = keep().value()

            assertEquals(VerificationStatus.EXPIRED to VerificationReason.SESSION_EXPIRED, kept.status to kept.reason)
            assertEquals(owners.identityKeys, kept.identityKeys)
            assertEquals(
                owners.sessionId,
                kept.approvedIn,
                "the name is kept; the provider is asked about it each time",
            )
            assertNull(kept.sessionId ?: kept.verifiedAt)

            ramp.verified(amina, stranger)
            assertEquals(VerificationReason.IDENTITY_CHANGED, account().reason, "somebody else is held again")
            keep().value()
            ramp.verified(amina, card)
            assertEquals(VerificationStatus.VERIFIED, account().status)
        }

    @Test
    fun `an approval that can't be named, or that the provider forgot, is the same`() =
        runTest {
            val owners = takenOver()
            ramp.didit.forget(owners.sessionId!!)
            assertEquals(VerificationReason.SESSION_EXPIRED, keep().value().reason)

            val key = subject to KycEnvironment.LIVE
            ramp.verificationRows.rows[key] = account().copy(approvedIn = Verification.UNKNOWN_SESSION)
            ramp.verified(amina, stranger)
            val kept = keep().value()
            assertEquals(VerificationReason.SESSION_EXPIRED, kept.reason)
            assertNull(kept.approvedSessionId)
            assertEquals(owners.identityKeys, kept.identityKeys)
        }

    @Test
    fun `one session taken back and approved as somebody else is nobody's reference afterwards`() =
        runTest {
            live()
            ramp.verified(amina, card)
            val session = account().sessionId!!
            ramp.didit.decline(session)
            ramp.webhook(session, KycEnvironment.LIVE)
            ramp.didit.approve(session, stranger)
            ramp.webhook(session, KycEnvironment.LIVE)
            assertTrue(account().isHeldFromOwner)

            val kept = keep().value()

            assertEquals(VerificationStatus.EXPIRED, kept.status)
            assertNull(kept.approvedSessionId, "that session shows the newcomer now")
        }

    @Test
    fun `while the provider can't be asked nothing is decided, and it is only ever read`() =
        runTest {
            takenOver()
            val before = account()
            for (failure in listOf(IntegrationError.Unavailable("fake"), IntegrationError.NotConfigured("fake"))) {
                ramp.didit.failure = failure
                assertEquals(RampError.VerificationUnreadable, keep().error())
                assertEquals(before, account())
            }
            ramp.didit.failure = null
            ramp.masterKey = null
            assertEquals(RampError.VerificationUnreadable, keep().error(), "no key: no document could be recognised")
            assertEquals(before, account())
            ramp.masterKey = MASTER_KEY
            val started = ramp.didit.started.size
            keep().value()
            assertEquals(started, ramp.didit.started.size, "no session is started, continued or changed")
        }

    @Test
    fun `the sweep and the webhook never hold the account again for the session staff dropped`() =
        runTest {
            val owners = takenOver()
            val dropped = account().sessionId!!
            val stale = account()
            keep().value()
            val kept = account()

            ramp.webhook(dropped, KycEnvironment.LIVE)
            swept()
            ramp.verifications.refresh(stale)

            assertEquals(kept.copy(checkedAt = account().checkedAt), account())
            assertEquals(owners.sessionId, account().sessionId)
            assertNotEquals(dropped, account().sessionId)
        }

    @Test
    fun `the provider's later word about the owner's own approval reaches the row again`() =
        runTest {
            val owners = takenOver()
            ramp.didit.approve(owners.sessionId!!, card)
            keep().value()
            ramp.didit.decline(owners.sessionId)
            ramp.webhook(owners.sessionId, KycEnvironment.LIVE)
            assertEquals(VerificationStatus.DECLINED, account().status)
        }

    @Test
    fun `a block is neither lifted nor made by keeping the owner`() =
        runTest {
            val owners = takenOver()
            ramp.blockUser(amina, BlockReason.OPS, "why", "staff-1")
            val before = ramp.blocks.rows.toList()
            keep().value()
            assertEquals(before, ramp.blocks.rows)
            assertTrue(ramp.verifications.isBlocked(amina, KycEnvironment.LIVE))
            assertEquals(owners.identityKeys, account().identityKeys)
        }

    @Test
    fun `a merchant's account is kept the same way, and must exist`() =
        runTest {
            live()
            val passport = KycDocument("KEN", "Passport", "ZZ0000001", "10000008")
            ramp.verified(ramp.crynce, passport)
            val merchant = Subject.merchant(ramp.crynce.merchantId)
            val owners = account(merchant)
            ramp.didit.set(owners.sessionId!!, KycStatus.DOCUMENT_EXPIRED, passport)
            ramp.webhook(owners.sessionId, KycEnvironment.LIVE)
            ramp.verified(ramp.crynce, stranger)
            assertTrue(account(merchant).isHeldFromOwner)
            val resetting = ResetMerchantVerification(ramp.merchants, ramp.verifications)
            val reset = resetting(ramp.crynce.merchantId, KycEnvironment.LIVE)
            assertEquals(RampError.VerificationHeld, reset.error())

            val kept = ramp.keepOwner(merchant, KycEnvironment.LIVE, account(merchant).updatedAt).value()
            assertEquals(VerificationReason.DOCUMENT_EXPIRED, kept.reason)
            assertEquals(owners.identityKeys to owners.sessionId, kept.identityKeys to kept.sessionId)

            ramp.verified(ramp.crynce, unnumbered)
            assertEquals(VerificationReason.IDENTITY_UNCONFIRMED, account(merchant).reason)
            assertEquals(RampError.VerificationHeld, resetting(ramp.crynce.merchantId, KycEnvironment.LIVE).error())
            val again = ramp.keepOwner(merchant, KycEnvironment.LIVE, account(merchant).updatedAt).value()
            assertEquals(owners.identityKeys, again.identityKeys)

            val nobody = Subject.merchant(MerchantId.new())
            val missing = ramp.keepOwner(nobody, KycEnvironment.LIVE, kept.updatedAt)
            assertEquals(RampError.MerchantNotFound, missing.error())
        }

    // Approved without an ID number: nobody can say whose it is

    private val unnumbered = KycDocument("KEN", "Passport", "ZZ0000099")

    @Test
    fun `an approval without an ID number on a verified account is the owner's to keep, and never reset`() =
        runTest {
            val owners = takenOver(unnumbered)
            val held = account()
            assertEquals(VerificationReason.IDENTITY_UNCONFIRMED, held.reason)
            assertTrue(held.toOps().canKeepOwner)
            assertEquals(RampError.VerificationHeld, ramp.resetVerification(subject, KycEnvironment.LIVE).error())
            assertEquals(held, account())

            val kept = keep().value()

            assertEquals(VerificationReason.DOCUMENT_EXPIRED, kept.reason)
            assertEquals(owners.identityKeys to owners.sessionId, kept.identityKeys to kept.sessionId)
            assertEquals(owners.verifiedAt, kept.verifiedAt)
            assertFalse(kept.toOps().canKeepOwner)
            ramp.webhook(held.sessionId!!, KycEnvironment.LIVE)
            swept()
            assertEquals(VerificationReason.DOCUMENT_EXPIRED, account().reason)
        }

    @Test
    fun `a newcomer dropped once who comes back without an ID number is held from the owner again`() =
        runTest {
            val owners = takenOver()
            ramp.didit.decline(owners.sessionId!!)
            keep().value()
            ramp.verified(amina, unnumbered)
            assertEquals(VerificationReason.IDENTITY_UNCONFIRMED, account().reason)

            assertEquals(RampError.VerificationHeld, ramp.resetVerification(subject, KycEnvironment.LIVE).error())
            assertEquals(owners.identityKeys, keep().value().identityKeys)
        }

    @Test
    fun `a first try without an ID number has no owner - it is reset, and there is nobody to keep`() =
        runTest {
            live()
            ramp.verified(amina, unnumbered)
            assertEquals(VerificationReason.IDENTITY_UNCONFIRMED, account().reason)
            assertFalse(account().toOps().canKeepOwner)
            assertEquals(RampError.VerificationNotHeld, keep().error())
            assertTrue(ramp.resetVerification(subject, KycEnvironment.LIVE).value())
        }

    // An approval taken back while staff decide

    @Test
    fun `an owner's approval taken back between the read and the commit doesn't stay verified`() =
        runTest {
            val owners = takenOver()
            ramp.didit.approve(owners.sessionId!!, card)
            ramp.didit.afterDecision = { ramp.didit.decline(owners.sessionId) }

            val kept = keep().value()

            assertEquals(VerificationStatus.DECLINED, kept.status)
            assertEquals(kept, account())
            assertEquals(owners.identityKeys, kept.identityKeys)
        }

    @Test
    fun `a second read that fails leaves the settled account as it is, and says so`() =
        runTest {
            val failures =
                listOf<() -> Unit>(
                    { ramp.didit.failure = IntegrationError.Unavailable("fake") },
                    { ramp.didit.crash = IllegalStateException("the database went away") },
                )
            for (fail in failures) {
                val owners = takenOver()
                ramp.didit.approve(owners.sessionId!!, card)
                ramp.didit.afterDecision = fail

                assertEquals(VerificationStatus.VERIFIED, keep().value().status)

                assertEquals(VerificationStatus.VERIFIED, account().status)
                assertTrue("second_read_failed" in ramp.alerts.stuck)
                ramp.alerts.stuck.clear()
                ramp.didit.failure = null
                ramp.didit.crash = null
                ramp.verificationRows.rows.clear()
            }
        }

    // Rows that aren't theirs to settle

    @Test
    fun `any row that isn't held as somebody else's is refused`() =
        runTest {
            live()
            val now = ramp.clock.instant()
            assertEquals(RampError.VerificationNotHeld, keep(now).error(), "nobody ever started")
            ramp.verified(amina, card)
            val key = subject to KycEnvironment.LIVE
            val verified = account()
            val others =
                listOf(
                    VerificationStatus.VERIFIED to null,
                    VerificationStatus.PENDING to null,
                    VerificationStatus.IN_REVIEW to null,
                    VerificationStatus.DECLINED to VerificationReason.BLOCKED,
                    VerificationStatus.DECLINED to VerificationReason.IDENTITY_IN_USE,
                    VerificationStatus.EXPIRED to VerificationReason.DOCUMENT_EXPIRED,
                )
            for ((status, reason) in others) {
                val row = verified.copy(status = status, reason = reason)
                ramp.verificationRows.rows[key] = row
                assertEquals(RampError.VerificationNotHeld, keep().error(), "$status $reason")
                assertEquals(row, account())
            }
        }

    @Test
    fun `a decision about an older reading is refused, and so is a second one`() =
        runTest {
            takenOver()
            val before = account()
            val stale = before.updatedAt.minusSeconds(1)
            assertEquals(RampError.VerificationChanged, keep(stale).error())
            assertEquals(before, account())

            keep().value()
            assertEquals(RampError.VerificationNotHeld, keep(before.updatedAt).error())
        }

    @Test
    fun `a held account can't be reset until its owner is kept`() =
        runTest {
            takenOver()
            val before = account()
            assertEquals(RampError.VerificationHeld, ramp.resetVerification(subject, KycEnvironment.LIVE).error())
            assertEquals(before, account())
            assertFalse(ramp.resetVerification(subject, KycEnvironment.SANDBOX).value(), "the other one is free to go")

            assertEquals(RampError.VerificationHeld, ramp.resetByTwo(subject).error(), "nor by two")
            assertEquals(before, account())

            keep().value()
            assertTrue(ramp.resetByTwo(subject).value())
        }

    // The reset of an account somebody was verified on takes two ADMINs

    private suspend fun check(readAt: Instant = account().updatedAt) =
        ramp.checkVerifiedReset(subject, KycEnvironment.LIVE, readAt)

    @Test
    fun `an account that was ever verified isn't reset by one admin, whatever state it is in`() =
        runTest {
            live()
            ramp.verified(amina, card)
            val key = subject to KycEnvironment.LIVE
            val verified = account()
            val states =
                listOf(
                    VerificationStatus.VERIFIED to null,
                    VerificationStatus.PENDING to null,
                    VerificationStatus.IN_REVIEW to null,
                    VerificationStatus.DECLINED to VerificationReason.DECLINED,
                    VerificationStatus.EXPIRED to VerificationReason.DOCUMENT_EXPIRED,
                )
            for ((status, reason) in states) {
                // An older server leaves no approved session behind; the person key still says somebody was verified.
                val row = verified.copy(status = status, reason = reason, verifiedAt = null, approvedIn = null)
                ramp.verificationRows.rows[key] = row
                assertTrue(row.toOps().resetNeedsApproval, "$status")
                val alone = ramp.resetVerification(subject, KycEnvironment.LIVE).error()
                assertEquals(RampError.VerificationResetNeedsApproval, alone, "$status")
                assertEquals(row, account())
                check().value()
            }
        }

    @Test
    fun `two admins reset the reading they agreed on and no other, and asking again finds nothing left`() =
        runTest {
            live()
            ramp.verified(amina, card)
            val read = account()
            assertEquals(RampError.VerificationChanged, check(read.updatedAt.minusSeconds(1)).error())
            ramp.clock.advance(60)
            ramp.didit.set(read.sessionId!!, KycStatus.DOCUMENT_EXPIRED, card)
            ramp.webhook(read.sessionId, KycEnvironment.LIVE)
            val moved = account()
            val late = ramp.resetVerified(subject, KycEnvironment.LIVE, read.updatedAt)
            assertEquals(RampError.VerificationChanged, late.error())
            assertEquals(moved, account())

            check().value()
            assertTrue(ramp.resetByTwo(subject).value())
            assertFalse(ramp.resetVerified(subject, KycEnvironment.LIVE, moved.updatedAt).value())
            assertEquals(RampError.VerificationChanged, check(moved.updatedAt).error(), "nothing to ask for")
        }

    @Test
    fun `one admin is enough where nobody was verified, and in the sandbox`() =
        runTest {
            live()
            ramp.verified(amina, unnumbered)
            assertFalse(account().toOps().resetNeedsApproval)
            assertEquals(RampError.VerificationApprovalNotNeeded, check().error())
            assertTrue(ramp.resetVerification(subject, KycEnvironment.LIVE).value())
            assertEquals(RampError.VerificationChanged, check(ramp.clock.instant()).error())

            val nobody = Subject.merchant(MerchantId.new())
            val missing = ramp.checkVerifiedReset(nobody, KycEnvironment.LIVE, ramp.clock.instant())
            assertEquals(RampError.MerchantNotFound, missing.error())
            val gone = ramp.resetVerified(nobody, KycEnvironment.LIVE, ramp.clock.instant())
            assertEquals(RampError.MerchantNotFound, gone.error())
        }

    private companion object {
        const val YEAR = 31_536_000L
    }
}
