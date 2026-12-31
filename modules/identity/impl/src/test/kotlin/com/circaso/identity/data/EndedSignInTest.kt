package com.circaso.identity.data

import com.circaso.identity.Harness
import com.circaso.identity.IdentityPorts
import com.circaso.identity.Phone
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.Principal
import com.circaso.identity.data.PostgresIdentity.Companion.count
import com.circaso.identity.data.repositories.AccountAdminRepositoryImpl
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.NextStep
import com.circaso.identity.domain.models.RecoveryCommand
import com.circaso.identity.domain.models.RecoveryStatus
import com.circaso.identity.domain.models.RegisterDeviceCommand
import com.circaso.identity.domain.models.RegisteredDevice
import com.circaso.identity.domain.models.ReleaseCommand
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.VerifyCarrierCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.usecases.ApplyIdentityVerification
import com.circaso.identity.domain.usecases.GetRecoveryCase
import com.circaso.identity.domain.usecases.SuspendAccount
import com.circaso.identity.domain.usecases.UnsuspendAccount
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An `onboarding` token has no session to revoke and lives 15 minutes, so ending an account's sign-ins has to reach it
 * by its session version: every route that takes one refuses a token from before, on PostgreSQL under the account's
 * lock. And an unfinished sign-up that asked for a recovery (I15) stays until its case is closed.
 */
class EndedSignInTest {
    private val pg = PostgresIdentity()
    private val number = "+254712345678"
    private val otherNumber = "+254722000111"

    /** Run once, on another connection, when the use case under test is about to take an account's lock. */
    private var beforeLock: (suspend () -> Unit)? = null

    /** The same, once it holds the lock. */
    private var underLock: (suspend () -> Unit)? = null

    private val accounts =
        object : AccountRepository by pg.accounts {
            override suspend fun lock(userId: UserId): Account? {
                beforeLock?.let {
                    beforeLock = null
                    elsewhere(it)
                }
                val account = pg.accounts.lock(userId)
                underLock?.let {
                    underLock = null
                    elsewhere(it)
                }
                return account
            }
        }

    /** Outside the caller's transaction: a coroutine of its own, without the transaction in its context. */
    private suspend fun elsewhere(work: suspend () -> Unit) =
        CoroutineScope(Dispatchers.Default).async { work() }.await()

    private val h =
        Harness(
            ports =
                IdentityPorts(
                    pg.transactor,
                    accounts,
                    pg.providers,
                    pg.devices,
                    pg.sessions,
                    pg.log,
                    pg.store,
                    pg.vaults,
                    pg.keyBackups,
                ),
        )
    private val suspendAccount =
        SuspendAccount(pg.transactor, pg.accounts, pg.providers, pg.sessions, pg.store, h.cache, pg.bus)
    private val unsuspendAccount = UnsuspendAccount(pg.transactor, pg.accounts, pg.providers, pg.store, pg.bus)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    private fun Resource<*>.errorCode(): String = (this as Resource.Error).error.code

    private fun Resource<*>.assertEnded() = assertEquals("identity.session_revoked", errorCode())

    private suspend fun onboarding(sub: String, phone: Phone): Principal =
        h.principalOf(h.signIn(sub, phone).session.accessToken)

    private suspend fun startCode(principal: Principal, phone: String): String =
        (h.startPhone(StartPhoneCommand(principal, PhoneNumber.parse(phone)!!)) as Resource.Success)
            .data.verificationId

    private suspend fun proveNumber(principal: Principal, phone: String) {
        val verified = h.verifyCode(VerifyCodeCommand(principal, startCode(principal, phone), h.sms.lastCode()))
        assertTrue(verified is Resource.Success)
    }

    private suspend fun register(principal: Principal, phone: Phone): Resource<RegisteredDevice> =
        h.registerDevice(
            RegisterDeviceCommand(
                principal,
                phone.deviceId,
                phone.publicKey,
                "ES256",
                "fcm:${phone.model}",
                "attest",
                "android",
                phone.model,
                "1.0.0",
            ),
        )

    private suspend fun suspendAndGiveBack(userId: UserId) {
        assertTrue(suspendAccount(userId) is Resource.Success)
        assertTrue(unsuspendAccount(userId) is Resource.Success)
    }

    /** As staff's suspension, a deletion or a recovery does it: every token handed out before is over. */
    private suspend fun endSignIns(userId: UserId) =
        pg.transactor.run("test.end-sign-ins") {
            val account = pg.accounts.lock(userId)!!
            pg.store.write(Changes(accounts = listOf(account.copy(sessionVersion = account.sessionVersion + 1))))
        }

    private suspend fun verifiedAccount(sub: String, phone: String): UserId {
        val userId = h.signUp(sub, Phone(), phone).account.userId
        val now = Instant.now()
        val applied = ApplyIdentityVerification(pg.transactor, pg.accounts, pg.store, pg.bus)(userId, true, now, now)
        assertTrue(applied is Resource.Success)
        return userId
    }

    private suspend fun requestRecovery(principal: Principal, phone: String) =
        h.recovery(RecoveryCommand(principal, PhoneNumber.parse(phone)!!, "new@example.com", null))

    /** The sweep, with every sign-up so far long overdue. */
    private suspend fun sweep(limit: Int = 500) =
        pg.accounts.deleteAbandoned(Instant.now().plus(Duration.ofDays(1)), limit)

    /** How many staff are told a clean-up would delete. */
    private suspend fun unfinished() =
        AccountAdminRepositoryImpl(pg.database).pendingCount(Instant.now().plus(Duration.ofDays(1)))

    // ---- I6 ----

    @Test
    fun `a new-phone token from before a suspension registers nothing once the account is given back`() =
        runBlocking<Unit> {
            val old = Phone("Old")
            val userId = h.signUp("amina", old, number).account.userId
            val thief = Phone("Thief")
            val token = onboarding("amina", thief)
            proveNumber(token, number)
            suspendAndGiveBack(userId)

            register(token, thief).assertEnded()

            assertEquals(old.deviceId, pg.accounts.find(userId)!!.activeDeviceId)
            assertNull(pg.devices.find(userId, thief.deviceId))
            assertEquals(0, count("SELECT count(*) FROM identity.sessions WHERE status = 'ACTIVE'"))

            // Signing in again gives a token of the new version, and that one works.
            val fresh = onboarding("amina", thief)
            proveNumber(fresh, number)
            assertTrue(register(fresh, thief) is Resource.Success)
        }

    @Test
    fun `sign-ins ended while a phone is registering refuse it under the lock`() =
        runBlocking<Unit> {
            val old = Phone("Old")
            val userId = h.signUp("amina", old, number).account.userId
            val new = Phone("New")
            val token = onboarding("amina", new)
            proveNumber(token, number)
            beforeLock = { suspendAndGiveBack(userId) }

            register(token, new).assertEnded()

            assertEquals(old.deviceId, pg.accounts.find(userId)!!.activeDeviceId)
            assertNull(pg.devices.find(userId, new.deviceId))
        }

    @Test
    fun `a sign-up and a repeat of it with the same token and key both work`() =
        runBlocking<Unit> {
            val phone = Phone()
            val token = onboarding("amina", phone)
            proveNumber(token, number)

            assertTrue(register(token, phone) is Resource.Success)
            assertTrue(register(token, phone) is Resource.Success)

            assertEquals(phone.deviceId, pg.accounts.find(token.userId)!!.activeDeviceId)
            assertEquals(1, count("SELECT count(*) FROM identity.sessions WHERE status = 'ACTIVE'"))
        }

    // ---- the other onboarding routes ----

    @Test
    fun `an ended token starts, proves, releases and recovers nothing`() =
        runBlocking<Unit> {
            verifiedAccount("amina", number)
            val phone = Phone()
            val token = onboarding("baraka", phone)
            val verificationId = startCode(token, otherNumber)
            val code = h.sms.lastCode()
            val case = (requestRecovery(token, number) as Resource.Success).data
            endSignIns(token.userId)
            val texts = h.sms.texts.size

            h.startPhone(StartPhoneCommand(token, PhoneNumber.parse(otherNumber)!!)).assertEnded()
            h.verifyCode(VerifyCodeCommand(token, verificationId, code)).assertEnded()
            h.verifyCarrier(VerifyCarrierCommand(token, otherNumber)).assertEnded()
            h.release(ReleaseCommand(token, verificationId, confirmAbandon = true)).assertEnded()
            requestRecovery(token, number).assertEnded()
            GetRecoveryCase(pg.accounts, pg.recoveries, pg.providers)(token, case.requestId).assertEnded()

            assertEquals(texts, h.sms.texts.size, "no code was sent")
            assertNull(pg.accounts.find(token.userId)!!.phone)
            assertTrue(h.cache.releases.isEmpty())
            assertEquals(1, count("SELECT count(*) FROM identity.support_recoveries"), "only the one from before")
        }

    @Test
    fun `sign-ins ended while a number is being claimed leave it unclaimed`() =
        runBlocking<Unit> {
            val token = onboarding("amina", Phone())
            val verificationId = startCode(token, number)
            beforeLock = { endSignIns(token.userId) }

            h.verifyCode(VerifyCodeCommand(token, verificationId, h.sms.lastCode())).assertEnded()

            assertNull(pg.accounts.find(token.userId)!!.phone)
        }

    @Test
    fun `sign-ins ended while a release is being asked for open none`() =
        runBlocking<Unit> {
            h.signUp("amina", Phone(), number)
            val token = onboarding("baraka", Phone())
            val verificationId = startCode(token, number)
            h.verifyCode(VerifyCodeCommand(token, verificationId, h.sms.lastCode()))
            beforeLock = { endSignIns(token.userId) }

            h.release(ReleaseCommand(token, verificationId, confirmAbandon = true)).assertEnded()

            assertTrue(h.cache.releases.isEmpty())
            assertEquals(
                0,
                count("SELECT count(*) FROM identity.security_log WHERE type = 'PHONE_RELEASE_REQUESTED'"),
            )
        }

    @Test
    fun `sign-ins ended while a recovery is being asked for open no case`() =
        runBlocking<Unit> {
            verifiedAccount("amina", number)
            val token = onboarding("baraka", Phone())
            beforeLock = { endSignIns(token.userId) }
            val emails = h.email.sent.size

            requestRecovery(token, number).assertEnded()

            assertEquals(0, count("SELECT count(*) FROM identity.support_recoveries"))
            assertEquals(emails, h.email.sent.size, "the owner isn't told of a case that doesn't exist")
        }

    // ---- what ends sign-ins ----

    @Test
    fun `suspending and deleting an account move its session version on, giving it back doesn't`() =
        runBlocking<Unit> {
            val registered = h.signUp("amina", Phone(), number)
            val userId = registered.account.userId
            val app = h.principalOf(registered.session.accessToken)
            val first = registered.account.sessionVersion

            assertTrue(suspendAccount(userId) is Resource.Success)
            assertEquals(first + 1, pg.accounts.find(userId)!!.sessionVersion)
            assertTrue(unsuspendAccount(userId) is Resource.Success)
            assertEquals(first + 1, pg.accounts.find(userId)!!.sessionVersion)

            assertTrue(h.delete(app) is Resource.Success)
            val deleted = pg.accounts.find(userId)!!
            assertEquals(AccountStatus.DELETED, deleted.status)
            assertEquals(first + 2, deleted.sessionVersion)
        }

    // ---- unfinished sign-ups with an open recovery case ----

    @Test
    fun `the clean-up spares a sign-up whose recovery case is open, and takes it once the case is closed`() =
        runBlocking<Unit> {
            verifiedAccount("amina", number)
            val requester = onboarding("baraka", Phone())
            val case = (requestRecovery(requester, number) as Resource.Success).data
            val robot = onboarding("robot", Phone())
            assertEquals(1L, unfinished(), "staff are told of the ones a clean-up would delete")

            assertEquals(1, sweep())
            assertNotNull(pg.accounts.find(requester.userId))
            assertEquals(1, pg.providers.links(requester.userId).size)
            assertNull(pg.accounts.find(robot.userId))

            for (status in listOf(RecoveryStatus.VERIFYING, RecoveryStatus.NOTICE_SENT)) {
                move(case.requestId, status)
                assertEquals(0, sweep(), "$status is open")
            }
            move(case.requestId, RecoveryStatus.REJECTED)
            assertEquals(1L, unfinished())
            assertEquals(1, sweep())
            assertNull(pg.accounts.find(requester.userId))
            assertEquals(NextStep.VERIFY_PHONE, h.signIn("baraka", Phone()).next, "the login is free again")
        }

    @Test
    fun `spared sign-ups don't use up a chunk`() =
        runBlocking<Unit> {
            verifiedAccount("amina", number)
            val requester = onboarding("baraka", Phone())
            assertTrue(requestRecovery(requester, number) is Resource.Success)
            val robot = onboarding("robot", Phone())

            assertEquals(1, sweep(limit = 1), "the older one is spared, so the next one is taken")
            assertNull(pg.accounts.find(robot.userId))
        }

    @Test
    fun `a clean-up running while a case is being opened leaves the requester alone`() =
        runBlocking<Unit> {
            verifiedAccount("amina", number)
            val requester = onboarding("baraka", Phone())
            var swept: Int? = null
            underLock = { swept = sweep() }

            assertTrue(requestRecovery(requester, number) is Resource.Success)

            assertEquals(0, swept, "opening a case holds the requester's account")
            assertNotNull(pg.accounts.find(requester.userId))
            assertEquals(0, sweep())
        }

    @Test
    fun `no case is opened for a requester a clean-up deleted first`() =
        runBlocking<Unit> {
            verifiedAccount("amina", number)
            val requester = onboarding("baraka", Phone())
            beforeLock = { assertEquals(1, sweep()) }

            assertEquals("auth.token_invalid", requestRecovery(requester, number).errorCode())

            assertEquals(0, count("SELECT count(*) FROM identity.support_recoveries"))
        }

    private suspend fun move(requestId: UUID, status: RecoveryStatus) {
        val case = pg.recoveries.find(requestId)!!
        pg.store.commit(Changes(recoveries = listOf(case.copy(status = status))))
    }
}
