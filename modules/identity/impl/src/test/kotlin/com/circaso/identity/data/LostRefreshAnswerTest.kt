package com.circaso.identity.data

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.identity.Harness
import com.circaso.identity.Phone
import com.circaso.identity.api.SignedOut
import com.circaso.identity.data.PostgresIdentity.Companion.count
import com.circaso.identity.domain.models.DeviceProof
import com.circaso.identity.domain.models.RefreshCommand
import com.circaso.identity.domain.models.RefreshedSession
import com.circaso.identity.domain.models.SessionStatus
import com.circaso.identity.domain.support.DeviceProofs
import com.circaso.identity.domain.support.SessionOpener
import com.circaso.identity.domain.support.sha256Hex
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.shared.Resource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * I7 when the answer to a refresh never reaches the phone, on PostgreSQL: the phone asks again with the token it still
 * holds and gets the pair it missed, while a token that is really old still ends the session.
 */
class LostRefreshAnswerTest {
    private val pg = PostgresIdentity()
    private val h = Harness(ports = pg.ports())
    private val phone = Phone()

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    /** Signs up and answers the session's first refresh token. */
    private suspend fun signedUp(): String = h.signUp("amina", phone, "+254712345678").session.refreshToken!!

    /** A refresh as the released app sends it: every attempt is signed anew. */
    private suspend fun refresh(token: String, signer: Phone = phone): Resource<RefreshedSession> {
        val stamp = Instant.now()
        val payload = DeviceProofs.refreshPayload(token, DeviceProof(stamp, ByteArray(0)))
        return h.refresh(RefreshCommand(token, phone.deviceId, DeviceProof(stamp, signer.sign(payload))))
    }

    private fun Resource<RefreshedSession>.pair(): RefreshedSession =
        assertIs<Resource.Success<RefreshedSession>>(this).data

    private fun Resource<RefreshedSession>.token(): String = pair().session.refreshToken!!

    private fun Resource<*>.code(): String = assertIs<Resource.Error>(this).error.code

    private suspend fun session(token: String) = pg.sessions.find(SessionOpener.sessionIdOf(token)!!)!!

    /** As if the session was last rotated [ago]. */
    private fun rotated(ago: Duration) = update("SET rotated_at = now() - interval '${ago.seconds} seconds'")

    private fun update(change: String) {
        TestPostgres.superuser { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE identity.sessions $change") }
        }
    }

    private suspend fun assertEnded(token: String) {
        assertEquals(SessionStatus.REVOKED, session(token).status)
        assertEquals(1, count("SELECT count(*) FROM identity.outbox WHERE type = '${SignedOut.TYPE}'"))
        assertEquals(1, count("SELECT count(*) FROM identity.security_log WHERE type = 'SESSION_REUSE'"))
    }

    private suspend fun assertAlive(token: String) {
        assertEquals(SessionStatus.ACTIVE, session(token).status)
        assertEquals(0, count("SELECT count(*) FROM identity.outbox WHERE type = '${SignedOut.TYPE}'"))
        assertEquals(0, count("SELECT count(*) FROM identity.security_log WHERE type = 'SESSION_REUSE'"))
    }

    @Test
    fun `a phone that never got the answer asks again and gets the refresh token it missed`() =
        runBlocking<Unit> {
            val old = signedUp()
            val lost = refresh(old).token()
            rotated(Duration.ofSeconds(57))

            val retried = refresh(old)

            assertEquals(lost, retried.token())
            h.principalOf(retried.pair().session.accessToken)
            h.principalOf(retried.pair().agentSession.accessToken)
            assertAlive(old)
            assertNotEquals(lost, refresh(lost).token(), "the token it got is a normal one")
        }

    @Test
    fun `a retry whose own answer is lost can be made again, and the time to do it never starts over`() =
        runBlocking<Unit> {
            val old = signedUp()
            val lost = refresh(old).token()
            rotated(Duration.ofMinutes(59))
            val rotatedAt = session(old).rotatedAt

            repeat(3) { assertEquals(lost, refresh(old).token()) }

            assertEquals(rotatedAt, session(old).rotatedAt, "a retry isn't a rotation")
            rotated(Duration.ofMinutes(61))
            assertEquals("identity.session_revoked", refresh(old).code())
            assertEnded(old)
        }

    @Test
    fun `refreshes with one token at the same moment rotate once and all get the same refresh token`() =
        runBlocking<Unit> {
            val old = signedUp()

            val tokens = (1..8).map { async(Dispatchers.Default) { refresh(old) } }.awaitAll().map { it.token() }

            assertEquals(1, tokens.toSet().size)
            assertAlive(old)
            assertEquals(sha256Hex(tokens.first()), session(old).currentTokenHash)
        }

    @Test
    fun `once the newer token was used, the old one is a reuse that ends the session`() =
        runBlocking<Unit> {
            val old = signedUp()
            val newest = refresh(refresh(old).token()).token()

            assertEquals("identity.session_revoked", refresh(old).code())

            assertEnded(old)
            assertEquals("identity.session_revoked", refresh(newest).code(), "the newest token ends with it")
        }

    @Test
    fun `an old token that comes back too late ends the session`() =
        runBlocking<Unit> {
            val old = signedUp()
            refresh(old).token()
            rotated(Duration.ofMinutes(61))

            assertEquals("identity.session_revoked", refresh(old).code())

            assertEnded(old)
        }

    @Test
    fun `the old token without the phone's key gets nothing and changes nothing`() =
        runBlocking<Unit> {
            val old = signedUp()
            val lost = refresh(old).token()

            assertEquals("identity.device_proof_invalid", refresh(old, signer = Phone()).code())

            assertAlive(old)
            assertEquals(lost, refresh(old).token(), "the phone itself still gets its answer")
        }

    @Test
    fun `an old token is a reuse when an instance without this rule rotated it`() =
        runBlocking<Unit> {
            val old = signedUp()
            refresh(old).token()
            update("SET current_token_hash = '${sha256Hex("rt_made-at-random")}'")

            assertEquals("identity.session_revoked", refresh(old).code())

            assertEnded(old)
        }

    @Test
    fun `a session signed out of can't be brought back by a retry`() =
        runBlocking<Unit> {
            val old = signedUp()
            h.signOut(h.principalOf(refresh(old).pair().session.accessToken))

            assertEquals("identity.session_revoked", refresh(old).code())
            assertEquals(SessionStatus.REVOKED, session(old).status)
        }

    @Test
    fun `a phone that was removed can't retry`() =
        runBlocking<Unit> {
            val old = signedUp()
            h.removeDevice(h.principalOf(refresh(old).pair().session.accessToken))

            assertEquals("identity.session_revoked", refresh(old).code())
        }

    @Test
    fun `a phone replaced by a new one can't retry`() =
        runBlocking<Unit> {
            val old = signedUp()
            refresh(old).token()
            // The rows as a new phone leaves them if ending this session had been missed: the phone alone must refuse.
            TestPostgres.superuser { connection ->
                connection.createStatement().use { it.executeUpdate("UPDATE identity.devices SET status = 'REPLACED'") }
            }

            assertEquals("identity.device_proof_invalid", refresh(old).code())
        }

    @Test
    fun `a lost answer and a reuse each log one line, with the age of the rotation and nothing else`() =
        runBlocking<Unit> {
            val old = signedUp()
            refresh(old).token()
            rotated(Duration.ofSeconds(57))

            val lostAnswer = logged { refresh(old).token() }
            rotated(Duration.ofMinutes(61))
            val reuse = logged { assertEquals("identity.session_revoked", refresh(old).code()) }

            assertOnlyTheAge(lostAnswer, Level.INFO, "lost refresh answer served again: rotatedSecondsAgo=", 57)
            assertOnlyTheAge(reuse, Level.WARN, "old refresh token ended its session: rotatedSecondsAgo=", 3_660)
        }

    /** The whole line is [text] and an age of [seconds] (or a little more, on a slow machine). */
    private fun assertOnlyTheAge(
        lines: List<ILoggingEvent>,
        level: Level,
        text: String,
        seconds: Long,
    ) {
        val line = lines.single()
        assertEquals(level, line.level)
        val age = line.argumentArray.single() as Long
        assertTrue(age in seconds..seconds + 60, "age $age")
        assertEquals("$text$age", line.formattedMessage)
        assertNull(line.throwableProxy)
        assertTrue(line.mdcPropertyMap.isEmpty())
        assertNull(line.keyValuePairs)
    }

    /** Everything identity logs while [block] runs, at any level. */
    private suspend fun logged(block: suspend () -> Unit): List<ILoggingEvent> {
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger("com.circaso.identity") as Logger
        val level = logger.level
        logger.level = Level.ALL
        logger.addAppender(captured)
        try {
            block()
        } finally {
            logger.detachAppender(captured)
            logger.level = level
        }
        return captured.list.toList()
    }
}
