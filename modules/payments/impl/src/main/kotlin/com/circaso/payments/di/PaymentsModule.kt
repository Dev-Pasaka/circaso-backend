package com.circaso.payments.di

import com.circaso.infrastructure.api.DatabaseModuleSpec
import com.circaso.infrastructure.api.Databases
import com.circaso.infrastructure.api.ScheduledJob
import com.circaso.integrations.api.CustodySetups
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartnerNotifications
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.payments.data.metrics.TelemetryPaymentMetrics
import com.circaso.payments.data.repositories.DatabaseTransactor
import com.circaso.payments.data.repositories.PartnerCallRepositoryImpl
import com.circaso.payments.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.payments.data.repositories.SettingsRepositoryImpl
import com.circaso.payments.data.support.LoggedPaymentAlerts
import com.circaso.payments.data.support.SettingsUsdcContracts
import com.circaso.payments.data.tables.PartnerCallsTable
import com.circaso.payments.data.tables.PreviewAccessTable
import com.circaso.payments.data.tables.SettingsTable
import com.circaso.payments.domain.ports.PartnerCallOutcomes
import com.circaso.payments.domain.ports.PartnerOrderBell
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.PaymentMetrics
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.payments.domain.repositories.PreviewAccessRepository
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.PartnerChoice
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.PaymentGate
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.usecases.CheckPartner
import com.circaso.payments.domain.usecases.GetSettings
import com.circaso.payments.domain.usecases.HandlePartnerOrderChange
import com.circaso.payments.domain.usecases.ListPreviewAccess
import com.circaso.payments.domain.usecases.ReconcileCalls
import com.circaso.payments.domain.usecases.SetPreviewAccess
import com.circaso.payments.domain.usecases.UpdateSettings
import com.circaso.payments.domain.usecases.WatchUnsentConfirms
import com.circaso.payments.presentation.api.PaymentsAdminImpl
import com.circaso.payments.presentation.api.PaymentsPartnerNotifications
import com.circaso.payments.presentation.services.PaymentEventsService
import com.circaso.payments.presentation.services.PaymentsAdminService
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module
import java.time.Clock
import java.time.Duration

/** Schema `payments`: its tables and its Flyway scripts. No outbox until E3 publishes something. */
internal val paymentsDatabaseSpec =
    DatabaseModuleSpec(
        schema = "payments",
        tables = listOf(SettingsTable, PreviewAccessTable, PartnerCallsTable),
        migrationsLocation = "classpath:db/payments",
    )

private val RECONCILE_INTERVAL: Duration = Duration.ofSeconds(30)

/**
 * Payments' Koin bindings (decision 2026-12-31). It reads nothing from the environment: what staff can change is in
 * `payments.settings`, and a partner's keys belong to its adapter in integrations. The app runs the doorbell and the
 * job; the ops process serves staff through [PaymentsAdmin].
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
        single { PartnerChoice(get(), partners(), get(), get(), get()) }
        single { PartnerCalls(get(), get(), get(), get(), clock) }
        single { GetSettings(get(), get(), partners()) }
        single { UpdateSettings(get(), get(), partners(), clock) }
        single { ListPreviewAccess(get()) }
        single { SetPreviewAccess(get(), clock) }
        single { CheckPartner(partners(), get(), get()) }
        single { WatchUnsentConfirms(get(), get(), clock) }
        single {
            val koin = this
            HandlePartnerOrderChange(get(), get(), bell = { koin.getOrNull<PartnerOrderBell>() })
        }
        single {
            val koin = this
            ReconcileCalls(
                calls = get(),
                partners = partners(),
                alerts = get(),
                metrics = get(),
                clock = clock,
                outcomes = { koin.getOrNull<PartnerCallOutcomes>() },
            )
        }

        // presentation
        single { PaymentsAdminService(get(), get(), get(), get(), get()) }
        single { PaymentEventsService(get(), get(), get()) }
        single<PaymentsAdmin> { PaymentsAdminImpl(get(), clock) }
        single<PaymentPartnerNotifications> { PaymentsPartnerNotifications(get()) }

        // the app's job
        single(named("payments.reconcile-calls")) {
            val events = get<PaymentEventsService>()
            ScheduledJob("payments.reconcile-calls", RECONCILE_INTERVAL) { events.reconcileCalls() }
        }
    }

/** Integrations' partners; none while integrations binds none. */
private fun Scope.partners(): PaymentPartners = getOrNull<PaymentPartners>() ?: NoPartners

/** Stands in until integrations binds its own `PaymentPartners`: nothing is offered, so nothing can be opened. */
private object NoPartners : PaymentPartners {
    override val names: List<String> = emptyList()

    override fun named(name: String): PaymentPartner? = null
}
