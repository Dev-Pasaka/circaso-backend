package com.circaso.integrations.impl.didit

import com.circaso.integrations.api.ApprovedPerson
import com.circaso.integrations.api.KycCause
import com.circaso.integrations.api.KycCauseKind
import com.circaso.integrations.api.KycCheck
import com.circaso.integrations.api.KycDocumentKind
import com.circaso.integrations.api.KycMatch
import com.circaso.integrations.api.KycPerson
import com.circaso.integrations.api.KycProofs
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.UnclearPerson
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Which of Didit's fields holds what, for the documents we have proven against a real one (2026-12-31, one card and
 * one passport of the same person, each number compared with what is printed). Didit doesn't document this for Kenya.
 *
 * | Document | `personal_number` | `document_number` |
 * | --- | --- | --- |
 * | National ID | the ID number | the card's **serial number** |
 * | Passport | the ID number | the passport number |
 *
 * A serial number has the same shape as an ID number, so digits alone never tell them apart.
 *
 * - **A passport's** ID number has a check digit of its own in the machine-readable zone, and it must pass.
 * - **An ID card's** has none that works (the card's overall one failed on a genuine card), and Didit may have copied
 *   `personal_number` from the zone, so comparing the two would prove nothing and isn't done. What proves it is the
 *   person typing the same number, which [KycPerson.isIdNumberProven] tells the caller to ask for.
 *
 * Every Kenyan national ID follows the same rules, the Maisha card included, whatever subtype Didit gives it (Pasaka
 * decided 2026-12-31). [NOT_NATIONAL_IDS] are cards Didit also calls `Identity Card` that aren't one.
 *
 * **Seen before.** Didit's duplicate warnings can mean somebody barred coming back. They are ignored only when every
 * session it matched, by document or by face, is this same person's; anything else is staff's to decide. So are a
 * blocklist, and signs of a forgery or an attack on any of the checks ([DiditWarnings]).
 *
 * **Names.** Didit splits the same three names differently: the ID gives `A` + `B C`, the passport `A B` + `C`. Both
 * give the same first word and the same last word, so those are the first and last name and the middle one is left
 * out. Anything but two or three plain names is not guessed at.
 */
internal object DiditPersonRules {
    /**
     * Knows nothing of what an admin cleared (the ramp's `PersonHolds`): it has no caller yet, and somebody cleared is
     * still [KycSharing.KNOWN_ELSEWHERE] here. Once details are sent to a partner it has to respect the clearing.
     */
    fun personOf(reply: PersonReply): ApprovedPerson {
        if (reply.status != APPROVED) return unclear(UnclearPerson.NOT_APPROVED)
        when (sharing(seenIn(reply))) {
            KycSharing.KNOWN_ELSEWHERE -> return unclear(UnclearPerson.KNOWN_ELSEWHERE)
            KycSharing.SUSPECT -> return unclear(UnclearPerson.DOCUMENT_SUSPECT)
            KycSharing.CLEAR -> Unit
        }
        val document =
            reply.idVerifications
                .orEmpty()
                .filter { it.status == APPROVED }
                .singleOrNull() ?: return unclear(UnclearPerson.NOT_ONE_DOCUMENT)
        val kind = kindOf(document) ?: return unclear(UnclearPerson.DOCUMENT_NOT_PROVEN)
        val isDoubted = document.warnings.orEmpty().any { !DiditWarnings.isExplained(it) }
        if (isDoubted) return unclear(UnclearPerson.DOCUMENT_DOUBTED)

        val idNumber = idNumberOf(document, kind) ?: return unclear(UnclearPerson.ID_NUMBER)
        val (firstName, lastName) = namesOf(document) ?: return unclear(UnclearPerson.NAMES)
        val dateOfBirth = dateOfBirthOf(document) ?: return unclear(UnclearPerson.DATE_OF_BIRTH)
        return ApprovedPerson.Found(
            KycPerson(
                firstName = firstName,
                lastName = lastName,
                dateOfBirth = dateOfBirth,
                nationalIdNumber = idNumber,
                documentNumber = document.documentNumber.orEmpty(),
                documentKind = kind,
                issuingCountry = KENYA,
                isIdNumberProven = kind == KycDocumentKind.PASSPORT,
            ),
        )
    }

    /**
     * The national ID number on the one approved check of [checks], for telling a person across documents. The same
     * documents and number rules as [personOf], but Didit's warnings don't refuse it; null when it isn't given.
     */
    fun nationalIdNumberOf(checks: List<IdVerification>): String? {
        val check = checks.singleOrNull { it.status == APPROVED } ?: return null
        val document =
            PersonDocument(
                documentType = check.documentType,
                documentSubtype = check.documentSubtype,
                issuingState = check.issuingState,
                documentNumber = check.documentNumber,
                personalNumber = check.personalNumber,
                mrz =
                    check.mrz?.let {
                        PersonMrz(
                            personalNumber = it.personalNumber,
                            optionalDataHash = it.optionalDataHash,
                        )
                    },
            )
        return kindOf(document)?.let { idNumberOf(document, it) }
    }

    /**
     * What an approved session proves about the person, for a recovery check. Unlike [personOf] this names whose the
     * matched sessions are and leaves judging them to the caller, who knows which of them are the same person's.
     */
    fun proofsOf(reply: DecisionReply): KycProofs {
        val documents = reply.idVerifications.orEmpty()
        val selfies = reply.livenessChecks.orEmpty()
        val faces = reply.faceMatches.orEmpty()
        val seen = documents.map { it.warnings to it.matches } + selfies.map { it.warnings to it.matches }
        val warnings = (seen.map { it.first } + faces.map { it.warnings }).flatMap { it.orEmpty() }
        return KycProofs(
            isDocumentApproved = areApproved(documents.map { it.status }),
            isLivenessApproved = areApproved(selfies.map { it.status }),
            isFaceMatchApproved = areApproved(faces.map { it.status }),
            isDoubted = warnings.any { it.risk !in DUPLICATES },
            hasEveryMatch = seen.none { (warned, matches) -> mayHideOne(warned, matches) { it.risk in DUPLICATES } },
            documentMatches = documents.flatMap { it.matches.orEmpty() }.map { matchOf(it) },
            faceMatches = selfies.flatMap { it.matches.orEmpty() }.map { matchOf(it) },
        )
    }

    private fun areApproved(statuses: List<String>): Boolean = statuses.isNotEmpty() && statuses.all { it == APPROVED }

    private fun matchOf(match: PersonMatch) = KycMatch(match.vendorData, match.sessionId, match.isBlocklisted)

    /** Didit warned of somebody and named nobody, or its list is full. */
    private fun mayHideOne(
        warnings: List<Warning>?,
        matches: List<PersonMatch>?,
        isDuplicate: (Warning) -> Boolean,
    ): Boolean {
        val isWarned = warnings.orEmpty().any(isDuplicate)
        return (isWarned && matches.isNullOrEmpty()) || matches.orEmpty().size >= MOST_MATCHES
    }

    /** `personal_number`: never the document's own number, and on a passport only with its check digit passed. */
    private fun idNumberOf(document: PersonDocument, kind: KycDocumentKind): String? {
        val number = document.personalNumber?.takeIf { DIGITS.matches(it) } ?: return null
        val own = document.documentNumber
        if (own.isNullOrBlank() || own == number) return null
        val mrz = document.mrz
        val isRight =
            kind == KycDocumentKind.NATIONAL_ID ||
                (mrz?.personalNumber == number && checkDigit(number) == mrz.optionalDataHash)
        return number.takeIf { isRight }
    }

    private fun namesOf(document: PersonDocument): Pair<String, String>? {
        val first = wordsOf(document.firstName)
        val last = wordsOf(document.lastName)
        val all = first + last
        val isPlain = all.all { NAME.matches(it) && it.uppercase() !in PARTICLES }
        if (first.isEmpty() || last.isEmpty() || all.size > MOST_NAMES || !isPlain) return null
        return all.first() to all.last()
    }

    private fun wordsOf(name: String?): List<String> = name.orEmpty().split(' ').filter { it.isNotBlank() }

    private fun dateOfBirthOf(document: PersonDocument): LocalDate? {
        val date = runCatching { LocalDate.parse(document.dateOfBirth.orEmpty()) }.getOrNull() ?: return null
        // The zone can only refuse it: whether Didit read the date apart from the zone isn't known.
        val zone = document.mrz?.birthDate?.takeIf { it.isNotBlank() }
        return date.takeIf { zone == null || it.format(MRZ_DATE) == zone }
    }

    /** The check digit of ICAO 9303 over [digits]: weights 7, 3, 1 repeating, modulo 10. */
    private fun checkDigit(digits: String): String =
        (digits.withIndex().sumOf { (index, digit) -> digit.digitToInt() * WEIGHTS[index % WEIGHTS.size] } % 10)
            .toString()

    private fun unclear(reason: UnclearPerson) = ApprovedPerson.Unclear(reason)

    /** What was seen in a session beside what its document shows. */
    private class Seen(val subject: String?, val parts: List<Part>)

    /** One check's result. [status] is read of a screening alone. */
    private class Part(
        val check: KycCheck,
        warnings: List<Warning>?,
        matches: List<PersonMatch>? = null,
        val status: String = APPROVED,
    ) {
        val warnings: List<Warning> = warnings.orEmpty()
        val matches: List<PersonMatch> = matches.orEmpty()
    }

    private fun seenIn(reply: PersonReply) =
        Seen(
            reply.vendorData,
            reply.idVerifications.orEmpty().map { Part(KycCheck.DOCUMENT, it.warnings, it.matches) } +
                partsOf(reply.livenessChecks, reply.faceMatches, reply.ipAnalyses, reply.amlScreenings),
        )

    private fun seenIn(reply: DecisionReply) =
        Seen(
            reply.vendorData,
            reply.idVerifications.orEmpty().map { Part(KycCheck.DOCUMENT, it.warnings, it.matches) } +
                partsOf(reply.livenessChecks, reply.faceMatches, reply.ipAnalyses, reply.amlScreenings),
        )

    private fun partsOf(
        selfies: List<PersonLiveness>?,
        faces: List<FeatureResult>?,
        devices: List<FeatureResult>?,
        screenings: List<FeatureResult>?,
    ): List<Part> =
        selfies.orEmpty().map { Part(KycCheck.SELFIE, it.warnings, it.matches) } +
            faces.orEmpty().map { Part(KycCheck.FACE_MATCH, it.warnings) } +
            devices.orEmpty().map { Part(KycCheck.DEVICE, it.warnings) } +
            screenings.orEmpty().map { Part(KycCheck.SCREENING, it.warnings, status = it.status) }

    /** The same judgement as [personOf] makes first, from the everyday read, which decodes no name and no date. */
    fun sharingOf(reply: DecisionReply): KycSharing = sharing(seenIn(reply))

    /** Everything behind [sharingOf]; empty when it is clear. */
    fun causesIn(reply: DecisionReply): List<KycCause> = causes(seenIn(reply))

    private fun sharing(seen: Seen): KycSharing {
        val kinds = causes(seen).map { it.kind }
        return when {
            kinds.any { it in ELSEWHERE } -> KycSharing.KNOWN_ELSEWHERE
            kinds.isNotEmpty() -> KycSharing.SUSPECT
            else -> KycSharing.CLEAR
        }
    }

    private fun causes(seen: Seen): List<KycCause> =
        seen.parts.flatMap { part ->
            part.warnings.mapNotNull { causeOf(it, part) } + othersIn(part, seen.subject) + openScreening(part)
        }

    /**
     * A duplicate that `matches` explains is judged by the matches themselves ([othersIn]); one they don't explain
     * means somebody nobody can name.
     */
    private fun causeOf(warning: Warning, part: Part): KycCause? {
        val isNamed = part.matches.isNotEmpty() && DiditWarnings.isNamedIdentity(warning)
        return when (DiditWarnings.riskOf(warning.risk)) {
            DiditRisk.ORDINARY -> null
            DiditRisk.DUPLICATE -> if (DiditWarnings.isExplained(warning)) null else part.hidden(warning.risk)
            DiditRisk.OTHER_IDENTITY -> KycCause(KycCauseKind.OTHER_IDENTITY, part.check, warning.risk, null, isNamed)
            DiditRisk.BLOCKLIST -> KycCause(KycCauseKind.BLOCKLIST, part.check, warning.risk)
            DiditRisk.ATTACK -> KycCause(KycCauseKind.ATTACK, part.check, warning.risk)
            DiditRisk.ATTACK_SIGN -> KycCause(KycCauseKind.ATTACK_SIGN, part.check, warning.risk)
            DiditRisk.AGE -> KycCause(KycCauseKind.AGE, part.check, warning.risk)
            DiditRisk.SCREENING -> KycCause(KycCauseKind.SCREENING, part.check, warning.risk)
            DiditRisk.SUSPICIOUS -> KycCause(KycCauseKind.SUSPICIOUS, part.check, warning.risk)
            DiditRisk.UNKNOWN -> KycCause(KycCauseKind.UNKNOWN, part.check)
        }
    }

    /**
     * The matches that aren't simply [subject]'s own sessions, and whether any may be missing. Their own count too
     * beside a warning of another identity, as one of them was under another name.
     */
    private fun othersIn(part: Part, subject: String?): List<KycCause> {
        val isRenamed = part.warnings.any { DiditWarnings.isNamedIdentity(it) }
        val others =
            part.matches.filter { isRenamed || !isOwn(it, subject) }.map {
                val kind = if (it.isBlocklisted == true) KycCauseKind.BLOCKLIST else KycCauseKind.DUPLICATE
                KycCause(kind, part.check, match = matchOf(it))
            }
        val mayHide =
            part.check in WITH_MATCHES && mayHideOne(part.warnings, part.matches, DiditWarnings::isExplained)
        return others + listOfNotNull(part.hidden(null).takeIf { mayHide })
    }

    private fun isOwn(match: PersonMatch, subject: String?): Boolean =
        match.vendorData != null && match.vendorData == subject && match.isBlocklisted != true

    private fun Part.hidden(code: String?) = KycCause(KycCauseKind.DUPLICATE, check, code, null, isWhole = false)

    /** A screening that didn't simply pass, whatever it warns of: an approved session can carry a possible hit. */
    private fun openScreening(part: Part): List<KycCause> {
        val isOpen = part.check == KycCheck.SCREENING && part.status != APPROVED
        return listOfNotNull(KycCause(KycCauseKind.SCREENING, part.check).takeIf { isOpen })
    }

    private fun kindOf(document: PersonDocument): KycDocumentKind? =
        when {
            document.issuingState != KENYA -> null
            document.documentType == "Identity Card" -> nationalIdOrNull(document)
            document.documentType == "Passport" && document.documentSubtype == "EPASSPORT" -> KycDocumentKind.PASSPORT
            else -> null
        }

    private fun nationalIdOrNull(document: PersonDocument): KycDocumentKind? =
        KycDocumentKind.NATIONAL_ID.takeIf { document.documentSubtype !in NOT_NATIONAL_IDS }

    private const val APPROVED = "Approved"
    private const val KENYA = "KEN"

    private val NOT_NATIONAL_IDS = setOf("REFUGEE_ID_CARD", "DIPLOMATIC_ID_CARD")

    /** Causes that say the person may be known on another account, or barred there. */
    private val ELSEWHERE = setOf(KycCauseKind.BLOCKLIST, KycCauseKind.OTHER_IDENTITY, KycCauseKind.DUPLICATE)

    /** The checks whose result lists the sessions it matched. */
    private val WITH_MATCHES = setOf(KycCheck.DOCUMENT, KycCheck.SELFIE)

    /** For [proofsOf], the duplicates its caller judges by their matches; any other warning is a doubt. */
    private val DUPLICATES = setOf("POSSIBLE_DUPLICATED_USER", "DUPLICATED_FACE")

    /** Didit lists at most this many matches, so a full list may be hiding somebody else's. */
    private const val MOST_MATCHES = 5

    /** Parts of a longer surname: the last word alone wouldn't be the person's last name. */
    private val PARTICLES = setOf("WA", "OLE", "ARAP", "BIN", "BINTI", "AL", "EL", "ABU")
    private const val MOST_NAMES = 3
    private val WEIGHTS = listOf(7, 3, 1)
    private val DIGITS = Regex("[0-9]+")

    private val NAME = Regex("""\p{L}[\p{L}'’-]+""")
    private val MRZ_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMdd")
}
