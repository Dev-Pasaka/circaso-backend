package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpQuote
import com.circaso.payments.data.support.FeeDocuments
import com.circaso.payments.data.tables.Directions
import com.circaso.payments.data.tables.QuotesTable
import com.circaso.payments.domain.models.PriceFees
import com.circaso.payments.domain.models.TopUpPrice
import com.circaso.payments.domain.repositories.TopUpPriceRepository
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import java.time.Duration
import java.util.UUID

/** The top-ups of `payments.quotes`: enough of a partner's price to hand it back whole when the order is made. */
class TopUpPriceRepositoryImpl(private val database: Database) : TopUpPriceRepository {
    override suspend fun insert(price: TopUpPrice) {
        val route = price.ask.route
        database.tx("top-up-quotes.insert") {
            QuotesTable.insert {
                it[quoteId] = price.quoteId
                it[userId] = price.userId.value
                it[network] = price.network.name
                it[partner] = price.partner
                it[partnerQuoteId] = price.quote.partnerQuoteId
                it[partnerExpiresAt] = price.quote.expiresAt
                it[blockchain] = route.blockchain
                it[tokenAddress] = route.tokenAddress
                it[destinationKind] = route.kind.name
                it[countryIso] = route.countryIso
                it[operator] = route.operator?.name
                it[carrier] = route.carrier
                it[askedSide] = if (price.ask.amount is TopUpAmount.Pay) PAY else RECEIVE
                it[assetMinor] =
                    price.quote.receive.amountMinor
                        .longValueExact()
                it[fiatMinor] = price.quote.pay.amountMinor
                it[currency] = price.quote.pay.currency
                it[direction] = Directions.TOP_UP
                it[depositUsd] = price.quote.depositUsd?.toPlainString()
                it[payoutUsd] = price.quote.payoutUsd?.toPlainString()
                it[fees] = FeeDocuments.encode(PriceFees(price.quote.fees, price.quote.coinFees))
                it[needs] = price.quote.needs.joinToString(SEPARATOR) { need -> need.name }
                it[validUntil] = price.expiresAt
                it[createdAt] = price.createdAt
                it[expiresAt] = price.expiresAt.plus(KEPT)
            }
        }
    }

    override suspend fun find(quoteId: UUID): TopUpPrice? =
        database.tx("top-up-quotes.find") {
            QuotesTable
                .selectAll()
                .where { (QuotesTable.direction eq Directions.TOP_UP) and (QuotesTable.quoteId eq quoteId) }
                .map { it.toPrice() }
                .singleOrNull()
        }

    private fun ResultRow.toPrice(): TopUpPrice {
        val receive = Money(this[QuotesTable.assetMinor], Asset.USDC)
        val pay = FiatAmount(this[QuotesTable.fiatMinor], this[QuotesTable.currency])
        val fees = FeeDocuments.decode(this[QuotesTable.fees])
        return TopUpPrice(
            quoteId = this[QuotesTable.quoteId],
            userId = UserId(this[QuotesTable.userId]),
            network = Network.valueOf(this[QuotesTable.network]),
            partner = this[QuotesTable.partner],
            // The side the person typed is exactly the quote's: a price that differs is never kept.
            ask =
                TopUpAsk(
                    route(),
                    if (this[QuotesTable.askedSide] == PAY) TopUpAmount.Pay(pay) else TopUpAmount.Receive(receive),
                ),
            quote =
                TopUpQuote(
                    partnerQuoteId = this[QuotesTable.partnerQuoteId],
                    expiresAt = this[QuotesTable.partnerExpiresAt],
                    pay = pay,
                    receive = receive,
                    fees = fees.inFiat,
                    needs =
                        this[QuotesTable.needs]
                            .split(SEPARATOR)
                            .filter { it.isNotBlank() }
                            .map(TopUpNeed::valueOf)
                            .toSet(),
                    coinFees = fees.inCoin,
                    depositUsd = this[QuotesTable.depositUsd]?.toBigDecimal(),
                    payoutUsd = this[QuotesTable.payoutUsd]?.toBigDecimal(),
                ),
            expiresAt = this[QuotesTable.validUntil],
            createdAt = this[QuotesTable.createdAt],
        )
    }

    private fun ResultRow.route() =
        PayoutRoute(
            blockchain = this[QuotesTable.blockchain],
            asset = Asset.USDC,
            tokenAddress = this[QuotesTable.tokenAddress],
            kind = PayoutKind.valueOf(this[QuotesTable.destinationKind]),
            countryIso = this[QuotesTable.countryIso],
            currency = this[QuotesTable.currency],
            operator = this[QuotesTable.operator]?.let(MobileOperator::valueOf),
            carrier = this[QuotesTable.carrier],
        )

    private companion object {
        const val PAY = "PAY"
        const val RECEIVE = "RECEIVE"
        const val SEPARATOR = ","

        /** An expired price is kept a day, so that using it says it expired rather than that it never was. */
        val KEPT: Duration = Duration.ofDays(1)
    }
}
