package com.circaso.identity

import com.circaso.identity.api.AccountKind
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.DeletionGuard
import com.circaso.identity.api.Principal
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.DeviceProof
import com.circaso.identity.domain.models.NextStep
import com.circaso.identity.domain.models.PhoneVerifiedResult
import com.circaso.identity.domain.models.RefreshCommand
import com.circaso.identity.domain.models.RegisteredDevice
import com.circaso.identity.domain.models.ReleaseCommand
import com.circaso.identity.domain.models.SignInCommand
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.Verification
import com.circaso.identity.domain.models.VerifyCarrierCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.support.DeviceProofs
import com.circaso.identity.domain.usecases.ApplyIdentityVerification
import com.circaso.identity.domain.usecases.SuspendAccount
import com.circaso.identity.domain.usecases.UnsuspendAccount
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorDetails
import com.circaso.shared.ErrorKind
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * I16 from the request to the take-over: the number of an abandoned account moves once the 7-day notice has run out,
 * and an account that stopped being abandoned during the notice keeps its number and stays open.
 */
class PhoneReleaseTest {
    private val number = "+254712345678"
    private val phone = PhoneNumber.parse(number)!!

    /** Amina's account, unused since before the notice, and Brian, who proved the SIM and asked for its number. */
    private class Release(
        val h: Harness,
        val holder: RegisteredDevice,
        val holderPhone: Phone,
        val requester: Principal,
    ) {
        val holderId: UserId = holder.account.userId

        fun holderAccount(): Account = h.store.accounts.getValue(holderId)
    }

    private suspend fun requested(guards: List<DeletionGuard> = emptyList()): Release {
        val h = Harness(guards = guards)
        val holderPhone = Phone()
        val holder = h.signUp("amina", holderPhone, number)
        h.lastUsed(Duration.ofDays(60))

        val requester = h.principalOf(h.signIn("brian", Phone()).session.accessToken)
        val started = h.startPhone(StartPhoneCommand(requester, phone)) as Resource.Success
        val verificationId = started.data.verificationId
        val taken = h.verifyCode(VerifyCodeCommand(requester, verificationId, h.sms.lastCode()))
        assertEquals("identity.phone_taken", taken.code())
        assertIs<Resource.Success<Instant>>(h.release(ReleaseCommand(requester, verificationId, true)))
        return Release(h, holder, holderPhone, requester)
    }

    /** As if every session so far was last refreshed [ago]. */
    private fun Harness.lastUsed(ago: Duration) {
        store.sessions.replaceAll { _, session -> session.copy(rotatedAt = Instant.now().minus(ago)) }
    }

    /** As if the 7 days passed: the notice that was just given ends now. */
    private fun Release.noticeRunsOut() {
        h.cache.releases.replaceAll { _, release ->
            release.copy(releaseAtEpochMillis = Instant.now().minusSeconds(1).toEpochMilli())
        }
    }

    /** The requester verifies the number again, which is when it changes hands. */
    private suspend fun Release.takeOver(): Resource<PhoneVerifiedResult> =
        h.verifyCarrier(VerifyCarrierCommand(requester, number))

    private fun Resource<*>.code() = (this as Resource.Error).error.code

    private fun Release.assertHolderKeepsAccount(result: Resource<PhoneVerifiedResult>) {
        assertEquals("identity.phone_taken", result.code())
        val holder = holderAccount()
        assertEquals(phone, holder.phone)
        assertNull(holder.deleteAfter)
        assertNull(
            h.store.accounts
                .getValue(requester.userId)
                .phone,
        )
        assertTrue("identity.AccountStatusChanged" !in h.store.eventTypes())
        assertTrue(h.cache.revoked.isEmpty(), "none of the holder's sessions ended")
    }

    private fun Release.assertNumberMoved(result: Resource<PhoneVerifiedResult>) {
        assertIs<Resource.Success<PhoneVerifiedResult>>(result)
        assertEquals(AccountStatus.DELETED, holderAccount().status)
        assertNull(holderAccount().phone)
        assertEquals(
            phone,
            h.store.accounts
                .getValue(requester.userId)
                .phone,
        )
    }

    private fun guard(answer: suspend (UserId) -> Resource<Unit>) =
        object : DeletionGuard {
            override suspend fun canDelete(userId: UserId) = answer(userId)
        }

    @Test
    fun `an account verified during the notice keeps its number and stays open`() =
        runTest {
            val release = requested()
            val verifiedAt = Instant.now()
            val apply = with(release.h) { ApplyIdentityVerification(store, store, store, bus) }
            apply(release.holderId, true, verifiedAt, verifiedAt)
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())

            assertEquals(AccountStatus.ACTIVE, release.holderAccount().status)
            assertEquals(Verification.VERIFIED, release.holderAccount().verification)
        }

    @Test
    fun `a number whose holder never came back moves after the notice, and not before`() =
        runTest {
            val release = requested()
            release.assertHolderKeepsAccount(release.takeOver())

            release.noticeRunsOut()

            release.assertNumberMoved(release.takeOver())
        }

    @Test
    fun `a verification reported and taken back during the notice still means someone came back`() =
        runTest {
            val release = requested()
            val at = Instant.now()
            val apply = with(release.h) { ApplyIdentityVerification(store, store, store, bus) }
            apply(release.holderId, true, at, at)
            apply(release.holderId, false, null, at.plusSeconds(60))
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `money that arrived during the notice refuses, and the number moves once it is gone`() =
        runTest {
            var holdsMoney = true
            val asked = mutableListOf<UserId>()
            val wallet =
                guard { userId ->
                    asked += userId
                    if (holdsMoney) Resource.error(FundsRemaining) else Resource.success(Unit)
                }
            val release = requested(listOf(wallet))
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
            assertEquals(listOf(release.holderId), asked, "it is the holder's money that counts")

            holdsMoney = false
            release.assertNumberMoved(release.takeOver())
        }

    @Test
    fun `a wallet that can't answer refuses, and the release waits for it`() =
        runTest {
            var down = true
            val wallet =
                guard { if (down) Resource.error(IntegrationError.Unavailable("Circle")) else Resource.success(Unit) }
            val release = requested(listOf(wallet))
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())

            down = false
            release.assertNumberMoved(release.takeOver())
        }

    @Test
    fun `a wallet is not asked before the notice has run out`() =
        runTest {
            var asked = 0
            val release =
                requested(
                    listOf(
                        guard {
                            asked++
                            Resource.success(Unit)
                        },
                    ),
                )

            release.assertHolderKeepsAccount(release.takeOver())

            assertEquals(0, asked)
        }

    @Test
    fun `a holder who refreshed their session during the notice keeps the account`() =
        runTest {
            val release = requested()
            val token = release.holder.session.refreshToken!!
            val now = Instant.now()
            val payload = DeviceProofs.refreshPayload(token, DeviceProof(now, ByteArray(0)))
            val proof = DeviceProof(now, release.holderPhone.sign(payload))
            val refreshed = release.h.refresh(RefreshCommand(token, release.holderPhone.deviceId, proof))
            assertIs<Resource.Success<*>>(refreshed)
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `a holder who signed in during the notice keeps the account, even signed out again`() =
        runTest {
            val release = requested()
            val h = release.h
            val pending = h.cache.releases.toMap()
            val signedIn = h.signIn("amina", release.holderPhone, proofFor = release.holderPhone)
            assertEquals(NextStep.DONE, signedIn.next)
            h.signOut(h.principalOf(signedIn.session.accessToken))
            h.cache.revoked.clear()
            assertTrue(h.cache.releases.isEmpty(), "the sign-in called the release off")
            // Even if the take-over had already read it from Redis, the session in the database refuses it.
            h.cache.releases.putAll(pending)
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `a holder who signed in on a new phone and can't verify the lost number keeps the account`() =
        runTest {
            val release = requested()
            val signedIn = release.h.signIn("amina", Phone("Samsung"))
            assertEquals(NextStep.REVERIFY_PHONE, signedIn.next)
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `an account staff suspended, blocked or are recovering is not closed`() =
        runTest {
            for (status in listOf(AccountStatus.SUSPENDED, AccountStatus.BLOCKED, AccountStatus.RECOVERY_PENDING)) {
                val release = requested()
                release.h.store.accounts[release.holderId] = release.holderAccount().copy(status = status)
                release.noticeRunsOut()

                release.assertHolderKeepsAccount(release.takeOver())
                assertEquals(status, release.holderAccount().status)
            }
        }

    private fun Release.suspendAccount() = with(h) { SuspendAccount(store, store, store, store, store, cache, bus) }

    private fun Release.unsuspendAccount() = with(h) { UnsuspendAccount(store, store, store, store, bus) }

    /** What a suspension itself leaves behind, so that the assertions look only at what the take-over did. */
    private fun Release.forgetSuspension() {
        h.store.events.clear()
        h.cache.revoked.clear()
    }

    @Test
    fun `a suspended owner refused at sign-in has still come back, and calls the release off`() =
        runTest {
            val release = requested()
            assertIs<Resource.Success<*>>(release.suspendAccount()(release.holderId))
            val h = release.h
            val refused =
                h.signInWithProvider(
                    SignInCommand(
                        SocialProvider.GOOGLE,
                        "dev:amina:amina@example.com:Test amina",
                        h.nonce(),
                        null,
                        release.holderPhone.info(),
                        null,
                    ),
                )
            assertEquals("identity.account_suspended", refused.code())
            assertTrue(h.cache.releases.isEmpty(), "the refused sign-in called the release off")
            assertIs<Resource.Success<*>>(release.unsuspendAccount()(release.holderId))
            release.forgetSuspension()
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `an account staff gave back during the notice is not abandoned`() =
        runTest {
            val release = requested()
            assertIs<Resource.Success<*>>(release.suspendAccount()(release.holderId))
            assertIs<Resource.Success<*>>(release.unsuspendAccount()(release.holderId))
            release.forgetSuspension()
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `an owner who signs in on a new phone while the wallet is being asked keeps the account`() =
        runTest {
            var ownerSignsIn: suspend () -> Unit = {}
            val slowWallet =
                guard {
                    ownerSignsIn()
                    Resource.success(Unit)
                }
            val release = requested(listOf(slowWallet))
            ownerSignsIn = { assertEquals(NextStep.REVERIFY_PHONE, release.h.signIn("amina", Phone("Samsung")).next) }
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    @Test
    fun `an account its owner already deleted gives up the number and is still deleted on the day it was promised`() =
        runTest {
            val release = requested()
            val deleteAfter = Instant.now().plus(Duration.ofDays(5))
            release.h.store.accounts[release.holderId] =
                release.holderAccount().copy(status = AccountStatus.DELETED, deleteAfter = deleteAfter)
            release.noticeRunsOut()

            release.assertNumberMoved(release.takeOver())

            assertEquals(deleteAfter, release.holderAccount().deleteAfter)
        }

    @Test
    fun `a support account is not closed`() =
        runTest {
            val release = requested()
            release.h.store.accounts[release.holderId] = release.holderAccount().copy(kind = AccountKind.SUPPORT)
            release.noticeRunsOut()

            release.assertHolderKeepsAccount(release.takeOver())
        }

    /** The wallet's refusal, as its own code reaches identity. */
    private object FundsRemaining : DomainError {
        override val code = "wallet.funds_remaining"
        override val message = "There is money in the wallet."
        override val kind = ErrorKind.CONFLICT
        override val details: ErrorDetails? = null
    }
}
