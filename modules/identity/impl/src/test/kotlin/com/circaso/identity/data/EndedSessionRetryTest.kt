package com.circaso.identity.data

import com.circaso.identity.Harness
import com.circaso.identity.Phone
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.Principal
import com.circaso.identity.data.PostgresIdentity.Companion.count
import com.circaso.identity.domain.models.DeviceProof
import com.circaso.identity.domain.models.RefreshCommand
import com.circaso.identity.domain.models.RefreshedSession
import com.circaso.identity.domain.models.ReleaseCommand
import com.circaso.identity.domain.models.SessionStatus
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.StartPhoneResult
import com.circaso.identity.domain.models.VerifyCarrierCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.support.DeviceProofs
import com.circaso.identity.domain.support.SessionOpener
import com.circaso.identity.domain.usecases.SuspendAccount
import com.circaso.identity.domain.usecases.UnsuspendAccount
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Two rules together, on PostgreSQL: a refresh whose answer was lost can be asked for again (I7), and whatever ends an
 * account's sign-ins moves its session version on. A retry must bring nothing back that was ended, and a normal one
 * must carry the version the account has now.
 */
class EndedSessionRetryTest {
    private val pg = PostgresIdentity()
    private val h = Harness(ports = pg.ports())
    private val phone = Phone()
    private val number = "+254712345678"
    private val suspendAccount =
        SuspendAccount(pg.transactor, pg.accounts, pg.providers, pg.sessions, pg.store, h.cache, pg.bus)
    private val unsuspendAccount = UnsuspendAccount(pg.transactor, pg.accounts, pg.providers, pg.store, pg.bus)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    /** A signed-in person whose phone holds [old]: the server has rotated it, and the answer never arrived. */
    private data class LostAnswer(val userId: UserId, val old: String, val principal: Principal)

    private suspend fun lostAnswer(): LostAnswer {
        val registered = h.signUp("amina", phone, number)
        val old = registered.session.refreshToken!!
        val lost = assertIs<Resource.Success<RefreshedSession>>(refresh(old)).data
        return LostAnswer(registered.account.userId, old, h.principalOf(lost.session.accessToken))
    }

    private suspend fun refresh(token: String): Resource<RefreshedSession> {
        val stamp = Instant.now()
        val payload = DeviceProofs.refreshPayload(token, DeviceProof(stamp, ByteArray(0)))
        return h.refresh(RefreshCommand(token, phone.deviceId, DeviceProof(stamp, phone.sign(payload))))
    }

    private fun Resource<*>.assertDone() = assertIs<Resource.Success<*>>(this)

    private fun rotatedAt(moment: String) {
        TestPostgres.superuser { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE identity.sessions SET rotated_at = $moment") }
        }
    }

    /**
     * The retry is refused and leaves everything as the ending did. The rotation is made recent first, so it is the
     * ended session that refuses, not the time that passed.
     */
    private suspend fun LostAnswer.assertRetryRevivesNothing(version: Int) {
        rotatedAt("now()")
        val account = pg.accounts.find(userId)!!
        val session = pg.sessions.find(SessionOpener.sessionIdOf(old)!!)!!

        assertEquals("identity.session_revoked", assertIs<Resource.Error>(refresh(old)).error.code)

        assertEquals(version, account.sessionVersion)
        assertEquals(SessionStatus.REVOKED, session.status)
        assertEquals(session, pg.sessions.find(session.sessionId))
        assertEquals(account, pg.accounts.find(userId))
        assertEquals(0, count("SELECT count(*) FROM identity.sessions WHERE status = 'ACTIVE'"))
        assertEquals(0, count("SELECT count(*) FROM identity.security_log WHERE type = 'SESSION_REUSE'"))
    }

    @Test
    fun `a retry after a suspension that was lifted gets nothing`() =
        runBlocking<Unit> {
            val lost = lostAnswer()
            suspendAccount(lost.userId).assertDone()
            unsuspendAccount(lost.userId).assertDone()

            lost.assertRetryRevivesNothing(version = 2)
        }

    @Test
    fun `a retry after the account was deleted gets nothing`() =
        runBlocking<Unit> {
            val lost = lostAnswer()
            h.delete(lost.principal).assertDone()

            lost.assertRetryRevivesNothing(version = 2)
        }

    @Test
    fun `a retry after the phone was removed gets nothing`() =
        runBlocking<Unit> {
            val lost = lostAnswer()
            h.removeDevice(lost.principal).assertDone()

            lost.assertRetryRevivesNothing(version = 1)
        }

    @Test
    fun `a retry after the number was released and taken over gets nothing`() =
        runBlocking<Unit> {
            val lost = lostAnswer()
            rotatedAt("now() - interval '20 days'")
            val e164 = PhoneNumber.parse(number)!!
            val requester = h.principalOf(h.signIn("brian", Phone()).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(requester, e164))
            val verificationId = assertIs<Resource.Success<StartPhoneResult>>(started).data.verificationId
            h.verifyCode(VerifyCodeCommand(requester, verificationId, h.sms.lastCode()))
            h.release(ReleaseCommand(requester, verificationId, true)).assertDone()
            h.cache.releases.replaceAll { _, release ->
                release.copy(releaseAtEpochMillis = Instant.now().minusSeconds(1).toEpochMilli())
            }
            h.verifyCarrier(VerifyCarrierCommand(requester, number)).assertDone()

            assertEquals(requester.userId, pg.accounts.findByPhone(e164)!!.userId)
            assertEquals(AccountStatus.DELETED, pg.accounts.find(lost.userId)!!.status)
            lost.assertRetryRevivesNothing(version = 2)
            assertEquals(requester.userId, pg.accounts.findByPhone(e164)!!.userId)
        }

    @Test
    fun `retries racing a suspension leave no session behind and no token that still works`() =
        runBlocking<Unit> {
            val lost = lostAnswer()

            val retries = (1..6).map { async(Dispatchers.Default) { refresh(lost.old) } }
            val suspension = async(Dispatchers.Default) { suspendAccount(lost.userId) }
            val answers = retries.map { it.await() }
            suspension.await().assertDone()

            answers.filterIsInstance<Resource.Success<RefreshedSession>>().forEach { answered ->
                val late = h.verifyToken(answered.data.session.accessToken)
                assertEquals("identity.session_revoked", assertIs<Resource.Error>(late).error.code)
            }
            lost.assertRetryRevivesNothing(version = 2)
        }

    @Test
    fun `a normal retry carries the session version the account has now`() =
        runBlocking<Unit> {
            val before = lostAnswer()
            suspendAccount(before.userId).assertDone()
            unsuspendAccount(before.userId).assertDone()
            // The person signs in again on the phone, and the answer to that session's first refresh is lost.
            val again = h.signIn("amina", phone, proofFor = phone).session.refreshToken!!
            val missed = assertIs<Resource.Success<RefreshedSession>>(refresh(again)).data

            val retried = assertIs<Resource.Success<RefreshedSession>>(refresh(again)).data

            assertEquals(missed.session.refreshToken, retried.session.refreshToken)
            assertEquals(2, pg.accounts.find(before.userId)!!.sessionVersion)
            assertEquals(2, h.principalOf(retried.session.accessToken).sessionVersion)
            assertEquals(2, h.principalOf(retried.agentSession.accessToken).sessionVersion)
        }
}
