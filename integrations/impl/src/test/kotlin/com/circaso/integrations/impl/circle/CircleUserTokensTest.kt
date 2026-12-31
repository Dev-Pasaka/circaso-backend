package com.circaso.integrations.impl.circle

import com.circaso.integrations.impl.circle.CircleUserTokens.UserToken
import com.circaso.shared.Resource
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CircleUserTokensTest {
    private val circle = FakeCircle()

    /** Runs [between] once, right after a read that found nothing: what another call may do before this one goes on. */
    private class PausedAfterMiss(private var between: (() -> Unit)?) : ConcurrentHashMap<String, UserToken>() {
        override fun get(key: String): UserToken? {
            val found = super.get(key)
            val work = between.takeIf { found == null } ?: return found
            between = null
            work()
            return null
        }
    }

    @Test
    fun `a call that missed just before another call got the token uses that token`() =
        runBlocking<Unit> {
            lateinit var tokens: CircleUserTokens
            var other: Resource<UserToken>? = null
            val cache = PausedAfterMiss { other = runBlocking { tokens.get("user-1") } }
            tokens = CircleUserTokens(circle.client, circle.clock, cache)

            val mine = assertIs<Resource.Success<UserToken>>(tokens.get("user-1")).data

            assertEquals(1, circle.tokensIssued)
            assertEquals(assertIs<Resource.Success<UserToken>>(other).data.userToken, mine.userToken)
            assertEquals(mine.userToken, assertIs<Resource.Success<UserToken>>(tokens.get("user-1")).data.userToken)
            assertEquals(1, circle.tokensIssued)
        }
}
