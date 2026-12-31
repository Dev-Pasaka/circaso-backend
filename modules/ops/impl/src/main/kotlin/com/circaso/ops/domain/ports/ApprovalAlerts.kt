package com.circaso.ops.domain.ports

import com.circaso.ops.domain.models.Approval

/** Tells the people on call about the decisions that take two ADMINs. Never a name, an email or the reason. */
interface ApprovalAlerts {
    /** A decision meant for two is waiting for one, there being no other ADMIN. */
    fun waitsForItsRequester(approval: Approval)

    /** Confirmed, and not known to be done: somebody has to apply it again. [error] is the exception's class. */
    fun notApplied(approval: Approval, error: String)
}
