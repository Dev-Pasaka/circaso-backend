package com.circaso.payments.api

import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

// Payments' staff contract (decision 2026-12-31), for the ops module behind the ops gateway only. Nothing here ever
// carries a partner's key, a payee or a user's email.

/**
 * What staff do with payments: each network's switch and its partners, who may try it in `PREVIEW`, and a look at
 * what a partner offers right now.
 */
interface PaymentsAdmin {
    suspend fun settings(network: Network): Resource<OpsPaymentSettings>

    /**
     * Replaces [OpsPaymentSettingsUpdate.network]'s settings. `payments.settings_changed` when they moved on from the
     * version the update names; `payments.settings_invalid` for a partner this server doesn't offer, except when
     * turning payments `OFF`, which a partner never stands in the way of.
     */
    suspend fun updateSettings(update: OpsPaymentSettingsUpdate, by: UUID): Resource<OpsPaymentSettingsChange>

    suspend fun previewAccess(network: Network): Resource<List<OpsPaymentPreviewAccess>>

    /** Whether anything changed. */
    suspend fun setPreviewAccess(
        userId: UserId,
        network: Network,
        enabled: Boolean,
        by: UUID,
    ): Resource<Boolean>

    /** Where [userId] stood with each partner's identity check when it was last read. It asks no partner. */
    suspend fun partnerKyc(userId: UserId, network: Network): Resource<List<OpsPartnerKyc>>

    /** Asks the partner now for its routes and limits. Reads only: never a quote or an order, and nobody is named. */
    suspend fun checkPartner(name: String, network: Network): Resource<OpsPartnerCheck>
}

/**
 * One network's settings. [offRampState]: `OFF` (nobody), `PREVIEW` (only the preview list) or `ON`. It stops new
 * payouts only: orders already made go on. [offRampPartners] are tried in this order. [offered] is read-only: the
 * partners this server knows.
 */
data class OpsPaymentSettings(
    val network: Network,
    val offRampState: String,
    val offRampPartners: List<String>,
    /** How many more orders may be made; each takes one, and at 0 nobody can start. */
    val ordersAllowed: Int,
    val version: Long,
    val updatedBy: String?,
    val updatedAt: Instant,
    val offered: List<OpsOfferedPartner>,
    /** Topping up's own switch, with the same words and the same preview list as [offRampState]. */
    val onRampState: String = "OFF",
    val onRampPartners: List<String> = emptyList(),
    /** [ordersAllowed] for top-ups, each counted on its own. */
    val onRampOrdersAllowed: Int = 0,
)

/** [isAvailable]: the server that answered has the partner's keys and the partner works on the network. */
data class OpsOfferedPartner(val name: String, val isAvailable: Boolean)

/** The whole settings as they should be, and the [version] they were read at. */
data class OpsPaymentSettingsUpdate(
    val network: Network,
    val offRampState: String,
    val offRampPartners: List<String>,
    val version: Long,
    /** Null leaves the number as it is now, which orders use up between reading the settings and saving them. */
    val ordersAllowed: Int? = null,
    /** Null leaves topping up's switch, or its partners, as they are. */
    val onRampState: String? = null,
    val onRampPartners: List<String>? = null,
    val onRampOrdersAllowed: Int? = null,
)

data class OpsPaymentSettingsChange(val before: OpsPaymentSettings, val after: OpsPaymentSettings)

data class OpsPaymentPreviewAccess(
    val userId: UserId,
    val network: Network,
    val grantedBy: String?,
    val at: Instant,
)

/**
 * [state] is a [PartnerKycState] the partner gave: `NOT_NEEDED`, `NEEDS_PAGE`, `PENDING`, `PASSED` or `LIMIT`; null when
 * it was asked ([checkedAt]) and hasn't answered. [passedAt] is when we first saw it passed.
 */
data class OpsPartnerKyc(
    val partner: String,
    val state: String?,
    val agreedAt: Instant,
    val consentVersion: String,
    val checkedAt: Instant,
    val passedAt: Instant?,
)

/**
 * What a partner answered just now. Without its keys ([isAvailable] false) nothing was asked. [problem] is a code
 * saying why the routes couldn't be read; null when they were.
 */
data class OpsPartnerCheck(
    val name: String,
    val network: Network,
    val isAvailable: Boolean,
    val problem: String?,
    val routes: List<OpsPartnerRoute>,
    /** The same for topping up; null when the partner doesn't do it, or nothing was asked. */
    val topUps: OpsTopUpCheck? = null,
)

/**
 * The ways in at the partner. [oneTimeCode]: whether it lists a code the payer must type before the M-Pesa prompt,
 * which we don't offer: `NOT_LISTED`, `POSSIBLE` (listed beside the plain prompt, and only a price tells which),
 * `REQUIRED` (the only way) or `UNKNOWN`. Its list includes what is switched off, so only a price is proof.
 */
data class OpsTopUpCheck(val problem: String?, val oneTimeCode: String, val routes: List<OpsTopUpRoute>)

/** [route] as in [OpsPartnerRoute], with its limits empty: a top-up's are the other way round, in [limits]. */
data class OpsTopUpRoute(val route: OpsPartnerRoute, val limits: TopUpLimitsView?)

/**
 * One way out at the partner. [contract] compares its USDC contract with our custody settings: `MATCHES`, `DIFFERS` or
 * `NOT_SET` (we hold no USDC contract on that chain); only a match is ever used. [operator] is whose network it
 * pays to, null when we don't know the partner's [carrier] code. [closed] says why the route is never used, null when
 * it can be: `NOT_USDC_TO_KES` (another coin, currency or country), `CHAIN_NOT_USED` (we pay out from one chain a
 * network), `OPERATOR_UNKNOWN`, `CONTRACT_DIFFERS`, `CONTRACT_NOT_SET`, `LISTED_TWICE` (the partner lists it more than
 * once, and which one would pay is a guess) `LIMITS_UNUSABLE` (limits in other money), or for a
 * top-up `OPERATOR_NOT_USED` (only Safaricom's M-Pesa pays one). [limits] are the partner's now, or
 * null with [problem] saying why they couldn't be read.
 */
data class OpsPartnerRoute(
    val blockchain: String,
    val asset: String,
    val kind: String,
    val countryIso: String,
    val currency: String,
    val operator: String?,
    val carrier: String?,
    val tokenAddress: String,
    val contract: String,
    val closed: String?,
    val limits: OpsPartnerLimits?,
    val problem: String?,
)

data class OpsPartnerLimits(
    val payMin: Money,
    val payMax: Money,
    val receiveMin: FiatAmount,
    val receiveMax: FiatAmount,
    val receiveStep: FiatAmount?,
)
