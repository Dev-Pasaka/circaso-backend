package com.circaso.ramp.domain.models

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryReason
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * One recovery case's identity check (`ramp.recovery_checks`). It is about a case, not an account: it never becomes
 * a [Verification] and holds no key but [matchedKey]. The provider's link is never on it.
 */
data class RecoveryCheck(
    val caseId: UUID,
    /** The account asked for. */
    val account: UserId,
    val answer: RecoveryAnswer,
    val reason: RecoveryReason?,
    val provider: String,
    /** Null while a session is being started. */
    val sessionId: String?,
    val sessionExpiresAt: Instant?,
    /** Sessions started, this one included. */
    val attempts: Int,
    /** With [RecoveryAnswer.SAME]: the account's own key the person matched. Forgotten a while after the answer. */
    val matchedKey: String?,
    /** Some reading of the case showed somebody else, or couldn't tell. Never taken back, however the case ended. */
    val hasRaisedDoubt: Boolean,
    val checkedAt: Instant,
    val decidedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    /** What the provider is told and echoes back: the case, never the account. */
    val reference: String get() = referenceOf(caseId)

    val isOpen: Boolean get() = answer == RecoveryAnswer.PENDING

    /** No further session may be started for the case. */
    val isLast: Boolean get() = attempts >= MAX_ATTEMPTS

    /**
     * Whether the case is over and nothing in it spoke against its being the owner: they passed, or simply failed
     * (a blurred photo, an expired ID, time running out).
     */
    val endedWithoutDoubt: Boolean
        get() = !hasRaisedDoubt && (answer == RecoveryAnswer.SAME || answer == RecoveryAnswer.FAILED)

    override fun toString(): String = "RecoveryCheck($caseId, $answer)"

    companion object {
        const val MAX_ATTEMPTS = 3

        private const val REFERENCE = "recovery:"

        fun referenceOf(caseId: UUID): String = "$REFERENCE$caseId"

        /** The case a reference names, or null when it isn't one of ours. */
        fun caseOf(reference: String): UUID? =
            reference
                .takeIf { it.startsWith(REFERENCE) }
                ?.let { runCatching { UUID.fromString(it.removePrefix(REFERENCE)) }.getOrNull() }
    }
}

/** What a check's session came to. */
data class RecoveryVerdict(
    val answer: RecoveryAnswer,
    val reason: RecoveryReason? = null,
    val matchedKey: String? = null,
) {
    /** Somebody else, perhaps: another person, an unclear answer, or a face or a name the provider wouldn't pass. */
    val raisesDoubt: Boolean
        get() =
            answer == RecoveryAnswer.DIFFERENT ||
                answer == RecoveryAnswer.UNSURE ||
                reason == RecoveryReason.FACE_MATCH ||
                reason == RecoveryReason.NOT_APPROVED

    override fun toString(): String = "RecoveryVerdict($answer, $reason)"
}
