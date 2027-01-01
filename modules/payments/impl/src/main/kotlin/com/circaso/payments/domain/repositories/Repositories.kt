package com.circaso.payments.domain.repositories

import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CallCursor
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallSettlement
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutEvent
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutPrice
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.MoneyAtRisk
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.models.PartnerStandingKey
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.models.ShillingsAtRisk
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpEvent
import com.circaso.payments.domain.models.TopUpPrice
import com.circaso.payments.domain.models.TopUpState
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
     * someone changed it meanwhile. [ordersAllowed] null leaves the row's own, which orders use up all the time.
     * Topping up changes as [onRamp] says, whatever [settings] has of it.
     */
    suspend fun update(
        settings: PaymentSettings,
        ordersAllowed: Int?,
        by: String,
        at: Instant,
        onRamp: OnRampChange = OnRampChange(),
    ): PaymentSettings?

    /**
     * Takes one of [network]'s allowed orders; false when none is left. The version stays: an order being made must
     * never be what refuses staff who are turning payments off.
     */
    suspend fun takeAllowance(network: Network): Boolean

    /** The same for a top-up. */
    suspend fun takeOnRampAllowance(network: Network): Boolean
}

interface PreviewAccessRepository {
    suspend fun has(userId: UserId, network: Network): Boolean

    /** True when the row was added. */
    suspend fun grant(access: PreviewAccess): Boolean

    /** True when a row was removed. */
    suspend fun revoke(userId: UserId, network: Network): Boolean

    suspend fun list(network: Network, limit: Int): List<PreviewAccess>
}

/** `payments.partner_calls`: the unique (order, kind, attempt) is the right to send, and nothing ever deletes a row. */
interface PartnerCallRepository {
    /** True when [call]'s row was added: the caller, and nobody else, may send. */
    suspend fun claim(call: PartnerCall): Boolean

    /**
     * Takes over the row of the same request, at the same partner for the same order there, when it says the request
     * never left. True for exactly one caller; the row then carries [call]'s id and starts again.
     */
    suspend fun reclaimUnsent(call: PartnerCall): Boolean

    suspend fun find(
        orderId: PaymentOrderId,
        kind: CallKind,
        attempt: Int = 0,
    ): PartnerCall?

    /** Oldest first. */
    suspend fun ofOrder(orderId: PaymentOrderId): List<PartnerCall>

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

    /** The cash-outs' calls nobody can say the end of: every `UNKNOWN`, and those `SENDING` since before [sendingBefore]. */
    suspend fun unsettled(
        sendingBefore: Instant,
        after: CallCursor?,
        limit: Int,
    ): List<PartnerCall>
}

/** The cash-outs of `payments.quotes`: prices given, for as long as they hold. */
interface PriceRepository {
    suspend fun insert(price: CashOutPrice)

    /** Whatever its age: the caller decides whether it still holds. */
    suspend fun find(quoteId: UUID): CashOutPrice?
}

/** `payments.consents`. */
interface ConsentRepository {
    suspend fun find(
        userId: UserId,
        partner: String,
        version: String,
    ): Consent?

    /** Does nothing when the person agreed to it before. */
    suspend fun record(consent: Consent)
}

/** `payments.partner_kyc`. Only [claim] makes a row, so a partner's late answer can't bring a deleted one back. */
interface PartnerStandingRepository {
    suspend fun find(key: PartnerStandingKey): PartnerStanding?

    /**
     * The right to ask the partner at [now], for one caller: null when somebody was given it after [notSince]. The row
     * then says who [consent] is from, and still has the state from before.
     */
    suspend fun claim(
        key: PartnerStandingKey,
        consent: Consent,
        now: Instant,
        notSince: Instant,
    ): PartnerStanding?

    /** Writes what the partner said; false when somebody claimed it since or the row is gone. */
    suspend fun settle(
        claim: PartnerStanding,
        state: PartnerKycState,
        at: Instant,
    ): Boolean

    suspend fun ofUser(userId: UserId, network: Network): List<PartnerStanding>

    suspend fun deleteAll(userId: UserId)
}

/** The cash-outs of `payments.orders` and `payments.order_events`. */
interface CashOutRepository {
    /** False when the quote has made an order already or the person has one open, a top-up included. */
    suspend fun insert(order: CashOut, nextCheckAt: Instant?): Boolean

    suspend fun find(orderId: PaymentOrderId): CashOut?

    /** The row, locked until the open transaction ends. */
    suspend fun lock(orderId: PaymentOrderId): CashOut?

    /** Writes everything that can change of an order. Only for the row [lock] gave. */
    suspend fun save(order: CashOut, nextCheckAt: Instant?)

    suspend fun byQuote(quoteId: UUID): CashOut?

    suspend fun byPartnerOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    ): CashOut?

    /** The cash-out holding [userId]'s one open place. */
    suspend fun openOf(userId: UserId): CashOut?

    /** Whatever holds [userId]'s one open place, a cash-out or a top-up. */
    suspend fun openIdOf(userId: UserId): PaymentOrderId?

    /** Newest first. */
    suspend fun ofUser(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOut>

    /** Orders whose next look is due, the longest overdue first. */
    suspend fun due(now: Instant, limit: Int): List<CashOut>

    /** When to look at an order again that is still in [state]; null: never by itself. */
    suspend fun scheduleCheck(
        orderId: PaymentOrderId,
        state: CashOutState,
        at: Instant?,
    ): Boolean

    /** Newest first, on [network]; [states] empty: all. */
    suspend fun page(
        network: Network,
        states: Set<CashOutState>,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<CashOut>

    /**
     * What was paid by people and is neither paid out nor returned: how many orders and how much USDC, in minor. An
     * order in `REVIEW` counts in full even without the wallet's proof, since its USDC may be at the partner.
     */
    suspend fun atRisk(network: Network): MoneyAtRisk

    suspend fun addEvent(event: CashOutEvent)

    /** Oldest first. */
    suspend fun events(orderId: PaymentOrderId): List<CashOutEvent>
}

/** The top-ups of `payments.quotes`. */
interface TopUpPriceRepository {
    suspend fun insert(price: TopUpPrice)

    /** Whatever its age: the caller decides whether it still holds. */
    suspend fun find(quoteId: UUID): TopUpPrice?
}

/** The incoming payment of a top-up is another top-up's already. To be caught outside the transaction it ended. */
class DepositTaken(orderId: PaymentOrderId) : RuntimeException("The payment of top-up $orderId is another one's")

/** The top-ups of `payments.orders` and `payments.order_events`. */
interface TopUpRepository {
    /** False when the quote has made an order already or the person has one open, a cash-out included. */
    suspend fun insert(order: TopUp, nextCheckAt: Instant?): Boolean

    suspend fun find(orderId: PaymentOrderId): TopUp?

    /** The row, locked until the open transaction ends. */
    suspend fun lock(orderId: PaymentOrderId): TopUp?

    /**
     * Writes everything that can change of an order. Only for the row [lock] gave. Throws [DepositTaken], which undoes
     * the open transaction, when its payment settled another order already.
     */
    suspend fun save(order: TopUp, nextCheckAt: Instant?)

    suspend fun byQuote(quoteId: UUID): TopUp?

    suspend fun byPartnerOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    ): TopUp?

    /** Newest first. */
    suspend fun ofUser(
        userId: UserId,
        network: Network,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUp>

    /** Orders whose next look is due, the longest overdue first. */
    suspend fun due(now: Instant, limit: Int): List<TopUp>

    /** When to look at an order again that is still in [state]; null: never by itself. */
    suspend fun scheduleCheck(
        orderId: PaymentOrderId,
        state: TopUpState,
        at: Instant?,
    ): Boolean

    /**
     * Newest first, on [network]; [states] empty: all. [isSaidPaid]: only those somebody says they paid and the
     * partner hasn't settled, however old.
     */
    suspend fun page(
        network: Network,
        states: Set<TopUpState>,
        isSaidPaid: Boolean,
        limit: Int,
        after: CashOutPageCursor?,
    ): List<TopUp>

    /**
     * Shillings a partner has without USDC or a refund to show for it. An order in `REVIEW` counts in full, since its
     * shillings may be there.
     */
    suspend fun atRisk(network: Network): ShillingsAtRisk

    suspend fun addEvent(event: TopUpEvent)

    /** Oldest first. */
    suspend fun events(orderId: PaymentOrderId): List<TopUpEvent>
}
