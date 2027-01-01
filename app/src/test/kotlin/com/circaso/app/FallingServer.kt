package com.circaso.app

import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.api.PartnerKyc
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.shared.Network
import io.ktor.server.application.Application
import org.koin.dsl.module
import org.koin.ktor.plugin.KoinApplicationStarted
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The local partner on a server that falls over at the worst moment: each request named in [fallsAfter] reaches the
 * partner, and then nothing after it runs here, so the app gets a 500. Everybody passes the partner's identity check.
 */
internal class FallingServer {
    val posts = CopyOnWriteArrayList<String>()
    val fallsAfter = CopyOnWriteArrayList<String>()

    /** Before `circasoServe`, as [RecordedFonbnk.install]. */
    fun install(application: Application) {
        application.monitor.subscribe(KoinApplicationStarted) { started ->
            val real = started.koin.get<PaymentPartners>()
            val instead =
                module {
                    single<PaymentPartners> { Partners(real) }
                    single<PartnerKyc> { Passed }
                }
            started.koin.loadModules(listOf(instead), allowOverride = true)
        }
    }

    private suspend fun <T> post(what: String, send: suspend () -> T): T {
        posts += what
        val reply = send()
        // No exception: nothing in the app catches it, as nothing would if the process stopped here.
        if (fallsAfter.remove(what)) throw NoClassDefFoundError("the server falls over after $what")
        return reply
    }

    private inner class Partners(private val real: PaymentPartners) : PaymentPartners by real {
        override fun named(name: String): PaymentPartner? = real.named(name)?.let { Partner(it) }
    }

    private inner class Partner(private val real: PaymentPartner) : PaymentPartner by real {
        override val topUps: TopUpPartner? get() = real.topUps?.let { TopUps(it) }
    }

    private inner class TopUps(private val real: TopUpPartner) : TopUpPartner by real {
        override suspend fun create(network: Network, order: NewTopUpOrder): PartnerReply<TopUpOrder> =
            post("create") { real.create(network, order) }

        override suspend fun prompt(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
            post("prompt") { real.prompt(network, partnerOrderId) }

        override suspend fun confirm(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
            post("confirm") { real.confirm(network, partnerOrderId) }

        override suspend fun cancel(network: Network, partnerOrderId: String): PartnerReply<TopUpOrder> =
            post("cancel") { real.cancel(network, partnerOrderId) }
    }

    private object Passed : PartnerKyc {
        override suspend fun check(ask: PartnerKycAsk) = PartnerKycDecision(PartnerKycAnswer.PASSED)
    }
}
