package com.circaso.ops

import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.shared.DomainError
import com.circaso.shared.Resource
import java.time.Instant
import java.util.UUID

/** `ops.approvals` in memory, with the rules its conditional updates and its unique index keep. */
class MemoryApprovals(private val staff: MemoryStaff) : ApprovalRepository {
    val rows = linkedMapOf<UUID, Approval>()

    /** Thrown instead of writing how an attempt ended: the process stopping right after the action. */
    var crash: RuntimeException? = null

    private fun waiting(row: Approval, now: Instant) =
        row.stateAt(now) == ApprovalState.OPEN || row.stateAt(now) == ApprovalState.CONFIRMED

    override suspend fun open(draft: (List<Staff>) -> Resource<Approval>): Resource<Approval>? {
        val drafted = draft(staff.rows.values.toList())
        if (drafted is Resource.Success && !write(drafted.data)) return null
        return drafted
    }

    private fun write(approval: Approval): Boolean {
        val now = approval.requested.at
        val same =
            rows.values.filter {
                it.subject.copy(version = now) == approval.subject.copy(version = now) &&
                    (it.state == ApprovalState.OPEN || it.state == ApprovalState.CONFIRMED)
            }
        if (same.any { waiting(it, now) }) return false
        same.forEach { rows[it.id] = it.copy(state = ApprovalState.EXPIRED) }
        rows[approval.id] = approval
        return true
    }

    override suspend fun find(id: UUID) = rows[id]

    override suspend fun list(
        isPending: Boolean,
        now: Instant,
        before: UUID?,
        limit: Int,
    ) = rows.values
        .filter { !isPending || waiting(it, now) }
        .sortedByDescending { it.id }
        .filter { before == null || it.id < before }
        .take(limit)

    override suspend fun confirm(
        id: UUID,
        step: ApprovalStep,
        expiresAt: Instant,
        check: (Approval, List<Staff>) -> DomainError?,
    ): Resource<Approval>? {
        val row = rows[id]?.takeIf { it.stateAt(step.at) == ApprovalState.OPEN } ?: return null
        check(row, staff.rows.values.toList())?.let { return Resource.error(it) }
        val confirmed = row.copy(state = ApprovalState.CONFIRMED, decided = step, expiresAt = expiresAt)
        rows[id] = confirmed
        return Resource.success(confirmed)
    }

    override suspend fun close(
        id: UUID,
        state: ApprovalState,
        step: ApprovalStep,
    ): Approval? =
        rows[id]
            ?.takeIf { it.stateAt(step.at) == ApprovalState.OPEN }
            ?.copy(state = state, decided = step)
            ?.also { rows[id] = it }

    override suspend fun applied(id: UUID, at: Instant): Approval? {
        crash?.let { throw it }
        return rows[id]
            ?.takeIf { it.state == ApprovalState.CONFIRMED || it.state == ApprovalState.FAILED }
            ?.copy(state = ApprovalState.APPLIED, appliedAt = at, errorCode = null)
            ?.also { rows[id] = it }
    }

    override suspend fun notApplied(
        id: UUID,
        errorCode: String,
        isFinal: Boolean,
    ): Approval? =
        rows[id]
            ?.takeIf { it.state == ApprovalState.CONFIRMED }
            ?.let { it.copy(state = if (isFinal) ApprovalState.FAILED else it.state, errorCode = errorCode) }
            ?.also { rows[id] = it }
}
