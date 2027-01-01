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
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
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
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.deleteReturning
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.select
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
            // The approval is decided on the row as it is, so one that landed a moment ago isn't lost.
            val before = locked(row(verification.subject, verification.environment))
            val replaced = before?.takeIf { it.sessionId != verification.sessionId }
            val approved =
                if (before == null) verification.approvedIn else before.approvedBefore(verification.sessionId)
            VerificationsTable.upsert(
                keys =
                    arrayOf(
                        VerificationsTable.subjectKind,
                        VerificationsTable.subjectId,
                        VerificationsTable.environment,
                    ),
                // An earlier approval's identity key, the decided checks and the row's first day stay as they are.
                onUpdateExclude =
                    listOf(
                        VerificationsTable.identityKey,
                        VerificationsTable.personKey,
                        VerificationsTable.finishedChecks,
                        VerificationsTable.finishedSessionId,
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
                it[approvedSessionId] = approved
                it[approvedAt] = if (replaced == null) before?.approvedAt else replaced.approvedSessionAt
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

    override suspend fun move(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        change: VerificationChange,
        at: Instant,
    ): Verification? =
        database.tx("verifications.move") {
            val current = onSession(subject, environment, sessionId)
            val moved = locked(current)?.takeUnless { it.isAt(change) }?.movedTo(change, at)
            if (moved != null) {
                VerificationsTable.update({ current }) {
                    it[status] = moved.status.name
                    it[reason] = moved.reason?.code
                    it[submitted] = moved.isSubmitted
                    it[approvedSessionId] = moved.approvedIn
                    it[verifiedAt] = moved.verifiedAt
                    it[checkedAt] = moved.checkedAt
                    it[updatedAt] = moved.updatedAt
                }
            }
            moved
        }

    override suspend fun countFinished(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
    ) {
        database.tx("verifications.count-finished") {
            val isUncounted =
                VerificationsTable.finishedSessionId.isNull() or
                    (VerificationsTable.finishedSessionId neq sessionId)
            VerificationsTable.update({ onSession(subject, environment, sessionId) and isUncounted }) {
                it[finishedChecks] = finishedChecks + 1
                it[finishedSessionId] = sessionId
            }
        }
    }

    override suspend fun settleHeld(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
        settle: (Verification) -> Verification,
    ): Verification? =
        database.tx("verifications.settle-held") {
            val held = locked(row(subject, environment))?.takeIf { it.isHeldFromOwner && it.updatedAt == readAt }
            val settled = held?.let(settle)
            if (settled != null) {
                VerificationsTable.update({ row(subject, environment) }) {
                    it[status] = settled.status.name
                    it[reason] = settled.reason?.code
                    it[submitted] = settled.isSubmitted
                    it[sessionId] = settled.sessionId
                    it[sessionToken] = settled.sessionToken
                    it[sessionUrl] = settled.sessionUrl
                    it[sessionExpiresAt] = settled.sessionExpiresAt
                    it[approvedSessionId] = settled.approvedIn
                    it[approvedAt] = settled.approvedAt
                    it[startedAt] = settled.startedAt
                    it[verifiedAt] = settled.verifiedAt
                    it[checkedAt] = settled.checkedAt
                    it[updatedAt] = settled.updatedAt
                }
            }
            settled
        }

    override suspend fun verify(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        identityKey: String?,
        personKey: String?,
        at: Instant,
        linkedSessions: Set<String>,
    ): VerifiedOutcome {
        val verified = VerificationChange(VerificationStatus.VERIFIED)
        return claim(onSession(subject, environment, sessionId), identityKey, personKey, verified, at) { row, update ->
            if (identityKey != null) update[VerificationsTable.identityKey] = identityKey
            if (personKey != null) update[VerificationsTable.personKey] = personKey
            val reference = row.approvedAgain(linkedSessions)
            update[VerificationsTable.approvedSessionId] = reference
            // Its date is verified_at now. The one before it goes, or an older server's next check, which clears
            // only verified_at, would leave this session with a date from years ago.
            update[VerificationsTable.approvedAt] = row.approvedSessionAt.takeIf { reference != sessionId }
            update[VerificationsTable.sessionToken] = null
            update[VerificationsTable.sessionUrl] = null
            update[VerificationsTable.sessionExpiresAt] = null
            update[VerificationsTable.verifiedAt] = at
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
        return claim(onSession(subject, environment, sessionId), identityKey, null, held, at) { row, update ->
            update[VerificationsTable.identityKey] = row.identityKey?.takeIf { row.wasVerified } ?: identityKey
        }
    }

    /**
     * Moves the row [current] names to [change] and claims its keys with [write]. The row is locked first, so what
     * [Verification] says about it (whose keys it may take, which approval stands) is decided there alone and still
     * holds when it is written, whatever approval runs beside this one. A key another subject of the kind holds is
     * looked for before, because a unique violation would end the transaction this may be part of; the indexes stay
     * the guarantee when two claims race (`verifications_identity_key`, `verifications_person_key`).
     */
    private suspend fun claim(
        current: Op<Boolean>,
        identityKey: String?,
        personKey: String?,
        change: VerificationChange,
        at: Instant,
        write: (Verification, UpdateBuilder<*>) -> Unit,
    ): VerifiedOutcome =
        try {
            database.tx("verifications.claim") {
                val row = locked(current)
                val isVerifying = change.status == VerificationStatus.VERIFIED
                when {
                    row == null || row.isAt(change) -> {
                        VerifiedOutcome.AlreadyThere
                    }

                    isTaken(row.subject, row.environment, identityKey, personKey) -> {
                        VerifiedOutcome.IdentityInUse
                    }

                    isVerifying && !row.mayBecome(identityKey, personKey) -> {
                        VerifiedOutcome.IdentityChanged
                    }

                    else -> {
                        VerificationsTable
                            .updateReturning(where = { current }) {
                                it[status] = change.status.name
                                it[reason] = change.reason?.code
                                it[submitted] = false
                                it[checkedAt] = at
                                it[updatedAt] = at
                                write(row, it)
                            }.map { it.toVerification() }
                            .single()
                            .let { VerifiedOutcome.Moved(it) }
                    }
                }
            }
        } catch (e: DatabaseException) {
            throw if (e.isUniqueViolation) IdentityClaimLost(e) else e
        }

    private fun Verification.isAt(change: VerificationChange): Boolean =
        status == change.status && reason == change.reason && isSubmitted == change.isSubmitted

    /** The row, locked to the end of the transaction. */
    private suspend fun locked(where: Op<Boolean>): Verification? =
        VerificationsTable
            .selectAll()
            .where { where }
            .forUpdate(ForUpdateOption.ForUpdate)
            .map { it.toVerification() }
            .singleOrNull()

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
            approvedAt = this[VerificationsTable.approvedAt],
            attempts = this[VerificationsTable.attempts],
            finishedChecks = this[VerificationsTable.finishedChecks],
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
            val either = if (identityKeys.isEmpty()) byUser else byUser or isOn(identityKeys)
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
                .where { isOn(identityKeys) }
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

    override suspend fun hasUnknownPersons(): Boolean =
        database.tx("blocks.has-unknown-persons") {
            BlocksTable
                .selectAll()
                .where { BlocksTable.identityKey.isNotNull() and BlocksTable.personKey.isNull() }
                .limit(1)
                .map { true }
                .singleOrNull() ?: false
        }

    override suspend fun add(block: Block): Boolean =
        database.tx("blocks.add") {
            val isNew =
                BlocksTable
                    .insertIgnore {
                        it[blockId] = block.blockId
                        it[userId] = block.userId?.value
                        it[identityKey] = block.identityKey
                        it[personKey] = block.personKey
                        it[reason] = block.reason.name
                        it[note] = block.note
                        it[sourceUserId] = block.sourceUserId?.value
                        it[createdBy] = block.createdBy
                        it[createdAt] = block.createdAt
                    }.insertedCount > 0
            if (!isNew) namePerson(block)
            isNew
        }

    override suspend fun addOwn(block: Block): Boolean =
        database.tx("blocks.add-own") {
            val isNew = add(block)
            val identity = block.identityKey
            val source = block.sourceUserId?.value
            if (!isNew && identity != null && source != null) {
                BlocksTable.update({ BlocksTable.identityKey eq identity }) { it[sourceUserId] = source }
            }
            isNew
        }

    /** The identity was barred before its person was known. */
    private suspend fun namePerson(block: Block) {
        val identity = block.identityKey ?: return
        val person = block.personKey ?: return
        BlocksTable.update({ (BlocksTable.identityKey eq identity) and BlocksTable.personKey.isNull() }) {
            it[personKey] = person
        }
    }

    private fun isOn(keys: List<String>): Op<Boolean> =
        (BlocksTable.identityKey inList keys) or (BlocksTable.personKey inList keys)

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
            personKey = this[BlocksTable.personKey],
        )
}
