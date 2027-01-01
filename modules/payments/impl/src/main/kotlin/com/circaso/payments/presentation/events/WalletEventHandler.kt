package com.circaso.payments.presentation.events

import com.circaso.payments.presentation.services.CashOutEventsService
import com.circaso.shared.DomainException
import com.circaso.shared.EventEnvelope
import com.circaso.shared.EventHandler
import com.circaso.shared.EventSubscription
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.WalletNetwork
import com.circaso.shared.decode
import com.circaso.wallet.api.TransferConfirmed
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Payments' consumer group on `events:wallet`: a confirmed transfer that names an order may be the one that pays a
 * partner's cash-out. Transfers that name none, or a merchant's, are acknowledged and ignored. Safe to run twice.
 */
class WalletEventHandler(private val events: CashOutEventsService) {
    fun subscription() =
        EventSubscription(
            group = "payments",
            stream = EventEnvelope.streamOf("wallet"),
            handlers = mapOf(TransferConfirmed.TYPE to EventHandler { transferConfirmed(it) }),
        )

    private suspend fun transferConfirmed(envelope: EventEnvelope) {
        val event = envelope.decode<TransferConfirmed>()
        val orderId = event.rampOrderId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return
        val result =
            withContext(WalletNetwork(Network.ofChain(event.blockchain))) {
                events.transferConfirmed(orderId, event.transferId.value)
            }
        if (result is Resource.Error) throw DomainException(result.error, result.cause)
    }
}
