package com.circaso.ops.presentation.dto

import kotlinx.serialization.Serializable

/**
 * Asks for the reset of a verification that was verified before: which `environment`, the `updatedAt` it was read at
 * (sent back exactly as it was), and why (3 to 500 characters, never a personal detail).
 */
@Serializable
data class RampVerificationResetApprovalRequest(
    val environment: String,
    val updatedAt: String = "",
    val reason: String = "",
)

/**
 * A decision that takes two ADMINs. `action`: `user.ramp_verification_reset` | `ramp_merchant.verification_reset`.
 * `state`: `OPEN` | `CONFIRMED` (agreed, not known to be done: apply it again) | `APPLIED` | `FAILED` (`errorCode` says
 * why) | `REFUSED` | `WITHDRAWN` | `EXPIRED`. `targetUpdatedAt` is the reading the decision is about. `decidedBy` is
 * who confirmed, refused or withdrew it. `isMine`: the caller asked for it. `path`: `SECOND_ADMIN` (another ADMIN
 * confirms) | `WAIT` (there is no other, so whoever asked does); nobody before `confirmableFrom`. `canConfirm`:
 * `confirm` would accept the caller now; `cannotConfirmReason`: the error it would answer instead. `adminsToldAt`,
 * `ownerToldAt`: when the email service took their emails, which isn't when anybody read them; null: not told.
 */
@Serializable
data class ApprovalDto(
    val approvalId: String,
    val action: String,
    val targetType: String,
    val targetId: String,
    val environment: String,
    val targetUpdatedAt: String,
    val state: String,
    val path: String,
    val confirmableFrom: String,
    val expiresAt: String,
    val isMine: Boolean,
    val canConfirm: Boolean,
    val cannotConfirmReason: String?,
    val adminsToldAt: String?,
    val ownerToldAt: String?,
    val reason: String,
    val requestedBy: String,
    val requestedAt: String,
    val decidedBy: String? = null,
    val decidedAt: String? = null,
    val decisionReason: String? = null,
    val appliedAt: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class ApprovalsResponse(val approvals: List<ApprovalDto>, val nextCursor: String? = null)
