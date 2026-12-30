package com.circaso.ramp.presentation.controllers

import com.circaso.ramp.presentation.dto.KesWithdrawRequest
import com.circaso.ramp.presentation.dto.KesWithdrawalResponse
import com.circaso.ramp.presentation.dto.KesWithdrawalsResponse
import com.circaso.ramp.presentation.dto.PayoutNumberRequest
import com.circaso.ramp.presentation.dto.PayoutNumberResponse
import com.circaso.ramp.presentation.dto.PayoutNumbersResponse
import com.circaso.ramp.presentation.dto.PinRequest
import com.circaso.ramp.presentation.dto.RemovedResponse
import com.circaso.ramp.presentation.mappers.idOf
import com.circaso.ramp.presentation.mappers.pinOf
import com.circaso.ramp.presentation.mappers.toAssertion
import com.circaso.ramp.presentation.mappers.toCommand
import com.circaso.ramp.presentation.mappers.toResponse
import com.circaso.ramp.presentation.services.KesWithdrawalService
import com.circaso.ramp.presentation.support.merchantId
import com.circaso.ramp.presentation.support.merchantNetwork
import com.circaso.shared.flatMap
import com.circaso.web.NoBody
import com.circaso.web.docs
import com.circaso.web.respondDefault
import com.circaso.web.toDefaultResponse
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val TAG = "Merchant portal"
private const val SESSION = "Needs `X-Merchant-Session`."
private const val STEP_UP =
    "Once you have a passkey, also `passkey: { challengeId, credential }` from `POST /security/step-up`"
private const val DEFAULT_LIMIT = 20
private const val MAX_LIMIT = 100
private val PIN_AND_STEP_UP =
    listOf(
        "ramp.pin_invalid",
        "ramp.pin_locked",
        "ramp.vault_unavailable",
        "ramp.step_up_required",
        "ramp.step_up_invalid",
        "ramp.passkey_required",
        "request.malformed",
    )

/**
 * M-Pesa withdrawals from the FinoQ payment wallet (2026-12-30): RM22, the M-Pesa numbers a merchant may withdraw to
 * (each usable only after a cooling-off delay), and RM23, withdrawals of the payment wallet's free shillings to one of
 * them. Inside the merchant session group.
 */
fun Route.kesWithdrawalController(withdrawals: KesWithdrawalService) {
    route("/payout-numbers") {
        get {
            val result = withdrawals.numbers(call.merchantId(), call.merchantNetwork())
            call.respondDefault(result.toDefaultResponse { it.toResponse() })
        }.docs<NoBody, PayoutNumbersResponse>(
            "RM22 · Your M-Pesa withdrawal numbers",
            TAG,
            listOf("ramp.session_invalid"),
            notes =
                "$SESSION The M-Pesa numbers you saved for withdrawing from your FinoQ payment wallet, newest first " +
                    "(removed ones are not listed; numbers are only ever shown masked), `delayHours` (how long a new " +
                    "one waits before it can be used) and `max` (how many you may keep). The same on both networks.",
        )

        post {
            val request = call.receive<PayoutNumberRequest>()
            val result =
                request.toCommand().flatMap { withdrawals.add(call.merchantId(), call.merchantNetwork(), it) }
            call.respondDefault(result.toDefaultResponse { it.toResponse(it.createdAt) })
        }.docs<PayoutNumberRequest, PayoutNumberResponse>(
            "RM22 · Save an M-Pesa number",
            TAG,
            listOf(
                "ramp.phone_invalid",
                "ramp.destination_exists",
                "ramp.destinations_full",
                "ramp.merchant_not_approved",
                "ramp.merchant_setup_incomplete",
                "ramp.withdrawals_locked",
            ) + PIN_AND_STEP_UP,
            notes =
                "$SESSION $STEP_UP (`ADD_PAYOUT_NUMBER`, with `phone` and `label`). `{ phone, label, pin }`: a " +
                    "Kenyan mobile number (`07…`, `01…`, `254…` or `+254…`), a label of 1 to 40 characters and your " +
                    "PIN. It can be withdrawn to from `usableAt`, the cooling-off delay after now (24 hours unless " +
                    "Circaso changed it), your contact phone included. Numbers can't be edited: remove one and add " +
                    "it again. Each change emails you.",
        )

        post("{numberId}/remove") {
            val request = call.receive<PinRequest>()
            val result =
                idOf(call.parameters["numberId"], "numberId").flatMap { id ->
                    pinOf(request.pin).flatMap { pin ->
                        withdrawals.remove(call.merchantId(), id, pin, request.passkey?.toAssertion())
                    }
                }
            call.respondDefault(result.toDefaultResponse { RemovedResponse(true) })
        }.docs<PinRequest, RemovedResponse>(
            "RM22 · Remove an M-Pesa number",
            TAG,
            listOf("ramp.destination_not_found") + PIN_AND_STEP_UP,
            notes =
                "$SESSION `{ pin }`; $STEP_UP (`REMOVE_PAYOUT_NUMBER`, with `destinationId` = the number's id). " +
                    "Withdrawals already made to it keep their record. Adding it again restarts the delay.",
        )
    }

    route("/kes-withdrawals") {
        post {
            val request = call.receive<KesWithdrawRequest>()
            val key =
                call.request
                    .header("Idempotency-Key")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            val result =
                request.toCommand(key).flatMap {
                    withdrawals.withdraw(call.merchantId(), call.merchantNetwork(), it)
                }
            call.respondDefault(result.toDefaultResponse { it.toResponse() })
        }.docs<KesWithdrawRequest, KesWithdrawalResponse>(
            "RM23 · Withdraw from your FinoQ payment wallet to M-Pesa",
            TAG,
            listOf(
                "ramp.amount_invalid",
                "ramp.insufficient_balance",
                "ramp.limit_exceeded",
                "ramp.destination_not_found",
                "ramp.destination_not_ready",
                "ramp.kes_withdrawal_in_progress",
                "ramp.balance_unavailable",
                "ramp.collections_unavailable",
                "ramp.merchant_not_approved",
                "ramp.merchant_setup_incomplete",
                "ramp.withdrawals_locked",
            ) + PIN_AND_STEP_UP,
            notes =
                "$SESSION $STEP_UP (`WITHDRAW_KES`, with `destinationId` = the number's id and `amountMinor`). " +
                    "`{ amountMinor, numberId, pin }` with an `Idempotency-Key` (the same key is the same " +
                    "withdrawal). KES 10 to 150,000 in whole shillings, at most KES 300,000 a day (Nairobi). Only " +
                    "the FinoQ payment wallet's **free** shillings: what open sales hold and this payout's fee are " +
                    "never withdrawn. Online or offline (the PIN unlocks your account for it). It is sent at once " +
                    "and only once; poll `GET /kes-withdrawals/{withdrawalId}` while it is `SENDING`, `ACCEPTED` " +
                    "or `UNKNOWN`. One at a time. Needs your FinoQ account id (RM5b).",
        )

        get {
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
            val result = withdrawals.withdrawals(call.merchantId(), limit)
            call.respondDefault(result.toDefaultResponse { it.toResponse() })
        }.docs<NoBody, KesWithdrawalsResponse>(
            "RM23 · Your M-Pesa withdrawals",
            TAG,
            listOf("ramp.session_invalid"),
            notes =
                "$SESSION Newest first, `?limit=` (20, at most 100). `limits`: the least and most a withdrawal " +
                    "may be, the daily cap and what you withdrew today (Nairobi day; not-sent and failed ones " +
                    "left out).",
        )

        get("{withdrawalId}") {
            val result =
                idOf(call.parameters["withdrawalId"], "withdrawalId").flatMap {
                    withdrawals.withdrawal(call.merchantId(), it)
                }
            call.respondDefault(result.toDefaultResponse { it.toResponse() })
        }.docs<NoBody, KesWithdrawalResponse>(
            "RM23 · One M-Pesa withdrawal",
            TAG,
            listOf("ramp.withdrawal_not_found", "request.malformed"),
            notes = "$SESSION While it is open, FinoQ is asked what became of it (at most every 3 seconds).",
        )
    }
}
