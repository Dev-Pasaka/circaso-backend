package com.circaso.payments.domain.support

import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PromptSeen
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpCharge
import com.circaso.payments.domain.models.TopUpReason
import com.circaso.payments.domain.models.TopUpState
import java.time.Duration
import java.time.Instant

/**
 * What the person may do about a top-up now. Another prompt is another request for the same money, so one is offered
 * only when the partner's own word and our record of what was sent both allow it. A request past the partner's cap ends
 * the order, so the last one is never a repeat of ours. Our first may be it: otherwise nobody could pay such an order.
 * A repeat is never offered without "I've paid" beside it, nor to somebody who typed the code of their payment.
 */
class TopUpActions private constructor(
    val sendPrompt: Boolean,
    val sendAgain: Boolean,
    val sendAgainAt: Instant?,
    val confirm: Boolean,
    val confirmAt: Instant?,
    val cancel: Boolean,
    val mpesaCode: Boolean,
    /** Which prompt the next one would be. */
    val attempt: Int,
    /** It waits for a payment nobody is known to have been asked for, and nobody can be: for staff. */
    val isUnpayable: Boolean,
    /** As [isUnpayable], and the partner said since that no prompt went: only then may the person start again. */
    val noPrompt: Boolean,
) {
    companion object {
        private val TIMEOUT: Duration = Duration.ofSeconds(60)
        private val SHORTEST: Duration = Duration.ofSeconds(15)
        private val LONGEST: Duration = Duration.ofSeconds(120)
        private val SETTLES_IN: Duration = Duration.ofMinutes(1)

        fun of(
            order: TopUp,
            calls: List<PartnerCall>,
            now: Instant,
        ): TopUpActions {
            // One that provably never left may go again, so it stands in nobody's way.
            val sent = calls.filter { it.outcome != CallOutcome.NOT_SENT }
            val prompts = sent.filter { it.key.kind == CallKind.PROMPT_TOP_UP }
            val isWaiting = order.state == TopUpState.AWAITING_PAYMENT && order.saidPaidAt == null
            val isCancelled = sent.any { it.key.kind == CallKind.CANCEL_TOP_UP }
            val isConfirmed = sent.any { it.key.kind == CallKind.CONFIRM_TOP_UP }
            val seen = order.prompt
            val attempt = (seen?.attempts ?: 0) + 1
            val hasGone = order.promptedAt != null || seen?.wentOut(now) == true
            val isPayable = isWaiting && order.mpesaCode == null && !isCancelled && now.isBefore(order.expiresAt)
            val isFree = isPayable && seen != null && prompts.all { it.outcome.isSettled && it.key.attempt < attempt }
            val isFirst = isFree && !hasGone && prompts.isEmpty() && mayBeFirst(seen)
            // While none of ours may have gone, one is enough; after it, the last one is kept back.
            val needed = if (prompts.isEmpty()) 1 else 2
            val confirmAt = confirmAt(order, prompts).takeIf { isWaiting && !isConfirmed }
            val nextAt = seen?.nextAt?.takeIf { isFree && hasGone && hasLeft(seen, needed) }
            // Until the last one had its time the person may be paying it, whatever the partner would take.
            val againAt = if (nextAt != null && confirmAt != null) maxOf(nextAt, confirmAt) else null
            val isUnpayable =
                isPayable && !hasGone && !(isFirst && seen.isOpen) &&
                    prompts.all { it.outcome.isSettled || it.reason != null } &&
                    !now.isBefore(settledFrom(order, prompts))
            return TopUpActions(
                sendPrompt = isFirst && seen.isOpen,
                sendAgain = againAt != null && !now.isBefore(againAt) && seen?.isOpen == true,
                sendAgainAt = againAt,
                confirm = confirmAt != null && !now.isBefore(confirmAt),
                confirmAt = confirmAt,
                cancel = isWaiting && !isCancelled,
                mpesaCode = takesCode(order, calls),
                attempt = attempt,
                isUnpayable = isUnpayable,
                noPrompt = isUnpayable && order.noneWentAt?.isBefore(settledFrom(order, prompts)) == false,
            )
        }

        /** The partner may still be opening its prompt, or counting one it refused: a short wait says nothing yet. */
        private fun settledFrom(order: TopUp, prompts: List<PartnerCall>): Instant =
            maxOf(order.stateSince, prompts.maxOfOrNull { it.claimedAt } ?: order.stateSince).plus(SETTLES_IN)

        private fun mayBeFirst(seen: PromptSeen?): Boolean = seen?.most == null || seen.most - (seen.attempts ?: 0) >= 1

        /** Without the partner's own count there is no telling whether the next would be the last. */
        private fun hasLeft(seen: PromptSeen, needed: Int): Boolean =
            seen.attempts != null && seen.most != null && seen.most - seen.attempts >= needed

        /** When the last prompt that went out, or may have, has run its time; null when none can have. */
        private fun confirmAt(order: TopUp, prompts: List<PartnerCall>): Instant? {
            val last = prompts.maxOfOrNull { it.claimedAt }
            val since = listOfNotNull(order.promptedAt, last).maxOrNull() ?: return null
            return since.plus((order.prompt?.timeout ?: TIMEOUT).coerceIn(SHORTEST, LONGEST))
        }

        /** A code helps support find a payment the partner hasn't settled. */
        fun takesCode(order: TopUp, calls: List<PartnerCall>): Boolean =
            when (order.state) {
                TopUpState.CREATING, TopUpState.AWAITING_PAYMENT, TopUpState.COMPLETED, TopUpState.REFUNDED -> false
                else -> chargeOf(order, calls) != TopUpCharge.NONE
            }

        /** Never "nothing was charged" unless the partner has no order that could charge, and can't get one any more. */
        fun chargeOf(order: TopUp, calls: List<PartnerCall>): TopUpCharge =
            when {
                order.state == TopUpState.REFUNDED -> TopUpCharge.RETURNED
                order.moneySeenAt != null -> TopUpCharge.CHARGED
                isNeverMade(order, calls) -> TopUpCharge.NONE
                else -> TopUpCharge.UNKNOWN
            }

        private fun isNeverMade(order: TopUp, calls: List<PartnerCall>): Boolean =
            order.state == TopUpState.FAILED && order.failureReason == TopUpReason.NOT_STARTED &&
                order.partnerOrderId == null &&
                calls.none { it.key.kind == CallKind.CREATE_TOP_UP && it.outcome !in MADE_NOTHING }

        /**
         * Whether the person can have been asked for the money of an order that ended. A partner that never told us of
         * its prompts leaves that open.
         */
        fun mayHaveBeenAsked(
            order: TopUp,
            calls: List<PartnerCall>,
            now: Instant,
        ): Boolean =
            order.promptedAt != null || order.isSaidPaid || order.moneySeenAt != null ||
                order.prompt?.wentOut(now) != false ||
                calls.any { it.key.kind == CallKind.PROMPT_TOP_UP && it.outcome != CallOutcome.NOT_SENT }

        private val MADE_NOTHING = setOf(CallOutcome.NOT_SENT, CallOutcome.REFUSED)
    }
}
