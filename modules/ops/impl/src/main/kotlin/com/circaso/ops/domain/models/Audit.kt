package com.circaso.ops.domain.models

import com.circaso.shared.StaffRole
import java.time.Instant
import java.util.UUID

/**
 * An audit line goes in as [PENDING] before the action runs and is finished as [SUCCEEDED] or [FAILED] after, so an
 * action can never happen without its line: if the process dies half way, the line stays `PENDING` and says so.
 */
enum class AuditOutcome { PENDING, SUCCEEDED, FAILED }

/** What a staff action touched. */
enum class AuditTarget(val wire: String) {
    USER("user"),
    TICKET("ticket"),
    STAFF("staff"),
    SUPPORT_ACCOUNT("support_account"),
    FEE_RULE("fee_rule"),
    LIMIT_RULE("limit_rule"),
    FEE_BOUNDS("fee_bounds"),
    DIAGNOSTIC_LOG("diagnostic_log"),
    WALLET_NETWORK("wallet_network"),
    FEE_DESTINATION("fee_destination"),
    FEE_WITHDRAWAL("fee_withdrawal"),
    RAMP_MERCHANT("ramp_merchant"),
    RAMP_SETTINGS("ramp_settings"),
    RAMP_ENGINE_SETTINGS("ramp_engine_settings"),
    RAMP_PRICING("ramp_pricing"),
    RAMP_ORDER("ramp_order"),
    RAMP_SECURITY_SETTINGS("ramp_security_settings"),
    PAYMENTS_SETTINGS("payments_settings"),
    PAYMENTS_ORDER("payments_order"),
    PAYMENTS_TOP_UP("payments_top_up"),
    EMAIL_TEMPLATE("email_template"),
    APPROVAL("approval"),
    ;

    companion object {
        fun parse(raw: String): AuditTarget? = entries.firstOrNull { it.wire == raw }
    }
}

/** Every staff action the audit log names. The wire form is what the portal filters on. */
enum class AuditAction(val wire: String, val target: AuditTarget) {
    USER_SUSPEND("user.suspend", AuditTarget.USER),
    USER_UNSUSPEND("user.unsuspend", AuditTarget.USER),
    USERS_PENDING_DELETE("users.pending_delete", AuditTarget.USER),
    TICKET_REPLY("ticket.reply", AuditTarget.TICKET),
    TICKET_NOTE("ticket.note", AuditTarget.TICKET),
    TICKET_ASSIGN("ticket.assign", AuditTarget.TICKET),
    TICKET_STATUS("ticket.status", AuditTarget.TICKET),
    STAFF_ADD("staff.add", AuditTarget.STAFF),
    STAFF_UPDATE("staff.update", AuditTarget.STAFF),
    STAFF_DEV_LOGIN("staff.dev_login", AuditTarget.STAFF),
    SUPPORT_ACCOUNT_CREATE("support_account.create", AuditTarget.SUPPORT_ACCOUNT),
    FEE_RULE_CREATE("fee_rule.create", AuditTarget.FEE_RULE),
    FEE_RULE_CHANGE("fee_rule.change", AuditTarget.FEE_RULE),
    FEE_RULE_END("fee_rule.end", AuditTarget.FEE_RULE),
    LIMIT_RULE_CREATE("limit_rule.create", AuditTarget.LIMIT_RULE),
    LIMIT_RULE_CHANGE("limit_rule.change", AuditTarget.LIMIT_RULE),
    LIMIT_RULE_END("limit_rule.end", AuditTarget.LIMIT_RULE),
    FEE_BOUNDS_UPDATE("fee_bounds.update", AuditTarget.FEE_BOUNDS),
    DIAGNOSTICS_READ("diagnostics.read", AuditTarget.DIAGNOSTIC_LOG),
    USER_NETWORK_ACCESS("user.network_access", AuditTarget.USER),
    WALLET_NETWORK_UPDATE("wallet_network.update", AuditTarget.WALLET_NETWORK),
    FEE_DESTINATION_ADD("fee_destination.add", AuditTarget.FEE_DESTINATION),
    FEE_DESTINATION_REMOVE("fee_destination.remove", AuditTarget.FEE_DESTINATION),
    FEE_WITHDRAWAL_CREATE("fee_withdrawal.create", AuditTarget.FEE_WITHDRAWAL),
    RAMP_MERCHANT_APPROVE("ramp_merchant.approve", AuditTarget.RAMP_MERCHANT),
    RAMP_MERCHANT_SUSPEND("ramp_merchant.suspend", AuditTarget.RAMP_MERCHANT),
    RAMP_SETTINGS_UPDATE("ramp_settings.update", AuditTarget.RAMP_SETTINGS),
    RAMP_PREVIEW_ACCESS("user.ramp_preview_access", AuditTarget.USER),
    RAMP_BLOCK("user.ramp_block", AuditTarget.USER),
    RAMP_UNBLOCK("user.ramp_unblock", AuditTarget.USER),
    RAMP_VERIFICATION_RESET("user.ramp_verification_reset", AuditTarget.USER),
    RAMP_MERCHANT_VERIFICATION_RESET("ramp_merchant.verification_reset", AuditTarget.RAMP_MERCHANT),
    RAMP_VERIFICATION_KEEP_OWNER("user.ramp_verification_keep_owner", AuditTarget.USER),
    RAMP_MERCHANT_VERIFICATION_KEEP_OWNER("ramp_merchant.verification_keep_owner", AuditTarget.RAMP_MERCHANT),
    RAMP_PERSON_HOLD_READ("user.ramp_person_hold_read", AuditTarget.USER),
    RAMP_PERSON_HOLD_CLEAR("user.ramp_person_hold_clear", AuditTarget.USER),
    RAMP_ENGINE_SETTINGS_UPDATE("ramp_engine_settings.update", AuditTarget.RAMP_ENGINE_SETTINGS),
    RAMP_PRICING_UPDATE("ramp_pricing.update", AuditTarget.RAMP_PRICING),
    RAMP_MERCHANT_TIER("ramp_merchant.tier", AuditTarget.RAMP_MERCHANT),
    RAMP_ORDER_RESOLVE("ramp_order.resolve", AuditTarget.RAMP_ORDER),
    RAMP_MERCHANT_WITHDRAWALS_UNLOCK("ramp_merchant.withdrawals_unlock", AuditTarget.RAMP_MERCHANT),
    RAMP_SECURITY_SETTINGS_UPDATE("ramp_security_settings.update", AuditTarget.RAMP_SECURITY_SETTINGS),
    PAYMENTS_SETTINGS_UPDATE("payments_settings.update", AuditTarget.PAYMENTS_SETTINGS),
    PAYMENTS_ORDER_CHECK("payments_order.check", AuditTarget.PAYMENTS_ORDER),
    PAYMENTS_TOP_UP_CHECK("payments_top_up.check", AuditTarget.PAYMENTS_TOP_UP),
    PAYMENTS_PREVIEW_ACCESS("user.payments_preview_access", AuditTarget.USER),
    PAYMENTS_PARTNER_KYC_READ("user.partner_kyc_read", AuditTarget.USER),
    EMAIL_TEMPLATE_SET("email_template.set", AuditTarget.EMAIL_TEMPLATE),
    APPROVAL_REQUEST("approval.request", AuditTarget.APPROVAL),
    APPROVAL_CONFIRM("approval.confirm", AuditTarget.APPROVAL),
    APPROVAL_REFUSE("approval.refuse", AuditTarget.APPROVAL),
    APPROVAL_WITHDRAW("approval.withdraw", AuditTarget.APPROVAL),
    ;

    companion object {
        fun parse(raw: String): AuditAction? = entries.firstOrNull { it.wire == raw }
    }
}

/**
 * One staff action: who ([actorId], their email and role at the time), what ([action]), on what ([targetId]), why
 * ([reason], required for a suspension), when ([at]) and how it ended. [detail] is a short, non-personal note of what
 * changed (`role FINANCE→SUPPORT`, `status RESOLVED`; for a fee or limit rule, the version before and after); never a
 * message body.
 */
data class AuditEntry(
    val id: UUID,
    val actorId: UUID,
    val actorEmail: String,
    val actorRole: StaffRole,
    /** [AuditAction.wire]; kept as text so a line written by a newer build still reads after a rollback. */
    val action: String,
    val targetType: String,
    val targetId: String?,
    val reason: String?,
    val detail: String?,
    val outcome: AuditOutcome,
    val errorCode: String?,
    val requestId: String?,
    val at: Instant,
) {
    override fun toString(): String = "AuditEntry($id, $action, $outcome)"
}

/** The audit page's filters; every one optional. */
data class AuditFilter(
    val actorId: UUID? = null,
    val action: AuditAction? = null,
    val target: AuditTarget? = null,
    val targetId: String? = null,
)

data class AuditPage(val items: List<AuditEntry>, val nextCursor: String?)
