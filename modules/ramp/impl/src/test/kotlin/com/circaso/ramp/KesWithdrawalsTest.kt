package com.circaso.ramp

import com.circaso.integrations.api.CollectionCredentials
import com.circaso.integrations.api.PayoutRejection
import com.circaso.integrations.api.PayoutResult
import com.circaso.integrations.api.PayoutStatus
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.AlertKind
import com.circaso.ramp.domain.models.KesWithdrawCommand
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalFailure
import com.circaso.ramp.domain.models.KesWithdrawalState
import com.circaso.ramp.domain.models.PaymentAccountCommand
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.ramp.domain.models.PayoutNumberCommand
import com.circaso.ramp.domain.support.KenyanMobiles
import com.circaso.ramp.domain.support.KesWithdrawals
import com.circaso.shared.DomainError
import com.circaso.shared.FiatAmount
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A merchant withdrawing shillings from their FinoQ payment wallet to an M-Pesa number of their own (RM22, RM23;
 * 2026-12-30): numbers wait out a cooling-off delay, the PIN is always asked, only the wallet's free shillings go,
 * a withdrawal is sent once and only the provider's lookup says it was paid.
 */
class KesWithdrawalsTest {
    private val ramp = Harness()
    private val crynce = ramp.crynce.merchantId
    private val user = "Crynce-user"
    private val pin = "482913"

    private fun <T> Resource<T>.error(): DomainError = (this as Resource.Error).error

    private fun <T> Resource<T>.data(): T = (this as Resource.Success).data

    /** Crynce sells (FinoQ account 4242), has stored their account under [pin], and [payment] in the payment wallet. */
    private suspend fun ready(payment: Long = 10_000_000) {
        ramp.seller(ramp.crynce, payment)
        val account = PaymentAccountCommand(CollectionCredentials(user, "Crynce-pass", "911"), pin)
        assertIs<Resource.Success<*>>(ramp.storePayments(crynce, TESTNET, account))
    }

    private suspend fun add(
        phone: String = "0712 345 678",
        label: String = "My Safaricom",
        code: String = pin,
    ): Resource<PayoutNumber> = ramp.kesWithdrawals.addNumber(crynce, TESTNET, PayoutNumberCommand(phone, label, code))

    /** A saved number past its delay. */
    private suspend fun usable(phone: String = "0712345678"): PayoutNumber {
        val number = add(phone).data()
        ramp.clock.advance(24 * 3_600)
        return number
    }

    private suspend fun withdraw(
        amountMinor: Long,
        number: PayoutNumber,
        key: String? = null,
        code: String = pin,
    ): Resource<KesWithdrawal> =
        ramp.kesWithdrawals.withdraw(crynce, TESTNET, KesWithdrawCommand(amountMinor, number.numberId, code, key))

    private fun alerts(kind: AlertKind) = ramp.alertRows.of(kind)

    private fun hold(withdrawal: KesWithdrawal) = ramp.payoutHolds.withdrawals.getValue(withdrawal.withdrawalId)

    // ---- numbers ----

    @Test
    fun `Kenyan mobiles as people type them, and nothing else`() {
        val e164 = "+254712345678"
        listOf("0712345678", "0712 345 678", "254712345678", "+254712345678", "+254-712-345-678").forEach {
            assertEquals(e164, KenyanMobiles.parse(it)?.e164, it)
        }
        assertEquals("+254112345678", KenyanMobiles.parse("0112345678")?.e164)
        listOf("", "712345678", "0812345678", "071234567", "07123456789", "+255712345678", "0712abc678").forEach {
            assertNull(KenyanMobiles.parse(it), it)
        }
    }

    @Test
    fun `a number is saved with the PIN, waits out the delay, and each change emails the merchant`() =
        runTest {
            ready()
            val number = add().data()

            assertEquals(PhoneNumber.parse("+254712345678"), number.phone)
            assertEquals(ramp.clock.instant().plusSeconds(24 * 3_600), number.usableAt)
            val book = ramp.kesWithdrawals.book(crynce, TESTNET)
            assertEquals(listOf(number.numberId) to 5, book.numbers.map { it.numberId } to book.max)
            assertEquals("+254 7•• ••• 678", alerts(AlertKind.PAYOUT_NUMBER_ADDED).single().facts.number)

            val early = withdraw(100_000, number).error()
            assertIs<RampError.PayoutNumberNotReady>(early)
            assertTrue(ramp.collections.payoutCalls.isEmpty())

            assertEquals(RampError.PayoutNumberExists, add("+254712345678").error())
            assertEquals(RampError.PhoneInvalid, add("0812345678").error())
            assertIs<RampError.PinInvalid>(add("0712000111", code = "000000").error())

            assertTrue(ramp.kesWithdrawals.removeNumber(crynce, number.numberId, pin) is Resource.Success)
            assertTrue(
                ramp.kesWithdrawals
                    .book(crynce, TESTNET)
                    .numbers
                    .isEmpty(),
            )
            assertEquals(1, alerts(AlertKind.PAYOUT_NUMBER_REMOVED).size)
            assertEquals(RampError.PayoutNumberNotFound, withdraw(100_000, number).error())
            assertTrue(add().data().usableAt.isAfter(ramp.clock.instant()), "adding it again restarts the delay")
        }

    @Test
    fun `at most five numbers`() =
        runTest {
            ready()
            (1..5).forEach { add("071234567$it").data() }
            assertIs<RampError.PayoutNumbersFull>(add("0712345670").error())
        }

    // ---- withdrawals ----

    @Test
    fun `sent once to the number, holding amount and fee, and paid only when the lookup says so`() =
        runTest {
            ready()
            val number = usable()

            val sent = withdraw(500_000, number, key = "k-1").data()

            val call = ramp.collections.payoutCalls.single()
            assertEquals(PhoneNumber.parse("+254712345678"), call.payee)
            assertEquals(FiatAmount(500_000, "KES"), call.amount)
            assertEquals(sent.withdrawalId.toString() to "4242", call.reference to call.accountId)
            assertEquals("https://api.test/v1/hooks/payhero/crynce-0123456789abcdef", call.callbackUrl)
            assertEquals(KesWithdrawalState.ACCEPTED, sent.state)
            val held = sent.amountMinor + (sent.fee?.feeMinor ?: 0)
            assertEquals(held to "OPEN", hold(sent).amountMinor to hold(sent).state)
            assertEquals(held, ramp.payoutHolds.openTotal(crynce))
            assertEquals(1, alerts(AlertKind.KES_WITHDRAWAL_REQUESTED).size)

            assertEquals(sent.withdrawalId, withdraw(500_000, number, key = "k-1").data().withdrawalId, "same key")
            assertEquals(RampError.KesWithdrawalInProgress, withdraw(100_000, number, key = "k-2").error())
            assertEquals(1, ramp.collections.payoutCalls.size)

            ramp.collections.payoutPaid(sent.withdrawalId.toString(), "QPAID1")
            ramp.clock.advance(4)
            val paid = ramp.kesWithdrawals.view(crynce, sent.withdrawalId).data()

            assertEquals(KesWithdrawalState.PAID to "QPAID1", paid.state to paid.receipt)
            assertEquals("CONSUMED", hold(sent).state)
            assertEquals(0, ramp.payoutHolds.openTotal(crynce))
            assertEquals("QPAID1", alerts(AlertKind.KES_WITHDRAWAL_PAID).single().facts.receipt)
            assertEquals(500_000, ramp.kesWithdrawals.page(crynce, 20).usedTodayMinor)
        }

    @Test
    fun `only the free shillings go, the fee included`() =
        runTest {
            ready(payment = 300_000)
            val number = usable()
            ramp.payoutHolds.holdWithdrawal(UUID.randomUUID(), crynce, 100_000, ramp.clock.instant())

            val error = withdraw(200_000, number).error()

            assertIs<RampError.InsufficientBalance>(error)
            assertTrue(error.freeMinor < 200_000 && error.freeMinor % 100 == 0L, "whole shillings, less the fee")
            assertTrue(ramp.collections.payoutCalls.isEmpty())
            assertTrue(ramp.kesWithdrawalRows.rows.isEmpty())
            assertTrue(withdraw(error.freeMinor, number) is Resource.Success, "the most it said fits")
        }

    @Test
    fun `amounts in range, whole shillings, and a daily cap`() =
        runTest {
            ready(payment = 100_000_000)
            val number = usable()

            assertIs<RampError.KesAmountInvalid>(withdraw(900, number).error())
            assertIs<RampError.KesAmountInvalid>(withdraw(100_050, number).error())
            assertIs<RampError.KesAmountInvalid>(withdraw(KesWithdrawals.MAX_MINOR + 100, number).error())

            listOf("a", "b").forEach { key ->
                val sent = withdraw(KesWithdrawals.MAX_MINOR, number, key).data()
                ramp.collections.payoutPaid(sent.withdrawalId.toString())
                ramp.clock.advance(4)
                ramp.kesWithdrawals.view(crynce, sent.withdrawalId).data()
            }
            assertIs<RampError.KesLimitExceeded>(withdraw(1_000, number, "c").error())

            ramp.clock.advance(24 * 3_600)
            assertTrue(withdraw(1_000, number, "d") is Resource.Success, "a new Nairobi day")
        }

    @Test
    fun `a refusal is not sent, releases the hold and emails the merchant`() =
        runTest {
            ready()
            val number = usable()
            ramp.collections.nextPayouts += PayoutResult.Rejected(PayoutRejection.AMOUNT_BELOW_COST)

            val refused = withdraw(100_000, number, "r").data()

            assertEquals(
                KesWithdrawalState.NOT_SENT to KesWithdrawalFailure.BELOW_COST,
                refused.state to refused.failure,
            )
            assertEquals("RELEASED", hold(refused).state)
            assertEquals(1, alerts(AlertKind.KES_WITHDRAWAL_FAILED).size)
            assertEquals(0, ramp.kesWithdrawals.page(crynce, 20).usedTodayMinor, "not sent: not counted")

            ramp.collections.nextPayouts += PayoutResult.InsufficientBalance
            val short = withdraw(100_000, number, "s").data()
            assertEquals(KesWithdrawalFailure.INSUFFICIENT_BALANCE, short.failure)
        }

    @Test
    fun `a call that dies after sending is looked up, never sent again, and a callback settles it`() =
        runTest {
            ready()
            val number = usable()
            ramp.collections.timeOutAfterSend = true

            val unclear = withdraw(100_000, number, "t").data()

            assertEquals(KesWithdrawalState.UNKNOWN, unclear.state)
            assertEquals(1, ramp.collections.payoutCalls.size)
            assertEquals("OPEN", hold(unclear).state)

            ramp.collections.payoutStatuses[unclear.withdrawalId.toString()] = PayoutStatus.Failed("declined")
            ramp.clock.advance(SECONDS_PAST_SENDING)
            ramp.kesWithdrawals.rung(crynce, unclear.withdrawalId.toString())

            val failed = ramp.kesWithdrawalRows.rows.getValue(unclear.withdrawalId)
            assertEquals(KesWithdrawalState.FAILED, failed.state)
            assertEquals("RELEASED", hold(unclear).state)
            assertEquals(1, ramp.collections.payoutCalls.size)
        }

    @Test
    fun `nothing settled in 30 minutes is unresolved and staff are told, and a later paid still records it`() =
        runTest {
            ready()
            val number = usable()
            val sent = withdraw(100_000, number, "u").data()
            ramp.endSessions()
            assertNotNull(ramp.sessions.of(crynce), "keys kept while it is open")

            ramp.clock.advance(31 * 60)
            assertEquals(1, ramp.kesWithdrawals.sweep())

            val unresolved = ramp.kesWithdrawalRows.rows.getValue(sent.withdrawalId)
            assertEquals(KesWithdrawalState.UNRESOLVED, unresolved.state)
            assertEquals("RELEASED", hold(sent).state)
            assertEquals(listOf("unresolved"), ramp.alerts.stuck)
            assertEquals(0, ramp.kesWithdrawals.sweep(), "the sweep leaves it alone")

            ramp.collections.payoutPaid(sent.withdrawalId.toString(), "QLATE1")
            ramp.clock.advance(4)
            val paid = ramp.kesWithdrawals.view(crynce, sent.withdrawalId).data()
            assertEquals(KesWithdrawalState.PAID to "QLATE1", paid.state to paid.receipt)
        }

    @Test
    fun `this wasn't me freezes cooling numbers and locks withdrawals`() =
        runTest {
            ready()
            val ok = usable()
            val cooling = add("0711000222").data()
            val token = ramp.lockLinks.token(alerts(AlertKind.PAYOUT_NUMBER_ADDED).last().alertId)!!

            ramp.withdrawalLock.lock(token).data()

            assertNotNull(
                ramp.payoutNumbers.rows
                    .getValue(cooling.numberId)
                    .frozenAt,
            )
            assertNull(
                ramp.payoutNumbers.rows
                    .getValue(ok.numberId)
                    .frozenAt,
            )
            assertEquals(RampError.WithdrawalsLocked, withdraw(100_000, ok).error())
            assertEquals(RampError.WithdrawalsLocked, add("0711000333").error())
        }

    @Test
    fun `an unreadable wallet or a missing FinoQ account sends nothing`() =
        runTest {
            ready()
            val number = usable()
            ramp.collections.payoutBalances.remove(user)
            assertEquals(RampError.BalanceUnavailable, withdraw(100_000, number).error())

            ramp.merchants.rows[crynce] =
                ramp.merchants.rows
                    .getValue(crynce)
                    .copy(payoutAccountId = null)
            assertEquals(RampError.TopUpAccountMissing, withdraw(100_000, number).error())
            assertTrue(ramp.collections.payoutCalls.isEmpty())
        }

    private companion object {
        const val SECONDS_PAST_SENDING = 121L
    }
}
