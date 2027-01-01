package com.circaso.payments.presentation.services

import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.PartnerCheck
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.models.SettingsChange
import com.circaso.payments.domain.models.SettingsView
import com.circaso.payments.domain.usecases.CheckPartner
import com.circaso.payments.domain.usecases.GetSettings
import com.circaso.payments.domain.usecases.ListPreviewAccess
import com.circaso.payments.domain.usecases.SetPreviewAccess
import com.circaso.payments.domain.usecases.UpdateSettings
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/** What staff ask payments, behind `payments:api`'s `PaymentsAdmin`: each method is one use case. */
class PaymentsAdminService(
    private val getSettings: GetSettings,
    private val updateSettingsUseCase: UpdateSettings,
    private val listPreviewAccess: ListPreviewAccess,
    private val setPreviewAccessUseCase: SetPreviewAccess,
    private val checkPartnerUseCase: CheckPartner,
) {
    suspend fun settings(network: Network): Resource<SettingsView> = getSettings(network)

    suspend fun updateSettings(
        settings: PaymentSettings,
        ordersAllowed: Int?,
        by: String,
        onRamp: OnRampChange,
    ): Resource<SettingsChange> = updateSettingsUseCase(settings, ordersAllowed, by, onRamp)

    suspend fun previewAccess(network: Network): Resource<List<PreviewAccess>> = listPreviewAccess(network)

    suspend fun setPreviewAccess(
        userId: UserId,
        network: Network,
        enabled: Boolean,
        by: String,
    ): Resource<Boolean> = setPreviewAccessUseCase(userId, network, enabled, by)

    suspend fun checkPartner(name: String, network: Network): Resource<PartnerCheck> =
        checkPartnerUseCase(name, network)
}
