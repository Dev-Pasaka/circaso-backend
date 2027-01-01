package com.circaso.ramp

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycScreen
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.PartnerKycView
import com.circaso.payments.api.PartnerKycWording
import com.circaso.payments.api.PaymentErrorCodes
import com.circaso.payments.api.SharedDetail
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.BlockReason
import com.circaso.ramp.domain.models.KycState
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.presentation.controllers.partnerKycController
import com.circaso.shared.DeviceId
import com.circaso.shared.DomainError
import com.circaso.shared.ErrorKind
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.Scope
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import com.circaso.web.CallPrincipal
import com.circaso.web.CallPrincipalKey
import com.circaso.web.installJson
import com.circaso.web.installRequestId
import com.circaso.web.installStatusPages
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The ramp's side of a payment partner's identity check: whom we stand behind, and R11. */
class PartnerKycTest {
    private val ramp = Harness()
    private val amina = ramp.amina
    private val subject = Subject.user(amina)
    private val card = KycDocument("KEN", "Identity Card", "12345678", "12345678")
    private val key = subject to KycEnvironment.LIVE

    private suspend fun verified(document: KycDocument = card): String {
        ramp.requireKyc(Network.MAINNET) {
            it.copy(kycEnvironment = KycEnvironment.LIVE, kycWorkflowUser = "workflow")
        }
        ramp.book.invalidate()
        assertNotNull(ramp.startKyc(amina, Network.MAINNET).getOrNull())
        val session = ramp.sessionOf(subject)
        ramp.didit.approve(session, document)
        ramp.webhook(session, KycEnvironment.LIVE)
        assertEquals(VerificationStatus.VERIFIED, ramp.verificationRows.rows[key]?.status)
        ramp.didit.decisionQueries.clear()
        return session
    }

    private fun row() = ramp.verificationRows.rows.getValue(key)

    private fun now() = ramp.clock.instant()

    /** The row as a server from before the person key left it; the key it would have. */
    private fun forgetPerson(): String {
        val personKey = assertNotNull(row().personKey)
        ramp.verificationRows.rows[key] = row().copy(personKey = null)
        return personKey
    }

    private suspend fun known(network: Network = Network.MAINNET) = ramp.partnerKycService.known(amina, network)

    /** Asked a while later: a no is remembered for a moment. */
    private suspend fun confirmed(network: Network = Network.MAINNET): PartnerKycStanding {
        ramp.clock.advance(seconds = 60)
        return ramp.partnerKycService.confirmed(amina, network)
    }

    @Test
    fun `we stand behind somebody only while their provider does, and the look at the rows asks nobody`() =
        runTest {
            ramp.requireKyc(Network.MAINNET) { it.copy(kycEnvironment = KycEnvironment.LIVE) }
            assertEquals(PartnerKycStanding.IDENTITY_REQUIRED, known())
            val session = verified()
            assertEquals(PartnerKycStanding.CLEAR, known())
            assertTrue(ramp.didit.decisionQueries.isEmpty())
            assertEquals(PartnerKycStanding.CLEAR, confirmed())
            assertEquals(listOf(session), ramp.didit.decisionQueries)
        }

    @Test
    fun `seen elsewhere or suspect is held, and whatever can't be told is a no`() =
        runTest {
            val session = verified()

            suspend fun said(sharing: KycSharing?, of: String? = subject.reference): PartnerKycStanding {
                ramp.didit.set(session, KycStatus.APPROVED, card, subject = of, sharing = sharing)
                return confirmed()
            }
            assertEquals(PartnerKycStanding.UNDER_REVIEW, said(KycSharing.KNOWN_ELSEWHERE))
            assertEquals(PartnerKycStanding.UNDER_REVIEW, said(KycSharing.SUSPECT))
            assertEquals(PartnerKycStanding.CANT_SAY, said(null))
            assertEquals(PartnerKycStanding.CANT_SAY, said(KycSharing.CLEAR, "user:${UserId.new()}"))
            assertEquals(PartnerKycStanding.CANT_SAY, said(KycSharing.CLEAR, null))
            val told = listOf("seen_elsewhere", "suspect", "not_readable", "about_somebody_else")
            assertEquals(told, ramp.alerts.stuck.toList(), "staff hear of each")

            assertEquals(PartnerKycStanding.CLEAR, said(KycSharing.CLEAR))
            ramp.didit.failure = IntegrationError.Unavailable("didit")
            assertEquals(PartnerKycStanding.CANT_SAY, confirmed())
            ramp.didit.failure = null
            ramp.didit.available -= KycEnvironment.LIVE
            assertEquals(PartnerKycStanding.CANT_SAY, confirmed())
            assertEquals(VerificationStatus.VERIFIED, ramp.verificationRows.rows[key]?.status, "nothing else changed")
        }

    @Test
    fun `somebody verified before people had a key is given theirs from their own approval, once`() =
        runTest {
            val session = verified()
            val personKey = forgetPerson()
            val started = ramp.didit.started.size
            assertEquals(PartnerKycStanding.CLEAR, known())
            assertNull(row().personKey, "a look at the rows fills nothing")

            assertEquals(PartnerKycStanding.CLEAR, confirmed())
            assertEquals(personKey, row().personKey)
            assertEquals(listOf(session), ramp.didit.decisionQueries.toList(), "the one answer does both")
            assertEquals(started, ramp.didit.started.size, "no new check")
            assertTrue(ramp.blocks.rows.isEmpty())
            assertEquals(PartnerKycStanding.CLEAR, confirmed())
        }

    @Test
    fun `a clash with a block or another account is held, and nothing is written or barred`() =
        runTest {
            verified()
            val before = row()
            val personKey = forgetPerson()

            suspend fun assertHeld() {
                val blocks = ramp.blocks.rows.toList()
                assertEquals(PartnerKycStanding.UNDER_REVIEW, confirmed())
                assertNull(row().personKey)
                assertEquals(VerificationStatus.VERIFIED, row().status)
                assertEquals(blocks, ramp.blocks.rows.toList())
            }

            val other = UserId.new()
            val block = Block(UUID.randomUUID(), other, null, BlockReason.entries.first(), "", null, "staff", now())
            ramp.blocks.rows += listOf(block, block.onKey("their-document", now()), block.onKey(personKey, now()))
            assertHeld()

            // Barred before the key: their document is known, and nobody can say whose it is.
            ramp.blocks.rows.removeLast()
            assertHeld()
            ramp.blocks.rows.clear()

            val theirs = Subject.user(other) to KycEnvironment.LIVE
            ramp.verificationRows.rows[theirs] =
                before.copy(subject = theirs.first, sessionId = "s-other", identityKey = "their-document")
            assertHeld()
            val told = listOf("person_barred $other", "a_block_names_no_person", "other_account $other")
            assertEquals(told, ramp.alerts.stuck.toList(), "a code and an account, and nothing of the person")

            ramp.verificationRows.rows.remove(theirs)
            assertEquals(PartnerKycStanding.CLEAR, confirmed())
        }

    @Test
    fun `without the very document they were verified with, or its ID number, nobody can tell`() =
        runTest {
            val session = verified()
            forgetPerson()
            for (document in listOf(KycDocument("KEN", "Passport", "A7654321", "12345678"), null)) {
                ramp.didit.set(session, KycStatus.APPROVED, document, sharing = KycSharing.CLEAR)
                assertEquals(PartnerKycStanding.CANT_SAY, confirmed())
            }
            val unnumbered = KycDocument("KEN", "Identity Card", "12345678")
            ramp.didit.set(session, KycStatus.APPROVED, unnumbered, sharing = KycSharing.CLEAR)
            assertEquals(PartnerKycStanding.CANT_SAY, confirmed())
            assertNull(row().personKey)
            assertEquals(listOf("other_document", "no_id_number"), ramp.alerts.stuck.toList())
        }

    @Test
    fun `an outage, and an approval that is gone when it comes to writing, fill nothing`() =
        runTest {
            verified()
            forgetPerson()
            ramp.didit.failure = IntegrationError.Unavailable("didit")
            assertEquals(PartnerKycStanding.CANT_SAY, confirmed())
            ramp.didit.failure = null
            assertNull(row().personKey)

            ramp.didit.afterDecision = {
                ramp.verificationRows.rows[key] = row().copy(status = VerificationStatus.DECLINED)
            }
            assertEquals(PartnerKycStanding.CANT_SAY, confirmed())
            assertNull(row().personKey)
            assertEquals(listOf("provider_silent", "approval_changed"), ramp.alerts.stuck.toList())
        }

    @Test
    fun `a second tap that lost the race finds the key and passes`() =
        runTest {
            verified()
            val personKey = forgetPerson()
            ramp.didit.afterDecision = {
                ramp.verificationRows.rows[key] = row().copy(personKey = personKey)
            }
            assertEquals(PartnerKycStanding.CLEAR, confirmed())
            assertEquals(personKey, row().personKey)
        }

    @Test
    fun `an approval its provider took back is taken back for the whole app`() =
        runTest {
            val session = verified()
            ramp.didit.set(session, KycStatus.DOCUMENT_EXPIRED)
            assertEquals(PartnerKycStanding.IDENTITY_REQUIRED, confirmed())
            val view = ramp.getKyc(amina, Network.MAINNET).getOrNull()
            assertEquals(KycState.EXPIRED, view?.state)
            assertEquals(PartnerKycStanding.IDENTITY_REQUIRED, known())
        }

    @Test
    fun `only a word that takes an approval back changes it, and any other leaves the row alone`() =
        runTest {
            val session = verified()
            val before = row()
            for (status in listOf(KycStatus.PENDING, KycStatus.EXPIRED)) {
                ramp.didit.set(session, status)
                assertEquals(PartnerKycStanding.CANT_SAY, confirmed(), "$status")
                assertEquals(before, row(), "$status")
            }
            assertEquals(listOf("status_unclear"), ramp.alerts.stuck.toList())

            val takenBack =
                mapOf(
                    KycStatus.DECLINED to VerificationStatus.DECLINED,
                    KycStatus.IN_REVIEW to VerificationStatus.IN_REVIEW,
                    KycStatus.RESUBMIT to VerificationStatus.PENDING,
                    KycStatus.DOCUMENT_EXPIRED to VerificationStatus.EXPIRED,
                )
            for ((status, becomes) in takenBack) {
                ramp.verificationRows.rows[key] = before
                ramp.didit.set(session, status)
                assertEquals(PartnerKycStanding.IDENTITY_REQUIRED, confirmed(), "$status")
                assertEquals(becomes, row().status, "$status")
            }
        }

    @Test
    fun `a no is remembered for a moment and told once an hour, and a yes never is`() =
        runTest {
            val session = verified()
            ramp.didit.set(session, KycStatus.APPROVED, card, sharing = KycSharing.SUSPECT)

            suspend fun now() = ramp.partnerKycService.confirmed(amina, Network.MAINNET)
            repeat(3) { assertEquals(PartnerKycStanding.UNDER_REVIEW, now()) }
            assertEquals(1, ramp.didit.decisionQueries.size)
            confirmed()
            assertEquals(2 to 1, ramp.didit.decisionQueries.size to ramp.alerts.stuck.size)
            ramp.clock.advance(seconds = 3_600)
            confirmed()
            assertEquals(2, ramp.alerts.stuck.size)

            // The same cause with another account on the other side is news.
            val personKey = forgetPerson()
            ramp.didit.set(session, KycStatus.APPROVED, card)
            val others = List(2) { UserId.new() }
            val at = ramp.clock.instant()
            for (other in others) {
                val block = Block(UUID.randomUUID(), other, null, BlockReason.OPS, "", null, "staff", at)
                ramp.blocks.rows.clear()
                ramp.blocks.rows += listOf(block, block.onKey(personKey, at, personKey))
                confirmed()
            }
            assertEquals(others.map { "person_barred $it" }, ramp.alerts.stuck.takeLast(2))
            ramp.blocks.rows.clear()

            ramp.didit.set(session, KycStatus.APPROVED, card)
            assertEquals(PartnerKycStanding.CLEAR, confirmed())
            ramp.didit.decisionQueries.clear()
            repeat(2) { assertEquals(PartnerKycStanding.CLEAR, now()) }
            assertEquals(2, ramp.didit.decisionQueries.size)
        }

    @Test
    fun `somebody barred while their provider was being asked isn't named`() =
        runTest {
            verified()
            ramp.didit.afterDecision = {
                val now = ramp.clock.instant()
                val reason = BlockReason.entries.first()
                ramp.blocks.rows += Block(UUID.randomUUID(), amina, null, reason, "", null, "staff", now)
            }
            assertEquals(PartnerKycStanding.BLOCKED, confirmed())
            assertEquals(PartnerKycStanding.BLOCKED, known())
        }

    @Test
    fun `on the testnet our rows are enough`() =
        runTest {
            ramp.requireKyc()
            assertEquals(PartnerKycStanding.IDENTITY_REQUIRED, confirmed(Network.TESTNET))
            ramp.verified(amina)
            ramp.didit.decisionQueries.clear()
            assertEquals(PartnerKycStanding.CLEAR, confirmed(Network.TESTNET))
            assertTrue(ramp.didit.decisionQueries.isEmpty())
        }

    @Test
    fun `a move at the partner reaches the person's app`() =
        runTest {
            ramp.partnerKycService.moved(amina, Network.MAINNET, PartnerKycState.PASSED)
            assertEquals(listOf(Network.MAINNET to PartnerKycState.PASSED), ramp.frames.partnerKyc.toList())
        }

    private class Refusal(override val code: String) : DomainError {
        override val message = code
        override val kind = ErrorKind.INVALID
    }

    private class Screen : PartnerKycScreen {
        var refusal: String? = null
        var view = PartnerKycView(PartnerKycState.OFF)
        val agreed = mutableListOf<String>()

        private fun <T> answer(value: T): Resource<T> =
            refusal?.let { Resource.error(Refusal(it)) } ?: Resource.success(value)

        override suspend fun view(userId: UserId, network: Network) = answer(view)

        override suspend fun agree(
            userId: UserId,
            network: Network,
            version: String,
        ): Resource<PartnerKycView> {
            agreed += version
            return answer(view)
        }

        override suspend fun page(userId: UserId, network: Network) =
            answer(PartnerKycPage(view.state, "https://partner.test/page"))
    }

    private fun app(test: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                installRequestId()
                installJson()
                installStatusPages()
                intercept(ApplicationCallPipeline.Plugins) {
                    call.attributes.put(
                        CallPrincipalKey,
                        CallPrincipal(amina, DeviceId.new(), UUID.randomUUID(), Scope.APP),
                    )
                }
                routing { route("/v1") { partnerKycController(ramp.partnerKycService) } }
            }
            test()
        }

    private suspend fun ApplicationTestBuilder.read(path: String = ""): HttpResponse =
        client.get("/v1/ramp/partner-kyc$path") { header("X-Wallet-Network", "TESTNET") }

    private suspend fun ApplicationTestBuilder.agree(): HttpResponse =
        client.post("/v1/ramp/partner-kyc/consent") {
            contentType(ContentType.Application.Json)
            header("X-Wallet-Network", "TESTNET")
            setBody("""{"version":"v1"}""")
        }

    @Test
    fun `R11 shows the words as they are, and the link only on its own route, which nobody may keep`() =
        app {
            assertTrue("""{"state":"OFF","partner":null,"consent":null}""" in read().bodyAsText())
            assertTrue("ramp.partner_kyc_closed" in read("/page").bodyAsText())
            assertTrue("ramp.partner_kyc_closed" in agree().bodyAsText())

            val screen = Screen().also { ramp.partnerKycScreen = it }
            val words = PartnerKycWording("v1", "Share?", "Your email.", listOf(SharedDetail.EMAIL))
            screen.view = PartnerKycView(PartnerKycState.CONSENT, "Fonbnk", words)
            val consent = """{"version":"v1","title":"Share?","text":"Your email.","shares":["EMAIL"]}"""
            val shown = """{"state":"CONSENT","partner":"Fonbnk","consent":$consent}"""
            assertTrue(shown in read().bodyAsText(), read().bodyAsText())
            screen.view = PartnerKycView(PartnerKycState.NEEDS_PAGE, "Fonbnk")
            assertTrue(""""state":"NEEDS_PAGE"""" in agree().bodyAsText())
            assertEquals(listOf("v1"), screen.agreed)
            val page = read("/page")
            assertTrue("""{"state":"NEEDS_PAGE","url":"https://partner.test/page"}""" in page.bodyAsText())
            assertEquals("no-store", page.headers["Cache-Control"])
            assertTrue("partner.test" !in read().bodyAsText())
        }

    @Test
    fun `R11's refusals are in the ramp's own codes`() =
        app {
            val screen = Screen().also { ramp.partnerKycScreen = it }
            val codes =
                mapOf(
                    PaymentErrorCodes.PARTNER_KYC_CLOSED to (403 to "ramp.partner_kyc_closed"),
                    PaymentErrorCodes.PARTNER_KYC_UNAVAILABLE to (502 to "ramp.partner_kyc_unavailable"),
                    PaymentErrorCodes.CONSENT_OUTDATED to (409 to "ramp.consent_outdated"),
                    PaymentErrorCodes.KYC_REQUIRED to (403 to "ramp.kyc_required"),
                    PaymentErrorCodes.EMAIL_UNCONFIRMED to (403 to "ramp.email_unconfirmed"),
                    PaymentErrorCodes.BLOCKED to (403 to "ramp.blocked"),
                    PaymentErrorCodes.ACCOUNT_RESTRICTED to (403 to "ramp.account_restricted"),
                )
            for ((theirs, ours) in codes) {
                screen.refusal = theirs
                for (answer in listOf(read(), read("/page"), agree())) {
                    assertEquals(ours.first, answer.status.value, theirs)
                    assertTrue(ours.second in answer.bodyAsText(), theirs)
                }
            }
        }
}
