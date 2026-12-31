package com.circaso.ramp.domain.repositories

import com.circaso.ramp.domain.models.RecoveryCheck
import com.circaso.ramp.domain.models.RecoveryVerdict
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

/** `ramp.recovery_checks`: one row per recovery case, apart from the verifications in every way. */
interface RecoveryCheckRepository {
    suspend fun find(caseId: UUID): RecoveryCheck?

    suspend fun bySession(sessionId: String): RecoveryCheck?

    /**
     * Takes one of the case's attempts before the provider is asked for a session, so that callers racing can never
     * start more than are allowed: exactly one gets the row. Null when there is none to take, because the check is
     * open or answered, the attempts are used up, or another caller is starting one now. One left behind by a caller
     * that stopped halfway, before [abandonedBefore], is taken over without counting again.
     */
    suspend fun reserve(
        caseId: UUID,
        account: UserId,
        provider: String,
        at: Instant,
        abandonedBefore: Instant,
    ): RecoveryCheck?

    /** Puts the session on the attempt [reserved] took; null when somebody else has since. */
    suspend fun attach(
        reserved: RecoveryCheck,
        sessionId: String,
        expiresAt: Instant?,
        at: Instant,
    ): RecoveryCheck?

    /** Gives the attempt [reserved] took back: the provider started nothing. */
    suspend fun release(reserved: RecoveryCheck, at: Instant)

    /**
     * The provider opened another session in place of [check]'s: a new attempt, counted. Null when none is left, or
     * the row has moved on.
     */
    suspend fun replaceSession(
        check: RecoveryCheck,
        sessionId: String,
        expiresAt: Instant?,
        at: Instant,
    ): RecoveryCheck?

    /** Writes [verdict] while the check's session is still [sessionId] and it isn't there already; null otherwise. */
    suspend fun settle(
        caseId: UUID,
        sessionId: String,
        verdict: RecoveryVerdict,
        at: Instant,
    ): RecoveryCheck?

    /** Notes that the provider was asked just now. */
    suspend fun touch(caseId: UUID, at: Instant)

    /** Open checks begun after [createdAfter] the provider wasn't asked about since [checkedBefore], oldest first. */
    suspend fun open(
        checkedBefore: Instant,
        createdAfter: Instant,
        limit: Int,
    ): List<RecoveryCheck>

    /** Forgets the matched key of checks answered before [decidedBefore]; how many. */
    suspend fun forgetKeys(decidedBefore: Instant): Int
}
