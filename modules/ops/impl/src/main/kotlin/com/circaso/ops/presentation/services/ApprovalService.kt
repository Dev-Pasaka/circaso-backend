package com.circaso.ops.presentation.services

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.ApprovalPage
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.models.ApprovalView
import com.circaso.ops.domain.usecases.ApplyApproval
import com.circaso.ops.domain.usecases.ConfirmApproval
import com.circaso.ops.domain.usecases.ListApprovals
import com.circaso.ops.domain.usecases.RefuseApproval
import com.circaso.ops.domain.usecases.RequestApproval
import com.circaso.ops.domain.usecases.TellOfApprovals
import com.circaso.ops.domain.usecases.WithdrawApproval
import com.circaso.shared.Resource
import java.util.UUID

/** Decisions that take two ADMINs, or a wait where there is only one (2027-01-01). */
class ApprovalService(
    private val listApprovals: ListApprovals,
    private val requestApproval: RequestApproval,
    private val confirmApproval: ConfirmApproval,
    private val applyApproval: ApplyApproval,
    private val refuseApproval: RefuseApproval,
    private val withdrawApproval: WithdrawApproval,
    private val tellOfApprovals: TellOfApprovals,
) {
    suspend fun list(
        viewer: Actor,
        isPending: Boolean,
        before: UUID?,
        limit: Int,
    ): Resource<ApprovalPage> = listApprovals(viewer, isPending, before, limit)

    suspend fun request(
        actor: Actor,
        subject: ApprovalSubject,
        reason: String,
    ): Resource<ApprovalView> = requestApproval(actor, subject, reason)

    suspend fun confirm(
        actor: Actor,
        id: UUID,
        reason: String,
    ): Resource<ApprovalView> = confirmApproval(actor, id, reason)

    suspend fun apply(actor: Actor, id: UUID): Resource<ApprovalView> = applyApproval(actor, id)

    suspend fun refuse(
        actor: Actor,
        id: UUID,
        reason: String,
    ): Resource<ApprovalView> = refuseApproval(actor, id, reason)

    suspend fun withdraw(
        actor: Actor,
        id: UUID,
        reason: String,
    ): Resource<ApprovalView> = withdrawApproval(actor, id, reason)

    /** `ops.approval-notices`: the emails that couldn't be sent when the request was made. */
    suspend fun tell(): Resource<Int> = tellOfApprovals()
}
