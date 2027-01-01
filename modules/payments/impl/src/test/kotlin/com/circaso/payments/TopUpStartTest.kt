package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpOrder
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpCharge
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.support.TopUpActions
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who may top up, the price, and making the order: once, and only payable when it is exactly what was accepted. */
class TopUpStartTest {
    private val h = TopUpHarness()

    @BeforeTest
    fun prepare() = runBlocking { h.reset() }

    private fun errorOf(result: Resource<*>) = assertIs<Resource.Error>(result).error

    private suspend fun startError() = errorOf(h.start(h.startOf(h.quoted().quoteId)))

    // ---- who ---------------------------------------------------------------------------------------------------------

    @Test
    fun `while the switch is off nobody is let in and the partner is asked nothing`() =
        runBlocking<Unit> {
            h.allow(3, OnRampState.OFF)

            assertEquals(PaymentsError.Unavailable, errorOf(h.price(h.ask())))
            assertNull(h.offer(h.person, TopUpHarness.NETWORK))
            h.allow(3, OnRampState.PREVIEW)
            assertEquals(PaymentsError.Unavailable, errorOf(h.price(h.ask())), "not on the list")
            h.allow(3, OnRampState.ON, emptyList())
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())), "no partner")
            val offer = assertNotNull(h.offer(h.person, TopUpHarness.NETWORK), "still not a merchant's customer")
            assertEquals(listOf(null, null, false), listOf(offer.partnerName, offer.limits, offer.canBuy))
            assertTrue(h.partner.reads.isEmpty() && h.partner.posts.isEmpty())
        }

    @Test
    fun `only words for topping up open it, and unapproved ones to the preview list alone`() =
        runBlocking<Unit> {
            suspend fun canBuy() = assertNotNull(h.offer(h.person, TopUpHarness.NETWORK)).canBuy

            for (name in listOf("draft", "cash-only")) {
                h.allow(3, OnRampState.ON, listOf(name))
                assertFalse(canBuy(), name)
                assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())), name)
            }
            assertTrue(h.partner.reads.isEmpty() && h.partner.posts.isEmpty(), "nobody there is asked anything")

            h.allow(3, OnRampState.ON, listOf("draft", "acme"))
            assertEquals("The acme", h.quoted().partnerName, "the next one that is ready")

            h.previewed(h.person)
            h.allow(3, OnRampState.PREVIEW, listOf("draft"))
            assertTrue(canBuy())
            assertEquals("The draft", h.quoted().partnerName)
        }

    @Test
    fun `a price given in preview makes no order once the words are open to nobody`() =
        runBlocking<Unit> {
            h.previewed(h.person)
            h.allow(3, OnRampState.PREVIEW, listOf("draft"))
            val quote = h.quoted()
            h.allow(3, OnRampState.ON, listOf("draft"))
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.start(h.startOf(quote.quoteId))))
            assertEquals(0, h.partner.posted("create"))
        }

    @Test
    fun `everything that can't be answered is a no`() =
        runBlocking<Unit> {
            h.policy.standing = CashOutStanding.BLOCKED
            assertEquals(PaymentsError.Blocked, errorOf(h.price(h.ask())))
            h.policy.standing = CashOutStanding.KYC_REQUIRED
            assertEquals(PaymentsError.KycRequired, errorOf(h.price(h.ask())))
            h.policy.standing = CashOutStanding.CLEAR

            h.boundKyc = null
            assertEquals(PaymentsError.Unavailable, errorOf(h.price(h.ask())), "nobody to ask about identity")
            assertEquals(false, h.offer(h.person, TopUpHarness.NETWORK)?.canBuy, "so the app doesn't offer it")
            h.boundKyc = h.kyc
            h.kyc.deciding = { error("down") }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())))
            h.partner.pricing = { Resource.success(withoutUsd(it.amount)) }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())), "no dollar figures to ask with")
        }

    private fun withoutUsd(amount: TopUpAmount) = h.quoteFor(amount).let { it.copy(depositUsd = null) }

    @Test
    fun `the partner's identity check decides at the price and again at the order`() =
        runBlocking<Unit> {
            val expected =
                listOf(
                    PartnerKycDecision(PartnerKycAnswer.NEEDS_PAGE) to PaymentsError.PartnerKycRequired,
                    PartnerKycDecision(PartnerKycAnswer.PENDING) to PaymentsError.PartnerKycRequired,
                    PartnerKycDecision(PartnerKycAnswer.CANT_SAY) to PaymentsError.PartnerUnavailable,
                    refused(PartnerKycReason.CLOSED) to PaymentsError.PartnerUnavailable,
                    refused(PartnerKycReason.LIMIT_REACHED) to PaymentsError.PartnerKycRefused,
                    refused(PartnerKycReason.UNDER_REVIEW) to PaymentsError.PartnerKycRefused,
                    refused(PartnerKycReason.IDENTITY_REQUIRED) to PaymentsError.KycRequired,
                    refused(PartnerKycReason.BLOCKED) to PaymentsError.Blocked,
                )
            val quote = h.quoted()
            for ((decision, error) in expected) {
                h.kyc.deciding = { decision }
                assertEquals(error, errorOf(h.price(h.ask())), "$decision")
                assertEquals(error, errorOf(h.start(h.startOf(quote.quoteId))), "$decision")
            }
            assertTrue(h.partner.posts.isEmpty())
            val asked = h.kyc.asked.first()
            assertEquals("10.13" to "9.98", asked.depositUsd.toPlainString() to asked.payoutUsd.toPlainString())

            h.kyc.deciding = { PartnerKycDecision(PartnerKycAnswer.NOT_NEEDED) }
            assertNotNull(h.start(h.startOf(quote.quoteId)).getOrNull(), "a partner that asks nothing lets them in")
        }

    private fun refused(reason: PartnerKycReason) = PartnerKycDecision(PartnerKycAnswer.REFUSED, reason)

    @Test
    fun `the payer is the account's own number and the USDC goes to the person's own wallet`() =
        runBlocking<Unit> {
            h.phones.numbers.clear()
            assertEquals(PaymentsError.PhoneUnsupported, errorOf(h.price(h.ask())))
            h.phones.numbers[h.person] = checkNotNull(PhoneNumber.parse("+254733123456"))
            assertEquals(PaymentsError.PhoneUnsupported, errorOf(h.price(h.ask())), "not Safaricom")
            h.phones.numbers[h.person] = CashOutHarness.PHONE
            h.wallets.addresses.clear()
            assertEquals(PaymentsError.WalletRequired, errorOf(h.price(h.ask())))
            h.wallets.addresses[h.person] = TopUpHarness.ADDRESS

            val order = h.opened()

            val asked = h.partner.created.single()
            assertEquals(CashOutHarness.PHONE, asked.payer)
            assertEquals(TopUpHarness.ADDRESS, asked.customer.walletAddress)
            assertEquals(order.orderId.toString(), asked.reference)
            assertFalse("12345678" in order.maskedPayer, "only the masked number is kept")
        }

    // ---- the price -----------------------------------------------------------------------------------------------------

    @Test
    fun `a price answers the side that was typed, inside the live limits`() =
        runBlocking<Unit> {
            val pay = h.quoted()
            assertEquals(TopUpHarness.PAY to TopUpHarness.RECEIVE, pay.pay to pay.receive)
            val coin = h.price(h.ask(TopUpAmount.Receive(FakePaymentPartner.usdc(5_000_000)))).getOrNull()
            assertEquals(FakePaymentPartner.usdc(5_000_000), coin?.receive)

            for (minor in listOf(19_900L, 6_000_100L)) {
                val asked = h.ask(TopUpAmount.Pay(FakePaymentPartner.kes(minor)))
                assertIs<PaymentsError.TopUpLimitExceeded>(errorOf(h.price(asked)))
            }
            val cents = h.ask(TopUpAmount.Pay(FakePaymentPartner.kes(130_050)))
            assertEquals(PaymentsError.AmountInvalid, errorOf(h.price(cents)), "M-Pesa carries whole shillings")
        }

    @Test
    fun `a price for something else, in cents or that asks for a one-time code isn't shown`() =
        runBlocking<Unit> {
            h.partner.pricing = { Resource.success(h.quoteFor(TopUpAmount.Pay(FakePaymentPartner.kes(131_000)))) }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())))
            h.partner.pricing = { Resource.success(h.quoteFor(it.amount).copy(pay = FakePaymentPartner.kes(130_001))) }
            val coin = h.ask(TopUpAmount.Receive(TopUpHarness.RECEIVE))
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(coin)))
            h.partner.pricing =
                { Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.ONE_TIME_CODE)) }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())))
            assertTrue("one-time-code acme TESTNET" in h.alerts.lines)
        }

    @Test
    fun `a route the partner keeps closed to us is no price, and staff are told that reason`() =
        runBlocking<Unit> {
            val closed = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.ROUTE_CLOSED_TO_US))
            h.partner.pricing = { closed }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())))
            assertEquals(1, h.alerts.lines.count { it == "route-closed acme TESTNET" }, "said by the quote")

            h.clock.pass(Duration.ofMinutes(2))
            h.partner.limits = closed
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())))
            assertEquals(2, h.alerts.lines.count { it == "route-closed acme TESTNET" }, "and by the limits")
        }

    @Test
    fun `a partner whose USDC isn't ours is never asked for a price`() =
        runBlocking<Unit> {
            h.contract = "0xBad0000000000000000000000000000000000000"

            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.price(h.ask())))
            assertFalse("quote" in h.partner.reads)
        }

    // ---- making it -----------------------------------------------------------------------------------------------------

    @Test
    fun `an order is made once for a price, whoever asks again and however many at once`() =
        runBlocking<Unit> {
            val quote = h.quoted()
            val answers = (1..8).map { async { h.start(h.startOf(quote.quoteId)) } }.awaitAll()

            assertEquals(1, h.partner.posted("create"))
            assertEquals(1, answers.mapNotNull { it.getOrNull()?.orderId }.distinct().size)
            assertNotNull(h.start(h.startOf(quote.quoteId)).getOrNull())
            assertEquals(1, h.partner.posted("create"))
            assertEquals(2, h.allowed(), "one of the allowed orders is spent")
            assertEquals(PaymentsError.QuoteNotFound, errorOf(h.start(h.startOf(quote.quoteId, UserId.new()))))
        }

    @Test
    fun `a second order has to wait for the first, in both directions`() =
        runBlocking<Unit> {
            val quotes = listOf(h.quoted(), h.quoted())
            quotes.map { async { h.start(h.startOf(it.quoteId)) } }.awaitAll()
            assertEquals(1, h.partner.posted("create"))
            assertEquals(h.only().orderId, h.cashOuts.openIdOf(h.person))
            assertNull(h.cashOuts.openOf(h.person), "it isn't a cash-out")
            assertNull(h.cashOuts.find(h.only().orderId))
            assertTrue(h.cashOuts.due(h.clock.now.plusSeconds(3600), 10).isEmpty())
            assertEquals(PaymentsError.OrderInProgress, startError())
        }

    @Test
    fun `an order in the ramp keeps a top-up from starting, and staff's allowance ends at nothing`() =
        runBlocking<Unit> {
            h.policy.hasOther = true
            assertEquals(PaymentsError.OrderInProgress, startError())
            h.policy.hasOther = false
            val quote = h.quoted()
            h.allow(0)
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(h.start(h.startOf(quote.quoteId))))
            assertNull(h.orders.byQuote(quote.quoteId), "nothing is left behind")
            assertTrue(h.partner.posts.isEmpty())
        }

    @Test
    fun `a price that ran out, or a cash-out's, makes no order`() =
        runBlocking<Unit> {
            val quote = h.quoted()
            assertNull(h.cashOutPrices.find(quote.quoteId), "a top-up's price never starts a cash-out")
            h.clock.pass(Duration.ofSeconds(61))
            assertEquals(PaymentsError.QuoteExpired, errorOf(h.start(h.startOf(quote.quoteId))))
            assertTrue(h.partner.posts.isEmpty())
        }

    @Test
    fun `an answer that differs in anything is never payable and is cancelled once`() =
        runBlocking<Unit> {
            val other = "0xBad0000000000000000000000000000000000000"
            val changes =
                mapOf<String, (TopUpOrder) -> TopUpOrder>(
                    "quote" to { it.copy(isQuoteHonoured = false) },
                    "pay" to { it.copy(pay = FakePaymentPartner.kes(140_000)) },
                    "receive" to { it.copy(receive = FakePaymentPartner.usdc(9_000_000)) },
                    "prompt_amount" to { it.copy(promptAmount = FakePaymentPartner.kes(140_000)) },
                    "money" to { it.copy(isOtherMoney = true, pay = null, receive = null) },
                    "contract" to { it.copy(tokenAddress = other) },
                    "wallet" to { it.copy(walletAddress = other) },
                    "reference" to { it.copy(reference = "somebody-else") },
                    "transfer_type" to { it.copy(prompt = null) },
                    "no_deadline" to { it.copy(expiresAt = null) },
                )
            for ((detail, change) in changes) {
                h.reset()
                h.allow(3)
                h.partner.posts.clear()
                val sound = h.partner.creating
                h.partner.creating = { asked ->
                    val answer = change((sound(asked) as PartnerReply.Accepted).value)
                    h.partner.found = Resource.success(answer.copy(isQuoteHonoured = null))
                    PartnerReply.Accepted(answer)
                }

                val quoteId = h.quoted().quoteId
                val answer = assertNotNull(h.start(h.startOf(quoteId)).getOrNull(), "the partner made one: $detail")
                assertEquals("FAILED" to "UNKNOWN", answer.state to answer.charge, detail)
                assertFalse(answer.actions.sendPrompt || answer.actions.confirm, detail)
                assertEquals(answer.orderId, h.start(h.startOf(quoteId)).getOrNull()?.orderId, "the same order again")

                val order = h.only()
                assertEquals(TopUpState.FAILED, order.state, detail)
                assertNotNull(order.partnerOrderId, "staff can find it")
                assertTrue("top-up ANSWER_REFUSED $detail" in h.alerts.lines, "$detail in ${h.alerts.lines}")
                assertEquals(listOf("create", "cancel"), h.partner.posts.toList(), detail)
                assertIs<Resource.Error>(h.prompt(h.person, order.orderId.value), detail)
                repeat(5) { h.later(Duration.ofMinutes(1)) }
                assertEquals(listOf("create", "cancel"), h.partner.posts.toList(), detail)
                assertNull(h.cashOuts.openIdOf(h.person), "they may start again")
            }
        }

    @Test
    fun `a refused create, and one that never left, end the order as never started`() =
        runBlocking<Unit> {
            h.partner.creating = { PartnerReply.Refused(PartnerRefusal.OTHER) }
            assertEquals(PaymentsError.PartnerUnavailable, startError())
            h.partner.creating = { PartnerReply.NotSent }
            assertEquals(PaymentsError.PartnerUnavailable, startError())

            for (order in h.orders.page(TopUpHarness.NETWORK, emptySet(), false, 10, null)) {
                assertEquals(TopUpState.FAILED to TopUpReason.NOT_STARTED, order.state to order.failureReason)
                assertEquals("NONE", h.view(order).charge, "the partner has nothing that could charge")
            }
            assertNull(h.unsettled(h.person, TopUpHarness.NETWORK))
            h.later(Duration.ofDays(1))
            assertEquals(2, h.partner.posted("create"))
        }

    @Test
    fun `an order given up as never started isn't called uncharged while its create may still arrive`() =
        runBlocking<Unit> {
            h.partner.creating = { PartnerReply.NotSent }
            startError()
            val order = h.only()
            val key = PartnerCallKey(order.orderId, CallKind.CREATE_TOP_UP, "acme", order.network, null)
            val onItsWay = PartnerCall.claim(key, h.clock.now)

            assertEquals("NONE", h.view(order).charge, "it never left")
            assertEquals(TopUpCharge.UNKNOWN, TopUpActions.chargeOf(order, listOf(onItsWay)))
        }

    // ---- an answer that was lost ---------------------------------------------------------------------------------------

    @Test
    fun `a lost answer keeps the place, and the order is found again by its reference`() =
        runBlocking<Unit> {
            val sound = h.partner.creating
            h.partner.creating = { asked ->
                sound(asked)
                PartnerReply.Unknown
            }
            val view = assertNotNull(h.start(h.startOf(h.quoted().quoteId)).getOrNull())
            assertEquals("CREATING", view.state)
            assertEquals("UNKNOWN", view.charge)
            assertFalse(view.actions.sendPrompt)
            assertEquals(PaymentsError.OrderInProgress, startError())

            h.later(Duration.ofSeconds(10))

            assertEquals(TopUpState.AWAITING_PAYMENT, h.only().state)
            assertTrue(h.view(h.only()).actions.sendPrompt)
            assertEquals(1, h.partner.posted("create"))
            assertEquals(CallOutcome.ACCEPTED, h.callRows.find(h.only().orderId, CallKind.CREATE_TOP_UP)?.outcome)
        }

    @Test
    fun `a prompt of a lost order found late has its time before another is offered`() =
        runBlocking<Unit> {
            promptsAtOnce()
            val sound = h.partner.creating
            h.partner.creating = { asked ->
                sound(asked)
                h.says { it.copy(prompt = promptOf(1, nextAt = h.clock.now.minusSeconds(1))) }
                PartnerReply.Unknown
            }
            h.start(h.startOf(h.quoted().quoteId))
            h.later(Duration.ofSeconds(10))

            val order = h.only()
            val found = h.view(order).actions
            assertEquals(h.clock.now.plusSeconds(60), found.confirmAt)
            assertEquals(found.confirmAt, found.sendAgainAt)
            assertFalse(found.sendAgain || found.confirm)
            assertEquals(PaymentsError.PromptNotAvailable, errorOf(h.prompt(h.person, order.orderId.value)))

            h.clock.pass(Duration.ofSeconds(60))
            assertTrue(h.view(order).actions.let { it.sendAgain && it.confirm })
            assertEquals(0, h.partner.posted("prompt"))
        }

    /** A partner that has the M-Pesa request sent by itself, as it makes the order. */
    private fun promptsAtOnce() {
        h.partner.creating = { asked ->
            val made = h.made(asked.reference).copy(prompt = promptOf(1, nextAt = h.clock.now.plusSeconds(90)))
            h.partner.found = Resource.success(made.copy(isQuoteHonoured = null))
            PartnerReply.Accepted(made)
        }
    }

    /** The person can say they paid, once and after the prompt's time, and is reminded; we asked for no prompt. */
    private suspend fun assertPayable(order: TopUp) {
        val actions = h.view(order).actions
        assertEquals(h.clock.now.plusSeconds(60), actions.confirmAt)
        assertFalse(actions.sendPrompt || actions.sendAgain || actions.confirm)

        h.later(Duration.ofMinutes(28))
        h.later(Duration.ofSeconds(30))
        assertEquals(listOf(order.orderId.value), h.reminded.map { it.orderId })
        repeat(2) { assertNotNull(h.confirm(h.person, order.orderId.value).getOrNull()) }
        assertEquals(TopUpState.CHECKING, h.row(order).state)
        assertEquals(listOf("create", "confirm"), h.partner.posts.toList())
    }

    @Test
    fun `a prompt the partner sent as it made the order can be paid, said and reminded of`() =
        runBlocking<Unit> {
            promptsAtOnce()
            assertPayable(h.opened())
        }

    @Test
    fun `so can one of an order whose answer was lost and that is found again`() =
        runBlocking<Unit> {
            promptsAtOnce()
            val sound = h.partner.creating
            h.partner.creating = { asked ->
                sound(asked)
                PartnerReply.Unknown
            }
            h.start(h.startOf(h.quoted().quoteId))
            h.later(Duration.ofSeconds(10))
            assertEquals(TopUpState.AWAITING_PAYMENT, h.only().state)
            assertPayable(h.only())
        }

    @Test
    fun `an order the partner keeps not having ends after a while, and is cancelled should it turn up`() =
        runBlocking<Unit> {
            h.partner.creating = { PartnerReply.Unknown }
            val view = assertNotNull(h.start(h.startOf(h.quoted().quoteId)).getOrNull())
            repeat(5) { h.later(Duration.ofMinutes(1)) }
            assertEquals(TopUpState.CREATING, h.row(view.orderId).state, "an early none proves nothing")
            repeat(6) { h.later(Duration.ofMinutes(1)) }

            val order = h.row(view.orderId)
            assertEquals(TopUpState.FAILED to TopUpReason.PARTNER_MISSING, order.state to order.failureReason)
            assertEquals("UNKNOWN", h.view(order).charge, "never said to be uncharged")
            assertNull(h.cashOuts.openIdOf(h.person))

            h.partner.found = Resource.success(h.made(order.orderId.toString()).copy(isQuoteHonoured = null))
            h.later(Duration.ofMinutes(1))

            assertEquals(TopUpState.FAILED, h.row(order).state)
            assertEquals(listOf("create", "cancel"), h.partner.posts.toList())
        }

    @Test
    fun `a stranger's order is never taken for ours`() =
        runBlocking<Unit> {
            h.partner.creating = { PartnerReply.Unknown }
            val view = assertNotNull(h.start(h.startOf(h.quoted().quoteId)).getOrNull())
            h.partner.found = Resource.success(h.made("other").copy(reference = null))

            h.later(Duration.ofSeconds(10))

            assertEquals(TopUpState.CREATING, h.row(view.orderId).state)
            assertNull(h.row(view.orderId).partnerOrderId)
        }

    @Test
    fun `a server that stops in the middle of the create leaves an order that is read, never made again`() =
        runBlocking<Unit> {
            h.partner.creating = { asked ->
                h.partner.found = Resource.success(h.made(asked.reference).copy(isQuoteHonoured = null))
                throw OutOfMemoryError("the server stops here")
            }
            runCatching { h.start(h.startOf(h.quoted().quoteId)) }
            assertEquals(TopUpState.CREATING, h.only().state)
            assertEquals(CallOutcome.SENDING, h.callRows.find(h.only().orderId, CallKind.CREATE_TOP_UP)?.outcome)

            h.later(Duration.ofSeconds(30))
            assertEquals(TopUpState.CREATING, h.only().state, "its sender may still be there")
            h.later(Duration.ofMinutes(2))

            assertEquals(TopUpState.AWAITING_PAYMENT, h.only().state)
            assertEquals(1, h.partner.posted("create"))
        }

    @Test
    fun `an order already paid when it is found again is believed, whatever state it was given up in`() =
        runBlocking<Unit> {
            h.partner.creating = { PartnerReply.Unknown }
            val view = assertNotNull(h.start(h.startOf(h.quoted().quoteId)).getOrNull())
            repeat(11) { h.later(Duration.ofMinutes(1)) }
            assertEquals(TopUpState.FAILED, h.row(view.orderId).state)
            val paid = h.made(view.orderId.toString()).copy(status = PartnerOrderStatus.PAYING_OUT)
            h.partner.found = Resource.success(paid.copy(isQuoteHonoured = null))

            h.later(Duration.ofMinutes(1))

            assertEquals(TopUpState.PAID, h.row(view.orderId).state)
            assertEquals("CHARGED", h.view(h.row(view.orderId)).charge)
            assertEquals(0, h.partner.posted("cancel"))
        }
}
