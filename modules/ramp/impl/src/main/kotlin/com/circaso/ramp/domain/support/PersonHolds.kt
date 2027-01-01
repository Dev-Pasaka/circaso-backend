package com.circaso.ramp.domain.support

import com.circaso.integrations.api.KycCause
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Bar
import com.circaso.ramp.domain.models.HeldCause
import com.circaso.ramp.domain.models.HoldProblem
import com.circaso.ramp.domain.models.Merchant
import com.circaso.ramp.domain.models.MerchantState
import com.circaso.ramp.domain.models.OtherAccount
import com.circaso.ramp.domain.models.PersonClearance
import com.circaso.ramp.domain.models.PersonHold
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationReason
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.MerchantRepository
import com.circaso.ramp.domain.repositories.PersonClearanceRepository
import com.circaso.ramp.domain.repositories.RecoveryCheckRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import com.circaso.shared.getOrNull
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID

/**
 * What holds a verified person back from a payment partner, and an admin's word that it is all right (2027-01-01):
 * somebody who is both a user and a merchant looks like two people. A clearing is for one approval and for the causes
 * the admin saw. It lets the partner be asked and nothing else: the verification, the badge and every block stay as
 * they are, and a block on anybody behind it still holds.
 */
class PersonHolds(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    private val recoveries: RecoveryCheckRepository,
    private val merchants: MerchantRepository,
    private val clearances: PersonClearanceRepository,
    private val providers: KycProviders,
    private val transactor: Transactor,
    private val clock: Clock,
) {
    /** As [userId]'s provider says now. Changes nothing. */
    suspend fun read(userId: UserId): Resource<PersonHold> {
        val row = rows.find(Subject.user(userId), KycEnvironment.LIVE)
        val sessionId = row?.sessionId
        if (sessionId == null || row.status != VerificationStatus.VERIFIED) return NOT_VERIFIED
        val provider = providers.named(row.provider)?.takeIf { it.isAvailable(row.environment) } ?: return UNREADABLE
        val decision = provider.decision(row.environment, sessionId).getOrNull() ?: return UNREADABLE
        if (decision.subject != row.subject.reference) return UNREADABLE
        if (decision.status != KycStatus.APPROVED) return NOT_VERIFIED
        if (decision.sharing == null) return UNREADABLE
        return Resource.success(of(row, sessionId, decision))
    }

    /** [row]'s hold in [decision], just read for its approval in [sessionId]. */
    suspend fun of(
        row: Verification,
        sessionId: String,
        decision: KycDecision,
    ): PersonHold {
        val userId = requireNotNull(row.subject.userId) { "Only a user is named to a partner." }
        val causes = causesOf(decision.causes)
        val others = causes.mapNotNull { it.other?.subject }.distinct()
        return PersonHold(
            userId = userId,
            sessionId = sessionId,
            approvedAt = row.verifiedAt,
            problem = problemOf(decision.sharing),
            causes = causes,
            clearance = clearances.latest(userId, sessionId),
            bar = (listOf(row.subject) + others).firstNotNullOfOrNull { barOn(it) },
            version = digest((listOf(sessionId) + causes.map { it.key }).joinToString()),
            readAt = clock.instant(),
        )
    }

    /** Clears what [version] names, if it is still that. Asks the provider again first. */
    suspend fun clear(
        userId: UserId,
        version: String,
        by: String,
    ): Resource<PersonHold> {
        val hold =
            when (val read = read(userId)) {
                is Resource.Error -> return read
                is Resource.Success -> read.data
            }
        if (hold.version != version) return Resource.error(RampError.PersonHoldChanged)
        hold.obstacle?.let { return Resource.error(it) }
        val now = clock.instant()
        val keys = hold.causes.map { it.key }.toSet()
        val clearance = PersonClearance(Uuid7.generate(now), userId, hold.sessionId, keys, by, now)
        val isWritten =
            transactor.run("kyc.clear-person") {
                // The lock a block and a reset take too.
                val row = rows.lock(Subject.user(userId)).firstOrNull { it.environment == KycEnvironment.LIVE }
                val isSameApproval = row?.status == VerificationStatus.VERIFIED && row.sessionId == hold.sessionId
                val isFree = isSameApproval && barOn(Subject.user(userId)) == null
                if (isFree) clearances.add(clearance)
                isFree
            }
        if (!isWritten) return Resource.error(RampError.PersonHoldChanged)
        return Resource.success(hold.copy(clearance = clearance))
    }

    private fun problemOf(sharing: KycSharing?): HoldProblem? =
        when (sharing) {
            KycSharing.KNOWN_ELSEWHERE -> HoldProblem.SEEN_ELSEWHERE
            KycSharing.SUSPECT -> HoldProblem.SUSPECT
            KycSharing.CLEAR, null -> null
        }

    /** In an order of their own, so the same causes always read the same. Alike ones are counted. */
    private suspend fun causesOf(causes: List<KycCause>): List<HeldCause> =
        causes
            .groupBy { wordsOf(it) }
            .toSortedMap()
            .flatMap { (words, alike) ->
                alike.mapIndexed { index, cause -> HeldCause(cause, digest("$words #$index"), otherIn(cause)) }
            }

    private fun wordsOf(cause: KycCause): String {
        val match = cause.match
        val session = listOf(match?.subject, match?.sessionId, match?.isBlocklisted)
        return (listOf(cause.kind, cause.check, cause.code, cause.isWhole) + session).joinToString(" ")
    }

    private suspend fun otherIn(cause: KycCause): OtherAccount? {
        val match = cause.match ?: return null
        val (subject, isRecovery) = namedIn(match.subject) ?: match.sessionId?.let { holderOf(it) } ?: return null
        val merchant = merchantOf(subject)
        if (subject.userId == null && merchant == null) return null
        return OtherAccount(
            subject = subject,
            isRecovery = isRecovery,
            verifiedAt = rows.find(subject, KycEnvironment.LIVE)?.verifiedAt,
            isBarred = barOn(subject) != null,
            isSuspended = merchant?.state == MerchantState.SUSPENDED,
        )
    }

    private suspend fun merchantOf(subject: Subject): Merchant? =
        if (subject.kind == SubjectKind.MERCHANT) merchants.find(MerchantId(subject.id)) else null

    /** The account a provider's [reference] names, and whether by a recovery case of it. */
    private suspend fun namedIn(reference: String?): Pair<Subject, Boolean>? {
        val (kind, id) = referenceIn(reference) ?: return null
        return when (kind) {
            USER -> Subject.user(UserId(id)) to false
            MERCHANT -> Subject.merchant(MerchantId(id)) to false
            RECOVERY -> recoveries.find(id)?.let { Subject.user(it.account) to true }
            else -> null
        }
    }

    /** The account whose check [sessionId] is now; one that has been replaced since is nobody's. */
    private suspend fun holderOf(sessionId: String): Pair<Subject, Boolean>? =
        rows.bySession(sessionId)?.takeIf { it.environment == KycEnvironment.LIVE }?.let { it.subject to false }
            ?: recoveries.bySession(sessionId)?.let { Subject.user(it.account) to true }

    private fun referenceIn(subject: String?): Pair<String, UUID>? {
        val kind = subject?.substringBefore(':') ?: return null
        val id = runCatching { UUID.fromString(subject.substringAfter(':')) }.getOrNull() ?: return null
        return kind to id
    }

    /**
     * A block on the account, or on the identity it was verified as. A merchant has no block of their own: one who was
     * refused as a barred person has only the refusal, until staff reset the verification.
     */
    private suspend fun barOn(subject: Subject): Bar? {
        subject.userId?.let { blocks.ofUser(it) }?.let { return Bar(it.userId) }
        val row = rows.find(subject, KycEnvironment.LIVE) ?: return null
        val isRefused = row.status == VerificationStatus.DECLINED && row.reason == VerificationReason.BLOCKED
        val block = if (row.identityKeys.isEmpty()) null else blocks.ofIdentity(row.identityKeys)
        return when {
            block != null -> Bar(block.userId ?: block.sourceUserId)
            isRefused -> Bar(subject.userId)
            else -> null
        }
    }

    private fun digest(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val USER = "user"
        const val MERCHANT = "merchant"
        const val RECOVERY = "recovery"
        val NOT_VERIFIED = Resource.error(RampError.PersonNotVerified)
        val UNREADABLE = Resource.error(RampError.VerificationUnreadable)
    }
}
