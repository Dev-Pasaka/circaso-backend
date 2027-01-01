package com.circaso.ops

import com.circaso.assistant.api.AssistantReports
import com.circaso.calls.api.CallsAdmin
import com.circaso.identity.api.AccountAdmin
import com.circaso.identity.api.SupportAccounts
import com.circaso.infrastructure.api.Config
import com.circaso.infrastructure.api.Environment
import com.circaso.integrations.api.AiBilling
import com.circaso.integrations.api.EmailGateway
import com.circaso.integrations.api.EmailTemplateSeeds
import com.circaso.messaging.api.GroupReports
import com.circaso.ops.di.opsModule
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.ops.domain.repositories.AuditRepository
import com.circaso.ops.domain.repositories.EmailTemplateRepository
import com.circaso.ops.domain.repositories.StaffRepository
import com.circaso.ops.domain.support.StaffRoster
import com.circaso.payments.api.PaymentOrdersAdmin
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.payments.api.TopUpOrdersAdmin
import com.circaso.ramp.api.RampAdmin
import com.circaso.ramp.api.RampEngineAdmin
import com.circaso.ramp.api.RampRatesAdmin
import com.circaso.ramp.api.RampSecurityAdmin
import com.circaso.shared.StaffRole
import com.circaso.support.api.DiagnosticLogDesk
import com.circaso.support.api.SupportDesk
import com.circaso.users.api.ProfileAdmin
import com.circaso.wallet.api.FeeAdmin
import com.circaso.wallet.api.FeeWalletAdmin
import com.circaso.wallet.api.NetworkAdmin
import com.circaso.wallet.api.WalletReports
import com.circaso.web.OpsRouteContributor
import com.circaso.web.StaffPrincipal
import com.circaso.web.StaffPrincipalKey
import com.circaso.web.StaffSignIn
import com.circaso.web.installJson
import com.circaso.web.installRequestId
import com.circaso.web.installStatusPages
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import org.koin.core.Koin
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The whole ops module over fakes of every contract it reaches, the way `app` wires it, minus the database. */
class OpsHarness(
    env: Map<String, String> = mapOf("OPS_BOOTSTRAP_ADMINS" to BOOTSTRAP),
    val emailTemplates: MemoryEmailTemplates = MemoryEmailTemplates(),
    val emailSeeds: EnvSeeds = EnvSeeds(),
) {
    val accounts = FakeAccounts()
    val profiles = FakeProfiles()
    val groups = FakeGroups()
    val wallets = FakeWallets()
    val desk = FakeDesk()
    val supportAccounts = FakeSupportAccounts()
    val staff = MemoryStaff()
    val audit = MemoryAudit()
    val approvals = MemoryApprovals(staff)
    val mail = FakeMail()

    /** The tries to tell people of a request that failed: `admins` or `owner`, and why. */
    val untold = CopyOnWriteArrayList<Pair<String, String>>()

    /** The requests the people on call were told of. */
    val waiting = CopyOnWriteArrayList<UUID>()
    val fees = FakeFeeAdmin()
    val usage = FakeAssistantReports()
    val billing = FakeAiBilling()
    val calls = FakeCallsAdmin()
    val logs = FakeLogDesk()
    val networks = FakeNetworks()
    val feeWallets = FakeFeeWallets()
    val ramp = FakeRampAdmin()
    val rampEngine = FakeRampEngineAdmin(ramp.merchants)
    val rampRates = FakeRampRatesAdmin()
    val rampSecurity = FakeRampSecurityAdmin()
    val payments = FakePaymentsAdmin()
    val paymentOrders = FakePaymentOrdersAdmin()
    val topUpOrders = FakeTopUpOrdersAdmin()

    val koin: Koin =
        koinApplication {
            allowOverride(true)
            modules(
                opsModule(MapConfig(env)),
                module {
                    single<AccountAdmin> { accounts }
                    single<ProfileAdmin> { profiles }
                    single<GroupReports> { groups }
                    single<WalletReports> { wallets }
                    single<NetworkAdmin> { networks }
                    single<FeeWalletAdmin> { feeWallets }
                    single<RampAdmin> { ramp }
                    single<RampEngineAdmin> { rampEngine }
                    single<RampRatesAdmin> { rampRates }
                    single<RampSecurityAdmin> { rampSecurity }
                    single<PaymentsAdmin> { payments }
                    single<PaymentOrdersAdmin> { paymentOrders }
                    single<TopUpOrdersAdmin> { topUpOrders }
                    single<EmailTemplateRepository> { emailTemplates }
                    single<EmailTemplateSeeds> { emailSeeds }
                    single<SupportDesk> { desk }
                    single<SupportAccounts> { supportAccounts }
                    single<StaffRepository> { staff }
                    single<AuditRepository> { audit }
                    single<ApprovalRepository> { approvals }
                    single<EmailGateway> { mail }
                    single<ApprovalAlerts> {
                        object : ApprovalAlerts {
                            override fun waitsForItsRequester(approval: Approval) {
                                waiting += approval.id
                            }

                            override fun notApplied(approval: Approval, error: String) = Unit

                            override fun adminsNotTold(approval: Approval, error: String) {
                                untold += "admins" to error
                            }

                            override fun ownerNotTold(approval: Approval, error: String) {
                                untold += "owner" to error
                            }
                        }
                    }
                    single<FeeAdmin> { fees }
                    single<AssistantReports> { usage }
                    single<AiBilling> { billing }
                    single<CallsAdmin> { calls }
                    single<DiagnosticLogDesk> { logs }
                },
            )
        }.koin

    /** The same staff id per role, so a test can tell who acted. */
    val ids = StaffRole.entries.associateWith { UUID.randomUUID() }

    /**
     * The staff routes behind a stand-in for the ops gateway: `X-Test-Role` says who is signed in, or `X-Test-Staff`
     * the email of one of several with the same role, found as the gateway finds them.
     */
    fun install(application: Application) {
        application.installRequestId()
        application.installJson()
        application.installStatusPages()
        application.intercept(ApplicationCallPipeline.Plugins) {
            call.request.headers[STAFF_HEADER]?.let { email ->
                val member = koin.get<StaffRoster>().byEmail(email) ?: error("no such staff: $email")
                val principal = StaffPrincipal(member.id, member.email, member.role, StaffSignIn.ACCESS)
                call.attributes.put(StaffPrincipalKey, principal)
            }
            val role = call.request.headers[ROLE_HEADER]?.let(StaffRole::valueOf) ?: return@intercept
            call.attributes.put(
                StaffPrincipalKey,
                StaffPrincipal(ids.getValue(role), "${role.name.lowercase()}@circaso.com", role, StaffSignIn.ACCESS),
            )
        }
        val routes = koin.get<OpsRouteContributor>(named("ops.routes"))
        application.routing { route("/v1") { routes.install(this) } }
    }

    companion object {
        const val ROLE_HEADER = "X-Test-Role"
        const val STAFF_HEADER = "X-Test-Staff"
        const val BOOTSTRAP = "founder@circaso.com"

        /** Another process over the same table and the same environment. */
        fun withEmailTemplates(rows: MemoryEmailTemplates, seeds: EnvSeeds) =
            OpsHarness(emailTemplates = rows, emailSeeds = seeds)
    }
}

/** Settings from a map, as the environment-backed config reads them. */
class MapConfig(private val values: Map<String, String>, private val prefix: String = "") : Config {
    override val environment: Environment = Environment.LOCAL

    override fun string(key: String): String? = values[(prefix + key).uppercase().replace('.', '_').replace('-', '_')]

    override fun section(prefix: String): Config = MapConfig(values, "${this.prefix}$prefix.")
}
