package com.circaso.ramp.presentation.dto

import com.circaso.ramp.api.RampAmount
import kotlinx.serialization.Serializable

/** One side of a quote request: `amountMinor` (exact) or `amount` (whole units); both only if they agree. */
@Serializable
data class AmountDto(val amountMinor: String? = null, val amount: String? = null)

/**
 * R2 request. Buying (`ON_RAMP`): give `fiat` (what you pay in all, whole shillings: PayHero's fee comes out of it)
 * or `crypto` (the USDC you want: PayHero's fee is added on top).
 * Selling (`OFF_RAMP`, 2026-11-23): give `crypto` (the USDC you send) or `fiat` (the shillings you want to receive,
 * whole shillings). Not both.
 */
@Serializable
data class QuoteRequest(
    val direction: String = "ON_RAMP",
    val blockchain: String,
    val fiat: AmountDto? = null,
    val crypto: AmountDto? = null,
    /** Selling where R1's `offRamp.route` is `PARTNER`: the M-Pesa number to pay, the account's own. Else ignored. */
    val phone: String? = null,
    /** Buying: this app can finish an order with `route` `PARTNER` (2027-01-01). Somebody on that route can't buy without it. */
    val acceptsPartner: Boolean = false,
)

@Serializable
data class QuoteResponse(
    val quoteId: String,
    val direction: String,
    val network: String,
    val blockchain: String,
    val pay: RampAmount,
    val receive: RampAmount,
    /** Shillings per USDC, a decimal string. */
    val rate: String,
    /**
     * Circaso's fee. Buying: inside `pay` (`pay − providerFee` is the merchant's quote; that, less this, buys the
     * USDC). Selling: taken from what the USDC is worth at `rate`, before `receive`.
     */
    val fee: RampAmount,
    val expiresAt: String,
    /**
     * The M-Pesa provider's own charge, passed to you (decision 2026-11-24). Buying: PayHero's fee for the prompt,
     * **inside `pay`** (the total prompted); it buys no USDC, it covers what PayHero takes from the merchant. Selling:
     * the payout provider's charge for sending `receive`, which you pay on top of `fee`. Always present since
     * 2026-11-24 (it was null when buying before); `0` when the provider charges nothing for the amount.
     */
    val providerFee: RampAmount? = null,
    /** Selling only: `pay` at `rate`, before the two fees: `worth − fee − providerFee` is `receive`, rounded down. */
    val worth: RampAmount? = null,
    /** `MERCHANT`, or `PARTNER` when a payment partner pays the sale (2026-12-31). */
    val route: String = "MERCHANT",
    /** The payment partner's name; null for a merchant's price. */
    val partnerName: String? = null,
    /** The partner's fees, each in its own unit, already inside the price. Never add them to anything. */
    val partnerFees: List<RampAmount> = emptyList(),
    /** Buying from a `PARTNER`: the account's own number, which the M-Pesa request goes to. Null otherwise. */
    val maskedPhone: String? = null,
)

/** R7 request: the sale's quote and the M-Pesa number to pay, which must be the account's own verified number. */
@Serializable
data class StartOffRampRequest(val quoteId: String, val phone: String)

/**
 * A sale's transfer (R7, R4 while `AWAITING_TRANSFER`): pay exactly `amount` of `asset` on `blockchain` to `address`
 * with W4, naming the order as `rampOrderId`, before `expiresAt`.
 */
@Serializable
data class DepositDto(
    val address: String,
    val blockchain: String,
    val asset: String,
    val amountMinor: String,
    val amount: String,
    val expiresAt: String,
)

/**
 * R3 request: the quote to use and, for a merchant's, the M-Pesa number to prompt, which must be the account's own
 * verified number. A `PARTNER` quote ignores `phone`: the payer is always the account's own number.
 */
@Serializable
data class StartOnRampRequest(val quoteId: String, val phone: String? = null)

/** R14 request: the ten characters M-Pesa's message starts with. */
@Serializable
data class MpesaCodeRequest(val code: String) {
    override fun toString(): String = "MpesaCodeRequest(***)"
}

/**
 * What the person may do with a `PARTNER` purchase now. The `...At` times say from when, if nothing changes; null
 * when it isn't a matter of time. Show a button only while its field is true, and read the order again after each.
 */
@Serializable
data class OrderActionsDto(
    val sendPrompt: Boolean,
    val sendAgain: Boolean,
    val sendAgainAt: String? = null,
    val confirm: Boolean,
    val confirmAt: String? = null,
    val cancel: Boolean,
    val mpesaCode: Boolean,
    /** No M-Pesa request can be sent for this order: show that, and "Cancel", instead of "Check your phone". */
    val noPrompt: Boolean,
)

@Serializable
data class OrderResponse(
    val orderId: String,
    val direction: String,
    val state: String,
    val network: String,
    val blockchain: String,
    val pay: RampAmount,
    val receive: RampAmount,
    val rate: String,
    val fee: RampAmount,
    val maskedPhone: String,
    val merchantName: String,
    val txHash: String? = null,
    val failureReason: String? = null,
    val expiresAt: String,
    val createdAt: String,
    val updatedAt: String,
    /** The M-Pesa provider's charge, as on the quote: inside `pay` when buying, on top of `fee` when selling. */
    val providerFee: RampAmount? = null,
    /** Selling, while `AWAITING_TRANSFER`: where and what to send. Null otherwise. */
    val deposit: DepositDto? = null,
    /** Selling: the M-Pesa receipt of your payout, once `COMPLETED`. */
    val receipt: String? = null,
    /** As on the quote. A `PARTNER` sale's `merchantName` is "Circaso": show `partnerName`. */
    val route: String = "MERCHANT",
    val partnerName: String? = null,
    val partnerFees: List<RampAmount> = emptyList(),
    /** Buying from a `PARTNER` only. */
    val actions: OrderActionsDto? = null,
    /**
     * Buying from a `PARTNER` only, whether the shillings left M-Pesa as far as anybody knows: `NONE`, `UNKNOWN`
     * (never say they weren't charged), `CHARGED` or `RETURNED`.
     */
    val charge: String? = null,
)

@Serializable
data class OrdersResponse(val orders: List<OrderResponse>, val next: String? = null)

@Serializable
data class LimitsDto(
    val currency: String,
    val minOrder: RampAmount,
    val maxOrder: RampAmount,
    val daily: RampAmount,
)

/**
 * Identity verification as the app shows it (R1's `verification`, R0's answer, the `ramp/kyc.updated` frame).
 *
 * - `status`: `NONE` (never started) | `PENDING` (a check is open and undecided: finish it, or, when `submitted`,
 *   wait) | `IN_REVIEW` (being reviewed: wait) | `VERIFIED` | `DECLINED` | `EXPIRED`.
 * - `required`: whether this network asks for verification before trading.
 * - `canStart`: whether R0 will hand out a check now: start one (`NONE`), continue the open one (`PENDING`), or try
 *   again (`DECLINED`, `EXPIRED`). False once submitted, while in review, once verified, when the reason can't be
 *   fixed by trying again, and when today's tries are used up (`retryAt` says when they come back).
 * - `submitted`: the person has finished their part and the provider hasn't decided. True for a `PENDING` check they
 *   completed (the provider is still working on it) and for `IN_REVIEW`; false everywhere else. It is what tells
 *   "submitted, waiting for the answer" from "started, not finished", which are both `PENDING`. While it is true
 *   `canStart` is false and R0 hands out no `session`.
 * - `reason`: a code to word, never the provider's text: `document`, `document_expired`, `document_unreadable`,
 *   `liveness`, `face_match`, `not_approved`, `declined`, `identity_in_use`, `blocked`, `identity_unconfirmed`,
 *   `identity_changed`, `session_expired`, `resubmission_requested`.
 */
@Serializable
data class VerificationDto(
    val status: String,
    val required: Boolean,
    val canStart: Boolean,
    val reason: String? = null,
    val retryAt: String? = null,
    val submitted: Boolean = false,
)

/**
 * An open check's link. `sessionToken` starts the provider's native SDK; `url` is its hosted page, the fallback.
 * Both stop working at `expiresAt`. The string form hides them.
 */
@Serializable
data class KycSessionDto(val sessionToken: String?, val url: String?, val expiresAt: String?) {
    override fun toString(): String = "KycSessionDto(***)"
}

/**
 * R0 (and RM3) response: the state, and `session` while a check is open for the person to do. `session` is null once
 * they have `submitted` it, as it is in review.
 */
@Serializable
data class KycResponse(
    val status: String,
    val required: Boolean,
    val canStart: Boolean,
    val reason: String? = null,
    val retryAt: String? = null,
    val submitted: Boolean = false,
    val session: KycSessionDto? = null,
)

/**
 * R1 response. `canTrade` is every gate at once; the other fields say which one is missing. `verification` is the
 * identity check in full. `kyc` is the short form older apps read: `VERIFIED`, `NONE` (not verified, whatever the
 * state) or `NOT_REQUIRED`. `blocked` is a bar on this account or its identity: nothing the app can do lifts it.
 */
@Serializable
data class RampStatusResponse(
    val canTrade: Boolean,
    val network: String,
    val kyc: String,
    val accountActive: Boolean,
    val blockchains: List<String>,
    val merchantOnline: Boolean,
    val offRampAvailable: Boolean,
    val openOrderId: String? = null,
    val limits: LimitsDto,
    /**
     * The fee on a purchase as a percentage ("1.5"), inside what is paid. With amount bands (2026-11-24) it is the
     * first band's (the smallest amounts'); `feeBands` has them all and the quote's `feePercent` is the one that applies.
     */
    val feePercent: String,
    /** Buying's fee bands by the KES paid (2026-11-24); one band when flat. */
    val feeBands: List<FeeBandDto> = emptyList(),
    val verification: VerificationDto,
    val blocked: Boolean = false,
    /**
     * Selling (2026-11-23), on its own switch: `open` (selling is open to you on this network; hide it when false),
     * `merchantOnline` (someone could take a sale now), `canSell` (every gate at once: open, verified or not required,
     * not barred, the account active, someone online, no open order of yours) and selling's own `limits` (on what you
     * receive). `offRampAvailable` above is `canSell`, for apps built before this.
     */
    val offRamp: OffRampStatusDto? = null,
    /** Buying, with who sells (2027-01-01). `canTrade` above is buying from a merchant only. */
    val onRamp: OnRampStatusDto? = null,
)

/**
 * R1's `onRamp`. `route` `PARTNER`: a payment partner sells to this person, and R2 wants `acceptsPartner`. `canBuy` is
 * every gate at once but one: the partner may still ask for its own identity check at R2 or R3
 * (`ramp.partner_kyc_required`).
 */
@Serializable
data class OnRampStatusDto(
    val open: Boolean,
    val canBuy: Boolean,
    val route: String = "MERCHANT",
    val partner: OnRampPartnerDto? = null,
    val unsettledOrder: UnsettledOrderDto? = null,
)

/**
 * The person's newest purchase from a payment partner that ended `EXPIRED`, `CANCELLED`, `FAILED` or `REVIEW` while a
 * payment for it may still turn up. The app asks about it before a new amount; the server refuses nothing for it.
 * `charge` is `UNKNOWN` or `CHARGED`.
 */
@Serializable
data class UnsettledOrderDto(
    val orderId: String,
    val state: String,
    val charge: String,
    val pay: RampAmount,
    val createdAt: String,
)

/** `limits` is null while the partner can't sell: buying isn't available then. */
@Serializable
data class OnRampPartnerDto(val name: String, val blockchains: List<String>, val limits: OnRampLimitsDto? = null)

/** The partner's live limits for one purchase. What is paid must be a multiple of `payStep`; null: any amount. */
@Serializable
data class OnRampLimitsDto(
    val payMin: RampAmount,
    val payMax: RampAmount,
    val payStep: RampAmount? = null,
    val receiveMin: RampAmount,
    val receiveMax: RampAmount,
)

@Serializable
data class OffRampStatusDto(
    val open: Boolean,
    val merchantOnline: Boolean,
    val canSell: Boolean,
    val limits: LimitsDto,
    /** Selling's fee by the KES value of what is sold (2026-11-24); one band when flat. */
    val feeBands: List<FeeBandDto> = emptyList(),
    /**
     * `MERCHANT`, or `PARTNER` when this person's sales are paid by a payment partner (2026-12-31). Then
     * `merchantOnline` says whether the partner can take a sale now, and `canSell` includes the consent and the email.
     */
    val route: String = "MERCHANT",
    val partner: PartnerDto? = null,
)

/** R1's `offRamp.partner`: who pays, from which chains, its live limits, and what the person still has to do. */
@Serializable
data class PartnerDto(
    val name: String,
    val blockchains: List<String>,
    /** Null while the partner can't take a sale. */
    val limits: PartnerLimitsDto? = null,
    val consent: ConsentStateDto,
    /** Whether Circaso holds an email Google or Apple verified; without one R7 is `ramp.email_unconfirmed`. */
    val emailConfirmed: Boolean,
)

@Serializable
data class PartnerLimitsDto(
    val payMin: RampAmount,
    val payMax: RampAmount,
    val receiveMin: RampAmount,
    val receiveMax: RampAmount,
    /** What is received must be a multiple of this; null: any amount. */
    val receiveStep: RampAmount? = null,
)

@Serializable
data class ConsentStateDto(val required: Boolean, val version: String)

/** R10 request: the version of the wording the person agreed to. */
@Serializable
data class ConsentRequest(val version: String)

/**
 * R10 response. `shares`: `EMAIL`, `IP_ADDRESS`, `COUNTRY`, `PHONE`, `WALLET_ADDRESS`. `agreedAt` is when they agreed
 * to this version.
 */
@Serializable
data class ConsentResponse(
    val partner: String,
    val version: String,
    val required: Boolean,
    val agreedAt: String? = null,
    val title: String,
    val text: String,
    val shares: List<String>,
)

/**
 * R11 response. `partner` is the company's name, null while `state` is `OFF`. `consent` is there only when `state` is
 * `CONSENT`.
 */
@Serializable
data class PartnerKycResponse(
    val state: String,
    val partner: String? = null,
    val consent: PartnerKycConsentDto? = null,
)

/** The wording to agree to; `shares` as in [ConsentResponse]. */
@Serializable
data class PartnerKycConsentDto(
    val version: String,
    val title: String,
    val text: String,
    val shares: List<String>,
)

/** R11's link: for the person who asked, once. */
@Serializable
data class PartnerKycPageResponse(val state: String, val url: String? = null) {
    override fun toString(): String = "PartnerKycPageResponse($state, ***)"
}

/**
 * One band of the ramp fee (2026-11-24): an amount from `from` up to (not including) `to` (null: and up) pays
 * `feePercent` of the whole amount. The quote is always what counts; this is for showing the schedule.
 */
@Serializable
data class FeeBandDto(val from: RampAmount, val to: RampAmount? = null, val feePercent: String)
