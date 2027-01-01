package com.circaso.ops.presentation.mappers

import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.ApprovalPage
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.models.ApprovalView
import com.circaso.ops.presentation.dto.ApprovalDto
import com.circaso.ops.presentation.dto.ApprovalsResponse
import com.circaso.ops.presentation.dto.RampVerificationResetApprovalRequest
import com.circaso.shared.Resource
import com.circaso.shared.flatMap
import com.circaso.shared.map
import java.time.Instant

/** What the request is about; `updatedAt` must be the instant that was read, not a day. */
fun RampVerificationResetApprovalRequest.toSubject(
    action: ApprovalAction,
    targetId: String,
): Resource<ApprovalSubject> =
    rampEnvironment(environment).flatMap { name ->
        readInstant(updatedAt).map { ApprovalSubject(action, targetId, name, it) }
    }

/** `?state=`: the requests waiting for somebody (`PENDING`, the default) or `ALL` of them. */
fun parseIsPending(raw: String?): Resource<Boolean> =
    when (raw?.uppercase()) {
        null, "PENDING" -> Resource.success(true)
        "ALL" -> Resource.success(false)
        else -> malformed("state", "must be PENDING or ALL")
    }

fun ApprovalView.toDto(now: Instant) =
    ApprovalDto(
        approvalId = approval.id.toString(),
        action = approval.subject.action.wire,
        targetType = approval.subject.action.target.wire,
        targetId = approval.subject.targetId,
        environment = approval.subject.environment,
        targetUpdatedAt = approval.subject.version.toString(),
        state = approval.stateAt(now).name,
        path = path.name,
        confirmableFrom = confirmableFrom.toString(),
        expiresAt = approval.expiresAt.toString(),
        isMine = isMine,
        canConfirm = objection == null,
        cannotConfirmReason = objection?.code,
        adminsToldAt = approval.notices.adminsToldAt?.toString(),
        ownerToldAt = approval.notices.ownerToldAt?.toString(),
        reason = approval.requested.reason,
        requestedBy = approval.requested.email,
        requestedAt = approval.requested.at.toString(),
        decidedBy = approval.decided?.email,
        decidedAt = approval.decided?.at?.toString(),
        decisionReason = approval.decided?.reason,
        appliedAt = approval.appliedAt?.toString(),
        errorCode = approval.errorCode,
    )

fun ApprovalPage.toResponse(now: Instant) = ApprovalsResponse(items.map { it.toDto(now) }, nextCursor)
