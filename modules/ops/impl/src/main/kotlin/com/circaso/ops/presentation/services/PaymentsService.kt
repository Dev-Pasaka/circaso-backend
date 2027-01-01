package com.circaso.ops.presentation.services

import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.usecases.CheckPaymentPartner
import com.circaso.ops.domain.usecases.GetPartnerKyc
import com.circaso.ops.domain.usecases.GetPaymentPreviewAccess
import com.circaso.ops.domain.usecases.GetPaymentSettings
import com.circaso.ops.domain.usecases.SetPaymentPreviewAccess
import com.circaso.ops.domain.usecases.UpdatePaymentSettings
import com.circaso.payments.api.OpsPartnerCheck
import com.circaso.payments.api.OpsPartnerKyc
import com.circaso.payments.api.OpsPaymentPreviewAccess
import com.circaso.payments.api.OpsPaymentSettings
import com.circaso.payments.api.OpsPaymentSettingsChange
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** Payments for staff (decision 2026-12-31): the switch, its partners, the preview list and a look at a partner. */
class PaymentsService(
    private val getSettings: GetPaymentSettings,
    private val updateSettings: UpdatePaymentSettings,
    private val getPreviewAccess: GetPaymentPreviewAccess,
    private val setPreviewAccess: SetPaymentPreviewAccess,
    private val checkPartner: CheckPaymentPartner,
    private val getPartnerKyc: GetPartnerKyc,
) {
    suspend fun settings(network: Network): Resource<OpsPaymentSettings> = getSettings(network)

    suspend fun updateSettings(
        actor: Actor,
        update: OpsPaymentSettingsUpdate,
        reason: String,
    ): Resource<OpsPaymentSettingsChange> = updateSettings.invoke(actor, update, reason)

    suspend fun previewAccess(network: Network): Resource<List<OpsPaymentPreviewAccess>> = getPreviewAccess(network)

    suspend fun setPreviewAccess(
        actor: Actor,
        userId: UserId,
        network: Network,
        enabled: Boolean,
        reason: String,
    ): Resource<List<OpsPaymentPreviewAccess>> = setPreviewAccess.invoke(actor, userId, network, enabled, reason)

    suspend fun partnerKyc(
        actor: Actor,
        userId: UserId,
        network: Network,
    ): Resource<List<OpsPartnerKyc>> = getPartnerKyc(actor, userId, network)

    suspend fun check(name: String, network: Network): Resource<OpsPartnerCheck> = checkPartner(name, network)
}
