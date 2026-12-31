package com.circaso.infrastructure.impl.http

import com.circaso.infrastructure.api.CircuitOpenException
import com.circaso.infrastructure.impl.logging.kv
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 *
 * Each call holds the [Pass] it was let through with until it settles it, once, however it ends. Only the probe's own
 * pass ends the probe by failing: a slow call from before the circuit opened can't, so a second probe never starts.
 */
class CircuitBreaker(
    val vendor: String,
    private val threshold: Int,
    private val openFor: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var failures = 0
    private var openedAt: Instant? = null
    private var probe: Pass? = null

    /** One call let through; compared by identity. */
    class Pass internal constructor()

    @get:Synchronized
    val isOpen: Boolean get() = openedAt != null

    /** Lets a call through or throws. */
    @Synchronized
    fun beforeCall(): Pass {
        val opened = openedAt ?: return Pass()
        if (clock.instant().isBefore(opened.plus(openFor)) || probe != null) throw CircuitOpenException(vendor)
        return Pass().also { probe = it }
    }

    /** The call ended without an answer or a failure: a probe gives its turn back, or the circuit would never close. */
    @Synchronized
    fun onAbandoned(pass: Pass) {
        if (pass === probe) probe = null
    }

    /** Any answer closes the circuit, a slow one from before it opened too: the vendor is there. */
    @Synchronized
    fun onSuccess() {
        if (openedAt !=
            null
        ) {
            log.info("circuit closed", kv("kind", "http"), kv("vendor", vendor), kv("circuit", "closed"))
        }
        failures = 0
        openedAt = null
        probe = null
    }

    @Synchronized
    fun onFailure(pass: Pass) {
        failures++
        if (pass === probe || (openedAt == null && failures >= threshold)) {
            openedAt = clock.instant()
            probe = null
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
 *
 * An attempt whose request has already ended is neither sent nor counted. `HttpTimeout` is around the retries and
 * limits them all together, so its time can run out while the next attempt waits its turn.
 */
val CircuitBreakerPlugin =
    createClientPlugin("CircuitBreaker", ::CircuitBreakerConfig) {
        val breaker = pluginConfig.breaker
        on(Send) { request ->
            if (request.isWebSocketUpgrade()) return@on proceed(request)
            request.executionContext.ensureActive()
            val pass = breaker.beforeCall()
            try {
                val call = proceed(request)
                if (call.response.status.value >= 500) breaker.onFailure(pass) else breaker.onSuccess()
                call
            } catch (e: Exception) {
                val cancellation = e as? CancellationException ?: request.cancellation()
                val isFailure = cancellation == null || isRequestTimeout(cancellation)
                if (isFailure) breaker.onFailure(pass) else breaker.onAbandoned(pass)
                throw cancellation ?: e
            } catch (e: Throwable) {
                breaker.onAbandoned(pass) // an Error is ours, and says nothing about the vendor
                throw e
            }
        }
    }

/**
 * Why this request was given up, or null while it is wanted. Giving it up closes the connection, so an answer that was
 * half read fails as a plain [java.io.IOException], which hides the timeout or the caller's leaving behind it.
 */
private suspend fun HttpRequestBuilder.cancellation(): CancellationException? =
    try {
        currentCoroutineContext().ensureActive() // a caller that leaves is seen here first
        executionContext.ensureActive()
        null
    } catch (e: CancellationException) {
        e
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
