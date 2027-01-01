package com.circaso.ops.domain.errors

import com.circaso.shared.DomainError
import com.circaso.shared.ErrorKind

/** The ops module's own codes. The two every staff route can answer (`ops.sign_in_required`, `ops.role_forbidden`) are shared-web's. */
sealed class OpsError(override val code: String, override val message: String, override val kind: ErrorKind) :
    DomainError {
    /** Suspending or giving an account back needs a reason, 3 to 500 characters: it is what the audit log keeps. */
    data object ReasonRequired : OpsError(
        "ops.reason_required",
        "Say why, in a few words (3 to 500 characters).",
        ErrorKind.INVALID,
    )

    data object UserNotFound : OpsError("ops.user_not_found", "There is no such user.", ErrorKind.NOT_FOUND)

    data object TransferNotFound : OpsError(
        "ops.transfer_not_found",
        "There is no such transaction.",
        ErrorKind.NOT_FOUND,
    )

    data object DiagnosticLogNotFound : OpsError(
        "ops.diagnostic_log_not_found",
        "There is no such diagnostic log.",
        ErrorKind.NOT_FOUND,
    )

    data object CallNotFound : OpsError("ops.call_not_found", "There is no such call.", ErrorKind.NOT_FOUND)

    data object GroupNotFound : OpsError("ops.group_not_found", "There is no such group.", ErrorKind.NOT_FOUND)

    data object StaffNotFound : OpsError("ops.staff_not_found", "There is no such staff member.", ErrorKind.NOT_FOUND)

    data object StaffExists : OpsError(
        "ops.staff_exists",
        "That email is already on the staff list.",
        ErrorKind.CONFLICT,
    )

    data object EmailInvalid : OpsError("ops.email_invalid", "That isn't an email address.", ErrorKind.INVALID)

    /** Nobody changes their own role or switches themselves off: another admin has to. */
    data object CannotChangeSelf : OpsError(
        "ops.cannot_change_self",
        "Ask another admin to change your own role or access.",
        ErrorKind.CONFLICT,
    )

    /** The ramp's own code: what holds the person isn't what staff read. */
    data object PersonHoldChanged : OpsError(
        "ramp.person_hold_changed",
        "What holds this person changed since you opened it. Read it again before you decide.",
        ErrorKind.CONFLICT,
    )

    /** What holds somebody back is about the staff member's own account, and another ADMIN could decide. */
    data object OwnAccount : OpsError(
        "ops.own_account",
        "This is about your own account. Ask another admin to decide.",
        ErrorKind.CONFLICT,
    )

    /** A bootstrap admin comes from `OPS_BOOTSTRAP_ADMINS` and is changed there, not in the portal. */
    data object StaffFromConfig : OpsError(
        "ops.staff_from_config",
        "This admin comes from the server's settings and can't be changed here.",
        ErrorKind.CONFLICT,
    )

    /** A ticket can only be assigned to active staff who work tickets (SUPPORT or ADMIN). */
    data object AssigneeInvalid : OpsError(
        "ops.assignee_invalid",
        "Tickets can only go to active support staff or admins.",
        ErrorKind.INVALID,
    )

    data object EmailTemplateNotFound : OpsError(
        "ops.email_template_not_found",
        "There is no such email template.",
        ErrorKind.NOT_FOUND,
    )

    /** A template id is the provider's own id: not blank, no spaces, at most 200 characters. */
    data object EmailTemplateInvalid : OpsError(
        "ops.email_template_invalid",
        "That isn't a template id.",
        ErrorKind.INVALID,
    )

    /** The template's id changed since it was read; reload and try again. */
    data object EmailTemplateChanged : OpsError(
        "ops.email_template_changed",
        "Someone else changed this template just now. Reload and try again.",
        ErrorKind.CONFLICT,
    )

    /** No request with this id. */
    data object ApprovalNotFound : OpsError(
        "ops.approval_not_found",
        "There is no such request.",
        ErrorKind.NOT_FOUND,
    )

    /** Decided, withdrawn or expired. */
    data object ApprovalClosed : OpsError(
        "ops.approval_closed",
        "This request was already decided, or its time is over. Reload it.",
        ErrorKind.CONFLICT,
    )

    /** One request at a time for one action on one target. */
    data object ApprovalExists : OpsError(
        "ops.approval_exists",
        "There is already a request for this. Another admin can confirm or refuse it.",
        ErrorKind.CONFLICT,
    )

    /** Refusing is for the others. */
    data object ApprovalOwn : OpsError(
        "ops.approval_own",
        "This is your own request. Withdraw it instead.",
        ErrorKind.CONFLICT,
    )

    /** Withdrawing is for whoever asked. */
    data object ApprovalNotYours : OpsError(
        "ops.approval_not_yours",
        "Only the admin who asked can withdraw this. You can refuse it.",
        ErrorKind.CONFLICT,
    )

    /** Only a confirmed request, still in its time, is applied again. */
    data object ApprovalNotConfirmed : OpsError(
        "ops.approval_not_confirmed",
        "This request isn't waiting to be applied. Reload it.",
        ErrorKind.CONFLICT,
    )

    /** Switched off, or no longer an ADMIN, since they asked (or confirmed). */
    data object ApprovalRequesterGone : OpsError(
        "ops.approval_requester_gone",
        "An admin who agreed to this may no longer do so. Refuse it and ask again.",
        ErrorKind.CONFLICT,
    )

    /** A colleague added today can't confirm what the one who added them asked for. */
    data object ApproverNotEligible : OpsError(
        "ops.approver_not_eligible",
        "Only an admin who has been staff for at least 7 days can do this.",
        ErrorKind.CONFLICT,
    )

    /** Whoever asked can't confirm it, because there is another ADMIN who can. */
    data object ApprovalOtherAdminRequired : OpsError(
        "ops.approval_other_admin_required",
        "You asked for this, so another admin has to confirm it.",
        ErrorKind.CONFLICT,
    )

    /** Asked for by the only ADMIN: nobody confirms it before the time that was announced. */
    data object ApprovalTooEarly : OpsError(
        "ops.approval_too_early",
        "This request can't be confirmed yet. It says from when.",
        ErrorKind.CONFLICT,
    )

    /** Removing a colleague must not make somebody the only ADMIN, who may confirm alone. */
    data object AdminsChangedRecently : OpsError(
        "ops.admins_changed_recently",
        "A colleague's role or access changed within the last 7 days, and there is no other admin. Ask after that.",
        ErrorKind.CONFLICT,
    )

    /** The staff list changed since it was read; reload and try again. */
    data object StaffChanged : OpsError(
        "ops.staff_changed",
        "Someone else changed this staff member just now. Reload and try again.",
        ErrorKind.CONFLICT,
    )
}
