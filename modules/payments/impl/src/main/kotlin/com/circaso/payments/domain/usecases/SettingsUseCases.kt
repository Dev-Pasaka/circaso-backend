package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OfferedPartner
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.models.SettingsChange
import com.circaso.payments.domain.models.SettingsView
import com.circaso.payments.domain.repositories.PreviewAccessRepository
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.support.TopUpWordings
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock

/** One network's settings, read from the table now (never the ten-second copy), and the partners to choose from. */
class GetSettings(
    private val rows: SettingsRepository,
    private val book: SettingsBook,
    private val partners: PaymentPartners,
) {
    suspend operator fun invoke(network: Network): Resource<SettingsView> {
        val settings = rows.load()[network] ?: book.of(network)
        return Resource.success(SettingsView(settings, partners.offeredOn(network)))
    }
}

/**
 * Replaces one network's settings, version-checked: `payments.settings_changed` when someone saved meanwhile. Only
 * partners this server offers, each once.
 *
 * Turning payments `OFF` is never refused for its partners: a stop must work even when one of them is no longer
 * offered here. The check comes back when they are turned on again. Topping up and cashing out are stopped each on its
 * own, so what is wrong with one that isn't being changed never stands in the way of stopping the other.
 */
class UpdateSettings(
    private val rows: SettingsRepository,
    private val book: SettingsBook,
    private val partners: PaymentPartners,
    private val wordings: TopUpWordings,
    private val clock: Clock,
) {
    /** [ordersAllowed] null leaves the number as it is now. */
    suspend operator fun invoke(
        settings: PaymentSettings,
        ordersAllowed: Int?,
        by: String,
        onRamp: OnRampChange = OnRampChange(),
    ): Resource<SettingsChange> {
        val before = rows.load()[settings.network] ?: book.of(settings.network)
        val isOffRampSame =
            settings.offRampState == before.offRampState && settings.offRampPartners == before.offRampPartners
        val isOffRampChecked = settings.offRampState != OffRampState.OFF && !(isStop(onRamp) && isOffRampSame)
        val names = settings.offRampPartners
        if (isOffRampChecked) {
            problem(names)?.let { return Resource.error(PaymentsError.SettingsInvalid("offRampPartners", it)) }
        }
        onRampProblem(before, onRamp)?.let {
            return Resource.error(PaymentsError.SettingsInvalid("onRampPartners", it))
        }
        if (opensToNobody(before, onRamp)) return Resource.error(PaymentsError.TopUpWordingNotApproved)
        if (ordersAllowed != null && ordersAllowed !in 0..MOST_ORDERS) {
            return Resource.error(PaymentsError.SettingsInvalid("ordersAllowed", "must be 0 to $MOST_ORDERS"))
        }
        if (onRamp.ordersAllowed != null && onRamp.ordersAllowed !in 0..MOST_ORDERS) {
            return Resource.error(PaymentsError.SettingsInvalid("onRampOrdersAllowed", "must be 0 to $MOST_ORDERS"))
        }
        val wanted = settings.copy(offRampPartners = names.distinct())
        // Everything the answer needs is read before the write: a failure after it would report a saved change as lost.
        val offered = partners.offeredOn(settings.network)
        val after =
            rows.update(wanted, ordersAllowed, by, clock.instant(), onRamp.copy(partners = onRamp.partners?.distinct()))
                ?: return Resource.error(PaymentsError.SettingsChanged)
        book.invalidate()
        return Resource.success(SettingsChange(before, after, offered))
    }

    private fun isStop(onRamp: OnRampChange): Boolean = onRamp.state == OnRampState.OFF

    /** [before] with topping up as [change] wants it; null when that changes nothing of it. */
    private fun onRampAfter(before: PaymentSettings, change: OnRampChange): PaymentSettings? =
        before
            .copy(
                onRampState = change.state ?: before.onRampState,
                onRampPartners = change.partners ?: before.onRampPartners,
            ).takeIf { it != before }

    /** What is wrong with the partners topping up would have; null when it stays as it is or is off. */
    private fun onRampProblem(before: PaymentSettings, change: OnRampChange): String? =
        onRampAfter(before, change)?.takeIf { it.onRampState != OnRampState.OFF }?.let { problem(it.onRampPartners) }

    /** Whether [change] has topping up on for everybody with no partner that could let anybody in. */
    private fun opensToNobody(before: PaymentSettings, change: OnRampChange): Boolean {
        val after = onRampAfter(before, change)?.takeIf { it.onRampState == OnRampState.ON } ?: return false
        return after.onRampPartners.none { name ->
            val partner = partners.named(name)?.takeIf { it.isAvailable(after.network) }
            partner?.topUps != null && wordings.shownIn(OnRampState.ON, name) != null
        }
    }

    private fun problem(names: List<String>): String? =
        when {
            names.distinct().size != names.size -> "names a partner twice"
            names.any { it !in partners.names } -> "must be partners this server offers: ${offered()}"
            else -> null
        }

    private fun offered(): String = partners.names.joinToString(", ").ifEmpty { "none" }

    private companion object {
        const val MOST_ORDERS = 1_000_000
    }
}

private fun PaymentPartners.offeredOn(network: Network): List<OfferedPartner> =
    names.map { OfferedPartner(it, named(it)?.isAvailable(network) == true) }

/** Who may cash out on a network while it is in `PREVIEW`, newest first. */
class ListPreviewAccess(private val preview: PreviewAccessRepository) {
    suspend operator fun invoke(network: Network): Resource<List<PreviewAccess>> =
        Resource.success(preview.list(network, LIMIT))

    private companion object {
        const val LIMIT = 500
    }
}

/** Puts a person on a network's preview list, or takes them off; whether anything changed. */
class SetPreviewAccess(private val preview: PreviewAccessRepository, private val clock: Clock) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        enabled: Boolean,
        by: String,
    ): Resource<Boolean> =
        Resource.success(
            if (enabled) {
                preview.grant(PreviewAccess(userId, network, by, clock.instant()))
            } else {
                preview.revoke(userId, network)
            },
        )
}
