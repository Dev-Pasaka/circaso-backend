package com.circaso.ramp.domain.usecases

import com.circaso.identity.api.AccountDirectory
import com.circaso.identity.api.AccountStatus
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.KycView
import com.circaso.ramp.domain.models.MerchantState
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.PersonHold
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.UserVerifications
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.ports.RampOutbox
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.MerchantRepository
import com.circaso.ramp.domain.repositories.RecoveryCheckRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.ramp.domain.support.ApprovedDocuments
import com.circaso.ramp.domain.support.Gates
import com.circaso.ramp.domain.support.HeldIdentities
import com.circaso.ramp.domain.support.PersonHolds
import com.circaso.ramp.domain.support.RecoveryCheckBook
import com.circaso.ramp.domain.support.SettingsBook
import com.circaso.ramp.domain.support.Verifications
import com.circaso.shared.EventBus
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * R0: starts the user's identity check on a network, or hands back the one still open (a tap never makes a second
 * session while the first one's link works). The answer is the whole state and, while a check is open, its link: the
 * token the provider's native SDK starts with, and the hosted page as the fallback. Someone already verified, in
 * review, or declined for good gets their state with no link.
 *
 * **Verifying is not a trade** (decision 2026-11-23): it is open to any signed-in person with an active account who
 * isn't barred, whenever the network's identity provider is set up, whether or not the network requires KYC, with
 * the ramp `OFF`, and in `PREVIEW` without being on the list. So a person can verify from their profile before they
 * ever buy. Where checks can't run yet the answer is `ramp.kyc_not_configured`.
 */
class StartUserKyc(
    private val gates: Gates,
    private val accounts: AccountDirectory,
    private val verifications: Verifications,
) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<KycView> {
        val settings = gates.settingsOf(network)
        if (accounts.status(userId) != AccountStatus.ACTIVE) return Resource.error(RampError.AccountRestricted)
        if (gates.isBlocked(userId, settings)) return Resource.error(RampError.Blocked)
        return verifications.start(Subject.user(userId), settings)
    }
}

/**
 * R0's read: the user's verification on a network. While a check is unfinished the provider itself is asked (at most
 * every few seconds), so the app sees the outcome the moment the SDK closes, webhook or no webhook. Open like R0
 * itself, whatever the ramp's state; someone barred reads their state with nothing to start.
 */
class GetUserKyc(
    private val gates: Gates,
    private val rows: VerificationRepository,
    private val verifications: Verifications,
) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<KycView> {
        val settings = gates.settingsOf(network)
        val row = verifications.refreshIfDue(rows.find(Subject.user(userId), settings.kycEnvironment))
        val view = verifications.view(row, settings)
        return Resource.success(if (gates.isBlocked(userId, settings)) view.copy(canStart = false) else view)
    }
}

/**
 * RM3: starts the merchant's identity check (ID, liveness, face match and screening), or hands back the open one. The
 * link is the provider's hosted page, which returns to the merchant portal. Needs a profile first.
 */
class StartMerchantKyc(
    private val merchants: MerchantRepository,
    private val settings: SettingsBook,
    private val verifications: Verifications,
) {
    suspend operator fun invoke(merchantId: MerchantId, network: Network): Resource<KycView> {
        val merchant = merchants.find(merchantId) ?: return Resource.error(RampError.MerchantNotFound)
        when (merchant.state) {
            MerchantState.NEW -> return Resource.error(RampError.MerchantSetupIncomplete)
            MerchantState.SUSPENDED -> return Resource.error(RampError.MerchantNotApproved)
            MerchantState.APPLIED, MerchantState.APPROVED -> Unit
        }
        val current = settings.of(network)
        return verifications.start(Subject.merchant(merchantId), current, current.merchantKycCallbackUrl)
    }
}

/**
 * The provider's webhook rang for [sessionId] in [environment]. It carries no decision we trust: a session the ramp
 * never started is ignored, and so is one whose row belongs to the other environment (a delivery signed with one
 * environment's secret can't speak for the other). For one that is ours the provider itself is asked. When it can't
 * be reached the answer is an error, so the provider delivers again. A recovery check's session is told apart from a
 * verification's by which table knows it, and only ever answers its own case.
 */
class HandleKycNotification(
    private val rows: VerificationRepository,
    private val verifications: Verifications,
    private val alerts: RampAlerts,
    private val recoveries: RecoveryCheckRepository,
    private val recoveryBook: RecoveryCheckBook,
) {
    suspend operator fun invoke(environment: KycEnvironment, sessionId: String): Resource<Unit> {
        val row = rows.bySession(sessionId) ?: return recovery(environment, sessionId)
        if (row.environment != environment) {
            alerts.stuck("kyc.webhook", "wrong_environment")
            return Resource.success(Unit)
        }
        val refreshed = verifications.refresh(row)
        val isDown = refreshed.asked == Verifications.Asked.DOWN
        return if (isDown) Resource.error(RampError.KycUnavailable) else Resource.success(Unit)
    }

    private suspend fun recovery(environment: KycEnvironment, sessionId: String): Resource<Unit> {
        val check = recoveries.bySession(sessionId) ?: return Resource.success(Unit)
        if (environment != RecoveryCheckBook.LIVE) {
            alerts.stuck("kyc.webhook", "wrong_environment")
            return Resource.success(Unit)
        }
        val isAnswered = recoveryBook.refresh(check).isAnswered
        return if (isAnswered) Resource.success(Unit) else Resource.error(RampError.KycUnavailable)
    }
}

/**
 * `ramp.sweep-verifications`: nobody stays `PENDING` forever. Each unfinished check the provider wasn't asked about
 * lately is read again (a lost webhook, a session the person abandoned). One the provider still calls unfinished
 * after its time is up is marked expired, and so is one whose provider can't be asked any more; while the provider is
 * only out of reach nothing changes. Safe on two nodes and safe to run twice: every move is guarded.
 */
class SweepVerifications(
    private val rows: VerificationRepository,
    private val verifications: Verifications,
    private val settings: SettingsBook,
    private val clock: Clock,
) {
    suspend operator fun invoke(): Int {
        val now = clock.instant()
        var handled = 0
        rows.stale(setOf(VerificationStatus.PENDING), now.minus(PENDING_RECHECK), LIMIT).forEach { row ->
            val refreshed = verifications.refresh(row)
            val after = refreshed.verification
            // Never on a guess: while the provider is only out of reach, the check keeps waiting.
            val mayExpire = refreshed.asked != Verifications.Asked.DOWN
            if (after.status == VerificationStatus.PENDING && mayExpire && isPastItsTime(after)) {
                verifications.expire(after)
            }
            handled++
        }
        rows.stale(setOf(VerificationStatus.IN_REVIEW), now.minus(REVIEW_RECHECK), LIMIT).forEach { row ->
            verifications.refresh(row)
            handled++
        }
        return handled
    }

    /** Past the link's own expiry, or, when the provider gave none, past the longest age any network allows. */
    private suspend fun isPastItsTime(row: Verification): Boolean {
        val now = clock.instant()
        val deadline = row.sessionExpiresAt ?: (row.startedAt ?: row.createdAt).plus(longestPending(row.environment))
        return deadline.isBefore(now)
    }

    private suspend fun longestPending(environment: KycEnvironment): Duration =
        Network.entries
            .map { settings.of(it) }
            .filter { it.kycEnvironment == environment }
            .maxOfOrNull { it.kycPendingFor }
            ?: DEFAULT_PENDING

    private companion object {
        const val LIMIT = 100
        val PENDING_RECHECK: Duration = Duration.ofMinutes(5)
        val REVIEW_RECHECK: Duration = Duration.ofMinutes(30)
        val DEFAULT_PENDING: Duration = Duration.ofHours(24)
    }
}

// ---- staff ------------------------------------------------------------------------------------------------

/** A user's ramp verification in each provider environment, and their block if they are barred. */
class GetUserVerifications(private val rows: VerificationRepository, private val blocks: BlockRepository) {
    suspend operator fun invoke(userId: UserId): Resource<UserVerifications> =
        Resource.success(UserVerifications(userId, rows.ofSubject(Subject.user(userId)), blocks.ofUser(userId)))
}

/** RO3: the users barred from the ramp, newest first. */
class ListBlocks(private val blocks: BlockRepository) {
    suspend operator fun invoke(after: PageCursor?, limit: Int): Resource<List<Block>> =
        Resource.success(blocks.users(after, limit.coerceIn(1, MAX_LIMIT)))

    private companion object {
        const val MAX_LIMIT = 200
    }
}

/**
 * RO3: bars a user from the ramp. The identity they verified with is barred with them (in every environment they
 * have one), so the same person can't come back on a new account. Barring someone already barred answers the block
 * there is.
 *
 * Somebody verified before the person key is known by their document only. The block is written first, whatever the
 * provider does; then their own approval is read for who they are. While that fails nobody can tell another document
 * of theirs from a stranger's: staff are told, and barring them again tries again.
 */
class BlockUser(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    providers: KycProviders,
    private val identities: IdentityKeys,
    private val transactor: Transactor,
    private val alerts: RampAlerts,
    private val clock: Clock,
) {
    private val documents = ApprovedDocuments(providers, identities)

    suspend operator fun invoke(
        userId: UserId,
        reason: BlockReason,
        note: String,
        by: String,
    ): Resource<Block> {
        val now = clock.instant()
        val block = Block(Uuid7.generate(now), userId, null, reason, note.trim().take(MAX_NOTE), null, by, now)
        val barred =
            transactor.run("blocks.block-user") {
                // Locked first: an approval under way ends before their keys are read, or sees this block
                // (`Verifications`).
                val verifications = rows.lock(Subject.user(userId))
                blocks.add(block)
                verifications.forEach { row ->
                    barKeys(block, row.identityKey, row.personKey, now)
                }
                verifications
            }
        barred.filter { it.identityKey != null && it.personKey == null }.forEach { barPerson(userId, it, now) }
        return Resource.success(blocks.ofUser(userId) ?: block)
    }

    /** Bars who the approval behind [row] is about, unless the block was lifted or the row changed meanwhile. */
    private suspend fun barPerson(
        userId: UserId,
        row: Verification,
        now: Instant,
    ) {
        val read = documents.of(row) as? ApprovedDocuments.Read.Found
        val personKey = read?.let { identities.ofPerson(it.document) }
        if (personKey == null) return alerts.stuck("blocks.block-user", "person_unknown")
        transactor.run("blocks.block-person") {
            val isSame =
                rows.lock(row.subject).any { it.environment == row.environment && it.identityKey == row.identityKey }
            val block = blocks.ofUser(userId)
            if (isSame && block != null) {
                barKeys(block, row.identityKey, personKey, now)
            }
        }
    }

    /** The document is the account's own; the person may be barred through another account too, which then stays. */
    private suspend fun barKeys(
        block: Block,
        identityKey: String?,
        personKey: String?,
        now: Instant,
    ) {
        identityKey?.let { blocks.addOwn(block.onKey(it, now, personKey)) }
        personKey?.let { blocks.add(block.onKey(it, now, personKey)) }
    }

    private companion object {
        const val MAX_NOTE = 500
    }
}

/** RO3: lifts a user's block, and the identity blocks that came from it; whether anything was lifted. */
class UnblockUser(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    private val transactor: Transactor,
) {
    suspend operator fun invoke(userId: UserId): Resource<Boolean> {
        val removed =
            transactor.run("blocks.unblock-user") {
                // The lock [BlockUser] bars their identities under: none is written once their block is gone.
                rows.lock(Subject.user(userId))
                blocks.removeUser(userId)
            }
        return Resource.success(removed > 0)
    }
}

/**
 * Staff's way out of a dead end: removes a subject's verification in one environment, which frees the identity it
 * holds, so the person can verify again (on this account or another). Whether there was one to remove. Refused while
 * the account is held from its owner ([KeepVerifiedOwner] is the way out of that), and where somebody was verified
 * before ([ResetVerifiedAccount]).
 */
class ResetVerification(private val verifications: Verifications) {
    suspend operator fun invoke(subject: Subject, environment: KycEnvironment): Resource<Boolean> =
        verifications.reset(subject, environment)
}

/**
 * Staff decided that somebody else verified a held account: the new approval is dropped and the owner keeps it.
 * [readAt] is the `updatedAt` staff decided on. A merchant must exist.
 */
class KeepVerifiedOwner(private val merchants: MerchantRepository, private val held: HeldIdentities) {
    suspend operator fun invoke(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Verification> {
        if (merchants.isUnknown(subject)) return Resource.error(RampError.MerchantNotFound)
        return held.keepOwner(subject, environment, readAt)
    }
}

/** Why a verified user is held back from a payment partner, as their provider says now, and what staff cleared. */
class GetPersonHold(private val holds: PersonHolds) {
    suspend operator fun invoke(userId: UserId): Resource<PersonHold> = holds.read(userId)
}

/** An admin looked at [version] of it, the causes of one approval, and found nothing wrong. */
class ClearPersonHold(private val holds: PersonHolds) {
    suspend operator fun invoke(
        userId: UserId,
        version: String,
        by: String,
    ): Resource<PersonHold> = holds.clear(userId, version, by)
}

/**
 * The reset two ADMINs agreed on, of an account that was verified before, as it stood when they read it. The ops
 * module holds the agreement; here it is done to that reading and no other. False when there was nothing left. A
 * merchant must exist.
 */
class ResetVerifiedAccount(private val merchants: MerchantRepository, private val verifications: Verifications) {
    suspend operator fun invoke(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Boolean> {
        if (merchants.isUnknown(subject)) return Resource.error(RampError.MerchantNotFound)
        return verifications.resetVerified(subject, environment, readAt)
    }
}

/** What [ResetVerifiedAccount] would answer now, for the ADMIN who asks for it; nothing is changed. */
class CheckVerifiedReset(private val merchants: MerchantRepository, private val verifications: Verifications) {
    suspend operator fun invoke(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
    ): Resource<Unit> {
        if (merchants.isUnknown(subject)) return Resource.error(RampError.MerchantNotFound)
        val objection = verifications.objectionToReset(subject, environment, readAt) ?: return Resource.success(Unit)
        return Resource.error(objection)
    }
}

private suspend fun MerchantRepository.isUnknown(subject: Subject): Boolean =
    subject.kind == SubjectKind.MERCHANT && find(MerchantId(subject.id)) == null

/**
 * `ramp.announce-verifications` (the verified badge, 2026-11-24): says `ramp.UserVerificationChanged` again for every
 * user's live verification that moved in the last [LOOKBACK]. Consumers ignore what isn't newer than what they hold,
 * so this only fills a gap: an approval whose event was lost between its commit and the outbox write, and the
 * approvals made before the event existed (live verification started on 2026-11-22, inside the window). How many were
 * said again.
 */
class AnnounceVerifications(
    private val rows: VerificationRepository,
    private val verifications: Verifications,
    private val outbox: RampOutbox,
    private val bus: EventBus,
    private val clock: Clock,
) {
    suspend operator fun invoke(): Int {
        val since = clock.instant().minus(LOOKBACK)
        var after: UUID? = null
        var count = 0
        while (true) {
            val page = rows.liveUsersChangedSince(since, after, PAGE)
            page.forEach { row ->
                val event = verifications.announcement(row) ?: return@forEach
                outbox.write(event)
                bus.publish(event)
                count++
            }
            if (page.size < PAGE) return count
            after = page.last().subject.id
        }
    }

    companion object {
        val LOOKBACK: Duration = Duration.ofDays(14)
        private const val PAGE = 200
    }
}

/** A merchant's verification in the environment [Network]'s settings trust; null when they never started. */
class GetMerchantVerification(private val rows: VerificationRepository, private val settings: SettingsBook) {
    suspend operator fun invoke(merchantId: MerchantId, network: Network): Resource<Verification?> =
        Resource.success(rows.find(Subject.merchant(merchantId), settings.of(network).kycEnvironment))
}

/** Staff resetting a merchant's verification: the merchant must exist. */
class ResetMerchantVerification(private val merchants: MerchantRepository, private val verifications: Verifications) {
    suspend operator fun invoke(merchantId: MerchantId, environment: KycEnvironment): Resource<Boolean> {
        merchants.find(merchantId) ?: return Resource.error(RampError.MerchantNotFound)
        return verifications.reset(Subject.merchant(merchantId), environment)
    }
}
