package com.circaso.ops

import com.circaso.payments.api.OpsOfferedPartner
import com.circaso.payments.api.OpsPartnerCheck
import com.circaso.payments.api.OpsPartnerKyc
import com.circaso.payments.api.OpsPartnerLimits
import com.circaso.payments.api.OpsPartnerRoute
import com.circaso.payments.api.OpsPaymentPreviewAccess
import com.circaso.payments.api.OpsPaymentSettings
import com.circaso.payments.api.OpsPaymentSettingsChange
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.api.OpsTopUpCheck
import com.circaso.payments.api.OpsTopUpRoute
import com.circaso.payments.api.PaymentsAdmin
import com.circaso.payments.api.TopUpLimitsView
import com.circaso.shared.Asset
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorDetails
import com.circaso.shared.ErrorKind
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

private data class PaymentsRefusal(
    override val code: String,
    override val kind: ErrorKind,
    override val details: ErrorDetails? = null,
) : DomainError {
    override val message: String = code
}

/**
 * Payments' staff contract in memory, so a test sees the ops routes' own work: who may, the shapes, the reason and the
 * audit line. The module's own rules are its own tests'. It offers one made-up partner.
 */
class FakePaymentsAdmin : PaymentsAdmin {
    private val rows = ConcurrentHashMap<Network, OpsPaymentSettings>()
    val people = CopyOnWriteArrayList<OpsPaymentPreviewAccess>()
    val updates = CopyOnWriteArrayList<OpsPaymentSettingsUpdate>()
    val checks = CopyOnWriteArrayList<Pair<String, Network>>()

    private fun row(network: Network) =
        rows.getOrPut(network) {
            OpsPaymentSettings(network, "OFF", emptyList(), 0, 0, null, AT, listOf(OpsOfferedPartner(PARTNER, true)))
        }

    override suspend fun settings(network: Network): Resource<OpsPaymentSettings> = Resource.success(row(network))

    override suspend fun updateSettings(
        update: OpsPaymentSettingsUpdate,
        by: UUID,
    ): Resource<OpsPaymentSettingsChange> {
        val before = row(update.network)
        if (update.offRampPartners.any { it != PARTNER }) {
            return Resource.Error(PaymentsRefusal("payments.settings_invalid", ErrorKind.INVALID))
        }
        if (update.version != before.version) {
            return Resource.Error(PaymentsRefusal("payments.settings_changed", ErrorKind.CONFLICT))
        }
        val after =
            before.copy(
                offRampState = update.offRampState,
                offRampPartners = update.offRampPartners,
                ordersAllowed = update.ordersAllowed ?: before.ordersAllowed,
                onRampState = update.onRampState ?: before.onRampState,
                onRampPartners = update.onRampPartners ?: before.onRampPartners,
                onRampOrdersAllowed = update.onRampOrdersAllowed ?: before.onRampOrdersAllowed,
                version = before.version + 1,
                updatedBy = by.toString(),
            )
        rows[update.network] = after
        updates += update
        return Resource.success(OpsPaymentSettingsChange(before, after))
    }

    override suspend fun previewAccess(network: Network): Resource<List<OpsPaymentPreviewAccess>> =
        Resource.success(people.filter { it.network == network })

    override suspend fun setPreviewAccess(
        userId: UserId,
        network: Network,
        enabled: Boolean,
        by: UUID,
    ): Resource<Boolean> {
        val removed = people.removeIf { it.userId == userId && it.network == network }
        if (enabled) people += OpsPaymentPreviewAccess(userId, network, by.toString(), AT)
        return Resource.success(removed != enabled)
    }

    val standings = CopyOnWriteArrayList<Triple<UserId, Network, OpsPartnerKyc>>()

    override suspend fun partnerKyc(userId: UserId, network: Network): Resource<List<OpsPartnerKyc>> =
        Resource.success(standings.filter { it.first == userId && it.second == network }.map { it.third })

    override suspend fun checkPartner(name: String, network: Network): Resource<OpsPartnerCheck> {
        if (name != PARTNER) return Resource.Error(PaymentsRefusal("payments.partner_unknown", ErrorKind.NOT_FOUND))
        checks += name to network
        val limits =
            OpsPartnerLimits(
                Money(1_000_000.toBigInteger(), Asset.USDC),
                Money(500_000_000.toBigInteger(), Asset.USDC),
                FiatAmount(10_000, "KES"),
                FiatAmount(6_000_000, "KES"),
                FiatAmount(100, "KES"),
            )
        val route =
            OpsPartnerRoute(
                blockchain = "BASE",
                asset = "USDC",
                kind = "MOBILE_MONEY",
                countryIso = "KE",
                currency = "KES",
                operator = "SAFARICOM",
                carrier = "mpesa",
                tokenAddress = "0xabc",
                contract = "DIFFERS",
                closed = "CONTRACT_DIFFERS",
                limits = limits,
                problem = null,
            )
        val unknown =
            route.copy(operator = null, carrier = "new-code", contract = "MATCHES", closed = "OPERATOR_UNKNOWN")
        val topUp =
            OpsTopUpRoute(
                route.copy(contract = "MATCHES", closed = null, limits = null),
                TopUpLimitsView(limits.receiveMin, limits.receiveMax, limits.receiveStep, limits.payMin, limits.payMax),
            )
        val topUps = OpsTopUpCheck(null, "POSSIBLE", listOf(topUp))
        return Resource.success(OpsPartnerCheck(name, network, true, null, listOf(route, unknown), topUps))
    }

    companion object {
        const val PARTNER = "acme"
        val AT: Instant = Instant.parse("2026-12-31T09:00:00Z")
    }
}
