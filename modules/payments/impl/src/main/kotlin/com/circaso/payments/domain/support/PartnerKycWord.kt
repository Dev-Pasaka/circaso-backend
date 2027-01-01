package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerCheckLevel
import com.circaso.integrations.api.PartnerVerification
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.api.PartnerKycState

/**
 * The person in general. Only the advanced check counts as passed: it is the one we send people to, and it covers every
 * amount everywhere. A check that is running comes before the limit, which the last try reaches before it is decided.
 */
internal fun PartnerVerification.state(): PartnerKycState =
    when {
        !isOn -> PartnerKycState.NOT_NEEDED
        passed == PartnerCheckLevel.ADVANCED -> PartnerKycState.PASSED
        isInProgress -> PartnerKycState.PENDING
        isLimitReached -> PartnerKycState.LIMIT
        else -> PartnerKycState.NEEDS_PAGE
    }

/** The person for the amounts that were asked about. */
internal fun PartnerVerification.decision(): PartnerKycDecision {
    val needed = required
    val has = passed
    return when {
        !isOn -> PartnerKycDecision(PartnerKycAnswer.NOT_NEEDED)
        has != null && (needed == null || has >= needed) -> PartnerKycDecision(PartnerKycAnswer.PASSED)
        needed == null -> PartnerKycDecision(PartnerKycAnswer.NOT_NEEDED)
        isInProgress -> PartnerKycDecision(PartnerKycAnswer.PENDING)
        isLimitReached -> PartnerKycDecision(PartnerKycAnswer.REFUSED, PartnerKycReason.LIMIT_REACHED)
        else -> PartnerKycDecision(PartnerKycAnswer.NEEDS_PAGE)
    }
}
