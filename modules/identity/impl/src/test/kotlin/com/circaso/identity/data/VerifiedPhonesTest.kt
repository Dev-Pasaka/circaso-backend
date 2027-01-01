package com.circaso.identity.data

import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.VerifiedPhone
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.Verification
import com.circaso.identity.domain.usecases.GetVerifiedPhone
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `VerifiedPhones` on PostgreSQL (2027-01-01): the number a payment partner is told to ask for the money. */
class VerifiedPhonesTest {
    private val pg = PostgresIdentity()
    private val getVerifiedPhone = GetVerifiedPhone(pg.accounts)
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    private suspend fun account(phone: String?, status: AccountStatus = AccountStatus.ACTIVE): UserId {
        val number = phone?.let { checkNotNull(PhoneNumber.parse(it)) }
        val account = Account(UserId.new(), number, status, null, Verification.NONE, 1, now)
        pg.transactor.run("test.create") { pg.accounts.create(account) }
        return account.userId
    }

    private suspend fun phoneOf(userId: UserId): VerifiedPhone? =
        (getVerifiedPhone(userId) as Resource.Success<VerifiedPhone?>).data

    @Test
    fun `an active account gives its own number and nobody else's`() =
        runBlocking<Unit> {
            val amina = account("+254712345678")
            account("+254712345679")

            assertEquals("+254712345678", phoneOf(amina)?.value?.e164)
            assertNull(phoneOf(UserId.new()), "nobody")
            assertNull(phoneOf(account(null)), "no number yet")
        }

    @Test
    fun `an account that isn't active gives none`() =
        runBlocking<Unit> {
            val others = AccountStatus.entries.filter { it != AccountStatus.ACTIVE }
            others.forEachIndexed { at, status ->
                assertNull(phoneOf(account("+25471234500$at", status)), "$status")
            }
        }

    @Test
    fun `the number doesn't show when the answer is printed`() {
        val phone = VerifiedPhone(checkNotNull(PhoneNumber.parse("+254712345678")))
        assertEquals("VerifiedPhone(***)", "$phone")
    }
}
