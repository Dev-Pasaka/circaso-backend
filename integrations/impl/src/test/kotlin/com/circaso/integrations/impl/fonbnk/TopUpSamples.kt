package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpQuote
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.PhoneNumber
import java.math.BigDecimal
import com.circaso.integrations.impl.fonbnk.FonbnkSamples as samples

/** [FonbnkSamples] for the way in, in the shape of Fonbnk's own examples. Made up as well. */
internal object TopUpSamples {
    const val PAYER = "+254700000001"
    const val PAYOUT_HASH = "0xfeed01"
    val pay650 = TopUpAsk(samples.route, TopUpAmount.Pay(FiatAmount.ofWholeUnits(650, "KES")))
    val allNeeds = TopUpNeed.entries.toSet()

    fun newOrder(
        needs: Set<TopUpNeed> = allNeeds,
        ask: TopUpAsk = pay650,
        payer: String = PAYER,
    ) = NewTopUpOrder(
        reference = samples.REFERENCE,
        quote =
            TopUpQuote(
                partnerQuoteId = "quote-1",
                expiresAt = samples.clock.instant().plusSeconds(60),
                pay = FiatAmount.ofWholeUnits(650, "KES"),
                receive = Money(4_850_000, Asset.USDC),
                fees = emptyList(),
                coinFees = emptyList(),
                needs = needs,
                depositUsd = BigDecimal("5.01"),
                payoutUsd = BigDecimal("4.85"),
            ),
        ask = ask,
        payer = PhoneNumber.parse(payer)!!,
        customer = PartnerCustomer(samples.EMAIL, "KE", samples.IP, samples.WALLET),
    )

    fun limits(
        deposit: String = """{"min":130,"max":61772.5,"step":1,"supportsDecimals":false}""",
        payout: String = """{"min":0.85,"max":480.1234567,"step":0,"supportsDecimals":true}""",
    ) = """{"deposit":$deposit,"payout":$payout,"supported":true}"""

    private fun field(name: String, required: Boolean = true) =
        """{"key":"$name","type":"string","required":$required}"""

    val payerFields = "[${field("phoneNumber")},${field("carrierCode")}]"
    val walletFields =
        "[${field("blockchainWalletAddress")},${field("blockchainMemo", false)},${field("sandboxPayoutStatus", false)}]"

    fun quote(
        pay: String = "650",
        receive: String = "4.85",
        transferType: String? = "stk_push",
        depositFields: String = payerFields,
        payoutFields: String = walletFields,
        fees: String = """[{"id":"service_fee","amount":12.501}]""",
        coinFees: String = """[{"id":"gas","amount":0.01}]""",
        currency: String = "KES",
        contract: String = samples.CONTRACT,
    ) = """
        {"quoteId":"quote-1","quoteExpiresAt":"2025-12-31T05:50:00.000Z",
         "deposit":{"currencyCode":"$currency",${transferType?.let { "\"transferType\":\"$it\"," }.orEmpty()}
           "fieldsToCreateOrder":$depositFields,
           "cashout":{"amountBeforeFees":$pay,"amountBeforeFeesUsd":5.0123,"amountAfterFees":637.499,
             "chargedFees":$fees}},
         "payout":{"currencyCode":"BASE_USDC","currencyDetails":{"contractAddress":"$contract"},
           "fieldsToCreateOrder":$payoutFields,
           "cashout":{"amountBeforeFees":4.86,"amountAfterFees":$receive,"amountAfterFeesUsd":4.8511,
             "chargedFees":$coinFees}}}
        """.trimIndent()

    const val PROMPT =
        """"isIntermediateActionAvailable":true,"intermediateActionExecuted":false,""" +
            """"intermediateActionMaxAttempts":3,"intermediateActionAttempts":1,""" +
            """"intermediateActionNextAttemptAvailableAt":"2025-12-31T05:47:40.000Z",""" +
            """"intermediateActionTimeoutMs":60000,"""

    fun order(
        status: String = "deposit_awaiting",
        id: String = samples.ORDER_ID,
        reference: String? = samples.REFERENCE,
        pay: String = "650",
        receive: String = "4.85",
        currency: String = "KES",
        coin: String = "BASE_USDC",
        contract: String = samples.CONTRACT,
        wallet: String = samples.WALLET,
        type: String = "stk_push",
        prompt: String = PROMPT,
        toConfirm: String = "[]",
        payoutMeta: String = "{}",
    ) = """
        {"_id":"$id","status":"$status","updatedAt":"2025-12-31T05:46:40.123Z","expiresAt":"2025-12-31T05:51:40Z",
         ${reference?.let { "\"merchantOrderParams\":\"$it\"," }.orEmpty()}
         "deposit":{"currencyCode":"$currency","cashout":{"amountBeforeFees":$pay},
           "providedFieldsToCreateOrder":{"phoneNumber":"254700000001","carrierCode":"ke_safaricom"},
           "transferInstructions":{"type":"$type",$prompt"fieldsToConfirmOrder":$toConfirm,
             "transferDetails":[{"id":"amountToSend","label":"Amount","value":"$pay"}]}},
         "payout":{"currencyCode":"$coin","currencyDetails":{"contractAddress":"$contract"},
           "providedFieldsToCreateOrder":{"blockchainWalletAddress":"$wallet"},
           "cashout":{"amountAfterFees":$receive},"transaction":{"meta":$payoutMeta}}}
        """.trimIndent()

    fun created(order: String = order(), quoteUsed: String = "true") = """{"quoteUsed":$quoteUsed,"order":$order}"""
}
