package com.circaso.ramp.domain.models

import com.circaso.integrations.api.KycCause
import com.circaso.integrations.api.KycCauseKind
import com.circaso.ramp.domain.errors.RampError
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * Why somebody verified can't be named to a payment partner, as their provider says now, and what staff decided about
 * it (2027-01-01). [causes] is empty when nothing holds them.
 */
data class PersonHold(
    val userId: UserId,
    /** The approval it is about: another one is another question. */
    val sessionId: String,
    val approvedAt: Instant?,
    val problem: HoldProblem?,
    val causes: List<HeldCause>,
    /** What was last cleared for this approval, whether or not it covers every cause there is now. */
    val clearance: PersonClearance?,
    /** Somebody barred: the person themselves, or an account they were matched with. */
    val block: Block?,
    /** Names these causes of this approval: what staff send back with their decision. */
    val version: String,
    val readAt: Instant,
) {
    /** Staff cleared every cause there is now. */
    val isCleared: Boolean get() = causes.isNotEmpty() && clearance != null && clearance.covers(causes)

    /** Cleared by staff, and nobody behind it is barred. */
    val isHeld: Boolean get() = problem != null && (!isCleared || block != null)

    /** Why staff can't clear it now, or null. */
    val obstacle: RampError?
        get() =
            when {
                problem == null || (isCleared && block == null) -> RampError.PersonNotHeld
                block != null -> RampError.PersonBarred
                causes.isEmpty() || causes.any { !it.isClearable } -> RampError.PersonNotClearable
                else -> null
            }
}

enum class HoldProblem(val code: String) { SEEN_ELSEWHERE("seen_elsewhere"), SUSPECT("suspect") }

/** [cause], with [key] telling it from every other of the same approval, and [other] the account behind it. */
data class HeldCause(val cause: KycCause, val key: String, val other: OtherAccount?) {
    /**
     * Whether a person may look past it. Never a blocklist, a proven attack or a screening hit, whatever staff think.
     * Nor an age, which looking doesn't change, a risk nobody has looked up, or a match that can't be named exactly:
     * another one in its place would go unseen.
     */
    val isClearable: Boolean
        get() {
            val match = cause.match
            val isNamed = match == null || (match.isBlocklisted == false && (match.subject ?: match.sessionId) != null)
            return cause.kind in CLEARABLE && cause.isWhole && isNamed
        }

    private companion object {
        val CLEARABLE =
            setOf(
                KycCauseKind.DUPLICATE,
                KycCauseKind.OTHER_IDENTITY,
                KycCauseKind.ATTACK_SIGN,
                KycCauseKind.SUSPICIOUS,
            )
    }
}

/** An account of ours the person was matched with. [isRecovery]: in a check to recover it, not to verify it. */
data class OtherAccount(
    val subject: Subject,
    val isRecovery: Boolean,
    val verifiedAt: Instant?,
    val isBarred: Boolean,
)

/** An admin looked at the [causes] (their keys) of one approval and found nothing wrong with them. */
data class PersonClearance(
    val clearanceId: UUID,
    val userId: UserId,
    val sessionId: String,
    val causes: Set<String>,
    val clearedBy: String,
    val clearedAt: Instant,
) {
    /** One cause less is fine; one more, or another, is a new question. */
    fun covers(now: List<HeldCause>): Boolean = now.all { it.key in causes }
}
