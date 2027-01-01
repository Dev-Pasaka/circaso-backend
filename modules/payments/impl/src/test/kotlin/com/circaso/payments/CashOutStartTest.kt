package com.circaso.payments

import com.circaso.identity.api.AccountStatus
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PayoutDestination
import com.circaso.payments.CashOutHarness.Companion.ADDRESS
import com.circaso.payments.CashOutHarness.Companion.DEPOSIT
import com.circaso.payments.CashOutHarness.Companion.NETWORK
import com.circaso.payments.CashOutHarness.Companion.PAY
import com.circaso.payments.CashOutHarness.Companion.PHONE
import com.circaso.payments.CashOutHarness.Companion.RECEIVE
import com.circaso.payments.api.CashOutAsk
import com.circaso.payments.api.CashOutStanding
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.OffRampState
import com.circaso.shared.DomainError
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Prices and new orders: who gets one, what the partner is asked once, and what is never shown. */
class CashOutStartTest {
    private val harness = CashOutHarness()

    @BeforeTest
    fun clean() = runBlocking { harness.reset() }

    private fun errorOf(result: Resource<*>): DomainError = assertIs<Resource.Error>(result).error

    private suspend fun priced(request: CashOutAsk = harness.request()) = harness.price(request)

    private suspend fun startAgain() = harness.start(harness.startOf(harness.quoted().quoteId))

    // ---- who is on the partner route -------------------------------------------------------------------------

    @Test
    fun `without an open switch and a partner offered here nobody leaves the merchants`() =
        runBlocking {
            assertNotNull(harness.offer(harness.person, NETWORK))
            harness.allow(3, OffRampState.PREVIEW)
            assertNull(harness.offer(harness.person, NETWORK))
            harness.allow(3, OffRampState.ON, emptyList())
            assertNull(harness.offer(harness.person, NETWORK))
            harness.allow(3, OffRampState.ON, listOf("gone"))
            assertNull(harness.offer(harness.person, NETWORK))
            assertEquals(PaymentsError.Unavailable, errorOf(priced()))
        }

    @Test
    fun `switched on, a person is only told they can cash out while an order could really be made`() =
        runBlocking {
            assertNotNull(harness.offer(harness.person, NETWORK)?.limits)
            harness.allow(0)
            assertNull(harness.offer(harness.person, NETWORK)?.limits, "no order left to allow")
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(priced()))
            harness.allow(3)
            harness.partner.limits = Resource.error(IntegrationError.Unavailable("acme"))
            harness.clock.pass(Duration.ofMinutes(1))
            assertNull(harness.offer(harness.person, NETWORK)?.limits, "the partner is down")
        }

    @Test
    fun `the offer says what the person still has to do`() =
        runBlocking {
            val newcomer = UserId.new()
            harness.emails.email = null
            val offer = assertNotNull(harness.offer(newcomer, NETWORK))
            assertEquals(
                Triple(true, "acme-v1", false),
                Triple(offer.isConsentRequired, offer.consentVersion, offer.isEmailConfirmed),
            )
            assertEquals(PaymentsError.ConsentOutdated, errorOf(harness.agree(newcomer, NETWORK, "acme-v0")))
            val agreedAt = harness.agree(newcomer, NETWORK, "acme-v1").getOrNull()?.agreedAt
            harness.clock.pass(Duration.ofMinutes(1))
            val again = harness.agree(newcomer, NETWORK, "acme-v1").getOrNull()?.agreedAt
            assertEquals(agreedAt, again, "the first time stays")
            assertEquals(false, harness.offer(newcomer, NETWORK)?.isConsentRequired)
        }

    @Test
    fun `of two partners the one whose wording was on the screen is agreed to, however often and in what order`() =
        runBlocking {
            val newcomer = UserId.new()
            harness.allow(3, names = listOf("acme", "zeta"))
            val shown = assertNotNull(harness.consent(newcomer, NETWORK).getOrNull())
            assertEquals("The acme" to null, shown.partnerName to shown.agreedAt)

            // Staff put the other one first while the wording is on the screen.
            harness.allow(3, names = listOf("zeta", "acme"))
            val first = assertNotNull(harness.agree(newcomer, NETWORK, shown.version).getOrNull())
            harness.clock.pass(Duration.ofMinutes(1))
            val repeated = assertNotNull(harness.agree(newcomer, NETWORK, shown.version).getOrNull())
            assertEquals("The acme", first.partnerName)
            assertEquals(first, repeated, "the same answer, with the first time")
            assertNotNull(harness.consents.find(newcomer, "acme", "acme-v1"))
            assertNull(harness.consents.find(newcomer, "zeta", "zeta-v1"), "nobody showed them this one")

            assertEquals("zeta-v1", harness.consent(newcomer, NETWORK).getOrNull()?.version, "it is next")
            assertEquals(true, harness.offer(newcomer, NETWORK)?.isConsentRequired)
        }

    @Test
    fun `a version nobody offered has, or no longer has, is outdated and records nothing`() =
        runBlocking {
            val newcomer = UserId.new()
            harness.allow(3, names = listOf("zeta"))
            for (version in listOf("acme-v1", "zeta-v0", "v1", "")) {
                assertEquals(PaymentsError.ConsentOutdated, errorOf(harness.agree(newcomer, NETWORK, version)), version)
            }
            assertNull(harness.consents.find(newcomer, "acme", "acme-v1"))
            assertEquals(true, harness.offer(newcomer, NETWORK)?.isConsentRequired)
        }

    @Test
    fun `a partner that says nothing holds nobody up, and is asked again only after a while`() =
        runBlocking {
            val answer = CompletableDeferred<Unit>()
            harness.partner.stalled = answer
            assertNull(withTimeout(PATIENT) { harness.offer(harness.person, NETWORK) }?.limits)
            val asked = harness.partner.reads.size
            assertNull(harness.offer(harness.person, NETWORK)?.limits)
            harness.clock.pass(Duration.ofSeconds(15))
            assertNull(withTimeout(PATIENT) { harness.offer(harness.person, NETWORK) }?.limits)
            assertEquals(asked, harness.partner.reads.size, "it still has the first question")

            // Slow isn't gone: once it has answered, the next person sees it.
            answer.complete(Unit)
            withTimeout(PATIENT) { while (harness.offer(harness.person, NETWORK)?.limits == null) delay(10) }
        }

    @Test
    fun `a partner that failed isn't asked for its limits by everybody who looks`() =
        runBlocking<Unit> {
            harness.partner.limits = Resource.error(IntegrationError.Unavailable("acme"))
            repeat(3) { assertNull(harness.offer(harness.person, NETWORK)?.limits) }
            assertEquals(1, harness.partner.reads.count { it.startsWith("limits") })
            harness.partner.limits = Resource.success(FakePaymentPartner.limits())
            harness.clock.pass(Duration.ofSeconds(15))
            assertNotNull(harness.offer(harness.person, NETWORK)?.limits)
        }

    @Test
    fun `a first partner that says nothing doesn't hide the next one's limits`() =
        runBlocking<Unit> {
            harness.allow(3, names = listOf("acme", "zeta"))
            harness.other.routes = Resource.success(listOf(FakePaymentPartner.route(CashOutHarness.CHAIN)))
            harness.other.limits = Resource.success(FakePaymentPartner.limits(receiveMax = 700_000))
            val answer = CompletableDeferred<Unit>()
            harness.partner.stalled = answer
            repeat(3) {
                val limits = withTimeout(PATIENT) { harness.offer(harness.person, NETWORK) }?.limits
                assertEquals(FakePaymentPartner.kes(700_000), limits?.receiveMax)
            }
            // Slow isn't gone: once it has answered it is first again, as staff want it.
            answer.complete(Unit)
            withTimeout(PATIENT) {
                while (harness.offer(harness.person, NETWORK)?.limits?.receiveMax !=
                    FakePaymentPartner.limits().receiveMax
                ) {
                    delay(10)
                }
            }
        }

    // ---- prices ----------------------------------------------------------------------------------------------

    /** Prices the ask at [pay] USDC millionths and [receive] cents, keeping the side that was typed. */
    private suspend fun pricedAt(
        ask: CashOutAsk,
        pay: Long,
        receive: Long,
    ): Resource<*> {
        val honest = harness.partner.pricing
        harness.partner.pricing = {
            val quote = checkNotNull(honest(it).getOrNull())
            Resource.success(
                quote.copy(pay = FakePaymentPartner.usdc(pay), receive = FakePaymentPartner.kes(receive)),
            )
        }
        return priced(ask).also { harness.partner.pricing = honest }
    }

    @Test
    fun `a price that asks for a one-time code is no price, and staff are told why`() =
        runBlocking<Unit> {
            harness.partner.pricing =
                { Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.ONE_TIME_CODE)) }

            assertEquals(PaymentsError.PartnerUnavailable, errorOf(harness.price(harness.request())))

            assertEquals(listOf("one-time-code acme TESTNET"), harness.alerts.lines.toList())
        }

    @Test
    fun `a price outside the partner's limits on the side nobody typed is refused with those limits`() =
        runBlocking<Unit> {
            // 1 to 400 USDC and KES 100 to 50,000.
            val typed = harness.request()
            for (pay in listOf(907_693L, 999_999L, 400_000_001L)) {
                val error = assertIs<PaymentsError.LimitExceeded>(errorOf(pricedAt(typed, pay, 129_000)), "$pay")
                assertTrue("1 USDC to 400 USDC" in error.message, error.message)
            }
            for (pay in listOf(1_000_000L, 400_000_000L)) {
                assertIs<Resource.Success<*>>(pricedAt(typed, pay, 129_000), "$pay")
            }
            val inUsdc = typed.copy(receive = null, pay = PAY)
            for (receive in listOf(9_999L, 5_000_001L)) {
                val error = errorOf(pricedAt(inUsdc, 10_000_000, receive))
                assertTrue("KES 100 to KES 50000" in assertIs<PaymentsError.LimitExceeded>(error).message)
            }
            // The limits' step is about what a person types, not about what a price comes to.
            assertIs<Resource.Success<*>>(pricedAt(inUsdc, 10_000_000, 129_050))
        }

    @Test
    fun `a price keeps the side that was typed, lasts a minute at most and shares nobody's details`() =
        runBlocking {
            harness.emails.email = null
            val quote = harness.quoted()
            assertEquals(PAY to RECEIVE, quote.pay to quote.receive)
            assertEquals(harness.clock.now.plusSeconds(60), quote.expiresAt)
            assertTrue(harness.partner.posts.isEmpty())

            val dearer = FakePaymentPartner.kes(130_000)
            val honest = harness.partner.pricing
            harness.partner.pricing =
                { ask -> Resource.success(checkNotNull(honest(ask).getOrNull()).copy(receive = dearer)) }
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(priced()))
            assertTrue(
                harness.alerts.lines
                    .last()
                    .startsWith("stuck price at acme"),
            )
        }

    @Test
    fun `a price needs a whole amount, our chain and the person's own Safaricom number`() =
        runBlocking<Unit> {
            val asked = harness.request()

            suspend fun error(change: CashOutAsk) = errorOf(priced(change))

            fun with(
                receive: Long = 129_000,
                chain: String = CashOutHarness.CHAIN,
                phone: PhoneNumber? = PHONE,
            ) = CashOutAsk(asked.userId, NETWORK, chain, FakePaymentPartner.kes(receive), null, phone)

            assertEquals(PaymentsError.AmountInvalid, error(with(receive = 129_050)))
            assertEquals(PaymentsError.ChainUnsupported, error(with(chain = "BASE")))
            assertEquals(PaymentsError.PhoneUnsupported, error(with(phone = null)))
            assertEquals(PaymentsError.PhoneUnsupported, error(with(phone = PhoneNumber.parse("+254733345678"))))
            assertEquals(PaymentsError.PhoneNotYours, error(with(phone = PhoneNumber.parse("+254722345678"))))
            assertIs<PaymentsError.LimitExceeded>(error(with(receive = 9_000_000)))
            assertTrue(harness.partner.reads.none { it.startsWith("quote") }, "none of these reached the partner")

            harness.partner.pricing = { Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.BELOW_MINIMUM)) }
            assertIs<PaymentsError.LimitExceeded>(error(with()))
        }

    @Test
    fun `nobody blocked, unverified, suspended or already busy starts`() =
        runBlocking {
            val quote = harness.quoted()
            val start = harness.startOf(quote.quoteId)
            harness.policy.standing = CashOutStanding.BLOCKED
            assertEquals(PaymentsError.Blocked, errorOf(harness.start(start)))
            harness.policy.standing = CashOutStanding.KYC_REQUIRED
            assertEquals(PaymentsError.KycRequired, errorOf(harness.start(start)))
            harness.policy.standing = CashOutStanding.CLEAR
            harness.accounts.status = AccountStatus.SUSPENDED
            assertEquals(PaymentsError.AccountRestricted, errorOf(harness.start(start)))
            harness.accounts.status = AccountStatus.ACTIVE
            harness.policy.hasOther = true
            assertEquals(PaymentsError.OrderInProgress, errorOf(harness.start(start)))
            harness.policy.hasOther = false
            harness.emails.email = null
            assertEquals(PaymentsError.EmailUnconfirmed, errorOf(harness.start(start)))
            harness.emails.email = "person@example.com"
            assertEquals(
                PaymentsError.QuoteNotFound,
                errorOf(harness.start(harness.startOf(quote.quoteId, UserId.new()))),
            )
            harness.clock.pass(Duration.ofSeconds(60))
            assertEquals(PaymentsError.QuoteExpired, errorOf(harness.start(start)))
            assertTrue(harness.partner.posts.isEmpty())
            assertEquals(3, harness.allowed())
        }

    @Test
    fun `nothing is handed over before the person agreed to the wording in force`() =
        runBlocking {
            val other = UserId.new()
            harness.accounts.phones[PHONE] = other
            harness.wallets.addresses[other] = ADDRESS
            val asked = harness.request()
            val quote = priced(CashOutAsk(other, NETWORK, asked.blockchain, RECEIVE, null, PHONE)).getOrNull()
            val start = harness.startOf(assertNotNull(quote).quoteId, other)
            assertEquals(PaymentsError.ConsentRequired, errorOf(harness.start(start)))
            assertTrue(harness.partner.posts.isEmpty())
        }

    // ---- orders ----------------------------------------------------------------------------------------------

    @Test
    fun `an order is made once, with our id, and shows its address only after every check`() =
        runBlocking {
            val quote = harness.quoted()
            val order = assertNotNull(harness.start(harness.startOf(quote.quoteId)).getOrNull())
            assertEquals("AWAITING_TRANSFER" to DEPOSIT, order.state to order.depositAddress)
            assertEquals(harness.clock.now.plus(Duration.ofMinutes(15)), order.payBy)
            assertEquals("+254 7•• ••• 678", order.maskedDestination)

            val asked = harness.partner.created.single()
            assertEquals(order.orderId.toString(), asked.reference)
            assertEquals(PHONE, assertIs<PayoutDestination.MobileMoney>(asked.destination).phone)
            assertEquals(ADDRESS, asked.customer.walletAddress)
            assertEquals("person@example.com" to CashOutHarness.IP, asked.customer.email to asked.customer.ipAddress)
            assertEquals("KE", asked.customer.countryIso)

            val again = harness.start(harness.startOf(quote.quoteId)).getOrNull()
            assertEquals(order.orderId, again?.orderId)
            assertEquals(1, harness.partner.posts.size)
            assertEquals(2, harness.allowed())
            assertEquals(PaymentsError.OrderInProgress, errorOf(startAgain()))
        }

    @Test
    fun `of many presses at once one order is made and one allowance spent`() =
        runBlocking {
            val same = harness.quoted().quoteId
            val quotes = List(3) { harness.quoted().quoteId } + List(5) { same }
            quotes.map { async(Dispatchers.IO) { harness.start(harness.startOf(it)) } }.awaitAll()
            assertEquals(1, harness.partner.posts.size)
            assertEquals(2, harness.allowed())
            assertEquals(1, harness.orders.ofUser(harness.person, NETWORK, 50, null).size)
        }

    @Test
    fun `the last allowed order is the last`() =
        runBlocking {
            harness.allow(1)
            val quote = harness.quoted()
            val order = assertNotNull(harness.start(harness.startOf(quote.quoteId)).getOrNull())
            harness.cancel(harness.person, order.orderId)

            // For as long as this server's copy of the settings lasts it may still price one, which makes no order.
            val spare = harness.startOf(harness.quoted().quoteId)
            val creates = harness.partner.created.size
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(harness.start(spare)))
            assertEquals(creates, harness.partner.created.size)
            harness.clock.pass(Duration.ofSeconds(10))
            assertEquals(PaymentsError.PartnerUnavailable, errorOf(priced()))
        }

    @Test
    fun `an answer that isn't what was agreed never shows its address and ends the order`() =
        runBlocking {
            val wrong: List<Pair<CashOutReason, (PartnerOrder) -> PartnerOrder>> =
                listOf(
                    CashOutReason.PRICE_CHANGED to { it.copy(isQuoteHonoured = false) },
                    CashOutReason.PRICE_CHANGED to { it.copy(isQuoteHonoured = null) },
                    CashOutReason.PRICE_CHANGED to { it.copy(pay = FakePaymentPartner.usdc(10_000_001)) },
                    CashOutReason.PRICE_CHANGED to { it.copy(receive = FakePaymentPartner.kes(128_900)) },
                    CashOutReason.PRICE_CHANGED to { it.copy(depositAmount = FakePaymentPartner.usdc(10_100_000)) },
                    CashOutReason.PRICE_CHANGED to { it.copy(depositAmount = null) },
                    CashOutReason.NOT_STARTED to { it.copy(reference = null) },
                    CashOutReason.NOT_STARTED to { it.copy(reference = "another") },
                    CashOutReason.NOT_STARTED to { it.copy(status = PartnerOrderStatus.EXPIRED) },
                    CashOutReason.NOT_STARTED to { it.copy(depositAddress = null) },
                    CashOutReason.NOT_STARTED to { it.copy(depositAddress = "0x12") },
                    CashOutReason.NOT_STARTED to { it.copy(depositAddress = "0x" + "0".repeat(40)) },
                    CashOutReason.NOT_STARTED to { it.copy(depositAddress = ADDRESS) },
                    CashOutReason.NOT_STARTED to { it.copy(depositAddress = FakePaymentPartner.USDC.lowercase()) },
                    CashOutReason.NOT_STARTED to { it.copy(expiresAt = null) },
                    CashOutReason.NOT_STARTED to {
                        it.copy(
                            expiresAt = harness.clock.now.plus(Duration.ofMinutes(22)),
                        )
                    },
                )
            harness.allow(wrong.size)
            for ((reason, change) in wrong) {
                harness.partner.creating = { PartnerReply.Accepted(change(harness.made(it.reference))) }
                val error = errorOf(startAgain())
                val isPrice = reason == CashOutReason.PRICE_CHANGED
                assertEquals(if (isPrice) PaymentsError.PriceChanged else PaymentsError.PartnerUnavailable, error)
                val row = harness.orders.ofUser(harness.person, NETWORK, 1, null).single()
                assertEquals(CashOutState.FAILED to reason, row.state to row.failureReason)
                assertNull(row.depositAddress)
                assertNotNull(row.partnerOrderId, "kept for staff")
                assertTrue(
                    harness.alerts.lines
                        .last()
                        .startsWith("ANSWER_REFUSED"),
                )
                harness.clock.pass(Duration.ofSeconds(1))
            }
        }

    @Test
    fun `the person's time ends well before the partner's`() =
        runBlocking {
            harness.partner.creating = {
                PartnerReply.Accepted(harness.made(it.reference).copy(expiresAt = harness.clock.now.plusSeconds(1_500)))
            }
            assertEquals(harness.clock.now.plus(Duration.ofMinutes(5)), startAgain().getOrNull()?.payBy)
        }

    @Test
    fun `a create nobody knows the end of ends the order, frees the person and is never sent again`() =
        runBlocking {
            for (reply in listOf(PartnerReply.Unknown, PartnerReply.NotSent)) {
                harness.partner.posts.clear()
                harness.partner.creating = { reply }
                val quote = harness.quoted()
                assertEquals(PaymentsError.PartnerUnavailable, errorOf(harness.start(harness.startOf(quote.quoteId))))
                val again = harness.start(harness.startOf(quote.quoteId)).getOrNull()
                assertEquals("FAILED" to "not_started", again?.state to again?.failureReason)
                assertEquals(1, harness.partner.posts.size)
            }
            assertNull(harness.orders.openOf(harness.person))
        }

    @Test
    fun `an order found at the partner after an unknown create stays closed and unpayable`() =
        runBlocking {
            harness.partner.creating = { PartnerReply.Unknown }
            startAgain()
            harness.partnerSays(PartnerOrderStatus.AWAITING_DEPOSIT)
            harness.reconcile()
            val row = harness.orders.ofUser(harness.person, NETWORK, 1, null).single()
            assertEquals(CashOutState.FAILED, row.state)
            assertEquals("po-${row.orderId}", row.partnerOrderId)
            assertNull(row.depositAddress)
            assertNull(harness.deposit(row.orderId.value))
        }

    @Test
    fun `a refusal about the amount says the limits as they are now`() =
        runBlocking {
            harness.partner.creating = {
                harness.partner.limits = Resource.success(FakePaymentPartner.limits(receiveMax = 100_000))
                PartnerReply.Refused(PartnerRefusal.ABOVE_MAXIMUM)
            }
            val error = assertIs<PaymentsError.LimitExceeded>(errorOf(startAgain()))
            assertEquals(100_000, error.limits.receiveMax.amountMinor)
        }

    @Test
    fun `an order whose maker stopped half way is closed by the job`() =
        runBlocking {
            harness.partner.creating = { throw OutOfMemoryError("the server stopped") }
            runCatching { startAgain() }
            val left = assertNotNull(harness.orders.openOf(harness.person))
            assertEquals(CashOutState.CREATING, left.state)
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutState.CREATING, harness.row(left).state)
            harness.later(Duration.ofMinutes(1))
            assertEquals(CashOutReason.NOT_STARTED, harness.row(left).failureReason)
            assertNull(harness.orders.openOf(harness.person))
            assertEquals(1, harness.partner.posts.size)
        }

    private companion object {
        /** Far less than a partner's request may take, and more than a person is kept waiting. */
        const val PATIENT = 10_000L
    }
}
