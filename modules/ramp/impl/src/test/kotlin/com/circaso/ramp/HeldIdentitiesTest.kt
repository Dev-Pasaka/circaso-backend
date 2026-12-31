package com.circaso.ramp

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycMatch
import com.circaso.integrations.api.KycProofs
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
 * Staff settling an account held as `identity_changed` (2027-01-01): the owner keeps it, or the new approval was the
 * same person's after all. Whatever they decide, the account's keys and the session its face is known from are never
 * handed to the newcomer.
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
        assertEquals(VerificationReason.IDENTITY_CHANGED, account().reason)
        ramp.clock.advance(60)
        return owners
    }

    private suspend fun keep(readAt: Instant = account().updatedAt) =
        ramp.keepOwner(subject, KycEnvironment.LIVE, readAt)

    private suspend fun accept(readAt: Instant = account().updatedAt) =
        ramp.acceptMisread(subject, KycEnvironment.LIVE, readAt)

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
            assertTrue(account().isHeldAsSomebodyElse)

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
            assertEquals(RampError.VerificationUnreadable, accept().error())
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
            assertTrue(account(merchant).isHeldAsSomebodyElse)
            val resetting = ResetMerchantVerification(ramp.merchants, ramp.verifications)
            val reset = resetting(ramp.crynce.merchantId, KycEnvironment.LIVE)
            assertEquals(RampError.VerificationHeld, reset.error())

            val kept = ramp.keepOwner(merchant, KycEnvironment.LIVE, account(merchant).updatedAt).value()
            assertEquals(VerificationReason.DOCUMENT_EXPIRED, kept.reason)
            assertEquals(owners.identityKeys to owners.sessionId, kept.identityKeys to kept.sessionId)

            val nobody = Subject.merchant(MerchantId.new())
            val missing = ramp.keepOwner(nobody, KycEnvironment.LIVE, kept.updatedAt)
            assertEquals(RampError.MerchantNotFound, missing.error())
        }

    // Rows that aren't theirs to settle

    @Test
    fun `any row that isn't held as somebody else's is refused, by both`() =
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
                    VerificationStatus.IN_REVIEW to VerificationReason.IDENTITY_UNCONFIRMED,
                    VerificationStatus.DECLINED to VerificationReason.BLOCKED,
                    VerificationStatus.DECLINED to VerificationReason.IDENTITY_IN_USE,
                    VerificationStatus.EXPIRED to VerificationReason.DOCUMENT_EXPIRED,
                )
            for ((status, reason) in others) {
                val row = verified.copy(status = status, reason = reason)
                ramp.verificationRows.rows[key] = row
                assertEquals(RampError.VerificationNotHeld, keep().error(), "$status $reason")
                assertEquals(RampError.VerificationNotHeld, accept().error(), "$status $reason")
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
            assertEquals(RampError.VerificationChanged, accept(stale).error())
            assertEquals(before, account())

            keep().value()
            assertEquals(RampError.VerificationNotHeld, keep(before.updatedAt).error())
            assertEquals(RampError.VerificationNotHeld, accept(before.updatedAt).error())
        }

    @Test
    fun `a held account can't be reset until its owner is kept`() =
        runTest {
            takenOver()
            val before = account()
            assertEquals(RampError.VerificationHeld, ramp.resetVerification(subject, KycEnvironment.LIVE).error())
            assertEquals(before, account())
            assertFalse(ramp.resetVerification(subject, KycEnvironment.SANDBOX).value(), "the other one is free to go")

            keep().value()
            assertTrue(ramp.resetVerification(subject, KycEnvironment.LIVE).value())
        }

    // The same person, misread

    private val misread = KycDocument("KEN", "Identity Card", "200000017", "10000009")

    private fun linkedTo(vararg sessions: String?) =
        KycProofs(true, true, true, false, true, emptyList(), sessions.map { KycMatch("user:$amina", it, false) })

    @Test
    fun `a misread number is accepted for the account, which keeps its keys and its reference session`() =
        runTest {
            val owners = takenOver(misread)
            val theirs = account().sessionId

            val accepted = accept().value()

            assertEquals(VerificationStatus.VERIFIED to null, accepted.status to accepted.reason)
            assertEquals(theirs, accepted.sessionId)
            assertEquals(ramp.clock.instant(), accepted.verifiedAt, "recent, so a recovery asks for two ADMINs")
            assertEquals(owners.identityKeys, accepted.identityKeys, "never the newcomer's")
            assertEquals(owners.sessionId, accepted.approvedSessionId)
            assertEquals(owners.verifiedAt, accepted.approvedSessionAt)
            assertEquals(
                KycState.VERIFIED,
                ramp.frames.kyc
                    .last()
                    .third.state,
            )
            assertEquals(ramp.bus.published.last(), ramp.outbox.written.last())

            swept()
            ramp.webhook(theirs!!, KycEnvironment.LIVE)
            assertEquals(VerificationStatus.VERIFIED, account().status)
        }

    @Test
    fun `an accepted approval becomes the reference only when the provider links its face to the owner's`() =
        runTest {
            val owners = takenOver(misread)
            val theirs = account().sessionId!!
            ramp.didit.set(theirs, KycStatus.APPROVED, misread, proofs = linkedTo(null, "another"))
            assertEquals(owners.sessionId, accept().value().approvedSessionId)

            ramp.didit.set(theirs, KycStatus.DOCUMENT_EXPIRED)
            ramp.webhook(theirs, KycEnvironment.LIVE)
            ramp.verified(amina, misread)
            val again = account().sessionId!!
            ramp.didit.set(again, KycStatus.APPROVED, misread, proofs = linkedTo(owners.sessionId))
            assertEquals(again, accept().value().approvedSessionId)
        }

    @Test
    fun `an unknown reference stays unknown however the faces are linked`() =
        runTest {
            takenOver(misread)
            val key = subject to KycEnvironment.LIVE
            ramp.verificationRows.rows[key] = account().copy(approvedIn = Verification.UNKNOWN_SESSION)
            ramp.didit.set(account().sessionId!!, KycStatus.APPROVED, misread, proofs = linkedTo("another"))
            assertNull(accept().value().approvedSessionId)
        }

    @Test
    fun `an approval that is barred, somebody else's, unnumbered or taken back is never accepted`() =
        runTest {
            takenOver()
            val theirs = account().sessionId!!
            val before = account()

            suspend fun refused(why: String) {
                assertEquals(RampError.VerificationNotAcceptable, accept().error(), why)
                assertEquals(before, account(), why)
            }

            val other = ramp.user("+254700000032")
            ramp.verified(other, stranger)
            refused("another account is that person's")

            ramp.blockUser(other, BlockReason.OPS, "why", "staff-1")
            ramp.verificationRows.rows.remove(Subject.user(other) to KycEnvironment.LIVE)
            refused("that person is barred")
            ramp.unblockUser(other)

            ramp.blockUser(amina, BlockReason.OPS, "why", "staff-1")
            refused("the account is barred")
            ramp.unblockUser(amina)

            ramp.didit.approve(theirs, KycDocument("KEN", "Identity Card", "200000066"))
            refused("no ID number")
            ramp.didit.approve(theirs, null)
            refused("no document")
            ramp.didit.set(theirs, KycStatus.APPROVED, stranger, subject = "user:$other")
            refused("about another account")
            ramp.didit.decline(theirs)
            refused("taken back")
            ramp.didit.forget(theirs)
            refused("gone")
            ramp.didit.failure = IntegrationError.Unavailable("fake")
            assertEquals(RampError.VerificationUnreadable, accept().error())
            assertIs<Resource.Error>(accept())
        }

    private companion object {
        const val YEAR = 31_536_000L
    }
}
