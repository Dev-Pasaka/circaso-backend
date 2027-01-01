package com.circaso.identity.data

import com.circaso.identity.api.SessionId
import com.circaso.identity.data.cache.RedisIdentityCache
import com.circaso.identity.domain.models.SignInEmailChange
import com.circaso.infrastructure.api.RedisScope
import com.circaso.integrations.api.SocialProvider
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The new email of a sign-in in Redis: under its onboarding token's session, for that token's 15 minutes, once. */
class SignInEmailCacheTest {
    private val change = SignInEmailChange(SocialProvider.APPLE, "apple-1", "amina@example.com")

    @Test
    fun `it is kept for the token's life, given only to that sign-in, and only once`() =
        runTest {
            val redis = Hashes()
            val cache = RedisIdentityCache(redis)
            val onboarding = SessionId.new()

            cache.saveEmailChange(onboarding, change)

            assertEquals(mapOf("sign-in-email:$onboarding" to Duration.ofMinutes(15)), redis.expiries)
            assertNull(cache.takeEmailChange(SessionId.new()), "another sign-in's")
            val taken = cache.takeEmailChange(onboarding)!!
            assertEquals(
                listOf(change.provider.name, change.subject, change.email),
                listOf(taken.provider.name, taken.subject, taken.email),
            )
            assertNull(cache.takeEmailChange(onboarding), "taken once")
        }

    @Test
    fun `Redis failing never reaches the sign-in`() =
        runTest {
            val cache = RedisIdentityCache(downRedis())

            cache.saveEmailChange(SessionId.new(), change)

            assertNull(cache.takeEmailChange(SessionId.new()))
        }

    private class Hashes : RedisScope by downRedis() {
        private val hashes = mutableMapOf<String, Map<String, String>>()
        val expiries = mutableMapOf<String, Duration>()

        override suspend fun hashSet(
            key: String,
            fields: Map<String, String>,
            ttl: Duration,
        ) {
            hashes[key] = fields
            expiries[key] = ttl
        }

        override suspend fun hashTake(key: String): Map<String, String> = hashes.remove(key).orEmpty()
    }

    private companion object {
        /** Every call fails, as with Redis unreachable. */
        fun downRedis(): RedisScope =
            Proxy.newProxyInstance(RedisScope::class.java.classLoader, arrayOf(RedisScope::class.java)) { _, _, _ ->
                error("Redis is down")
            } as RedisScope
    }
}
