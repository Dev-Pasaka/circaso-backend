package com.circaso.ops.presentation.dto

import kotlinx.serialization.Serializable

/**
 * `GET /ops/payments/settings?network=`. `offRampState`: `OFF`, `PREVIEW` or `ON`. `offRampPartners` are tried in this
 * order; `ordersAllowed` is how many more orders may be made (0: nobody can start). `offered` are the
 * names there are to choose from. `updatedBy` (a staff id) is null until the first change.
 * `onRampState`, `onRampPartners` and `onRampOrdersAllowed` are the same for topping up, each on its own.
 */
@Serializable
data class PaymentSettingsResponse(
    val network: String,
    val offRampState: String,
    val offRampPartners: List<String>,
    val ordersAllowed: Int,
    val offered: List<OfferedPartnerDto>,
    val version: Long,
    val updatedBy: String? = null,
    val updatedAt: String,
    val onRampState: String,
    val onRampPartners: List<String>,
    val onRampOrdersAllowed: Int,
)

/** `available`: the server that answered has the partner's keys, and the partner works on the network. */
@Serializable
data class OfferedPartnerDto(val name: String, val available: Boolean)

/**
 * `PUT /ops/payments/settings?network=`: the whole settings, the `version` they were read at, and why. Without
 * `ordersAllowed` the number stays as it is now, and so does topping up without `onRampState`, `onRampPartners` or `onRampOrdersAllowed`.
 */
@Serializable
data class UpdatePaymentSettingsRequest(
    val offRampState: String,
    val offRampPartners: List<String>,
    val version: Long,
    val reason: String = "",
    val ordersAllowed: Int? = null,
    val onRampState: String? = null,
    val onRampPartners: List<String>? = null,
    val onRampOrdersAllowed: Int? = null,
)

/** `GET /ops/payments/preview?network=`, newest first. */
@Serializable
data class PaymentPreviewResponse(val network: String, val people: List<PaymentPreviewDto>)

@Serializable
data class PaymentPreviewDto(val userId: String, val grantedBy: String? = null, val at: String)

/** `PUT /ops/payments/preview/{userId}?network=`. */
@Serializable
data class PaymentPreviewRequest(val enabled: Boolean, val reason: String = "")

/**
 * `GET /ops/payments/partners/{name}/check?network=`: what the partner answered just now. `available` false: this
 * server doesn't have its keys, or it doesn't work on the network, and nothing was asked. `problem`: a code saying why
 * the routes couldn't be read.
 */
@Serializable
data class PartnerCheckResponse(
    val name: String,
    val network: String,
    val available: Boolean,
    val problem: String? = null,
    val routes: List<PartnerRouteDto>,
    val topUps: TopUpCheckDto? = null,
)

/**
 * The same for topping up; null when the partner doesn't do it. `oneTimeCode`: whether the partner lists a code the
 * payer must type before the M-Pesa prompt, which the app doesn't offer: `NOT_LISTED`, `POSSIBLE` (only a price tells),
 * `REQUIRED` or `UNKNOWN`.
 */
@Serializable
data class TopUpCheckDto(val problem: String? = null, val oneTimeCode: String, val routes: List<TopUpRouteDto>)

/** [PartnerRouteDto] with a top-up's limits. `closed` may also be `OPERATOR_NOT_USED`: only Safaricom pays one. */
@Serializable
data class TopUpRouteDto(
    val blockchain: String,
    val asset: String,
    val kind: String,
    val countryIso: String,
    val currency: String,
    val operator: String? = null,
    val carrier: String? = null,
    val tokenAddress: String,
    val contract: String,
    val closed: String? = null,
    val limits: TopUpLimitsDto? = null,
    val problem: String? = null,
)

/** The partner's live limits for one top-up, in minor units as strings: `pay` is the shillings, `receive` the coin. */
@Serializable
data class TopUpLimitsDto(
    val payMinMinor: String,
    val payMaxMinor: String,
    val payStepMinor: String? = null,
    val receiveMinMinor: String,
    val receiveMaxMinor: String,
)

/**
 * `GET /ops/payments/partner-kyc/{userId}?network=`: where somebody stood with each payment partner's identity check
 * when it was last read; empty for whoever never agreed to one. `state`: `NOT_NEEDED`, `NEEDS_PAGE`, `PENDING`,
 * `PASSED` or `LIMIT` (no tries left there; only the partner can give one), null when the partner hasn't answered.
 */
@Serializable
data class PartnerKycStandingsResponse(
    val userId: String,
    val network: String,
    val partners: List<PartnerKycStandingDto>,
)

/** `checkedAt` is when the partner was last asked, `passedAt` when it was first seen passed. */
@Serializable
data class PartnerKycStandingDto(
    val partner: String,
    val state: String? = null,
    val agreedAt: String,
    val consentVersion: String,
    val checkedAt: String,
    val passedAt: String? = null,
)

/**
 * `contract`: the partner's USDC contract beside our custody settings: `MATCHES`, `DIFFERS` or `NOT_SET` (we hold no
 * USDC there). Only a match is ever used. `operator`: whose network it pays to (`SAFARICOM`, `AIRTEL`), null when
 * we don't know the partner's `carrier` code. `closed`: why the route is never used (`NOT_USDC_TO_KES`,
 * `CHAIN_NOT_USED`, `OPERATOR_UNKNOWN`, `CONTRACT_DIFFERS`, `CONTRACT_NOT_SET`, `LISTED_TWICE`, `LIMITS_UNUSABLE`),
 * or null. `limits` is null with `problem` when they couldn't be read.
 */
@Serializable
data class PartnerRouteDto(
    val blockchain: String,
    val asset: String,
    val kind: String,
    val countryIso: String,
    val currency: String,
    val operator: String? = null,
    val carrier: String? = null,
    val tokenAddress: String,
    val contract: String,
    val closed: String? = null,
    val limits: PartnerLimitsDto? = null,
    val problem: String? = null,
)

/** The partner's live limits for one payout, in minor units as strings: `pay` is the coin, `receive` the shillings. */
@Serializable
data class PartnerLimitsDto(
    val payMinMinor: String,
    val payMaxMinor: String,
    val receiveMinMinor: String,
    val receiveMaxMinor: String,
    val receiveStepMinor: String? = null,
)
