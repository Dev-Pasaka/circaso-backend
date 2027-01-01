package com.circaso.ops.domain.support

import com.circaso.identity.api.AccountAdmin
import com.circaso.ops.domain.models.Actor
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.OpsPersonHold
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.UserId

/**
 * Which accounts are a staff member's own: those that sign in with their staff email. Nothing else ties the two, so an
 * account on another address, or behind Apple's relay, isn't recognised; the audit line names who decided either way.
 */
class OwnAccounts(private val accounts: AccountAdmin, private val ramp: RampAdmin) {
    /** Whether the held person, or an account they were matched with, is [actor]'s own. */
    suspend fun isBehind(hold: OpsPersonHold, actor: Actor): Boolean {
        val own = accounts.findByEmail(actor.email).toSet()
        val others = hold.causes.mapNotNull { it.other }.distinct()
        val (users, merchants) = others.partition { it.type == USER }
        val isOwnUser = hold.userId in own || users.any { UserId(it.id) in own }
        return isOwnUser || merchants.any { isOwnMerchant(MerchantId(it.id), actor) }
    }

    private suspend fun isOwnMerchant(merchantId: MerchantId, actor: Actor): Boolean =
        ramp.merchantEmail(merchantId)?.let { StaffRoster.normalise(it) } == StaffRoster.normalise(actor.email)

    private companion object {
        const val USER = "USER"
    }
}
