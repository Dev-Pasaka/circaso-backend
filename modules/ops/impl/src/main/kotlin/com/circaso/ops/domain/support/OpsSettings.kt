package com.circaso.ops.domain.support

import java.time.Duration

/**
 * The ops module's settings (`OPS_*`). [bootstrapAdmins] are the emails from `OPS_BOOTSTRAP_ADMINS` (lowercased): always
 * active ADMINs, so a fresh install has someone who can add the rest, and nobody can lock the platform out of its own
 * admin from the portal. Pages default to [pageDefault] rows and never exceed [pageMax] (the API conventions).
 */
data class OpsSettings(
    val bootstrapAdmins: Set<String> = emptySet(),
    val pageDefault: Int = 50,
    val pageMax: Int = 200,
    /** The longest dashboard or finance range, in days. */
    val maxRangeDays: Int = 366,
    /**
     * How long a single ADMIN waits before they may confirm their own request (2027-01-01), counted from when the email
     * service took the email to every ADMIN, and for how long they may then.
     */
    val soleAdminWait: Duration = Duration.ofHours(48),
    val soleAdminWindow: Duration = Duration.ofHours(24),
    /** The wait while that email can't be sent (no template, no email service): much longer, but not for ever. */
    val untoldWait: Duration = Duration.ofDays(7),
    /** An email says the time before it is sent: how long the sending may take and what it says still be true. */
    val noticeSlack: Duration = Duration.ofMinutes(15),
    /** How long the answer to a request waits for its emails; `ops.approval-notices` sends the rest. */
    val noticeLimit: Duration = Duration.ofSeconds(10),
)
