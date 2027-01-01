package com.circaso.ops.domain.models

import com.circaso.shared.DomainError
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * What takes two ADMINs. [audit] is the action's own audit line, on its target, written when it is applied; [validity]
 * is how long a request may wait for the second admin.
 */
enum class ApprovalAction(val audit: AuditAction, val validity: Duration) {
    RESET_USER_VERIFICATION(AuditAction.RAMP_VERIFICATION_RESET, Duration.ofHours(24)),
    RESET_MERCHANT_VERIFICATION(AuditAction.RAMP_MERCHANT_VERIFICATION_RESET, Duration.ofHours(24)),
    ;

    val wire: String get() = audit.wire
    val target: AuditTarget get() = audit.target

    companion object {
        fun parse(raw: String): ApprovalAction? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ApprovalState {
    /** Asked for by one ADMIN, waiting for another. */
    OPEN,

    /** Two ADMINs agreed, and the action isn't known to be done: it can be applied again. */
    CONFIRMED,
    APPLIED,

    /** Confirmed, but the action was refused: its target had moved, or one of the two is no longer an ADMIN. */
    FAILED,
    REFUSED,
    WITHDRAWN,
    EXPIRED,
}

/** What an approval is about: one reading of one target. */
data class ApprovalSubject(
    val action: ApprovalAction,
    val targetId: String,
    val environment: String,
    /** The target's `updatedAt` as the requester read it; the action is refused when it moved since. */
    val version: Instant,
)

/** Who took a step, when and why. */
data class ApprovalStep(
    val staffId: UUID,
    val email: String,
    val at: Instant,
    val reason: String,
) {
    override fun toString(): String = "ApprovalStep($staffId, $at)"
}

/**
 * Who was told of a request by email, meaning that the email service took it: not that anybody read it. [announcedFrom]
 * is the time the emails give as the earliest it can be confirmed; null before the first try.
 */
data class ApprovalNotices(
    val announcedFrom: Instant? = null,
    val adminsToldAt: Instant? = null,
    val ownerToldAt: Instant? = null,
)

/**
 * A decision that takes two ADMINs, or a single one twice with a wait between: [requested] by one, [decided]
 * (confirmed, refused or withdrawn) later.
 */
data class Approval(
    val id: UUID,
    val subject: ApprovalSubject,
    val requested: ApprovalStep,
    /**
     * Asked for by the only ADMIN there was: nobody confirms it before this, and then they may themselves, unless
     * there is another by then. Null: another ADMIN confirms, at once. It is set once more when the ADMINs were told
     * ([ApprovalNotices.adminsToldAt]), to the time their email says, and never moves after that.
     */
    val waitsUntil: Instant?,
    /** Until when it can be confirmed, and once confirmed, applied. */
    val expiresAt: Instant,
    val state: ApprovalState,
    val decided: ApprovalStep?,
    val appliedAt: Instant?,
    /** Why a confirmed request failed, or why it isn't applied yet. */
    val errorCode: String?,
    val notices: ApprovalNotices = ApprovalNotices(),
) {
    /** Nothing runs at the expiry: a request past it is simply over, and is written so when the next one is made. */
    fun stateAt(now: Instant): ApprovalState {
        val isPending = state == ApprovalState.OPEN || state == ApprovalState.CONFIRMED
        return if (isPending && !expiresAt.isAfter(now)) ApprovalState.EXPIRED else state
    }

    /** The same person under two staff ids (moved between the staff list and the server's settings) is one person. */
    fun isRequestedBy(actor: Actor): Boolean = requested.staffId == actor.staffId || requested.email == actor.email
}

/** Who confirms a request: another ADMIN, or the one who asked, there being no other. */
enum class ApprovalPath { SECOND_ADMIN, WAIT }

/** An approval as one staff member sees it now. */
data class ApprovalView(
    val approval: Approval,
    val path: ApprovalPath,
    val confirmableFrom: Instant,
    val isMine: Boolean,
    /** Why the viewer's confirmation would be refused at this moment, as the code it would answer; null: accepted. */
    val objection: DomainError?,
)

data class ApprovalPage(val items: List<ApprovalView>, val nextCursor: String?)
