package com.circaso.ops.domain.support

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorKind
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.CancellationException
import java.time.Clock

/**
 * Does what two ADMINs agreed to. The action is the ramp's and has its own transaction, so it can happen without the
 * request hearing of it; a confirmed request is therefore tried again until it is known how it ended. That is safe:
 * the ramp acts only on the reading that was confirmed, and answers a second attempt that there is nothing left to do.
 */
class ApprovedActions(
    private val approvals: ApprovalRepository,
    private val ramp: RampAdmin,
    private val trail: AuditTrail,
    private val alerts: ApprovalAlerts,
    private val clock: Clock,
) {
    /** What the ramp would answer to [subject] now, changing nothing. */
    suspend fun check(subject: ApprovalSubject): Resource<Unit> =
        when (subject.action) {
            ApprovalAction.RESET_USER_VERIFICATION -> {
                ramp.checkVerifiedUserReset(user(subject), subject.environment, subject.version)
            }

            ApprovalAction.RESET_MERCHANT_VERIFICATION -> {
                ramp.checkVerifiedMerchantReset(merchant(subject), subject.environment, subject.version)
            }
        }

    /**
     * The confirmed [approval] as it stands after one attempt, made by [actor]. With an [objection] nothing is done and
     * the request is over, with an audit line that says so.
     */
    suspend fun apply(
        actor: Actor,
        approval: Approval,
        objection: DomainError? = null,
    ): Approval {
        val errorCode =
            try {
                when (val done = act(actor, approval, objection)) {
                    is Resource.Success -> {
                        return approvals.applied(approval.id, clock.instant()) ?: latest(approval)
                    }

                    is Resource.Error -> {
                        val mayPass = done.error.kind in PASSING
                        if (!mayPass) {
                            return approvals.notApplied(approval.id, done.error.code, true) ?: latest(approval)
                        }
                        done.error.code
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alerts.notApplied(approval, e.javaClass.name)
                UNKNOWN
            }
        return approvals.notApplied(approval.id, errorCode, false) ?: latest(approval)
    }

    private suspend fun act(
        actor: Actor,
        approval: Approval,
        objection: DomainError?,
    ): Resource<Boolean> {
        val subject = approval.subject
        val what = "reset ${subject.environment}"
        return trail.record<Boolean>(
            actor,
            subject.action.audit,
            subject.targetId,
            reason = approval.requested.reason,
            detail = "$what, approval ${approval.id}",
            outcome = { "$what: ${if (it) "removed" else "nothing to remove"}, approval ${approval.id}" },
        ) {
            if (objection != null) Resource.error(objection) else reset(subject)
        }
    }

    private suspend fun reset(subject: ApprovalSubject): Resource<Boolean> =
        when (subject.action) {
            ApprovalAction.RESET_USER_VERIFICATION -> {
                ramp.resetVerifiedUser(user(subject), subject.environment, subject.version)
            }

            ApprovalAction.RESET_MERCHANT_VERIFICATION -> {
                ramp.resetVerifiedMerchant(merchant(subject), subject.environment, subject.version)
            }
        }

    /** Another attempt settled it first. */
    private suspend fun latest(approval: Approval): Approval = approvals.find(approval.id) ?: approval

    private fun user(subject: ApprovalSubject) = requireNotNull(UserId.parse(subject.targetId))

    private fun merchant(subject: ApprovalSubject) = requireNotNull(MerchantId.parse(subject.targetId))

    private companion object {
        /** Worth trying again; every other refusal is about the target itself and won't change by waiting. */
        val PASSING =
            setOf(ErrorKind.UPSTREAM, ErrorKind.UNAVAILABLE, ErrorKind.INTERNAL, ErrorKind.RATE_LIMITED)
        const val UNKNOWN = "internal.error"
    }
}
