package com.circaso.ramp.presentation.controllers

import com.circaso.ramp.presentation.dto.ConsentRequest
import com.circaso.ramp.presentation.dto.ConsentResponse
import com.circaso.ramp.presentation.mappers.toResponse
import com.circaso.ramp.presentation.services.PartnerSaleService
import com.circaso.shared.Scope
import com.circaso.web.NoBody
import com.circaso.web.authenticateOnNetwork
import com.circaso.web.docs
import com.circaso.web.principal
import com.circaso.web.respondDefault
import com.circaso.web.toDefaultResponse
import com.circaso.web.walletNetwork
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val TAG = "Ramp"
private const val SCOPE = "Scope: `app`. Network: `X-Wallet-Network`."
private const val CLOSED = "ramp.offramp_unavailable"

/** R10 (E3, decision 2026-12-31): agreeing that the payment partner is told who is paid. */
fun Route.partnerConsentController(sales: PartnerSaleService) {
    route("/ramp/offramp/consent") {
        authenticateOnNetwork(Scope.APP) {
            get {
                val result = sales.consent(call.principal().userId, call.walletNetwork())
                call.respondDefault(result.toDefaultResponse { it.toResponse() })
            }.docs<NoBody, ConsentResponse>(
                "R10 · What the payment partner is told",
                TAG,
                listOf(CLOSED),
                notes =
                    "$SCOPE Only for someone whose R1 says `offRamp.route` `PARTNER`; anyone else gets `$CLOSED`. " +
                        "Show `title` and `text` as they are: the wording lives on the server only. `required` is " +
                        "false once the person agreed to this `version`.",
            )

            post {
                val userId = call.principal().userId
                val request = call.receive<ConsentRequest>()
                val result = sales.agree(userId, call.walletNetwork(), request.version)
                call.respondDefault(result.toDefaultResponse { it.toResponse() })
            }.docs<ConsentRequest, ConsentResponse>(
                "R10 · Agree to share details with the payment partner",
                TAG,
                listOf(CLOSED, "ramp.consent_outdated", "request.malformed"),
                notes =
                    "$SCOPE Send the `version` that was on the screen, only when the person taps agree. Agreeing " +
                        "again keeps the first time. `ramp.consent_outdated` (409): the wording changed meanwhile; " +
                        "read it again and show the new one. Without it R7 answers `ramp.consent_required`.",
            )
        }
    }
}
