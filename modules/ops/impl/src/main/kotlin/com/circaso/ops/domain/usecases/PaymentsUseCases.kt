package com.circaso.ops.domain.usecases

import com.circaso.identity.api.AccountAdmin
import com.circaso.ops.domain.errors.OpsError
import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.AuditAction
import com.circaso.ops.domain.support.AuditTrail
import com.circaso.ops.domain.support.Reasons
import com.circaso.payments.api.OpsPartnerCheck
import com.circaso.payments.api.OpsPartnerKyc
import com.circaso.payments.api.OpsPaymentPreviewAccess
import com.circaso.payments.api.OpsPaymentSettings
import com.circaso.payments.api.OpsPaymentSettingsChange
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.flatMap

/** One network's payment settings, and the partners staff may choose from. */
class GetPaymentSettings(private val payments: PaymentsAdmin) {
    suspend operator fun invoke(network: Network): Resource<OpsPaymentSettings> = payments.settings(network)
}

/** Replaces one network's payment settings. A reason is required; the audit line says what changed, by name. */
class UpdatePaymentSettings(private val payments: PaymentsAdmin, private val trail: AuditTrail) {
    suspend operator fun invoke(
        actor: Actor,
        update: OpsPaymentSettingsUpdate,
        reason: String,
    ): Resource<OpsPaymentSettingsChange> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        return trail.record<OpsPaymentSettingsChange>(
            actor,
            AuditAction.PAYMENTS_SETTINGS_UPDATE,
            update.network.name,
            reason = why,
            detail = "offRampState ${update.offRampState}" + update.onRampState?.let { "; onRampState $it" }.orEmpty(),
            outcome = { describe(it) },
        ) { payments.updateSettings(update, actor.staffId) }
    }

    private fun describe(change: OpsPaymentSettingsChange): String {
        val before = change.before
        val after = change.after
        val parts = mutableListOf("v${before.version}→v${after.version}")
        if (before.offRampState != after.offRampState) {
            parts += "offRampState ${before.offRampState}→${after.offRampState}"
        }
        if (before.offRampPartners != after.offRampPartners) {
            parts += "offRampPartners ${names(before.offRampPartners)}→${names(after.offRampPartners)}"
        }
        if (before.ordersAllowed != after.ordersAllowed) {
            parts += "ordersAllowed ${before.ordersAllowed}→${after.ordersAllowed}"
        }
        if (before.onRampState != after.onRampState) {
            parts += "onRampState ${before.onRampState}→${after.onRampState}"
        }
        if (before.onRampPartners != after.onRampPartners) {
            parts += "onRampPartners ${names(before.onRampPartners)}→${names(after.onRampPartners)}"
        }
        if (before.onRampOrdersAllowed != after.onRampOrdersAllowed) {
            parts += "onRampOrdersAllowed ${before.onRampOrdersAllowed}→${after.onRampOrdersAllowed}"
        }
        return parts.joinToString("; ")
    }

    private fun names(partners: List<String>): String = partners.joinToString(",").ifEmpty { "none" }
}

/** Who may cash out through a partner on a network while it is in PREVIEW. */
class GetPaymentPreviewAccess(private val payments: PaymentsAdmin) {
    suspend operator fun invoke(network: Network): Resource<List<OpsPaymentPreviewAccess>> =
        payments.previewAccess(network)
}

/** Puts a person on a network's list, or takes them off. A reason is required and audited; the person must exist. */
class SetPaymentPreviewAccess(
    private val accounts: AccountAdmin,
    private val payments: PaymentsAdmin,
    private val trail: AuditTrail,
) {
    suspend operator fun invoke(
        actor: Actor,
        userId: UserId,
        network: Network,
        enabled: Boolean,
        reason: String,
    ): Resource<List<OpsPaymentPreviewAccess>> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        accounts.account(userId) ?: return Resource.error(OpsError.UserNotFound)
        return trail
            .record<Boolean>(
                actor,
                AuditAction.PAYMENTS_PREVIEW_ACCESS,
                userId.toString(),
                reason = why,
                detail = "${if (enabled) "grant" else "revoke"} $network",
            ) { payments.setPreviewAccess(userId, network, enabled, actor.staffId) }
            .flatMap { payments.previewAccess(network) }
    }
}

/**
 * Where one person stood with the payment partners' identity checks when they were last read. Nobody is asked about
 * them, and the look is audited, as it is about one person.
 */
class GetPartnerKyc(
    private val accounts: AccountAdmin,
    private val payments: PaymentsAdmin,
    private val trail: AuditTrail,
) {
    suspend operator fun invoke(
        actor: Actor,
        userId: UserId,
        network: Network,
    ): Resource<List<OpsPartnerKyc>> {
        accounts.account(userId) ?: return Resource.error(OpsError.UserNotFound)
        return trail.record<List<OpsPartnerKyc>>(
            actor,
            AuditAction.PAYMENTS_PARTNER_KYC_READ,
            userId.toString(),
            detail = network.name,
        ) { payments.partnerKyc(userId, network) }
    }
}

/** What a partner offers right now. Only reads: never a quote or an order, and nobody is named to the partner. */
class CheckPaymentPartner(private val payments: PaymentsAdmin) {
    suspend operator fun invoke(name: String, network: Network): Resource<OpsPartnerCheck> =
        payments.checkPartner(name, network)
}
