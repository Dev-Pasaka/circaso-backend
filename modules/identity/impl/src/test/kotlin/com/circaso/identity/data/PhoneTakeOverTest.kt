package com.circaso.identity.data

import com.circaso.identity.MemoryCache
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.AccountStatusChanged
import com.circaso.identity.api.Principal
import com.circaso.identity.api.SessionId
import com.circaso.identity.data.PostgresIdentity.Companion.count
import com.circaso.identity.data.security.KeyedPhoneProtection
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.SecurityEvent
import com.circaso.identity.domain.models.SecurityEventType
import com.circaso.identity.domain.models.Session
import com.circaso.identity.domain.models.SessionStatus
import com.circaso.identity.domain.models.Verification
import com.circaso.identity.domain.ports.PhoneRelease
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.support.IdentityConfig
import com.circaso.identity.domain.support.PhoneOwnership
import com.circaso.identity.domain.usecases.ApplyIdentityVerification
import com.circaso.infrastructure.api.Secrets
import com.circaso.shared.DeviceId
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.Scope
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import com.circaso.shared.decode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * I16's take-over on PostgreSQL: once the release notice has run out, the requester's verification takes the number
 * from the abandoned account, which is closed like any deletion (I14), all in one transaction; an account that was
 * verified or used since the notice began is left alone.
 */
class PhoneTakeOverTest {
    private val pg = PostgresIdentity()
    private val cache = MemoryCache()
    private val clock = Clock.systemUTC()
    private val config = IdentityConfig()
    private val phones =
        KeyedPhoneProtection(
            object : Secrets {
                override fun get(name: String): String? = null
            },
            local = true,
        )
    private val number = PhoneNumber.parse("+254712345678")!!
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    private fun ownership(accounts: AccountRepository = pg.accounts) =
        PhoneOwnership(
            pg.transactor,
            accounts,
            pg.sessions,
            pg.log,
            emptyList(),
            pg.store,
            cache,
            phones,
            pg.bus,
            config,
            clock,
        )

    /** The requester's own onboarding token, which proved the SIM. */
    private fun tokenOf(account: Account) =
        Principal(account.userId, DeviceId.new(), SessionId.new(), Scope.ONBOARDING, account.sessionVersion)

    /**
     * An active, unverified account holding the number, with a session last refreshed at [lastUsed] (before the notice
     * began, unless a test says otherwise), and a pending one that asked for it.
     */
    private suspend fun abandonedAndRequester(
        lastUsed: Instant = now.minus(Duration.ofDays(20)),
    ): Triple<UserId, Account, SessionId> {
        val holder = Account(UserId.new(), null, AccountStatus.PENDING_PHONE, null, Verification.NONE, 1, now)
        val requester = holder.copy(userId = UserId.new())
        val session =
            Session(
                SessionId.new(),
                holder.userId,
                DeviceId.new(),
                "h",
                Scope.APP,
                SessionStatus.ACTIVE,
                lastUsed,
                lastUsed,
            )
        pg.transactor.run("test.setup") {
            pg.accounts.create(holder)
            pg.accounts.create(requester)
            check(pg.accounts.claimPhone(pg.accounts.lock(holder.userId)!!, number))
            val claimed = pg.accounts.lock(holder.userId)!!
            pg.store.write(
                Changes(accounts = listOf(claimed.copy(status = AccountStatus.ACTIVE)), sessions = listOf(session)),
            )
        }
        val due = clock.millis() - 1_000
        cache.savePhoneRelease(phones.hmac(number), PhoneRelease(holder.userId, requester.userId, due))
        return Triple(holder.userId, pg.accounts.find(requester.userId)!!, session.sessionId)
    }

    @Test
    fun `the requester gets the number and the abandoned account is closed like a deletion`() =
        runBlocking<Unit> {
            val (holderId, requester, sessionId) = abandonedAndRequester()

            val result = ownership().confirm(requester, number, tokenOf(requester))

            assertTrue(result is Resource.Success)
            assertEquals(requester.userId, pg.accounts.findByPhone(number)!!.userId)
            val holder = pg.accounts.find(holderId)!!
            assertEquals(AccountStatus.DELETED, holder.status)
            assertNull(holder.phone)
            assertEquals(2, holder.sessionVersion, "its onboarding tokens are over too")
            val deleteAfter = assertNotNull(holder.deleteAfter)
            assertTrue(Duration.between(now.plus(config.deletionGrace), deleteAfter).abs() < Duration.ofMinutes(1))
            assertEquals(SessionStatus.REVOKED, pg.sessions.find(sessionId)!!.status)
            assertTrue(sessionId in cache.revoked, "the gateway denies its tokens")
            assertEquals(1, count("SELECT count(*) FROM identity.outbox WHERE type = '${AccountStatusChanged.TYPE}'"))
            assertEquals(
                AccountStatusChanged(holderId, AccountStatus.DELETED),
                pg.bus.published
                    .single()
                    .decode<AccountStatusChanged>(),
            )
        }

    @Test
    fun `a lost claim rolls back the closing of the abandoned account too`() =
        runBlocking<Unit> {
            val (holderId, requester, sessionId) = abandonedAndRequester()
            // Another account got the number in the moment between the release and the claim.
            val losing =
                object : AccountRepository by pg.accounts {
                    override suspend fun claimPhone(account: Account, phone: PhoneNumber) = false
                }

            val result = ownership(losing).confirm(requester, number, tokenOf(requester))

            assertEquals("identity.phone_taken", (result as Resource.Error).error.code)
            val holder = pg.accounts.find(holderId)!!
            assertEquals(AccountStatus.ACTIVE, holder.status)
            assertEquals(number, holder.phone)
            assertNull(holder.deleteAfter)
            assertEquals(SessionStatus.ACTIVE, pg.sessions.find(sessionId)!!.status)
            assertEquals(0, count("SELECT count(*) FROM identity.outbox"))
            assertTrue(pg.bus.published.isEmpty())
        }

    private suspend fun assertHolderKeepsAccount(
        result: Resource<*>,
        holderId: UserId,
        sessionId: SessionId,
        session: SessionStatus = SessionStatus.ACTIVE,
    ) {
        assertEquals("identity.phone_taken", (result as Resource.Error).error.code)
        val holder = pg.accounts.find(holderId)!!
        assertEquals(AccountStatus.ACTIVE, holder.status)
        assertEquals(number, holder.phone)
        assertNull(holder.deleteAfter)
        assertEquals(session, pg.sessions.find(sessionId)!!.status)
        assertEquals(
            0,
            count("SELECT count(*) FROM identity.outbox WHERE type = '${AccountStatusChanged.TYPE}'"),
        )
    }

    @Test
    fun `an account whose session was refreshed after the notice began is not closed`() =
        runBlocking<Unit> {
            val (holderId, requester, sessionId) = abandonedAndRequester(lastUsed = now.minus(Duration.ofDays(6)))

            val result = ownership().confirm(requester, number, tokenOf(requester))

            assertHolderKeepsAccount(result, holderId, sessionId)
        }

    @Test
    fun `an account whose session was refreshed after the notice began and has ended since is not closed`() =
        runBlocking<Unit> {
            val (holderId, requester, sessionId) = abandonedAndRequester(lastUsed = now.minus(Duration.ofDays(6)))
            assertNotNull(pg.sessions.revoke(sessionId))

            val result = ownership().confirm(requester, number, tokenOf(requester))

            assertHolderKeepsAccount(result, holderId, sessionId, session = SessionStatus.REVOKED)
        }

    private suspend fun suspendedThenGivenBack(holderId: UserId, givenBackAt: Instant) {
        val event =
            SecurityEvent(holderId, Uuid7.generate(givenBackAt), SecurityEventType.UNSUSPENDED, null, null)
        pg.store.commit(Changes(securityEvents = listOf(event)))
    }

    @Test
    fun `an account staff gave back after the notice began is not closed`() =
        runBlocking<Unit> {
            val (holderId, requester, sessionId) = abandonedAndRequester()
            suspendedThenGivenBack(holderId, now.minus(Duration.ofDays(6)))

            val result = ownership().confirm(requester, number, tokenOf(requester))

            assertHolderKeepsAccount(result, holderId, sessionId)
        }

    @Test
    fun `an account staff gave back before the notice began, and nobody used since, is closed`() =
        runBlocking<Unit> {
            val (holderId, requester, _) = abandonedAndRequester()
            suspendedThenGivenBack(holderId, now.minus(Duration.ofDays(8)))

            assertTrue(ownership().confirm(requester, number, tokenOf(requester)) is Resource.Success)

            assertEquals(AccountStatus.DELETED, pg.accounts.find(holderId)!!.status)
        }

    @Test
    fun `an account verified while the take-over waits for its lock is not closed`() =
        runBlocking<Unit> {
            val (holderId, requester, sessionId) = abandonedAndRequester()
            val verificationHoldsLock = CompletableDeferred<Unit>()
            val takeOverAtLock = CompletableDeferred<Unit>()
            // The verification keeps the holder's lock until the take-over, its own reads done, asks for the same lock.
            val verifying =
                object : AccountRepository by pg.accounts {
                    override suspend fun lock(userId: UserId): Account? {
                        val account = pg.accounts.lock(userId)
                        verificationHoldsLock.complete(Unit)
                        takeOverAtLock.await()
                        return account
                    }
                }
            val takingOver =
                object : AccountRepository by pg.accounts {
                    override suspend fun lock(userId: UserId): Account? {
                        if (userId == holderId) takeOverAtLock.complete(Unit)
                        return pg.accounts.lock(userId)
                    }
                }
            val apply = ApplyIdentityVerification(pg.transactor, verifying, pg.store, pg.bus)

            val verification = async(Dispatchers.Default) { apply(holderId, true, now, now) }
            verificationHoldsLock.await()
            val takeOver =
                async(Dispatchers.Default) { ownership(takingOver).confirm(requester, number, tokenOf(requester)) }

            assertTrue(verification.await() is Resource.Success)
            assertHolderKeepsAccount(takeOver.await(), holderId, sessionId)
            assertEquals(Verification.VERIFIED, pg.accounts.find(holderId)!!.verification)
        }
}
