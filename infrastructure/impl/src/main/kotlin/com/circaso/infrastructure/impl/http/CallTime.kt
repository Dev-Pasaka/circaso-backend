package com.circaso.infrastructure.impl.http

import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.util.AttributeKey
import io.ktor.util.Attributes

/**
 * How long one call may still take, all its attempts and the waits between them together. `HttpTimeout` ends the
 * request when that is over, but not the wait before a retry, which runs in the caller's own coroutine: a vendor's
 * `Retry-After: 3600` would hold the caller for an hour. So a retry is only chosen when its wait fits.
 */
internal class CallTime(limitMillis: Long?) {
    private val startedAt = System.nanoTime()
    private val limitNanos = limitMillis?.let { it * NANOS_IN_MILLI }

    /** The wait chosen for the next retry. */
    var waitMillis: Long = 0
        private set

    /** Chooses [millis] as the wait before the next retry, or answers false: there would be no time left after it. */
    fun choose(millis: Long): Boolean {
        waitMillis = millis
        return limitNanos == null || millis < (limitNanos - (System.nanoTime() - startedAt)) / NANOS_IN_MILLI
    }

    companion object {
        private const val NANOS_IN_MILLI = 1_000_000L
        val key = AttributeKey<CallTime>("CircasoCallTime")
    }
}

/** Every attempt's request carries its call's [CallTime]: Ktor copies the attributes, not what they hold. */
internal val Attributes.callTime: CallTime get() = this[CallTime.key]

/** Starts the call's [CallTime]. Installed right after `HttpTimeout`, which has then settled this call's own limit. */
internal val CallTimePlugin =
    createClientPlugin("CallTime") {
        on(Send) { request ->
            val limit = request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis
            // a redirect is the same call, so it goes on with the time it had
            request.attributes.computeIfAbsent(CallTime.key) {
                CallTime(limit.takeIf { it != HttpTimeoutConfig.INFINITE_TIMEOUT_MS })
            }
            proceed(request)
        }
    }
