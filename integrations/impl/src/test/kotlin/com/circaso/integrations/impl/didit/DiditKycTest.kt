package com.circaso.integrations.impl.didit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.integrations.api.ApprovedPerson
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycCauseKind
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycDeclineReason
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycSessionRequest
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.integrations.impl.text
import com.circaso.shared.Resource
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Didit over a mock engine: the requests it sends and how its answers are read. Nothing here calls Didit. */
class DiditKycTest {
    private var status = 201
    private var reply =
        """{"session_id":"4c5c7f3a-1f82-4f3b-8d8e-1a8d2d2f9b7a","session_kind":"user","session_number":1024,""" +
            """"session_token":"short-token","url":"https://verify.didit.me/session/short-token",""" +
            """"status":"Not Started","workflow_id":"wf-user","vendor_data":"user:42",""" +
            """"expires_at":"2026-11-23T12:00:00.443172Z"}"""
    private var down = false

    /** What `…/features/overrides/` answers: where the person is in the flow. */
    private var flowStatus = 200
    private var flow =
        """{"session_id":"4c5c7f3a-1f82-4f3b-8d8e-1a8d2d2f9b7a","person_in_flow":true,""" +
            """"flow_finished_at":null,"overrides":[]}"""

    private val clients =
        FakeHttpClients { request ->
            when {
                down -> throw IOException("down")
                request.url.encodedPath.endsWith("/features/overrides/") -> json(flow, flowStatus)
                else -> json(reply, status)
            }
        }
    private val sandbox = DiditAccount(clients.named("didit-sandbox") { baseUrl = DiditKyc.BASE_URL }, "sandbox-key")
    private val didit = DiditKyc(mapOf(KycEnvironment.SANDBOX to sandbox))
    private val sessionId = "4c5c7f3a-1f82-4f3b-8d8e-1a8d2d2f9b7a"
    private val request =
        KycSessionRequest(
            environment = KycEnvironment.SANDBOX,
            subject = "user:42",
            workflowId = "wf-user",
            callbackUrl = null,
            validFor = Duration.ofHours(24),
        )

    private fun decision(body: String) =
        runBlocking {
            status = 200
            reply = body
            didit.decision(KycEnvironment.SANDBOX, sessionId)
        }

    private fun statusOf(didits: String) =
        (decision("""{"session_id":"$sessionId","status":"$didits","vendor_data":"user:42"}""") as Resource.Success)
            .data.status

    @Test
    fun `a session is created with the workflow, our reference and its lifetime, under the environment's key`() =
        runBlocking<Unit> {
            val session = assertIs<Resource.Success<*>>(didit.startSession(request)).data
            session as com.circaso.integrations.api.KycSession

            assertEquals(sessionId, session.sessionId)
            assertEquals("short-token", session.token, "what the native SDK starts with")
            assertEquals("https://verify.didit.me/session/short-token", session.url)
            assertEquals(Instant.parse("2026-11-23T12:00:00.443172Z"), session.expiresAt)
            val sent = clients.last
            assertEquals(HttpMethod.Post, sent.method)
            assertEquals("https://verification.didit.me/v3/session/", sent.url.toString())
            assertEquals("sandbox-key", sent.headers["x-api-key"])
            assertNull(sent.headers["Idempotency-Key"], "no key, so the shared client never repeats it")
            assertEquals(
                """{"workflow_id":"wf-user","vendor_data":"user:42","session_expiration_time":86400}""",
                sent.text(),
            )
            assertFalse("short-token" in session.toString(), "the token never prints")
        }

    @Test
    fun `the hosted flow's callback is sent when there is one, and the lifetime is kept inside Didit's bounds`() =
        runBlocking<Unit> {
            didit.startSession(
                request.copy(callbackUrl = "https://merchants.circaso.com/kyc/done", validFor = Duration.ofMinutes(5)),
            )
            assertEquals(
                """{"workflow_id":"wf-user","vendor_data":"user:42",""" +
                    """"callback":"https://merchants.circaso.com/kyc/done","session_expiration_time":3600}""",
                clients.last.text(),
            )

            didit.startSession(request.copy(validFor = null))
            assertEquals("""{"workflow_id":"wf-user","vendor_data":"user:42"}""", clients.last.text())
        }

    @Test
    fun `an environment with no key answers not configured, and an empty workflow is refused, without a call`() =
        runBlocking<Unit> {
            assertTrue(didit.isAvailable(KycEnvironment.SANDBOX))
            assertFalse(didit.isAvailable(KycEnvironment.LIVE))

            val live = didit.startSession(request.copy(environment = KycEnvironment.LIVE))
            assertIs<IntegrationError.NotConfigured>((live as Resource.Error).error)
            val liveDecision = didit.decision(KycEnvironment.LIVE, sessionId)
            assertIs<IntegrationError.NotConfigured>((liveDecision as Resource.Error).error)
            val noWorkflow = didit.startSession(request.copy(workflowId = " "))
            assertIs<IntegrationError.Rejected>((noWorkflow as Resource.Error).error)
            val notAnId = didit.decision(KycEnvironment.SANDBOX, "../admin")
            assertIs<IntegrationError.Rejected>((notAnId as Resource.Error).error)

            assertTrue(clients.requests.isEmpty())
        }

    @Test
    fun `didit's refusals and outages are told apart`() =
        runBlocking<Unit> {
            status = 400
            reply = """{"workflow_id":["Invalid workflow_id."]}"""
            assertIs<IntegrationError.Rejected>((didit.startSession(request) as Resource.Error).error)

            for (code in listOf(401, 403)) {
                status = code
                reply = """{"detail":"You do not have permission to perform this action."}"""
                val refused = (didit.startSession(request) as Resource.Error).error
                assertFalse(assertIs<IntegrationError.Unavailable>(refused).isTransient, "our key was refused")
            }
            for (code in listOf(429, 500, 503)) {
                status = code
                assertIs<IntegrationError.Unavailable>((didit.startSession(request) as Resource.Error).error)
            }
            status = 201
            reply = """{"session_id":"","url":""}"""
            assertIs<IntegrationError.Unavailable>((didit.startSession(request) as Resource.Error).error)
            reply = "<html>not json</html>"
            assertIs<IntegrationError.Unavailable>((didit.startSession(request) as Resource.Error).error)
            down = true
            assertIs<IntegrationError.Unavailable>((didit.startSession(request) as Resource.Error).error)
        }

    @Test
    fun `the names of the fields a refusal complains about are logged, never their values`() {
        assertEquals("workflow_id", DiditKyc.refusedFields("""{"workflow_id":["Invalid workflow_id."]}"""))
        assertEquals(
            "vendor_data,detail",
            DiditKyc.refusedFields("""{"vendor_data":["This user has been blocked."],"detail":"x"}"""),
        )
        assertEquals("not given", DiditKyc.refusedFields("<html>"))
    }

    @Test
    fun `the decision is read from the V3 endpoint with the environment's key`() =
        runBlocking<Unit> {
            status = 200
            reply = """{"session_id":"$sessionId","status":"In Progress","vendor_data":"user:42"}"""

            val read = (didit.decision(KycEnvironment.SANDBOX, sessionId) as Resource.Success).data

            assertEquals(KycStatus.PENDING, read.status)
            assertEquals("user:42", read.subject)
            val sent = clients.requests.first()
            assertEquals(HttpMethod.Get, sent.method)
            assertEquals("https://verification.didit.me/v3/session/$sessionId/decision/", sent.url.toString())
            assertEquals("sandbox-key", sent.headers["x-api-key"])
        }

    private fun submitted(didits: String, flowBody: String = flow): Boolean? {
        flow = flowBody
        clients.requests.clear()
        val read = decision("""{"session_id":"$sessionId","status":"$didits","vendor_data":"user:42"}""")
        return (read as Resource.Success).data.isSubmitted
    }

    private fun finished(at: String? = "2026-11-23T09:15:00Z", inFlow: Boolean? = false) =
        """{"session_id":"$sessionId","person_in_flow":$inFlow,"flow_finished_at":${at?.let { "\"$it\"" }},""" +
            """"overrides":[{"id":"9b2f4c1e-8d3a-4e5f-a6b7-c8d9e0f1a2b3","state":"applied"}]}"""

    @Test
    fun `an undecided session is submitted once didit says the person finished the flow`() {
        assertEquals(false, submitted("In Progress"), "still in the flow")
        val asked = clients.last
        assertEquals(HttpMethod.Get, asked.method)
        assertEquals(
            "https://verification.didit.me/v3/session/$sessionId/features/overrides/",
            asked.url.toString(),
        )
        assertEquals("sandbox-key", asked.headers["x-api-key"])

        assertEquals(true, submitted("In Progress", finished()), "finished: didit is deciding")
        assertEquals(true, submitted("Resubmitted", finished()), "the steps asked for again are done")
        assertEquals(false, submitted("Resubmitted", finished(at = null, inFlow = true)), "redoing them")

        // Both halves must agree: a finish time alone, or leaving the flow with none, is not "submitted".
        assertEquals(false, submitted("In Progress", finished(inFlow = true)))
        assertEquals(false, submitted("In Progress", finished(at = null)))
    }

    @Test
    fun `the flow is asked about only where the answer can be yes`() {
        assertEquals(false, submitted("Not Started", finished()), "nobody opened it")
        assertEquals(1, clients.requests.size, "the decision alone")

        for (decided in listOf("Approved", "Declined", "In Review", "Expired", "Abandoned", "Kyc Expired")) {
            assertNull(submitted(decided, finished()), decided)
            assertEquals(1, clients.requests.size, decided)
        }
        assertNull(submitted("Awaiting User", finished()), "a business session's wait: never ours")
    }

    @Test
    fun `when the flow can't be read the decision stands and says nothing about it`() {
        flowStatus = 403
        assertNull(submitted("In Progress", """{"detail":"You do not have permission to perform this action."}"""))

        flowStatus = 500
        assertNull(submitted("In Progress", "oops"))

        flowStatus = 200
        assertNull(submitted("In Progress", """{"session_id":"$sessionId","overrides":[]}"""), "didit didn't say")
        assertNull(submitted("In Progress", "<html>"), "unreadable")
        assertEquals(KycStatus.PENDING, statusOf("In Progress"), "the decision itself is still read")
    }

    @Test
    fun `didit's statuses are exact strings with spaces, each read into ours`() {
        assertEquals(KycStatus.PENDING, statusOf("Not Started"))
        assertEquals(KycStatus.PENDING, statusOf("In Progress"))
        assertEquals(KycStatus.PENDING, statusOf("Awaiting User"))
        assertEquals(KycStatus.RESUBMIT, statusOf("Resubmitted"))
        assertEquals(KycStatus.IN_REVIEW, statusOf("In Review"))
        assertEquals(KycStatus.APPROVED, statusOf("Approved"))
        assertEquals(KycStatus.DECLINED, statusOf("Declined"))
        assertEquals(KycStatus.EXPIRED, statusOf("Expired"))
        assertEquals(KycStatus.EXPIRED, statusOf("Abandoned"))
        assertEquals(KycStatus.DOCUMENT_EXPIRED, statusOf("Kyc Expired"))

        // Anything else is not a status we know: never guessed at (`IN_REVIEW`, `approved`, a new one).
        for (unknown in listOf("IN_REVIEW", "approved", "in review", "Kyc expired", "Paused", "")) {
            val read = decision("""{"session_id":"$sessionId","status":"$unknown"}""")
            assertIs<IntegrationError.Unavailable>((read as Resource.Error).error, unknown)
        }
    }

    @Test
    fun `an approved decision carries the document's country, type and number, from the plural V3 array`() {
        val approved =
            decision(
                """{"session_id":"$sessionId","status":"Approved","vendor_data":"user:42","features":["ID_VERIFICATION"],
                   "id_verifications":[
                     {"node_id":"id_1","status":"Declined","document_type":"Passport","document_number":"OLD1","issuing_state":"KEN"},
                     {"node_id":"id_2","status":"Approved","document_type":"Identity Card","document_number":"12345678",
                      "issuing_state":"KEN","first_name":"Amina","last_name":"Otieno","date_of_birth":"1990-01-01","warnings":[]}],
                   "liveness_checks":[{"status":"Approved"}],"face_matches":[{"status":"Approved"}]}""",
            )

        val read = (approved as Resource.Success).data
        assertEquals(KycStatus.APPROVED, read.status)
        val document = read.document!!
        assertEquals(
            Triple("KEN", "Identity Card", "12345678"),
            Triple(document.issuingCountry, document.type, document.number),
        )
        assertFalse("12345678" in document.toString() || "12345678" in read.toString(), "a document never prints")
        assertNull(read.declineReason)
    }

    @Test
    fun `an approved decision whose document can't be read has none, and the V2 singular field is never used`() {
        val noNumber =
            decision(
                """{"session_id":"$sessionId","status":"Approved",
                   "id_verifications":[{"status":"Approved","document_type":"Identity Card","issuing_state":"KEN"}]}""",
            )
        assertNull((noNumber as Resource.Success).data.document)

        val legacy =
            decision(
                """{"session_id":"$sessionId","status":"Approved",
                   "id_verification":{"status":"Approved","document_type":"Passport","document_number":"X1","issuing_state":"KEN"}}""",
            )
        assertNull((legacy as Resource.Success).data.document)

        val pending =
            decision(
                """{"session_id":"$sessionId","status":"In Review",
                   "id_verifications":[{"status":"Approved","document_type":"Passport","document_number":"X1","issuing_state":"KEN"}]}""",
            )
        assertNull((pending as Resource.Success).data.document, "a document is only handed over with an approval")
    }

    @Test
    fun `an approved decision carries the ID number only where the rules give it`() {
        fun number(document: String, second: String = "") =
            (
                decision(
                    """{"session_id":"$sessionId","status":"Approved","id_verifications":[$document$second]}""",
                ) as Resource.Success
            ).data.document!!
                .nationalIdNumber
        val card =
            """{"status":"Approved","document_type":"Identity Card","document_subtype":"ID_CARD_GENERIC",
                "issuing_state":"KEN","document_number":"200000017","personal_number":"10000008"}"""
        val passport =
            """{"status":"Approved","document_type":"Passport","document_subtype":"EPASSPORT","issuing_state":"KEN",
                "document_number":"ZZ0000001","personal_number":"10000008",
                "mrz":{"personal_number":"10000008","optional_data_hash":"1"}}"""

        assertEquals("10000008", number(card))
        assertEquals("10000008", number(passport))
        assertNull(number(passport.replace("hash\":\"1", "hash\":\"2")), "a failed check digit")
        assertNull(number(card.replace("10000008", "200000017")), "the serial number")
        assertNull(number(card.replace("KEN", "UGA")))
        assertNull(number(card, ",$passport"), "two approved documents: neither speaks for the person")
    }

    private fun proofs(
        documents: String,
        selfies: String,
        faces: String = """[{"status":"Approved"}]""",
    ) = (
        decision(
            """{"session_id":"$sessionId","status":"Approved","vendor_data":"recovery:7",
                   "id_verifications":$documents,"liveness_checks":$selfies,"face_matches":$faces}""",
        ) as Resource.Success
    ).data.proofs!!

    @Test
    fun `an approval says which checks passed and whose the matched sessions are`() {
        val proofs =
            proofs(
                documents =
                    """[{"status":"Approved","warnings":[{"risk":"POSSIBLE_DUPLICATED_USER"}],
                        "matches":[{"vendor_data":"user:42","session_id":"s-1","is_blocklisted":false}]}]""",
                selfies =
                    """[{"status":"Approved","matches":[{"vendor_data":"user:42","session_id":"s-1",
                        "is_blocklisted":false},{"vendor_data":"user:43"}]}]""",
            )

        assertTrue(proofs.isDocumentApproved && proofs.isLivenessApproved && proofs.isFaceMatchApproved)
        assertTrue(proofs.hasEveryMatch)
        assertFalse(proofs.isDoubted, "having seen the person before is no doubt here")
        assertEquals(listOf("user:42" to "s-1"), proofs.documentMatches.map { it.subject to it.sessionId })
        assertEquals(
            listOf("user:42" to "s-1", "user:43" to null),
            proofs.faceMatches.map { it.subject to it.sessionId },
        )
        assertEquals(listOf(false, null), proofs.faceMatches.map { it.isBlocklisted }, "unsaid stays unsaid")
    }

    @Test
    fun `a check that is missing or not approved, a doubt and a match held back are all told`() {
        val approved = """[{"status":"Approved"}]"""
        val absent = proofs("[]", "null", "[]")
        assertFalse(absent.isDocumentApproved || absent.isLivenessApproved || absent.isFaceMatchApproved)
        val mixed = proofs(approved, """[{"status":"Approved"},{"status":"In Review"}]""")
        assertTrue(mixed.isDocumentApproved && !mixed.isLivenessApproved)

        val doubt = """[{"status":"Approved","warnings":[{"risk":"SOMETHING_NEW"}]}]"""
        assertTrue(proofs(doubt, approved).isDoubted)
        assertTrue(proofs(approved, doubt).isDoubted)
        assertTrue(proofs(approved, approved, doubt).isDoubted)

        val unnamed = """[{"status":"Approved","warnings":[{"risk":"POSSIBLE_DUPLICATED_USER"}]}]"""
        assertFalse(proofs(unnamed, approved).hasEveryMatch, "somebody, and nobody named")
        val full = List(5) { """{"vendor_data":"user:42"}""" }.joinToString()
        assertFalse(proofs(approved, """[{"status":"Approved","matches":[$full]}]""").hasEveryMatch, "a full list")
    }

    @Test
    fun `a session whose document has expired since still carries the document, and no proofs`() {
        val expired =
            decision(
                """{"session_id":"$sessionId","status":"Kyc Expired","id_verifications":[{"status":"Approved",
                   "document_type":"Passport","document_number":"X1","issuing_state":"KEN"}]}""",
            )
        val read = (expired as Resource.Success).data
        assertEquals(KycStatus.DOCUMENT_EXPIRED, read.status)
        assertEquals("X1", read.document?.number)
        assertNull(read.proofs)
    }

    @Test
    fun `an approved person is read from the decision, and a refusal or an outage is an error`() =
        runBlocking<Unit> {
            status = 200
            reply =
                """{"session_id":"$sessionId","status":"Approved","id_verifications":[{"status":"Approved",
                   "document_type":"Passport","document_subtype":"EPASSPORT","issuing_state":"KEN",
                   "document_number":"ZZ0000001","personal_number":"10000008","first_name":"AMINA NJERI",
                   "last_name":"OTIENO","date_of_birth":"1990-01-02","warnings":[],
                   "mrz":{"document_number":"ZZ0000001","personal_number":"10000008","optional_data_hash":"1",
                          "birth_date":"900102","errors":[]}}]}"""
            val read = didit.approvedPerson(KycEnvironment.SANDBOX, sessionId)
            val person = assertIs<ApprovedPerson.Found>((read as Resource.Success).data).person
            assertEquals("10000008", person.nationalIdNumber)

            val noKey = didit.approvedPerson(KycEnvironment.LIVE, sessionId)
            assertIs<IntegrationError.NotConfigured>((noKey as Resource.Error).error)
            status = 404
            val gone = didit.approvedPerson(KycEnvironment.SANDBOX, sessionId)
            assertIs<IntegrationError.Rejected>((gone as Resource.Error).error)
            down = true
            val unreachable = didit.approvedPerson(KycEnvironment.SANDBOX, sessionId)
            assertIs<IntegrationError.Unavailable>((unreachable as Resource.Error).error)
        }

    private fun reason(features: String) =
        (decision("""{"session_id":"$sessionId","status":"Declined",$features}""") as Resource.Success)
            .data.declineReason

    /** The reason of a session whose [check] was declined with [risk], at Didit's [level] (`log_type`). */
    private fun reason(
        check: String,
        risk: String,
        level: String? = "error",
    ): KycDeclineReason? {
        val logType = level?.let { ""","log_type":"$it"""" }.orEmpty()
        return reason(""""$check":[{"status":"Declined","warnings":[{"risk":"$risk"$logType}]}]""")
    }

    @Test
    fun `a blocklist, an attack, another identity or an age isn't tried again`() {
        val refused =
            mapOf(
                "id_verifications" to
                    listOf(
                        "ID_DOCUMENT_IN_BLOCKLIST",
                        "FRONT_CAMERA_FACE_IN_BLOCKLIST",
                        "PORTRAIT_MANIPULATION_DETECTED",
                        "PUBLIC_DOCUMENT_IMAGE_DETECTED",
                        "SPECIMEN_DOCUMENT_DETECTED",
                        "MINIMUM_AGE_NOT_MET",
                        "POSSIBLE_DUPLICATED_USER",
                    ),
                "liveness_checks" to
                    listOf(
                        "FACE_IN_BLOCKLIST",
                        "LIVENESS_FACE_ATTACK",
                        "VIRTUAL_CAMERA_DETECTED",
                        "DUPLICATED_FACE",
                        "DUPLICATED_FACE_NAME_MISMATCH",
                        "AGE_BELOW_MINIMUM",
                    ),
                "face_matches" to listOf("INJECTION_ATTACK_DETECTED", "FRAME_INJECTION_SUSPECTED"),
                "ip_analyses" to
                    listOf(
                        "DEVICE_FINGERPRINT_IN_BLOCKLIST",
                        "IP_ADDRESS_IN_BLOCKLIST",
                        "DEVICE_EMULATOR_DETECTED",
                        "DEVICE_DEBUGGER_ATTACHED",
                        "AUTOMATION_FRAMEWORK_DETECTED",
                    ),
            )
        for ((check, risks) in refused) {
            for (risk in risks) assertEquals(KycDeclineReason.REFUSED, reason(check, risk), "$risk on $check")
        }
    }

    @Test
    fun `a risk we don't know refuses nobody by itself - the check that failed says why`() {
        assertEquals(KycDeclineReason.DOCUMENT, reason("id_verifications", "SOMETHING_NEW"))
        assertEquals(KycDeclineReason.LIVENESS, reason("liveness_checks", "SOMETHING_NEW", level = null))
        assertEquals(KycDeclineReason.FACE_MATCH, reason("face_matches", "SOMETHING_NEW", level = "warning"))
        assertEquals(KycDeclineReason.OTHER, reason("ip_analyses", "SOMETHING_NEW"))
        val attack =
            """"liveness_checks":[{"status":"Declined","warnings":[{"risk":"SOMETHING_NEW"},""" +
                """{"risk":"LIVENESS_FACE_ATTACK"}]}]"""
        assertEquals(KycDeclineReason.REFUSED, reason(attack), "one we know still counts beside it")
    }

    @Test
    fun `a risk we know without its level, or with a new one, is taken as a decline`() {
        assertEquals(KycDeclineReason.REFUSED, reason("liveness_checks", "DUPLICATED_FACE", level = null))
        assertEquals(KycDeclineReason.REFUSED, reason("ip_analyses", "DEVICE_APP_TAMPERED", level = "new"))
    }

    @Test
    fun `what didit only noted didn't decline anybody, except a blocklist or a proven attack`() {
        for (risk in listOf("SOMETHING_NEW", "VIRTUAL_CAMERA_DETECTED", "DUPLICATED_FACE_NAME_MISMATCH")) {
            assertEquals(KycDeclineReason.LIVENESS, reason("liveness_checks", risk, "information"), risk)
        }
        // Somebody who is both a user and a merchant is a duplicate to Didit: that alone ends nothing.
        assertEquals(KycDeclineReason.LIVENESS, reason("liveness_checks", "DUPLICATED_FACE", "warning"))
        for (risk in listOf("FACE_IN_BLOCKLIST", "INJECTION_ATTACK_DETECTED")) {
            assertEquals(KycDeclineReason.REFUSED, reason("liveness_checks", risk, "information"), risk)
        }
        assertEquals(KycDeclineReason.REFUSED, reason("id_verifications", "ID_DOCUMENT_IN_BLOCKLIST", "information"))
    }

    @Test
    fun `a possible face, an address or a device on a blocklist that was only noted ends nothing`() {
        for (risk in listOf("POSSIBLE_FACE_IN_BLOCKLIST", "POSSIBLE_FRONT_CAMERA_FACE_IN_BLOCKLIST")) {
            assertEquals(KycDeclineReason.LIVENESS, reason("liveness_checks", risk, "information"), risk)
            assertEquals(KycDeclineReason.REFUSED, reason("liveness_checks", risk, "warning"), risk)
        }
        val device = listOf("IP_ADDRESS_IN_BLOCKLIST", "DEVICE_FINGERPRINT_IN_BLOCKLIST", "DEVICE_EMULATOR_DETECTED")
        for (risk in device) assertEquals(KycDeclineReason.OTHER, reason("ip_analyses", risk, "information"), risk)
    }

    @Test
    fun `a screening hit counts only when it may have declined the session`() {
        val face = """"face_matches":[{"status":"Declined"}]"""

        fun screened(status: String, level: String) =
            reason(
                """"aml_screenings":[{"status":"$status","warnings":[{"risk":"POSSIBLE_MATCH_FOUND",""" +
                    """"log_type":"$level"}]}],$face""",
            )
        assertEquals(KycDeclineReason.SCREENING, screened("Declined", "information"))
        assertEquals(KycDeclineReason.SCREENING, screened("In Review", "warning"))
        assertEquals(KycDeclineReason.FACE_MATCH, screened("Approved", "warning"), "screening itself passed")
        assertEquals(KycDeclineReason.FACE_MATCH, screened("In Review", "information"), "only noted")
    }

    /** What the log says while a decision with [features] is read; every line's level and words. */
    private fun logged(status: String, features: String): List<Pair<Level, String>> {
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        val log = LoggerFactory.getLogger(DiditKyc::class.java) as Logger
        log.addAppender(lines)
        try {
            decision("""{"session_id":"$sessionId","status":"$status","vendor_data":"user:42",$features}""")
        } finally {
            log.detachAppender(lines)
        }
        return lines.list.map { it.level to it.formattedMessage }
    }

    @Test
    fun `a risk we don't know is told to the people on call, by name only when it looks like one`() {
        fun warned(vararg risks: String) =
            """"id_verifications":[{"status":"Approved","warnings":[""" +
                risks.joinToString { """{"risk":"$it"}""" } + "]}]"

        val told = logged("Approved", warned("SOMETHING_NEW", "AB1234567", "Jane Invented")).single()
        assertEquals(Level.ERROR, told.first)
        assertTrue("SOMETHING_NEW" in told.second && "withheld=2" in told.second, told.second)
        assertFalse("AB1234567" in told.second || "Jane" in told.second, "it could be somebody's number or name")
        assertEquals(Level.ERROR, logged("Declined", warned("SOMETHING_NEW")).first().first)
        assertTrue(logged("Approved", warned("IMAGE_TOO_BLURRY")).isEmpty())
    }

    @Test
    fun `a refusal is logged by its kind, with nothing about the person`() {
        val features =
            """"liveness_checks":[{"status":"Declined","warnings":[{"risk":"FACE_IN_BLOCKLIST"}]}],""" +
                """"id_verifications":[{"status":"Declined","document_number":"12345678"}]"""
        val line = logged("Declined", features).single()
        assertEquals(Level.INFO, line.first)
        assertTrue("reason=REFUSED" in line.second && "kinds=[BLOCKLIST]" in line.second, line.second)
        for (secret in listOf("12345678", "user:42", sessionId)) assertFalse(secret in line.second)
    }

    @Test
    fun `a device analysis of a shape we don't know never makes the decision unreadable`() {
        val shapes =
            listOf(
                """{"status":"Approved"}""",
                """"none"""",
                """[{"status":"Approved","warnings":{"risk":"X"}}]""",
                """["x",7]""",
                """[{"status":["Approved"]}]""",
            )
        for (shape in shapes) {
            val approved = decision("""{"session_id":"$sessionId","status":"Approved","ip_analyses":$shape}""")
            assertEquals(KycStatus.APPROVED, (approved as Resource.Success).data.status, shape)
            val features = """"face_matches":[{"status":"Declined"}],"ip_analyses":$shape"""
            assertEquals(KycDeclineReason.FACE_MATCH, reason(features), shape)
            assertEquals(Level.ERROR, logged("Approved", """"ip_analyses":$shape""").single().first, shape)
        }
        assertTrue(logged("Approved", """"ip_analyses":null""").isEmpty())
    }

    /** An approved session with one [document] detail of our choosing beside its number. */
    private fun approvedWith(document: String, selfie: String = ""): KycDecision =
        (
            decision(
                """{"session_id":"$sessionId","status":"Approved","vendor_data":"user:42",
                   "id_verifications":[{"status":"Approved","document_type":"Identity Card","issuing_state":"KEN",
                     "document_number":"200000017","personal_number":"10000008"$document}],
                   "liveness_checks":[{"status":"Approved"$selfie}],"face_matches":[{"status":"Approved"}]}""",
            ) as Resource.Success
        ).data

    @Test
    fun `a warning of a shape we don't know leaves the decision readable and hands nobody over`() {
        val shapes =
            listOf(
                "\"none\"",
                "{\"risk\":\"X\"}",
                "7",
                "[\"x\"]",
                "[null]",
                "[[]]",
                "[{\"risk\":{}}]",
                "[{\"risk\":null}]",
            )
        for (shape in shapes) {
            for (read in listOf(approvedWith(",\"warnings\":$shape"), approvedWith("", ",\"warnings\":$shape"))) {
                assertEquals(KycStatus.APPROVED, read.status, shape)
                assertEquals("10000008", read.document?.nationalIdNumber, "their verification isn't held up: $shape")
                assertEquals(KycSharing.SUSPECT, read.sharing, shape)
                assertEquals(listOf(KycCauseKind.UNKNOWN), read.causes.map { it.kind }, shape)
                assertTrue(read.proofs!!.isDoubted, "a recovery goes to staff: $shape")
            }
            val features = """"liveness_checks":[{"status":"Declined","warnings":$shape}]"""
            assertEquals(KycDeclineReason.LIVENESS, reason(features), shape)
            assertEquals(Level.ERROR, logged("Approved", """"face_matches":[{"warnings":$shape}]""").single().first)
        }
        assertEquals(KycSharing.CLEAR, approvedWith(",\"warnings\":null", ",\"warnings\":[]").sharing)
    }

    @Test
    fun `a warning keeps its risk when only its level can't be read, and the others theirs`() {
        val warnings = ""","warnings":[7,{"risk":"FACE_IN_BLOCKLIST","log_type":{}},{"risk":"LOW_FACE_QUALITY"}]"""
        val kinds = approvedWith("", warnings).causes.map { it.kind }
        assertEquals(listOf(KycCauseKind.UNKNOWN, KycCauseKind.BLOCKLIST), kinds)
        val declined = """"liveness_checks":[{"status":"Declined"$warnings}]"""
        assertEquals(KycDeclineReason.REFUSED, reason(declined))
    }

    @Test
    fun `a match of a shape we don't know is somebody nobody can name, and the others stay as they are`() {
        val own = """{"vendor_data":"user:42","is_blocklisted":false,"session_id":"own"}"""
        val shapes =
            listOf(
                "\"none\"",
                "{}",
                "[$own,7]",
                "[$own,null]",
                "[$own,{\"vendor_data\":\"user:42\",\"is_blocklisted\":\"perhaps\"}]",
                "[$own,{\"vendor_data\":\"user:42\",\"session_id\":{}}]",
                "[$own,{\"vendor_data\":[\"user:42\"],\"is_blocklisted\":false}]",
            )
        for (shape in shapes) {
            for (read in listOf(approvedWith(",\"matches\":$shape"), approvedWith("", ",\"matches\":$shape"))) {
                assertEquals(KycStatus.APPROVED, read.status, shape)
                assertEquals("10000008", read.document?.nationalIdNumber, shape)
                assertEquals(KycSharing.KNOWN_ELSEWHERE, read.sharing, shape)
                val cause = read.causes.single()
                assertEquals(KycCauseKind.DUPLICATE, cause.kind, shape)
                assertNull(cause.match?.subject ?: cause.match?.sessionId, "so staff can't clear it: $shape")
                val proofs = read.proofs!!
                assertTrue((proofs.documentMatches + proofs.faceMatches).any { it.subject == null }, shape)
            }
        }
        val listed = approvedWith("", ",\"matches\":[{\"session_id\":{},\"is_blocklisted\":true}]")
        assertEquals(KycCauseKind.BLOCKLIST, listed.causes.single().kind, "a blocklist is never lost")
        val told = logged("Approved", """"liveness_checks":[{"status":"Approved","matches":[$own,7,{}]}]""").single()
        assertTrue(told.first == Level.ERROR && "matches=2" in told.second, told.second)
        assertEquals(KycSharing.CLEAR, approvedWith(",\"matches\":null", ",\"matches\":[$own]").sharing)
    }

    @Test
    fun `a document's zone that can't be read gives no number from it, and nothing else is lost`() {
        for (shape in listOf("\"P<KEN\"", "[]", "{\"personal_number\":[]}", "null")) {
            assertEquals("10000008", approvedWith(",\"mrz\":$shape").document?.nationalIdNumber, shape)
            val passport =
                """{"status":"Approved","vendor_data":"user:42","id_verifications":[{"status":"Approved",
                   "document_type":"Passport","document_subtype":"EPASSPORT","issuing_state":"KEN",
                   "document_number":"ZZ0000001","personal_number":"10000008","mrz":$shape}]}"""
            val read = (decision(passport) as Resource.Success).data.document
            assertEquals("ZZ0000001", read?.number, shape)
            assertNull(read?.nationalIdNumber, "staff decide, as for a passport without one: $shape")
        }
    }

    @Test
    fun `the reason that ends it is said before one that could be tried again`() {
        val expired = """"id_verifications":[{"status":"Declined","warnings":[{"risk":"DOCUMENT_EXPIRED"}]}]"""
        val screened = """"aml_screenings":[{"status":"Declined"}]"""
        assertEquals(KycDeclineReason.SCREENING, reason("$expired,$screened"))
        val possible = """"aml_screenings":[{"status":"In Review","warnings":[{"risk":"POSSIBLE_MATCH_FOUND"}]}]"""
        assertEquals(KycDeclineReason.SCREENING, reason("$expired,$possible"))
        val attack = """"liveness_checks":[{"status":"Declined","warnings":[{"risk":"LIVENESS_FACE_ATTACK"}]}]"""
        assertEquals(KycDeclineReason.REFUSED, reason("$expired,$attack"))
        val listed = """"liveness_checks":[{"status":"Declined","matches":[{"is_blocklisted":true}]}]"""
        assertEquals(KycDeclineReason.REFUSED, reason(listed), "a blocklisted match without its warning")
    }

    @Test
    fun `a bad picture, a doubtful copy or a low score may be tried again`() {
        for (risk in listOf("IMAGE_TOO_BLURRY", "DATA_INCONSISTENT", "SCREEN_CAPTURE_DETECTED", "AGE_NOT_DETECTED")) {
            assertEquals(KycDeclineReason.DOCUMENT, reason("id_verifications", risk), risk)
        }
        assertEquals(KycDeclineReason.LIVENESS, reason("liveness_checks", "LOW_LIVENESS_SCORE"))
        assertEquals(KycDeclineReason.FACE_MATCH, reason("face_matches", "LOW_FACE_MATCH_SIMILARITY"))
        assertEquals(KycDeclineReason.OTHER, reason("ip_analyses", "IP_LOCATION_NOT_ALLOWED"))
    }

    @Test
    fun `a declined decision says which check declined it, in our words`() {
        assertEquals(
            KycDeclineReason.DOCUMENT_EXPIRED,
            reason(
                """"id_verifications":[{"status":"Declined","warnings":[{"risk":"DOCUMENT_EXPIRED","log_type":"error"}]}]""",
            ),
        )
        assertEquals(
            KycDeclineReason.DOCUMENT,
            reason(""""id_verifications":[{"status":"Declined","warnings":[{"risk":"MRZ_VALIDATION_FAILED"}]}]"""),
        )
        assertEquals(
            KycDeclineReason.LIVENESS,
            reason(""""id_verifications":[{"status":"Approved"}],"liveness_checks":[{"status":"Declined"}]"""),
        )
        assertEquals(
            KycDeclineReason.FACE_MATCH,
            reason(""""liveness_checks":[{"status":"Approved"}],"face_matches":[{"status":"Declined"}]"""),
        )
        assertEquals(KycDeclineReason.SCREENING, reason(""""aml_screenings":[{"status":"Declined"}]"""))
        assertEquals(KycDeclineReason.OTHER, reason(""""ip_analyses":[{"status":"Declined"}]"""))
    }

    @Test
    fun `a session didit doesn't know is refused, and an outage is unavailable`() =
        runBlocking<Unit> {
            status = 404
            reply = """{"detail":"Not found."}"""
            assertIs<IntegrationError.Rejected>(
                (didit.decision(KycEnvironment.SANDBOX, sessionId) as Resource.Error).error,
            )

            status = 502
            assertIs<IntegrationError.Unavailable>(
                (didit.decision(KycEnvironment.SANDBOX, sessionId) as Resource.Error).error,
            )
        }
}
