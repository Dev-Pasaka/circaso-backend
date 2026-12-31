package com.circaso.ramp.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.api.DatabaseException
import com.circaso.integrations.api.KycEnvironment
import com.circaso.ramp.data.tables.BlocksTable
import com.circaso.ramp.data.tables.VerificationsTable
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.IdentityClaimLost
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.PersonClaim
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationChange
import com.circaso.ramp.domain.models.VerificationReason
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.models.VerifiedOutcome
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Coalesce
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.deleteReturning
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.updateReturning
import org.jetbrains.exposed.v1.r2dbc.upsert
import java.time.Instant
import java.util.UUID

/**
 * `ramp.verifications`. Outcomes move a row by `updateReturning` guarded on its current session, so a webhook, the
 * sweep and the app's own status read can't apply the same outcome twice, and an old session's late news can't touch
 * a newer one. `verifications_identity_key` is what refuses a second account on one identity.
 */
class VerificationRepositoryImpl(private val database: Database) : VerificationRepository {
    override suspend fun find(subject: Subject, environment: KycEnvironment): Verification? =
        database.tx("verifications.find") { one { row(subject, environment) } }

    override suspend fun bySession(sessionId: String): Verification? =
        database.tx("verifications.by-session") { one { VerificationsTable.sessionId eq sessionId } }

    override suspend fun ofSubject(subject: Subject): List<Verification> =
        database.tx("verifications.of-subject") {
            VerificationsTable
                .selectAll()
                .where {
                    (VerificationsTable.subjectKind eq subject.kind.name) and
                        (VerificationsTable.subjectId eq subject.id)
                }.map { it.toVerification() }
                .toList()
                .sortedBy { it.environment }
        }

    override suspend fun save(verification: Verification) {
        database.tx("verifications.save") {
            keepApproval(verification)
            VerificationsTable.upsert(
                keys =
                    arrayOf(
                        VerificationsTable.subjectKind,
                        VerificationsTable.subjectId,
                        VerificationsTable.environment,
                    ),
                // An earlier approval's identity key and the day the row was first made stay as they are.
                onUpdateExclude =
                    listOf(
                        VerificationsTable.identityKey,
                        VerificationsTable.personKey,
                        VerificationsTable.approvedSessionId,
                        VerificationsTable.createdAt,
                    ),
            ) {
                it[subjectKind] = verification.subject.kind.name
                it[subjectId] = verification.subject.id
                it[environment] = verification.environment.name
                it[status] = verification.status.name
                it[reason] = verification.reason?.code
                it[submitted] = verification.isSubmitted
                it[provider] = verification.provider
                it[sessionId] = verification.sessionId
                it[sessionToken] = verification.sessionToken
                it[sessionUrl] = verification.sessionUrl
                it[sessionExpiresAt] = verification.sessionExpiresAt
                it[identityKey] = verification.identityKey
                it[personKey] = verification.personKey
                it[approvedSessionId] = verification.approvedIn
                it[attempts] = verification.attempts
                it[attemptDay] = verification.attemptDay
                it[attemptsOnDay] = verification.attemptsOnDay
                it[startedAt] = verification.startedAt
                it[checkedAt] = verification.checkedAt
                it[verifiedAt] = verification.verifiedAt
                it[createdAt] = verification.createdAt
                it[updatedAt] = verification.updatedAt
            }
        }
    }

    /**
     * Before another session replaces the row's: the approval that stands stays known by its session, also one an
     * older server wrote without naming it, and one that was taken back is known only to have happened. Decided on
     * the row as it is, so an approval that landed a moment ago isn't lost.
     */
    private suspend fun keepApproval(next: Verification) {
        val approved = VerificationsTable.approvedSessionId
        val current = VerificationsTable.sessionId
        val hasExpired =
            (VerificationsTable.status eq VerificationStatus.EXPIRED.name) and
                (VerificationsTable.reason eq VerificationReason.DOCUMENT_EXPIRED.code)
        val stands = (VerificationsTable.status eq VerificationStatus.VERIFIED.name) or hasExpired
        val isReplaced =
            row(next.subject, next.environment) and
                (VerificationsTable.environment eq KycEnvironment.LIVE.name) and
                (current neq next.sessionId)
        VerificationsTable.update({ isReplaced and stands }) { it[approved] = current }
        VerificationsTable.update({ isReplaced and not(stands) and (approved eq current) }) {
            it[approved] = Verification.UNKNOWN_SESSION
        }
    }

    override suspend fun move(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        change: VerificationChange,
        at: Instant,
    ): Verification? =
        database.tx("verifications.move") {
            VerificationsTable
                .updateReturning(where = { onSession(subject, environment, sessionId) and isNot(change) }) {
                    it[status] = change.status.name
                    it[reason] = change.reason?.code
                    it[submitted] = change.isSubmitted
                    it[checkedAt] = at
                    it[updatedAt] = at
                }.map { it.toVerification() }
                .singleOrNull()
        }

    override suspend fun verify(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        identityKey: String?,
        personKey: String?,
        at: Instant,
    ): VerifiedOutcome {
        val verified = VerificationChange(VerificationStatus.VERIFIED)
        val mayBecome = mayBecome(identityKey, personKey)
        return claim(subject, environment, sessionId, identityKey, personKey, verified, at, mayBecome) {
            if (identityKey != null) it[VerificationsTable.identityKey] = identityKey
            if (personKey != null) it[VerificationsTable.personKey] = personKey
            if (environment == KycEnvironment.LIVE) it[VerificationsTable.approvedSessionId] = sessionId
        }
    }

    override suspend fun hold(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        identityKey: String,
        at: Instant,
    ): VerifiedOutcome {
        val held = VerificationChange(VerificationStatus.IN_REVIEW, VerificationReason.IDENTITY_UNCONFIRMED)
        return claim(subject, environment, sessionId, identityKey, null, held, at, Op.TRUE) {
            val shown = stringParam(identityKey)
            it[VerificationsTable.identityKey] =
                Case().When(wasVerified(), Coalesce(VerificationsTable.identityKey, shown)).Else(shown)
        }
    }

    /**
     * Moves the row to [change] and claims its keys with [write], where [mayBecome] lets it: that is part of the
     * update itself, so no approval that runs beside this one can slip another person's keys in between. A key
     * another subject of the kind holds is looked for first, because a unique violation would end the transaction
     * this may be part of; the indexes stay the guarantee when two claims race (`verifications_identity_key`,
     * `verifications_person_key`).
     */
    private suspend fun claim(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        identityKey: String?,
        personKey: String?,
        change: VerificationChange,
        at: Instant,
        mayBecome: Op<Boolean>,
        write: (UpdateBuilder<*>) -> Unit,
    ): VerifiedOutcome =
        try {
            database.tx("verifications.claim") {
                if (isTaken(subject, environment, identityKey, personKey)) {
                    VerifiedOutcome.IdentityInUse
                } else {
                    val current = onSession(subject, environment, sessionId)
                    VerificationsTable
                        .updateReturning(where = { current and isNot(change) and mayBecome }) {
                            it[status] = change.status.name
                            it[reason] = change.reason?.code
                            it[submitted] = false
                            write(it)
                            it[checkedAt] = at
                            it[updatedAt] = at
                            if (change.status == VerificationStatus.VERIFIED) {
                                it[sessionToken] = null
                                it[sessionUrl] = null
                                it[sessionExpiresAt] = null
                                it[verifiedAt] = at
                            }
                        }.map { it.toVerification() }
                        .singleOrNull()
                        ?.let { VerifiedOutcome.Moved(it) }
                        ?: refusedBy(one { current }, identityKey, personKey, change)
                }
            }
        } catch (e: DatabaseException) {
            throw if (e.isUniqueViolation) IdentityClaimLost(e) else e
        }

    /** Why a claim moved nothing: the row (null: another session's now) is there already, or is somebody else's. */
    private fun refusedBy(
        row: Verification?,
        identityKey: String?,
        personKey: String?,
        change: VerificationChange,
    ): VerifiedOutcome {
        val isVerifying = change.status == VerificationStatus.VERIFIED && row?.status != VerificationStatus.VERIFIED
        val isAnother = isVerifying && row != null && !row.mayBecome(identityKey, personKey)
        return if (isAnother) VerifiedOutcome.IdentityChanged else VerifiedOutcome.AlreadyThere
    }

    /** [Verification.mayBecome], decided by the database on the row as it is when it is written. */
    private fun mayBecome(identityKey: String?, personKey: String?): Op<Boolean> {
        val heldDocument = VerificationsTable.identityKey
        val heldPerson = VerificationsTable.personKey
        val sameDocument = heldDocument.isNull() or (heldDocument eq identityKey)
        return when {
            identityKey == null && personKey == null -> Op.TRUE
            personKey == null -> not(wasVerified()) or sameDocument
            else -> not(wasVerified()) or (heldPerson eq personKey) or (heldPerson.isNull() and sameDocument)
        }
    }

    /** [Verification.wasVerified], on the row as it is when it is written. */
    private fun wasVerified(): Op<Boolean> =
        VerificationsTable.approvedSessionId.isNotNull() or
            VerificationsTable.personKey.isNotNull() or
            VerificationsTable.verifiedAt.isNotNull()

    private suspend fun isTaken(
        subject: Subject,
        environment: KycEnvironment,
        identityKey: String?,
        personKey: String?,
    ): Boolean {
        val held =
            listOfNotNull(
                identityKey?.let { VerificationsTable.identityKey eq it },
                personKey?.let { VerificationsTable.personKey eq it },
            ).reduceOrNull { one, other -> one or other } ?: return false
        return VerificationsTable
            .selectAll()
            .where {
                (VerificationsTable.subjectKind eq subject.kind.name) and
                    (VerificationsTable.environment eq environment.name) and
                    (VerificationsTable.subjectId neq subject.id) and
                    held
            }.limit(1)
            .map { true }
            .singleOrNull() ?: false
    }

    override suspend fun lock(subject: Subject): List<Verification> =
        database.tx("verifications.lock") {
            VerificationsTable
                .selectAll()
                .where {
                    (VerificationsTable.subjectKind eq subject.kind.name) and
                        (VerificationsTable.subjectId eq subject.id)
                }.orderBy(VerificationsTable.environment to SortOrder.ASC)
                .forUpdate(ForUpdateOption.ForUpdate)
                .map { it.toVerification() }
                .toList()
        }

    override suspend fun withoutPersonKey(
        environment: KycEnvironment,
        afterSubjectId: UUID?,
        limit: Int,
    ): List<Verification> =
        database.tx("verifications.without-person-key") {
            val unkeyed =
                (VerificationsTable.environment eq environment.name) and
                    VerificationsTable.identityKey.isNotNull() and
                    VerificationsTable.personKey.isNull()
            VerificationsTable
                .selectAll()
                .where {
                    if (afterSubjectId == null) {
                        unkeyed
                    } else {
                        unkeyed and (VerificationsTable.subjectId greater afterSubjectId)
                    }
                }.orderBy(VerificationsTable.subjectId to SortOrder.ASC)
                .limit(limit)
                .map { it.toVerification() }
                .toList()
        }

    override suspend fun byPersonKey(
        kind: SubjectKind,
        environment: KycEnvironment,
        personKey: String,
    ): Verification? =
        database.tx("verifications.by-person-key") {
            one {
                (VerificationsTable.subjectKind eq kind.name) and
                    (VerificationsTable.environment eq environment.name) and
                    (VerificationsTable.personKey eq personKey)
            }
        }

    override suspend fun claimPerson(row: Verification, personKey: String): PersonClaim =
        try {
            database.tx("verifications.claim-person") {
                if (isTaken(row.subject, row.environment, null, personKey)) {
                    PersonClaim.TAKEN
                } else {
                    val claimed =
                        VerificationsTable.update({
                            row(row.subject, row.environment) and
                                (VerificationsTable.identityKey eq row.identityKey) and
                                VerificationsTable.personKey.isNull()
                        }) { it[VerificationsTable.personKey] = personKey }
                    if (claimed > 0) PersonClaim.CLAIMED else PersonClaim.CHANGED
                }
            }
        } catch (e: DatabaseException) {
            throw if (e.isUniqueViolation) IdentityClaimLost(e) else e
        }

    override suspend fun touch(
        subject: Subject,
        environment: KycEnvironment,
        at: Instant,
    ) {
        database.tx("verifications.touch") {
            VerificationsTable.update({ row(subject, environment) }) { it[checkedAt] = at }
        }
    }

    override suspend fun stale(
        statuses: Set<VerificationStatus>,
        checkedBefore: Instant,
        limit: Int,
    ): List<Verification> =
        database.tx("verifications.stale") {
            VerificationsTable
                .selectAll()
                .where {
                    (VerificationsTable.status inList statuses.map { it.name }) and
                        (VerificationsTable.checkedAt less checkedBefore)
                }.orderBy(VerificationsTable.checkedAt to SortOrder.ASC)
                .limit(limit)
                .map { it.toVerification() }
                .toList()
        }

    override suspend fun liveUsersChangedSince(
        since: Instant,
        afterSubjectId: UUID?,
        limit: Int,
    ): List<Verification> =
        database.tx("verifications.live-users-changed") {
            val changed =
                (VerificationsTable.subjectKind eq SubjectKind.USER.name) and
                    (VerificationsTable.environment eq KycEnvironment.LIVE.name) and
                    (VerificationsTable.updatedAt greaterEq since)
            VerificationsTable
                .selectAll()
                .where {
                    if (afterSubjectId ==
                        null
                    ) {
                        changed
                    } else {
                        changed and (VerificationsTable.subjectId greater afterSubjectId)
                    }
                }.orderBy(VerificationsTable.subjectId to SortOrder.ASC)
                .limit(limit)
                .map { it.toVerification() }
                .toList()
        }

    override suspend fun delete(subject: Subject, environment: KycEnvironment): Verification? =
        database.tx("verifications.delete") {
            VerificationsTable
                .deleteReturning(where = { row(subject, environment) })
                .map { it.toVerification() }
                .singleOrNull()
        }

    private suspend fun one(where: () -> Op<Boolean>): Verification? =
        VerificationsTable
            .selectAll()
            .where(where)
            .map { it.toVerification() }
            .singleOrNull()

    private fun row(subject: Subject, environment: KycEnvironment): Op<Boolean> =
        (VerificationsTable.subjectKind eq subject.kind.name) and
            (VerificationsTable.subjectId eq subject.id) and
            (VerificationsTable.environment eq environment.name)

    private fun onSession(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
    ): Op<Boolean> = row(subject, environment) and (VerificationsTable.sessionId eq sessionId)

    /**
     * The row isn't already exactly at [change]: another status, the same status for another reason, or the same of
     * both with the person's part newly finished (or no longer).
     */
    private fun isNot(change: VerificationChange): Op<Boolean> {
        val otherStatus =
            (VerificationsTable.status neq change.status.name) or
                (VerificationsTable.submitted neq change.isSubmitted)
        val reason = change.reason?.code
        return if (reason == null) {
            otherStatus or VerificationsTable.reason.isNotNull()
        } else {
            otherStatus or VerificationsTable.reason.isNull() or (VerificationsTable.reason neq reason)
        }
    }

    private fun ResultRow.toVerification() =
        Verification(
            subject =
                Subject(
                    SubjectKind.valueOf(this[VerificationsTable.subjectKind]),
                    this[VerificationsTable.subjectId],
                ),
            environment = KycEnvironment.valueOf(this[VerificationsTable.environment]),
            status = VerificationStatus.valueOf(this[VerificationsTable.status]),
            reason = VerificationReason.of(this[VerificationsTable.reason]),
            isSubmitted = this[VerificationsTable.submitted],
            provider = this[VerificationsTable.provider],
            sessionId = this[VerificationsTable.sessionId],
            sessionToken = this[VerificationsTable.sessionToken],
            sessionUrl = this[VerificationsTable.sessionUrl],
            sessionExpiresAt = this[VerificationsTable.sessionExpiresAt],
            identityKey = this[VerificationsTable.identityKey],
            personKey = this[VerificationsTable.personKey],
            approvedIn = this[VerificationsTable.approvedSessionId],
            attempts = this[VerificationsTable.attempts],
            attemptDay = this[VerificationsTable.attemptDay],
            attemptsOnDay = this[VerificationsTable.attemptsOnDay],
            startedAt = this[VerificationsTable.startedAt],
            checkedAt = this[VerificationsTable.checkedAt],
            verifiedAt = this[VerificationsTable.verifiedAt],
            createdAt = this[VerificationsTable.createdAt],
            updatedAt = this[VerificationsTable.updatedAt],
        )
}

/** `ramp.blocks`: a claim per user and per identity (`insertIgnore` on each unique key). */
class BlockRepositoryImpl(private val database: Database) : BlockRepository {
    override suspend fun ofUser(userId: UserId): Block? =
        database.tx("blocks.of-user") {
            BlocksTable
                .selectAll()
                .where { BlocksTable.userId eq userId.value }
                .map { it.toBlock() }
                .singleOrNull()
        }

    override suspend fun isBlocked(userId: UserId, identityKeys: List<String>): Boolean =
        database.tx("blocks.is-blocked") {
            val byUser = BlocksTable.userId eq userId.value
            val either = if (identityKeys.isEmpty()) byUser else byUser or (BlocksTable.identityKey inList identityKeys)
            BlocksTable
                .selectAll()
                .where { either }
                .limit(1)
                .map { true }
                .singleOrNull() ?: false
        }

    override suspend fun ofIdentity(identityKeys: List<String>): Block? =
        database.tx("blocks.of-identity") {
            BlocksTable
                .selectAll()
                .where { BlocksTable.identityKey inList identityKeys }
                .orderBy(BlocksTable.createdAt to SortOrder.ASC)
                .limit(1)
                .map { it.toBlock() }
                .singleOrNull()
        }

    override suspend fun sourcesWithoutVerification(): List<UserId> =
        database.tx("blocks.sources-without-verification") {
            val sources =
                BlocksTable
                    .selectAll()
                    .where { BlocksTable.identityKey.isNotNull() and BlocksTable.sourceUserId.isNotNull() }
                    .map { it[BlocksTable.sourceUserId]!! }
                    .toList()
                    .distinct()
            val verified =
                VerificationsTable
                    .selectAll()
                    .where {
                        (VerificationsTable.subjectKind eq SubjectKind.USER.name) and
                            (VerificationsTable.environment eq KycEnvironment.LIVE.name) and
                            VerificationsTable.identityKey.isNotNull() and
                            (VerificationsTable.subjectId inList sources)
                    }.map { it[VerificationsTable.subjectId] }
                    .toList()
            (sources - verified.toSet()).sorted().map(::UserId)
        }

    override suspend fun add(block: Block): Boolean =
        database.tx("blocks.add") {
            BlocksTable
                .insertIgnore {
                    it[blockId] = block.blockId
                    it[userId] = block.userId?.value
                    it[identityKey] = block.identityKey
                    it[reason] = block.reason.name
                    it[note] = block.note
                    it[sourceUserId] = block.sourceUserId?.value
                    it[createdBy] = block.createdBy
                    it[createdAt] = block.createdAt
                }.insertedCount > 0
        }

    override suspend fun removeUser(userId: UserId): Int =
        database.tx("blocks.remove-user") {
            BlocksTable.deleteWhere {
                (BlocksTable.userId eq userId.value) or (BlocksTable.sourceUserId eq userId.value)
            }
        }

    override suspend fun users(after: PageCursor?, limit: Int): List<Block> =
        database.tx("blocks.users") {
            val listed = BlocksTable.userId.isNotNull()
            val page =
                if (after == null) {
                    listed
                } else {
                    listed and
                        (
                            (BlocksTable.createdAt less after.at) or
                                ((BlocksTable.createdAt eq after.at) and (BlocksTable.blockId less after.id))
                        )
                }
            BlocksTable
                .selectAll()
                .where { page }
                .orderBy(BlocksTable.createdAt to SortOrder.DESC, BlocksTable.blockId to SortOrder.DESC)
                .limit(limit)
                .map { it.toBlock() }
                .toList()
        }

    private fun ResultRow.toBlock() =
        Block(
            blockId = this[BlocksTable.blockId],
            userId = this[BlocksTable.userId]?.let(::UserId),
            identityKey = this[BlocksTable.identityKey],
            reason = BlockReason.valueOf(this[BlocksTable.reason]),
            note = this[BlocksTable.note],
            sourceUserId = this[BlocksTable.sourceUserId]?.let(::UserId),
            createdBy = this[BlocksTable.createdBy],
            createdAt = this[BlocksTable.createdAt],
        )
}
