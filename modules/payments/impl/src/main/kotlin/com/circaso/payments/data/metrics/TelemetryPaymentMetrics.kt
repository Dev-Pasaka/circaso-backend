package com.circaso.payments.data.metrics

import com.circaso.observability.api.Metrics
import com.circaso.observability.api.Telemetry
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.ports.PaymentMetrics
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Payments' numbers through [Telemetry]. One node at a time counts the unsettled calls, so a node that hasn't
 * counted for [COUNT_LASTS] reports none: its old number would hide that they were settled since.
 */
class TelemetryPaymentMetrics(private val telemetry: Telemetry, private val clock: Clock) : PaymentMetrics {
    private class Count(val calls: Int, val at: Instant)

    private val unsettled = ConcurrentHashMap<String, AtomicReference<Count>>()

    override fun call(
        partner: String,
        kind: CallKind,
        outcome: CallOutcome,
    ) {
        val labels = mapOf("partner" to partner, "kind" to kind.name, "outcome" to outcome.name)
        telemetry.count(Metrics.PAYMENTS_CALLS, labels)
    }

    override fun unsettled(perPartner: Map<String, Int>) {
        val now = clock.instant()
        (unsettled.keys + perPartner.keys).forEach { partner ->
            gauge(partner).set(Count(perPartner[partner] ?: 0, now))
        }
    }

    private fun gauge(partner: String): AtomicReference<Count> =
        unsettled.computeIfAbsent(partner) {
            AtomicReference(Count(0, Instant.EPOCH)).also { held ->
                telemetry.gauge(Metrics.PAYMENTS_UNSETTLED_CALLS, mapOf("partner" to partner)) { current(held.get()) }
            }
        }

    private fun current(count: Count): Double =
        if (clock.instant().isAfter(count.at.plus(COUNT_LASTS))) 0.0 else count.calls.toDouble()

    private companion object {
        val COUNT_LASTS: Duration = Duration.ofMinutes(5)
    }
}
