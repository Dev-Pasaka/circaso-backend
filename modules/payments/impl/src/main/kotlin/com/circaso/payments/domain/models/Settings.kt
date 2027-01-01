package com.circaso.payments.domain.models

import com.circaso.shared.Network
import com.circaso.shared.UserId
import java.time.Instant

/** Who may cash out through a partner on a network: nobody, the preview list, or everybody. */
enum class OffRampState { OFF, PREVIEW, ON }

/** The same for topping up. `PREVIEW` is the same list. */
enum class OnRampState { OFF, PREVIEW, ON }

/**
 * One network's settings (`payments.settings`). [offRampPartners] are tried in this order. There are no limits here:
 * the partner's live ones are the only ones (decision 2026-12-31).
 */
data class PaymentSettings(
    val network: Network,
    val offRampState: OffRampState,
    val offRampPartners: List<String>,
    /** How many more orders may be made here; each one takes one, and at 0 none starts. Starts at 0. */
    val ordersAllowed: Int,
    val onRampState: OnRampState,
    /** Tried in this order too. */
    val onRampPartners: List<String>,
    /** As [ordersAllowed], for topping up. */
    val onRampOrdersAllowed: Int,
    val updatedBy: String?,
    val updatedAt: Instant,
    val version: Long,
) {
    companion object {
        /** What a network starts as, and what it is while nothing could be read: closed, with no partner. */
        fun closed(network: Network, at: Instant): PaymentSettings =
            PaymentSettings(
                network = network,
                offRampState = OffRampState.OFF,
                offRampPartners = emptyList(),
                ordersAllowed = 0,
                onRampState = OnRampState.OFF,
                onRampPartners = emptyList(),
                onRampOrdersAllowed = 0,
                updatedBy = null,
                updatedAt = at,
                version = 0,
            )
    }
}

/** What staff change of topping up; what is null stays as it is, for an admin page that doesn't know of it. */
data class OnRampChange(
    val state: OnRampState? = null,
    val partners: List<String>? = null,
    val ordersAllowed: Int? = null,
)

/** [offered] is as it was just before the change, so that nothing is left to read once it is saved. */
data class SettingsChange(val before: PaymentSettings, val after: PaymentSettings, val offered: List<OfferedPartner>)

/** A partner this server knows, and whether it can be used here (its keys are set and it works on the network). */
data class OfferedPartner(val name: String, val isAvailable: Boolean)

/** The settings beside the partners staff may choose from. */
data class SettingsView(val settings: PaymentSettings, val offered: List<OfferedPartner>)

data class PreviewAccess(
    val userId: UserId,
    val network: Network,
    val grantedBy: String?,
    val at: Instant,
)
