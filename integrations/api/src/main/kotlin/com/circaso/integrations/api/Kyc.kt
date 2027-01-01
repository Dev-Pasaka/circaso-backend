package com.circaso.integrations.api

import com.circaso.shared.Resource
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * Identity verification (KYC) for the ramp (decision 2026-11-22): Didit first. A provider runs the check with the
 * person (a document, a liveness selfie, a face match, and screening where the workflow has it) and keeps the record;
 * we keep only what it decided. Nothing here is a vendor's shape, so another provider is a new implementation.
 *
 * A provider has two environments ([KycEnvironment]): a sandbox whose checks are simulated and a live one that
 * verifies real people. Which one a ramp network uses is a setting; an environment whose keys aren't on this server
 * answers [IntegrationError.NotConfigured], never an exception.
 */
interface KycProvider {
    /** Whether this server can run checks in [environment] (its key is present). */
    fun isAvailable(environment: KycEnvironment): Boolean

    /**
     * Starts a check for [KycSessionRequest.subject], or returns the one the provider still has open for the same
     * subject and workflow. Never retried by the client.
     */
    suspend fun startSession(request: KycSessionRequest): Resource<KycSession>

    /**
     * The provider's decision on a session as it stands now: the only thing a verification may rest on. A webhook is
     * a doorbell; this is the record.
     */
    suspend fun decision(environment: KycEnvironment, sessionId: String): Resource<KycDecision>

    /**
     * Who an approved session is about, read again from the provider for one use: handing a person's basic details
     * to a payment partner they agreed to share them with. Never stored, logged or put on an event by the caller.
     *
     * [ApprovedPerson.Unclear] is an answer, not a failure: the session doesn't give every detail beyond doubt, so
     * nothing may be sent from it.
     */
    suspend fun approvedPerson(environment: KycEnvironment, sessionId: String): Resource<ApprovedPerson>
}

/** A provider's two sides: simulated checks that bill nothing, and real ones. */
enum class KycEnvironment {
    SANDBOX,
    LIVE,
    ;

    companion object {
        fun parse(raw: String?): KycEnvironment? =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Every KYC provider this server offers, by name. Which one the ramp uses is not a start-up line: it is a setting
 * staff switch in the admin, per network (as the collections provider is), so integrations binds them all at once and
 * the ramp names the one it wants on each call.
 *
 * Real providers (`didit`) are always offered. `log`, which approves everybody at once, is offered only where the
 * server runs in the local environment: anywhere else it would wave anyone through. `fake` exists only where a test
 * builds it.
 */
interface KycProviders {
    /** The names offered here, real providers first. */
    val names: List<String>

    /** The provider called [name], or null when this server doesn't offer it. */
    fun named(name: String): KycProvider?

    companion object {
        const val DIDIT = "didit"
        const val LOG = "log"
    }
}

data class KycSessionRequest(
    val environment: KycEnvironment,
    /** Our own reference for who is being checked (`user:<id>`, `merchant:<id>`): echoed back in the decision. */
    val subject: String,
    /** The provider's id of the workflow to run (which checks, in which order). */
    val workflowId: String,
    /** Where the provider's hosted page sends the person when they finish; null when there is nowhere (the app). */
    val callbackUrl: String? = null,
    /** How long the session's link stays valid; null leaves the workflow's own setting. */
    val validFor: Duration? = null,
)

/**
 * An open check. [token] is what the provider's native SDK starts with and [url] its hosted page; both are null for a
 * provider that needs nothing from the person (the local stand-in), whose decision can be read at once. The string
 * form hides the token and the link.
 */
class KycSession(
    val sessionId: String,
    val token: String?,
    val url: String?,
    val expiresAt: Instant?,
) {
    override fun toString(): String = "KycSession($sessionId, ***)"
}

/** Where a session stands, in our words. */
enum class KycStatus {
    /** Not started, the person is still going through it, or they finished and the provider hasn't decided yet. */
    PENDING,

    /** A reviewer asked the person to redo some steps in the same session. */
    RESUBMIT,

    /** The provider's reviewers must decide. */
    IN_REVIEW,
    APPROVED,
    DECLINED,

    /** The session ran out before the person finished: a new one is needed. */
    EXPIRED,

    /** A session that was approved, whose document has since passed its own expiry date. */
    DOCUMENT_EXPIRED,
}

/** Why a check was declined, as far as a person may be told. Never the provider's wording. */
enum class KycDeclineReason {
    DOCUMENT,
    DOCUMENT_EXPIRED,
    LIVENESS,
    FACE_MATCH,

    /** A screening hit (sanctions, politically exposed people). Never said to the person as such. */
    SCREENING,

    /**
     * Another try must not be offered: a blocklist, an attack on the camera or the selfie, somebody else's identity or
     * an age outside the limits. Never said to the person as such.
     */
    REFUSED,
    OTHER,
}

/**
 * The document a person was approved with: what the ramp computes its identity key from, once, and never stores or
 * logs. The string form hides all of it.
 */
class KycDocument(
    val issuingCountry: String,
    val type: String,
    val number: String,
    /**
     * The person's national ID number, the same on every document they hold. [number] is the document's own (an ID
     * card's serial, a passport's number) and changes with it. Null when the provider didn't give one beyond doubt.
     */
    val nationalIdNumber: String? = null,
) {
    override fun toString(): String = "KycDocument(***)"
}

/**
 * Another session the provider thinks is of the same person. [subject] is our own reference for who that session was
 * about, [sessionId] the provider's id of it. Each is null when the provider didn't say, which is never good news.
 */
class KycMatch(val subject: String?, val sessionId: String?, val isBlocklisted: Boolean?)

/**
 * What an approved session proves beyond its document, for telling whether the person is one we verified before. A
 * check the provider left out counts as not passed.
 */
class KycProofs(
    val isDocumentApproved: Boolean,
    val isLivenessApproved: Boolean,
    val isFaceMatchApproved: Boolean,
    /** The provider has a doubt of its own about a check, other than having seen the person before. */
    val isDoubted: Boolean,
    /** False when the provider may be holding back somebody it matched: a full list, or a warning with none. */
    val hasEveryMatch: Boolean,
    /** Sessions with the same document or its details. */
    val documentMatches: List<KycMatch>,
    /** Sessions with the same face. */
    val faceMatches: List<KycMatch>,
)

/**
 * A session as the provider reports it. [subject] is the reference the session was started with; [document] is set
 * for an approved session whose document could be read (one that has expired since included); [declineReason] for a
 * declined one; [proofs] for an approved one, null when the provider can't give them.
 *
 * [isSubmitted] tells an unfinished session ([KycStatus.PENDING], [KycStatus.RESUBMIT]) that still waits on the
 * person from one whose person has done everything asked and now waits on the provider: true when the provider says
 * they finished, false when it says they haven't, and null when it didn't say (it couldn't be asked, or the status
 * isn't an unfinished one), which never changes what was known before.
 */
class KycDecision(
    val status: KycStatus,
    val subject: String?,
    val document: KycDocument? = null,
    val declineReason: KycDeclineReason? = null,
    val isSubmitted: Boolean? = null,
    val proofs: KycProofs? = null,
    /** Of an approved session, whether the person may be named to a payment partner; null: nobody can say, so no. */
    val sharing: KycSharing? = null,
    /** Everything behind a [sharing] that isn't [KycSharing.CLEAR], for staff to look at. */
    val causes: List<KycCause> = emptyList(),
) {
    override fun toString(): String = "KycDecision($status, ***)"
}

/**
 * One thing that keeps an approved session's person from being named to a payment partner. It says nothing about them:
 * a kind of ours, where it was seen, and for another session of theirs whose it was.
 */
class KycCause(
    val kind: KycCauseKind,
    val check: KycCheck,
    /** The provider's code for it, which tells two causes of a kind apart. Null for a match, and for one we don't know. */
    val code: String? = null,
    val match: KycMatch? = null,
    /** False when the provider may hold back whom it means: a list that is full, missing or one we can't read. */
    val isWhole: Boolean = true,
)

/** What a [KycCause] is about. */
enum class KycCauseKind {
    /** Seen before on another account, which may be the person's own. */
    DUPLICATE,

    /** Approved before under another name, birthday or document. */
    OTHER_IDENTITY,

    /** On a list of barred documents, faces, devices or addresses, for certain or perhaps. */
    BLOCKLIST,

    /** An attack on the camera or the selfie the provider calls proven. */
    ATTACK,

    /** A forged document or a tampered device: strong, but not proof. */
    ATTACK_SIGN,
    AGE,

    /** A possible sanctions or politically exposed person hit, or a screening that didn't simply pass. */
    SCREENING,

    /** Odd, and as often an honest mistake. */
    SUSPICIOUS,

    /** A risk nobody here has looked up yet. */
    UNKNOWN,
}

/** Where in a session something was seen. */
enum class KycCheck { DOCUMENT, SELFIE, FACE_MATCH, DEVICE, SCREENING }

/** What an approved session says about telling a payment partner of its person. No name or date is read for it. */
enum class KycSharing {
    CLEAR,

    /** As [UnclearPerson.KNOWN_ELSEWHERE]. */
    KNOWN_ELSEWHERE,

    /** As [UnclearPerson.DOCUMENT_SUSPECT]. */
    SUSPECT,
}

/** What [KycProvider.approvedPerson] answers. */
sealed interface ApprovedPerson {
    class Found(val person: KycPerson) : ApprovedPerson {
        override fun toString(): String = "Found(***)"
    }

    data class Unclear(val reason: UnclearPerson) : ApprovedPerson
}

/** Why an approved session's details can't be used. Safe to store and log: it says nothing about the person. */
enum class UnclearPerson {
    /** The session isn't approved (any more). */
    NOT_APPROVED,

    /**
     * The provider saw this person before on another account, or can't show that it was this one. It may be someone
     * barred coming back, so staff decide: nothing is sent and the person isn't sent on to a partner's own check.
     */
    KNOWN_ELSEWHERE,

    /**
     * The provider saw signs of a forgery or an attack, on the document, the selfie or the device, or gave a risk we
     * don't know. Staff decide, as above.
     */
    DOCUMENT_SUSPECT,

    /** No approved document, or more than one: it can't be said which speaks for the person. */
    NOT_ONE_DOCUMENT,

    /** Not a Kenyan national ID or passport, or a passport whose fields we haven't proven against a real one. */
    DOCUMENT_NOT_PROVEN,

    /** The provider doubts what it read from the document. */
    DOCUMENT_DOUBTED,

    /** The national ID number is missing, looks like the document's own number, or fails its check digit. */
    ID_NUMBER,

    /** The names are missing, or can't be split into a first and a last name without guessing. */
    NAMES,

    /** The date of birth is missing, or the document's own fields don't agree on it. */
    DATE_OF_BIRTH,
}

enum class KycDocumentKind { NATIONAL_ID, PASSPORT }

/**
 * A person as their approved document names them. [documentNumber] is the document's own number (an ID card's serial,
 * a passport's number), kept apart from [nationalIdNumber] so the one is never taken for the other.
 *
 * [isIdNumberProven] says a check digit on the document covers the ID number and passed. Where it is false a misread
 * digit could go unnoticed: the details may be used only once the person has typed the same number.
 *
 * The string form hides all of it.
 */
class KycPerson(
    val firstName: String,
    val lastName: String,
    val dateOfBirth: LocalDate,
    val nationalIdNumber: String,
    val documentNumber: String,
    val documentKind: KycDocumentKind,
    val issuingCountry: String,
    val isIdNumberProven: Boolean,
) {
    override fun toString(): String = "KycPerson(***)"
}

/** Implemented by the ramp, wired in `app`; integrations never depend on the ramp. */
interface KycNotifications {
    /**
     * The provider says the session [sessionId] in [environment] changed. Only the id is handed over: the listener
     * reads the decision from the provider itself before it acts, and ignores a session it never started or one that
     * belongs to another environment.
     */
    suspend fun onStatusChanged(environment: KycEnvironment, sessionId: String): Resource<Unit>
}
