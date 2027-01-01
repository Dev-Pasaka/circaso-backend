package com.circaso.ops.domain.usecases

import com.circaso.ops.domain.errors.OpsError
import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalPage
import com.circaso.ops.domain.models.ApprovalPath
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.models.ApprovalView
import com.circaso.ops.domain.models.AuditAction
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.ops.domain.support.ApprovalNotifier
import com.circaso.ops.domain.support.ApprovalRules
import com.circaso.ops.domain.support.ApprovedActions
import com.circaso.ops.domain.support.AuditTrail
import com.circaso.ops.domain.support.Reasons
import com.circaso.shared.Resource
import com.circaso.shared.Uuid7
import com.circaso.shared.flatMap
import com.circaso.shared.map
import java.time.Clock
import java.time.Instant
import java.util.UUID

// Decisions that take two ADMINs (2027-01-01): one asks, another confirms or refuses, the first may withdraw. Where
// there is no other, the first confirms after a wait (`ApprovalRules`).

/** The requests waiting for somebody ([isPending]), or all of them, newest first. */
class ListApprovals(
    private val approvals: ApprovalRepository,
    private val rules: ApprovalRules,
    private val clock: Clock,
) {
    suspend operator fun invoke(
        viewer: Actor,
        isPending: Boolean,
        before: UUID?,
        limit: Int,
    ): Resource<ApprovalPage> {
        val rows = approvals.list(isPending, clock.instant(), before, limit + 1)
        val page = rows.take(limit)
        val next = page.lastOrNull()?.takeIf { rows.size > limit }
        return Resource.success(ApprovalPage(rules.views(page, viewer), next?.id?.toString()))
    }
}

/** An ADMIN asks for [ApprovalSubject]; nothing happens to its target until the request is confirmed. */
class RequestApproval(
    private val approvals: ApprovalRepository,
    private val actions: ApprovedActions,
    private val rules: ApprovalRules,
    private val trail: AuditTrail,
    private val notifier: ApprovalNotifier,
    private val alerts: ApprovalAlerts,
    private val clock: Clock,
) {
    suspend operator fun invoke(
        actor: Actor,
        subject: ApprovalSubject,
        reason: String,
    ): Resource<ApprovalView> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        val now = clock.instant()
        val id = Uuid7.generate(now)
        val opened =
            trail.record<Approval>(
                actor,
                AuditAction.APPROVAL_REQUEST,
                id.toString(),
                reason = why,
                detail = subject.describe(),
                outcome = { "${subject.describe()}, ${it.path()}" },
            ) {
                actions.check(subject).flatMap {
                    approvals.open { staff -> draft(id, actor, subject, why, staff, now) }
                        ?: Resource.error(OpsError.ApprovalExists)
                }
            }
        return opened.map { written ->
            val approval = notifier.tellBriefly(written)
            if (approval.waitsUntil != null) alerts.waitsForItsRequester(approval)
            rules.views(listOf(approval), actor).single()
        }
    }

    private fun draft(
        id: UUID,
        actor: Actor,
        subject: ApprovalSubject,
        why: String,
        staff: List<Staff>,
        now: Instant,
    ): Resource<Approval> =
        rules.waitsUntil(actor, staff, now).map { from ->
            Approval(
                id = id,
                subject = subject,
                requested = ApprovalStep(actor.staffId, actor.email, now, why),
                waitsUntil = from,
                expiresAt = rules.expiry(subject.action.validity, now, from),
                state = ApprovalState.OPEN,
                decided = null,
                appliedAt = null,
                errorCode = null,
            )
        }

    private fun Approval.path() = if (waitsUntil == null) ApprovalPath.SECOND_ADMIN else ApprovalPath.WAIT
}

/**
 * Another ADMIN agrees, or the only one does after the wait, and the action is done at once. Who may is decided again
 * with the staff list locked. The answer is the request as it stands: `APPLIED`, `FAILED` (its target had moved), or
 * `CONFIRMED` when it isn't known to be done.
 */
class ConfirmApproval(
    private val approvals: ApprovalRepository,
    private val actions: ApprovedActions,
    private val rules: ApprovalRules,
    private val trail: AuditTrail,
    private val clock: Clock,
) {
    suspend operator fun invoke(
        actor: Actor,
        id: UUID,
        reason: String,
    ): Resource<ApprovalView> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        val asked = approvals.find(id) ?: return Resource.error(OpsError.ApprovalNotFound)
        val now = clock.instant()
        val step = ApprovalStep(actor.staffId, actor.email, now, why)
        val confirmed =
            trail.record<Approval>(
                actor,
                AuditAction.APPROVAL_CONFIRM,
                id.toString(),
                reason = why,
                detail = asked.subject.describe(),
            ) {
                approvals.confirm(id, step, now.plus(asked.subject.action.validity)) { row, staff ->
                    rules.objectionToConfirming(row, actor, staff, now)
                } ?: Resource.error(OpsError.ApprovalClosed)
            }
        return when (confirmed) {
            is Resource.Error -> confirmed
            is Resource.Success -> rules.seen(actions.apply(actor, confirmed.data), actor)
        }
    }
}

/**
 * Tries a confirmed request again, by any ADMIN: the process may have stopped between the decision and the action.
 * Whoever agreed must still be allowed to; otherwise it is over, and has to be asked for again.
 */
class ApplyApproval(
    private val approvals: ApprovalRepository,
    private val actions: ApprovedActions,
    private val rules: ApprovalRules,
    private val clock: Clock,
) {
    suspend operator fun invoke(actor: Actor, id: UUID): Resource<ApprovalView> {
        val approval = approvals.find(id) ?: return Resource.error(OpsError.ApprovalNotFound)
        return when (approval.stateAt(clock.instant())) {
            ApprovalState.APPLIED -> {
                rules.seen(approval, actor)
            }

            ApprovalState.CONFIRMED -> {
                val objection = OpsError.ApprovalRequesterGone.takeUnless { rules.stillAgreed(approval) }
                rules.seen(actions.apply(actor, approval, objection), actor)
            }

            else -> {
                Resource.error(OpsError.ApprovalNotConfirmed)
            }
        }
    }
}

/** Another ADMIN says no. Whoever asked withdraws instead. */
class RefuseApproval(
    private val approvals: ApprovalRepository,
    private val rules: ApprovalRules,
    private val trail: AuditTrail,
    private val clock: Clock,
) {
    suspend operator fun invoke(
        actor: Actor,
        id: UUID,
        reason: String,
    ): Resource<ApprovalView> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        val asked = approvals.find(id) ?: return Resource.error(OpsError.ApprovalNotFound)
        val step = ApprovalStep(actor.staffId, actor.email, clock.instant(), why)
        return trail
            .record<Approval>(
                actor,
                AuditAction.APPROVAL_REFUSE,
                id.toString(),
                reason = why,
                detail = asked.subject.describe(),
            ) {
                if (asked.isRequestedBy(actor)) {
                    Resource.error(OpsError.ApprovalOwn)
                } else {
                    approvals.close(id, ApprovalState.REFUSED, step)?.let { Resource.success(it) }
                        ?: Resource.error(OpsError.ApprovalClosed)
                }
            }.flatMap { rules.seen(it, actor) }
    }
}

/** Whoever asked takes it back, until somebody decided. */
class WithdrawApproval(
    private val approvals: ApprovalRepository,
    private val rules: ApprovalRules,
    private val trail: AuditTrail,
    private val clock: Clock,
) {
    suspend operator fun invoke(
        actor: Actor,
        id: UUID,
        reason: String,
    ): Resource<ApprovalView> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        val asked = approvals.find(id) ?: return Resource.error(OpsError.ApprovalNotFound)
        val step = ApprovalStep(actor.staffId, actor.email, clock.instant(), why)
        return trail
            .record<Approval>(
                actor,
                AuditAction.APPROVAL_WITHDRAW,
                id.toString(),
                reason = why,
                detail = asked.subject.describe(),
            ) {
                if (!asked.isRequestedBy(actor)) {
                    Resource.error(OpsError.ApprovalNotYours)
                } else {
                    approvals.close(id, ApprovalState.WITHDRAWN, step)?.let { Resource.success(it) }
                        ?: Resource.error(OpsError.ApprovalClosed)
                }
            }.flatMap { rules.seen(it, actor) }
    }
}

/** Tries again to tell people of the requests somebody hasn't been told of. The answer is how many were tried. */
class TellOfApprovals(
    private val approvals: ApprovalRepository,
    private val notifier: ApprovalNotifier,
    private val clock: Clock,
) {
    suspend operator fun invoke(): Resource<Int> {
        val waiting = approvals.untold(clock.instant(), BATCH)
        waiting.forEach { notifier.tell(it) }
        return Resource.success(waiting.size)
    }

    private companion object {
        const val BATCH = 50
    }
}

/** What the audit line of a step says it is about: the action, the environment and the target's id. */
private fun ApprovalSubject.describe() = "${action.wire} $environment $targetId"

private suspend fun ApprovalRules.seen(approval: Approval, by: Actor): Resource<ApprovalView> =
    Resource.success(views(listOf(approval), by).single())
