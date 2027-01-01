package com.circaso.payments.domain.models

import com.circaso.payments.api.PartnerKycState
import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.time.Instant

data class PartnerStandingKey(val userId: UserId, val partner: String, val network: Network)

/**
 * Where somebody stands with a partner's own identity check (`payments.partner_kyc`). [state] null: the partner was
 * asked and hasn't answered yet.
 */
data class PartnerStanding(
    val key: PartnerStandingKey,
    val state: PartnerKycState?,
    val consentVersion: String,
    val consentedAt: Instant,
    /** When the partner was last asked. Whoever set it is the one who may write the answer. */
    val checkedAt: Instant,
    val passedAt: Instant?,
)
