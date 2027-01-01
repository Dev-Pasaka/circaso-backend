package com.circaso.integrations.impl.didit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

// Didit's request and response bodies, as Didit names them (docs.didit.me, read 2026-11-22). They never leave this
// package. Answers are read leniently: Didit adds fields often, and every field we don't name is ignored. Nothing
// here is ever logged: a decision carries a person's name, face and document.

internal val diditJson =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        explicitNulls = false
    }

/** `POST /v3/session/`. The workflow decides which checks run; `vendor_data` is our own reference for the person. */
@Serializable
internal data class CreateSessionBody(
    @SerialName("workflow_id") val workflowId: String,
    @SerialName("vendor_data") val vendorData: String,
    val callback: String? = null,
    /** Seconds the session's link stays valid: 3 600 (an hour) to 2 419 200 (four weeks). */
    @SerialName("session_expiration_time") val sessionExpirationTime: Long? = null,
) {
    override fun toString(): String = "CreateSessionBody(***)"
}

/** The `201` of `POST /v3/session/`. The token is what the native SDK starts with; the hosted page is `url`. */
@Serializable
internal data class CreateSessionReply(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("session_token") val sessionToken: String = "",
    val url: String = "",
    @SerialName("expires_at") val expiresAt: String? = null,
) {
    override fun toString(): String = "CreateSessionReply(***)"
}

/**
 * `GET /v3/session/{id}/decision/`, the V3 shape: every feature's result is a plural array (never the V2 singular
 * fields). Only what a verification rests on is read: the session's status, our reference, and for the document its
 * issuing state, type and number. Names and dates of birth are decoded only by [PersonReply]; images never are.
 */
@Serializable
internal data class DecisionReply(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("session_kind") val sessionKind: String? = null,
    val status: String = "",
    @SerialName("vendor_data") val vendorData: String? = null,
    @SerialName("id_verifications") val idVerifications: List<IdVerification>? = null,
    @SerialName("liveness_checks") val livenessChecks: List<PersonLiveness>? = null,
    @SerialName("face_matches") val faceMatches: List<FeatureResult>? = null,
    @SerialName("aml_screenings") val amlScreenings: List<FeatureResult>? = null,
    /** The network and device the session came from, filled in by [decisionIn]. */
    @Transient val ipAnalyses: List<FeatureResult>? = null,
) {
    override fun toString(): String = "DecisionReply(***)"
}

@Serializable
internal data class IdVerification(
    val status: String = "",
    @SerialName("document_type") val documentType: String? = null,
    @SerialName("document_number") val documentNumber: String? = null,
    /** ISO 3166-1 alpha-3 (`KEN`). */
    @SerialName("issuing_state") val issuingState: String? = null,
    @SerialName("document_subtype") val documentSubtype: String? = null,
    @SerialName("personal_number") val personalNumber: String? = null,
    @Serializable(with = ZoneNumbersIfRead::class) val mrz: ZoneNumbers? = null,
    @Serializable(with = Warnings::class) val warnings: List<Warning>? = null,
    /** Sessions with the same document: whose they are, never what they show. */
    @Serializable(with = Matches::class) val matches: List<PersonMatch>? = null,
) {
    override fun toString(): String = "IdVerification(***)"
}

/** Of a passport's machine-readable zone, only the personal number and the check digit over it. */
@Serializable
internal data class ZoneNumbers(
    @SerialName("personal_number") val personalNumber: String? = null,
    @SerialName("optional_data_hash") val optionalDataHash: String? = null,
) {
    override fun toString(): String = "ZoneNumbers(***)"
}

/**
 * The same decision, read for the person's own details ([DiditPersonRules]). Apart from [DecisionReply] so that the
 * everyday read of a decision still never decodes a name or a date of birth.
 */
@Serializable
internal data class PersonReply(
    val status: String = "",
    /** Our own reference for the person the session is about. */
    @SerialName("vendor_data") val vendorData: String? = null,
    @SerialName("liveness_checks") val livenessChecks: List<PersonLiveness>? = null,
    @SerialName("id_verifications") val idVerifications: List<PersonDocument>? = null,
    @SerialName("face_matches") val faceMatches: List<FeatureResult>? = null,
    @SerialName("aml_screenings") val amlScreenings: List<FeatureResult>? = null,
    /** As on [DecisionReply], filled in by [personIn]. */
    @Transient val ipAnalyses: List<FeatureResult>? = null,
) {
    override fun toString(): String = "PersonReply(***)"
}

@Serializable
internal data class PersonDocument(
    val status: String = "",
    @SerialName("document_type") val documentType: String? = null,
    @SerialName("document_subtype") val documentSubtype: String? = null,
    @SerialName("issuing_state") val issuingState: String? = null,
    @SerialName("document_number") val documentNumber: String? = null,
    @SerialName("personal_number") val personalNumber: String? = null,
    @SerialName("first_name") val firstName: String? = null,
    @SerialName("last_name") val lastName: String? = null,
    /** `YYYY-MM-DD`. */
    @SerialName("date_of_birth") val dateOfBirth: String? = null,
    @Serializable(with = PersonMrzIfRead::class) val mrz: PersonMrz? = null,
    @Serializable(with = Warnings::class) val warnings: List<Warning>? = null,
    @Serializable(with = Matches::class) val matches: List<PersonMatch>? = null,
) {
    override fun toString(): String = "PersonDocument(***)"
}

/** The selfie's result, read for the other sessions the same face was seen in. */
@Serializable
internal data class PersonLiveness(
    @Serializable(with = Warnings::class) val warnings: List<Warning>? = null,
    @Serializable(with = Matches::class) val matches: List<PersonMatch>? = null,
    val status: String = "",
)

/**
 * Another session Didit thinks is the same person, by whose it is: [vendorData] is our own reference. That a match
 * names its [sessionId] was seen in two live answers (2027-01-01); without it no face is ever linked to a session.
 */
@Serializable
internal data class PersonMatch(
    @SerialName("vendor_data") val vendorData: String? = null,
    @SerialName("is_blocklisted") val isBlocklisted: Boolean? = null,
    @SerialName("session_id") val sessionId: String? = null,
) {
    /** It says whose it is and in which session, or there is nobody to look up. */
    val isReadable: Boolean get() = vendorData != null || sessionId != null
}

/** The machine-readable zone. [personalNumber] and [optionalDataHash] are a passport's. */
@Serializable
internal data class PersonMrz(
    @SerialName("document_number") val documentNumber: String? = null,
    @SerialName("personal_number") val personalNumber: String? = null,
    /** The check digit over the passport's personal number. */
    @SerialName("optional_data_hash") val optionalDataHash: String? = null,
    /** `YYMMDD`. */
    @SerialName("birth_date") val birthDate: String? = null,
) {
    override fun toString(): String = "PersonMrz(***)"
}

/** One feature's result, of which only its own status and its warnings are read. */
@Serializable
internal data class FeatureResult(
    val status: String = "",
    @Serializable(with = Warnings::class) val warnings: List<Warning>? = null,
)

/** The same decision, read for the device and network it came from and nothing else ([deviceResultsIn]). */
@Serializable
private data class DeviceReply(
    @SerialName("ip_analyses") val ipAnalyses: List<FeatureResult>? = null,
)

/**
 * The device and network results in a decision's [text]. They are read apart from the checks: a shape we don't know must
 * not make the whole decision unreadable, or nobody could be approved. Then there is one result with a risk nobody
 * knows, which the people on call hear of and which hands nobody to a partner.
 */
private fun deviceResultsIn(text: String): List<FeatureResult>? =
    runCatching { diditJson.decodeFromString(DeviceReply.serializer(), text).ipAnalyses }
        .getOrDefault(listOf(FeatureResult(warnings = listOf(Warning()))))

internal fun decisionIn(text: String): DecisionReply =
    diditJson.decodeFromString(DecisionReply.serializer(), text).copy(ipAnalyses = deviceResultsIn(text))

internal fun personIn(text: String): PersonReply =
    diditJson.decodeFromString(PersonReply.serializer(), text).copy(ipAnalyses = deviceResultsIn(text))

/**
 * `GET /v3/session/{id}/features/overrides/`, of which only where the person is in the flow is read (docs.didit.me →
 * List Feature Overrides, read 2026-11-23): `person_in_flow` is true while the session is `Not Started`,
 * `In Progress` or `Resubmitted` and the person has not finished; `flow_finished_at` is when they last finished, null
 * while they are still in it (a resubmission included). The overrides themselves are never decoded.
 */
@Serializable
internal data class FlowReply(
    @SerialName("person_in_flow") val personInFlow: Boolean? = null,
    @SerialName("flow_finished_at") val flowFinishedAt: String? = null,
)

/**
 * A risk signal on a feature: [risk] is Didit's stable code (`DOCUMENT_EXPIRED`), [logType] what the workflow did with
 * it: `error` (declined for it), `warning` (sent to review) or `information` (only noted).
 */
@Serializable
internal data class Warning(
    val risk: String = "",
    @SerialName("log_type") val logType: String? = null,
)

/**
 * A webhook delivery's envelope: who sent what about which session. The `decision` it may carry is never read: the
 * ramp asks Didit for the decision itself before it acts.
 */
@Serializable
internal data class WebhookEnvelope(
    @SerialName("event_id") val eventId: String = "",
    @SerialName("webhook_type") val webhookType: String = "",
    /** Unix seconds when Didit dispatched this delivery; inside the signed body. */
    val timestamp: Long? = null,
    /** `live` or `sandbox`: which of our two Didit applications the delivery is from. */
    val environment: String = "",
    @SerialName("session_id") val sessionId: String = "",
    /** `business` on a business-verification session, which the ramp never starts. */
    @SerialName("session_kind") val sessionKind: String? = null,
) {
    override fun toString(): String = "WebhookEnvelope($webhookType)"
}

// An item we can't read is never taken as good: it hands nobody to a partner and sends a recovery to staff.

/** An unread warning keeps its risk where that can be read, else it is a risk nobody knows. */
internal object Warnings : TolerantList<Warning, RiskAlone>(
    item = Warning.serializer(),
    part = RiskAlone.serializer(),
    unread = { Warning(it?.risk.orEmpty()) },
)

/** An unread match is somebody nobody can name, never the person's own; a blocklist it does say is kept. */
internal object Matches : TolerantList<PersonMatch, BlocklistAlone>(
    item = PersonMatch.serializer(),
    part = BlocklistAlone.serializer(),
    unread = { PersonMatch(isBlocklisted = it?.isBlocklisted) },
)

internal object ZoneNumbersIfRead : TolerantValue<ZoneNumbers>(ZoneNumbers.serializer())

internal object PersonMrzIfRead : TolerantValue<PersonMrz>(PersonMrz.serializer())

@Serializable
internal data class RiskAlone(val risk: String = "")

@Serializable
internal data class BlocklistAlone(
    @SerialName("is_blocklisted") val isBlocklisted: Boolean? = null,
)
