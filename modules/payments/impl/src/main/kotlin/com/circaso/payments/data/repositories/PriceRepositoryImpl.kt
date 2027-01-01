package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.payments.data.support.FeeDocuments
import com.circaso.payments.data.tables.Directions
import com.circaso.payments.data.tables.QuotesTable
import com.circaso.payments.domain.models.CashOutPrice
import com.circaso.payments.domain.models.PriceFees
import com.circaso.payments.domain.repositories.PriceRepository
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

/** The cash-outs of `payments.quotes`: enough of a partner's price to hand it back whole when the order is made. */
class PriceRepositoryImpl(private val database: Database) : PriceRepository {
    override suspend fun insert(price: CashOutPrice) {
        val route = price.ask.route
        database.tx("quotes.insert") {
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
                it[askedSide] = if (price.ask.amount is PayoutAmount.Pay) PAY else RECEIVE
                it[assetMinor] =
                    price.quote.pay.amountMinor
                        .longValueExact()
                it[fiatMinor] = price.quote.receive.amountMinor
                it[currency] = price.quote.receive.currency
                it[fees] = FeeDocuments.encode(PriceFees(price.quote.fees, price.quote.coinFees))
                it[needs] = price.quote.needs.joinToString(SEPARATOR) { need -> need.name }
                it[validUntil] = price.expiresAt
                it[createdAt] = price.createdAt
                it[expiresAt] = price.expiresAt.plus(KEPT)
            }
        }
    }

    override suspend fun find(quoteId: UUID): CashOutPrice? =
        database.tx("quotes.find") {
            QuotesTable
                .selectAll()
                .where { (QuotesTable.direction eq Directions.CASH_OUT) and (QuotesTable.quoteId eq quoteId) }
                .map { it.toPrice() }
                .singleOrNull()
        }

    private fun ResultRow.toPrice(): CashOutPrice {
        val pay = Money(this[QuotesTable.assetMinor], Asset.USDC)
        val receive = FiatAmount(this[QuotesTable.fiatMinor], this[QuotesTable.currency])
        val fees = FeeDocuments.decode(this[QuotesTable.fees])
        return CashOutPrice(
            quoteId = this[QuotesTable.quoteId],
            userId = UserId(this[QuotesTable.userId]),
            network = Network.valueOf(this[QuotesTable.network]),
            partner = this[QuotesTable.partner],
            // The side the person typed is exactly the quote's: a price that differs is never kept.
            ask =
                PayoutAsk(
                    route(),
                    if (this[QuotesTable.askedSide] == PAY) PayoutAmount.Pay(pay) else PayoutAmount.Receive(receive),
                ),
            quote =
                PartnerQuote(
                    partnerQuoteId = this[QuotesTable.partnerQuoteId],
                    expiresAt = this[QuotesTable.partnerExpiresAt],
                    pay = pay,
                    receive = receive,
                    fees = fees.inFiat,
                    needs =
                        this[QuotesTable.needs]
                            .split(SEPARATOR)
                            .filter { it.isNotBlank() }
                            .map(PartnerNeed::valueOf)
                            .toSet(),
                    coinFees = fees.inCoin,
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
