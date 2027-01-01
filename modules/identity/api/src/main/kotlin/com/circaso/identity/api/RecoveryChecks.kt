package com.circaso.identity.api

import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * Implemented by the ramp, wired in `app` (account recovery, 2026-12-31): is the person asking for an account back its
 * owner? Identity runs the recovery case, but who an account was verified as is the ramp's, and the ramp sits above
 * identity, so identity asks through this instead of depending on it.
 *
 * A check says whether two people are the same, and nothing else: it verifies nobody, changes no verification and
 * lifts no block. No name, number, document or photo ever comes out of it.
 */
interface RecoveryChecks {
    /** Whether [account] was ever verified for real, so there is a person to compare with (an expired ID counts). */
    suspend fun canBeChecked(account: UserId): Boolean

    /**
     * Starts the case's check, or hands back the open one: the link is asked for again each time and never kept. A
     * check that failed may be started again, three in all. An error carries the ramp's own code:
     * `ramp.kyc_not_configured`, `ramp.kyc_unavailable`, `ramp.recovery_nothing_to_compare`,
     * `ramp.recovery_attempts_exceeded` or, when there is nothing to start because the person has finished,
     * `ramp.recovery_check_closed`.
     */
    suspend fun start(caseId: UUID, account: UserId): Resource<RecoveryCheckLink>

    /** Where the case's check stands, asking the provider while it is open; null when none was started. */
    suspend fun result(caseId: UUID): RecoveryCheckResult?

    /**
     * Asked again just before the account changes hands: the provider still gives [RecoveryAnswer.SAME], and the
     * account is still the person it was matched with. False too when the provider can't be asked, so ask again later.
     * Always false for a case whose answer is [RecoveryAnswer.UNSURE], whatever staff decided about it.
     */
    suspend fun stillMatches(caseId: UUID): Boolean
}

/** The open check, for the provider's SDK ([token]) or its hosted page ([url]). Never stored or logged. */
class RecoveryCheckLink(val token: String?, val url: String?, val expiresAt: Instant?) {
    override fun toString(): String = "RecoveryCheckLink(***)"
}

enum class RecoveryAnswer {
    /** The person hasn't finished, or the provider hasn't decided. */
    PENDING,

    /** The account's owner, by every proof asked for. */
    SAME,

    /** Somebody else: the request can only be refused. */
    DIFFERENT,

    /** Approved, but something is missing or unclear. Never to be treated as [SAME] without an admin's own look. */
    UNSURE,

    /** The check itself wasn't passed or finished: another may be started, while any are left. */
    FAILED,
}

/** Why an answer is what it is, for staff. Our own words, and nothing about the person. */
enum class RecoveryReason(val code: String) {
    // UNSURE

    /** The account's verification is gone (staff reset it since the check began). */
    NOTHING_TO_COMPARE("nothing_to_compare"),

    /** The provider didn't say whose check it was, or a document, liveness or face result is missing. */
    CHECKS_INCOMPLETE("checks_incomplete"),
    DOCUMENT_UNREADABLE("document_unreadable"),

    /** Another document than the account's, and no ID number on one of the two to compare. */
    NOT_COMPARABLE("not_comparable"),

    /** The same document, read with another ID number. */
    KEYS_DISAGREE("keys_disagree"),

    /** The provider doubts something it read. */
    DOCUMENT_DOUBTED("document_doubted"),

    /** The provider knows the person from somebody else's account, from a blocklist, or may not have named them all. */
    KNOWN_ELSEWHERE("known_elsewhere"),

    /** The number or the document fits, but the face isn't linked to the check the account was verified with. */
    FACE_NOT_LINKED("face_not_linked"),

    // FAILED
    DOCUMENT("document"),
    DOCUMENT_EXPIRED("document_expired"),
    LIVENESS("liveness"),
    FACE_MATCH("face_match"),

    /** A screening hit: never named to the person. */
    NOT_APPROVED("not_approved"),
    DECLINED("declined"),
    SESSION_EXPIRED("session_expired"),
    ;

    companion object {
        fun of(code: String?): RecoveryReason? = entries.firstOrNull { it.code == code }
    }
}

/** [reason] is set for [RecoveryAnswer.UNSURE] and [RecoveryAnswer.FAILED]. */
data class RecoveryCheckResult(val answer: RecoveryAnswer, val reason: RecoveryReason?, val flags: RecoveryFlags)

/** What staff should know beside the answer. */
data class RecoveryFlags(
    /** The account is barred from the ramp. It may be recovered all the same, and stays barred. */
    val isBarred: Boolean,
    /**
     * When the account was last verified. A very recent one may be a thief's, so within 7 days both approvers must
     * be ADMIN. Null while that is being done again, and after the approval was taken back: null counts as recent
     * (two ADMINs), never as "no recent verification".
     */
    val accountVerifiedAt: Instant?,
)
