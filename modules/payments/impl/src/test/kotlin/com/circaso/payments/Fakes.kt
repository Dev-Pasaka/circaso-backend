package com.circaso.payments

import com.circaso.integrations.api.PartnerOrder
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PayoutWay
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PartnerCallOutcomes
import com.circaso.payments.domain.ports.PartnerOrderBell
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.PaymentMetrics
import com.circaso.payments.domain.ports.TopUpAlert
import com.circaso.payments.domain.repositories.PreviewAccessRepository
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class MovableClock(
    @Volatile var now: Instant = Instant.parse("2026-12-31T09:00:00Z"),
) : Clock() {
    fun pass(time: Duration) {
        now = now.plus(time)
    }

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
}

class MemorySettings : SettingsRepository {
    val rows = ConcurrentHashMap<Network, PaymentSettings>()
    var loads = 0

    @Volatile
    var isBroken = false

    /** The database goes away as soon as a change is saved. */
    var breaksAfterUpdate = false

    override suspend fun load(): Map<Network, PaymentSettings> {
        loads++
        check(!isBroken) { "the table can't be read" }
        return rows.toMap()
    }

    override suspend fun seed(settings: PaymentSettings) {
        rows.putIfAbsent(settings.network, settings)
    }

    override suspend fun update(
        settings: PaymentSettings,
        ordersAllowed: Int?,
        by: String,
        at: Instant,
        onRamp: OnRampChange,
    ): PaymentSettings? {
        val current = rows[settings.network]?.takeIf { it.version == settings.version } ?: return null
        val after =
            settings.copy(
                ordersAllowed = ordersAllowed ?: current.ordersAllowed,
                onRampState = onRamp.state ?: current.onRampState,
                onRampPartners = onRamp.partners ?: current.onRampPartners,
                onRampOrdersAllowed = onRamp.ordersAllowed ?: current.onRampOrdersAllowed,
                updatedBy = by,
                updatedAt = at,
                version = current.version + 1,
            )
        rows[settings.network] = after
        isBroken = breaksAfterUpdate
        return after
    }

    override suspend fun takeOnRampAllowance(network: Network): Boolean {
        val current = rows[network]?.takeIf { it.onRampOrdersAllowed > 0 } ?: return false
        rows[network] = current.copy(onRampOrdersAllowed = current.onRampOrdersAllowed - 1)
        return true
    }

    override suspend fun takeAllowance(network: Network): Boolean {
        val current = rows[network]?.takeIf { it.ordersAllowed > 0 } ?: return false
        rows[network] = current.copy(ordersAllowed = current.ordersAllowed - 1)
        return true
    }
}

class MemoryPreview : PreviewAccessRepository {
    private val rows = ConcurrentHashMap<Pair<UserId, Network>, PreviewAccess>()

    override suspend fun has(userId: UserId, network: Network): Boolean = rows.containsKey(userId to network)

    override suspend fun grant(access: PreviewAccess): Boolean =
        rows.putIfAbsent(access.userId to access.network, access) == null

    override suspend fun revoke(userId: UserId, network: Network): Boolean = rows.remove(userId to network) != null

    override suspend fun list(network: Network, limit: Int): List<PreviewAccess> =
        rows.values
            .filter { it.network == network }
            .sortedByDescending { it.at }
            .take(limit)
}

/** Every alert as one line: what it was, and what it named. */
class RecordingAlerts : PaymentAlerts {
    val lines = CopyOnWriteArrayList<String>()

    override fun credentialsRefused(partner: String, network: Network) = say("credentials $partner $network")

    override fun accessDenied(partner: String, network: Network) = say("denied $partner $network")

    override fun contractMismatch(
        partner: String,
        network: Network,
        blockchain: String,
        match: String,
    ) = say("contract $partner $blockchain $match")

    override fun ambiguousRoute(
        partner: String,
        network: Network,
        way: PayoutWay,
    ) = say("ambiguous $partner ${way.blockchain} ${way.operator}")

    override fun verificationUnknown(
        partner: String,
        network: Network,
        userId: UserId,
        problem: String,
    ) = say("verification $partner $network $problem")

    override fun unsentConfirm(call: PartnerCall) = say("unsent ${call.key.orderId}")

    override fun outcomeLost(call: PartnerCall, reason: String) = say("outcome-lost ${call.callId} $reason")

    override fun foreignOrder(call: PartnerCall) = say("foreign-order ${call.callId}")

    override fun unsettled(call: PartnerCall) = say("unsettled ${call.callId}")

    override fun needsStaff(call: PartnerCall) = say("needs-staff ${call.callId}")

    override fun unrecognisedStatus(call: PartnerCall) = say("unrecognised ${call.callId}")

    override fun order(
        what: OrderAlert,
        order: CashOut,
        detail: String?,
    ) = say(listOfNotNull(what.name, detail).joinToString(" "))

    override fun routeClosedToUs(partner: String, network: Network) = say("route-closed $partner $network")

    override fun oneTimeCodeAsked(partner: String, network: Network) = say("one-time-code $partner $network")

    override fun topUp(
        what: TopUpAlert,
        order: TopUp,
        detail: String?,
    ) = say(listOfNotNull("top-up", what.name, detail).joinToString(" "))

    override fun stuck(what: String, reason: String) = say("stuck $what: $reason")

    override fun unknownOrder(
        partner: String,
        network: Network,
        partnerOrderId: String,
    ) = say("unknown-order $partner $partnerOrderId")

    private fun say(line: String) {
        lines += line
    }
}

class RecordingMetrics : PaymentMetrics {
    val calls = CopyOnWriteArrayList<Triple<String, CallKind, CallOutcome>>()

    @Volatile
    var waiting: Map<String, Int> = emptyMap()

    override fun call(
        partner: String,
        kind: CallKind,
        outcome: CallOutcome,
    ) {
        calls += Triple(partner, kind, outcome)
    }

    override fun unsettled(perPartner: Map<String, Int>) {
        waiting = perPartner
    }
}

/** Stands in for E3's orders. */
class RecordingOutcomes : PartnerCallOutcomes {
    val told = CopyOnWriteArrayList<Pair<PartnerCall, PartnerOrder?>>()

    @Volatile
    var answer: Resource<Unit> = Resource.success(Unit)

    override suspend fun settled(call: PartnerCall, order: PartnerOrder?): Resource<Unit> {
        told += call to order
        return answer
    }
}

class RecordingBell : PartnerOrderBell {
    val rings = CopyOnWriteArrayList<String>()

    @Volatile
    var answer: Resource<Unit> = Resource.success(Unit)

    override suspend fun rang(
        partner: String,
        network: Network,
        partnerOrderId: String,
        reference: String?,
    ): Resource<Unit> {
        rings += "$partner $partnerOrderId"
        return answer
    }
}
