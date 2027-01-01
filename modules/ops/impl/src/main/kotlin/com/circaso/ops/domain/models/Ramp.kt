package com.circaso.ops.domain.models

import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.OpsEngineSettings
import com.circaso.ramp.api.OpsPersonHold
import com.circaso.ramp.api.OpsPricingSettings
import com.circaso.ramp.api.OpsRampOrderCursor
import com.circaso.ramp.api.OpsRampPeriod
import com.circaso.shared.Network
import java.time.Instant

/** Which of a ramp merchant's orders staff ask for: any day when [period] is null, any state when [state] is. */
data class RampMerchantOrdersQuery(
    val merchantId: MerchantId,
    val network: Network,
    val period: OpsRampPeriod?,
    val state: String?,
    val after: OpsRampOrderCursor?,
)

/**
 * Settling a verification held from its owner: the environment, the `updatedAt` it was read at (staff decide
 * on that check, not on one that came after), and why.
 */
data class HeldVerificationDecision(val environment: String, val updatedAt: Instant, val reason: String)

/**
 * What holds a verified person back from a payment partner, as [Actor] sees it. [isOwn]: the person, or an account
 * they were matched with, is the staff member's own. [objection] is the code they would be refused with, or null.
 */
data class PersonHoldView(val hold: OpsPersonHold, val isOwn: Boolean, val objection: String?)

/** A change of a network and direction's engine settings: the document, the version it was read at, and why. */
data class RampEngineSettingsUpdate(
    val network: Network,
    val direction: String,
    val settings: OpsEngineSettings,
    val version: Long?,
    val reason: String,
)

/** Staff's call on a merchant: their type and, when given, a limit of their own in KES minor units. */
data class RampMerchantTierUpdate(
    val merchantId: MerchantId,
    val merchantType: String,
    val orderLimitMinor: Long?,
    val reason: String,
)

/** A change of a network's pricing settings (the rates): the settings, the version they were read at, and why. */
data class RampPricingUpdate(val settings: OpsPricingSettings, val version: Long?, val reason: String)
