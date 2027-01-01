package com.circaso.payments

import com.circaso.identity.api.VerifiedPhone
import com.circaso.identity.api.VerifiedPhones
import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpQuote
import com.circaso.payments.api.PartnerKyc
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.api.TopUpListener
import com.circaso.payments.api.TopUpPriceAsk
import com.circaso.payments.api.TopUpPriceView
import com.circaso.payments.api.TopUpStart
import com.circaso.payments.api.TopUpView
import com.circaso.payments.data.repositories.CashOutRepositoryImpl
import com.circaso.payments.data.repositories.DatabaseTransactor
import com.circaso.payments.data.repositories.PartnerCallRepositoryImpl
import com.circaso.payments.data.repositories.PaymentsOutboxImpl
import com.circaso.payments.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.payments.data.repositories.PriceRepositoryImpl
import com.circaso.payments.data.repositories.SettingsRepositoryImpl
import com.circaso.payments.data.repositories.TopUpPriceRepositoryImpl
import com.circaso.payments.data.repositories.TopUpRepositoryImpl
import com.circaso.payments.data.support.PaymentsExpiry
import com.circaso.payments.di.paymentsDatabaseSpec
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.support.LiveTopUpLimits
import com.circaso.payments.domain.support.OrderAlerts
import com.circaso.payments.domain.support.PartnerBells
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.PaymentGate
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.support.TopUpAtPartner
import com.circaso.payments.domain.support.TopUpChoice
import com.circaso.payments.domain.support.TopUpDriver
import com.circaso.payments.domain.support.TopUpFlow
import com.circaso.payments.domain.support.TopUpGate
import com.circaso.payments.domain.support.TopUpRows
import com.circaso.payments.domain.support.TopUpViews
import com.circaso.payments.domain.support.TopUpWording
import com.circaso.payments.domain.support.TopUpWordings
import com.circaso.payments.domain.usecases.CancelTopUp
import com.circaso.payments.domain.usecases.ConfirmTopUp
import com.circaso.payments.domain.usecases.FindUnsettledTopUp
import com.circaso.payments.domain.usecases.GetTopUp
import com.circaso.payments.domain.usecases.GetTopUpOffer
import com.circaso.payments.domain.usecases.GiveMpesaCode
import com.circaso.payments.domain.usecases.PriceTopUp
import com.circaso.payments.domain.usecases.PromptTopUp
import com.circaso.payments.domain.usecases.StartTopUp
import com.circaso.payments.domain.usecases.SweepTopUps
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import com.circaso.shared.getOrNull
import com.circaso.wallet.api.IncomingTransfer
import com.circaso.wallet.api.WalletAmount
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertNotNull

/** One person topping up through one partner on testnet, on PostgreSQL. Everything outside payments is in memory. */
class TopUpHarness {
    val database: Database = TestPostgres.database(paymentsDatabaseSpec)
    val clock = MovableClock()
    val alerts = RecordingAlerts()
    val partner = FakeTopUps()
    val person = UserId.new()
    val wallets = MemoryWallets()
    val policy = MemoryPolicy()
    val emails = MemoryEmails()
    val accounts = MemoryAccounts()
    val phones = MemoryPhones()
    val kyc = MemoryKyc()
    val bus = MemoryBus()
    val told = CopyOnWriteArrayList<TopUpView>()
    val reminded = CopyOnWriteArrayList<TopUpView>()

    val orders = TopUpRepositoryImpl(database)
    val cashOuts = CashOutRepositoryImpl(database)
    val prices = TopUpPriceRepositoryImpl(database)
    val cashOutPrices = PriceRepositoryImpl(database)
    val settings = SettingsRepositoryImpl(database)
    val callRows = PartnerCallRepositoryImpl(database)
    private val previews = PreviewAccessRepositoryImpl(database)
    private val transactor = DatabaseTransactor(database)
    val partners =
        FakePartners(
            "acme" to FakePaymentPartner().also { it.topUps = partner },
            "draft" to FakePaymentPartner().also { it.topUps = partner },
            "cash-only" to FakePaymentPartner().also { it.topUps = partner },
        )

    /** Acme's words for topping up are approved; draft's aren't; and cash-only has words for cashing out alone. */
    private val wordings =
        TopUpWordings(
            mapOf(
                "acme" to TopUpWording(assertNotNull(wordingsFor("acme").of("acme")), isApproved = true),
                "draft" to TopUpWording(assertNotNull(wordingsFor("draft").of("draft")), isApproved = false),
            ),
        )

    @Volatile
    var contract = FakePaymentPartner.USDC
    private val contracts =
        RouteContracts(
            object : UsdcContracts {
                override fun contractOn(network: Network, blockchain: String): String = contract
            },
        )
    private val book = SettingsBook(settings, alerts, clock)
    private val reads = PartnerReads(alerts, clock)
    private val choice = TopUpChoice(book, partners, reads, contracts, alerts, wordings)

    @Volatile
    var boundKyc: PartnerKyc? = kyc
    val gate =
        TopUpGate(
            PaymentGate(book, previews),
            partners,
            wordings,
            accounts,
            phones,
            alerts,
            policy = { policy },
            kyc = { boundKyc },
        )
    val calls = PartnerCalls(callRows, transactor, RecordingMetrics(), alerts, clock)
    private val views = TopUpViews(wordings, calls, clock)
    private val said = OrderAlerts(alerts, clock)
    private val flow =
        TopUpFlow(
            orders,
            transactor,
            PaymentsOutboxImpl(database),
            bus,
            views,
            said,
            clock,
            listener = {
                object : TopUpListener {
                    override suspend fun orderMoved(order: TopUpView) {
                        told += order
                    }

                    override suspend fun didYouPay(order: TopUpView) {
                        reminded += order
                    }
                }
            },
        )
    private val driver = TopUpDriver(flow, partners, calls, wallets, alerts, said, clock)
    private val atPartner = TopUpAtPartner(orders, partners, calls, driver, clock)

    val offer = GetTopUpOffer(gate, LiveTopUpLimits(choice, alerts, clock), wallets, views)
    val price = PriceTopUp(gate, choice, prices, wallets, views, alerts, clock)
    val start =
        StartTopUp(
            gate = gate,
            choice = choice,
            rows = TopUpRows(prices, orders, cashOuts, settings),
            contracts = contracts,
            reads = reads,
            emails = emails,
            wallets = wallets,
            calls = calls,
            flow = flow,
            driver = driver,
            transactor = transactor,
            views = views,
            clock = clock,
        )
    val get = GetTopUp(orders, views)
    val prompt = PromptTopUp(atPartner, orders, calls, gate, driver, flow, views, clock)
    val confirm = ConfirmTopUp(atPartner, orders, driver, flow, views, clock)
    val cancel = CancelTopUp(atPartner, driver, views)
    val giveCode = GiveMpesaCode(orders, calls, flow, views)
    val unsettled = FindUnsettledTopUp(orders, calls, views, clock)
    val sweep = SweepTopUps(orders, calls, driver, flow, alerts, said, clock)
    val cashOutBell = RecordingBell()
    val bell = PartnerBells(orders, driver, cashOutBell)

    suspend fun reset() {
        TestPostgres.truncate("payments")
        PaymentsExpiry(database).run()
        settings.seed(PaymentSettings.closed(NETWORK, clock.now))
        allow(3)
        phones.numbers[person] = CashOutHarness.PHONE
        wallets.addresses[person] = ADDRESS
        partner.pricing = { ask -> Resource.success(quoteFor(ask.amount)) }
        partner.creating = { asked ->
            val made = made(asked.reference)
            partner.found = Resource.success(made.copy(isQuoteHonoured = null))
            PartnerReply.Accepted(made)
        }
        partner.prompting = {
            val one = found().prompt?.attempts ?: 0
            says { it.copy(prompt = promptOf(one + 1, nextAt = clock.now.plus(AGAIN_AFTER))) }
            PartnerReply.Accepted(found())
        }
        partner.confirming = {
            says(PartnerOrderStatus.CHECKING_DEPOSIT)
            PartnerReply.Accepted(found())
        }
        partner.cancelling = {
            says(PartnerOrderStatus.CANCELLED)
            PartnerReply.Accepted(found())
        }
    }

    /** Saves the settings as staff do, and lets this server's copy of the old ones run out. */
    suspend fun allow(
        orders: Int,
        state: OnRampState = OnRampState.ON,
        names: List<String> = listOf("acme"),
    ) {
        val row = settings.load().getValue(NETWORK)
        assertNotNull(settings.update(row, null, "staff", clock.now, OnRampChange(state, names, orders)))
        clock.pass(Duration.ofSeconds(10))
    }

    suspend fun previewed(userId: UserId) = previews.grant(PreviewAccess(userId, NETWORK, "staff", clock.now))

    suspend fun allowed(): Int = settings.load().getValue(NETWORK).onRampOrdersAllowed

    fun quoteFor(amount: TopUpAmount) =
        TopUpQuote(
            partnerQuoteId = "tq-1",
            expiresAt = clock.now.plus(Duration.ofMinutes(10)),
            pay = (amount as? TopUpAmount.Pay)?.amount ?: PAY,
            receive = (amount as? TopUpAmount.Receive)?.amount ?: RECEIVE,
            fees = emptyList(),
            coinFees = emptyList(),
            needs = emptySet(),
            depositUsd = BigDecimal("10.13"),
            payoutUsd = BigDecimal("9.98"),
        )

    /** The order a partner that keeps to everything answers a create with. */
    fun made(reference: String) =
        TopUpOrder(
            partnerOrderId = "to-$reference",
            reference = reference,
            status = PartnerOrderStatus.AWAITING_DEPOSIT,
            rawStatus = "awaiting_deposit",
            isQuoteHonoured = true,
            pay = PAY,
            receive = RECEIVE,
            isOtherMoney = false,
            tokenAddress = FakePaymentPartner.USDC,
            walletAddress = ADDRESS,
            promptAmount = PAY,
            prompt = promptOf(),
            expiresAt = clock.now.plus(DEADLINE),
            updatedAt = clock.now,
            payoutTxHash = null,
            isRefundFailed = false,
        )

    fun found(): TopUpOrder = checkNotNull(partner.found.getOrNull())

    /** From now on the partner has the order like this. */
    fun says(change: (TopUpOrder) -> TopUpOrder) {
        partner.found = Resource.success(change(found()).copy(updatedAt = clock.now))
    }

    fun says(status: PartnerOrderStatus) = says { it.copy(status = status) }

    fun ask(amount: TopUpAmount = TopUpAmount.Pay(PAY)) =
        TopUpPriceAsk(
            person,
            NETWORK,
            CashOutHarness.CHAIN,
            (amount as? TopUpAmount.Pay)?.amount,
            (amount as? TopUpAmount.Receive)?.amount,
        )

    suspend fun quoted(): TopUpPriceView = assertNotNull(price(ask()).getOrNull())

    fun startOf(quoteId: UUID, userId: UserId = person) = TopUpStart(userId, NETWORK, quoteId, CashOutHarness.IP)

    suspend fun opened(): TopUp {
        val order = assertNotNull(start(startOf(quoted().quoteId)).getOrNull())
        return row(order.orderId)
    }

    /** An order whose prompt went out and had its time. */
    suspend fun prompted(): TopUp {
        val order = opened()
        assertNotNull(prompt(person, order.orderId.value).getOrNull())
        clock.pass(Duration.ofSeconds(60))
        return row(order)
    }

    suspend fun row(orderId: UUID): TopUp = assertNotNull(orders.find(PaymentOrderId(orderId)))

    suspend fun row(order: TopUp): TopUp = row(order.orderId.value)

    /** The only order there is. */
    suspend fun only(): TopUp = orders.page(NETWORK, emptySet(), false, 10, null).single()

    suspend fun view(order: TopUp): TopUpView = assertNotNull(get(person, order.orderId.value))

    /** Lets [time] pass and the job run. */
    suspend fun later(time: Duration): Int {
        clock.pass(time)
        return sweep()
    }

    /** USDC lands in the person's wallet. */
    fun lands(txHash: String, minor: String = RECEIVE.amountMinor.toString()): UUID {
        val id = Uuid7.generate()
        wallets.came[txHash] = listOf(IncomingTransfer(id, WalletAmount("USDC", minor, "10"), clock.now))
        return id
    }

    companion object {
        val NETWORK = Network.TESTNET
        const val ADDRESS = "0xAaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val PAY = FakePaymentPartner.kes(130_000)
        val RECEIVE = FakePaymentPartner.usdc(9_980_000)
        val DEADLINE: Duration = Duration.ofMinutes(30)
        val AGAIN_AFTER: Duration = Duration.ofSeconds(90)
    }
}

class MemoryPhones : VerifiedPhones {
    val numbers = ConcurrentHashMap<UserId, PhoneNumber>()

    override suspend fun of(userId: UserId): VerifiedPhone? = numbers[userId]?.let(::VerifiedPhone)
}

class MemoryKyc : PartnerKyc {
    val asked = CopyOnWriteArrayList<PartnerKycAsk>()

    @Volatile
    var deciding: () -> PartnerKycDecision = { PartnerKycDecision(PartnerKycAnswer.PASSED) }

    override suspend fun check(ask: PartnerKycAsk): PartnerKycDecision {
        asked += ask
        return deciding()
    }
}
