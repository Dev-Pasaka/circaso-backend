package com.circaso.integrations.impl.didit

import com.circaso.integrations.api.ApprovedPerson
import com.circaso.integrations.api.KycCauseKind
import com.circaso.integrations.api.KycCheck
import com.circaso.integrations.api.KycDocumentKind
import com.circaso.integrations.api.KycPerson
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.UnclearPerson
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Made-up people on documents shaped as Didit returned the real ones. */
class DiditPersonRulesTest {
    private val idCard =
        PersonDocument(
            status = "Approved",
            documentType = "Identity Card",
            documentSubtype = "BARINGO_NORTH_ID_CARD_GENERIC",
            issuingState = "KEN",
            documentNumber = "200000017",
            personalNumber = "10000008",
            firstName = "AMINA",
            lastName = "NJERI OTIENO",
            dateOfBirth = "1990-01-02",
            mrz = PersonMrz(documentNumber = "200000017", birthDate = "900102"),
        )
    private val passport =
        idCard.copy(
            documentType = "Passport",
            documentSubtype = "EPASSPORT",
            documentNumber = "ZZ0000001",
            firstName = "AMINA NJERI",
            lastName = "OTIENO",
            mrz =
                PersonMrz(
                    documentNumber = "ZZ0000001",
                    personalNumber = "10000008",
                    // 1×7 + 8×3 = 31
                    optionalDataHash = "1",
                    birthDate = "900102",
                ),
        )

    private fun read(vararg documents: PersonDocument, status: String = "Approved") =
        DiditPersonRules.personOf(PersonReply(status, idVerifications = documents.toList()))

    private fun found(document: PersonDocument): KycPerson = assertIs<ApprovedPerson.Found>(read(document)).person

    private fun assertUnclear(reason: UnclearPerson, vararg documents: PersonDocument) =
        assertEquals(ApprovedPerson.Unclear(reason), read(*documents))

    @Test
    fun `an ID card's personal number is the ID number and its document number the serial`() {
        val person = found(idCard)

        assertEquals("10000008", person.nationalIdNumber)
        assertEquals("200000017", person.documentNumber)
        assertEquals(KycDocumentKind.NATIONAL_ID, person.documentKind)
        assertEquals(LocalDate.of(1990, 1, 2), person.dateOfBirth)
        assertFalse(person.isIdNumberProven, "no check digit proves it, so the person types it too")
    }

    @Test
    fun `a passport's personal number is the ID number, proven by its check digit`() {
        val person = found(passport)

        assertEquals("10000008", person.nationalIdNumber)
        assertEquals("ZZ0000001", person.documentNumber)
        assertEquals(KycDocumentKind.PASSPORT, person.documentKind)
        assertTrue(person.isIdNumberProven)
    }

    @Test
    fun `both documents give the same first and last name though Didit splits them differently`() {
        val names = listOf(idCard, passport).map { found(it).let { person -> person.firstName to person.lastName } }

        assertEquals(listOf("AMINA" to "OTIENO", "AMINA" to "OTIENO"), names)
        assertEquals("OTIENO", found(idCard.copy(lastName = "OTIENO")).lastName, "two names are enough")
    }

    @Test
    fun `names that would have to be guessed at are refused`() {
        val unclear =
            listOf(
                idCard.copy(firstName = null),
                idCard.copy(lastName = " "),
                idCard.copy(lastName = "NJERI ATIENO OTIENO"),
                idCard.copy(lastName = "wa OTIENO"),
                idCard.copy(lastName = "N OTIENO"),
                idCard.copy(lastName = "OTIEN0"),
            )

        unclear.forEach { assertUnclear(UnclearPerson.NAMES, it) }
    }

    @Test
    fun `an ID number that is missing, not a number or the document's own is refused`() {
        for (document in listOf(idCard, passport)) {
            for (number in listOf(null, "", "1000000B", document.documentNumber)) {
                assertUnclear(UnclearPerson.ID_NUMBER, document.copy(personalNumber = number))
            }
            assertUnclear(UnclearPerson.ID_NUMBER, document.copy(documentNumber = null))
        }
    }

    @Test
    fun `an ID card with the two numbers swapped is never called proven, so the typed number catches it`() {
        val swapped = found(idCard.copy(personalNumber = "200000017", documentNumber = "10000008"))

        assertFalse(swapped.isIdNumberProven)
    }

    @Test
    fun `a passport's ID number without a passing check digit is refused`() {
        val mrz = passport.mrz!!
        val unclear =
            listOf(
                passport.copy(personalNumber = "10000009"),
                passport.copy(mrz = null),
                passport.copy(mrz = mrz.copy(personalNumber = null)),
                passport.copy(mrz = mrz.copy(optionalDataHash = "2")),
                passport.copy(mrz = mrz.copy(optionalDataHash = null)),
            )

        unclear.forEach { assertUnclear(UnclearPerson.ID_NUMBER, it) }
    }

    @Test
    fun `any Kenyan national ID follows the same rules, whatever its subtype`() {
        for (subtype in listOf("ID_CARD_GENERIC", "A_NEW_CARD", null)) {
            assertEquals("10000008", found(idCard.copy(documentSubtype = subtype, mrz = null)).nationalIdNumber)
        }
    }

    @Test
    fun `anything but a Kenyan national ID or a proven passport is refused`() {
        val others =
            listOf(
                idCard.copy(documentSubtype = "REFUGEE_ID_CARD"),
                idCard.copy(documentSubtype = "DIPLOMATIC_ID_CARD"),
                idCard.copy(issuingState = "UGA"),
                idCard.copy(documentType = "Driver's License"),
                passport.copy(documentSubtype = "PASSPORT_GENERIC"),
                passport.copy(issuingState = "UGA"),
            )

        others.forEach { assertUnclear(UnclearPerson.DOCUMENT_NOT_PROVEN, it) }
    }

    @Test
    fun `a person seen before is let through only when every match is their own`() {
        val warned = listOf(Warning("POSSIBLE_DUPLICATED_USER"))
        val own = PersonMatch("user:1", isBlocklisted = false)
        val held = ApprovedPerson.Unclear(UnclearPerson.KNOWN_ELSEWHERE)

        fun byDocument(vararg matches: PersonMatch) =
            DiditPersonRules.personOf(
                PersonReply(
                    "Approved",
                    vendorData = "user:1",
                    idVerifications = listOf(idCard.copy(warnings = warned, matches = matches.toList())),
                ),
            )

        fun byFace(vararg matches: PersonMatch) =
            DiditPersonRules.personOf(
                PersonReply(
                    "Approved",
                    vendorData = "user:1",
                    livenessChecks = listOf(PersonLiveness(listOf(Warning("DUPLICATED_FACE")), matches.toList())),
                    idVerifications = listOf(idCard),
                ),
            )

        for (read in listOf(::byDocument, ::byFace)) {
            assertIs<ApprovedPerson.Found>(read(arrayOf(own)))
            assertEquals(held, read(arrayOf(own, PersonMatch("user:2"))), "another user")
            assertEquals(held, read(arrayOf(PersonMatch("merchant:1"))), "a merchant account")
            assertEquals(held, read(arrayOf(PersonMatch(null))), "nobody we can name")
            assertEquals(held, read(arrayOf(own.copy(isBlocklisted = true))), "on Didit's blocklist")
            assertEquals(held, read(emptyArray()), "a warning that names nobody")
            assertEquals(held, read(Array(5) { own }), "a full list may hide another")
        }
    }

    @Test
    fun `a doubt about how the document was read refuses it`() {
        for (risk in listOf("MRZ_VALIDATION_FAILED", "IMAGE_TOO_BLURRY", "DOCUMENT_NUMBER_FORMAT_MISMATCH")) {
            assertUnclear(UnclearPerson.DOCUMENT_DOUBTED, idCard.copy(warnings = listOf(Warning(risk))))
        }
    }

    /** An approved session of `user:1` with [risk] on one of its checks. */
    private fun warned(risk: String, vararg matches: PersonMatch): Map<String, ApprovedPerson> {
        val warnings = listOf(Warning(risk, "information"))
        val reply = PersonReply("Approved", vendorData = "user:1", idVerifications = listOf(idCard))
        val document = idCard.copy(warnings = warnings, matches = matches.toList())
        return mapOf(
            "document" to reply.copy(idVerifications = listOf(document)),
            "selfie" to reply.copy(livenessChecks = listOf(PersonLiveness(warnings, matches.toList()))),
            "face match" to reply.copy(faceMatches = listOf(FeatureResult("Approved", warnings))),
            "device" to reply.copy(ipAnalyses = listOf(FeatureResult("Approved", warnings))),
        ).mapValues { (_, it) -> DiditPersonRules.personOf(it) }
    }

    @Test
    fun `signs of a forgery or an attack are for staff, wherever they are and a risk we don't know included`() {
        val signs =
            listOf(
                "PORTRAIT_MANIPULATION_DETECTED",
                "SCREEN_CAPTURE_DETECTED",
                "DATA_INCONSISTENT",
                "INJECTION_ATTACK_DETECTED",
                "FACE_MATCHES_LIVENESS_ATTACK",
                "DEVICE_LINKED_TO_LIVENESS_ATTACK",
                "SOMETHING_NEW",
            )
        for (risk in signs) {
            for ((check, read) in warned(risk)) {
                assertEquals(ApprovedPerson.Unclear(UnclearPerson.DOCUMENT_SUSPECT), read, "$risk on the $check")
            }
        }
        val unreadable = idCard.copy(warnings = listOf(Warning("SPECIMEN_DOCUMENT_DETECTED")), personalNumber = null)
        assertUnclear(UnclearPerson.DOCUMENT_SUSPECT, unreadable, passport)
    }

    @Test
    fun `a blocklist or another identity is somebody known elsewhere, whatever the matches say`() {
        val own = PersonMatch("user:1", isBlocklisted = false)
        val risks =
            listOf(
                "ID_DOCUMENT_IN_BLOCKLIST",
                "FACE_IN_BLOCKLIST",
                "POSSIBLE_FACE_IN_BLOCKLIST",
                "POSSIBLE_FRONT_CAMERA_FACE_IN_BLOCKLIST",
                "DEVICE_FINGERPRINT_IN_BLOCKLIST",
                "DUPLICATED_FACE_NAME_MISMATCH",
                "DUPLICATED_FACE_DOCUMENT_MISMATCH",
                "FRONT_CAMERA_DUPLICATED_FACE",
            )
        for (risk in risks) {
            for ((check, read) in warned(risk, own)) {
                assertEquals(ApprovedPerson.Unclear(UnclearPerson.KNOWN_ELSEWHERE), read, "$risk on the $check")
            }
        }
        val possible = "POSSIBLE_DUPLICATED_FACE"
        assertIs<ApprovedPerson.Found>(warned(possible, own).getValue("selfie"), "their own")
        val nobody = warned(possible).getValue("selfie")
        assertEquals(ApprovedPerson.Unclear(UnclearPerson.KNOWN_ELSEWHERE), nobody, "a warning that names nobody")
    }

    @Test
    fun `the log names a code we don't know, and nothing that isn't shaped like one`() {
        val risks = listOf("SOMETHING_NEW", "IMAGE_TOO_BLURRY", "Invented Name 12345678", "")
        val unknown = DiditWarnings.unknownIn(risks.map { Warning(it) })
        assertEquals(setOf("SOMETHING_NEW") to 2, unknown.codes to unknown.withheld)
    }

    @Test
    fun `an approval with a possible screening hit is for staff, and one that passed isn't`() {
        fun screened(status: String, risk: String? = null): KycSharing {
            val warnings = risk?.let { listOf(Warning(risk = it, logType = "information")) }
            val screening = FeatureResult(status, warnings)
            return DiditPersonRules.sharingOf(
                DecisionReply(status = "Approved", vendorData = "user:1", amlScreenings = listOf(screening)),
            )
        }
        assertEquals(KycSharing.CLEAR, screened("Approved"))
        assertEquals(KycSharing.SUSPECT, screened("Approved", "POSSIBLE_MATCH_FOUND"))
        assertEquals(KycSharing.SUSPECT, screened("In Review"))
        assertEquals(KycSharing.SUSPECT, screened("Declined"))
    }

    @Test
    fun `the everyday read says the same about sharing, without a name or a date`() {
        fun sharing(risk: String?, vararg matches: PersonMatch): KycSharing {
            val selfie = PersonLiveness(listOfNotNull(risk?.let { Warning(it) }), matches.toList())
            return DiditPersonRules.sharingOf(
                DecisionReply(status = "Approved", vendorData = "user:1", livenessChecks = listOf(selfie)),
            )
        }
        val own = PersonMatch("user:1", isBlocklisted = false)
        assertEquals(KycSharing.CLEAR, sharing(null))
        assertEquals(KycSharing.CLEAR, sharing("POSSIBLE_DUPLICATED_FACE", own))
        assertEquals(KycSharing.KNOWN_ELSEWHERE, sharing("POSSIBLE_DUPLICATED_FACE"))
        assertEquals(KycSharing.KNOWN_ELSEWHERE, sharing("FACE_IN_BLOCKLIST", own))
        assertEquals(KycSharing.KNOWN_ELSEWHERE, sharing(null, PersonMatch("user:2", isBlocklisted = false)))
        assertEquals(KycSharing.SUSPECT, sharing("SOMETHING_NEW"))
    }

    @Test
    fun `what keeps a person from being shared is told by kind, place and whose session it was`() {
        fun causes(risks: List<String>, vararg matches: PersonMatch) =
            DiditPersonRules.causesIn(
                DecisionReply(
                    status = "Approved",
                    vendorData = "user:1",
                    livenessChecks = listOf(PersonLiveness(risks.map { Warning(it) }, matches.toList())),
                ),
            )
        val own = PersonMatch("user:1", isBlocklisted = false)
        val shop = PersonMatch("merchant:2", isBlocklisted = false, sessionId = "theirs")
        assertTrue(causes(listOf("DUPLICATED_FACE", "LOW_FACE_QUALITY"), own).isEmpty())

        val match = causes(listOf("DUPLICATED_FACE"), own, shop).single()
        assertEquals(KycCauseKind.DUPLICATE to KycCheck.SELFIE, match.kind to match.check)
        assertEquals("merchant:2" to "theirs", match.match?.subject to match.match?.sessionId)
        assertTrue(match.isWhole)

        // Somebody Didit means and doesn't name, or may not have listed.
        val renamed = "DUPLICATED_FACE_NAME_MISMATCH"
        for (hidden in listOf(
            causes(listOf("DUPLICATED_FACE")),
            causes(listOf("FRONT_CAMERA_DUPLICATED_FACE"), own),
            causes(listOf(renamed)),
            causes(listOf("FRONT_CAMERA_$renamed"), own),
            causes(emptyList(), own, own, own, own, own),
        )) {
            assertFalse(hidden.single().isWhole)
        }
        assertTrue(causes(listOf(renamed), shop).all { it.isWhole })
        assertEquals(listOf(null, "user:1"), causes(listOf(renamed), own).map { it.match?.subject })

        val kinds =
            mapOf(
                "FACE_IN_BLOCKLIST" to KycCauseKind.BLOCKLIST,
                "LIVENESS_FACE_ATTACK" to KycCauseKind.ATTACK,
                "DEVICE_EMULATOR_DETECTED" to KycCauseKind.ATTACK_SIGN,
                "AGE_BELOW_MINIMUM" to KycCauseKind.AGE,
                "SCREEN_CAPTURE_DETECTED" to KycCauseKind.SUSPICIOUS,
                "POSSIBLE_MATCH_FOUND" to KycCauseKind.SCREENING,
            )
        for ((code, kind) in kinds) {
            val cause = causes(listOf(code)).single()
            assertEquals(kind to code, cause.kind to cause.code)
        }
        val unknown = causes(listOf("SOMETHING_NEW")).single()
        assertEquals(KycCauseKind.UNKNOWN to null, unknown.kind to unknown.code)
        assertEquals(KycCauseKind.BLOCKLIST, causes(emptyList(), own.copy(isBlocklisted = true)).single().kind)
        val open = DecisionReply(status = "Approved", amlScreenings = listOf(FeatureResult("In Review")))
        assertEquals(KycCauseKind.SCREENING, DiditPersonRules.causesIn(open).single().kind)
    }

    @Test
    fun `a device analysis that can't be read hands nobody over`() {
        val reply =
            """{"status":"Approved","vendor_data":"user:1","ip_analyses":{"status":"Approved"}}"""
        val read = personIn(reply).copy(idVerifications = listOf(idCard))
        assertEquals(ApprovedPerson.Unclear(UnclearPerson.DOCUMENT_SUSPECT), DiditPersonRules.personOf(read))
    }

    @Test
    fun `a warning, match or zone that can't be read hands nobody over, and is still read`() {
        fun read(checks: String) = DiditPersonRules.personOf(personIn("""{"status":"Approved",$checks}"""))

        val elsewhere = ApprovedPerson.Unclear(UnclearPerson.KNOWN_ELSEWHERE)
        assertEquals(elsewhere, read(""""id_verifications":[{"status":"Approved","matches":[7]}]"""))
        assertEquals(elsewhere, read(""""liveness_checks":[{"status":"Approved","matches":{}}]"""))
        val suspect = ApprovedPerson.Unclear(UnclearPerson.DOCUMENT_SUSPECT)
        assertEquals(suspect, read(""""id_verifications":[{"status":"Approved","warnings":{}}]"""))
        val passport =
            """{"status":"Approved","document_type":"Passport","document_subtype":"EPASSPORT",
               "issuing_state":"KEN","document_number":"ZZ0000001",
               "personal_number":"10000008","mrz":"P<KEN"}"""
        assertEquals(ApprovedPerson.Unclear(UnclearPerson.ID_NUMBER), read(""""id_verifications":[$passport]"""))
    }

    @Test
    fun `an ordinary selfie or network warning on an approved session changes nothing`() {
        for (risk in listOf("LOW_FACE_LUMINANCE", "FACE_MATCH_MAX_ATTEMPTS_EXCEEDED", "PRIVATE_NETWORK_DETECTED")) {
            for (check in listOf("selfie", "face match", "device")) {
                assertIs<ApprovedPerson.Found>(warned(risk).getValue(check), "$risk on the $check")
            }
        }
    }

    @Test
    fun `a date of birth that is missing, misformed or not the zone's is refused`() {
        for (date in listOf(null, "02/01/1990", "1990-13-01", "1991-01-02")) {
            assertUnclear(UnclearPerson.DATE_OF_BIRTH, idCard.copy(dateOfBirth = date))
        }
    }

    @Test
    fun `only an approved session with exactly one approved document speaks for a person`() {
        assertEquals(ApprovedPerson.Unclear(UnclearPerson.NOT_APPROVED), read(idCard, status = "In Review"))
        assertUnclear(UnclearPerson.NOT_ONE_DOCUMENT)
        assertUnclear(UnclearPerson.NOT_ONE_DOCUMENT, idCard, passport)
        assertUnclear(UnclearPerson.NOT_ONE_DOCUMENT, idCard.copy(status = "Declined"))
        assertIs<ApprovedPerson.Found>(read(passport.copy(status = "Declined"), idCard), "a declined try is ignored")
    }

    @Test
    fun `nothing about the person is ever printed`() {
        val printed =
            listOf(
                read(idCard),
                found(idCard),
                idCard,
                idCard.mrz,
                PersonReply("Approved", idVerifications = listOf(idCard)),
            )

        for (secret in listOf("10000008", "200000017", "AMINA", "OTIENO", "1990")) {
            assertFalse(printed.any { secret in it.toString() })
        }
    }
}
