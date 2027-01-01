package com.circaso.ramp.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycDeclineReason
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProofs
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycSession
import com.circaso.integrations.api.KycSessionRequest
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.api.UserVerificationChanged
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.IdentityClaimLost
import com.circaso.ramp.domain.models.KycLink
import com.circaso.ramp.domain.models.KycState
import com.circaso.ramp.domain.models.KycView
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationChange
import com.circaso.ramp.domain.models.VerificationReason
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.models.VerifiedOutcome
import com.circaso.ramp.domain.ports.FrameSender
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.KycGate
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.ports.RampOutbox
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.EventBus
import com.circaso.shared.EventEnvelope
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import com.circaso.shared.envelope
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Identity verification for the ramp (decision 2026-11-22): who passed KYC, starting and resuming a check, and
 * applying what the provider decided.
 *
 * **A verification belongs to a provider environment, not a network.** A sandbox approval is simulated and must never
 * count where real people are verified; each network's settings name the environment it trusts, and a subject is
 * verified on a network when their row in that environment says so.
 *
 * **Only the provider's own answer moves a verification.** A webhook, the sweep and the app's status read all end in
 * [refresh], which asks the provider for the session's decision and applies it through the repository's guards, so
 * the same outcome is never applied twice and an old session's late news never touches a newer one.
 *
 * **Submitted is the provider's word too.** A check the person finished and the provider hasn't decided is still
 * `PENDING`, with [Verification.isSubmitted]: no link is handed out and none is started, so nobody is sent back into
 * a capture they completed. It is learnt, and unlearnt, only in [refresh].
 *
 * **Identity.** On a live approval the document's country, type and number are turned into the identity key and
 * dropped, and so are its country and the person's national ID number into the person key, which is the same on every
 * document they hold. Without an ID number the person is held for staff. A key that is barred refuses the account and
 * bars it too; a key that already verified another account of
 * the same kind refuses this one (`identity_in_use`). In the sandbox no key is kept at all: its checks read the same
 * sample document for everybody, so a key there would make every tester the same person.
 *
 * **An account keeps the person it was verified as.** Verifying again (an expired document) replaces the keys only
 * when it is the same person; otherwise the account is held for staff (`identity_changed`) with the keys it had, so
 * whoever holds an unlocked phone can't make somebody's account their own. An account from before the person key is
 * given it from its old approval as the new check starts ([keepPerson]), so its owner may change document too.
 *
 * **Five checks, and then support** (2027-01-01). Every live check the provider decided counts once, approved or
 * declined; the account's [Verification.MAX_FINISHED_CHECKS]th is its last, until staff reset the verification. A
 * check nobody finished doesn't count, and an account somebody was verified on has no such end: only the daily cap.
 *
 * **The verified badge** (2026-11-24). Every move of a user's **live** row writes `ramp.UserVerificationChanged`
 * ([announcement]), which identity keeps as the account's verification and users shows as the badge. A move's event
 * is written in the move's own transaction; an approval's right after it commits, since the identity claim's unique
 * violation can't share a transaction. `ramp.announce-verifications` says it again for recent rows, which covers that
 * gap and backfilled the approvals made before the event.
 */
class Verifications(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    private val providers: KycProviders,
    private val identities: IdentityKeys,
    private val settings: SettingsBook,
    private val transactor: Transactor,
    private val frames: FrameSender,
    private val alerts: RampAlerts,
    private val outbox: RampOutbox,
    private val bus: EventBus,
    private val clock: Clock,
) : KycGate {
    private val documents = ApprovedDocuments(providers, identities)

    /** How asking the provider about a session went. */
    enum class Asked {
        /** The provider answered, and what it said was applied. */
        ANSWERED,

        /** The provider couldn't be reached: nothing changed, and asking again later may work. */
        DOWN,

        /** Nobody can be asked any more: the provider isn't offered here, or its environment has no keys. */
        GONE,
    }

    data class Refreshed(val verification: Verification, val asked: Asked)

    override suspend fun isVerified(subject: Subject, environment: KycEnvironment): Boolean =
        rows.find(subject, environment)?.status == VerificationStatus.VERIFIED

    override suspend fun isBlocked(userId: UserId, environment: KycEnvironment): Boolean =
        blocks.isBlocked(userId, rows.find(Subject.user(userId), environment)?.identityKeys.orEmpty())

    /** The subject's verification as [current] network's settings see it. */
    suspend fun view(subject: Subject, current: RampSettings): KycView =
        view(rows.find(subject, current.kycEnvironment), current)

    /**
     * What the app is told about [row] (null: never started) under [current]. [withLink] hands out the open check's
     * link, which only the calls that start or resume a check do.
     */
    fun view(
        row: Verification?,
        current: RampSettings,
        withLink: Boolean = false,
    ): KycView {
        val now = clock.instant()
        val capped = row != null && row.attemptsOn(Periods.merchantDay(now)) >= current.kycAttemptsPerDay
        val needsNewSession =
            when (row?.status) {
                null -> true

                // Finished and waiting for the provider: nothing to continue and nothing new to start.
                VerificationStatus.PENDING -> !row.isSubmitted && !row.hasLiveLink(now)

                VerificationStatus.DECLINED, VerificationStatus.EXPIRED -> row.reason?.canRetry != false

                VerificationStatus.IN_REVIEW, VerificationStatus.VERIFIED -> false
            }
        val canContinue = row?.hasLiveLink(now) == true
        val isUsedUp = needsNewSession && row?.hasUsedItsChecks == true
        return KycView(
            state = row?.status?.let { KycState.valueOf(it.name) } ?: KycState.NONE,
            required = current.enforcesKyc,
            canStart = canContinue || (needsNewSession && !capped && !isUsedUp),
            reason = if (isUsedUp) VerificationReason.CHECKS_USED_UP else row?.reason,
            retryAt = if (needsNewSession && capped && !isUsedUp) Periods.nextMerchantDay(now) else null,
            link =
                row
                    ?.takeIf { withLink && canContinue }
                    ?.let { KycLink(it.sessionToken, it.sessionUrl, it.sessionExpiresAt) },
            submitted = row?.awaitsDecision == true,
        )
    }

    /**
     * Starts a check for [subject], or hands back the one still open: a tap never makes a second session while the
     * first one's link works. A declined or expired check may be started again, up to the settings' cap a day; one
     * that can't be retried (an identity in use, a barred identity, every check used up) answers its state with no
     * link, and so does one
     * the person has finished that the provider hasn't decided: the capture is never reopened under a check that is
     * only waiting for its answer. [callbackUrl] is where the provider's hosted page returns to (the merchant portal);
     * the app passes none.
     */
    suspend fun start(
        subject: Subject,
        current: RampSettings,
        callbackUrl: String? = null,
    ): Resource<KycView> {
        val now = clock.instant()
        val environment = current.kycEnvironment
        val row = freshIfSubmitted(rows.find(subject, environment))
        val before = view(row, current, withLink = true)
        if (before.link != null || before.submitted) return Resource.success(before)
        val startsAgain = row == null || row.status == VerificationStatus.PENDING || row.status.isRetryable
        if (!startsAgain || before.reason?.canRetry == false) return Resource.success(before)
        if (!before.canStart) return Resource.error(RampError.KycAttemptsExceeded(secondsUntil(before.retryAt, now)))

        if (row != null && !keepPerson(row)) return Resource.error(RampError.KycUnavailable)
        val session =
            when (val opened = open(subject, current, callbackUrl)) {
                is Resource.Error -> return opened
                is Resource.Success -> opened.data
            }
        val started = started(row, subject, current, session, now)
        rows.save(started)
        // A provider that needs nothing from the person (the local stand-in) has decided already: read it now.
        val needsThePerson = session.token != null || session.url != null
        val after = if (needsThePerson) started else refresh(started).verification
        return Resource.success(view(after, current, withLink = true))
    }

    /**
     * Asks the provider what it decided about [row]'s session and applies it. Nothing changes when the provider
     * can't be asked, or when its answer is about somebody else.
     */
    suspend fun refresh(row: Verification): Refreshed {
        val now = clock.instant()
        val sessionId = row.sessionId ?: return Refreshed(row, Asked.GONE)
        val provider = providers.named(row.provider)
        if (provider == null || !provider.isAvailable(row.environment)) {
            rows.touch(row.subject, row.environment, now)
            return Refreshed(row, Asked.GONE)
        }
        val decision =
            when (val asked = provider.decision(row.environment, sessionId)) {
                is Resource.Success -> asked.data
                is Resource.Error -> return unanswered(row, asked.error is IntegrationError.Rejected, now)
            }
        if (decision.subject != null && decision.subject != row.subject.reference) {
            // The provider's session is about another reference than the one we started it for: never applied.
            alerts.stuck("kyc.decision", "subject_mismatch")
            rows.touch(row.subject, row.environment, now)
            return Refreshed(row, Asked.ANSWERED)
        }
        return Refreshed(apply(row, sessionId, decision, now), Asked.ANSWERED)
    }

    /**
     * Applies [decision], just read for [row]'s live approval, when it takes that approval back: declined, in review,
     * to be redone, or its document expired. Null, and nothing touched, for any other word: a finished session that
     * reads as unfinished is the provider's mistake, and must not cost anybody their verification.
     */
    suspend fun takeBack(row: Verification, decision: KycDecision): Verification? {
        val sessionId = row.sessionId ?: return null
        if (decision.status !in TAKES_BACK || decision.subject != row.subject.reference) return null
        return apply(row, sessionId, decision, clock.instant())
    }

    /** [refresh], when the row is unfinished and the provider wasn't asked in the last [notWithin]. */
    suspend fun refreshIfDue(row: Verification?, notWithin: Duration = STATUS_RECHECK): Verification? {
        if (row == null || !row.status.isOpen) return row
        if (row.checkedAt.plus(notWithin).isAfter(clock.instant())) return row
        return refresh(row).verification
    }

    /**
     * Before a tap is answered "wait": a submitted check is read again (as the status read does), since the provider
     * may have decided, or asked for a step again, since the row was written.
     */
    private suspend fun freshIfSubmitted(row: Verification?): Verification? =
        if (row?.status == VerificationStatus.PENDING && row.isSubmitted) refreshIfDue(row) else row

    /**
     * Removes the subject's verification in [environment], freeing its keys; whether there was one. A user's live
     * one going away takes their verified badge with it (`ramp.UserVerificationChanged`). Refused, under the row's
     * lock, while it is held from its owner, and where somebody was verified before: without its keys and its
     * approved session the account would be whoever verifies next. The second takes two ADMINs ([resetVerified]).
     */
    suspend fun reset(subject: Subject, environment: KycEnvironment): Resource<Boolean> =
        remove(subject, environment) { row ->
            when {
                row.isHeldFromOwner -> RampError.VerificationHeld
                row.isResetByTwo -> RampError.VerificationResetNeedsApproval
                else -> null
            }
        }

    /**
     * [reset] once two ADMINs agreed on the row they read at [readAt]: refused when it moved since, and never done to
     * a held one. With no row there is nothing left to do, so asking twice is safe.
     */
    suspend fun resetVerified(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Boolean> = remove(subject, environment) { movedOrHeld(it, readAt) }

    /** Whether [resetVerified] would do something now: why not, or null. */
    suspend fun objectionToReset(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): RampError? {
        val row = rows.find(subject, environment) ?: return RampError.VerificationChanged
        return movedOrHeld(row, readAt) ?: RampError.VerificationApprovalNotNeeded.takeUnless { row.isResetByTwo }
    }

    private fun movedOrHeld(row: Verification, readAt: Instant): RampError? =
        when {
            row.isHeldFromOwner -> RampError.VerificationHeld
            row.updatedAt != readAt -> RampError.VerificationChanged
            else -> null
        }

    /** Deletes the row unless [objection], asked under its lock, has one. */
    private suspend fun remove(
        subject: Subject,
        environment: KycEnvironment,
        objection: (Verification) -> RampError?,
    ): Resource<Boolean> {
        val now = clock.instant()
        val outcome =
            transactor.attempt("kyc.reset") {
                val row = rows.lock(subject).firstOrNull { it.environment == environment }
                row?.let(objection)?.let { return@attempt Resource.error(it) }
                val removed = rows.delete(subject, environment)
                Resource.success(removed to removed?.let { removal(it, now) }?.also { outbox.write(it) })
            }
        val (removed, event) =
            when (outcome) {
                is Resource.Error -> return outcome
                is Resource.Success -> outcome.data
            }
        event?.let { bus.publish(it) }
        return Resource.success(removed != null)
    }

    /** Ends a check nobody finished in time, so its subject can start another. Tells the user when it moved. */
    suspend fun expire(row: Verification): Verification {
        val sessionId = row.sessionId ?: return row
        val expired = VerificationChange(VerificationStatus.EXPIRED, VerificationReason.SESSION_EXPIRED)
        return moved(row, sessionId, expired, clock.instant())
    }

    /**
     * Learns who [row]'s account was verified as while its approved session is still the row's: the new session
     * replaces it, and an older approval may not be readable for ever. It is the only way to tell the same person's
     * other document from a stranger's. False while the provider can't be asked: starting now would lose it, so the
     * person tries again in a moment. When the provider answers and no longer shows the document nothing changes
     * here, and another document than the one kept goes to staff.
     */
    private suspend fun keepPerson(row: Verification): Boolean {
        val isOlder = row.identityKey != null && row.personKey == null && row.keyedSessionId != null
        if (row.environment != KycEnvironment.LIVE || !isOlder) return true
        val document =
            when (val read = documents.of(row)) {
                ApprovedDocuments.Read.Down -> return false
                ApprovedDocuments.Read.Gone -> return true
                is ApprovedDocuments.Read.Found -> read.document
            }
        val personKey = identities.ofPerson(document) ?: return true
        try {
            rows.claimPerson(row, personKey)
        } catch (_: IdentityClaimLost) {
            // Another account of the same person claimed it first: the approval will find it in use.
        }
        return true
    }

    private suspend fun open(
        subject: Subject,
        current: RampSettings,
        callbackUrl: String?,
    ): Resource<KycSession> {
        val environment = current.kycEnvironment
        val workflow = if (subject.kind == SubjectKind.USER) current.kycWorkflowUser else current.kycWorkflowMerchant
        val provider = providers.named(current.kycProvider)
        // Live approvals need the identity key, so a server that can't compute one doesn't start a live check.
        val canKeyIdentities = environment != KycEnvironment.LIVE || identities.isAvailable
        if (provider == null || workflow.isBlank() || !provider.isAvailable(environment) || !canKeyIdentities) {
            return Resource.error(RampError.KycNotConfigured)
        }
        val request = KycSessionRequest(environment, subject.reference, workflow, callbackUrl, current.kycPendingFor)
        return when (val opened = provider.startSession(request)) {
            is Resource.Success -> {
                opened
            }

            is Resource.Error -> {
                val notConfigured = opened.error is IntegrationError.NotConfigured
                if (opened.error is IntegrationError.Rejected) alerts.stuck("kyc.start", "refused_by_provider")
                Resource.error(
                    if (notConfigured) RampError.KycNotConfigured else RampError.KycUnavailable,
                    opened.cause,
                )
            }
        }
    }

    /** The row once [session] has been started: pending, with the link, and one more attempt counted today. */
    private fun started(
        row: Verification?,
        subject: Subject,
        current: RampSettings,
        session: KycSession,
        now: Instant,
    ): Verification {
        val today = Periods.merchantDay(now)
        // The provider keeps one unfinished session per subject: getting the same one back is not another attempt.
        val isNew = row?.sessionId != session.sessionId
        val count = if (isNew) 1 else 0
        return Verification(
            subject = subject,
            environment = current.kycEnvironment,
            status = VerificationStatus.PENDING,
            reason = null,
            provider = current.kycProvider,
            sessionId = session.sessionId,
            sessionToken = session.token,
            sessionUrl = session.url,
            sessionExpiresAt = session.expiresAt ?: now.plus(current.kycPendingFor),
            identityKey = row?.identityKey,
            personKey = row?.personKey,
            approvedIn = row?.approvedIn,
            attempts = (row?.attempts ?: 0) + count,
            attemptDay = today,
            attemptsOnDay = (row?.attemptsOn(today) ?: 0) + count,
            startedAt = if (isNew) now else row?.startedAt ?: now,
            checkedAt = now,
            verifiedAt = null,
            createdAt = row?.createdAt ?: now,
            updatedAt = now,
        )
    }

    /**
     * The provider didn't answer with a decision. [refused] is its "no such session": an unfinished check whose
     * session is gone can never finish, so it ends as expired and the person may start again.
     */
    private suspend fun unanswered(
        row: Verification,
        refused: Boolean,
        now: Instant,
    ): Refreshed {
        if (refused && row.status.isOpen) return Refreshed(expire(row), Asked.ANSWERED)
        rows.touch(row.subject, row.environment, now)
        return Refreshed(row, if (refused) Asked.ANSWERED else Asked.DOWN)
    }

    private suspend fun apply(
        row: Verification,
        sessionId: String,
        decision: KycDecision,
        now: Instant,
    ): Verification {
        // Before the move: should it fail, the next read finds the check counted already and only moves the row.
        val isDecided = decision.status == KycStatus.APPROVED || decision.status == KycStatus.DECLINED
        if (isDecided) rows.countFinished(row.subject, row.environment, sessionId)
        val change =
            when (decision.status) {
                KycStatus.APPROVED -> {
                    return approve(row, sessionId, decision, now)
                }

                KycStatus.PENDING -> {
                    pendingAgain(row, isSubmitted(row, decision))
                }

                KycStatus.RESUBMIT -> {
                    // Once the steps asked for again are done, nothing is asked of the person any more.
                    val isSubmitted = isSubmitted(row, decision)
                    pending(VerificationReason.RESUBMISSION_REQUESTED.takeUnless { isSubmitted }, isSubmitted)
                }

                KycStatus.IN_REVIEW -> {
                    VerificationChange(VerificationStatus.IN_REVIEW)
                }

                KycStatus.DECLINED -> {
                    declined(reasonOf(decision.declineReason))
                }

                KycStatus.EXPIRED -> {
                    VerificationChange(VerificationStatus.EXPIRED, VerificationReason.SESSION_EXPIRED)
                }

                KycStatus.DOCUMENT_EXPIRED -> {
                    VerificationChange(VerificationStatus.EXPIRED, VerificationReason.DOCUMENT_EXPIRED)
                }
            }
        if (change == null) {
            rows.touch(row.subject, row.environment, now)
            return row
        }
        return moved(row, sessionId, change, now)
    }

    /**
     * Whether the person has finished an unfinished session's steps, as the provider says now; when it didn't say
     * (it couldn't be asked), what the row already knew, so one missed answer never sends anyone back to the capture.
     */
    private fun isSubmitted(row: Verification, decision: KycDecision): Boolean =
        decision.isSubmitted ?: (row.status == VerificationStatus.PENDING && row.isSubmitted)

    /**
     * The provider hasn't decided: the person is (still, or again) going through the check, or ([isSubmitted]) has
     * finished it and waits for the answer. A pending check stays as it is until that flips, and one we ended for
     * running out of time stays ended: the provider ends it too a moment later.
     */
    private fun pendingAgain(row: Verification, isSubmitted: Boolean): VerificationChange? {
        val endedForTime =
            row.status == VerificationStatus.EXPIRED && row.reason == VerificationReason.SESSION_EXPIRED
        val isThere = row.status == VerificationStatus.PENDING && row.isSubmitted == isSubmitted
        return if (isThere || endedForTime) null else pending(null, isSubmitted)
    }

    private suspend fun approve(
        row: Verification,
        sessionId: String,
        decision: KycDecision,
        now: Instant,
    ): Verification {
        if (row.status == VerificationStatus.VERIFIED) {
            rows.touch(row.subject, row.environment, now)
            return row
        }
        if (row.environment != KycEnvironment.LIVE) return verifiedWithoutKeys(row, sessionId, now)
        val document =
            decision.document ?: return moved(row, sessionId, declined(VerificationReason.DOCUMENT_UNREADABLE), now)
        val identityKey =
            identities.of(document) ?: return row.also { alerts.stuck("kyc.identity_key", "no_master_key") }
        val personKey = identities.ofPerson(document)
        val settled =
            try {
                transactor.run("kyc.approve") {
                    // The person's rows are the lock: `BlockUser` takes them too, so a block and an approval never
                    // miss each other.
                    rows.lock(row.subject)
                    settle(row, sessionId, identityKey, personKey, linkedSessions(row, decision.proofs), now)
                }
            } catch (_: IdentityClaimLost) {
                Settled.InUse
            }
        return when (settled) {
            is Settled.Moved -> {
                val isVerified = settled.row.status == VerificationStatus.VERIFIED
                if (isVerified) announceAfter(settled.row) else settled.event?.let { bus.publish(it) }
                when (settled.row.reason) {
                    VerificationReason.IDENTITY_UNCONFIRMED -> alerts.stuck("kyc.identity", "no_id_number")
                    VerificationReason.IDENTITY_CHANGED -> alerts.stuck("kyc.identity", "identity_changed")
                    else -> Unit
                }
                settled.row.also { tell(it) }
            }

            Settled.Unchanged -> {
                rows.touch(row.subject, row.environment, now)
                current(row)
            }

            Settled.InUse -> {
                moved(row, sessionId, declined(VerificationReason.IDENTITY_IN_USE), now)
            }
        }
    }

    /**
     * The subject's own checks the provider ties this one's face to, when the face itself was proven: only a match
     * that names its session, and is said not to be blocklisted, counts. One that is there counts however full the
     * list; one the list left out is no link.
     */
    private fun linkedSessions(row: Verification, proofs: KycProofs?): Set<String> {
        val isFaceProven = proofs != null && proofs.isLivenessApproved && proofs.isFaceMatchApproved
        if (!isFaceProven) return emptySet()
        return proofs.faceMatches
            .filter { it.subject == row.subject.reference && it.isBlocklisted == false }
            .mapNotNull { it.sessionId?.ifBlank { null } }
            .toSet()
    }

    /** How a live approval ended. [Moved.event] was written with the move; a verified row's is written after it. */
    private sealed interface Settled {
        class Moved(val row: Verification, val event: EventEnvelope?) : Settled

        data object Unchanged : Settled

        data object InUse : Settled
    }

    /**
     * A live approval, inside its transaction. A barred identity is refused. Without a [personKey] nothing says who
     * the person is across documents, so a barred one couldn't be told from anybody else: they wait for staff, their
     * document's key kept so that barring them bars it. Somebody barred while their check was open is verified as
     * they would have been, and every key they turn out to have is barred with them. An account that holds another
     * person's keys keeps them and waits for staff.
     */
    private suspend fun settle(
        row: Verification,
        sessionId: String,
        identityKey: String,
        personKey: String?,
        linkedSessions: Set<String>,
        now: Instant,
    ): Settled {
        val keys = listOfNotNull(identityKey, personKey)
        blocks.ofIdentity(keys)?.let { return refuse(row, sessionId, it, keys, personKey, now) }
        val outcome =
            if (personKey == null) {
                rows.hold(row.subject, row.environment, sessionId, identityKey, now)
            } else {
                rows.verify(row.subject, row.environment, sessionId, identityKey, personKey, now, linkedSessions)
            }
        if (outcome != VerifiedOutcome.IdentityInUse) {
            row.subject.userId
                ?.let { blocks.ofUser(it) }
                ?.let { bar(keys, personKey, it, now) }
        }
        return when (outcome) {
            VerifiedOutcome.AlreadyThere -> {
                Settled.Unchanged
            }

            VerifiedOutcome.IdentityChanged -> {
                review(row, sessionId, now)
            }

            VerifiedOutcome.IdentityInUse -> {
                Settled.InUse
            }

            is VerifiedOutcome.Moved -> {
                val isHeld = outcome.verification.status != VerificationStatus.VERIFIED
                val event = if (isHeld) announcement(outcome.verification)?.also { outbox.write(it) } else null
                Settled.Moved(outcome.verification, event)
            }
        }
    }

    /** Holds the account for staff with the keys it had: the approval was somebody else's, or can't be told apart. */
    private suspend fun review(
        row: Verification,
        sessionId: String,
        now: Instant,
    ): Settled {
        val changed = VerificationChange(VerificationStatus.IN_REVIEW, VerificationReason.IDENTITY_CHANGED)
        val moved = rows.move(row.subject, row.environment, sessionId, changed, now) ?: return Settled.Unchanged
        return Settled.Moved(moved, announcement(moved)?.also { outbox.write(it) })
    }

    /**
     * A barred identity came back on another account: that account is refused, and a user is barred too. Whichever of
     * their [keys] wasn't barred yet is now, under the same [block], so lifting that one lifts them all.
     */
    private suspend fun refuse(
        row: Verification,
        sessionId: String,
        block: Block,
        keys: List<String>,
        personKey: String?,
        now: Instant,
    ): Settled {
        val refused = declined(VerificationReason.BLOCKED)
        val moved = rows.move(row.subject, row.environment, sessionId, refused, now) ?: return Settled.Unchanged
        row.subject.userId?.let {
            blocks.add(Block(Uuid7.generate(), it, null, BlockReason.IDENTITY, "", null, SYSTEM, now))
        }
        bar(keys, personKey, block, now)
        return Settled.Moved(moved, announcement(moved)?.also { outbox.write(it) })
    }

    /** The [keys] of one approval, with the person they all belong to where it named one. */
    private suspend fun bar(
        keys: List<String>,
        personKey: String?,
        block: Block,
        now: Instant,
    ) {
        keys.forEach { blocks.add(block.onKey(it, now, personKey)) }
    }

    /** An approval where no identity is kept (the sandbox). */
    private suspend fun verifiedWithoutKeys(
        row: Verification,
        sessionId: String,
        now: Instant,
    ): Verification =
        when (val outcome = rows.verify(row.subject, row.environment, sessionId, null, null, now)) {
            is VerifiedOutcome.Moved -> outcome.verification.also { announceAfter(it) }.also { tell(it) }
            else -> current(row)
        }

    private suspend fun moved(
        row: Verification,
        sessionId: String,
        change: VerificationChange,
        now: Instant,
    ): Verification {
        val (moved, event) =
            transactor.run("kyc.move") {
                rows.move(row.subject, row.environment, sessionId, change, now)?.let { moved ->
                    moved to announcement(moved)?.also { outbox.write(it) }
                }
            } ?: return current(row)
        event?.let { bus.publish(it) }
        tell(moved)
        return moved
    }

    private suspend fun current(row: Verification): Verification = rows.find(row.subject, row.environment) ?: row

    /**
     * Tells a user their verification moved: one frame for each network that verifies in the row's environment, with
     * the state as that network's settings see it. Merchants get no frames: the portal reads RM2.
     */
    suspend fun tell(row: Verification) {
        val userId = row.subject.userId ?: return
        Network.entries.forEach { network ->
            val current = settings.of(network)
            if (current.kycEnvironment == row.environment) frames.kycUpdated(userId, network, view(row, current))
        }
    }

    /**
     * `ramp.UserVerificationChanged` for [row] when it is a user's live verification; null otherwise (a merchant, the
     * sandbox). Building the envelope is pure, so it may happen inside a transaction.
     */
    fun announcement(row: Verification): EventEnvelope? =
        announce(row, row.status == VerificationStatus.VERIFIED, row.updatedAt)

    /** The announcement that [row] is gone (staff reset it at [at]): not verified any more. */
    private fun removal(row: Verification, at: Instant): EventEnvelope? =
        announce(row, verified = false, changedAt = at)

    private fun announce(
        row: Verification,
        verified: Boolean,
        changedAt: Instant,
    ): EventEnvelope? {
        val userId = row.subject.userId ?: return null
        if (row.environment != KycEnvironment.LIVE) return null
        return bus.envelope(
            UserVerificationChanged(
                userId = userId,
                verified = verified,
                verifiedAt = row.verifiedAt.takeIf { verified },
                changedAt = changedAt,
            ),
        )
    }

    /** Writes and publishes [row]'s announcement after the change that caused it committed (the approval's case). */
    private suspend fun announceAfter(row: Verification) {
        val event = announcement(row) ?: return
        outbox.write(event)
        bus.publish(event)
    }

    private fun pending(reason: VerificationReason?, isSubmitted: Boolean = false) =
        VerificationChange(VerificationStatus.PENDING, reason, isSubmitted)

    private fun declined(reason: VerificationReason) = VerificationChange(VerificationStatus.DECLINED, reason)

    /** Our code for the provider's reason. A screening hit is never named to the person. */
    private fun reasonOf(reason: KycDeclineReason?): VerificationReason =
        when (reason) {
            KycDeclineReason.DOCUMENT -> VerificationReason.DOCUMENT
            KycDeclineReason.DOCUMENT_EXPIRED -> VerificationReason.DOCUMENT_EXPIRED
            KycDeclineReason.LIVENESS -> VerificationReason.LIVENESS
            KycDeclineReason.FACE_MATCH -> VerificationReason.FACE_MATCH
            KycDeclineReason.SCREENING, KycDeclineReason.REFUSED -> VerificationReason.NOT_APPROVED
            KycDeclineReason.OTHER, null -> VerificationReason.DECLINED
        }

    private fun secondsUntil(at: Instant?, now: Instant): Long =
        at?.let { Duration.between(now, it).seconds.coerceAtLeast(1) } ?: SECONDS_A_DAY

    companion object {
        /** Who made a block the ramp made by itself. */
        const val SYSTEM = "system"

        /** How often the app's own status read may ask the provider about an unfinished check. */
        val STATUS_RECHECK: Duration = Duration.ofSeconds(5)
        private const val SECONDS_A_DAY = 86_400L
        private val TAKES_BACK =
            setOf(KycStatus.DECLINED, KycStatus.IN_REVIEW, KycStatus.RESUBMIT, KycStatus.DOCUMENT_EXPIRED)
    }
}
