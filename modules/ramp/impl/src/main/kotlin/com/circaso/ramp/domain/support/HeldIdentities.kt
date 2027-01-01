package com.circaso.ramp.domain.support

import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.ports.RampOutbox
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.EventBus
import com.circaso.shared.Resource
import com.circaso.shared.flatMap
import com.circaso.shared.map
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Instant

/**
 * Settling an account held from its owner ([Verification.isHeldFromOwner]), once staff know who was approved on it.
 * The provider is read before the row is locked, and never told anything; the row is then written only while it is
 * still the one staff read, so whatever a webhook, the sweep or another admin does at the same time, one of them is
 * late and changes nothing.
 *
 * The newcomer's keys are never written, and the session the owner's face is known from never moves: staff can be
 * deceived, and the account must still be the owner's to recover.
 */
class HeldIdentities(
    private val rows: VerificationRepository,
    providers: KycProviders,
    identities: IdentityKeys,
    private val verifications: Verifications,
    private val transactor: Transactor,
    private val outbox: RampOutbox,
    private val alerts: RampAlerts,
    private val bus: EventBus,
    private val clock: Clock,
) {
    private val documents = ApprovedDocuments(providers, identities)

    /** The new approval was somebody else's: it is dropped, and the account is its owner's as it was. */
    suspend fun keepOwner(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Verification> =
        held(subject, environment, readAt).flatMap { row ->
            val standing = documents.standing(row) ?: return Resource.error(RampError.VerificationUnreadable)
            settle(row, readAt) { it.keptForOwner(standing, clock.instant()) }.map { askedAgain(it) }
        }

    /**
     * An approval taken back between the read and the commit rang on a session the row didn't name yet, so nobody
     * heard it. Read once more now that the row names it; from here on the webhook finds it. The decision stands
     * whatever happens here: a read that fails is an alert, not an error.
     */
    private suspend fun askedAgain(kept: Verification): Verification {
        if (kept.status != VerificationStatus.VERIFIED) return kept
        try {
            val refreshed = verifications.refresh(kept)
            if (refreshed.asked == Verifications.Asked.ANSWERED) return refreshed.verification
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Reported below.
        }
        alerts.stuck("kyc.keep_owner", "second_read_failed")
        return kept
    }

    /** The row staff decided on, if it is still that one. */
    private suspend fun held(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Verification> {
        val row = rows.find(subject, environment)
        return when {
            row == null || !row.isHeldFromOwner -> Resource.error(RampError.VerificationNotHeld)
            row.updatedAt != readAt -> Resource.error(RampError.VerificationChanged)
            else -> Resource.success(row)
        }
    }

    /** Writes the settled row and its announcement together, then tells the user. */
    private suspend fun settle(
        row: Verification,
        readAt: Instant,
        change: (Verification) -> Verification,
    ): Resource<Verification> {
        val (written, event) =
            transactor.run("kyc.settle-held") {
                val written = rows.settleHeld(row.subject, row.environment, readAt, change)
                written to written?.let { verifications.announcement(it) }?.also { outbox.write(it) }
            }
        if (written == null) return late(row, readAt)
        event?.let { bus.publish(it) }
        verifications.tell(written)
        return Resource.success(written)
    }

    /** Somebody moved the row after it was read here: says how it stands now. */
    private suspend fun late(row: Verification, readAt: Instant): Resource<Verification> =
        when (val now = held(row.subject, row.environment, readAt)) {
            is Resource.Error -> now
            is Resource.Success -> Resource.error(RampError.VerificationChanged)
        }
}
