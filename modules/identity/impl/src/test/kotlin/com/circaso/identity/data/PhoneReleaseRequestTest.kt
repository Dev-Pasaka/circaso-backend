package com.circaso.identity.data

import com.circaso.identity.Harness
import com.circaso.identity.IdentityPorts
import com.circaso.identity.Phone
import com.circaso.identity.api.Principal
import com.circaso.identity.domain.models.ReleaseCommand
import com.circaso.identity.domain.models.SecurityEventType
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.ports.PhoneRelease
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.repositories.IdentityStore
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * I16 allows one request per number per 7 days. A request that ends without a release gives its turn back, however it
 * ended, and never touches a turn or a release that is another request's.
 */
class PhoneReleaseRequestTest {
    private val pg = PostgresIdentity()
    private val number = "+254712345678"

    /** The next write of a release's log line fails, once. */
    private var writeFails = false

    private val store =
        object : IdentityStore by pg.store {
            override suspend fun write(changes: Changes) {
                val isRelease = changes.securityEvents.any { it.type == SecurityEventType.PHONE_RELEASE_REQUESTED }
                if (writeFails && isRelease) {
                    writeFails = false
                    error("PostgreSQL is down")
                }
                pg.store.write(changes)
            }
        }
    private val h =
        Harness(
            ports =
                IdentityPorts(
                    pg.transactor,
                    pg.accounts,
                    pg.providers,
                    pg.devices,
                    pg.sessions,
                    pg.log,
                    store,
                    pg.vaults,
                    pg.keyBackups,
                ),
        )

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    /** Someone holds the number, and [sub] has proven the SIM: what I16 is asked with. */
    private suspend fun proven(sub: String): ReleaseCommand {
        val principal: Principal = h.principalOf(h.signIn(sub, Phone()).session.accessToken)
        val started = h.startPhone(StartPhoneCommand(principal, PhoneNumber.parse(number)!!)) as Resource.Success
        h.verifyCode(VerifyCodeCommand(principal, started.data.verificationId, h.sms.lastCode()))
        return ReleaseCommand(principal, started.data.verificationId, confirmAbandon = true)
    }

    private suspend fun held() = h.signUp("amina", Phone(), number)

    private suspend fun assertAsksAgain(command: ReleaseCommand) {
        assertTrue(h.cache.releases.isEmpty(), "the failed request left no release")
        assertTrue(h.release(command) is Resource.Success)
        assertEquals(
            command.principal.userId,
            h.cache.releases.values
                .single()
                .requesterUserId,
        )
    }

    private fun Resource<Instant>.errorCode() = (this as Resource.Error).error.code

    @Test
    fun `a request whose log line can't be written can be made again`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            writeFails = true

            assertFailsWith<IllegalStateException> { h.release(command) }

            assertAsksAgain(command)
        }

    @Test
    fun `a request whose release can't be saved can be made again`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            h.cache.nextReleaseSave = { error("Redis is down") }

            assertFailsWith<IllegalStateException> { h.release(command) }

            assertAsksAgain(command)
        }

    @Test
    fun `a release that was saved though the save failed is taken back with the turn`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            h.cache.nextReleaseSave = { save ->
                save()
                error("Redis didn't answer")
            }

            assertFailsWith<IllegalStateException> { h.release(command) }

            assertAsksAgain(command)
        }

    @Test
    fun `a turn that was taken though its answer was lost is given back`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            h.cache.nextReleaseClaimAnswerLost = true

            assertFailsWith<IllegalStateException> { h.release(command) }

            assertAsksAgain(command)
        }

    @Test
    fun `a request cancelled while it saves can be made again`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            val saving = CompletableDeferred<Unit>()
            h.cache.nextReleaseSave = { save ->
                save()
                saving.complete(Unit)
                awaitCancellation()
            }

            val request = launch(Dispatchers.Default) { h.release(command) }
            saving.await()
            request.cancelAndJoin()

            assertAsksAgain(command)
        }

    @Test
    fun `the turn stays taken when nobody can tell whether the release was saved`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            h.cache.nextReleaseSave = { save ->
                save()
                h.cache.nextReleaseReadFails = true
                error("Redis went away")
            }

            assertFailsWith<IllegalStateException> { h.release(command) }

            assertEquals("request.rate_limited", h.release(command).errorCode())
            assertEquals(1, h.cache.releases.size)
        }

    @Test
    fun `a request refused by the limit leaves the turn and the release of the one before it`() =
        runBlocking<Unit> {
            held()
            assertTrue(h.release(proven("baraka")) is Resource.Success)
            val first =
                h.cache.releases.values
                    .single()
            val second = proven("chege")

            assertEquals("request.rate_limited", h.release(second).errorCode())
            assertEquals("request.rate_limited", h.release(second).errorCode())

            assertEquals(
                first,
                h.cache.releases.values
                    .single(),
            )
        }

    @Test
    fun `a request that fails to save leaves an older release that can still be used`() =
        runBlocking<Unit> {
            val holder = held().account.userId
            val command = proven("baraka")
            val hmac =
                h.cache.otps
                    .getValue(command.verificationId)
                    .phoneHmac
            // Asked for 8 days ago, so its turn has run out and its release has not.
            val older = PhoneRelease(holder, UserId.new(), Instant.now().minusSeconds(86_400).toEpochMilli())
            h.cache.savePhoneRelease(hmac, older)
            h.cache.nextReleaseSave = { error("Redis is down") }

            assertFailsWith<IllegalStateException> { h.release(command) }

            assertEquals(older, h.cache.releases[hmac])
            assertTrue(h.release(command) is Resource.Success)
        }
}
