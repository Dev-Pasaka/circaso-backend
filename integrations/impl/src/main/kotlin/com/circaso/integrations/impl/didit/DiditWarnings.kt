package com.circaso.integrations.impl.didit

/** What one of Didit's risks says about a person, for whether they may try again and whether staff must look. */
internal enum class DiditRisk {
    /** On a list of barred documents, faces, devices or addresses, for certain or perhaps. */
    BLOCKLIST,

    /** An attack on the camera or the selfie that Didit calls proven. */
    ATTACK,

    /** A forged document, a tampered or automated device, or a tie to an attack: strong, but not proof. */
    ATTACK_SIGN,

    /** This face, or these details, were approved before as somebody of another name or birthday. */
    OTHER_IDENTITY,

    /** Seen before on another account. It may be the person's own: somebody can be a user and a merchant. */
    DUPLICATE,

    /** Too young or too old, which another try doesn't change. */
    AGE,

    /** A possible sanctions or politically exposed person hit. */
    SCREENING,

    /** Odd, and as often an honest mistake: a photo of a screen, details that don't agree. */
    SUSPICIOUS,

    /** The picture, the reading of it, the similarity or the network: nothing about who the person is. */
    ORDINARY,

    /**
     * Not in Didit's documentation when we read it. An approval with it is for staff; a decline with it is as good as
     * the check that failed, so a new code never shuts honest people out before somebody has looked it up.
     */
    UNKNOWN,
}

/**
 * Risks we don't know: the [codes] that are shaped like Didit's, and how many others are [withheld] from the log. A
 * code with a digit is withheld too, because a passport number looks just like one.
 */
internal data class UnknownRisks(val codes: Set<String>, val withheld: Int) {
    val isEmpty: Boolean get() = codes.isEmpty() && withheld == 0
}

/**
 * Didit's risk codes by what they mean to us, from its documentation of the ID, liveness, face match, screening and IP
 * warnings (docs.didit.me, read 2027-01-01). Didit adds codes; one that isn't here is [DiditRisk.UNKNOWN] until it has
 * been looked up.
 */
internal object DiditWarnings {
    fun riskOf(code: String): DiditRisk = RISKS[code] ?: DiditRisk.UNKNOWN

    /**
     * Whether [warning] ends a declined session for good. A risk Didit only noted (`information`) didn't decline it, so
     * it doesn't count, except a proven attack and a face or document that is certainly on a blocklist. A duplicate
     * counts only when it is what declined the session. A level that is missing or new is taken as a decline.
     */
    fun isFinal(warning: Warning): Boolean =
        when (riskOf(warning.risk)) {
            DiditRisk.ATTACK -> {
                true
            }

            DiditRisk.BLOCKLIST -> {
                warning.risk in CERTAIN || !isNoted(warning)
            }

            DiditRisk.ATTACK_SIGN, DiditRisk.OTHER_IDENTITY, DiditRisk.AGE -> {
                !isNoted(warning)
            }

            DiditRisk.DUPLICATE -> {
                !isNoted(warning) && warning.logType != REVIEW
            }

            DiditRisk.SCREENING, DiditRisk.SUSPICIOUS, DiditRisk.ORDINARY, DiditRisk.UNKNOWN -> {
                false
            }
        }

    /** Whether Didit only wrote [warning] down, and neither declined nor held the session for it. */
    fun isNoted(warning: Warning): Boolean = warning.logType == NOTED

    /** Whether the `matches` beside [warning] say whose the other sessions are. */
    fun isExplained(warning: Warning): Boolean = warning.risk in EXPLAINED

    /** Seen under another identity, in a session that is in the `matches` beside it: not one of the other camera's. */
    fun isNamedIdentity(warning: Warning): Boolean = warning.risk in NAMED_IDENTITIES

    /** The codes of [warnings] we don't know, for the log. */
    fun unknownIn(warnings: List<Warning>): UnknownRisks {
        val (codes, others) =
            warnings.map { it.risk }.filter { riskOf(it) == DiditRisk.UNKNOWN }.partition { CODE.matches(it) }
        return UnknownRisks(codes.toSet(), others.size)
    }

    private const val NOTED = "information"
    private const val REVIEW = "warning"
    private val CODE = Regex("[A-Z][A-Z_]{2,79}")

    /** The person's own document or face, and no doubt about it. */
    private val CERTAIN = setOf("ID_DOCUMENT_IN_BLOCKLIST", "FACE_IN_BLOCKLIST", "FRONT_CAMERA_FACE_IN_BLOCKLIST")

    /** A face that may be somebody else's, and an address or a phone that a household shares. */
    private val UNCERTAIN =
        setOf(
            "POSSIBLE_FACE_IN_BLOCKLIST",
            "POSSIBLE_FRONT_CAMERA_FACE_IN_BLOCKLIST",
            "IP_ADDRESS_IN_BLOCKLIST",
            "DEVICE_FINGERPRINT_IN_BLOCKLIST",
        )

    private val ATTACK_SIGNS =
        setOf(
            "FACE_MATCHES_LIVENESS_ATTACK",
            "FRAME_INJECTION_SUSPECTED",
            "VIRTUAL_CAMERA_DETECTED",
            "LIVENESS_VIDEO_ANOMALY",
            "PORTRAIT_MANIPULATION_DETECTED",
            "PUBLIC_DOCUMENT_IMAGE_DETECTED",
            "SPECIMEN_DOCUMENT_DETECTED",
            "BARCODE_SIGNATURE_INVALID",
            "DEVICE_LINKED_TO_LIVENESS_ATTACK",
            "DEVICE_APP_TAMPERED",
            "DEVICE_RUNTIME_HOOKING_DETECTED",
            "DEVICE_MODEL_INCONSISTENT",
            "DEVICE_EMULATOR_DETECTED",
            "DEVICE_DEBUGGER_ATTACHED",
            "AUTOMATION_FRAMEWORK_DETECTED",
        )

    private val NAMED_IDENTITIES = setOf("DUPLICATED_FACE_NAME_MISMATCH", "DUPLICATED_FACE_DOCUMENT_MISMATCH")

    private val OTHER_IDENTITIES =
        NAMED_IDENTITIES +
            setOf(
                "FRONT_CAMERA_DUPLICATED_FACE_NAME_MISMATCH",
                "FRONT_CAMERA_DUPLICATED_FACE_DOCUMENT_MISMATCH",
            )

    /** Duplicates that `matches` explains: whose the other sessions are. */
    private val EXPLAINED = setOf("POSSIBLE_DUPLICATED_USER", "DUPLICATED_FACE", "POSSIBLE_DUPLICATED_FACE")

    /** Duplicates of the face seen while the document was photographed. Their list is another one, which isn't read. */
    private val UNEXPLAINED = setOf("FRONT_CAMERA_DUPLICATED_FACE", "POSSIBLE_FRONT_CAMERA_DUPLICATED_FACE")

    private val AGES = setOf("MINIMUM_AGE_NOT_MET", "MAXIMUM_AGE_EXCEEDED", "AGE_BELOW_MINIMUM")

    private val SUSPICIOUS =
        setOf(
            "SCREEN_CAPTURE_DETECTED",
            "PRINTED_COPY_DETECTED",
            "DOCUMENT_SIDES_MISMATCH",
            "DATA_INCONSISTENT",
            "MRZ_AND_DATA_EXTRACTED_FROM_OCR_NOT_SAME",
            "DOCUMENT_NAME_DIFFERENT_FROM_OTHER_APPROVED_DOCUMENTS",
            "ID_VERIFICATION_DATA_MISMATCH_BETWEEN_DOCUMENTS",
            "LOW_FRONT_CAMERA_FACE_MATCH_SIMILARITY",
            "FRONT_CAMERA_CAPTURED_DOCUMENT",
            "EXTERNAL_CAPTURE_DEVICE_DETECTED",
            "SCREEN_CAPTURE_DURING_CAPTURE",
            "DEVICE_ROOTED_OR_JAILBROKEN",
            "DEVICE_INTEGRITY_SIGNALS_MISSING",
        )

    private val DOCUMENT_READING =
        setOf(
            "DOCUMENT_EXPIRED",
            "IMAGE_QUALITY_TOO_LOW",
            "IMAGE_RESOLUTION_TOO_LOW",
            "IMAGE_TOO_BLURRY",
            "IMAGE_TOO_BRIGHT",
            "IMAGE_TOO_DARK",
            "DOCUMENT_NOT_FULLY_VISIBLE",
            "DOCUMENT_OCCLUSION_DETECTED",
            "CRITICAL_FIELD_OCCLUSION_DETECTED",
            "DOCUMENT_BACK_SIDE_NOT_AVAILABLE",
            "FRONT_SIDE_UPLOADED_WHEN_BACK_EXPECTED",
            "DOCUMENT_HAS_NO_PORTRAIT",
            "PORTRAIT_IMAGE_NOT_DETECTED",
            "DOCUMENT_LIVENESS_NOT_COMPUTED",
            "DOCUMENT_SELFIE_FACE_SEARCH_UNAVAILABLE",
            "SELFIE_MATCH_NOT_COMPUTED",
            "DOCUMENT_NOT_SUPPORTED_FOR_APPLICATION",
            "COULD_NOT_DETECT_DOCUMENT_TYPE",
            "COULD_NOT_RECOGNIZE_DOCUMENT",
            "INVALID_DATE",
            "NAME_NOT_DETECTED",
            "DATE_OF_BIRTH_NOT_DETECTED",
            "DOCUMENT_NUMBER_NOT_DETECTED",
            "EXPIRATION_DATE_NOT_DETECTED",
            "AGE_NOT_DETECTED",
            "MRZ_NOT_DETECTED",
            "MRZ_VALIDATION_FAILED",
            "QR_NOT_DETECTED",
            "QR_VALIDATION_FAILED",
            "BARCODE_NOT_DETECTED",
            "BARCODE_VALIDATION_FAILED",
            "DOCUMENT_NUMBER_FORMAT_MISMATCH",
            "PERSONAL_NUMBER_FORMAT_MISMATCH",
            "FULL_NAME_MISMATCH_WITH_PROVIDED",
            "DOB_MISMATCH_WITH_PROVIDED",
            "GENDER_MISMATCH_WITH_PROVIDED",
            "COUNTRY_MISMATCH_WITH_PROVIDED",
            "NATIONALITY_MISMATCH_WITH_PROVIDED",
            "IDENTIFICATION_NUMBER_MISMATCH_WITH_PROVIDED",
            "UNPARSED_ADDRESS",
            "ID_DOCUMENT_IN_ALLOWLIST",
        )

    private val SELFIES_AND_NETWORK =
        setOf(
            "NO_FACE_DETECTED",
            "NO_FACE_IN_SELFIE",
            "MULTIPLE_FACES_DETECTED",
            "LOW_LIVENESS_SCORE",
            "LOW_FACE_QUALITY",
            "LOW_FACE_LUMINANCE",
            "HIGH_FACE_LUMINANCE",
            "LIVENESS_MAX_ATTEMPTS_EXCEEDED",
            "LOW_FACE_MATCH_SIMILARITY",
            "FACE_MATCH_NOT_COMPUTED",
            "FACE_MATCH_MAX_ATTEMPTS_EXCEEDED",
            "NO_REFERENCE_IMAGE",
            "FACE_IN_ALLOWLIST",
            "POSSIBLE_FACE_IN_ALLOWLIST",
            "COULD_NOT_PERFORM_AML_SCREENING",
            "PRIVATE_NETWORK_DETECTED",
            "COUNTRY_FROM_DOCUMENT_DOES_NOT_MATCH_COUNTRY_FROM_IP",
            "EXPECTED_IP_ADDRESS_MISMATCH",
            "IP_LOCATION_NOT_ALLOWED",
            "IP_ADDRESS_IN_ALLOWLIST",
            "DEVICE_FINGERPRINT_IN_ALLOWLIST",
            // One phone or one address for a household, or for a person's two accounts.
            "DUPLICATED_IP_ADDRESS",
            "DUPLICATED_DEVICE_FINGERPRINT",
            "DEVICE_RECOVERED_HIGH_CONFIDENCE",
        )

    private val RISKS: Map<String, DiditRisk> =
        mapOf(
            DiditRisk.BLOCKLIST to CERTAIN + UNCERTAIN,
            DiditRisk.ATTACK to setOf("LIVENESS_FACE_ATTACK", "INJECTION_ATTACK_DETECTED"),
            DiditRisk.ATTACK_SIGN to ATTACK_SIGNS,
            DiditRisk.OTHER_IDENTITY to OTHER_IDENTITIES,
            DiditRisk.DUPLICATE to EXPLAINED + UNEXPLAINED,
            DiditRisk.AGE to AGES,
            DiditRisk.SCREENING to setOf("POSSIBLE_MATCH_FOUND"),
            DiditRisk.SUSPICIOUS to SUSPICIOUS,
            DiditRisk.ORDINARY to DOCUMENT_READING + SELFIES_AND_NETWORK,
        ).flatMap { (risk, codes) -> codes.map { it to risk } }.toMap()
}
