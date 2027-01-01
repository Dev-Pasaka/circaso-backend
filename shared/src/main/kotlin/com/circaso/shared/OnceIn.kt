package com.circaso.shared

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Says the first time of each key in every [window], so that one cause asked about over and over is one line for the
 * people on call. Kept in this process: two servers may each say it once.
 */
class OnceIn(private val window: Duration, private val clock: Clock) {
    private val seen = ConcurrentHashMap<String, Instant>()

    fun isFirst(key: String): Boolean {
        val now = clock.instant()
        var isFirst = false
        seen.compute(key) { _, last ->
            isFirst = last == null || !last.plus(window).isAfter(now)
            if (isFirst) now else last
        }
        if (isFirst) seen.values.removeIf { !it.plus(window).isAfter(now) }
        return isFirst
    }
}
