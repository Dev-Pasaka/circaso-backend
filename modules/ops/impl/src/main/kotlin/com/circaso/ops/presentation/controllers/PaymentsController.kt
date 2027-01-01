package com.circaso.ops.presentation.controllers

import com.circaso.ops.domain.models.Permission
import com.circaso.ops.presentation.dto.PartnerCheckResponse
import com.circaso.ops.presentation.dto.PartnerKycStandingsResponse
import com.circaso.ops.presentation.dto.PaymentPreviewRequest
import com.circaso.ops.presentation.dto.PaymentPreviewResponse
import com.circaso.ops.presentation.dto.PaymentSettingsResponse
import com.circaso.ops.presentation.dto.UpdatePaymentSettingsRequest
import com.circaso.ops.presentation.mappers.FORBIDDEN
import com.circaso.ops.presentation.mappers.MALFORMED
import com.circaso.ops.presentation.mappers.TAG_PAYMENTS
import com.circaso.ops.presentation.mappers.actor
import com.circaso.ops.presentation.mappers.malformed
import com.circaso.ops.presentation.mappers.parseUserId
import com.circaso.ops.presentation.mappers.roles
import com.circaso.ops.presentation.mappers.toPaymentPreview
import com.circaso.ops.presentation.mappers.toResponse
import com.circaso.ops.presentation.mappers.toStandings
import com.circaso.ops.presentation.mappers.toUpdate
import com.circaso.ops.presentation.services.PaymentsService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.flatMap
import com.circaso.shared.map
import com.circaso.shared.networkFilter
import com.circaso.web.NoBody
import com.circaso.web.docs
import com.circaso.web.respondDefault
import com.circaso.web.staffOnly
import com.circaso.web.toDefaultResponse
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route

private const val NETWORK = "`?network=MAINNET|TESTNET` is required."

private suspend fun paymentsNetwork(): Resource<Network> =
    networkFilter()?.let { Resource.success(it) } ?: malformed("network", "is required: MAINNET or TESTNET")

/**
 * Payments for staff (decision 2026-12-31): whether people may cash out through a partner, which partners and in what
 * order, who may try it first, and what a partner offers right now. FINANCE and ADMIN read (`payments.read`); ADMIN
 * changes (`payments.manage`), with a reason, audited by name.
 */
fun Route.paymentsController(payments: PaymentsService) {
    route("/ops/payments") {
        staffOnly(Permission.PAYMENTS_READ.roles) { paymentsReads(payments) }
        staffOnly(Permission.PAYMENTS_MANAGE.roles) { paymentsWrites(payments) }
    }
}

private fun Route.paymentsReads(payments: PaymentsService) {
    get("settings") {
        val result = paymentsNetwork().flatMap { payments.settings(it) }
        call.respondDefault(result.toDefaultResponse { it.toResponse() })
    }.docs<NoBody, PaymentSettingsResponse>(
        "OPS · A network's payment settings",
        TAG_PAYMENTS,
        listOf(MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} $NETWORK `offRampState`: `OFF` (nobody starts a payout), `PREVIEW` (only " +
                "the preview list) or `ON`. A network starts `OFF` with no partner. There are no limits to set: " +
                "the partner's live ones apply. " +
                "`ordersAllowed` is how many more orders may be made, whatever the state. `onRampState` and " +
                "`onRampPartners` are the same switch for topping up, with the same preview list.",
    )

    get("preview") {
        val result = paymentsNetwork().flatMap { network -> payments.previewAccess(network).map { it to network } }
        call.respondDefault(result.toDefaultResponse { (people, network) -> people.toPaymentPreview(network) })
    }.docs<NoBody, PaymentPreviewResponse>(
        "OPS · Who may cash out while payments are in PREVIEW",
        TAG_PAYMENTS,
        listOf(MALFORMED, FORBIDDEN),
        notes = "${roles("FINANCE", "ADMIN")} $NETWORK Newest first.",
    )

    get("partner-kyc/{userId}") {
        val result =
            paymentsNetwork().flatMap { network ->
                parseUserId(call.parameters["userId"]).flatMap { userId ->
                    payments.partnerKyc(call.actor(), userId, network).map { it.toStandings(userId, network) }
                }
            }
        call.respondDefault(result.toDefaultResponse { it })
    }.docs<NoBody, PartnerKycStandingsResponse>(
        "OPS · Where someone stands with the payment partners' identity checks",
        TAG_PAYMENTS,
        listOf("ops.user_not_found", MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} $NETWORK As it was last read: it asks no partner. Empty for someone who " +
                "never agreed to one. Audited.",
    )

    get("partners/{name}/check") {
        val name = call.parameters["name"].orEmpty()
        val result = paymentsNetwork().flatMap { payments.check(name, it) }
        call.respondDefault(result.toDefaultResponse { it.toResponse() })
    }.docs<NoBody, PartnerCheckResponse>(
        "OPS · What a payment partner offers right now",
        TAG_PAYMENTS,
        listOf("payments.partner_unknown", MALFORMED, FORBIDDEN),
        notes =
            "${roles("FINANCE", "ADMIN")} $NETWORK Asks the partner live for its routes and limits, and compares its " +
                "USDC contract with ours. `closed` says why a route is never used. It only reads: no quote, no " +
                "order, and nobody is named to the partner.",
    )
}

private fun Route.paymentsWrites(payments: PaymentsService) {
    put("settings") {
        val request = call.receive<UpdatePaymentSettingsRequest>()
        val result =
            paymentsNetwork().flatMap { payments.updateSettings(call.actor(), request.toUpdate(it), request.reason) }
        call.respondDefault(result.toDefaultResponse { it.after.toResponse() })
    }.docs<UpdatePaymentSettingsRequest, PaymentSettingsResponse>(
        "OPS · Change a network's payment settings",
        TAG_PAYMENTS,
        listOf(
            "ops.reason_required",
            "payments.settings_invalid",
            "payments.settings_changed",
            "payments.top_up_wording_not_approved",
            MALFORMED,
            FORBIDDEN,
        ),
        notes =
            "${roles("ADMIN")} $NETWORK Replaces the whole settings; audited with the reason and what changed. " +
                "`offRampPartners` are tried in the order given and must be in `offered`. A `version` that is no " +
                "longer the one in force is `payments.settings_changed`. In force everywhere within about ten " +
                "seconds. Switching off stops new payouts only: those already started are finished. Turning " +
                "payments `OFF` is accepted even when a partner is no longer in `offered`. `ordersAllowed` left out " +
                "stays as it is; each order takes one. `onRampState` and `onRampPartners` left out stay as they are. " +
                "`ON` needs a partner that is ready with an approved wording, else " +
                "`payments.top_up_wording_not_approved`; use `PREVIEW` until then.",
    )

    put("preview/{userId}") {
        val request = call.receive<PaymentPreviewRequest>()
        val result =
            paymentsNetwork().flatMap { network ->
                parseUserId(call.parameters["userId"])
                    .flatMap {
                        payments.setPreviewAccess(call.actor(), it, network, request.enabled, request.reason)
                    }.map { it to network }
            }
        call.respondDefault(result.toDefaultResponse { (people, network) -> people.toPaymentPreview(network) })
    }.docs<PaymentPreviewRequest, PaymentPreviewResponse>(
        "OPS · Let someone cash out while payments are in PREVIEW, or stop them",
        TAG_PAYMENTS,
        listOf("ops.reason_required", "ops.user_not_found", MALFORMED, FORBIDDEN),
        notes = "${roles("ADMIN")} $NETWORK Audited with the reason; answers with the list afterwards.",
    )
}
