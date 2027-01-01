package com.circaso.ops.domain.support

import com.circaso.ops.domain.errors.OpsError
import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalPath
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalView
import com.circaso.ops.domain.models.Staff
import com.circaso.shared.DomainError
import com.circaso.shared.Resource
import com.circaso.shared.StaffRole
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Who may take part in a decision that needs two ADMINs, and what a single one may do instead. Everything is decided
 * from the staff list as it was just read, which the caller keeps locked while it matters.
 *
 * Eligible is an active ADMIN who joined, and whose role and access last changed, at least [STANDING] ago: an admin
 * can't add, promote or switch on a colleague and confirm their own request with them the same day. When there is
 * nobody else, whoever asked may confirm after a wait. That must not be a way around a colleague: one whose role or
 * access changed in the last [STANDING] still counts, so removing them takes longer than asking them.
 */
class ApprovalRules(private val roster: StaffRoster, private val settings: OpsSettings, private val clock: Clock) {
    private enum class Others { SOMEBODY, CHANGED_RECENTLY, NOBODY }

    /**
     * Until when the request [actor] makes at [now] waits for them; null when another ADMIN confirms it. Nobody was
     * told yet, so this is the long wait; [ApprovalNotifier] shortens it.
     */
    fun waitsUntil(
        actor: Actor,
        rows: List<Staff>,
        now: Instant,
    ): Resource<Instant?> {
        val everyone = roster.everyone(rows)
        if (!isEligible(everyone.find(actor), now)) return Resource.error(OpsError.ApproverNotEligible)
        return when (others(everyone, actor, now)) {
            Others.SOMEBODY -> Resource.success(null)
            Others.CHANGED_RECENTLY -> Resource.error(OpsError.AdminsChangedRecently)
            Others.NOBODY -> Resource.success(now.plus(settings.untoldWait))
        }
    }

    /**
     * Why [actor] may not decide alone on what is their own, or null while there is no other active ADMIN, however
     * new: one ADMIN is enough for it, so any colleague can. Nor right after a colleague was removed or demoted.
     */
    suspend fun objectionToOwnCase(actor: Actor): DomainError? {
        val everyone = roster.all(MAX_STAFF)
        val rest = everyone.filter { it.id != actor.staffId && it.email != actor.email }
        return when {
            rest.any { it.active && it.role == StaffRole.ADMIN } -> OpsError.OwnAccount
            others(everyone, actor, clock.instant()) == Others.NOBODY -> null
            else -> OpsError.AdminsChangedRecently
        }
    }

    /** Until when a request made at [now] can be confirmed. */
    fun expiry(
        approvalFor: Duration,
        now: Instant,
        waitsUntil: Instant?,
    ): Instant = waitsUntil?.plus(settings.soleAdminWindow) ?: now.plus(approvalFor)

    /** Why [actor] can't confirm [approval] at [now], or null. */
    fun objectionToConfirming(
        approval: Approval,
        actor: Actor,
        rows: List<Staff>,
        now: Instant,
    ): DomainError? {
        val everyone = roster.everyone(rows)
        return when {
            !isEligible(everyone.find(actor), now) -> OpsError.ApproverNotEligible

            approval.isRequestedBy(actor) -> objectionToOwn(approval, actor, everyone, now)

            !isEligible(
                everyone.firstOrNull { it.id == approval.requested.staffId },
                now,
            ) -> OpsError.ApprovalRequesterGone

            else -> OpsError.ApprovalTooEarly.takeIf { approval.waitsUntil?.isAfter(now) == true }
        }
    }

    private fun objectionToOwn(
        approval: Approval,
        actor: Actor,
        everyone: List<Staff>,
        now: Instant,
    ): DomainError? {
        val from = approval.waitsUntil ?: return OpsError.ApprovalOtherAdminRequired
        return when (others(everyone, actor, now)) {
            Others.SOMEBODY -> OpsError.ApprovalOtherAdminRequired
            Others.CHANGED_RECENTLY -> OpsError.AdminsChangedRecently
            Others.NOBODY -> OpsError.ApprovalTooEarly.takeIf { now.isBefore(from) }
        }
    }

    /** Whether whoever agreed to [approval] still may, asked before a confirmed request is tried again. */
    suspend fun stillAgreed(approval: Approval): Boolean {
        val confirmer = approval.decided ?: return false
        val agreed = setOf(approval.requested.staffId, confirmer.staffId)
        val people = roster.byIds(agreed)
        return agreed.all { isEligible(people[it], clock.instant()) }
    }

    /** [approvals] as [viewer] sees them now, with who may confirm each. */
    suspend fun views(approvals: List<Approval>, viewer: Actor): List<ApprovalView> {
        if (approvals.isEmpty()) return emptyList()
        val now = clock.instant()
        val everyone = roster.all(MAX_STAFF)
        return approvals.map { view(it, viewer, everyone, now) }
    }

    private fun view(
        approval: Approval,
        viewer: Actor,
        everyone: List<Staff>,
        now: Instant,
    ): ApprovalView {
        val isOpen = approval.stateAt(now) == ApprovalState.OPEN
        val waitsForRequester = approval.waitsUntil != null && !(isOpen && hasOther(approval, everyone, now))
        return ApprovalView(
            approval = approval,
            path = if (waitsForRequester) ApprovalPath.WAIT else ApprovalPath.SECOND_ADMIN,
            confirmableFrom = approval.waitsUntil ?: approval.requested.at,
            isMine = approval.isRequestedBy(viewer),
            objection =
                if (isOpen) objectionToConfirming(approval, viewer, everyone, now) else OpsError.ApprovalClosed,
        )
    }

    /** Whether there is another ADMIN by now, which makes a wait their decision. */
    private fun hasOther(
        approval: Approval,
        everyone: List<Staff>,
        now: Instant,
    ): Boolean {
        val requester = approval.requested
        val asked = Actor(requester.staffId, requester.email, StaffRole.ADMIN, null)
        return others(everyone, asked, now) == Others.SOMEBODY
    }

    private fun others(
        everyone: List<Staff>,
        actor: Actor,
        now: Instant,
    ): Others {
        val rest = everyone.filter { it.id != actor.staffId && it.email != actor.email }
        return when {
            rest.any { isEligible(it, now) } -> Others.SOMEBODY
            rest.any { mayHaveBeenEligible(it, now) } -> Others.CHANGED_RECENTLY
            else -> Others.NOBODY
        }
    }

    private fun isEligible(staff: Staff?, now: Instant): Boolean =
        staff != null &&
            staff.active &&
            staff.role == StaffRole.ADMIN &&
            !staff.createdAt.plus(STANDING).isAfter(now) &&
            !staff.updatedAt.plus(STANDING).isAfter(now)

    /**
     * The row doesn't say what somebody was before their last change, so any recent change to a colleague of long
     * enough standing counts, as if it had taken an ADMIN away: one made an ADMIN, or switched on again, included.
     */
    private fun mayHaveBeenEligible(staff: Staff, now: Instant): Boolean =
        staff.updatedAt.plus(STANDING).isAfter(now) && !staff.createdAt.plus(STANDING).isAfter(staff.updatedAt)

    private fun List<Staff>.find(actor: Actor): Staff? = firstOrNull { it.id == actor.staffId }

    private companion object {
        val STANDING: Duration = Duration.ofDays(7)
        const val MAX_STAFF = 500
    }
}
