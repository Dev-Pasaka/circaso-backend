package com.circaso.payments.data.support

import com.circaso.integrations.api.PartnerCoinFee
import com.circaso.integrations.api.PartnerFee
import com.circaso.payments.domain.models.PriceFees
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One fee as the `fees` columns keep it: minor units as a string; [decimals] is a coin's, null for shillings. */
@Serializable
internal data class FeeDocument(
    val label: String,
    val unit: String,
    val minor: String,
    val decimals: Int? = null,
)

@Serializable
internal data class FeesDocument(val lines: List<FeeDocument>)

/**
 * `payments.quotes.fees` and `payments.orders.fees`, typed both ways. Only this code writes them, so one that can't be
 * read is a bug and fails loudly.
 */
internal object FeeDocuments {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(fees: PriceFees): String {
        val inFiat = fees.inFiat.map { FeeDocument(it.label, it.amount.currency, it.amount.amountMinor.toString()) }
        val inCoin =
            fees.inCoin.map {
                FeeDocument(
                    it.label,
                    it.amount.asset.symbol,
                    it.amount.amountMinor.toString(),
                    it.amount.asset.decimals,
                )
            }
        return json.encodeToString(FeesDocument.serializer(), FeesDocument(inFiat + inCoin))
    }

    fun decode(stored: String): PriceFees {
        val lines = json.decodeFromString(FeesDocument.serializer(), stored).lines
        return PriceFees(
            inFiat =
                lines
                    .filter { it.decimals == null }
                    .map { PartnerFee(it.label, FiatAmount(it.minor.toLong(), it.unit)) },
            inCoin =
                lines.mapNotNull { line ->
                    line.decimals?.let {
                        PartnerCoinFee(
                            line.label,
                            Money(line.minor.toBigInteger(), Asset(line.unit, it)),
                        )
                    }
                },
        )
    }
}
