package com.circaso.ops.domain.ports

import com.circaso.ops.domain.models.Approval

/** Tells the people on call about the decisions that take two ADMINs. Never a name, an email or the reason. */
interface ApprovalAlerts {
    /** A decision meant for two is waiting for one, there being no other ADMIN. */
    fun waitsForItsRequester(approval: Approval)

    /** Confirmed, and not known to be done: somebody has to apply it again. [error] is the exception's class. */
    fun notApplied(approval: Approval, error: String)

    /** The email to every ADMIN isn't sent yet, so a single one waits much longer. It is tried again. */
    fun adminsNotTold(approval: Approval, error: String)

    /** The account's owner has not been told: no address, no template, or no answer. It is tried again. */
    fun ownerNotTold(approval: Approval, error: String)
}
