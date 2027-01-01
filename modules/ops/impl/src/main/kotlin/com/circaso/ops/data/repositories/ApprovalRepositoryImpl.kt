package com.circaso.ops.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.ops.data.tables.ApprovalNoticesTable
import com.circaso.ops.data.tables.ApprovalsTable
import com.circaso.ops.data.tables.StaffTable
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.ApprovalNotices
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.shared.DomainError
import com.circaso.shared.Resource
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.andWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.updateReturning
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID

/** `ops.approvals`. A row whose action this build doesn't know (written by a newer one) is left out, not guessed at. */
class ApprovalRepositoryImpl(private val database: Database) : ApprovalRepository {
    override suspend fun open(draft: (List<Staff>) -> Resource<Approval>): Resource<Approval>? =
        database.tx("approvals.open") {
            when (val drafted = draft(lockedStaff())) {
                is Resource.Error -> drafted
                is Resource.Success -> drafted.takeIf { insert(it.data) }
            }
        }

    /** Whether it was written: one waiting request per action and target, settled by the unique index. */
    private suspend fun insert(approval: Approval): Boolean {
        val subject = approval.subject
        // One past its time still holds the target's place in the index until it is written so.
        ApprovalsTable.update({
            (ApprovalsTable.action eq subject.action.wire) and
                (ApprovalsTable.targetId eq subject.targetId) and
                (ApprovalsTable.environment eq subject.environment) and
                (ApprovalsTable.state inList PENDING) and
                (ApprovalsTable.expiresAt lessEq approval.requested.at)
        }) { it[state] = ApprovalState.EXPIRED.name }
        val inserted =
            ApprovalsTable.insertIgnore {
                it[approvalId] = approval.id
                it[action] = subject.action.wire
                it[targetType] = subject.action.target.wire
                it[targetId] = subject.targetId
                it[environment] = subject.environment
                it[targetVersion] = subject.version
                it[reason] = approval.requested.reason
                it[requestedBy] = approval.requested.staffId
                it[requestedByEmail] = approval.requested.email
                it[requestedAt] = approval.requested.at
                it[waitsUntil] = approval.waitsUntil
                it[expiresAt] = approval.expiresAt
                it[state] = approval.state.name
                it[noticeDueAt] = approval.requested.at
            }
        return inserted.insertedCount > 0
    }

    /**
     * Every row, shared: nobody's role or access changes until this decision is written. Only a new row isn't held
     * back, and it can't matter: nobody added now is eligible for days.
     */
    private suspend fun lockedStaff(): List<Staff> =
        StaffTable
            .selectAll()
            .orderBy(StaffTable.staffId)
            .forUpdate(ForUpdateOption.PostgreSQL.ForShare())
            .map { it.toStaff() }
            .toList()

    override suspend fun find(id: UUID): Approval? =
        database.tx("approvals.find") {
            ApprovalsTable
                .selectAll()
                .where { ApprovalsTable.approvalId eq id }
                .map { it.toApproval() }
                .singleOrNull()
        }

    override suspend fun list(
        isPending: Boolean,
        now: Instant,
        before: UUID?,
        limit: Int,
    ): List<Approval> =
        database.tx("approvals.list") {
            val query = ApprovalsTable.selectAll()
            if (isPending) {
                query.andWhere { (ApprovalsTable.state inList PENDING) and (ApprovalsTable.expiresAt greater now) }
            }
            if (before != null) query.andWhere { ApprovalsTable.approvalId less before }
            query
                .orderBy(ApprovalsTable.approvalId to SortOrder.DESC)
                .limit(limit)
                .mapNotNull { it.toApproval() }
                .toList()
        }

    override suspend fun confirm(
        id: UUID,
        step: ApprovalStep,
        expiresAt: Instant,
        check: (Approval, List<Staff>) -> DomainError?,
    ): Resource<Approval>? =
        database.tx("approvals.confirm") {
            val row =
                ApprovalsTable
                    .selectAll()
                    .where { open(id, step.at) }
                    .forUpdate()
                    .map { it.toApproval() }
                    .singleOrNull()
            val objection = row?.let { check(it, lockedStaff()) }
            when {
                row == null -> {
                    null
                }

                objection != null -> {
                    Resource.error(objection)
                }

                else -> {
                    change(open(id, step.at)) {
                        it[state] = ApprovalState.CONFIRMED.name
                        it[ApprovalsTable.expiresAt] = expiresAt
                        it.decided(step)
                    }?.let { Resource.success(it) }
                }
            }
        }

    override suspend fun close(
        id: UUID,
        state: ApprovalState,
        step: ApprovalStep,
    ): Approval? =
        database.tx("approvals.close") {
            change(open(id, step.at)) {
                it[ApprovalsTable.state] = state.name
                it.decided(step)
            }
        }

    override suspend fun applied(id: UUID, at: Instant): Approval? =
        database.tx("approvals.applied") {
            val attempted = listOf(ApprovalState.CONFIRMED.name, ApprovalState.FAILED.name)
            change((ApprovalsTable.approvalId eq id) and (ApprovalsTable.state inList attempted)) {
                it[state] = ApprovalState.APPLIED.name
                it[appliedAt] = at
                it[errorCode] = null
            }
        }

    override suspend fun notApplied(
        id: UUID,
        errorCode: String,
        isFinal: Boolean,
    ): Approval? =
        database.tx("approvals.not-applied") {
            change((ApprovalsTable.approvalId eq id) and (ApprovalsTable.state eq ApprovalState.CONFIRMED.name)) {
                if (isFinal) it[state] = ApprovalState.FAILED.name
                it[ApprovalsTable.errorCode] = errorCode
            }
        }

    override suspend fun untold(now: Instant, limit: Int): List<Approval> =
        database.tx("approvals.untold") {
            ApprovalsTable
                .selectAll()
                .where { isUntold(now) }
                .orderBy(ApprovalsTable.noticeDueAt)
                .limit(limit)
                .mapNotNull { it.toApproval() }
                .toList()
        }

    override suspend fun claimNotices(
        id: UUID,
        now: Instant,
        announcedFrom: Instant,
        nextAt: Instant,
    ): Approval? =
        database.tx("approvals.claim-notices") {
            change((ApprovalsTable.approvalId eq id) and isUntold(now)) {
                it[ApprovalsTable.announcedFrom] = announcedFrom
                it[noticeDueAt] = nextAt
            }
        }

    override suspend fun adminsTold(told: Approval, at: Instant): Approval? =
        database.tx("approvals.admins-told") {
            val isThisTry =
                ApprovalsTable.adminsToldAt.isNull() and
                    (ApprovalsTable.announcedFrom eq told.notices.announcedFrom)
            change(open(told.id, at) and isThisTry) {
                it[adminsToldAt] = at
                it[waitsUntil] = told.waitsUntil
                it[expiresAt] = told.expiresAt
            }
        }

    override suspend fun ownerTold(id: UUID, at: Instant): Approval? =
        database.tx("approvals.owner-told") {
            change((ApprovalsTable.approvalId eq id) and ApprovalsTable.ownerToldAt.isNull()) { it[ownerToldAt] = at }
        }

    override suspend fun adminsAnnounced(id: UUID): Map<UUID, Instant> =
        database.tx("approvals.admins-announced") {
            ApprovalNoticesTable
                .selectAll()
                .where { ApprovalNoticesTable.approvalId eq id }
                .map { it[ApprovalNoticesTable.staffId] to it[ApprovalNoticesTable.announcedFrom] }
                .toList()
                .toMap()
        }

    override suspend fun adminAnnounced(
        id: UUID,
        staffId: UUID,
        from: Instant,
    ) {
        database.tx("approvals.admin-announced") {
            ApprovalNoticesTable.upsert {
                it[approvalId] = id
                it[ApprovalNoticesTable.staffId] = staffId
                it[announcedFrom] = from
            }
        }
    }

    private fun isUntold(now: Instant): Op<Boolean> =
        (ApprovalsTable.state eq ApprovalState.OPEN.name) and
            (ApprovalsTable.expiresAt greater now) and
            (ApprovalsTable.noticeDueAt lessEq now) and
            (ApprovalsTable.adminsToldAt.isNull() or ApprovalsTable.ownerToldAt.isNull())

    private fun open(id: UUID, now: Instant): Op<Boolean> =
        (ApprovalsTable.approvalId eq id) and
            (ApprovalsTable.state eq ApprovalState.OPEN.name) and
            (ApprovalsTable.expiresAt greater now)

    private suspend fun change(where: Op<Boolean>, body: ApprovalsTable.(UpdateBuilder<*>) -> Unit): Approval? =
        ApprovalsTable
            .updateReturning(where = { where }) { body(it) }
            .map { it.toApproval() }
            .singleOrNull()

    private fun UpdateBuilder<*>.decided(step: ApprovalStep) {
        this[ApprovalsTable.decidedBy] = step.staffId
        this[ApprovalsTable.decidedByEmail] = step.email
        this[ApprovalsTable.decidedAt] = step.at
        this[ApprovalsTable.decisionReason] = step.reason
    }

    private fun ResultRow.toApproval(): Approval? {
        val action = ApprovalAction.parse(this[ApprovalsTable.action]) ?: return null
        return Approval(
            id = this[ApprovalsTable.approvalId],
            subject =
                ApprovalSubject(
                    action = action,
                    targetId = this[ApprovalsTable.targetId],
                    environment = this[ApprovalsTable.environment],
                    version = this[ApprovalsTable.targetVersion],
                ),
            requested =
                ApprovalStep(
                    staffId = this[ApprovalsTable.requestedBy],
                    email = this[ApprovalsTable.requestedByEmail],
                    at = this[ApprovalsTable.requestedAt],
                    reason = this[ApprovalsTable.reason],
                ),
            waitsUntil = this[ApprovalsTable.waitsUntil],
            expiresAt = this[ApprovalsTable.expiresAt],
            state = ApprovalState.valueOf(this[ApprovalsTable.state]),
            decided = decided(),
            appliedAt = this[ApprovalsTable.appliedAt],
            errorCode = this[ApprovalsTable.errorCode],
            notices =
                ApprovalNotices(
                    announcedFrom = this[ApprovalsTable.announcedFrom],
                    adminsToldAt = this[ApprovalsTable.adminsToldAt],
                    ownerToldAt = this[ApprovalsTable.ownerToldAt],
                ),
        )
    }

    private fun ResultRow.decided(): ApprovalStep? {
        val by = this[ApprovalsTable.decidedBy] ?: return null
        return ApprovalStep(
            staffId = by,
            email = this[ApprovalsTable.decidedByEmail].orEmpty(),
            at = this[ApprovalsTable.decidedAt] ?: return null,
            reason = this[ApprovalsTable.decisionReason].orEmpty(),
        )
    }

    private companion object {
        val PENDING = listOf(ApprovalState.OPEN.name, ApprovalState.CONFIRMED.name)
    }
}

/** At ERROR, the level for the people on call: the wait is only worth something when somebody hears of it. */
class LoggedApprovalAlerts : ApprovalAlerts {
    private val log = LoggerFactory.getLogger(LoggedApprovalAlerts::class.java)

    override fun waitsForItsRequester(approval: Approval) {
        log.error(
            "approval waits for its own requester, there is no other admin: approval={} action={} confirmableFrom={}",
            approval.id,
            approval.subject.action.wire,
            approval.waitsUntil,
        )
    }

    override fun notApplied(approval: Approval, error: String) {
        log.warn("approval confirmed but not known to be done: approval={} error={}", approval.id, error)
    }

    override fun adminsNotTold(approval: Approval, error: String) {
        log.error("approval not announced to every admin: approval={} error={}", approval.id, error)
    }

    override fun ownerNotTold(approval: Approval, error: String) {
        log.warn("approval not announced to the account's owner: approval={} error={}", approval.id, error)
    }
}
