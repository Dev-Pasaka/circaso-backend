package com.circaso.payments.di

import com.circaso.infrastructure.api.DatabaseModuleSpec
import com.circaso.infrastructure.api.Databases
import com.circaso.infrastructure.api.ScheduledJob
import com.circaso.integrations.api.CustodySetups
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartnerNotifications
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.api.CashOutOrderListener
import com.circaso.payments.api.CashOutPolicy
import com.circaso.payments.api.PartnerCashOut
import com.circaso.payments.api.PartnerKyc
import com.circaso.payments.api.PartnerKycListener
import com.circaso.payments.api.PartnerKycPolicy
import com.circaso.payments.api.PartnerKycScreen
import com.circaso.payments.api.PartnerTopUps
import com.circaso.payments.api.PaymentOrdersAdmin
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.payments.api.TopUpListener
import com.circaso.payments.api.TopUpOrdersAdmin
import com.circaso.payments.data.metrics.TelemetryPaymentMetrics
import com.circaso.payments.data.repositories.CashOutRepositoryImpl
import com.circaso.payments.data.repositories.ConsentRepositoryImpl
import com.circaso.payments.data.repositories.DatabaseTransactor
import com.circaso.payments.data.repositories.PartnerCallRepositoryImpl
import com.circaso.payments.data.repositories.PartnerStandingRepositoryImpl
import com.circaso.payments.data.repositories.PaymentsOutboxImpl
import com.circaso.payments.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.payments.data.repositories.PriceRepositoryImpl
import com.circaso.payments.data.repositories.SettingsRepositoryImpl
import com.circaso.payments.data.repositories.TopUpPriceRepositoryImpl
import com.circaso.payments.data.repositories.TopUpRepositoryImpl
import com.circaso.payments.data.support.LoggedPaymentAlerts
import com.circaso.payments.data.support.PaymentsExpiry
import com.circaso.payments.data.support.SettingsUsdcContracts
import com.circaso.payments.data.tables.ConsentsTable
import com.circaso.payments.data.tables.OrderEventsTable
import com.circaso.payments.data.tables.OrdersTable
import com.circaso.payments.data.tables.PartnerCallsTable
import com.circaso.payments.data.tables.PartnerKycTable
import com.circaso.payments.data.tables.PreviewAccessTable
import com.circaso.payments.data.tables.QuotesTable
import com.circaso.payments.data.tables.SettingsTable
import com.circaso.payments.domain.ports.PartnerCallOutcomes
import com.circaso.payments.domain.ports.PartnerOrderBell
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.PaymentMetrics
import com.circaso.payments.domain.ports.PaymentsOutbox
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.payments.domain.repositories.PartnerStandingRepository
import com.circaso.payments.domain.repositories.PreviewAccessRepository
import com.circaso.payments.domain.repositories.PriceRepository
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.payments.domain.repositories.TopUpPriceRepository
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.payments.domain.support.CashOutAnswers
import com.circaso.payments.domain.support.CashOutDriver
import com.circaso.payments.domain.support.CashOutFlow
import com.circaso.payments.domain.support.CashOutGate
import com.circaso.payments.domain.support.CashOutRows
import com.circaso.payments.domain.support.CashOutViews
import com.circaso.payments.domain.support.LiveLimits
import com.circaso.payments.domain.support.LiveTopUpLimits
import com.circaso.payments.domain.support.OrderAlerts
import com.circaso.payments.domain.support.PartnerBells
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.PartnerChoice
import com.circaso.payments.domain.support.PartnerKycGate
import com.circaso.payments.domain.support.PartnerKycReads
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.PartnerWordings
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
import com.circaso.payments.domain.support.TopUpWordings
import com.circaso.payments.domain.usecases.AgreeToPartnerKyc
import com.circaso.payments.domain.usecases.CancelCashOut
import com.circaso.payments.domain.usecases.CancelTopUp
import com.circaso.payments.domain.usecases.CheckCashOutNow
import com.circaso.payments.domain.usecases.CheckPartner
import com.circaso.payments.domain.usecases.CheckPartnerKyc
import com.circaso.payments.domain.usecases.CheckTopUpNow
import com.circaso.payments.domain.usecases.CompareCashOuts
import com.circaso.payments.domain.usecases.ConfirmTopUp
import com.circaso.payments.domain.usecases.FindCashOutDeposit
import com.circaso.payments.domain.usecases.FindCashOutPayer
import com.circaso.payments.domain.usecases.FindCashOutQuoteOwner
import com.circaso.payments.domain.usecases.FindOpenCashOut
import com.circaso.payments.domain.usecases.FindTopUpQuoteOwner
import com.circaso.payments.domain.usecases.FindUnsettledTopUp
import com.circaso.payments.domain.usecases.ForgetPartnerStandings
import com.circaso.payments.domain.usecases.GetCashOut
import com.circaso.payments.domain.usecases.GetCashOutOffer
import com.circaso.payments.domain.usecases.GetConsent
import com.circaso.payments.domain.usecases.GetPartnerKyc
import com.circaso.payments.domain.usecases.GetSettings
import com.circaso.payments.domain.usecases.GetStaffCashOut
import com.circaso.payments.domain.usecases.GetStaffTopUp
import com.circaso.payments.domain.usecases.GetTopUp
import com.circaso.payments.domain.usecases.GetTopUpOffer
import com.circaso.payments.domain.usecases.GiveMpesaCode
import com.circaso.payments.domain.usecases.HandleCashOutTransfer
import com.circaso.payments.domain.usecases.HandlePartnerOrderChange
import com.circaso.payments.domain.usecases.IsCashOut
import com.circaso.payments.domain.usecases.IsPartnerRoute
import com.circaso.payments.domain.usecases.IsTopUpOpen
import com.circaso.payments.domain.usecases.ListCashOuts
import com.circaso.payments.domain.usecases.ListPartnerStandings
import com.circaso.payments.domain.usecases.ListPreviewAccess
import com.circaso.payments.domain.usecases.ListStaffCashOuts
import com.circaso.payments.domain.usecases.ListStaffTopUps
import com.circaso.payments.domain.usecases.ListTopUps
import com.circaso.payments.domain.usecases.OpenPartnerKycPage
import com.circaso.payments.domain.usecases.PriceCashOut
import com.circaso.payments.domain.usecases.PriceTopUp
import com.circaso.payments.domain.usecases.PromptTopUp
import com.circaso.payments.domain.usecases.ReconcileCalls
import com.circaso.payments.domain.usecases.RecordConsent
import com.circaso.payments.domain.usecases.SetPreviewAccess
import com.circaso.payments.domain.usecases.StartCashOut
import com.circaso.payments.domain.usecases.StartTopUp
import com.circaso.payments.domain.usecases.SweepCashOuts
import com.circaso.payments.domain.usecases.SweepTopUps
import com.circaso.payments.domain.usecases.UpdateSettings
import com.circaso.payments.domain.usecases.WatchUnsentConfirms
import com.circaso.payments.presentation.api.CashOutDeposits
import com.circaso.payments.presentation.api.PartnerCashOutImpl
import com.circaso.payments.presentation.api.PartnerKycImpl
import com.circaso.payments.presentation.api.PartnerTopUpsImpl
import com.circaso.payments.presentation.api.PaymentOrdersAdminImpl
import com.circaso.payments.presentation.api.PaymentsAdminImpl
import com.circaso.payments.presentation.api.PaymentsPartnerNotifications
import com.circaso.payments.presentation.api.TopUpOrdersAdminImpl
import com.circaso.payments.presentation.events.IdentityEventHandler
import com.circaso.payments.presentation.events.WalletEventHandler
import com.circaso.payments.presentation.services.CashOutEventsService
import com.circaso.payments.presentation.services.CashOutOfferService
import com.circaso.payments.presentation.services.CashOutService
import com.circaso.payments.presentation.services.PartnerKycService
import com.circaso.payments.presentation.services.PaymentEventsService
import com.circaso.payments.presentation.services.PaymentOrdersAdminService
import com.circaso.payments.presentation.services.PaymentsAdminService
import com.circaso.payments.presentation.services.TopUpOrdersAdminService
import com.circaso.payments.presentation.services.TopUpService
import com.circaso.shared.EventSubscription
import com.circaso.wallet.api.RampSaleDeposits
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module
import java.time.Clock
import java.time.Duration

/** Schema `payments`: its tables, its outbox and its Flyway scripts. */
internal val paymentsDatabaseSpec =
    DatabaseModuleSpec(
        schema = "payments",
        tables =
            listOf(
                SettingsTable,
                PreviewAccessTable,
                PartnerCallsTable,
                ConsentsTable,
                QuotesTable,
                OrdersTable,
                OrderEventsTable,
                PartnerKycTable,
            ),
        migrationsLocation = "classpath:db/payments",
        outbox = true,
    )

private val RECONCILE_INTERVAL: Duration = Duration.ofSeconds(30)
private val CASH_OUTS_INTERVAL: Duration = Duration.ofSeconds(10)

/** Four times a day, so that servers restarted every day still compare every day. */
private val COMPARE_INTERVAL: Duration = Duration.ofHours(6)
private val PURGE_INTERVAL: Duration = Duration.ofMinutes(10)

/**
 * Payments' Koin bindings (decision 2026-12-31). It reads nothing from the environment: what staff can change is in
 * `payments.settings`, and a partner's keys belong to its adapter in integrations. The app runs the doorbell and the
 * jobs; the ops process serves staff through [PaymentsAdmin].
 */
fun paymentsModule(): Module =
    module {
        val clock = Clock.systemUTC()

        // data
        single(named("payments.spec")) { paymentsDatabaseSpec }
        single(named("payments.database")) { get<Databases>().scope(paymentsDatabaseSpec.schema) }
        single<Transactor> { DatabaseTransactor(get(named("payments.database"))) }
        single<SettingsRepository> { SettingsRepositoryImpl(get(named("payments.database"))) }
        single<PreviewAccessRepository> { PreviewAccessRepositoryImpl(get(named("payments.database"))) }
        single<PartnerCallRepository> { PartnerCallRepositoryImpl(get(named("payments.database"))) }
        single<PaymentsOutbox> { PaymentsOutboxImpl(get(named("payments.database"))) }
        single<PriceRepository> { PriceRepositoryImpl(get(named("payments.database"))) }
        single<ConsentRepository> { ConsentRepositoryImpl(get(named("payments.database"))) }
        single<CashOutRepository> { CashOutRepositoryImpl(get(named("payments.database"))) }
        single<TopUpPriceRepository> { TopUpPriceRepositoryImpl(get(named("payments.database"))) }
        single<TopUpRepository> { TopUpRepositoryImpl(get(named("payments.database"))) }
        single<PaymentAlerts> { LoggedPaymentAlerts() }
        single<PaymentMetrics> { TelemetryPaymentMetrics(get(), clock) }
        single<UsdcContracts> {
            val koin = this
            SettingsUsdcContracts(setups = { koin.getOrNull<CustodySetups>() }, seeds = get())
        }

        // domain
        single { SettingsBook(get(), get(), clock) }
        single { PaymentGate(get(), get()) }
        single { RouteContracts(get()) }
        single { PartnerReads(get(), clock) }
        single { PartnerWordings.IN_FORCE }
        single { PartnerChoice(get(), get(), get(), get(), get(), get()) }
        single { PartnerCalls(get(), get(), get(), get(), clock) }
        single { GetSettings(get(), get(), get()) }
        single { UpdateSettings(get(), get(), get(), get(), clock) }
        single { ListPreviewAccess(get()) }
        single { SetPreviewAccess(get(), clock) }
        single { CheckPartner(get(), get(), get()) }
        single { WatchUnsentConfirms(get(), get(), clock) }
        single {
            val koin = this
            HandlePartnerOrderChange(get(), get(), bell = { koin.getOrNull<PartnerOrderBell>() })
        }
        single {
            val koin = this
            ReconcileCalls(
                calls = get(),
                partners = get(),
                alerts = get(),
                metrics = get(),
                clock = clock,
                outcomes = { koin.getOrNull<PartnerCallOutcomes>() },
            )
        }
        cashOut(clock)
        topUp(clock)
        partnerKyc(clock)

        // presentation
        single { PaymentsAdminService(get(), get(), get(), get(), get()) }
        single { PaymentEventsService(get(), get(), get()) }
        single<PaymentsAdmin> { PaymentsAdminImpl(get(), get(), clock) }
        single { ListStaffCashOuts(get()) }
        single { GetStaffCashOut(get(), get()) }
        single { CheckCashOutNow(get(), clock) }
        single { PaymentOrdersAdminService(get(), get(), get()) }
        single<PaymentOrdersAdmin> { PaymentOrdersAdminImpl(get()) }
        single<PaymentPartnerNotifications> { PaymentsPartnerNotifications(get()) }

        // the app's jobs
        single(named("payments.reconcile-calls")) {
            val events = get<PaymentEventsService>()
            ScheduledJob("payments.reconcile-calls", RECONCILE_INTERVAL) { events.reconcileCalls() }
        }
        single(named("payments.cash-outs")) {
            val events = get<CashOutEventsService>()
            ScheduledJob("payments.cash-outs", CASH_OUTS_INTERVAL) { events.sweep() }
        }
        single(named("payments.top-ups")) {
            val sweep = get<SweepTopUps>()
            ScheduledJob("payments.top-ups", CASH_OUTS_INTERVAL) { sweep() }
        }
        single(named("payments.compare-cash-outs")) {
            val events = get<CashOutEventsService>()
            ScheduledJob("payments.compare-cash-outs", COMPARE_INTERVAL) { events.compare() }
        }
        single(named("payments.purge-expired")) {
            val expiry = PaymentsExpiry(get(named("payments.database")))
            ScheduledJob("payments.purge-expired", PURGE_INTERVAL) { expiry.run() }
        }
    }

/**
 * People's own cash-outs (E3). What the ramp answers for ([CashOutPolicy]) and is told ([CashOutOrderListener]) is
 * looked up when it is needed, so payments starts, and refuses everybody, without a ramp.
 */
private fun Module.cashOut(clock: Clock) {
    single { CashOutViews(get()) }
    single { OrderAlerts(get(), clock) }
    single { LiveLimits(get(), get(), clock) }
    single {
        val koin = this
        CashOutGate(get(), get(), get(), get(), get(), policy = { koin.getOrNull<CashOutPolicy>() })
    }
    single {
        val koin = this
        CashOutFlow(
            orders = get(),
            transactor = get(),
            outbox = get(),
            bus = get(),
            views = get(),
            alerts = get(),
            said = get(),
            clock = clock,
            listener = { koin.getOrNull<CashOutOrderListener>() },
        )
    }
    single { CashOutDriver(get(), get(), get(), get(), get(), get(), get(), clock) }
    single { CashOutRows(get(), get(), get(), get()) }
    single { IsPartnerRoute(get()) }
    single { GetCashOutOffer(get(), get(), get(), get()) }
    single { GetConsent(get()) }
    single { RecordConsent(get(), get(), clock) }
    single { PriceCashOut(get(), get(), get(), get(), get(), clock) }
    single { FindCashOutQuoteOwner(get(), get()) }
    single { FindCashOutPayer(get()) }
    single {
        StartCashOut(
            gate = get(),
            rows = get(),
            partners = get(),
            wordings = get(),
            contracts = get(),
            reads = get(),
            emails = get(),
            wallets = get(),
            calls = get(),
            flow = get(),
            transactor = get(),
            views = get(),
            alerts = get(),
            clock = clock,
        )
    }
    single { GetCashOut(get(), get()) }
    single { ListCashOuts(get(), get()) }
    single { FindOpenCashOut(get()) }
    single { IsCashOut(get()) }
    single { CancelCashOut(get(), get(), get(), get()) }
    single { FindCashOutDeposit(get(), get(), get(), clock) }
    single { CashOutAnswers(get(), get(), get()) }
    single<PartnerCallOutcomes> { get<CashOutAnswers>() }
    single<PartnerOrderBell> { PartnerBells(get(), get(), get<CashOutAnswers>()) }
    single { HandleCashOutTransfer(get(), get(), get()) }
    single { CompareCashOuts(get(), get(), get(), get(), OrderAlerts(get(), clock), clock) }
    single { SweepCashOuts(get(), get(), get(), get(), get(), clock) }

    // presentation
    single { CashOutOfferService(get(), get(), get(), get(), get(), get()) }
    single { CashOutService(get(), get(), get(), get(), get(), get()) }
    single { CashOutEventsService(get(), get(), get(), get(), get(), get()) }
    single<PartnerCashOut> { PartnerCashOutImpl(get(), get()) }
    // Named, because the ramp binds its own beside it; the wallet asks every one there is.
    single<RampSaleDeposits>(named("payments.sale-deposits")) { CashOutDeposits(get()) }
    single<EventSubscription>(named("payments.wallet-events")) { WalletEventHandler(get()).subscription() }
}

/**
 * People's own top-ups (2027-01-01). [CashOutPolicy] answers for the same block list and identity check, and
 * [PartnerKyc] for the partner's own; while either isn't bound, topping up is closed to everybody.
 */
private fun Module.topUp(clock: Clock) {
    single { TopUpViews(get(), get(), clock) }
    single { TopUpChoice(get(), get(), get(), get(), get(), get()) }
    single { LiveTopUpLimits(get(), get(), clock) }
    single {
        val koin = this
        TopUpGate(
            gate = get(),
            partners = get(),
            wordings = get(),
            accounts = get(),
            phones = get(),
            alerts = get(),
            policy = { koin.getOrNull<CashOutPolicy>() },
            kyc = { koin.getOrNull<PartnerKyc>() },
        )
    }
    single {
        val koin = this
        TopUpFlow(
            orders = get(),
            transactor = get(),
            outbox = get(),
            bus = get(),
            views = get(),
            said = get(),
            clock = clock,
            listener = { koin.getOrNull<TopUpListener>() },
        )
    }
    single { TopUpDriver(get(), get(), get(), get(), get(), get(), clock) }
    single { TopUpRows(get(), get(), get(), get()) }
    single { IsTopUpOpen(get()) }
    single { GetTopUpOffer(get(), get(), get(), get()) }
    single { PriceTopUp(get(), get(), get(), get(), get(), get(), clock) }
    single { FindTopUpQuoteOwner(get(), get()) }
    single {
        StartTopUp(
            gate = get(),
            choice = get(),
            rows = get(),
            contracts = get(),
            reads = get(),
            emails = get(),
            wallets = get(),
            calls = get(),
            flow = get(),
            driver = get(),
            transactor = get(),
            views = get(),
            clock = clock,
        )
    }
    single { GetTopUp(get(), get()) }
    single { ListTopUps(get(), get()) }
    single { FindUnsettledTopUp(get(), get(), get(), clock) }
    single { TopUpAtPartner(get(), get(), get(), get(), clock) }
    single { PromptTopUp(get(), get(), get(), get(), get(), get(), get(), clock) }
    single { ConfirmTopUp(get(), get(), get(), get(), get(), clock) }
    single { CancelTopUp(get(), get(), get()) }
    single { GiveMpesaCode(get(), get(), get(), get()) }
    single { SweepTopUps(get(), get(), get(), get(), get(), get(), clock) }

    // presentation
    single { TopUpService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    single<PartnerTopUps> { PartnerTopUpsImpl(get()) }
    single { ListStaffTopUps(get()) }
    single { GetStaffTopUp(get(), get()) }
    single { CheckTopUpNow(get(), clock) }
    single { TopUpOrdersAdminService(get(), get(), get()) }
    single<TopUpOrdersAdmin> { TopUpOrdersAdminImpl(get()) }
}

/**
 * A partner's own identity check (2027-01-01). Whether we stand behind a person ([PartnerKycPolicy]) and who hears of
 * a move ([PartnerKycListener]) are the ramp's; without the first, nobody is named to a partner.
 */
private fun Module.partnerKyc(clock: Clock) {
    single<PartnerStandingRepository> { PartnerStandingRepositoryImpl(get(named("payments.database"))) }
    single { TopUpWordings.IN_FORCE }
    single {
        val koin = this
        PartnerKycGate(
            gate = get(),
            partners = get(),
            wordings = get(),
            consents = get(),
            accounts = get(),
            emails = get(),
            alerts = get(),
            clock = clock,
            policy = { koin.getOrNull<PartnerKycPolicy>() },
        )
    }
    single {
        val koin = this
        PartnerKycReads(get(), get(), clock, listener = { koin.getOrNull<PartnerKycListener>() })
    }
    single { CheckPartnerKyc(get()) }
    single { GetPartnerKyc(get()) }
    single { AgreeToPartnerKyc(get(), get(), get(), clock) }
    single { OpenPartnerKycPage(get(), get()) }
    single { ListPartnerStandings(get()) }
    single { ForgetPartnerStandings(get()) }
    single { PartnerKycService(get(), get(), get(), get(), get(), get()) }
    single { PartnerKycImpl(get()) }
    single<PartnerKyc> { get<PartnerKycImpl>() }
    single<PartnerKycScreen> { get<PartnerKycImpl>() }
    single<EventSubscription>(named("payments.identity-events")) { IdentityEventHandler(get()).subscription() }
}
