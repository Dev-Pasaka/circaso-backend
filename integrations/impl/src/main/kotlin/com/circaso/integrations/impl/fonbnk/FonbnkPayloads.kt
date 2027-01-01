package com.circaso.integrations.impl.fonbnk

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.math.BigDecimal

// Fonbnk's request and response bodies, as Fonbnk names them (docs.fonbnk.com, read 2026-12-31). They never leave this
// package and are never logged: they carry a person's email, address, phone and amounts, which every `toString` hides.
// Answers are read leniently (an amount comes in as its own digits) and fields we don't name are ignored, whatever
// their shape. What must be there is checked in FonbnkMapping.

internal val fonbnkJson =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        explicitNulls = false
    }

// ---- What we send --------------------------------------------------------------------------------------------------

/** One side of a quote or an order. Fonbnk refuses unknown keys here; [amount] goes on one of the two sides only. */
@Serializable
internal data class LegBody(
    val paymentChannel: String,
    val currencyType: String,
    val currencyCode: String,
    val countryIsoCode: String? = null,
    val carrierCode: String? = null,
    @Serializable(with = ExactDecimal::class) val amount: BigDecimal? = null,
) {
    override fun toString(): String = "LegBody($paymentChannel, ***)"
}

/** `POST /api/v2/quote`. */
@Serializable
internal data class QuoteBody(val deposit: LegBody, val payout: LegBody)

/** `POST /api/v2/order`. [orderParams] is our own order id, which comes back as `merchantOrderParams`. */
@Serializable
internal data class CreateOrderBody(
    val quoteId: String,
    val userEmail: String,
    val userCountryIsoCode: String,
    val userIp: String,
    val deposit: LegBody,
    val payout: LegBody,
    val fieldsToCreateOrder: OrderFields,
    val orderParams: String,
) {
    override fun toString(): String = "CreateOrderBody(***)"
}

/** The fields of both sides, in one flat object. [phoneNumber] is written `254712345678`. */
@Serializable
internal data class OrderFields(
    val phoneNumber: String,
    val blockchainWalletAddress: String? = null,
    val carrierCode: String? = null,
) {
    override fun toString(): String = "OrderFields(***)"
}

/** `POST /api/v2/order/confirm`. */
@Serializable
internal data class ConfirmOrderBody(val orderId: String, val fieldsToConfirmOrder: ConfirmFields)

@Serializable
internal data class ConfirmFields(val blockchainTransactionHash: String) {
    override fun toString(): String = "ConfirmFields(***)"
}

/** `POST /api/v2/order/cancel`. */
@Serializable
internal data class CancelOrderBody(val orderId: String)

// ---- What Fonbnk answers -------------------------------------------------------------------------------------------

/** Any refusal. Only the code is read: a message is for people, and may quote what we sent. */
@Serializable
internal data class ErrorReply(val errorCode: String? = null)

/** One entry of `GET /api/v2/currencies`. */
@Serializable
internal data class CurrencyReply(
    val currencyType: String = "",
    val currencyCode: String = "",
    val paymentChannels: List<ChannelReply> = emptyList(),
    val currencyDetails: CurrencyDetails? = null,
)

@Serializable
internal data class ChannelReply(
    val type: String = "",
    val isDepositAllowed: Boolean = false,
    val isPayoutAllowed: Boolean = false,
)

@Serializable
internal data class CurrencyDetails(
    val currencyCode: String? = null,
    val contractAddress: String? = null,
    val countryIsoCode: String? = null,
)

/**
 * The same currencies, read once more for `carriers` alone. The docs don't show an entry's shape, so it is read apart:
 * a [C] that doesn't fit then says nothing about the rest of the answer.
 */
@Serializable
internal data class CurrencyCarriers<C>(
    val currencyType: String = "",
    val currencyCode: String = "",
    val paymentChannels: List<ChannelCarriers<C>> = emptyList(),
)

@Serializable
internal data class ChannelCarriers<C>(val type: String = "", val carriers: List<C>? = null)

/** And once more for how a payment is made, whose shape the docs don't show either. */
@Serializable
internal data class CurrencyWays(
    val currencyType: String = "",
    val currencyCode: String = "",
    val paymentChannels: List<ChannelWays> = emptyList(),
)

@Serializable
internal data class ChannelWays(val type: String = "", val transferTypes: List<String>? = null)

/** A carrier written as an object, by whichever of these names its code has. */
@Serializable
internal data class CarrierReply(val code: String? = null, val carrierCode: String? = null, val id: String? = null)

/** `GET /api/v2/order-limits`. Always a 200: [supported] says whether the figures mean anything. */
@Serializable
internal data class LimitsReply(
    val supported: Boolean = false,
    val deposit: LegLimits? = null,
    val payout: LegLimits? = null,
    val unsupportedReason: ErrorReply? = null,
)

@Serializable
internal data class LegLimits(
    @Serializable(with = ExactDecimal::class) val min: BigDecimal? = null,
    @Serializable(with = ExactDecimal::class) val max: BigDecimal? = null,
    @Serializable(with = ExactDecimal::class) val step: BigDecimal? = null,
    val supportsDecimals: Boolean = true,
)

/** The answer of `POST /api/v2/quote`. */
@Serializable
internal data class QuoteReply(
    val quoteId: String = "",
    val quoteExpiresAt: String = "",
    val deposit: QuoteLeg? = null,
    val payout: QuoteLeg? = null,
)

@Serializable
internal data class QuoteLeg(
    val currencyCode: String? = null,
    val currencyDetails: CurrencyDetails? = null,
    val transferType: String? = null,
    val cashout: Cashout? = null,
    val fieldsToCreateOrder: List<AskedField> = emptyList(),
)

/** What a side of the trade comes to, in that side's own currency. */
@Serializable
internal data class Cashout(
    @Serializable(with = ExactDecimal::class) val amountBeforeFees: BigDecimal? = null,
    @Serializable(with = ExactDecimal::class) val amountAfterFees: BigDecimal? = null,
) {
    override fun toString(): String = "Cashout(***)"
}

/** A quote read once more for its deposit's fees alone: they are only shown, so they never make a price unreadable. */
@Serializable
internal data class DepositFees(val deposit: FeeLeg? = null)

/** The same for its payout's. Apart from the deposit's, so that one side's shape never costs the other its lines. */
@Serializable
internal data class PayoutFees(val payout: FeeLeg? = null)

@Serializable
internal data class FeeLeg(val cashout: FeeCashout? = null)

@Serializable
internal data class FeeCashout(val chargedFees: List<ChargedFee> = emptyList())

@Serializable
internal data class ChargedFee(val id: String = "", val amount: String? = null) {
    override fun toString(): String = "ChargedFee($id, ***)"
}

/** A field Fonbnk wants before it makes an order. The docs don't say what its name is called, so each is tried. */
@Serializable
internal data class AskedField(
    val key: String? = null,
    val id: String? = null,
    val name: String? = null,
    /** Taken as required unless Fonbnk says it isn't. */
    val required: Boolean = true,
) {
    val fieldName: String get() = key ?: id ?: name ?: ""
}

/** The answer of `POST /api/v2/order`. */
@Serializable
internal data class CreateOrderReply(val quoteUsed: Boolean? = null, val order: OrderReply? = null)

/** An order inside `order`, as the create answers it; [OrderReply] alone is how a read is documented. */
@Serializable
internal data class OrderEnvelope(val order: OrderReply? = null)

@Serializable
internal data class OrderReply(
    @SerialName("_id") val id: String = "",
    val status: String = "",
    val merchantOrderParams: String? = null,
    val updatedAt: String = "",
    val expiresAt: String? = null,
    val deposit: OrderLeg? = null,
    val payout: OrderLeg? = null,
    val refund: OrderLeg? = null,
) {
    override fun toString(): String = "OrderReply($id, $status)"
}

@Serializable
internal data class OrderLeg(
    val currencyCode: String? = null,
    val currencyDetails: CurrencyDetails? = null,
    val cashout: Cashout? = null,
    val transferInstructions: TransferInstructions? = null,
    val transaction: LegTransaction? = null,
)

@Serializable
internal data class TransferInstructions(
    val type: String? = null,
    val transferDetails: List<TransferDetail> = emptyList(),
)

@Serializable
internal data class TransferDetail(val id: String = "", val value: String? = null) {
    override fun toString(): String = "TransferDetail($id, ***)"
}

@Serializable
internal data class LegTransaction(val meta: TransactionMeta? = null)

@Serializable
internal data class TransactionMeta(val transactionHash: String? = null) {
    override fun toString(): String = "TransactionMeta(***)"
}

/**
 * An order read once more for the payout's `paymentChannelAdditionalInfo` alone, whose contents the docs don't give:
 * read apart, so an unexpected shape there never makes an order unreadable.
 */
@Serializable
internal data class ReceiptEnvelope(val order: ReceiptOrder? = null)

@Serializable
internal data class ReceiptOrder(val payout: ReceiptLeg? = null)

@Serializable
internal data class ReceiptLeg(val transaction: ReceiptTransaction? = null)

@Serializable
internal data class ReceiptTransaction(val meta: ReceiptMeta? = null)

@Serializable
internal data class ReceiptMeta(val paymentChannelAdditionalInfo: String? = null) {
    override fun toString(): String = "ReceiptMeta(***)"
}

// ---- The person's check --------------------------------------------------------------------------------------------

/**
 * `GET /api/v2/user/kyc`: where somebody stands with Fonbnk's own identity check. Their word on a rejection is not
 * read. [kycDocuments] and [kycSettings] are read only for whether there are any: both are empty when the check is off.
 */
@Serializable
internal data class KycReply(
    val passedKycType: String? = null,
    /** An explicit null is "nothing needed"; a reply without the field says nothing at all, so it reads as [ABSENT]. */
    val requiredKycType: String? = ABSENT,
    val reachedKycLimit: Boolean? = null,
    val currentKycStatus: String? = null,
    val kycDocuments: List<KycEntry>? = null,
    val kycSettings: List<KycEntry>? = null,
    val kycUrls: KycUrls? = null,
    val message: String? = null,
) {
    override fun toString(): String = "KycReply(***)"

    companion object {
        /** No level: what a field that isn't there is read as. */
        const val ABSENT = ""
    }
}

@Serializable
internal data class KycEntry(val type: String? = null)

/** Signed links, one per level. */
@Serializable
internal data class KycUrls(val advanced: String? = null) {
    override fun toString(): String = "KycUrls(***)"
}

// ---- The webhook ---------------------------------------------------------------------------------------------------

/** The kind of a delivery, read before its `data`, whose shape depends on it. */
@Serializable
internal data class HookKind(val event: String = "")

/** An `order-status-change`: only what names the order and this delivery. The rest is read from Fonbnk's API. */
@Serializable
internal data class OrderHook(val data: OrderHookData? = null)

@Serializable
internal data class OrderHookData(val order: HookOrder? = null)

@Serializable
internal data class HookOrder(
    @SerialName("_id") val id: String = "",
    val merchantOrderParams: String? = null,
    val status: String = "",
    val updatedAt: String = "",
)
