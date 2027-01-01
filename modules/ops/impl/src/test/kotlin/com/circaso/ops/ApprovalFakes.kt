package com.circaso.ops

import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailGateway
import com.circaso.integrations.api.EmailReceipt
import com.circaso.integrations.api.EmailTemplate
import com.circaso.integrations.api.IntegrationError
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.shared.DomainError
import com.circaso.shared.Resource
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** `ops.approvals` in memory, with the rules its conditional updates and its unique index keep. */
class MemoryApprovals(private val staff: MemoryStaff) : ApprovalRepository {
    val rows = linkedMapOf<UUID, Approval>()

    /** Thrown instead of writing how an attempt ended: the process stopping right after the action. */
    var crash: RuntimeException? = null

    private fun waiting(row: Approval, now: Instant) =
        row.stateAt(now) == ApprovalState.OPEN || row.stateAt(now) == ApprovalState.CONFIRMED

    override suspend fun open(draft: (List<Staff>) -> Resource<Approval>): Resource<Approval>? {
        val drafted = draft(staff.rows.values.toList())
        if (drafted is Resource.Success && !write(drafted.data)) return null
        return drafted
    }

    private fun write(approval: Approval): Boolean {
        val now = approval.requested.at
        val same =
            rows.values.filter {
                it.subject.copy(version = now) == approval.subject.copy(version = now) &&
                    (it.state == ApprovalState.OPEN || it.state == ApprovalState.CONFIRMED)
            }
        if (same.any { waiting(it, now) }) return false
        same.forEach { rows[it.id] = it.copy(state = ApprovalState.EXPIRED) }
        rows[approval.id] = approval
        return true
    }

    override suspend fun find(id: UUID) = rows[id]

    override suspend fun list(
        isPending: Boolean,
        now: Instant,
        before: UUID?,
        limit: Int,
    ) = rows.values
        .filter { !isPending || waiting(it, now) }
        .sortedByDescending { it.id }
        .filter { before == null || it.id < before }
        .take(limit)

    override suspend fun confirm(
        id: UUID,
        step: ApprovalStep,
        expiresAt: Instant,
        check: (Approval, List<Staff>) -> DomainError?,
    ): Resource<Approval>? {
        val row = rows[id]?.takeIf { it.stateAt(step.at) == ApprovalState.OPEN } ?: return null
        check(row, staff.rows.values.toList())?.let { return Resource.error(it) }
        val confirmed = row.copy(state = ApprovalState.CONFIRMED, decided = step, expiresAt = expiresAt)
        rows[id] = confirmed
        return Resource.success(confirmed)
    }

    override suspend fun close(
        id: UUID,
        state: ApprovalState,
        step: ApprovalStep,
    ): Approval? =
        rows[id]
            ?.takeIf { it.stateAt(step.at) == ApprovalState.OPEN }
            ?.copy(state = state, decided = step)
            ?.also { rows[id] = it }

    override suspend fun applied(id: UUID, at: Instant): Approval? {
        crash?.let { throw it }
        return rows[id]
            ?.takeIf { it.state == ApprovalState.CONFIRMED || it.state == ApprovalState.FAILED }
            ?.copy(state = ApprovalState.APPLIED, appliedAt = at, errorCode = null)
            ?.also { rows[id] = it }
    }

    override suspend fun notApplied(
        id: UUID,
        errorCode: String,
        isFinal: Boolean,
    ): Approval? =
        rows[id]
            ?.takeIf { it.state == ApprovalState.CONFIRMED }
            ?.let { it.copy(state = if (isFinal) ApprovalState.FAILED else it.state, errorCode = errorCode) }
            ?.also { rows[id] = it }

    /** When each request's next try to tell people is due. */
    val due = mutableMapOf<UUID, Instant>()

    override suspend fun untold(now: Instant, limit: Int) = rows.values.filter { isUntold(it, now) }.take(limit)

    private fun isUntold(row: Approval, now: Instant) =
        row.stateAt(now) == ApprovalState.OPEN &&
            due[row.id]?.isAfter(now) != true &&
            (row.notices.adminsToldAt == null || row.notices.ownerToldAt == null)

    override suspend fun claimNotices(
        id: UUID,
        now: Instant,
        announcedFrom: Instant,
        nextAt: Instant,
    ): Approval? {
        val row = rows[id]?.takeIf { isUntold(it, now) } ?: return null
        due[id] = nextAt
        return row.copy(notices = row.notices.copy(announcedFrom = announcedFrom)).also { rows[id] = it }
    }

    override suspend fun adminsTold(told: Approval, at: Instant): Approval? {
        val row = rows[told.id]?.takeIf { it.stateAt(at) == ApprovalState.OPEN } ?: return null
        if (row.notices.adminsToldAt != null || row.notices.announcedFrom != told.notices.announcedFrom) return null
        return row
            .copy(
                waitsUntil = told.waitsUntil,
                expiresAt = told.expiresAt,
                notices = row.notices.copy(adminsToldAt = at),
            ).also { rows[row.id] = it }
    }

    override suspend fun ownerTold(id: UUID, at: Instant): Approval? =
        rows[id]
            ?.takeIf { it.notices.ownerToldAt == null }
            ?.let { it.copy(notices = it.notices.copy(ownerToldAt = at)) }
            ?.also { rows[id] = it }

    /** The time each admin was last told, by request and staff id. */
    val announced = mutableMapOf<Pair<UUID, UUID>, Instant>()

    override suspend fun adminsAnnounced(id: UUID) =
        announced.filterKeys { (approval, _) -> approval == id }.mapKeys { (key, _) -> key.second }

    override suspend fun adminAnnounced(
        id: UUID,
        staffId: UUID,
        from: Instant,
    ) {
        announced[id to staffId] = from
    }
}

/** Resend: what it took, by address, and what it refuses. */
class FakeMail : EmailGateway {
    data class Sent(val to: String, val email: Email, val key: String?)

    val sent = CopyOnWriteArrayList<Sent>()

    /** The templates with no id yet, and the addresses it has no answer for. */
    val unset = mutableSetOf<EmailTemplate>()
    val failing = mutableSetOf<String>()

    /** How long it takes over each. */
    var pause: Duration = Duration.ZERO

    override suspend fun send(
        to: String,
        email: Email,
        idempotencyKey: String?,
    ): Resource<EmailReceipt> {
        delay(pause.toMillis())
        if (email.template in unset || to in failing) return Resource.error(IntegrationError.Unavailable("Resend"))
        sent += Sent(to, email, idempotencyKey)
        return Resource.success(EmailReceipt("sent-${sent.size}", "fake"))
    }

    /** Who got the email [template], in order. */
    fun to(template: EmailTemplate) = sent.filter { it.email.template == template }.map { it.to }
}
