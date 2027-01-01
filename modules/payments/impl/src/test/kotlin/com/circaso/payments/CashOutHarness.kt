package com.circaso.payments

import com.circaso.identity.api.AccountDirectory
import com.circaso.identity.api.AccountKind
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.SignInEmail
import com.circaso.identity.api.SignInEmails
import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutAmount
import com.circaso.messaging.api.ChatId
import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutOrder
import com.circaso.payments.api.CashOutOrderListener
import com.circaso.payments.api.CashOutPolicy
import com.circaso.payments.api.CashOutQuote
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.api.CashOutStart
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.data.repositories.CashOutRepositoryImpl
import com.circaso.payments.data.repositories.ConsentRepositoryImpl
import com.circaso.payments.data.repositories.DatabaseTransactor
import com.circaso.payments.data.repositories.PartnerCallRepositoryImpl
import com.circaso.payments.data.repositories.PaymentsOutboxImpl
import com.circaso.payments.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.payments.data.repositories.PriceRepositoryImpl
import com.circaso.payments.data.repositories.SettingsRepositoryImpl
import com.circaso.payments.data.support.PaymentsExpiry
import com.circaso.payments.di.paymentsDatabaseSpec
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.support.CashOutAnswers
import com.circaso.payments.domain.support.CashOutDriver
import com.circaso.payments.domain.support.CashOutFlow
import com.circaso.payments.domain.support.CashOutGate
import com.circaso.payments.domain.support.CashOutRows
import com.circaso.payments.domain.support.CashOutViews
import com.circaso.payments.domain.support.LiveLimits
import com.circaso.payments.domain.support.OrderAlerts
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.PartnerChoice
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.PaymentGate
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.usecases.CancelCashOut
import com.circaso.payments.domain.usecases.FindCashOutDeposit
import com.circaso.payments.domain.usecases.GetCashOutOffer
import com.circaso.payments.domain.usecases.GetConsent
import com.circaso.payments.domain.usecases.HandleCashOutTransfer
import com.circaso.payments.domain.usecases.PriceCashOut
import com.circaso.payments.domain.usecases.ReconcileCalls
import com.circaso.payments.domain.usecases.RecordConsent
import com.circaso.payments.domain.usecases.StartCashOut
import com.circaso.payments.domain.usecases.SweepCashOuts
import com.circaso.shared.DomainEvent
import com.circaso.shared.EventBus
import com.circaso.shared.EventEnvelope
import com.circaso.shared.EventId
import com.circaso.shared.EventSubscription
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import com.circaso.wallet.api.GroupWalletSummary
import com.circaso.wallet.api.IncomingTransfer
import com.circaso.wallet.api.TransferId
import com.circaso.wallet.api.TransferSummary
import com.circaso.wallet.api.WalletAmount
import com.circaso.wallet.api.Wallets
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertNotNull

/** One person cashing out through one partner on testnet, on PostgreSQL. Everything outside payments is in memory. */
class CashOutHarness {
    val database: Database = TestPostgres.database(paymentsDatabaseSpec)
    val clock = MovableClock()
    val alerts = RecordingAlerts()
    val partner = FakePaymentPartner()
    val person = UserId.new()
    val wallets = MemoryWallets()
    val accounts = MemoryAccounts()
    val policy = MemoryPolicy()
    val emails = MemoryEmails()
    val bus = MemoryBus()
    val told = CopyOnWriteArrayList<CashOutOrder>()

    val orders = CashOutRepositoryImpl(database)
    val prices = PriceRepositoryImpl(database)
    val consents = ConsentRepositoryImpl(database)
    private val settings = SettingsRepositoryImpl(database)
    val callRows = PartnerCallRepositoryImpl(database)
    private val transactor = DatabaseTransactor(database)
    val other = FakePaymentPartner()
    private val partners = FakePartners("acme" to partner, "zeta" to other)
    val wordings = wordingsFor("acme", "zeta")
    private val contracts =
        RouteContracts(
            object : UsdcContracts {
                override fun contractOn(network: Network, blockchain: String): String = FakePaymentPartner.USDC
            },
        )
    private val book = SettingsBook(settings, alerts, clock)
    private val reads = PartnerReads(alerts, clock)
    private val choice = PartnerChoice(book, partners, reads, contracts, alerts, wordings)
    val gate =
        CashOutGate(
            PaymentGate(book, PreviewAccessRepositoryImpl(database)),
            partners,
            wordings,
            consents,
            accounts,
            policy = { policy },
        )
    val views = CashOutViews(wordings)
    private val metrics = RecordingMetrics()
    private val calls = PartnerCalls(callRows, transactor, metrics, alerts, clock)
    private val said = OrderAlerts(alerts, clock)
    val flow = flowSaying(said)

    private fun flowSaying(said: OrderAlerts) =
        CashOutFlow(
            orders,
            transactor,
            PaymentsOutboxImpl(database),
            bus,
            views,
            alerts,
            said,
            clock,
            listener = {
                object : CashOutOrderListener {
                    override suspend fun orderMoved(order: CashOutOrder) {
                        told += order
                    }
                }
            },
        )

    val driver = driverOf(flow, said)

    private fun driverOf(flow: CashOutFlow, said: OrderAlerts) =
        CashOutDriver(flow, wallets, partners, calls, gate, alerts, said, clock)

    val answers = CashOutAnswers(orders, driver, alerts)
    val offer = GetCashOutOffer(gate, LiveLimits(choice, alerts, clock, PATIENCE), emails, views)
    val consent = GetConsent(gate)
    val agree = RecordConsent(gate, consents, clock)
    val price = PriceCashOut(gate, choice, prices, views, alerts, clock)
    val start =
        StartCashOut(
            gate = gate,
            rows = CashOutRows(prices, orders, consents, settings),
            partners = partners,
            wordings = wordings,
            contracts = contracts,
            reads = reads,
            emails = emails,
            wallets = wallets,
            calls = calls,
            flow = flow,
            transactor = transactor,
            views = views,
            alerts = alerts,
            clock = clock,
        )
    val cancel = CancelCashOut(orders, wallets, flow, views)
    val deposit = FindCashOutDeposit(orders, gate, alerts, clock)
    val transferred = HandleCashOutTransfer(orders, wallets, driver)
    val sweep = SweepCashOuts(orders, driver, flow, alerts, said, clock)

    /** The job as a server has it that has just started: it knows of nothing that was said before. */
    fun sweepOfNewServer(): SweepCashOuts {
        val said = OrderAlerts(alerts, clock)
        val flow = flowSaying(said)
        return SweepCashOuts(orders, driverOf(flow, said), flow, alerts, said, clock)
    }

    val reconcile = ReconcileCalls(callRows, partners, alerts, metrics, clock) { answers }

    suspend fun reset() {
        TestPostgres.truncate("payments")
        PaymentsExpiry(database).run()
        settings.seed(PaymentSettings.closed(NETWORK, clock.now))
        allow(3)
        accounts.phones[PHONE] = person
        wallets.addresses[person] = ADDRESS
        consents.record(Consent(person, "acme", "acme-v1", clock.now))
        partner.routes = Resource.success(listOf(FakePaymentPartner.route(CHAIN)))
        partner.pricing = { ask -> Resource.success(quoteFor(ask.amount)) }
        partner.creating = { asked -> PartnerReply.Accepted(made(asked.reference)) }
        partner.confirming = { PartnerReply.Accepted(says(PartnerOrderStatus.CHECKING_DEPOSIT)) }
    }

    /** Saves the settings as staff do, and lets this server's copy of the old ones run out. */
    suspend fun allow(
        orders: Int,
        state: OffRampState = OffRampState.ON,
        names: List<String> = listOf("acme"),
    ) {
        val row = settings.load().getValue(NETWORK)
        val saved = row.copy(offRampState = state, offRampPartners = names)
        assertNotNull(settings.update(saved, orders, "staff", clock.now))
        clock.pass(Duration.ofSeconds(10))
    }

    suspend fun allowed(): Int = settings.load().getValue(NETWORK).ordersAllowed

    private fun quoteFor(amount: PayoutAmount) =
        PartnerQuote(
            partnerQuoteId = "pq-1",
            expiresAt = clock.now.plus(Duration.ofMinutes(10)),
            pay = (amount as? PayoutAmount.Pay)?.amount ?: PAY,
            receive = (amount as? PayoutAmount.Receive)?.amount ?: RECEIVE,
            fees = emptyList(),
            needs = emptySet(),
        )

    /** The order a partner that keeps to everything answers a create with. */
    fun made(reference: String): PartnerOrder =
        FakePaymentPartner.order(PartnerOrderStatus.AWAITING_DEPOSIT, reference, "po-$reference").copy(
            isQuoteHonoured = true,
            pay = PAY,
            receive = RECEIVE,
            depositAddress = DEPOSIT,
            depositAmount = PAY,
            expiresAt = clock.now.plus(Duration.ofMinutes(60)),
            updatedAt = clock.now,
        )

    /** The one order there is, as the partner has it now, in [status]. */
    fun says(status: PartnerOrderStatus): PartnerOrder {
        val reference = partner.created.last().reference
        return made(reference).copy(status = status, rawStatus = status.name.lowercase(), isQuoteHonoured = null)
    }

    fun partnerSays(status: PartnerOrderStatus, change: (PartnerOrder) -> PartnerOrder = { it }) {
        partner.found = Resource.success(change(says(status)))
    }

    fun request(phone: PhoneNumber? = PHONE) = CashOutAsk(person, NETWORK, CHAIN, RECEIVE, null, phone)

    suspend fun quoted(): CashOutQuote = assertNotNull(price(request()).getOrNull())

    fun startOf(quoteId: UUID, userId: UserId = person) = CashOutStart(userId, NETWORK, quoteId, PHONE, IP)

    suspend fun opened(): CashOut {
        val order = assertNotNull(start(startOf(quoted().quoteId)).getOrNull())
        partnerSays(PartnerOrderStatus.AWAITING_DEPOSIT)
        return row(order.orderId)
    }

    suspend fun row(orderId: UUID): CashOut = assertNotNull(orders.find(PaymentOrderId(orderId)))

    suspend fun row(order: CashOut): CashOut = row(order.orderId.value)

    /** The wallet's record of the person's payment of [order]. */
    fun paymentOf(order: CashOut, state: String = "CONFIRMED") =
        TransferSummary(
            transferId = TransferId.new(),
            senderId = person,
            recipientId = null,
            destinationAddress = DEPOSIT.lowercase(),
            amount = WalletAmount("USDC", PAY.amountMinor.toString(), "10"),
            state = state,
            chatId = null,
            signerId = person,
            blockchain = CHAIN,
            txHash = "0xpaid-${order.orderId}",
            rampOrderId = order.orderId.value,
            tokenAddress = FakePaymentPartner.USDC,
        )

    /** The payment lands in the wallet and its event is heard. */
    suspend fun paid(order: CashOut, transfer: TransferSummary = paymentOf(order)): CashOut {
        wallets.transfers[transfer.transferId] = transfer
        assertNotNull(transferred(order.orderId.value, transfer.transferId.value).getOrNull())
        return row(order)
    }

    /** Lets [time] pass and the job run. */
    suspend fun later(time: Duration): Int {
        clock.pass(time)
        return sweep()
    }

    companion object {
        val NETWORK = Network.TESTNET
        const val CHAIN = "BASE-SEPOLIA"
        const val ADDRESS = "0x1111111111111111111111111111111111111111"
        const val DEPOSIT = "0xDddddddddddddddddddddddddddddddddddddddD"
        private val PATIENCE: Duration = Duration.ofMillis(300)
        const val IP = "203.0.113.9"
        val PAY: Money = FakePaymentPartner.usdc(10_000_000)
        val RECEIVE = FakePaymentPartner.kes(129_000)
        val PHONE: PhoneNumber = checkNotNull(PhoneNumber.parse("+254712345678"))
    }
}

class MemoryWallets : Wallets {
    val addresses = ConcurrentHashMap<UserId, String>()
    val transfers = ConcurrentHashMap<TransferId, TransferSummary>()

    override suspend fun hasWallet(userId: UserId): Boolean = addresses.containsKey(userId)

    override suspend fun transfer(transferId: TransferId): TransferSummary? = transfers[transferId]

    override suspend fun transferForOrder(orderId: UUID): TransferSummary? =
        transfers.values.firstOrNull { it.rampOrderId == orderId && it.state != "FAILED" }

    /** What reached a wallet, by its transaction. */
    val came = ConcurrentHashMap<String, List<IncomingTransfer>>()

    override suspend fun incoming(
        userId: UserId,
        blockchain: String,
        txHash: String,
    ): List<IncomingTransfer> =
        came[txHash].orEmpty().takeIf { addresses.containsKey(userId) && blockchain == CashOutHarness.CHAIN }.orEmpty()

    override suspend fun groupWallet(chatId: ChatId): GroupWalletSummary? = null

    override suspend fun depositAddress(userId: UserId, blockchain: String): String? =
        addresses[userId].takeIf { blockchain == CashOutHarness.CHAIN }
}

class MemoryAccounts : AccountDirectory {
    val phones = ConcurrentHashMap<PhoneNumber, UserId>()

    @Volatile
    var status = AccountStatus.ACTIVE

    override suspend fun status(userId: UserId): AccountStatus = status

    override suspend fun kind(userId: UserId): AccountKind = AccountKind.PERSON

    override suspend fun resolvePhones(phones: Set<PhoneNumber>): Map<PhoneNumber, UserId> =
        this.phones.filterKeys { it in phones }
}

class MemoryPolicy : CashOutPolicy {
    @Volatile
    var standing = CashOutStanding.CLEAR

    @Volatile
    var hasOther = false

    /** What happens elsewhere while this is asked. */
    @Volatile
    var meanwhile: suspend () -> Unit = {}

    override suspend fun standing(userId: UserId, network: Network): CashOutStanding {
        meanwhile()
        return standing
    }

    override suspend fun hasOpenOrder(userId: UserId): Boolean = hasOther
}

class MemoryEmails : SignInEmails {
    @Volatile
    var email: String? = "person@example.com"

    override suspend fun of(userId: UserId): SignInEmail? = email?.let(::SignInEmail)
}

class MemoryBus : EventBus {
    val published = CopyOnWriteArrayList<EventEnvelope>()

    override fun <E : DomainEvent> envelope(event: E, eventSerializer: KSerializer<E>): EventEnvelope =
        EventEnvelope(
            EventId.new(),
            event.type,
            1,
            Instant.now(),
            "payments",
            null,
            Json.encodeToJsonElement(eventSerializer, event),
        )

    override suspend fun publish(envelope: EventEnvelope) {
        published += envelope
    }

    override fun subscribe(subscription: EventSubscription) = Unit
}
