package com.circaso.ramp.domain.usecases

import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.models.KesWithdrawCommand
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalPage
import com.circaso.ramp.domain.models.PasskeyAssertion
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.ramp.domain.models.PayoutNumberBook
import com.circaso.ramp.domain.models.PayoutNumberCommand
import com.circaso.ramp.domain.support.KesWithdrawals
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.util.UUID

/** RM22: the merchant's saved M-Pesa numbers and the delay a new one waits (2026-12-30). */
class ListPayoutNumbers(private val withdrawals: KesWithdrawals) {
    suspend operator fun invoke(merchantId: MerchantId, network: Network): Resource<PayoutNumberBook> =
        Resource.success(withdrawals.book(merchantId, network))
}

/** RM22: saves an M-Pesa number, with the PIN; usable after the cooling-off delay. */
class AddPayoutNumber(private val withdrawals: KesWithdrawals) {
    suspend operator fun invoke(
        merchantId: MerchantId,
        network: Network,
        command: PayoutNumberCommand,
    ): Resource<PayoutNumber> = withdrawals.addNumber(merchantId, network, command)
}

/** RM22: removes a saved M-Pesa number, with the PIN. */
class RemovePayoutNumber(private val withdrawals: KesWithdrawals) {
    suspend operator fun invoke(
        merchantId: MerchantId,
        numberId: UUID,
        pin: String,
        passkey: PasskeyAssertion? = null,
    ): Resource<Unit> = withdrawals.removeNumber(merchantId, numberId, pin, passkey)
}

/** RM23: withdraws shillings from the FinoQ payment wallet to a saved, usable number, with the PIN; sent at once. */
class WithdrawKes(private val withdrawals: KesWithdrawals) {
    suspend operator fun invoke(
        merchantId: MerchantId,
        network: Network,
        command: KesWithdrawCommand,
    ): Resource<KesWithdrawal> = withdrawals.withdraw(merchantId, network, command)
}

/** RM23: the merchant's latest KES withdrawals and the limits. */
class ListKesWithdrawals(private val withdrawals: KesWithdrawals) {
    suspend operator fun invoke(merchantId: MerchantId, limit: Int): Resource<KesWithdrawalPage> =
        Resource.success(withdrawals.page(merchantId, limit))
}

/** RM23: one of the merchant's KES withdrawals, asked about first while it is open. */
class GetKesWithdrawal(private val withdrawals: KesWithdrawals) {
    suspend operator fun invoke(merchantId: MerchantId, withdrawalId: UUID): Resource<KesWithdrawal> =
        withdrawals.view(merchantId, withdrawalId)
}
