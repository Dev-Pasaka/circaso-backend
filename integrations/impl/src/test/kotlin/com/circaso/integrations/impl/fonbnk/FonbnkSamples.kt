package com.circaso.integrations.impl.fonbnk

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutDestination
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.PhoneNumber
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Made-up data throughout: no real key, person, order or transaction. */
internal object FonbnkSamples {
    const val CLIENT_ID = "client-made-up"
    const val API_SECRET = "c2VjcmV0LXRlc3Q"
    const val CONTRACT = "0x00000000000000000000000000000000000000c0"
    const val EMAIL = "someone+made.up@example.com"
    const val IP = "203.0.113.7"
    const val WALLET = "0x00000000000000000000000000000000000000aa"
    const val DEPOSIT_ADDRESS = "0x00000000000000000000000000000000000000dd"
    const val TX_HASH = "0xabc123"
    const val REFERENCE = "0197f0aa-0000-7000-8000-000000000001"
    const val ORDER_ID = "66f0c0ffee00000000000001"
    val clock: Clock = Clock.fixed(Instant.ofEpochMilli(1_767_160_000_000), ZoneOffset.UTC)

    val route = Rail.route(CONTRACT)
    val receive500 = PayoutAsk(route, PayoutAmount.Receive(FiatAmount.ofWholeUnits(500, "KES")))

    fun partner(clients: FakeHttpClients): FonbnkPartner =
        FonbnkPartner(
            FonbnkClient(
                reads = clients.named(FonbnkClient.READS) { baseUrl = FonbnkClient.BASE_URL },
                orders = clients.named(FonbnkClient.ORDERS) { baseUrl = FonbnkClient.BASE_URL },
                clientId = CLIENT_ID,
                signer = FonbnkSigner.of(API_SECRET)!!,
                clock = clock,
            ),
        )

    fun partner(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): FonbnkPartner =
        partner(FakeHttpClients(handler))

    fun newOrder(
        needs: Set<PartnerNeed> = setOf(PartnerNeed.PAYEE_PHONE),
        ask: PayoutAsk = receive500,
        phone: String = "+254700000001",
    ) = NewPartnerOrder(
        reference = REFERENCE,
        quote =
            PartnerQuote(
                partnerQuoteId = "quote-1",
                expiresAt = clock.instant().plusSeconds(60),
                pay = Money(4_012_345, Asset.USDC),
                receive = FiatAmount.ofWholeUnits(500, "KES"),
                fees = emptyList(),
                needs = needs,
            ),
        ask = ask,
        destination = PayoutDestination.MobileMoney(PhoneNumber.parse(phone)!!),
        customer = PartnerCustomer(EMAIL, "KE", IP, WALLET),
    )

    fun currencies(
        carriers: String = """[{"code":"ke_safaricom","name":"Safaricom"},{"code":"ke_airtel"}]""",
        contract: String = "\"$CONTRACT\"",
        deposit: Boolean = true,
        payout: Boolean = true,
    ) = """
        [{"currencyType":"crypto","currencyCode":"BASE_USDC","pairs":["KES"],
          "currencyDetails":{"contractAddress":$contract,"network":"BASE"},
          "paymentChannels":[{"type":"crypto","transferTypes":["manual"],
            "isDepositAllowed":$deposit,"isPayoutAllowed":true}]},
         {"currencyType":"fiat","currencyCode":"KES","currencyDetails":{"countryIsoCode":"KE"},
          "paymentChannels":[{"type":"bank","isDepositAllowed":false,"isPayoutAllowed":true},
            {"type":"mobile_money","isDepositAllowed":true,"isPayoutAllowed":$payout,"carriers":$carriers}]}]
        """.trimIndent()

    fun limits(
        deposit: String = """{"min":0.85,"max":480.123456,"minUsd":0.85,"step":0,"supportsDecimals":true}""",
        payout: String = """{"min":109,"max":61772,"step":1,"supportsDecimals":false}""",
    ) = """{"deposit":$deposit,"payout":$payout,"supported":true}"""

    fun quote(
        pay: String = "4.012345",
        receive: String = "500",
        fields: String = """[{"key":"phoneNumber","type":"phone","required":true}]""",
        transferType: String = "manual",
        coinFees: String = """[{"id":"gas","recipient":"platform","type":"flat","amount":0.01}]""",
        fees: String = """[{"id":"service_fee","recipient":"platform","type":"percentage","amount":12.501}]""",
        coin: String = """"currencyCode":"BASE_USDC","currencyDetails":{"contractAddress":"$CONTRACT"},""",
    ) = """
        {"quoteId":"quote-1","quoteExpiresAt":"2025-12-31T05:50:00.000Z",
         "deposit":{$coin"transferType":"$transferType","fieldsToCreateOrder":[],
           "cashout":{"amountBeforeFees":$pay,"amountAfterFees":3.9,
             "chargedFees":$coinFees}},
         "payout":{"currencyCode":"KES","fieldsToCreateOrder":$fields,
           "cashout":{"amountBeforeFees":512.5,"amountAfterFees":$receive,
             "chargedFees":$fees}}}
        """.trimIndent()

    fun order(
        status: String = "deposit_awaiting",
        id: String = ORDER_ID,
        reference: String? = REFERENCE,
        amountToSend: String = "\"4.012345\"",
        transferType: String = "manual",
        payoutMeta: String = "{}",
        extra: String = "",
        coin: String = """"currencyCode":"BASE_USDC",""",
        address: String = DEPOSIT_ADDRESS,
    ) = """
        {"_id":"$id","status":"$status","updatedAt":"2025-12-31T05:46:40.123Z","expiresAt":"2025-12-31T06:16:40Z",
         ${reference?.let { "\"merchantOrderParams\":\"$it\"," }.orEmpty()}
         "deposit":{$coin"cashout":{"amountBeforeFees":4.012345},
           "transferInstructions":{"type":"$transferType","transferDetails":[
             {"id":"recipientWalletAddress","label":"Address","value":"$address"},
             {"id":"amountToSend","label":"Amount","value":$amountToSend}]},
           "transaction":{"meta":{"transactionHash":"$TX_HASH"}}},
         "payout":{"currencyCode":"KES","cashout":{"amountAfterFees":500},"transaction":{"meta":$payoutMeta}}$extra}
        """.trimIndent()

    fun created(order: String = order(), quoteUsed: String = "true") = """{"quoteUsed":$quoteUsed,"order":$order}"""

    /** Everything logged anywhere while [work] runs, stack traces included. */
    suspend fun logsOf(work: suspend () -> Unit): String {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            work()
        } finally {
            root.detachAppender(appender)
        }
        val lines = synchronized(appender) { appender.list.toList() }
        return lines.joinToString("\n") { line ->
            line.formattedMessage + line.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
        }
    }
}
