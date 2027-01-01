package com.circaso.ramp.domain.support

import com.circaso.integrations.api.KycCause
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.HeldCause
import com.circaso.ramp.domain.models.HoldProblem
import com.circaso.ramp.domain.models.OtherAccount
import com.circaso.ramp.domain.models.PersonClearance
import com.circaso.ramp.domain.models.PersonHold
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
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
            block = (listOf(row.subject) + others).firstNotNullOfOrNull { blockOn(it) },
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
                val isFree = isSameApproval && blockOn(Subject.user(userId)) == null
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
        val (kind, id) = referenceIn(cause.match?.subject) ?: return null
        val isRecovery = kind == RECOVERY
        val subject =
            when (kind) {
                USER -> Subject.user(UserId(id))
                MERCHANT -> Subject.merchant(MerchantId(id))
                RECOVERY -> recoveries.find(id)?.let { Subject.user(it.account) }
                else -> null
            } ?: return null
        val verifiedAt = rows.find(subject, KycEnvironment.LIVE)?.verifiedAt
        return OtherAccount(subject, isRecovery, verifiedAt, blockOn(subject) != null)
    }

    private fun referenceIn(subject: String?): Pair<String, UUID>? {
        val kind = subject?.substringBefore(':') ?: return null
        val id = runCatching { UUID.fromString(subject.substringAfter(':')) }.getOrNull() ?: return null
        return kind to id
    }

    /** A block on the account, or on the identity it was verified as. */
    private suspend fun blockOn(subject: Subject): Block? {
        subject.userId?.let { blocks.ofUser(it) }?.let { return it }
        val keys = rows.find(subject, KycEnvironment.LIVE)?.identityKeys.orEmpty()
        return if (keys.isEmpty()) null else blocks.ofIdentity(keys)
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
