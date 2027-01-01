package com.circaso.ramp.presentation.controllers

import com.circaso.ramp.presentation.dto.ConsentRequest
import com.circaso.ramp.presentation.dto.PartnerKycPageResponse
import com.circaso.ramp.presentation.dto.PartnerKycResponse
import com.circaso.ramp.presentation.mappers.toResponse
import com.circaso.ramp.presentation.services.PartnerKycService
import com.circaso.shared.Scope
import com.circaso.web.NoBody
import com.circaso.web.authenticateOnNetwork
import com.circaso.web.docs
import com.circaso.web.principal
import com.circaso.web.respondDefault
import com.circaso.web.toDefaultResponse
import com.circaso.web.walletNetwork
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val TAG = "Ramp"
private const val SCOPE = "Scope: `app`. Network: `X-Wallet-Network`."
private const val CLOSED = "ramp.partner_kyc_closed"
private val REFUSALS =
    listOf("ramp.partner_kyc_unavailable", "ramp.email_unconfirmed", "ramp.blocked", "ramp.account_restricted")

/** R11 (2027-01-01): the identity check of the payment partner somebody tops up through, on the partner's own page. */
fun Route.partnerKycController(checks: PartnerKycService) {
    route("/ramp/partner-kyc") {
        authenticateOnNetwork(Scope.APP) {
            get {
                val result = checks.view(call.principal().userId, call.walletNetwork())
                call.respondDefault(result.toDefaultResponse { it.toResponse() })
            }.docs<NoBody, PartnerKycResponse>(
                "R11 · Where I stand with the payment partner's check",
                TAG,
                REFUSALS,
                notes =
                    "$SCOPE `state`: `OFF` (not offered: hide it), `VERIFY_FIRST` (R0 comes first), `CONSENT` (show " +
                        "`consent` as it is, then agree), `NEEDS_PAGE` (open the partner's page), `PENDING`, " +
                        "`PASSED`, `NOT_NEEDED`, `HELD` (Circaso is looking at it) or `LIMIT` (no tries left; " +
                        "waiting gives none). It speaks of the person in general; one order's amount is answered " +
                        "with the order. The partner is asked at most every five seconds.",
            )

            get("page") {
                // The link is its person's alone, and good once: nothing between us and the app may keep it.
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result = checks.page(call.principal().userId, call.walletNetwork())
                call.respondDefault(result.toDefaultResponse { it.toResponse() })
            }.docs<NoBody, PartnerKycPageResponse>(
                "R11 · A link to the payment partner's own page",
                TAG,
                REFUSALS + CLOSED,
                notes =
                    "$SCOPE Ask on every tap and open `url` in the system's in-app browser; never keep, log or share " +
                        "it. `url` is null when there is nothing to open: use `state`. Read R11 again when the " +
                        "browser closes.",
            )

            post("consent") {
                val userId = call.principal().userId
                val request = call.receive<ConsentRequest>()
                val result = checks.agree(userId, call.walletNetwork(), request.version)
                call.respondDefault(result.toDefaultResponse { it.toResponse() })
            }.docs<ConsentRequest, PartnerKycResponse>(
                "R11 · Agree that the payment partner is told who I am",
                TAG,
                REFUSALS + listOf(CLOSED, "ramp.kyc_required", "ramp.consent_outdated", "request.malformed"),
                notes =
                    "$SCOPE Send the `version` that was on the screen, only when the person taps agree. The partner " +
                        "is then asked about them at once, and the answer is R11's. `ramp.partner_kyc_unavailable` " +
                        "after it: the agreement is kept; read R11 again.",
            )
        }
    }
}
