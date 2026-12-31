package com.circaso.payments.domain.support

import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.shared.Network
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException

/**
 * Payments' settings in force. Read from `payments.settings` at most once every [maxAge] per process, so the app and
 * the ops server agree within seconds of a change. A network with no row yet is seeded once, `OFF` with no partner;
 * after that the database wins. When the table can't be read, what was read last stays in force; with nothing read
 * yet, payments are `OFF`.
 */
class SettingsBook(
    private val repository: SettingsRepository,
    private val alerts: PaymentAlerts,
    private val clock: Clock,
    private val maxAge: Duration = MAX_AGE,
) {
    private class Loaded(val settings: Map<Network, PaymentSettings>, val at: Instant)

    @Volatile
    private var loaded: Loaded? = null

    /** [network]'s settings now (at most [maxAge] old). */
    suspend fun of(network: Network): PaymentSettings =
        fresh()[network] ?: PaymentSettings.closed(network, clock.instant())

    /** Makes the next read go to the table (after a change made in this process). */
    fun invalidate() {
        loaded = loaded?.let { Loaded(it.settings, Instant.EPOCH) }
    }

    private suspend fun fresh(): Map<Network, PaymentSettings> {
        val current = loaded
        if (current != null && clock.instant().isBefore(current.at.plus(maxAge))) return current.settings
        return try {
            read().also { loaded = Loaded(it, clock.instant()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("settings", e::class.simpleName.orEmpty())
            current?.settings ?: emptyMap()
        }
    }

    private suspend fun read(): Map<Network, PaymentSettings> {
        val stored = repository.load()
        val missing = Network.entries.filter { it !in stored }
        if (missing.isEmpty()) return stored
        missing.forEach { repository.seed(PaymentSettings.closed(it, clock.instant())) }
        return repository.load()
    }

    companion object {
        val MAX_AGE: Duration = Duration.ofSeconds(10)
    }
}
