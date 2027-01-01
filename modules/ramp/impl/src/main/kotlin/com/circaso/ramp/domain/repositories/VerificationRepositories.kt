package com.circaso.ramp.domain.repositories

import com.circaso.integrations.api.KycEnvironment
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.PageCursor
import com.circaso.ramp.domain.models.PersonClaim
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationChange
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.models.VerifiedOutcome
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/** `ramp.verifications`: one row per subject and provider environment. */
interface VerificationRepository {
    suspend fun find(subject: Subject, environment: KycEnvironment): Verification?

    /** The row whose current session is [sessionId]: how a webhook finds it. */
    suspend fun bySession(sessionId: String): Verification?

    /** The subject's verification in every environment they have one. */
    suspend fun ofSubject(subject: Subject): List<Verification>

    /**
     * Writes the row as it is once a new session has been started: inserted the first time, replaced whole after
     * that (the session, the status, the counts). The identity key of an earlier approval is kept.
     */
    suspend fun save(verification: Verification)

    /**
     * The guard every outcome but an approval goes through: moves the row to [change] only while its current session
     * is still [sessionId] and it isn't already exactly there (the same status, reason and submitted). The moved row, or null
     * when it was already there or names another session now: only the caller that moved it tells anyone.
     */
    suspend fun move(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        change: VerificationChange,
        at: Instant,
    ): Verification?

    /**
     * Counts that the provider decided [sessionId], once however often it is asked about, while it is the row's
     * session. Changes nothing else: `updatedAt` is the version staff decide on.
     */
    suspend fun countFinished(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
    )

    /**
     * Settles a row held from its owner ([Verification.isHeldFromOwner]) while it is still the one staff
     * read, last moved at [readAt]: locked, and written as [settle] makes it, all but its keys and counts, which
     * never change here. The row as written, or null when it isn't held any more or moved since.
     */
    suspend fun settleHeld(
        subject: Subject,
        environment: KycEnvironment,
        readAt: Instant,
        settle: (Verification) -> Verification,
    ): Verification?

    /**
     * Marks the row `VERIFIED` under the same guard, claiming [identityKey] and [personKey] when there are (the live
     * environment): the unique indexes let one identity verify one subject of each kind, so a second account of the
     * same document, or the same person, loses the claim and nothing is written. When two claim it at the very same
     * moment the loser gets `IdentityClaimLost`, which ends its transaction. Clears the session's link and stamps
     * `verified_at`. Keys the subject already holds are replaced only by the same person's
     * ([Verification.mayBecome]); anything else is [VerifiedOutcome.IdentityChanged] and nothing is written.
     * [linkedSessions] are the subject's own checks the provider tied this one's face to: they decide whether it
     * becomes the approved session ([Verification.approvedAgain]).
     */
    suspend fun verify(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        identityKey: String?,
        personKey: String?,
        at: Instant,
        linkedSessions: Set<String> = emptySet(),
    ): VerifiedOutcome

    /**
     * The subject's rows, locked until the transaction ends: taken before deciding on a block and a verification
     * together. Belongs inside a transaction.
     */
    suspend fun lock(subject: Subject): List<Verification>

    /**
     * Holds an approved row for staff under the same guard (`IN_REVIEW`, `identity_unconfirmed`), claiming
     * [identityKey] as [verify] does, so that barring the subject bars their document. A subject that was
     * verified keeps the key it has: this document can't show it is the same person's.
     */
    suspend fun hold(
        subject: Subject,
        environment: KycEnvironment,
        sessionId: String,
        identityKey: String,
        at: Instant,
    ): VerifiedOutcome

    /** Rows with an identity key and no person key, by subject id after [afterSubjectId]: what a re-key reads. */
    suspend fun withoutPersonKey(
        environment: KycEnvironment,
        afterSubjectId: UUID?,
        limit: Int,
    ): List<Verification>

    suspend fun byPersonKey(
        kind: SubjectKind,
        environment: KycEnvironment,
        personKey: String,
    ): Verification?

    /**
     * Gives [row] its person key while it still holds the same identity key and has none. A claim lost to another
     * account at the same moment is `IdentityClaimLost`, as in [verify].
     */
    suspend fun claimPerson(row: Verification, personKey: String): PersonClaim

    /** Notes that the provider was asked about the row's session just now. */
    suspend fun touch(
        subject: Subject,
        environment: KycEnvironment,
        at: Instant,
    )

    /** Rows in one of [statuses] the provider wasn't asked about since [checkedBefore], least recently asked first. */
    suspend fun stale(
        statuses: Set<VerificationStatus>,
        checkedBefore: Instant,
        limit: Int,
    ): List<Verification>

    /**
     * Users' rows in the live environment that moved at or after [since], by subject id after [afterSubjectId]: what
     * `ramp.announce-verifications` says again.
     */
    suspend fun liveUsersChangedSince(
        since: Instant,
        afterSubjectId: UUID?,
        limit: Int,
    ): List<Verification>

    /** Removes the subject's row in [environment], freeing its identity key; the row that was there, or null. */
    suspend fun delete(subject: Subject, environment: KycEnvironment): Verification?
}

/** `ramp.blocks`: users, and KYC identities, barred from the ramp. */
interface BlockRepository {
    suspend fun ofUser(userId: UserId): Block?

    /** Whether [userId] is barred, as a user or by any of [identityKeys], the document's or the person's. */
    suspend fun isBlocked(userId: UserId, identityKeys: List<String>): Boolean

    /** A block on any of [identityKeys], or null. */
    suspend fun ofIdentity(identityKeys: List<String>): Block?

    /** Users an identity block came from who have no live verification any more. */
    suspend fun sourcesWithoutVerification(): List<UserId>

    /**
     * Whether an identity is barred without its person being known ([Block.personKey]): another document of theirs
     * can't be told from a stranger's.
     */
    suspend fun hasUnknownPersons(): Boolean

    /**
     * True when the row was added; false when that user or identity was already barred. A bar on an identity whose
     * person wasn't known learns them from [block], whosever it is.
     */
    suspend fun add(block: Block): Boolean

    /**
     * [add], for a document the barred account itself was verified with: where it was barred through another account
     * of the same person (`RekeyIdentities`), it becomes this account's own, so lifting the other's block leaves it.
     */
    suspend fun addOwn(block: Block): Boolean

    /** Lifts the user's block and every identity block that came from it; how many rows went. */
    suspend fun removeUser(userId: UserId): Int

    /** Barred users, newest first, after [after]. */
    suspend fun users(after: PageCursor?, limit: Int): List<Block>
}
