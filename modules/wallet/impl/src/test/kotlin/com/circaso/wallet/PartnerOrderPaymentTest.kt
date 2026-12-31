package com.circaso.wallet

import com.circaso.shared.Asset
import com.circaso.shared.Money
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.wallet.api.RampSaleDeposits
import com.circaso.wallet.api.SaleDeposit
import com.circaso.wallet.domain.models.CreateGroupWalletCommand
import com.circaso.wallet.domain.models.NoFeeReason
import com.circaso.wallet.domain.models.Payee
import com.circaso.wallet.domain.models.RequestedAmount
import com.circaso.wallet.domain.models.TransferChange
import com.circaso.wallet.domain.models.TransferCommand
import com.circaso.wallet.domain.models.TransferState
import com.circaso.wallet.domain.models.WalletQuery
import com.circaso.wallet.domain.support.SaleDeposits
import com.circaso.wallet.domain.usecases.FindTransferForOrder
import kotlinx.coroutines.runBlocking
import java.math.BigInteger
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A payment partner's order takes its exact payment or none (2026-12-31): Circaso can't give back what reached the
 * partner. Every refusal here comes before Circle is asked for a challenge, on W17 as on W4.
 */
class PartnerOrderPaymentTest {
    private val rules = MemoryRules()
    private val h = Harness(ruleRows = rules)
    private val amina = UserId.new()
    private val bob = UserId.new()
    private val usdc = 1_000_000L
    private val partner = "0x" + "7c1d".repeat(10)
    private val order = UUID.randomUUID()
    private val amount = 10 * usdc

    private suspend fun ready() {
        rules.seedFees()
        h.fund(amina, 100 * usdc)
        h.fund(bob, 100 * usdc)
        h.partnerSales.sales[order] = deposit()
    }

    private fun deposit(chain: String = TEST_CHAINS.default, token: String = USDC_BASE) =
        SaleDeposit(
            orderId = order,
            payer = amina,
            blockchain = chain,
            address = partner,
            tokenAddress = token,
            amountMinor = amount,
            fundBy = h.clock.instant().plus(Duration.ofMinutes(15)),
        )

    private fun command(
        sender: UserId = amina,
        minor: Long = amount,
        payee: Payee = Payee.Address(partner),
        key: UUID = UUID.randomUUID(),
    ) = TransferCommand(
        senderId = sender,
        blockchain = TEST_CHAINS.default,
        payee = payee,
        amount = RequestedAmount.of(Money(minor, Asset.USDC)),
        chatId = null,
        proposalId = null,
        idempotencyKey = key,
        rampOrderId = order,
    )

    private suspend fun assertRefused(command: TransferCommand, why: String) {
        val quoted = assertIs<Resource.Error>(h.quoteTransfer(command), "W17: $why")
        assertEquals(MISMATCH, quoted.error.code, "W17: $why")
        val prepared = assertIs<Resource.Error>(h.prepareTransfer(command), "W4: $why")
        assertEquals(MISMATCH, prepared.error.code, "W4: $why")
        assertEquals(0, h.custody.count("prepareTransfer") + h.custody.count("prepareSplitTransfer"), why)
        assertNull(h.transfers.liveForRampOrder(order), why)
    }

    @Test
    fun `the exact payment goes, free of the wallet's fee`() =
        runBlocking<Unit> {
            ready()

            assertEquals(
                NoFeeReason.RAMP_SALE,
                h
                    .quoteTransfer(command())
                    .data()
                    .fee.reason,
            )
            val sent = h.prepareTransfer(command()).data().transfer

            assertEquals(BigInteger.ZERO, sent.feeMinor)
            assertEquals(1, h.custody.count("prepareTransfer"))
        }

    @Test
    fun `another amount, address, payee or payer is refused`() =
        runBlocking<Unit> {
            ready()

            assertRefused(command(minor = amount + 1), "one unit more")
            assertRefused(command(minor = amount - 1), "one unit less")
            assertRefused(command(payee = Payee.Address("0x" + "1234567890".repeat(4))), "another address")
            assertRefused(command(sender = bob), "another payer")
            h.walletOn(bob)
            h.reach.connect(amina, bob)
            assertRefused(command(payee = Payee.Person(bob)), "a person")
        }

    @Test
    fun `another chain or another coin's contract is refused`() =
        runBlocking<Unit> {
            ready()

            h.partnerSales.sales[order] = deposit(chain = "ARB-SEPOLIA")
            assertRefused(command(), "another chain")

            h.partnerSales.sales[order] = deposit(token = "0x" + "9".repeat(40))
            assertRefused(command(), "another contract behind the same symbol")
        }

    @Test
    fun `a group wallet can't pay it, though its owner is the payer`() =
        runBlocking<Unit> {
            val chat = h.chats.group(listOf(amina, bob, UserId.new()))
            val group = h.createGroupWallet(CreateGroupWalletCommand(amina, chat, UUID.randomUUID())).data().owner
            h.custody.sign(h.circleUserOf(group.holder))
            h.getWallet(WalletQuery(amina, null, group.walletId)).data()
            val wallet = h.wallets.wallets(group.holder).single()
            h.custody.held[wallet.circleWalletId] = mapOf("USDC" to BigInteger.valueOf(100 * usdc))
            h.cache.clear(wallet.circleWalletId)
            ready()

            assertRefused(command().copy(walletId = group.walletId), "a group's money")
        }

    @Test
    fun `an order past its pay-by time, or ended or barred, is refused`() =
        runBlocking<Unit> {
            ready()

            h.partnerSales.ended += order
            assertRefused(command(), "no longer waiting")
            h.partnerSales.ended -= order
            h.clock.advance(Duration.ofMinutes(15))
            assertRefused(command(), "past its pay-by time")
        }

    @Test
    fun `a repeated W4 gives the same challenge while the order waits and none once it has ended`() =
        runBlocking<Unit> {
            ready()
            val key = UUID.randomUUID()
            val first = h.prepareTransfer(command(key = key)).data()
            assertEquals(first.challengeId, h.prepareTransfer(command(key = key)).data().challengeId)

            h.partnerSales.ended += order

            val refused = assertIs<Resource.Error>(h.prepareTransfer(command(key = key)))
            assertEquals(MISMATCH, refused.error.code)
        }

    @Test
    fun `a merchant's sale is still priced, not refused`() =
        runBlocking<Unit> {
            ready()
            h.partnerSales.sales.clear()
            h.sales.sales[order] = deposit()

            assertNull(
                h
                    .quoteTransfer(command(minor = amount + 1))
                    .data()
                    .fee.reason,
            )
        }

    @Test
    fun `an id that is nobody's order, or somebody else's sale, is refused before anything is signed`() =
        runBlocking<Unit> {
            ready()
            h.partnerSales.sales.clear()
            assertRefused(command(), "nobody's: USDC for a partner's address would be stranded there")

            h.sales.sales[order] = deposit()
            assertRefused(command(sender = bob), "another person's merchant sale")

            h.sales.ended += order
            assertRefused(command(sender = bob), "also once it has ended")
            assertIs<Resource.Success<*>>(h.quoteTransfer(command()), "their own late one: the ramp refunds it")
        }

    @Test
    fun `a payment that names no order is sent as before`() =
        runBlocking<Unit> {
            ready()
            h.partnerSales.sales.clear()
            val unnamed = command().copy(rampOrderId = null)
            val quoteId = h.quoteTransfer(unnamed).data().quoteId
            assertIs<Resource.Success<*>>(h.prepareTransfer(unnamed.copy(quoteId = quoteId)))
        }

    @Test
    fun `an order that can't be checked is not paid`() =
        runBlocking<Unit> {
            ready()
            val broken =
                object : RampSaleDeposits {
                    override suspend fun awaiting(orderId: UUID): SaleDeposit? = error("no database")
                }

            assertFailsWith<IllegalStateException> { SaleDeposits { listOf(h.sales, broken) }.awaiting(order) }
            assertEquals(deposit(), SaleDeposits { listOf(h.sales, h.partnerSales) }.awaiting(order))
            assertTrue(SaleDeposits { listOf(h.sales, h.partnerSales) }.refuses(order, amina))
            assertFalse(SaleDeposits { emptyList() }.refuses(order, amina), "no module here has orders")
        }

    @Test
    fun `the order's transfer is found by the order, with the coin's contract, and a failed one isn't`() =
        runBlocking<Unit> {
            ready()
            val find = FindTransferForOrder(h.transfers)
            assertNull(find(order))
            val sent = h.prepareTransfer(command()).data().transfer

            val found = find(order)!!
            assertEquals(sent.transferId, found.transferId)
            assertEquals(USDC_BASE, found.tokenAddress)
            assertEquals(order, found.rampOrderId)

            h.transfers.move(
                sent.transferId,
                TransferState.FAILED,
                TransferChange(at = h.clock.instant()),
                setOf(TransferState.AWAITING_SIGNATURE),
            )
            assertNull(find(order))
        }

    private companion object {
        const val MISMATCH = "wallet.ramp_order_mismatch"
    }
}
