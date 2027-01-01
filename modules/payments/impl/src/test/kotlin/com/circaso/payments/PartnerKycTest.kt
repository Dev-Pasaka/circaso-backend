package com.circaso.payments

import com.circaso.identity.api.AccountDeleted
import com.circaso.identity.api.AccountStatus
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerCheckLevel
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerVerification
import com.circaso.payments.FakePaymentPartner.Companion.verification
import com.circaso.payments.PartnerKycHarness.Companion.NETWORK
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.models.PartnerStandingKey
import com.circaso.payments.domain.support.PartnerWordings
import com.circaso.payments.domain.support.TopUpWordings
import com.circaso.payments.presentation.events.IdentityEventHandler
import com.circaso.shared.DomainError
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A partner's own identity check: who may be named to the partner, what it says, and what is kept of it. */
class PartnerKycTest {
    private val bench = PartnerKycHarness()
    private val key = PartnerStandingKey(bench.person, "acme", NETWORK)

    @BeforeTest
    fun clean() = runBlocking { bench.reset() }

    private fun Resource<*>.failure(): DomainError = assertIs<Resource.Error>(this).error

    private fun says(answer: PartnerVerification) {
        bench.partner.verifying = { Resource.success(answer) }
    }

    private fun assertNobodyNamed() = assertTrue(bench.partner.verified.isEmpty(), "the partner was told of somebody")

    private suspend fun state() = assertNotNull(bench.view().getOrNull()).state

    private suspend fun agreed() {
        bench.open()
        assertNotNull(bench.agree().getOrNull())
        bench.later()
    }

    @Test
    fun `it starts off for everybody, and off names nobody`() =
        runBlocking {
            assertEquals(PartnerKycState.OFF, state())
            assertEquals(PaymentsError.PartnerKycClosed, bench.agree().failure())
            assertEquals(PaymentsError.PartnerKycClosed, bench.page().failure())
            assertEquals(PartnerKycDecision(PartnerKycAnswer.REFUSED, PartnerKycReason.CLOSED), bench.check())
            assertNobodyNamed()
        }

    @Test
    fun `words nobody approved open it to the preview list in preview, and to nobody when it is on`() =
        runBlocking {
            bench.open(OnRampState.ON, "draft", "silent")
            bench.putOnPreviewList()
            assertEquals(PartnerKycState.OFF, state(), "on, and still nobody")
            assertEquals(PaymentsError.PartnerKycClosed, bench.agree("draft-v1").failure())

            bench.open(OnRampState.PREVIEW, "draft")
            assertEquals(PartnerKycState.CONSENT, state())
            assertEquals(PartnerKycAnswer.NEEDS_PAGE, bench.check("draft").answer)
            val stranger = bench.service.view(UserId.new(), NETWORK).getOrNull()
            assertEquals(PartnerKycState.OFF, stranger?.state)
            assertNobodyNamed()
        }

    @Test
    fun `nobody is named before they agree to the words in force, and agreeing asks the partner`() =
        runBlocking {
            bench.open()
            val shown = assertNotNull(bench.view().getOrNull())
            assertEquals(PartnerKycState.CONSENT to "acme-v1", shown.state to shown.consent?.version)
            assertEquals(
                PartnerKycDecision(PartnerKycAnswer.NEEDS_PAGE, PartnerKycReason.CONSENT_REQUIRED),
                bench.check(),
            )
            val page = assertNotNull(bench.page().getOrNull())
            assertEquals(PartnerKycState.CONSENT to null, page.state to page.url)
            assertEquals(PaymentsError.ConsentOutdated, bench.agree("acme-v0").failure())
            assertNobodyNamed()

            val agreed = assertNotNull(bench.agree().getOrNull())
            assertEquals(PartnerKycState.NEEDS_PAGE to null, agreed.state to agreed.consent)
            val asked = bench.partner.verified.single()
            assertEquals(bench.emails.email to "KE", asked.email to asked.countryIso)
            assertNull(asked.amounts)
            assertEquals(listOf(PartnerKycState.NEEDS_PAGE), bench.told.toList())
        }

    @Test
    fun `agreeing to share for cashing out says nothing about topping up`() =
        runBlocking {
            bench.consents.record(Consent(bench.person, "acme", "acme-cash-out-v1", bench.clock.now))
            bench.open()

            assertEquals(PartnerKycState.CONSENT, state())
            assertEquals(
                PartnerKycDecision(PartnerKycAnswer.NEEDS_PAGE, PartnerKycReason.CONSENT_REQUIRED),
                bench.check(),
            )
            assertNobodyNamed()
        }

    @Test
    fun `whoever we don't stand behind is named to nobody, whichever way they come`() =
        runBlocking {
            agreed()
            bench.partner.verified.clear()
            val refusals =
                mapOf(
                    PartnerKycStanding.IDENTITY_REQUIRED to PartnerKycReason.IDENTITY_REQUIRED,
                    PartnerKycStanding.BLOCKED to PartnerKycReason.BLOCKED,
                    PartnerKycStanding.UNDER_REVIEW to PartnerKycReason.UNDER_REVIEW,
                )
            for ((standing, reason) in refusals) {
                for (isKnown in listOf(true, false)) {
                    bench.policy.known = if (isKnown) standing else PartnerKycStanding.CLEAR
                    bench.policy.confirmed = standing
                    bench.later()
                    assertEquals(PartnerKycDecision(PartnerKycAnswer.REFUSED, reason), bench.check())
                    assertNull(bench.page().getOrNull()?.url)
                    bench.later()
                    bench.view()
                }
            }
            assertEquals(PartnerKycState.HELD, state())
            bench.policy.known = PartnerKycStanding.IDENTITY_REQUIRED
            assertEquals(PartnerKycState.VERIFY_FIRST, state())
            assertEquals(PaymentsError.KycRequired, bench.agree().failure())
            bench.policy.known = PartnerKycStanding.BLOCKED
            assertEquals(PaymentsError.Blocked, bench.view().failure())
            bench.policy.known = PartnerKycStanding.CLEAR
            bench.emails.email = null
            assertEquals(PaymentsError.EmailUnconfirmed, bench.view().failure())
            assertEquals(PartnerKycReason.EMAIL_UNCONFIRMED, bench.check().reason)
            bench.accounts.status = AccountStatus.SUSPENDED
            assertEquals(PaymentsError.AccountRestricted, bench.page().failure())
            assertEquals(PartnerKycReason.ACCOUNT_RESTRICTED, bench.check().reason)
            assertNobodyNamed()
        }

    @Test
    fun `not being able to say is a no that staff hear of`() =
        runBlocking {
            agreed()
            bench.partner.verified.clear()
            bench.policy.confirmed = PartnerKycStanding.CANT_SAY
            assertEquals(PartnerKycDecision(PartnerKycAnswer.CANT_SAY), bench.check())
            assertEquals(PaymentsError.PartnerKycUnavailable, bench.view().failure())
            bench.boundPolicy = null
            assertEquals(PartnerKycDecision(PartnerKycAnswer.CANT_SAY), bench.check())
            assertNobodyNamed()
            assertEquals(
                listOf("verification acme $NETWORK identity_unknown"),
                bench.alerts.lines.toList(),
                "once an hour",
            )
            bench.later(Duration.ofHours(1))
            bench.check()
            assertEquals(2, bench.alerts.lines.size)

            bench.alerts.lines.clear()
            bench.boundPolicy = bench.policy
            bench.policy.confirmed = PartnerKycStanding.CLEAR
            val denied = IntegrationError.PartnerRefused(PartnerRefusal.ACCESS_DENIED)
            bench.partner.verifying = { Resource.error(denied) }
            assertEquals(PartnerKycAnswer.CANT_SAY, bench.check().answer)
            assertEquals("denied acme $NETWORK", bench.alerts.lines.first())
            assertTrue(
                bench.alerts.lines
                    .last()
                    .endsWith(":ACCESS_DENIED"),
                bench.alerts.lines.toString(),
            )
            bench.partner.verifying = { Resource.error(IntegrationError.Unavailable("acme")) }
            bench.later()
            assertEquals(PaymentsError.PartnerKycUnavailable, bench.view().failure())
        }

    @Test
    fun `an account or a switch that closed while our provider was answering names nobody`() =
        runBlocking {
            agreed()
            bench.partner.verified.clear()
            bench.policy.meanwhile = { bench.accounts.status = AccountStatus.SUSPENDED }
            assertEquals(PartnerKycReason.ACCOUNT_RESTRICTED, bench.check().reason)
            bench.accounts.status = AccountStatus.ACTIVE
            bench.policy.meanwhile = { bench.open(OnRampState.OFF) }
            assertEquals(PartnerKycReason.CLOSED, bench.check().reason)
            assertNobodyNamed()
        }

    @Test
    fun `where somebody stood before isn't shown when the partner didn't answer`() =
        runBlocking {
            agreed()
            val answeredAt = bench.rows.find(key)?.readAt
            bench.partner.verifying = { Resource.error(IntegrationError.Unavailable("acme")) }
            repeat(2) { assertEquals(PaymentsError.PartnerKycUnavailable, bench.view().failure()) }
            val row = assertNotNull(bench.rows.find(key))
            assertFalse(row.isAnswered)
            assertEquals(answeredAt, row.readAt, "staff see how old it is")
            says(verification(isInProgress = true))
            bench.later()
            assertEquals(PartnerKycState.PENDING, state())
            assertTrue(assertNotNull(bench.rows.find(key)).isAnswered)
        }

    @Test
    fun `an order's amounts reach the partner as they are, and only a pass or no need lets it through`() =
        runBlocking {
            agreed()
            val (basic, advanced) = PartnerCheckLevel.BASIC to PartnerCheckLevel.ADVANCED
            val limit = PartnerKycReason.LIMIT_REACHED
            val cases =
                listOf(
                    verification(isOn = false) to PartnerKycDecision(PartnerKycAnswer.NOT_NEEDED),
                    verification() to PartnerKycDecision(PartnerKycAnswer.NOT_NEEDED),
                    verification(passed = basic) to PartnerKycDecision(PartnerKycAnswer.PASSED),
                    verification(passed = basic, required = basic) to PartnerKycDecision(PartnerKycAnswer.PASSED),
                    verification(passed = advanced, required = basic, isLimitReached = true) to
                        PartnerKycDecision(PartnerKycAnswer.PASSED),
                    verification(passed = basic, required = advanced) to
                        PartnerKycDecision(PartnerKycAnswer.NEEDS_PAGE),
                    verification(required = basic) to PartnerKycDecision(PartnerKycAnswer.NEEDS_PAGE),
                    verification(required = basic, isInProgress = true, isLimitReached = true) to
                        PartnerKycDecision(PartnerKycAnswer.PENDING),
                    verification(required = basic, isLimitReached = true) to
                        PartnerKycDecision(PartnerKycAnswer.REFUSED, limit),
                )
            for ((said, expected) in cases) {
                says(said)
                assertEquals(expected, bench.check())
            }
            val allowed = PartnerKycAnswer.entries.filter { PartnerKycDecision(it).isAllowed }
            assertEquals(listOf(PartnerKycAnswer.PASSED, PartnerKycAnswer.NOT_NEEDED), allowed)
            val amounts =
                bench.partner.verified
                    .last()
                    .amounts
            assertEquals("100.5" to "98.25", amounts?.let { it.deposit.toString() to it.payout.toString() })
            assertEquals(PartnerKycState.NEEDS_PAGE, bench.rows.find(key)?.state, "one order's answer isn't kept")
        }

    @Test
    fun `the screen asks the partner at most every five seconds, and the app hears of a move once`() =
        runBlocking {
            agreed()
            val before = bench.partner.verified.size
            says(verification(isInProgress = true))
            val answers = List(6) { async { bench.view().getOrNull()?.state } }.awaitAll()
            assertEquals(1, bench.partner.verified.size - before, "$answers")
            assertEquals(PartnerKycState.PENDING, state())

            says(verification(passed = PartnerCheckLevel.BASIC, isLimitReached = true))
            assertEquals(PartnerKycState.PENDING, state(), "what it said a moment ago")
            bench.later()
            assertEquals(PartnerKycState.LIMIT, state())
            says(verification(passed = PartnerCheckLevel.ADVANCED, isLimitReached = true))
            bench.later()
            assertEquals(PartnerKycState.PASSED, state())
            val passedAt = assertNotNull(bench.rows.find(key)?.passedAt)
            bench.later()
            assertEquals(PartnerKycState.PASSED, state())
            assertEquals(passedAt, bench.rows.find(key)?.passedAt)
            val moves = listOf("NEEDS_PAGE", "PENDING", "LIMIT", "PASSED")
            assertEquals(moves, bench.told.map { it.name })
        }

    @Test
    fun `the page is asked for anew on each tap, and is nowhere but in the answer`() =
        runBlocking {
            agreed()
            var asked = 0
            bench.partner.verifying = { Resource.success(verification(pageUrl = "https://partner.test/${++asked}")) }
            val first = assertNotNull(bench.page().getOrNull())
            assertFalse("partner.test" in first.toString())
            bench.later(Duration.ofSeconds(1))
            val second = assertNotNull(bench.page().getOrNull())
            assertEquals(listOf("https://partner.test/1", "https://partner.test/2"), listOf(first.url, second.url))

            bench.later()
            says(verification(isInProgress = true, pageUrl = "https://partner.test/3"))
            assertEquals(
                "https://partner.test/3",
                bench.page().getOrNull()?.url,
                "one left can be gone on with",
            )
            bench.later()
            says(verification(passed = PartnerCheckLevel.ADVANCED))
            val passed = assertNotNull(bench.page().getOrNull())
            assertEquals(PartnerKycState.PASSED to null, passed.state to passed.url)

            bench.later()
            bench.alerts.lines.clear()
            says(verification(pageUrl = null))
            assertEquals(PaymentsError.PartnerKycUnavailable, bench.page().failure())
            assertEquals("verification acme $NETWORK no_page", bench.alerts.lines.single())
        }

    @Test
    fun `a deleted account is forgotten, twice over and while the partner is still being asked`() =
        runBlocking {
            agreed()
            val handler = IdentityEventHandler(bench.service).subscription().handlers.getValue(AccountDeleted.TYPE)
            val deleted = MemoryBus().envelope(AccountDeleted(bench.person), AccountDeleted.serializer())
            val answer = CompletableDeferred<Unit>()
            val isAsked = CompletableDeferred<Unit>()
            bench.partner.verifying = {
                isAsked.complete(Unit)
                answer.await()
                Resource.success(verification(isInProgress = true))
            }
            val reading = async { bench.view() }
            isAsked.await()
            val told = bench.told.size
            repeat(2) { handler.handle(deleted) }
            answer.complete(Unit)
            reading.await()
            assertNull(bench.rows.find(key), "the late answer wrote it again")
            assertEquals(told, bench.told.size)
            assertEquals(emptyList(), bench.service.standings(bench.person, NETWORK).getOrNull())
            bench.accounts.status = AccountStatus.DELETED
            bench.later()
            bench.view()
            assertNull(bench.rows.find(key))
        }

    @Test
    fun `an answer that comes after somebody asked again is not written`() =
        runBlocking {
            bench.open()
            val now = bench.clock.now.truncatedTo(ChronoUnit.MICROS)
            val consent = Consent(bench.person, "acme", "acme-v1", now)
            val early = assertNotNull(bench.rows.claim(key, consent, now, now.minusSeconds(5)))
            assertNull(bench.rows.claim(key, consent, now.plusSeconds(4), now.minusSeconds(1)))
            val late = assertNotNull(bench.rows.claim(key, consent, now.plusSeconds(5), now))
            assertFalse(bench.rows.settle(early, PartnerKycState.PENDING, now))
            assertTrue(bench.rows.settle(late, PartnerKycState.PASSED, now.plusSeconds(6)))
            val row = bench.rows.ofUser(bench.person, NETWORK).single()
            assertEquals(Triple(PartnerKycState.PASSED, "acme-v1", now.plusSeconds(6)), row.asTriple())
        }

    private fun PartnerStanding.asTriple() = Triple(state, consentVersion, passedAt)

    @Test
    fun `the words name every detail that is shared, in a version of their own, and Fonbnk's are approved`() {
        val fonbnk = assertNotNull(TopUpWordings.IN_FORCE.of("fonbnk"))
        assertTrue(fonbnk.isApproved, "approved by Pasaka on 2027-01-01")
        assertEquals(
            APPROVED_FONBNK_WORDS,
            fonbnk.wording.version to fonbnk.wording.title + "\n" + fonbnk.wording.text,
            "other words need a new version and a new approval",
        )
        val named = listOf("sign-in email", "country", "IP address", "phone number", "wallet address")
        for (detail in named) assertTrue(detail in fonbnk.wording.text, detail)
        assertEquals(named.size, fonbnk.wording.shares.size)
        val cashOut = PartnerWordings.IN_FORCE
        assertTrue(fonbnk.wording.version != cashOut.of("fonbnk")?.version)
    }

    private companion object {
        /** The exact words Pasaka approved. */
        val APPROVED_FONBNK_WORDS =
            "fonbnk-topup-2027-01-01" to
                "Share your details with Fonbnk?\n" +
                "Fonbnk is the company that takes your shillings from M-Pesa and sends the USDC to your " +
                "wallet. Once you agree, Circaso gives Fonbnk your sign-in email and your country, to ask " +
                "whether Fonbnk needs to check your identity. When you top up, it also gives Fonbnk your IP " +
                "address, your M-Pesa phone number and your wallet address. If Fonbnk needs to check your " +
                "identity, you give your ID and a photo of your face to Fonbnk yourself, on its own page; " +
                "Circaso doesn't send them. Fonbnk uses your details to make the payment and to meet its " +
                "legal duties, and keeps them under its own privacy policy."
    }
}
