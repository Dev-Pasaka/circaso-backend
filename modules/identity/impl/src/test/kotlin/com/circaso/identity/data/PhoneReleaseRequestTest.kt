package com.circaso.identity.data

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.identity.Harness
import com.circaso.identity.IdentityPorts
import com.circaso.identity.Phone
import com.circaso.identity.api.Principal
import com.circaso.identity.data.logging.LoggedReleaseLog
import com.circaso.identity.data.security.KeyedPhoneProtection
import com.circaso.identity.domain.models.ProviderLink
import com.circaso.identity.domain.models.ReleaseCommand
import com.circaso.identity.domain.models.SecurityEventType
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.ports.PhoneRelease
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.repositories.IdentityStore
import com.circaso.identity.domain.repositories.ProviderRepository
import com.circaso.identity.domain.support.IdentityConfig
import com.circaso.identity.domain.usecases.RequestPhoneRelease
import com.circaso.infrastructure.api.Secrets
import com.circaso.integrations.api.EmailTemplate
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    /** The next read of this account's logins fails, once. */
    private var linksFailFor: UserId? = null

    private val providers =
        object : ProviderRepository by pg.providers {
            override suspend fun links(userId: UserId): List<ProviderLink> {
                if (userId == linksFailFor) {
                    linksFailFor = null
                    error("PostgreSQL is down")
                }
                return pg.providers.links(userId)
            }
        }
    private val h =
        Harness(
            ports =
                IdentityPorts(
                    pg.transactor,
                    pg.accounts,
                    providers,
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

    /** How often the holder was told that somebody asked for their number. */
    private fun timesTold() = h.email.sent.count { it == EmailTemplate.RECOVERY_STARTED }

    @Test
    fun `a twin refused by the limit leaves the release of the one that got the turn`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            val secrets =
                object : Secrets {
                    override fun get(name: String): String? = null
                }
            // One clock for both, so their releases are equal and only the turn tells them apart.
            val request =
                RequestPhoneRelease(
                    pg.transactor,
                    h.cache,
                    pg.accounts,
                    pg.providers,
                    KeyedPhoneProtection(secrets, local = true),
                    pg.store,
                    h.email,
                    IdentityConfig(),
                    Clock.fixed(Instant.now(), ZoneOffset.UTC),
                    LoggedReleaseLog(),
                )
            var twin: Resource<Instant>? = null
            h.cache.nextReleaseSave = { save ->
                save()
                twin = request(command)
            }

            assertTrue(request(command) is Resource.Success)

            assertEquals("request.rate_limited", twin?.errorCode())
            assertEquals(1, h.cache.releases.size)
            assertEquals(1, timesTold())
        }

    @Test
    fun `the holder has been told by the time the release is saved`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            var toldBefore = 0
            h.cache.nextReleaseSave = { save ->
                toldBefore = timesTold()
                save()
            }

            assertTrue(h.release(command) is Resource.Success)

            assertEquals(1, toldBefore)
            assertEquals(1, timesTold())
        }

    @Test
    fun `a request that can't find or reach the holder leaves no release and can be made again`() =
        runBlocking<Unit> {
            val holder = held().account.userId
            val command = proven("baraka")

            linksFailFor = holder
            assertFailsWith<IllegalStateException> { h.release(command) }
            assertTrue(h.cache.releases.isEmpty())

            h.email.down = true
            assertEquals("integrations.unavailable", h.release(command).errorCode())
            h.email.down = false

            assertAsksAgain(command)
            assertEquals(1, timesTold())
        }

    @Test
    fun `a spent code that can't be deleted doesn't fail a release that stands`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            h.cache.nextOtpDeletionFails = true

            assertTrue(h.release(command) is Resource.Success)

            assertEquals(1, h.cache.releases.size)
            assertEquals(1, timesTold())
            assertEquals("request.rate_limited", h.release(command).errorCode(), "the code left behind opens nothing")
        }

    @Test
    fun `a turn that can't be given back is logged without the number`() =
        runBlocking<Unit> {
            held()
            val command = proven("baraka")
            val hmac =
                h.cache.otps
                    .getValue(command.verificationId)
                    .phoneHmac
            val captured = ListAppender<ILoggingEvent>().also { it.start() }
            val logger = LoggerFactory.getLogger("com.circaso.identity.releases") as Logger
            logger.addAppender(captured)
            try {
                h.cache.nextReleaseSave = {
                    h.cache.nextReleaseReadFails = true
                    error("Redis went away")
                }
                assertFailsWith<IllegalStateException> { h.release(command) }
            } finally {
                logger.detachAppender(captured)
            }

            val warning = captured.list.single()
            assertEquals(Level.WARN, warning.level)
            assertFalse(warning.formattedMessage.contains(hmac))
            assertFalse(warning.formattedMessage.contains(number))
        }
}
