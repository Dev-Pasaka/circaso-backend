package com.circaso.wallet.domain.usecases

import com.circaso.wallet.api.TransferId
import com.circaso.wallet.api.TransferSummary
import com.circaso.wallet.domain.models.Transfer
import com.circaso.wallet.domain.repositories.TransferRepository
import com.circaso.wallet.domain.support.Amounts
import java.util.UUID

/** `Wallets.transfer`, for another module (chama links a group's payment to the transfer that paid it). */
class LookupTransfer(private val transfers: TransferRepository) {
    suspend operator fun invoke(transferId: TransferId): TransferSummary? = transfers.find(transferId)?.let(::summaryOf)
}

/** `Wallets.transferForOrder`: the transfer that pays a cash-out order, for whoever may have missed its event. */
class FindTransferForOrder(private val transfers: TransferRepository) {
    suspend operator fun invoke(orderId: UUID): TransferSummary? = transfers.liveForRampOrder(orderId)?.let(::summaryOf)
}

private fun summaryOf(transfer: Transfer) =
    TransferSummary(
        transferId = transfer.transferId,
        senderId = transfer.senderId,
        recipientId = transfer.recipientId,
        destinationAddress = transfer.destinationAddress,
        amount = Amounts.of(transfer.amount),
        state = transfer.state.name,
        chatId = transfer.chatId,
        fromGroupId = transfer.fromGroupId,
        toGroupId = transfer.toGroupId,
        signerId = transfer.signer,
        payoutRequestId = transfer.payoutRequestId,
        blockchain = transfer.blockchain,
        txHash = transfer.txHash,
        createdAt = transfer.createdAt,
        updatedAt = transfer.updatedAt,
        rampOrderId = transfer.rampOrderId,
        tokenAddress = transfer.tokenAddress,
    )
