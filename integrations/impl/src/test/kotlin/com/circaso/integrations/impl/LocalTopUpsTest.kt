package com.circaso.integrations.impl

import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.impl.dev.LocalPaymentPartner
import com.circaso.shared.FiatAmount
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The local partner's way in: a top-up's whole story on a developer's machine. */
class LocalTopUpsTest {
    private var now: Instant = Instant.parse("2027-01-01T09:00:00Z")
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        }
    private val net = Network.TESTNET
    private val partner =
        LocalPaymentPartner(clock) { _, chain -> "0x036C".takeIf { chain == "BASE-SEPOLIA" } }.topUps

    private fun value(reply: PartnerReply<TopUpOrder>) = assertIs<PartnerReply.Accepted<TopUpOrder>>(reply).value

    private suspend fun made(shillings: Long): TopUpOrder {
        val route = assertNotNull(partner.routes(net).getOrNull()).single()
        val ask = TopUpAsk(route, TopUpAmount.Pay(FiatAmount.ofWholeUnits(shillings, "KES")))
        val quote = assertNotNull(partner.quote(net, ask).getOrNull())
        val phone = PhoneNumber.parse("+254712345678")!!
        val customer = PartnerCustomer("a@example.com", "KE", "203.0.113.9", "0x1")
        val order = NewTopUpOrder("ours-$shillings", quote, ask, phone, customer)
        val made = value(partner.create(net, order))
        assertIs<PartnerReply.Refused>(partner.create(net, order), "a price makes one order")
        assertEquals(listOf(quote.pay, quote.pay, "0x1"), listOf(made.pay, made.promptAmount, made.walletAddress))
        return made
    }

    private suspend fun statusOf(order: TopUpOrder): PartnerOrderStatus =
        assertNotNull(partner.order(net, order.partnerOrderId).getOrNull()).status

    private suspend fun statusAfter(order: TopUpOrder, time: Duration): PartnerOrderStatus {
        now = now.plus(time)
        return statusOf(order)
    }

    @Test
    fun `a prompt, I've paid, and the USDC is sent`() =
        runTest {
            val order = made(650)
            assertEquals(0, order.prompt?.attempts)
            assertEquals(1, value(partner.prompt(net, order.partnerOrderId)).prompt?.attempts)
            assertEquals(PartnerOrderStatus.AWAITING_DEPOSIT, statusAfter(order, Duration.ofSeconds(20)))
            partner.confirm(net, order.partnerOrderId)
            assertEquals(PartnerOrderStatus.CHECKING_DEPOSIT, statusOf(order))
            assertIs<PartnerReply.Refused>(partner.confirm(net, order.partnerOrderId))
            assertEquals(PartnerOrderStatus.PAYING_OUT, statusAfter(order, Duration.ofSeconds(6)))
            assertEquals(PartnerOrderStatus.COMPLETED, statusAfter(order, Duration.ofSeconds(10)))
            assertNotNull(partner.orderByReference(net, "ours-650").getOrNull()?.payoutTxHash)
            assertNull(partner.orderByReference(net, "another").getOrNull())
        }

    @Test
    fun `its amount chooses a delay, a refund or a payment that never arrives`() =
        runTest {
            val stories =
                mapOf(
                    701L to listOf(PartnerOrderStatus.PAYOUT_DELAYED, PartnerOrderStatus.COMPLETED),
                    702L to listOf(PartnerOrderStatus.REFUNDING, PartnerOrderStatus.REFUNDED),
                    703L to listOf(PartnerOrderStatus.CHECKING_DEPOSIT, PartnerOrderStatus.EXPIRED),
                )
            for ((shillings, story) in stories) {
                val order = made(shillings)
                partner.confirm(net, order.partnerOrderId)
                val seen = listOf(6L, 300L).map { statusAfter(order, Duration.ofSeconds(it)) }
                assertEquals(story, seen, "$shillings")
            }
        }

    @Test
    fun `one prompt too many ends the order, and so does a cancel`() =
        runTest {
            val order = made(650)
            repeat(3) { value(partner.prompt(net, order.partnerOrderId)) }
            assertEquals(PartnerOrderStatus.CANCELLED, value(partner.prompt(net, order.partnerOrderId)).status)
            val other = made(660)
            assertEquals(PartnerOrderStatus.CANCELLED, value(partner.cancel(net, other.partnerOrderId)).status)
            assertEquals(PartnerOrderStatus.EXPIRED, statusAfter(made(670), Duration.ofMinutes(5)))
        }
}
