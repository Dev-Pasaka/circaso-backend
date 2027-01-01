package com.circaso.ops.domain.usecases

import com.circaso.identity.api.AccountAdmin
import com.circaso.ops.domain.errors.OpsError
import com.circaso.ops.domain.models.Actor
import com.circaso.ops.domain.models.AuditAction
import com.circaso.ops.domain.models.PersonHoldView
import com.circaso.ops.domain.support.ApprovalRules
import com.circaso.ops.domain.support.AuditTrail
import com.circaso.ops.domain.support.OwnAccounts
import com.circaso.ops.domain.support.Reasons
import com.circaso.ramp.api.OpsPersonHold
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.flatMap
import com.circaso.shared.map

/**
 * Why a verified person is held back from a payment partner. Their identity provider is asked, and the look is audited:
 * it says which accounts may be one person's.
 */
class GetRampPersonHold(
    private val accounts: AccountAdmin,
    private val ramp: RampAdmin,
    private val own: OwnAccounts,
    private val rules: ApprovalRules,
    private val trail: AuditTrail,
) {
    suspend operator fun invoke(actor: Actor, userId: UserId): Resource<PersonHoldView> {
        accounts.account(userId) ?: return Resource.error(OpsError.UserNotFound)
        return trail
            .record<OpsPersonHold>(
                actor,
                AuditAction.RAMP_PERSON_HOLD_READ,
                userId.toString(),
                outcome = { it.problem ?: "nothing holds them" },
            ) { ramp.personHold(userId) }
            .map { hold ->
                val isOwn = own.isBehind(hold, actor)
                val objection = hold.obstacle ?: if (isOwn) rules.objectionToOwnCase(actor)?.code else null
                PersonHoldView(hold, isOwn, objection)
            }
    }
}

/**
 * One ADMIN looked at what holds a verified person back and lets the partner be asked about them (2027-01-01). One is
 * enough: it verifies nobody, moves no money and lifts no block. Nobody decides on their own account, unless there is
 * no other ADMIN; the audit line then says so.
 */
class ClearRampPersonHold(
    private val accounts: AccountAdmin,
    private val ramp: RampAdmin,
    private val own: OwnAccounts,
    private val rules: ApprovalRules,
    private val trail: AuditTrail,
) {
    suspend operator fun invoke(
        actor: Actor,
        userId: UserId,
        version: String,
        reason: String,
    ): Resource<PersonHoldView> {
        val why = Reasons.check(reason) ?: return Resource.error(OpsError.ReasonRequired)
        accounts.account(userId) ?: return Resource.error(OpsError.UserNotFound)
        var isOwn = false
        return trail
            .record<OpsPersonHold>(
                actor,
                AuditAction.RAMP_PERSON_HOLD_CLEAR,
                userId.toString(),
                reason = why,
                detail = "clear what holds them",
                outcome = { "${if (isOwn) OWN else ""}cleared ${it.described()}" },
            ) {
                ramp.personHold(userId).flatMap { hold ->
                    isOwn = own.isBehind(hold, actor)
                    val objection = if (isOwn) rules.objectionToOwnCase(actor) else null
                    // Whose accounts are behind it was asked of this reading, so this is the one that is cleared.
                    when {
                        objection != null -> Resource.error(objection)
                        hold.version != version -> Resource.error(OpsError.PersonHoldChanged)
                        else -> ramp.clearPersonHold(userId, version, actor.staffId)
                    }
                }
            }.map { PersonHoldView(it, isOwn, it.obstacle) }
    }

    /** Kinds and our own ids, never anything of the person. */
    private fun OpsPersonHold.described(): String =
        causes
            .groupingBy { cause ->
                listOfNotNull(cause.kind, cause.check, cause.other?.let { "${it.type} ${it.id}" }).joinToString(" ")
            }.eachCount()
            .map { (words, count) -> if (count == 1) words else "$words x$count" }
            .joinToString(", ")

    private companion object {
        const val OWN = "OWN ACCOUNT, by the only admin: "
    }
}
