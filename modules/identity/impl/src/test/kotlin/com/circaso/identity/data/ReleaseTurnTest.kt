package com.circaso.identity.data

import com.circaso.identity.data.cache.RedisIdentityCache
import com.circaso.infrastructure.api.RedisScope
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** I16's one request per number per 7 days, as Redis keeps it: only the request that took it can give it back. */
class ReleaseTurnTest {
    private val values = ConcurrentHashMap<String, String>()

    private val unused =
        Proxy.newProxyInstance(RedisScope::class.java.classLoader, arrayOf(RedisScope::class.java)) { _, method, _ ->
            error("${method.name} isn't expected here")
        } as RedisScope

    private val redis =
        object : RedisScope by unused {
            override suspend fun get(key: String) = values[key]

            override suspend fun setIfAbsent(
                key: String,
                value: String,
                ttl: Duration,
            ): Boolean {
                assertEquals(Duration.ofDays(7), ttl)
                return values.putIfAbsent(key, value) == null
            }

            override suspend fun delete(key: String) = values.remove(key) != null
        }
    private val cache = RedisIdentityCache(redis)

    @Test
    fun `a turn is taken once and only its own request gives it back`() =
        runTest {
            assertTrue(cache.takeReleaseTurn("hmac", "first"))
            assertFalse(cache.takeReleaseTurn("hmac", "second"))

            cache.giveBackReleaseTurn("hmac", "second")
            assertFalse(cache.takeReleaseTurn("hmac", "second"), "the first request's turn stays")

            cache.giveBackReleaseTurn("hmac", "first")
            assertTrue(cache.takeReleaseTurn("hmac", "second"))
        }

    @Test
    fun `a turn taken by an instance of before this rule is never given back`() =
        runTest {
            values["phone-release-rate:hmac"] = "1"

            cache.giveBackReleaseTurn("hmac", "mine")

            assertEquals("1", values["phone-release-rate:hmac"])
        }
}
