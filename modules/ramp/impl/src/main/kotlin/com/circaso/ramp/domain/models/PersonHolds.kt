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
    /** Set when the person themselves, or an account they were matched with, is barred. */
    val bar: Bar?,
    /** Names these causes of this approval: what staff send back with their decision. */
    val version: String,
    val readAt: Instant,
) {
    /** Staff cleared every cause there is now, and each is still one they may: an account behind it can go missing. */
    val isCleared: Boolean
        get() = causes.isNotEmpty() && causes.all { it.isClearable } && clearance != null && clearance.covers(causes)

    /** Cleared by staff, and nobody behind it is barred. */
    val isHeld: Boolean get() = problem != null && (!isCleared || bar != null)

    /** Why staff can't clear it now, or null. */
    val obstacle: RampError?
        get() =
            when {
                problem == null || (isCleared && bar == null) -> RampError.PersonNotHeld
                bar != null -> RampError.PersonBarred
                causes.isEmpty() || causes.any { !it.isClearable } -> RampError.PersonNotClearable
                else -> null
            }
}

/** Somebody is barred. [account]: whose block it is, null for a merchant refused as a barred person. */
data class Bar(val account: UserId?)

enum class HoldProblem(val code: String) { SEEN_ELSEWHERE("seen_elsewhere"), SUSPECT("suspect") }

/** [cause], with [key] telling it from every other of the same approval, and [other] the account behind it. */
data class HeldCause(val cause: KycCause, val key: String, val other: OtherAccount?) {
    /**
     * Whether an admin may look past it: a possible duplicate, or something merely odd. Never a blocklist, any sign
     * of an attack or a screening hit, an age, or a risk nobody has looked up. Nor a match that doesn't name its
     * session, as another in its place would go unseen, or whose account we can't find, as it may be barred.
     */
    val isClearable: Boolean
        get() {
            val match = cause.match
            val isNamed = match?.isBlocklisted == false && match.sessionId != null && other != null
            return cause.kind in CLEARABLE && cause.isWhole && (match == null || isNamed)
        }

    private companion object {
        val CLEARABLE = setOf(KycCauseKind.DUPLICATE, KycCauseKind.OTHER_IDENTITY, KycCauseKind.SUSPICIOUS)
    }
}

/**
 * An account of ours the person was matched with. [isRecovery]: in a check to recover it, not to verify it.
 * [isSuspended]: a merchant staff suspended, for the admin to weigh.
 */
data class OtherAccount(
    val subject: Subject,
    val isRecovery: Boolean,
    val verifiedAt: Instant?,
    val isBarred: Boolean,
    val isSuspended: Boolean,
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
