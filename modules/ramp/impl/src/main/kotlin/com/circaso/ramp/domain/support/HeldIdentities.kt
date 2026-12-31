package com.circaso.ramp.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.RampOutbox
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.EventBus
import com.circaso.shared.Resource
import com.circaso.shared.flatMap
import java.time.Clock
import java.time.Instant

/**
 * Settling an account held as `identity_changed`, once staff know who was approved on it. The provider is read before
 * the row is locked, and never told anything; the row is then written only while it is still the one staff read, so
 * whatever a webhook, the sweep or another admin does at the same time, one of them is late and changes nothing.
 *
 * Neither way out writes the newcomer's keys, or moves the session the owner's face is known from without the
 * provider linking the two: staff can be deceived, and the account must still be the owner's to recover.
 */
class HeldIdentities(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    private val providers: KycProviders,
    private val identities: IdentityKeys,
    private val verifications: Verifications,
    private val transactor: Transactor,
    private val outbox: RampOutbox,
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
            settle(row, readAt) { it.keptForOwner(standing, clock.instant()) }
        }

    /**
     * The new approval was the same person's, their ID number misread once. It is read again and accepted for this
     * account; one that is barred, another account's, without an ID number or taken back since never is.
     */
    suspend fun acceptMisreading(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Verification> =
        held(subject, environment, readAt).flatMap { row ->
            newApproval(row).flatMap { approval ->
                val document = approval.document
                val identityKey = document?.let(identities::of)
                val personKey = document?.let(identities::ofPerson)
                if (identityKey == null || personKey == null) {
                    Resource.error(RampError.VerificationNotAcceptable)
                } else {
                    val linked = verifications.linkedSessions(row, approval.proofs)
                    settle(row, readAt, { mayAccept(row, identityKey, personKey) }) {
                        it.acceptedAsMisread(linked, clock.instant())
                    }
                }
            }
        }

    /** The row staff decided on, if it is still that one. */
    private suspend fun held(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Verification> {
        val row = rows.find(subject, environment)
        return when {
            row == null || !row.isHeldAsSomebodyElse -> Resource.error(RampError.VerificationNotHeld)
            row.updatedAt != readAt -> Resource.error(RampError.VerificationChanged)
            else -> Resource.success(row)
        }
    }

    /** The approval [row] is held for, as the provider gives it now. */
    private suspend fun newApproval(row: Verification): Resource<KycDecision> {
        val sessionId = row.sessionId ?: return Resource.error(RampError.VerificationNotAcceptable)
        val provider = providers.named(row.provider)
        if (provider == null || !identities.isAvailable) return Resource.error(RampError.VerificationUnreadable)
        val decision =
            when (val asked = provider.decision(row.environment, sessionId)) {
                is Resource.Success -> {
                    asked.data
                }

                is Resource.Error -> {
                    val isGone = asked.error is IntegrationError.Rejected
                    return Resource.error(
                        if (isGone) RampError.VerificationNotAcceptable else RampError.VerificationUnreadable,
                    )
                }
            }
        val isTheirs = decision.status == KycStatus.APPROVED && decision.subject == row.subject.reference
        return if (isTheirs) Resource.success(decision) else Resource.error(RampError.VerificationNotAcceptable)
    }

    /** Nobody barred, by the keys the account has or the ones just read, and no other account of that person. */
    private suspend fun mayAccept(
        row: Verification,
        identityKey: String,
        personKey: String,
    ): Boolean {
        val isUserBarred = row.subject.userId?.let { blocks.ofUser(it) } != null
        val isBarred = isUserBarred || blocks.ofIdentity(row.identityKeys + identityKey + personKey) != null
        return !isBarred && !rows.isTaken(row.subject, row.environment, identityKey, personKey)
    }

    /**
     * Writes the settled row and its announcement together, then tells the user. [isAllowed] is asked with the
     * subject's rows locked: `BlockUser` locks them too, so a block is either seen here or finds the settled row.
     */
    private suspend fun settle(
        row: Verification,
        readAt: Instant,
        isAllowed: suspend () -> Boolean = { true },
        change: (Verification) -> Verification,
    ): Resource<Verification> {
        val settled =
            transactor.attempt("kyc.settle-held") {
                rows.lock(row.subject)
                if (!isAllowed()) return@attempt Resource.error(RampError.VerificationNotAcceptable)
                val written = rows.settleHeld(row.subject, row.environment, readAt, change)
                val event = written?.let { verifications.announcement(it) }?.also { outbox.write(it) }
                Resource.success(written to event)
            }
        val (written, event) =
            when (settled) {
                is Resource.Error -> return settled
                is Resource.Success -> settled.data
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
