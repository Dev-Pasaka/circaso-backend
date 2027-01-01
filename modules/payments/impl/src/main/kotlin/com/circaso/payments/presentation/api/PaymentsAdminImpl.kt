package com.circaso.payments.presentation.api

import com.circaso.integrations.api.PartnerLimits
import com.circaso.payments.api.OpsOfferedPartner
import com.circaso.payments.api.OpsPartnerCheck
import com.circaso.payments.api.OpsPartnerKyc
import com.circaso.payments.api.OpsPartnerLimits
import com.circaso.payments.api.OpsPartnerRoute
import com.circaso.payments.api.OpsPaymentPreviewAccess
import com.circaso.payments.api.OpsPaymentSettings
import com.circaso.payments.api.OpsPaymentSettingsChange
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.api.OpsTopUpCheck
import com.circaso.payments.api.OpsTopUpRoute
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OfferedPartner
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PartnerCheck
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.RouteCheck
import com.circaso.payments.domain.models.TopUpCheck
import com.circaso.payments.domain.support.toView
import com.circaso.payments.presentation.services.PartnerKycService
import com.circaso.payments.presentation.services.PaymentsAdminService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.map
import java.time.Clock
import java.util.UUID

/** `payments:api`'s staff contract, over the service. */
class PaymentsAdminImpl(
    private val payments: PaymentsAdminService,
    private val checks: PartnerKycService,
    private val clock: Clock,
) : PaymentsAdmin {
    override suspend fun settings(network: Network): Resource<OpsPaymentSettings> =
        payments.settings(network).map { it.settings.toOps(it.offered) }

    override suspend fun updateSettings(
        update: OpsPaymentSettingsUpdate,
        by: UUID,
    ): Resource<OpsPaymentSettingsChange> {
        val state =
            OffRampState.entries.firstOrNull { it.name == update.offRampState }
                ?: return Resource.error(PaymentsError.SettingsInvalid("offRampState", "must be OFF, PREVIEW or ON"))
        val onRampState =
            update.onRampState?.let { word ->
                OnRampState.entries.firstOrNull { it.name == word }
                    ?: return Resource.error(PaymentsError.SettingsInvalid("onRampState", "must be OFF, PREVIEW or ON"))
            }
        val onRamp = OnRampChange(onRampState, update.onRampPartners, update.onRampOrdersAllowed)
        val closed = PaymentSettings.closed(update.network, clock.instant())
        val wanted =
            closed.copy(
                offRampState = state,
                offRampPartners = update.offRampPartners,
                ordersAllowed = update.ordersAllowed ?: 0,
                updatedBy = by.toString(),
                version = update.version,
            )
        return payments.updateSettings(wanted, update.ordersAllowed, by.toString(), onRamp).map {
            OpsPaymentSettingsChange(it.before.toOps(it.offered), it.after.toOps(it.offered))
        }
    }

    override suspend fun previewAccess(network: Network): Resource<List<OpsPaymentPreviewAccess>> =
        payments.previewAccess(network).map { people ->
            people.map { OpsPaymentPreviewAccess(it.userId, it.network, it.grantedBy, it.at) }
        }

    override suspend fun setPreviewAccess(
        userId: UserId,
        network: Network,
        enabled: Boolean,
        by: UUID,
    ): Resource<Boolean> = payments.setPreviewAccess(userId, network, enabled, by.toString())

    override suspend fun partnerKyc(userId: UserId, network: Network): Resource<List<OpsPartnerKyc>> =
        checks.standings(userId, network).map { standings -> standings.map { it.toOps() } }

    override suspend fun checkPartner(name: String, network: Network): Resource<OpsPartnerCheck> =
        payments.checkPartner(name, network).map { it.toOps() }

    private fun PaymentSettings.toOps(offered: List<OfferedPartner>) =
        OpsPaymentSettings(
            network = network,
            offRampState = offRampState.name,
            offRampPartners = offRampPartners,
            ordersAllowed = ordersAllowed,
            version = version,
            updatedBy = updatedBy,
            updatedAt = updatedAt,
            onRampState = onRampState.name,
            onRampPartners = onRampPartners,
            onRampOrdersAllowed = onRampOrdersAllowed,
            offered = offered.map { OpsOfferedPartner(it.name, it.isAvailable) },
        )

    private fun PartnerStanding.toOps() =
        OpsPartnerKyc(key.partner, state?.name, consentedAt, consentVersion, readAt, passedAt)

    private fun PartnerCheck.toOps() =
        OpsPartnerCheck(name, network, isAvailable, problem, routes.map { it.toOps() }, topUps?.toOps())

    private fun TopUpCheck.toOps() =
        OpsTopUpCheck(problem, oneTimeCode.name, routes.map { OpsTopUpRoute(it.check.toOps(), it.limits?.toView()) })

    private fun RouteCheck.toOps() =
        OpsPartnerRoute(
            blockchain = route.blockchain,
            asset = route.asset.symbol,
            kind = route.kind.name,
            countryIso = route.countryIso,
            currency = route.currency,
            operator = route.operator?.name,
            carrier = route.carrier,
            tokenAddress = route.tokenAddress,
            contract = contract.name,
            closed = closed?.name,
            limits = limits?.toOps(),
            problem = problem,
        )

    private fun PartnerLimits.toOps() = OpsPartnerLimits(payMin, payMax, receiveMin, receiveMax, receiveStep)
}
