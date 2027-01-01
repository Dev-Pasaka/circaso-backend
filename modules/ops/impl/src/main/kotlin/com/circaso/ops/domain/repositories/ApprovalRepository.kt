package com.circaso.ops.domain.repositories

import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.Staff
import com.circaso.shared.DomainError
import com.circaso.shared.Resource
import java.time.Instant
import java.util.UUID

/** `ops.approvals`. Every step is one conditional change of a row, so of two admins acting at once one wins. */
interface ApprovalRepository {
    /**
     * Writes what [draft] makes of the whole staff list, which stays locked until it is written: whether there is
     * another ADMIN decides who may confirm. Null while another request for the same action and target waits.
     */
    suspend fun open(draft: (List<Staff>) -> Resource<Approval>): Resource<Approval>?

    suspend fun find(id: UUID): Approval?

    /** Newest first; [isPending] narrows to those waiting for somebody at [now]. [before] is the last id seen. */
    suspend fun list(
        isPending: Boolean,
        now: Instant,
        before: UUID?,
        limit: Int,
    ): List<Approval>

    /**
     * `OPEN` to `CONFIRMED` by [step], unless [check] objects. It is asked with the request and the whole staff list
     * locked, so an admin added, removed or demoted meanwhile is either seen here or changed after the decision. Null
     * when the request isn't open any more.
     */
    suspend fun confirm(
        id: UUID,
        step: ApprovalStep,
        expiresAt: Instant,
        check: (Approval, List<Staff>) -> DomainError?,
    ): Resource<Approval>?

    /** `OPEN` to [state] (`REFUSED` or `WITHDRAWN`) by [step]; null when it isn't open any more. */
    suspend fun close(
        id: UUID,
        state: ApprovalState,
        step: ApprovalStep,
    ): Approval?

    /** The action was done. Also after `FAILED`: of two attempts at once, the one that did it is right. */
    suspend fun applied(id: UUID, at: Instant): Approval?

    /** A `CONFIRMED` request's attempt ended in [errorCode]: over when [isFinal], otherwise to be tried again. */
    suspend fun notApplied(
        id: UUID,
        errorCode: String,
        isFinal: Boolean,
    ): Approval?

    /** The open requests that somebody has still to be told of, and whose next try is due. */
    suspend fun untold(now: Instant, limit: Int): List<Approval>

    /**
     * Takes the next try to tell people of [id], so that one process makes it: writes that the emails say
     * [announcedFrom], and that the try after this one is due at [nextAt]. Null when it isn't due, or nothing is left.
     */
    suspend fun claimNotices(
        id: UUID,
        now: Instant,
        announcedFrom: Instant,
        nextAt: Instant,
    ): Approval?

    /**
     * Every ADMIN's email was taken at [at]: [told]'s wait and expiry now hold. Null when it was decided meanwhile, or
     * another try announced another time.
     */
    suspend fun adminsTold(told: Approval, at: Instant): Approval?

    suspend fun ownerTold(id: UUID, at: Instant): Approval?

    /** The ADMINs whose email about [id] was taken, by staff id, with the time the last one to them gave. */
    suspend fun adminsAnnounced(id: UUID): Map<UUID, Instant>

    /** The email service took the email to [staffId], which gave [from]. */
    suspend fun adminAnnounced(
        id: UUID,
        staffId: UUID,
        from: Instant,
    )
}
