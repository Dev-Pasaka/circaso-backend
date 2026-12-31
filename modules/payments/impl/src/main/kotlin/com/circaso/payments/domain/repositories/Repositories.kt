package com.circaso.payments.domain.repositories

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CallCursor
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallSettlement
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

interface SettingsRepository {
    /** Every network's row there is. */
    suspend fun load(): Map<Network, PaymentSettings>

    /** Writes a network's first row; does nothing when it already has one. */
    suspend fun seed(settings: PaymentSettings)

    /**
     * Replaces the switch and the partners of the row still at [settings]' version; the row afterwards, or null when
     * someone changed it meanwhile.
     */
    suspend fun update(
        settings: PaymentSettings,
        by: String,
        at: Instant,
    ): PaymentSettings?
}

interface PreviewAccessRepository {
    suspend fun has(userId: UserId, network: Network): Boolean

    /** True when the row was added. */
    suspend fun grant(access: PreviewAccess): Boolean

    /** True when a row was removed. */
    suspend fun revoke(userId: UserId, network: Network): Boolean

    suspend fun list(network: Network, limit: Int): List<PreviewAccess>
}

/** `payments.partner_calls`: the unique (order, kind) is the right to send, and nothing ever deletes a row. */
interface PartnerCallRepository {
    /** True when [call]'s row was added: the caller, and nobody else, may send. */
    suspend fun claim(call: PartnerCall): Boolean

    /**
     * Takes over the row of the same request, at the same partner for the same order there, when it says the request
     * never left. True for exactly one caller; the row then carries [call]'s id and starts again.
     */
    suspend fun reclaimUnsent(call: PartnerCall): Boolean

    suspend fun find(orderId: PaymentOrderId, kind: CallKind): PartnerCall?

    /** Writes how the call ended, unless it was already settled; whether it did. */
    suspend fun settle(callId: UUID, settlement: CallSettlement): Boolean

    /** Counts one "no such order" from the partner; how many there are now, or null when the call is settled. */
    suspend fun countLookup(callId: UUID): Int?

    /** Confirmations that have not left this server since they were first tried before [firstClaimedBefore]. */
    suspend fun unsentConfirms(
        firstClaimedBefore: Instant,
        after: CallCursor?,
        limit: Int,
    ): List<PartnerCall>

    /** The calls nobody can say the end of: every `UNKNOWN`, and those `SENDING` since before [sendingBefore]. */
    suspend fun unsettled(
        sendingBefore: Instant,
        after: CallCursor?,
        limit: Int,
    ): List<PartnerCall>
}
