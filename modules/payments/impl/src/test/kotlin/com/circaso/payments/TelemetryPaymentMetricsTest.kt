package com.circaso.payments

import com.circaso.observability.api.NoopTelemetry
import com.circaso.observability.api.Telemetry
import com.circaso.payments.data.metrics.TelemetryPaymentMetrics
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

/** The count of open calls: each partner's own, and none from a node that stopped counting. */
class TelemetryPaymentMetricsTest {
    private val gauges = mutableMapOf<String, () -> Double>()
    private val telemetry =
        object : Telemetry by NoopTelemetry {
            override fun gauge(
                metric: String,
                labels: Map<String, String>,
                supplier: () -> Double,
            ) {
                check(gauges.put(labels.getValue("partner"), supplier) == null) { "registered twice" }
            }
        }
    private val clock = MovableClock()
    private val metrics = TelemetryPaymentMetrics(telemetry, clock)

    @Test
    fun `a partner with none left drops to zero, and an old count isn't reported`() {
        metrics.unsettled(mapOf("a" to 2, "b" to 1))
        metrics.unsettled(mapOf("b" to 3))
        assertEquals(listOf(0.0, 3.0), listOf("a", "b").map { gauges.getValue(it)() })
        clock.pass(Duration.ofMinutes(6))
        assertEquals(0.0, gauges.getValue("b")())
    }
}
