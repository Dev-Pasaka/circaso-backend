package com.circaso.integrations.impl.circle

import com.circaso.shared.Resource
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Circle user tokens, kept in memory on this node until [REFRESH_BEFORE] their expiry, so a wallet screen that opens
 * three calls asks Circle for one token. A token lives 60 minutes; its own `exp` claim says exactly when it ends, and
 * 60 minutes from now is assumed if it can't be read. Calls that miss at once share one fetch: the wallet screen
 * reads its chains at the same time, and each would otherwise ask Circle for a token of its own.
 */
internal class CircleUserTokens(
    private val client: CircleClient,
    private val clock: Clock,
    private val cache: ConcurrentHashMap<String, UserToken> = ConcurrentHashMap(),
) {
    class UserToken(val userToken: String, val encryptionKey: String, val expiresAt: Instant) {
        override fun toString(): String = "UserToken(***, expiresAt=$expiresAt)"
    }

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Resource<UserToken>>>()

    suspend fun get(circleUserId: String): Resource<UserToken> {
        val now = clock.instant()
        cached(circleUserId, now)?.let { return Resource.success(it) }
        val mine = CompletableDeferred<Resource<UserToken>>()
        val running = inFlight.putIfAbsent(circleUserId, mine)
        if (running != null) {
            // Another call is fetching this user's token: wait for its answer. If that call was cancelled or threw,
            // fetch here instead, so one caller going away never fails the others.
            val shared = runCatching { running.await() }.getOrNull()
            currentCoroutineContext().ensureActive()
            return shared ?: fetch(circleUserId, now)
        }
        try {
            // Looked up again now that this call holds the slot: another may have fetched the token and left it since.
            val token = cached(circleUserId, now)?.let { Resource.success(it) } ?: fetch(circleUserId, now)
            return token.also { mine.complete(it) }
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(circleUserId, mine)
        }
    }

    private fun cached(circleUserId: String, now: Instant): UserToken? =
        cache[circleUserId]?.takeIf { now.isBefore(it.expiresAt.minus(REFRESH_BEFORE)) }

    private suspend fun fetch(circleUserId: String, now: Instant): Resource<UserToken> {
        val reply =
            client.write<UserTokenBody, UserTokenData>(
                HttpMethod.Post,
                "/v1/w3s/users/token",
                "create_user_token",
                UserTokenBody(circleUserId, UUID.randomUUID().toString()),
            )
        if (reply !is CircleReply.Ok) return CircleErrors.failure(reply, "create_user_token")
        if (reply.data.userToken.isEmpty()) {
            return CircleErrors.failure(CircleReply.Failed(200, null), "create_user_token")
        }

        val token =
            UserToken(
                userToken = reply.data.userToken,
                encryptionKey = reply.data.encryptionKey,
                expiresAt = expiryOf(reply.data.userToken) ?: now.plus(LIFETIME),
            )
        remember(circleUserId, token, now)
        return Resource.success(token)
    }

    /** Circle refused the cached token (revoked or expired early); the next [get] fetches a new one. */
    fun forget(circleUserId: String) {
        cache.remove(circleUserId)
    }

    private fun remember(
        circleUserId: String,
        token: UserToken,
        now: Instant,
    ) {
        if (cache.size >= PRUNE_ABOVE) cache.values.removeIf { !now.isBefore(it.expiresAt) }
        cache[circleUserId] = token
    }

    /** The `exp` claim of a JWT, without checking its signature: Circle issued it, we only want the time. */
    private fun expiryOf(jwt: String): Instant? =
        runCatching {
            val payload = Base64.getUrlDecoder().decode(jwt.split('.')[1]).decodeToString()
            circleJson.decodeFromString<UserTokenClaims>(payload).exp?.let(Instant::ofEpochSecond)
        }.getOrNull()

    companion object {
        val LIFETIME: Duration = Duration.ofMinutes(60)
        val REFRESH_BEFORE: Duration = Duration.ofMinutes(5)

        /** Expired tokens are swept once the map holds this many, so a long-running node doesn't keep them all. */
        private const val PRUNE_ABOVE = 10_000
    }
}
