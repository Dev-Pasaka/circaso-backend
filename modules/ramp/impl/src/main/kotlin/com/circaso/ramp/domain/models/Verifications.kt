package com.circaso.ramp.domain.models

import com.circaso.integrations.api.KycEnvironment
import com.circaso.ramp.api.MerchantId
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Who a verification is about: a user of the app, or a partner merchant (an account of its own). */
enum class SubjectKind { USER, MERCHANT }

/**
 * One subject of identity verification. [reference] is what the provider is told and echoes back (`user:<id>`,
 * `merchant:<id>`): our own id, never anything personal.
 */
data class Subject(val kind: SubjectKind, val id: UUID) {
    val reference: String get() = "${kind.name.lowercase()}:$id"

    /** The user, when this is one. */
    val userId: UserId? get() = if (kind == SubjectKind.USER) UserId(id) else null

    companion object {
        fun user(userId: UserId) = Subject(SubjectKind.USER, userId.value)

        fun merchant(merchantId: MerchantId) = Subject(SubjectKind.MERCHANT, merchantId.value)
    }
}

/**
 * Where a verification stands. There is no `NONE` here: a subject who never started has no row. `PENDING` is a check
 * the provider hasn't decided: one the person still has to finish (or redo), or, once [Verification.isSubmitted], one
 * they finished that the provider is still working on. `IN_REVIEW` is one the provider's reviewers must decide.
 */
enum class VerificationStatus {
    PENDING,
    IN_REVIEW,
    VERIFIED,
    DECLINED,
    EXPIRED,
    ;

    /** Still waiting on the person or the provider: what the sweep re-reads. */
    val isOpen: Boolean get() = this == PENDING || this == IN_REVIEW

    /** Ended without a verification: the person may start again (within the daily cap). */
    val isRetryable: Boolean get() = this == DECLINED || this == EXPIRED
}

/**
 * Why a verification is where it is, as a code the app words itself. Never the provider's text and never anything
 * personal. [canRetry] is false where trying again can't help: the person has to talk to support.
 */
enum class VerificationReason(val code: String, val canRetry: Boolean = true) {
    /** The ID document couldn't be verified. */
    DOCUMENT("document"),

    /** The ID document has passed its expiry date. */
    DOCUMENT_EXPIRED("document_expired"),

    /** The provider approved, but the document's country, type or number couldn't be read: another document. */
    DOCUMENT_UNREADABLE("document_unreadable"),

    /** The selfie's liveness check failed. */
    LIVENESS("liveness"),

    /** The selfie didn't match the document's photo. */
    FACE_MATCH("face_match"),

    /** Declined for a reason a person isn't told (a screening hit): support, not another try. */
    NOT_APPROVED("not_approved", canRetry = false),

    /** Declined, and the provider named no check: another try may pass. */
    DECLINED("declined"),

    /** This identity already verified another account. */
    IDENTITY_IN_USE("identity_in_use", canRetry = false),

    /** This identity is barred from the ramp. */
    BLOCKED("blocked", canRetry = false),

    /** Approved, but the document gives no national ID number to know the person by: held for staff. */
    IDENTITY_UNCONFIRMED("identity_unconfirmed", canRetry = false),

    /** Approved, but as somebody else than the account was verified as, or nothing says who that was: for staff. */
    IDENTITY_CHANGED("identity_changed", canRetry = false),

    /** The check wasn't finished in time. */
    SESSION_EXPIRED("session_expired"),

    /** A reviewer asked for some steps to be done again, in the same check. */
    RESUBMISSION_REQUESTED("resubmission_requested"),

    /**
     * Every check the person gets has been decided. Only said, never stored: the row keeps why the last one failed.
     */
    CHECKS_USED_UP("checks_used_up", canRetry = false),
    ;

    companion object {
        fun of(code: String?): VerificationReason? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One subject's verification in one provider environment. [sessionToken] and [sessionUrl] are the open check's link,
 * kept only until it is verified; [identityKey] is the HMAC of the approved document, set with `VERIFIED` in the
 * live environment only (the sandbox reads the same sample document for everyone). [isSubmitted] is the provider
 * saying the person finished everything a `PENDING` check asked of them; it is false in every other status. The
 * string form hides the link and the key.
 */
data class Verification(
    val subject: Subject,
    val environment: KycEnvironment,
    val status: VerificationStatus,
    val reason: VerificationReason?,
    val isSubmitted: Boolean = false,
    /** The KYC provider that holds [sessionId]: its decision is asked there, whatever the settings say later. */
    val provider: String,
    val sessionId: String?,
    val sessionToken: String?,
    val sessionUrl: String?,
    val sessionExpiresAt: Instant?,
    val identityKey: String?,
    /** The key of the person, whatever document they showed; null on a live approval from before it existed. */
    val personKey: String? = null,
    /**
     * The live approval the account's face is known from, kept while later checks run (V22): read it as
     * [approvedSessionId]. [UNKNOWN_SESSION] when the account was verified and nobody can say in which session, or
     * that one was taken back.
     */
    val approvedIn: String? = null,
    /** When the approval in [approvedIn] was given, once another session is the row's (V23): [approvedSessionAt]. */
    val approvedAt: Instant? = null,
    /** Sessions ever started. */
    val attempts: Int,
    /** Sessions the provider ever decided, each once (V24). Kept by `countFinished` alone; a staff reset ends it. */
    val finishedChecks: Int = 0,
    /** The Nairobi day [attemptsOnDay] counts, null before the first. */
    val attemptDay: LocalDate?,
    val attemptsOnDay: Int,
    val startedAt: Instant?,
    /** When the provider was last asked about the session. */
    val checkedAt: Instant,
    /** When the row's own session was approved; null again once that approval is taken back ([movedTo]). */
    val verifiedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    /** Every key this verification is known by: a block on any of them bars it. */
    val identityKeys: List<String> get() = listOfNotNull(identityKey, personKey)

    /**
     * The row's own session is an approval nobody has taken back; one whose document has expired since still counts.
     * [verifiedAt] is what tells it from a check held for staff whose document then expired.
     */
    private val stands: Boolean
        get() {
            val hasExpired = status == VerificationStatus.EXPIRED && reason == VerificationReason.DOCUMENT_EXPIRED
            return verifiedAt != null && (status == VerificationStatus.VERIFIED || hasExpired)
        }

    /**
     * The approved session a recovery check's face is compared with, unless it was taken back or isn't known. Not
     * always the last approval: a later one replaces it only when its face was linked to this one ([approvedAgain]).
     * An older server doesn't write [approvedIn]; then the row's own session is it, while that one stands.
     */
    val approvedSessionId: String?
        get() =
            when (approvedIn) {
                null, sessionId -> sessionId.takeIf { stands }
                UNKNOWN_SESSION -> null
                else -> approvedIn
            }

    /** When [approvedSessionId] was approved; null when there is none, or nobody knows. */
    val approvedSessionAt: Instant?
        get() =
            when (approvedSessionId) {
                null -> null
                sessionId -> verifiedAt
                else -> approvedAt
            }

    /**
     * Approved in a check that may be somebody else's than the account's person: another ID number, or none on an
     * account that was verified before. It holds the owner's keys, so staff keep the owner and never reset it. A
     * first try without an ID number has no owner to lose.
     */
    val isHeldFromOwner: Boolean
        get() =
            status == VerificationStatus.IN_REVIEW &&
                when (reason) {
                    VerificationReason.IDENTITY_CHANGED -> true
                    VerificationReason.IDENTITY_UNCONFIRMED -> wasVerified
                    else -> false
                }

    /**
     * Whether a reset takes two ADMINs: a real person was verified here, and a reset hands the account to whoever
     * verifies next. A sandbox check is simulated and holds nobody's keys, so one ADMIN resets it as before.
     */
    val isResetByTwo: Boolean get() = environment == KycEnvironment.LIVE && wasVerified

    /** The approval the keys came from, for reading its document again: the row's own while it stands. */
    val keyedSessionId: String? get() = if (stands) sessionId else approvedSessionId

    /**
     * The row at [change], for every outcome but an approval. Only its document expiring leaves an approval standing;
     * whatever else the provider says takes it back for good: the session keeps its name, so it is known that
     * somebody was verified, and loses its [verifiedAt], so the document expiring later can't make it stand again.
     */
    fun movedTo(change: VerificationChange, at: Instant): Verification {
        val isExpiry =
            change.status == VerificationStatus.EXPIRED && change.reason == VerificationReason.DOCUMENT_EXPIRED
        val isTakenBack = verifiedAt != null && !(stands && isExpiry)
        return copy(
            status = change.status,
            reason = change.reason,
            isSubmitted = change.isSubmitted,
            approvedIn = if (isTakenBack && environment == KycEnvironment.LIVE) approvedIn ?: sessionId else approvedIn,
            verifiedAt = verifiedAt.takeUnless { isTakenBack },
            checkedAt = at,
            updatedAt = at,
        )
    }

    /**
     * [approvedIn] once another session replaces the row's: an approval that stands gets its name, and one that was
     * taken back is known only to have happened.
     */
    fun approvedBefore(nextSessionId: String?): String? =
        when {
            environment != KycEnvironment.LIVE || nextSessionId == sessionId -> approvedIn
            approvedSessionId != null -> approvedSessionId
            approvedIn != null -> UNKNOWN_SESSION
            else -> null
        }

    /**
     * [approvedIn] once the row's own session is approved, its face linked to the account's checks in
     * [linkedSessions]. The first approval names itself. A later one does only when the provider ties its face to
     * the session named before: the right ID number on a good forgery passes the check, and must not make the
     * forger's face the owner's. When that session isn't known, no approval can ever show it is the owner's.
     */
    fun approvedAgain(linkedSessions: Set<String>): String? =
        when {
            environment != KycEnvironment.LIVE -> approvedIn
            !wasVerified || approvedIn == sessionId -> sessionId
            approvedSessionId == sessionId || approvedSessionId in linkedSessions -> sessionId
            else -> approvedSessionId ?: UNKNOWN_SESSION
        }

    /**
     * The held row given back to the person it was verified as, their own approval being [standing] at the provider.
     * The row names their session again, so nothing the provider says of the one held can touch it, and a word about
     * theirs can. With no approval that stands there is nothing to give back but the keys: they verify again, and
     * only they can.
     */
    fun keptForOwner(standing: ApprovalStanding, at: Instant): Verification {
        val (status, reason) =
            when (standing) {
                ApprovalStanding.APPROVED -> VerificationStatus.VERIFIED to null
                ApprovalStanding.DOCUMENT_EXPIRED -> VerificationStatus.EXPIRED to VerificationReason.DOCUMENT_EXPIRED
                ApprovalStanding.NONE -> VerificationStatus.EXPIRED to VerificationReason.SESSION_EXPIRED
            }
        val owners = approvedSessionId.takeIf { standing != ApprovalStanding.NONE }
        return copy(
            status = status,
            reason = reason,
            isSubmitted = false,
            sessionId = owners,
            sessionToken = null,
            sessionUrl = null,
            sessionExpiresAt = null,
            approvedIn = approvedBefore(owners),
            approvedAt = approvedSessionAt.takeIf { owners == null },
            // The held session's; when the owner's was started isn't kept.
            startedAt = null,
            // A date nobody knows counts as new: a recovery then asks for two ADMINs.
            verifiedAt = if (owners == null) null else approvedSessionAt ?: at,
            checkedAt = at,
            updatedAt = at,
        )
    }

    /**
     * Whether somebody was ever verified here, so that the keys are the account's person's. Without it a key is only
     * the document of somebody held for staff, kept so that barring them bars it. A person key says so by itself: it
     * is written with an approval only.
     */
    val wasVerified: Boolean get() = approvedIn != null || personKey != null || verifiedAt != null

    /**
     * Whether an approval that gives these keys may write them here: nobody was verified yet, or they are the same
     * person's. Without a person key on the row only the same document says so.
     */
    fun mayBecome(identityKey: String?, personKey: String?): Boolean =
        when {
            !wasVerified -> true
            identityKey == null && personKey == null -> true
            this.personKey != null && personKey != null -> this.personKey == personKey
            this.identityKey != null -> this.identityKey == identityKey
            else -> true
        }

    /**
     * Whether the account has had every live check it gets; only a staff reset gives it more. Never one somebody was
     * verified on: its checks are an owner's renewals, and the person guard stops anybody else.
     */
    val hasUsedItsChecks: Boolean
        get() = environment == KycEnvironment.LIVE && !wasVerified && finishedChecks >= MAX_FINISHED_CHECKS

    /** How many sessions were started on [day]. */
    fun attemptsOn(day: LocalDate): Int = if (attemptDay == day) attemptsOnDay else 0

    /**
     * The person has done their part and the provider hasn't decided (it is still working, or its reviewers are
     * looking): there is nothing for them to do but wait, so no check is started, continued or handed out.
     */
    val awaitsDecision: Boolean
        get() = status == VerificationStatus.IN_REVIEW || (status == VerificationStatus.PENDING && isSubmitted)

    /**
     * Whether the open check's link is for the person to use at [now]: there is one, it hasn't run out, and they
     * haven't already finished what it asks.
     */
    fun hasLiveLink(now: Instant): Boolean =
        status == VerificationStatus.PENDING &&
            !isSubmitted &&
            sessionId != null &&
            (sessionToken != null || sessionUrl != null) &&
            sessionExpiresAt?.isAfter(now) != false

    override fun toString(): String = "Verification($subject, $environment, $status)"

    companion object {
        /** An approval happened, in a session that can't be named. */
        const val UNKNOWN_SESSION = ""

        /** Live checks the provider decides for one account before only a staff reset gives it more. */
        const val MAX_FINISHED_CHECKS = 5
    }
}

/**
 * Where a move takes a verification: its new status, the reason behind it, and for a `PENDING` one whether the person
 * has finished their part ([isSubmitted]).
 */
data class VerificationChange(
    val status: VerificationStatus,
    val reason: VerificationReason? = null,
    val isSubmitted: Boolean = false,
)

/** What the provider says now of the approval an account was verified with. */
enum class ApprovalStanding {
    APPROVED,

    /** Still their approval, but the document has expired (or isn't the one the account's key was made from). */
    DOCUMENT_EXPIRED,

    /** Taken back, no longer known there, or never known here. */
    NONE,
}

/** How marking a verification `VERIFIED` ended. */
sealed interface VerifiedOutcome {
    data class Moved(val verification: Verification) : VerifiedOutcome

    /** Already verified, or the row names another session now: nothing to do and nobody to tell. */
    data object AlreadyThere : VerifiedOutcome

    /**
     * The account holds another person's keys, or a document nobody can say is the same person's: nothing was
     * written, and staff decide.
     */
    data object IdentityChanged : VerifiedOutcome

    /** The identity already verified another subject of the same kind: one identity, one account. */
    data object IdentityInUse : VerifiedOutcome
}

/**
 * Another account claimed the same identity at the same moment. The database has ended the transaction, so this leaves
 * it and is answered outside, as [VerifiedOutcome.IdentityInUse] is.
 */
class IdentityClaimLost(cause: Throwable) : Exception("Another account claimed this identity first.", cause)

/** The state the app shows: a verification's status, or `NONE` when the person never started. */
enum class KycState { NONE, PENDING, IN_REVIEW, VERIFIED, DECLINED, EXPIRED }

/** The open check's link, for the provider's SDK ([token]) or its hosted page ([url]). The string form hides both. */
class KycLink(val token: String?, val url: String?, val expiresAt: Instant?) {
    override fun toString(): String = "KycLink(***)"
}

/**
 * A subject's verification as the app and the portal are told it, so neither ever guesses: the [state], whether the
 * network [required] it, whether a check may be started or continued now ([canStart]), the [reason] behind a decline
 * or an expiry, and when the daily cap lifts ([retryAt]). [link] is set only by the calls that hand one out.
 *
 * [submitted] is what tells "finished, waiting for the answer" from "started, not finished", which are both
 * `PENDING`: the person has done their part and the provider hasn't decided. It is true for a submitted `PENDING` and
 * for `IN_REVIEW`, and then [canStart] is false and there is no [link].
 */
data class KycView(
    val state: KycState,
    val required: Boolean,
    val canStart: Boolean,
    val reason: VerificationReason?,
    val retryAt: Instant?,
    val link: KycLink? = null,
    val submitted: Boolean = false,
) {
    val isVerified: Boolean get() = state == KycState.VERIFIED

    /** Whether identity stands in the way of trading: required and not verified. */
    val blocksTrading: Boolean get() = required && !isVerified
}

/** Why someone is barred from the ramp. */
enum class BlockReason {
    /** Staff barred them. */
    OPS,

    /** They reversed a payment after the USDC was released. */
    REVERSAL,

    /** They verified as an identity that is barred. */
    IDENTITY,
}

/** One bar on the ramp: of a user ([userId]) or of a KYC identity ([identityKey]), exactly one of the two. */
data class Block(
    val blockId: UUID,
    val userId: UserId?,
    val identityKey: String?,
    val reason: BlockReason,
    /** What staff wrote; never personal data. */
    val note: String,
    /** On an identity's row: the user whose block it came from. */
    val sourceUserId: UserId?,
    val createdBy: String,
    val createdAt: Instant,
    /** On an identity's row: the person key of whoever holds [identityKey]. Null while nobody knows whose it is. */
    val personKey: String? = null,
) {
    /** The same bar on another of the person's [key]s, lifted together with this one. */
    fun onKey(
        key: String,
        at: Instant,
        personKey: String? = null,
    ): Block = Block(Uuid7.generate(at), null, key, reason, "", sourceUserId ?: userId, createdBy, at, personKey)

    override fun toString(): String = "Block($blockId, $reason)"
}

/** A user's verification in every environment they have one, and their block if they are barred: staff's lookup. */
data class UserVerifications(val userId: UserId, val verifications: List<Verification>, val block: Block?)

/** How giving an older verification its person key ended. */
enum class PersonClaim {
    CLAIMED,

    /** Another subject of the same kind holds it: two accounts, one person. */
    TAKEN,

    /** The row isn't the one that was read any more: the next run reads it again. */
    CHANGED,
}

/** An older verification whose person is known now, and how they stood when it was read. */
class RekeyCandidate(
    val row: Verification,
    val personKey: String,
    /** The account, or a key of theirs, is barred. */
    val isBarred: Boolean,
    val canTrade: Boolean,
) {
    /** One person's accounts of one kind share this. */
    val person: Pair<SubjectKind, String> get() = row.subject.kind to personKey

    override fun toString(): String = "RekeyCandidate(${row.subject})"
}

/** What `RekeyIdentities` did, or in a dry run would do. Our own ids and counts only. */
data class RekeyReport(
    /** Verifications given a person key. */
    val keyed: Int = 0,
    /** Accounts that can trade today and can't afterwards: another account of the same person is barred. */
    val newlyBarred: List<UserId> = emptyList(),
    /** Accounts of a person another account of the same kind already stands for: left without a person key. */
    val sharing: List<Subject> = emptyList(),
    /** The provider's answer gave no ID number: these keep only the key they have. */
    val withoutNumber: List<Subject> = emptyList(),
    /** The provider couldn't be asked, or no longer shows the document the key was made from: likewise. */
    val unread: List<Subject> = emptyList(),
    /** Of the last two, the barred: they could still come back with another document. Staff's to settle. */
    val barredUnsettled: List<UserId> = emptyList(),
    /** Barred with an identity whose verification is gone (a reset), so there is nothing to read: likewise. */
    val barredWithoutVerification: List<UserId> = emptyList(),
    /** Rows that changed while this ran. */
    val changed: Int = 0,
)
