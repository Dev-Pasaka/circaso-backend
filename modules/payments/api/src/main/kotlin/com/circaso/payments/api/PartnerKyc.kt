package com.circaso.payments.api

import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.math.BigDecimal

/**
 * Whether a person may top up through a payment partner, as far as identity goes: our own check, their consent, and the
 * partner's own check for the amounts of one order.
 */
interface PartnerKyc {
    /**
     * Asked outside any transaction, before a price is shown and again right before the order is made: it asks the
     * identity provider and the partner every time and never keeps a yes. It doesn't throw when one of them can't
     * answer; that is [PartnerKycAnswer.CANT_SAY], which staff are told of.
     */
    suspend fun check(ask: PartnerKycAsk): PartnerKycDecision
}

/**
 * [partner] as staff's settings name it. [depositUsd] is the deposit before the partner's fees and [payoutUsd] the
 * payout after them, exactly as the partner's quote has them.
 */
class PartnerKycAsk(
    val userId: UserId,
    val network: Network,
    val partner: String,
    val depositUsd: BigDecimal,
    val payoutUsd: BigDecimal,
) {
    override fun toString(): String = "PartnerKycAsk($userId, $network, $partner)"
}

/** [reason] is always there when [answer] is [PartnerKycAnswer.REFUSED]. */
data class PartnerKycDecision(val answer: PartnerKycAnswer, val reason: PartnerKycReason? = null) {
    /** The only two answers an order may be made on. */
    val isAllowed: Boolean get() = answer == PartnerKycAnswer.PASSED || answer == PartnerKycAnswer.NOT_NEEDED
}

enum class PartnerKycAnswer {
    PASSED,

    /** The partner asks nothing of this person for these amounts. */
    NOT_NEEDED,

    /** To the verification screen: agree first when [PartnerKycReason.CONSENT_REQUIRED], else the page. */
    NEEDS_PAGE,

    /** The partner is looking at what the person gave. */
    PENDING,
    REFUSED,

    /** Somebody who had to answer didn't. A no. */
    CANT_SAY,
}

enum class PartnerKycReason {
    /** Topping up through this partner isn't open to the person. */
    CLOSED,
    CONSENT_REQUIRED,

    /** Our own identity check comes first. */
    IDENTITY_REQUIRED,
    EMAIL_UNCONFIRMED,
    ACCOUNT_RESTRICTED,
    BLOCKED,

    /** Our own check leaves a question that staff have to look at. */
    UNDER_REVIEW,

    /** No tries left at the partner. Waiting gives none; only the partner's support does. */
    LIMIT_REACHED,
}
