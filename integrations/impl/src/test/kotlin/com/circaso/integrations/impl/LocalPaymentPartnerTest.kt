package com.circaso.integrations.impl

import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutDestination
import com.circaso.integrations.impl.dev.LocalPaymentPartner
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.getOrNull
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The partner for a developer's machine: a price that adds up, and the story its amount asks for. */
class LocalPaymentPartnerTest {
    private var now: Instant = Instant.parse("2026-12-31T09:00:00Z")
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        }
    private val partner = LocalPaymentPartner(clock) { _, chain -> "0x036C".takeIf { chain == "BASE-SEPOLIA" } }

    private suspend fun askFor(amount: PayoutAmount): PayoutAsk =
        PayoutAsk(assertNotNull(partner.payoutRoutes(Network.TESTNET).getOrNull()).single(), amount)

    private suspend fun made(shillings: Long): PartnerOrder {
        val ask = askFor(PayoutAmount.Receive(FiatAmount(shillings * 100, "KES")))
        val quote = assertNotNull(partner.quote(Network.TESTNET, ask).getOrNull())
        val order =
            NewPartnerOrder(
                reference = "ours-$shillings",
                quote = quote,
                ask = ask,
                destination = PayoutDestination.MobileMoney(PhoneNumber.parse("+254712345678")!!),
                customer = PartnerCustomer("a@example.com", "KE", "203.0.113.9", "0x1"),
            )
        val made = assertIs<PartnerReply.Accepted<PartnerOrder>>(partner.createOrder(Network.TESTNET, order)).value
        val again = partner.createOrder(Network.TESTNET, order)
        assertEquals(PartnerReply.Refused(PartnerRefusal.OTHER), again, "a price makes one order")
        return made
    }

    private suspend fun statusAfter(order: PartnerOrder, seconds: Long): PartnerOrderStatus? {
        now = now.plusSeconds(seconds)
        return partner.order(Network.TESTNET, order.partnerOrderId).getOrNull()?.status
    }

    @Test
    fun `it is on the testnet only, with our own USDC`() =
        runTest {
            assertTrue(partner.isAvailable(Network.TESTNET))
            assertFalse(partner.isAvailable(Network.MAINNET))
            assertFalse(LocalPaymentPartner(clock) { _, _ -> null }.isAvailable(Network.TESTNET))
        }

    @Test
    fun `either side can be typed, and the fees are inside`() =
        runTest {
            val ten = askFor(PayoutAmount.Pay(Money(10_000_000.toBigInteger(), Asset.USDC)))
            assertEquals(
                128_200,
                partner
                    .quote(Network.TESTNET, ten)
                    .getOrNull()
                    ?.receive
                    ?.amountMinor,
            )
            val shillings = askFor(PayoutAmount.Receive(FiatAmount(128_200, "KES")))
            assertEquals(
                "10000000",
                partner
                    .quote(Network.TESTNET, shillings)
                    .getOrNull()
                    ?.pay
                    ?.amountMinor
                    ?.toString(),
            )
        }

    @Test
    fun `the amount chooses what becomes of the order`() =
        runTest {
            val stories =
                mapOf(
                    1_000L to listOf(PartnerOrderStatus.PAYING_OUT, PartnerOrderStatus.COMPLETED),
                    1_001L to listOf(PartnerOrderStatus.PAYOUT_DELAYED, PartnerOrderStatus.PAYOUT_DELAYED),
                    1_002L to listOf(PartnerOrderStatus.REFUNDING, PartnerOrderStatus.REFUNDED),
                )
            for ((shillings, story) in stories) {
                val order = made(shillings)
                assertEquals(true to "ours-$shillings", order.isQuoteHonoured to order.reference)
                assertTrue(Regex("0x[0-9a-f]{40}").matches(order.depositAddress.orEmpty()))
                assertEquals(PartnerOrderStatus.AWAITING_DEPOSIT, statusAfter(order, 60))
                assertIs<PartnerReply.Accepted<PartnerOrder>>(
                    partner.confirmDeposit(Network.TESTNET, order.partnerOrderId, "0xpaid"),
                )
                assertEquals(PartnerOrderStatus.CHECKING_DEPOSIT, statusAfter(order, 1))
                assertEquals(story, listOf(statusAfter(order, 5), statusAfter(order, 15)))
                val second = partner.confirmDeposit(Network.TESTNET, order.partnerOrderId, "0xpaid")
                assertEquals(PartnerReply.Refused(PartnerRefusal.WRONG_STATE), second)
                if (shillings == 1_001L) assertEquals(PartnerOrderStatus.COMPLETED, statusAfter(order, 100))
            }
            assertEquals(PartnerOrderStatus.EXPIRED, statusAfter(made(1_003), 0))
            assertEquals(PartnerOrderStatus.EXPIRED, statusAfter(made(1_000), Duration.ofHours(1).toSeconds()))
        }
}
