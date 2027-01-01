package com.circaso.integrations.impl.fonbnk

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.math.BigDecimal

// Fonbnk's bodies for a top-up (docs.fonbnk.com, read 2027-01-01), beside FonbnkPayloads, whose rules hold here too.
// An order is read apart from a cash-out's, so that nothing here can make one of those unreadable.

// ---- What we send --------------------------------------------------------------------------------------------------

/** `POST /api/v2/order/intermediate-action`: on a prompt that needs no code, the order is all there is to say. */
@Serializable
internal data class PromptBody(val orderId: String)

/** `POST /api/v2/order/confirm` of a top-up: nothing is asked for, and the empty object must be there. */
@Serializable
internal data class ConfirmTopUpBody(val orderId: String, val fieldsToConfirmOrder: NoFields)

@Serializable
internal class NoFields

// ---- What Fonbnk answers -------------------------------------------------------------------------------------------

/** A quote read once more for its dollar figures: Fonbnk's rules on who may pay how much go by these two. */
@Serializable
internal data class TopUpUsd(val deposit: UsdLeg? = null, val payout: UsdLeg? = null)

@Serializable
internal data class UsdLeg(val cashout: UsdCashout? = null)

@Serializable
internal data class UsdCashout(
    @Serializable(with = ExactDecimal::class) val amountBeforeFeesUsd: BigDecimal? = null,
    @Serializable(with = ExactDecimal::class) val amountAfterFeesUsd: BigDecimal? = null,
) {
    override fun toString(): String = "UsdCashout(***)"
}

@Serializable
internal data class CreateTopUpReply(val quoteUsed: Boolean? = null, val order: TopUpOrderReply? = null)

@Serializable
internal data class TopUpOrderEnvelope(val order: TopUpOrderReply? = null)

@Serializable
internal data class TopUpOrderReply(
    @SerialName("_id") val id: String = "",
    val status: String = "",
    val merchantOrderParams: String? = null,
    val updatedAt: String = "",
    val expiresAt: String? = null,
    val deposit: TopUpDepositLeg? = null,
    val payout: TopUpPayoutLeg? = null,
) {
    override fun toString(): String = "TopUpOrderReply($id, $status)"
}

@Serializable
internal data class TopUpDepositLeg(
    val currencyCode: String? = null,
    val currencyDetails: CurrencyDetails? = null,
    val cashout: Cashout? = null,
    val transferInstructions: PromptInstructions? = null,
)

/** How the person pays. Only what a `stk_push` has is read, and what Fonbnk leaves out is null, never a guess. */
@Serializable
internal data class PromptInstructions(
    val type: String? = null,
    val transferDetails: List<TransferDetail> = emptyList(),
    val fieldsToConfirmOrder: List<AskedField> = emptyList(),
    val fieldsForIntermediateAction: List<AskedField> = emptyList(),
    val isIntermediateActionAvailable: Boolean = false,
    val intermediateActionExecuted: Boolean? = null,
    val intermediateActionMaxAttempts: Int? = null,
    val intermediateActionAttempts: Int? = null,
    val intermediateActionNextAttemptAvailableAt: String? = null,
    val intermediateActionTimeoutMs: Long? = null,
)

@Serializable
internal data class TopUpPayoutLeg(
    val currencyCode: String? = null,
    val currencyDetails: CurrencyDetails? = null,
    val cashout: Cashout? = null,
    val providedFieldsToCreateOrder: GivenWallet? = null,
    val transaction: LegTransaction? = null,
)

/** Where the USDC goes, as Fonbnk repeats it. */
@Serializable
internal data class GivenWallet(val blockchainWalletAddress: String? = null) {
    override fun toString(): String = "GivenWallet(***)"
}
