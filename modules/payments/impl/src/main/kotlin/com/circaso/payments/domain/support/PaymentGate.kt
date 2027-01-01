package com.circaso.payments.domain.support

import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.repositories.PreviewAccessRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/**
 * Who may **start** a payout through a partner. Asked before a new quote or order and never after: an order already
 * made is confirmed, read back and finished whatever the switch says, or someone's USDC would be stranded.
 */
class PaymentGate(private val settings: SettingsBook, private val preview: PreviewAccessRepository) {
    /** [network]'s settings when payouts are open to [userId] there; `payments.unavailable` otherwise. */
    suspend fun open(userId: UserId, network: Network): Resource<PaymentSettings> {
        val current = settings.of(network)
        val isOpen =
            when (current.offRampState) {
                OffRampState.OFF -> false
                OffRampState.PREVIEW -> preview.has(userId, network)
                OffRampState.ON -> true
            }
        return answer(isOpen, current)
    }

    /** [open] for starting a top-up, which has its own switch and partners. */
    suspend fun openOnRamp(userId: UserId, network: Network): Resource<PaymentSettings> {
        val current = settings.of(network)
        val isOpen =
            when (current.onRampState) {
                OnRampState.OFF -> false
                OnRampState.PREVIEW -> preview.has(userId, network)
                OnRampState.ON -> true
            }
        return answer(isOpen, current)
    }

    private fun answer(isOpen: Boolean, settings: PaymentSettings): Resource<PaymentSettings> =
        if (isOpen) Resource.success(settings) else Resource.error(PaymentsError.Unavailable)
}
