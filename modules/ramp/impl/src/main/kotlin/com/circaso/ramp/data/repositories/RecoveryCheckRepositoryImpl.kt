package com.circaso.ramp.data.repositories

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryReason
import com.circaso.infrastructure.api.Database
import com.circaso.ramp.data.tables.RecoveryChecksTable
import com.circaso.ramp.domain.models.RecoveryCheck
import com.circaso.ramp.domain.models.RecoveryVerdict
import com.circaso.ramp.domain.repositories.RecoveryCheckRepository
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.updateReturning
import java.time.Instant
import java.util.UUID

/**
 * `ramp.recovery_checks`. The attempt limit is part of the statement that takes an attempt, and of the table, so it
 * holds whoever races. Every later write names the session, or the attempt, it is about.
 */
class RecoveryCheckRepositoryImpl(private val database: Database) : RecoveryCheckRepository {
    override suspend fun find(caseId: UUID): RecoveryCheck? =
        database.tx("recovery-checks.find") { one { RecoveryChecksTable.caseId eq caseId } }

    override suspend fun bySession(sessionId: String): RecoveryCheck? =
        database.tx("recovery-checks.by-session") { one { RecoveryChecksTable.sessionId eq sessionId } }

    override suspend fun reserve(
        caseId: UUID,
        account: UserId,
        provider: String,
        at: Instant,
        abandonedBefore: Instant,
    ): RecoveryCheck? =
        database.tx("recovery-checks.reserve") {
            val isFirst =
                RecoveryChecksTable
                    .insertIgnore {
                        it[RecoveryChecksTable.caseId] = caseId
                        it[accountId] = account.value
                        it[answer] = RecoveryAnswer.PENDING.name
                        it[RecoveryChecksTable.provider] = provider
                        it[attempts] = 1
                        it[checkedAt] = at
                        it[createdAt] = at
                        it[updatedAt] = at
                    }.insertedCount > 0
            if (isFirst) {
                one { RecoveryChecksTable.caseId eq caseId }
            } else {
                takeAgain(caseId, account, provider, at) ?: takeOver(caseId, account, provider, at, abandonedBefore)
            }
        }

    /** The next attempt of a check that failed. The old reason stays until the new session is there. */
    private suspend fun takeAgain(
        caseId: UUID,
        account: UserId,
        provider: String,
        at: Instant,
    ): RecoveryCheck? {
        val mayRetry =
            of(caseId, account) and
                (RecoveryChecksTable.answer eq RecoveryAnswer.FAILED.name) and
                (RecoveryChecksTable.attempts less RecoveryCheck.MAX_ATTEMPTS)
        return updated(mayRetry) {
            it[RecoveryChecksTable.attempts] = RecoveryChecksTable.attempts + 1
            it[RecoveryChecksTable.answer] = RecoveryAnswer.PENDING.name
            it[RecoveryChecksTable.provider] = provider
            it[RecoveryChecksTable.sessionId] = null
            it[RecoveryChecksTable.sessionExpiresAt] = null
            it[RecoveryChecksTable.decidedAt] = null
            it[RecoveryChecksTable.updatedAt] = at
        }
    }

    /** The attempt of a caller that stopped before it had a session: already counted. */
    private suspend fun takeOver(
        caseId: UUID,
        account: UserId,
        provider: String,
        at: Instant,
        abandonedBefore: Instant,
    ): RecoveryCheck? {
        val isAbandoned =
            of(caseId, account) and isStarting() and (RecoveryChecksTable.updatedAt less abandonedBefore)
        return updated(isAbandoned) {
            it[RecoveryChecksTable.provider] = provider
            it[RecoveryChecksTable.updatedAt] = at
        }
    }

    override suspend fun attach(
        reserved: RecoveryCheck,
        sessionId: String,
        expiresAt: Instant?,
        at: Instant,
    ): RecoveryCheck? =
        database.tx("recovery-checks.attach") {
            updated(isReservedBy(reserved)) {
                it[RecoveryChecksTable.sessionId] = sessionId
                it[RecoveryChecksTable.sessionExpiresAt] = expiresAt
                it[RecoveryChecksTable.reason] = null
                it[RecoveryChecksTable.checkedAt] = at
                it[RecoveryChecksTable.updatedAt] = at
            }
        }

    override suspend fun release(reserved: RecoveryCheck, at: Instant) {
        database.tx("recovery-checks.release") {
            if (reserved.attempts == 1) {
                RecoveryChecksTable.deleteWhere { isReservedBy(reserved) }
            } else {
                RecoveryChecksTable.update({ isReservedBy(reserved) }) {
                    it[attempts] = reserved.attempts - 1
                    it[answer] = RecoveryAnswer.FAILED.name
                    it[decidedAt] = at
                    it[updatedAt] = at
                }
            }
        }
    }

    override suspend fun replaceSession(
        check: RecoveryCheck,
        sessionId: String,
        expiresAt: Instant?,
        at: Instant,
    ): RecoveryCheck? =
        database.tx("recovery-checks.replace-session") {
            val mayReplace =
                (RecoveryChecksTable.caseId eq check.caseId) and
                    (RecoveryChecksTable.sessionId eq check.sessionId) and
                    (RecoveryChecksTable.answer eq RecoveryAnswer.PENDING.name) and
                    (RecoveryChecksTable.attempts less RecoveryCheck.MAX_ATTEMPTS)
            updated(mayReplace) {
                it[RecoveryChecksTable.attempts] = RecoveryChecksTable.attempts + 1
                it[RecoveryChecksTable.sessionId] = sessionId
                it[RecoveryChecksTable.sessionExpiresAt] = expiresAt
                it[RecoveryChecksTable.updatedAt] = at
            }
        }

    override suspend fun settle(
        caseId: UUID,
        sessionId: String,
        verdict: RecoveryVerdict,
        at: Instant,
    ): RecoveryCheck? =
        database.tx("recovery-checks.settle") {
            val moves =
                (RecoveryChecksTable.caseId eq caseId) and
                    (RecoveryChecksTable.sessionId eq sessionId) and
                    isNot(verdict)
            updated(moves) {
                it[RecoveryChecksTable.answer] = verdict.answer.name
                it[RecoveryChecksTable.reason] = verdict.reason?.code
                it[RecoveryChecksTable.matchedKey] = verdict.matchedKey
                if (verdict.raisesDoubt) it[RecoveryChecksTable.raisedDoubt] = true
                it[RecoveryChecksTable.decidedAt] = at.takeUnless { verdict.answer == RecoveryAnswer.PENDING }
                it[RecoveryChecksTable.checkedAt] = at
                it[RecoveryChecksTable.updatedAt] = at
            }
        }

    override suspend fun touch(caseId: UUID, at: Instant) {
        database.tx("recovery-checks.touch") {
            RecoveryChecksTable.update({ RecoveryChecksTable.caseId eq caseId }) { it[checkedAt] = at }
        }
    }

    override suspend fun open(
        checkedBefore: Instant,
        createdAfter: Instant,
        limit: Int,
    ): List<RecoveryCheck> =
        database.tx("recovery-checks.open") {
            RecoveryChecksTable
                .selectAll()
                .where {
                    (RecoveryChecksTable.answer eq RecoveryAnswer.PENDING.name) and
                        RecoveryChecksTable.sessionId.isNotNull() and
                        (RecoveryChecksTable.checkedAt less checkedBefore) and
                        (RecoveryChecksTable.createdAt greater createdAfter)
                }.orderBy(RecoveryChecksTable.checkedAt to SortOrder.ASC)
                .limit(limit)
                .map { it.toCheck() }
                .toList()
        }

    override suspend fun forgetKeys(decidedBefore: Instant): Int =
        database.tx("recovery-checks.forget-keys") {
            RecoveryChecksTable.update({
                RecoveryChecksTable.matchedKey.isNotNull() and (RecoveryChecksTable.decidedAt less decidedBefore)
            }) { it[matchedKey] = null }
        }

    private suspend fun one(where: () -> Op<Boolean>): RecoveryCheck? =
        RecoveryChecksTable
            .selectAll()
            .where(where)
            .map { it.toCheck() }
            .singleOrNull()

    private suspend fun updated(where: Op<Boolean>, change: (UpdateBuilder<*>) -> Unit): RecoveryCheck? =
        RecoveryChecksTable
            .updateReturning(where = { where }) { change(it) }
            .map { it.toCheck() }
            .singleOrNull()

    private fun of(caseId: UUID, account: UserId): Op<Boolean> =
        (RecoveryChecksTable.caseId eq caseId) and (RecoveryChecksTable.accountId eq account.value)

    private fun isStarting(): Op<Boolean> =
        (RecoveryChecksTable.answer eq RecoveryAnswer.PENDING.name) and RecoveryChecksTable.sessionId.isNull()

    /** Still the very attempt [reserved] took: one taken over since carries a later time. */
    private fun isReservedBy(reserved: RecoveryCheck): Op<Boolean> =
        of(reserved.caseId, reserved.account) and
            isStarting() and
            (RecoveryChecksTable.updatedAt eq reserved.updatedAt)

    private fun isNot(verdict: RecoveryVerdict): Op<Boolean> {
        val otherAnswer = RecoveryChecksTable.answer neq verdict.answer.name
        val reason = verdict.reason?.code
        return if (reason == null) {
            otherAnswer or RecoveryChecksTable.reason.isNotNull()
        } else {
            otherAnswer or RecoveryChecksTable.reason.isNull() or (RecoveryChecksTable.reason neq reason)
        }
    }

    private fun ResultRow.toCheck() =
        RecoveryCheck(
            caseId = this[RecoveryChecksTable.caseId],
            account = UserId(this[RecoveryChecksTable.accountId]),
            answer = RecoveryAnswer.valueOf(this[RecoveryChecksTable.answer]),
            reason = RecoveryReason.of(this[RecoveryChecksTable.reason]),
            provider = this[RecoveryChecksTable.provider],
            sessionId = this[RecoveryChecksTable.sessionId],
            sessionExpiresAt = this[RecoveryChecksTable.sessionExpiresAt],
            attempts = this[RecoveryChecksTable.attempts],
            matchedKey = this[RecoveryChecksTable.matchedKey],
            hasRaisedDoubt = this[RecoveryChecksTable.raisedDoubt],
            checkedAt = this[RecoveryChecksTable.checkedAt],
            decidedAt = this[RecoveryChecksTable.decidedAt],
            createdAt = this[RecoveryChecksTable.createdAt],
            updatedAt = this[RecoveryChecksTable.updatedAt],
        )
}
