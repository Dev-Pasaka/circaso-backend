package com.circaso.ramp.presentation.services

import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.models.KesWithdrawCommand
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalPage
import com.circaso.ramp.domain.models.PasskeyAssertion
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.ramp.domain.models.PayoutNumberBook
import com.circaso.ramp.domain.models.PayoutNumberCommand
import com.circaso.ramp.domain.usecases.AddPayoutNumber
import com.circaso.ramp.domain.usecases.GetKesWithdrawal
import com.circaso.ramp.domain.usecases.ListKesWithdrawals
import com.circaso.ramp.domain.usecases.ListPayoutNumbers
import com.circaso.ramp.domain.usecases.RemovePayoutNumber
import com.circaso.ramp.domain.usecases.WithdrawKes
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.util.UUID

/** The merchant portal's M-Pesa withdrawals from the FinoQ payment wallet (RM22, RM23; 2026-12-30). */
class KesWithdrawalService(
    private val listNumbers: ListPayoutNumbers,
    private val addNumber: AddPayoutNumber,
    private val removeNumber: RemovePayoutNumber,
    private val withdrawKes: WithdrawKes,
    private val listWithdrawals: ListKesWithdrawals,
    private val getWithdrawal: GetKesWithdrawal,
) {
    suspend fun numbers(merchantId: MerchantId, network: Network): Resource<PayoutNumberBook> =
        listNumbers(merchantId, network)

    suspend fun add(
        merchantId: MerchantId,
        network: Network,
        command: PayoutNumberCommand,
    ): Resource<PayoutNumber> = addNumber(merchantId, network, command)

    suspend fun remove(
        merchantId: MerchantId,
        numberId: UUID,
        pin: String,
        passkey: PasskeyAssertion? = null,
    ): Resource<Unit> = removeNumber(merchantId, numberId, pin, passkey)

    suspend fun withdraw(
        merchantId: MerchantId,
        network: Network,
        command: KesWithdrawCommand,
    ): Resource<KesWithdrawal> = withdrawKes(merchantId, network, command)

    suspend fun withdrawals(merchantId: MerchantId, limit: Int): Resource<KesWithdrawalPage> =
        listWithdrawals(merchantId, limit)

    suspend fun withdrawal(merchantId: MerchantId, withdrawalId: UUID): Resource<KesWithdrawal> =
        getWithdrawal(merchantId, withdrawalId)
}
