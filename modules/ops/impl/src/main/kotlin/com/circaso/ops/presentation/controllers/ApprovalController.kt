package com.circaso.ops.presentation.controllers

import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.ApprovalView
import com.circaso.ops.domain.models.Permission
import com.circaso.ops.domain.support.OpsSettings
import com.circaso.ops.presentation.dto.ApprovalDto
import com.circaso.ops.presentation.dto.ApprovalsResponse
import com.circaso.ops.presentation.dto.RampVerificationResetApprovalRequest
import com.circaso.ops.presentation.dto.ReasonRequest
import com.circaso.ops.presentation.mappers.FORBIDDEN
import com.circaso.ops.presentation.mappers.MALFORMED
import com.circaso.ops.presentation.mappers.PAGED
import com.circaso.ops.presentation.mappers.TAG_APPROVALS
import com.circaso.ops.presentation.mappers.actor
import com.circaso.ops.presentation.mappers.pageLimit
import com.circaso.ops.presentation.mappers.parseIsPending
import com.circaso.ops.presentation.mappers.parseMerchantId
import com.circaso.ops.presentation.mappers.parseUserId
import com.circaso.ops.presentation.mappers.parseUuid
import com.circaso.ops.presentation.mappers.query
import com.circaso.ops.presentation.mappers.roles
import com.circaso.ops.presentation.mappers.toDto
import com.circaso.ops.presentation.mappers.toResponse
import com.circaso.ops.presentation.mappers.toSubject
import com.circaso.ops.presentation.services.ApprovalService
import com.circaso.shared.Resource
import com.circaso.shared.flatMap
import com.circaso.shared.map
import com.circaso.web.NoBody
import com.circaso.web.docs
import com.circaso.web.respondDefault
import com.circaso.web.staffOnly
import com.circaso.web.toDefaultResponse
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.time.Clock

private const val REASON = "ops.reason_required"
private const val NOT_FOUND = "ops.approval_not_found"
private const val CLOSED = "ops.approval_closed"
private const val NOT_ELIGIBLE = "ops.approver_not_eligible"
private const val VERIFICATION_HELD = "ramp.verification_held"
private const val VERIFICATION_CHANGED = "ramp.verification_changed"
private const val ADMINS_CHANGED = "ops.admins_changed_recently"
private const val ASKS =
    "Asks for the reset of a verification whose `resetNeedsApproval` is true: the account was verified before, and a " +
        "reset hands it to whoever verifies next. Nothing is reset until the answered approval is confirmed. `path` " +
        "says by whom: `SECOND_ADMIN`, another ADMIN, within 24 hours; `WAIT`, yourself, there being no other, from " +
        "`confirmableFrom` (48 hours after the ADMINs were told) until `expiresAt`. `updatedAt` is the " +
        "verification's own, sent back exactly as it was read: when it moves before the confirmation, nothing is " +
        "reset. Only ADMINs who joined, and whose role or access last changed, at least 7 days ago ask or confirm; " +
        "while a colleague changed more recently and there is no other, nobody can (`$ADMINS_CHANGED`). Every ADMIN " +
        "and the account's owner are told by email: `adminsToldAt` and `ownerToldAt` say when the email service took " +
        "it, null when it hasn't. A `WAIT` is 7 days instead of 48 hours until the ADMINs are told. Audited."

/**
 * Decisions that take two ADMINs, or a wait where there is only one (2027-01-01): the routes that ask for one, and the
 * ones that decide it.
 */
fun Route.approvalController(
    approvals: ApprovalService,
    settings: OpsSettings,
    clock: Clock,
) {
    route("/ops/ramp") {
        staffOnly(Permission.APPROVALS_MANAGE.roles) {
            resetRequests(approvals, clock)
        }
    }
    route("/ops/approvals") {
        staffOnly(Permission.APPROVALS_MANAGE.roles) {
            approvalList(approvals, settings, clock)
            route("{approvalId}") {
                confirming(approvals, clock)
                closing(approvals, clock)
            }
        }
    }
}

private fun Route.resetRequests(approvals: ApprovalService, clock: Clock) {
    post("users/{userId}/verification/reset-request") {
        val request = call.receive<RampVerificationResetApprovalRequest>()
        val subject =
            parseUserId(call.parameters["userId"]).flatMap {
                request.toSubject(ApprovalAction.RESET_USER_VERIFICATION, it.toString())
            }
        call.answer(subject.flatMap { approvals.request(call.actor(), it, request.reason) }, clock)
    }.docs<RampVerificationResetApprovalRequest, ApprovalDto>(
        "OPS · Ask for the reset of a user who was verified before",
        TAG_APPROVALS,
        requestErrors(),
        notes = "${roles("ADMIN")} $ASKS",
    )

    post("merchants/{merchantId}/verification/reset-request") {
        val request = call.receive<RampVerificationResetApprovalRequest>()
        val subject =
            parseMerchantId(call.parameters["merchantId"]).flatMap {
                request.toSubject(ApprovalAction.RESET_MERCHANT_VERIFICATION, it.toString())
            }
        call.answer(subject.flatMap { approvals.request(call.actor(), it, request.reason) }, clock)
    }.docs<RampVerificationResetApprovalRequest, ApprovalDto>(
        "OPS · Ask for the reset of a merchant who was verified before",
        TAG_APPROVALS,
        requestErrors() + "ramp.merchant_not_found",
        notes = "${roles("ADMIN")} $ASKS",
    )
}

private fun requestErrors() =
    listOf(
        REASON,
        NOT_ELIGIBLE,
        ADMINS_CHANGED,
        "ops.approval_exists",
        VERIFICATION_HELD,
        VERIFICATION_CHANGED,
        "ramp.verification_approval_not_needed",
        MALFORMED,
        FORBIDDEN,
    )

private fun Route.approvalList(
    approvals: ApprovalService,
    settings: OpsSettings,
    clock: Clock,
) {
    get {
        val result =
            call.pageLimit(settings).flatMap { limit ->
                parseIsPending(call.query("state")).flatMap { isPending ->
                    val cursor = call.query("cursor")
                    val before = cursor?.let { parseUuid(it, "cursor") } ?: Resource.success(null)
                    before.flatMap { approvals.list(call.actor(), isPending, it, limit) }
                }
            }
        call.respondDefault(result.toDefaultResponse { it.toResponse(clock.instant()) })
    }.docs<NoBody, ApprovalsResponse>(
        "OPS · The decisions waiting for a second ADMIN",
        TAG_APPROVALS,
        listOf(MALFORMED, FORBIDDEN),
        notes =
            "${roles("ADMIN")} Newest first. `?state=PENDING` (the default): waiting to be confirmed (`OPEN`), or " +
                "confirmed and not known to be done (`CONFIRMED`). `?state=ALL`: the settled ones too. $PAGED",
    )
}

private fun Route.confirming(approvals: ApprovalService, clock: Clock) {
    post("confirm") {
        val request = call.receive<ReasonRequest>()
        val id = parseUuid(call.parameters["approvalId"], "approvalId")
        call.answer(id.flatMap { approvals.confirm(call.actor(), it, request.reason) }, clock)
    }.docs<ReasonRequest, ApprovalDto>(
        "OPS · Confirm a request, and do it",
        TAG_APPROVALS,
        listOf(
            REASON,
            NOT_FOUND,
            CLOSED,
            "ops.approval_other_admin_required",
            "ops.approval_too_early",
            ADMINS_CHANGED,
            NOT_ELIGIBLE,
            "ops.approval_requester_gone",
            MALFORMED,
            FORBIDDEN,
        ),
        notes =
            "${roles("ADMIN")} By another ADMIN than the one who asked; by the same one only when there is no other, " +
                "from `confirmableFrom`. Decided again now, with the staff list locked: `canConfirm` says whether " +
                "you may, `cannotConfirmReason` why not. Look at the account in Didit yourself first. Read `state` " +
                "in the answer. `APPLIED`: done. " +
                "`FAILED`: nothing was done, `errorCode` says why (`ramp.verification_changed`: it moved since the " +
                "request; ask again if it is still wanted). `CONFIRMED`: agreed but not known to be done; call " +
                "`apply`. Audited, as is the reset.",
    )

    post("apply") {
        val id = parseUuid(call.parameters["approvalId"], "approvalId")
        call.answer(id.flatMap { approvals.apply(call.actor(), it) }, clock)
    }.docs<NoBody, ApprovalDto>(
        "OPS · Apply a confirmed request again",
        TAG_APPROVALS,
        listOf(NOT_FOUND, "ops.approval_not_confirmed", MALFORMED, FORBIDDEN),
        notes =
            "${roles("ADMIN")} For a request that stayed `CONFIRMED`, by any ADMIN, for 24 hours after it was " +
                "confirmed. Safe to repeat: the reset acts only on the verification that was read, and an `APPLIED` " +
                "one is answered as it is. `FAILED` with `ops.approval_requester_gone` when somebody who " +
                "agreed is no longer an ADMIN.",
    )
}

private fun Route.closing(approvals: ApprovalService, clock: Clock) {
    post("refuse") {
        val request = call.receive<ReasonRequest>()
        val id = parseUuid(call.parameters["approvalId"], "approvalId")
        call.answer(id.flatMap { approvals.refuse(call.actor(), it, request.reason) }, clock)
    }.docs<ReasonRequest, ApprovalDto>(
        "OPS · Refuse another ADMIN's request",
        TAG_APPROVALS,
        listOf(REASON, NOT_FOUND, CLOSED, "ops.approval_own", MALFORMED, FORBIDDEN),
        notes = "${roles("ADMIN")} Nothing is done. Only while it is `OPEN`. Audited.",
    )

    post("withdraw") {
        val request = call.receive<ReasonRequest>()
        val id = parseUuid(call.parameters["approvalId"], "approvalId")
        call.answer(id.flatMap { approvals.withdraw(call.actor(), it, request.reason) }, clock)
    }.docs<ReasonRequest, ApprovalDto>(
        "OPS · Withdraw your own request",
        TAG_APPROVALS,
        listOf(REASON, NOT_FOUND, CLOSED, "ops.approval_not_yours", MALFORMED, FORBIDDEN),
        notes = "${roles("ADMIN")} Only while it is `OPEN`. Audited.",
    )
}

private suspend fun ApplicationCall.answer(result: Resource<ApprovalView>, clock: Clock) {
    respondDefault(result.toDefaultResponse { it.toDto(clock.instant()) })
}
