package com.circaso.infrastructure.impl.http

import com.circaso.infrastructure.api.CircuitOpenException
import com.circaso.infrastructure.impl.logging.kv
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

private val log = LoggerFactory.getLogger("com.circaso.infrastructure.impl.http.Circuit")

/**
 * After [threshold] failures in a row the circuit opens for [openFor] and calls fail at once, so a vendor outage
 * doesn't pile up waiting requests. When the time is up one probe call goes through: success closes the
 * circuit, failure opens it again. A failure is an exception, a timeout or a 5xx answer; a caller that goes away
 * before the answer says nothing about the vendor, and leaves the next call to be the probe.
 */
class CircuitBreaker(
    val vendor: String,
    private val threshold: Int,
    private val openFor: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var failures = 0
    private var openedAt: Instant? = null
    private var probing = false

    @get:Synchronized
    val isOpen: Boolean get() = openedAt != null

    /** Lets a call through or throws. True when the call is the probe, for [onAbandoned]. */
    @Synchronized
    fun beforeCall(): Boolean {
        val opened = openedAt ?: return false
        if (clock.instant().isBefore(opened.plus(openFor)) || probing) throw CircuitOpenException(vendor)
        probing = true
        return true
    }

    /** The call ended without an answer or a failure: a probe gives its turn back, or the circuit would never close. */
    @Synchronized
    fun onAbandoned(isProbe: Boolean) {
        if (isProbe) probing = false
    }

    @Synchronized
    fun onSuccess() {
        if (openedAt !=
            null
        ) {
            log.info("circuit closed", kv("kind", "http"), kv("vendor", vendor), kv("circuit", "closed"))
        }
        failures = 0
        openedAt = null
        probing = false
    }

    @Synchronized
    fun onFailure() {
        failures++
        if (probing || (openedAt == null && failures >= threshold)) {
            openedAt = clock.instant()
            probing = false
            log.error(
                "circuit opened",
                kv("kind", "http"),
                kv("vendor", vendor),
                kv("circuit", "open"),
                kv("failures", failures),
                kv("openForSeconds", openFor.seconds),
            )
        }
    }
}

class CircuitBreakerConfig {
    lateinit var breaker: CircuitBreaker
}

/**
 * Wraps each attempt, so when retries are installed around it every failed attempt counts. A WebSocket upgrade is left
 * out: a live socket is opened once per conversation, and its failures say little about the vendor's HTTP API.
 */
val CircuitBreakerPlugin =
    createClientPlugin("CircuitBreaker", ::CircuitBreakerConfig) {
        val breaker = pluginConfig.breaker
        on(Send) { request ->
            if (request.isWebSocketUpgrade()) return@on proceed(request)
            val isProbe = breaker.beforeCall()
            try {
                val call = proceed(request)
                if (call.response.status.value >= 500) breaker.onFailure() else breaker.onSuccess()
                call
            } catch (e: CancellationException) {
                if (isRequestTimeout(e)) breaker.onFailure() else breaker.onAbandoned(isProbe)
                throw e
            } catch (e: Exception) {
                breaker.onFailure()
                throw e
            }
        }
    }

/**
 * `HttpTimeout` gives a request up by cancelling it, so a vendor that never answers arrives here as a cancellation too.
 * It is that one only while the caller itself is still there: a caller can be cancelled because of another request's
 * timeout, which would then be the cause of both.
 */
private suspend fun isRequestTimeout(cancellation: CancellationException): Boolean =
    currentCoroutineContext().isActive &&
        generateSequence<Throwable>(cancellation) { it.cause }
            .take(CAUSE_DEPTH)
            .any { it is HttpRequestTimeoutException }

private const val CAUSE_DEPTH = 8
