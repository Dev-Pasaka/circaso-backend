package com.circaso.identity.data

import com.circaso.identity.api.AccountKind
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.SignInEmail
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.ProviderLink
import com.circaso.identity.domain.models.Verification
import com.circaso.identity.domain.usecases.GetSignInEmail
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `SignInEmails` on PostgreSQL (decision 2026-12-31): whose email is handed out, and which of two. */
class SignInEmailsTest {
    private val pg = PostgresIdentity()
    private val getSignInEmail = GetSignInEmail(pg.accounts, pg.providers)
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    private suspend fun account(
        status: AccountStatus = AccountStatus.ACTIVE,
        kind: AccountKind = AccountKind.PERSON,
    ): UserId {
        val account = Account(UserId.new(), null, status, null, Verification.NONE, 1, now, kind = kind)
        pg.transactor.run("test.create") { pg.accounts.create(account) }
        return account.userId
    }

    private suspend fun link(
        userId: UserId,
        provider: SocialProvider,
        email: String?,
        linkedAt: Instant = now,
        verified: Boolean = email != null,
    ) {
        val link = ProviderLink(userId, provider, "$provider-$userId", email, linkedAt, verified)
        pg.transactor.run("test.link") { pg.providers.claim(link) }
    }

    private suspend fun emailOf(userId: UserId): String? =
        (getSignInEmail(userId) as Resource.Success<SignInEmail?>).data?.value

    @Test
    fun `one login gives its email, and only its own account's`() =
        runBlocking<Unit> {
            val amina = account()
            val other = account()
            link(amina, SocialProvider.GOOGLE, "amina@example.com")
            link(other, SocialProvider.GOOGLE, "other@example.com", now.minusSeconds(60))

            assertEquals("amina@example.com", emailOf(amina))
        }

    @Test
    fun `of two logins the earliest linked wins, whichever provider it is and whichever row was written first`() =
        runBlocking<Unit> {
            for (first in SocialProvider.entries) {
                val second = SocialProvider.entries.single { it != first }
                val inOrder = account()
                link(inOrder, first, "first@example.com", now.minusSeconds(60))
                link(inOrder, second, "second@example.com", now)
                val reversed = account()
                link(reversed, second, "second@example.com", now)
                link(reversed, first, "first@example.com", now.minusSeconds(60))

                assertEquals("first@example.com", emailOf(inOrder), "$first linked first")
                assertEquals("first@example.com", emailOf(reversed), "$first linked first, written last")
            }
        }

    @Test
    fun `two logins linked at the same instant always give the same one`() =
        runBlocking<Unit> {
            for (order in listOf(SocialProvider.entries, SocialProvider.entries.reversed())) {
                val amina = account()
                order.forEach { link(amina, it, "${it.name.lowercase()}@example.com") }

                assertEquals("apple@example.com", emailOf(amina), "written in the order $order")
            }
        }

    @Test
    fun `a login without an email is passed over, and alone gives nothing`() =
        runBlocking<Unit> {
            val both = account()
            link(both, SocialProvider.APPLE, null, now.minusSeconds(60))
            link(both, SocialProvider.GOOGLE, "amina@example.com", now)
            val withoutEmail = account()
            link(withoutEmail, SocialProvider.APPLE, null)
            val withoutLogin = account()

            assertEquals("amina@example.com", emailOf(both))
            assertNull(emailOf(withoutEmail))
            assertNull(emailOf(withoutLogin))
        }

    @Test
    fun `an unverified email is never handed out, and a verified one linked later is`() =
        runBlocking<Unit> {
            val alone = account()
            link(alone, SocialProvider.GOOGLE, "amina@example.com", verified = false)
            val both = account()
            link(both, SocialProvider.GOOGLE, "unverified@example.com", now.minusSeconds(60), verified = false)
            link(both, SocialProvider.APPLE, "verified@example.com", now)

            assertNull(emailOf(alone))
            assertEquals("verified@example.com", emailOf(both))
        }

    @Test
    fun `a verified Apple relay address is handed out as it is`() =
        runBlocking<Unit> {
            val amina = account()
            link(amina, SocialProvider.APPLE, "x7k2@privaterelay.appleid.com")

            assertEquals("x7k2@privaterelay.appleid.com", emailOf(amina))
        }

    @Test
    fun `an account that is not active gives nothing`() =
        runBlocking<Unit> {
            for (status in AccountStatus.entries - AccountStatus.ACTIVE) {
                val userId = account(status)
                link(userId, SocialProvider.GOOGLE, "amina@example.com")

                assertNull(emailOf(userId), "$status")
            }
        }

    @Test
    fun `an account that is not a person's gives nothing, even with a login`() =
        runBlocking<Unit> {
            for (kind in AccountKind.entries - AccountKind.PERSON) {
                val userId = account(kind = kind)
                link(userId, SocialProvider.GOOGLE, "support@example.com")

                assertNull(emailOf(userId), "$kind")
            }
        }

    @Test
    fun `an unknown user gives nothing`() = runBlocking<Unit> { assertNull(emailOf(UserId.new())) }

    @Test
    fun `the email never shows in toString`() {
        assertEquals("SignInEmail(***)", SignInEmail("amina@example.com").toString())
    }
}
