package com.circaso.payments

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycListener
import com.circaso.payments.api.PartnerKycPolicy
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.data.repositories.ConsentRepositoryImpl
import com.circaso.payments.data.repositories.PartnerStandingRepositoryImpl
import com.circaso.payments.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.payments.data.repositories.SettingsRepositoryImpl
import com.circaso.payments.di.paymentsDatabaseSpec
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.support.PartnerKycGate
import com.circaso.payments.domain.support.PartnerKycReads
import com.circaso.payments.domain.support.PartnerWording
import com.circaso.payments.domain.support.PaymentGate
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.support.TopUpWording
import com.circaso.payments.domain.support.TopUpWordings
import com.circaso.payments.domain.usecases.AgreeToPartnerKyc
import com.circaso.payments.domain.usecases.CheckPartnerKyc
import com.circaso.payments.domain.usecases.ForgetPartnerStandings
import com.circaso.payments.domain.usecases.GetPartnerKyc
import com.circaso.payments.domain.usecases.ListPartnerStandings
import com.circaso.payments.domain.usecases.OpenPartnerKycPage
import com.circaso.payments.presentation.services.PartnerKycService
import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertNotNull

/** One person on a partner's verification screen, on PostgreSQL. `draft` is a partner whose wording isn't approved. */
class PartnerKycHarness {
    private val database: Database = TestPostgres.database(paymentsDatabaseSpec)
    val clock = MovableClock()
    val alerts = RecordingAlerts()
    val partner = FakePaymentPartner()
    val person = UserId.new()
    val accounts = MemoryAccounts()
    val emails = MemoryEmails()
    val policy = MemoryKycPolicy()
    val told = CopyOnWriteArrayList<PartnerKycState>()

    /** Null: a process without a ramp. */
    var boundPolicy: PartnerKycPolicy? = policy

    val consents = ConsentRepositoryImpl(database)
    val rows = PartnerStandingRepositoryImpl(database)
    private val settings = SettingsRepositoryImpl(database)
    private val preview = PreviewAccessRepositoryImpl(database)
    private val gate =
        PartnerKycGate(
            PaymentGate(SettingsBook(settings, alerts, clock), preview),
            FakePartners("acme" to partner, "draft" to partner, "silent" to partner),
            TopUpWordings(mapOf("acme" to wording("acme", true), "draft" to wording("draft", false))),
            consents,
            accounts,
            emails,
            alerts,
            clock,
            policy = { boundPolicy },
        )
    private val reads =
        PartnerKycReads(gate, rows, clock, listener = { PartnerKycListener { _, _, state -> told += state } })
    val service =
        PartnerKycService(
            CheckPartnerKyc(gate),
            GetPartnerKyc(reads),
            AgreeToPartnerKyc(gate, reads, consents, clock),
            OpenPartnerKycPage(gate, reads),
            ListPartnerStandings(rows),
            ForgetPartnerStandings(rows),
        )

    private fun wording(name: String, isApproved: Boolean) =
        TopUpWording(PartnerWording(name, "$name-v1", "Share?", "Your details.", emptyList()), isApproved)

    suspend fun reset() {
        TestPostgres.truncate("payments")
        settings.seed(PaymentSettings.closed(NETWORK, clock.now))
    }

    suspend fun open(state: OnRampState = OnRampState.ON, vararg names: String = arrayOf("acme")) {
        val row = settings.load().getValue(NETWORK)
        assertNotNull(settings.update(row, null, "staff", clock.now, OnRampChange(state, names.toList())))
        later(Duration.ofSeconds(10))
    }

    suspend fun putOnPreviewList() = preview.grant(PreviewAccess(person, NETWORK, "staff", clock.now))

    fun later(time: Duration = Duration.ofSeconds(6)) = clock.pass(time)

    suspend fun view() = service.view(person, NETWORK)

    suspend fun agree(version: String = "acme-v1") = service.agree(person, NETWORK, version)

    suspend fun page() = service.page(person, NETWORK)

    suspend fun check(partner: String = "acme") =
        service.check(PartnerKycAsk(person, NETWORK, partner, BigDecimal("100.5"), BigDecimal("98.25")))

    companion object {
        val NETWORK = Network.TESTNET
    }
}

/** Our own side of a person: what the rows know, and what the provider confirms. */
class MemoryKycPolicy : PartnerKycPolicy {
    @Volatile
    var known = PartnerKycStanding.CLEAR

    @Volatile
    var confirmed = PartnerKycStanding.CLEAR

    override suspend fun known(userId: UserId, network: Network): PartnerKycStanding = known

    /** What happens while the identity provider is being asked. */
    var meanwhile: suspend () -> Unit = {}

    override suspend fun confirmed(userId: UserId, network: Network): PartnerKycStanding =
        confirmed.also { meanwhile() }
}
