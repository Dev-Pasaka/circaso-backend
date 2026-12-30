package com.circaso.ramp

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.data.repositories.KesWithdrawalRepositoryImpl
import com.circaso.ramp.data.repositories.PayoutHoldRepositoryImpl
import com.circaso.ramp.data.repositories.PayoutNumberRepositoryImpl
import com.circaso.ramp.di.rampDatabaseSpec
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalFailure
import com.circaso.ramp.domain.models.KesWithdrawalState
import com.circaso.ramp.domain.models.PayoutFee
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Uuid7
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M-Pesa withdrawals on PostgreSQL (V18, 2026-12-30): one live row per number, removing frees it, a lock freezes only
 * the cooling ones; one open withdrawal per merchant, a key that makes a repeat the same row, moves guarded by state,
 * the day's total without the ones that never left; and a withdrawal's hold counted with sales' until it is closed.
 */
class KesWithdrawalDataTest {
    private val database: Database = TestPostgres.database(rampDatabaseSpec)
    private val numbers = PayoutNumberRepositoryImpl(database)
    private val withdrawals = KesWithdrawalRepositoryImpl(database)
    private val holds = PayoutHoldRepositoryImpl(database)
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)
    private val merchant = MerchantId.new()
    private val phone = PhoneNumber.parse("+254712345678")!!

    @BeforeTest
    fun clean() = runBlocking<Unit> { TestPostgres.truncate("ramp") }

    private fun number(at: Instant = now) =
        PayoutNumber(
            numberId = Uuid7.generate(at),
            merchantId = merchant,
            phone = phone,
            label = "My Safaricom",
            createdAt = at,
            usableAt = at.plusSeconds(86_400),
        )

    private fun withdrawal(
        to: PayoutNumber,
        amountMinor: Long,
        key: String?,
        at: Instant = now,
    ) = KesWithdrawal(
        withdrawalId = Uuid7.generate(at),
        merchantId = merchant,
        network = TESTNET,
        provider = "FINOQ",
        numberId = to.numberId,
        phone = to.phone,
        label = to.label,
        amountMinor = amountMinor,
        fee = PayoutFee(1_500, PayoutFee.LIVE),
        state = KesWithdrawalState.SENDING,
        outcome = "sending",
        idempotencyKey = key,
        createdAt = at,
        updatedAt = at,
    )

    @Test
    fun `one live row per number, removing frees it, and a lock freezes only the cooling ones`() =
        runBlocking {
            val first = number()
            assertTrue(numbers.insert(first))
            assertFalse(numbers.insert(number()), "the same number twice")
            assertEquals(first, numbers.find(first.numberId))

            assertTrue(numbers.remove(first.numberId, now))
            assertFalse(numbers.remove(first.numberId, now), "once")
            assertTrue(numbers.live(merchant).isEmpty())

            val again = number(now.plusSeconds(1))
            assertTrue(numbers.insert(again), "removing frees the number")
            val old = number(now.minusSeconds(2 * 86_400)).copy(phone = PhoneNumber.parse("+254112345678")!!)
            assertTrue(numbers.insert(old))

            assertEquals(1, numbers.freezeCooling(merchant, now.plusSeconds(2)))
            assertNotNull(numbers.find(again.numberId)?.frozenAt)
            assertNull(numbers.find(old.numberId)?.frozenAt, "already usable: not frozen")
            assertEquals(listOf(again.numberId, old.numberId), numbers.live(merchant).map { it.numberId })
        }

    @Test
    fun `one open withdrawal, a repeated key adds nothing, moves only from the state read, and the day's total`() =
        runBlocking {
            val to = number()
            numbers.insert(to)
            val first = withdrawal(to, 500_000, "k-1")
            assertTrue(withdrawals.insert(first))
            assertEquals(first, withdrawals.find(first.withdrawalId))
            assertFalse(withdrawals.insert(withdrawal(to, 100_000, "k-2")), "one open at a time")
            assertEquals(first.withdrawalId, withdrawals.byKey(merchant, "k-1")?.withdrawalId)
            assertEquals(first.withdrawalId, withdrawals.open(merchant)?.withdrawalId)
            assertEquals(listOf(first.withdrawalId), withdrawals.stale(now.plusSeconds(1), 10).map { it.withdrawalId })

            val paid =
                first.copy(
                    state = KesWithdrawalState.PAID,
                    receipt = "QPAID1",
                    providerReference = "PO-1",
                    updatedAt = now.plusSeconds(5),
                    closedAt = now.plusSeconds(5),
                )
            assertFalse(withdrawals.move(paid, setOf(KesWithdrawalState.ACCEPTED)), "not from a state it isn't in")
            assertTrue(withdrawals.move(paid, setOf(KesWithdrawalState.SENDING)))
            assertEquals(paid, withdrawals.find(first.withdrawalId))
            assertNull(withdrawals.open(merchant))
            assertFalse(withdrawals.insert(withdrawal(to, 100_000, "k-1")), "the key is taken for good")

            val refused = withdrawal(to, 200_000, "k-3", now.plusSeconds(10))
            assertTrue(withdrawals.insert(refused))
            withdrawals.move(
                refused.copy(
                    state = KesWithdrawalState.NOT_SENT,
                    failure = KesWithdrawalFailure.BELOW_COST,
                    closedAt = now.plusSeconds(10),
                ),
                setOf(KesWithdrawalState.SENDING),
            )
            assertEquals(500_000, withdrawals.totalSince(merchant, now.minusSeconds(1)), "not sent: not counted")
            assertEquals(0, withdrawals.totalSince(merchant, now.plusSeconds(1)))
            assertEquals(
                listOf(refused.withdrawalId, first.withdrawalId),
                withdrawals.recent(merchant, 10).map { it.withdrawalId },
            )
        }

    @Test
    fun `a withdrawal's hold counts with sales' until it is closed, once`() =
        runBlocking {
            val id = UUID.randomUUID()
            holds.holdWithdrawal(id, merchant, 501_500, now)
            holds.holdWithdrawal(id, merchant, 501_500, now)
            assertEquals(501_500, holds.openTotal(merchant))
            assertTrue(holds.closeWithdrawal(id, consumed = true, at = now))
            assertFalse(holds.closeWithdrawal(id, consumed = false, at = now))
            assertEquals(0, holds.openTotal(merchant))
        }
}
