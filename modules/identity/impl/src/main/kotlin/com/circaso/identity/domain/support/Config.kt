package com.circaso.identity.domain.support

import com.circaso.identity.domain.ports.AttestationMode
import java.time.Duration

/** Identity's settings, read from the `identity` config section by `di`. */
data class IdentityConfig(
    val attestation: AttestationMode = AttestationMode.LOG,
    /** The app's SMS Retriever hash, appended to the code text so Android reads it automatically. */
    val smsRetrieverHash: String? = null,
    val codeLength: Int = 6,
    val codeTtl: Duration = Duration.ofMinutes(5),
    val resendAfter: Duration = Duration.ofSeconds(30),
    val maxCodeAttempts: Int = 5,
    val proofWindow: Duration = Duration.ofMinutes(5),
    /**
     * How long after a refresh the token it replaced may ask for the same answer again (I7, decision 2027-01-01).
     * It is also how far someone with a copy of the token and of the phone's key could stay ahead of the phone without
     * the phone's own refresh showing it, so it stays under the 12 minutes after which the app next refreshes.
     */
    val refreshRetryWindow: Duration = Duration.ofMinutes(10),
    /**
     * How long a deleted account stays recoverable before its rows go and `AccountDeleted` is published: 30 days
     * (decision 2026-10-27).
     */
    val deletionGrace: Duration = Duration.ofDays(30),
    val phoneReleaseNotice: Duration = Duration.ofDays(7),
    /** A sign-up that never verified its number is deleted this long after it began (identity.md). */
    val pendingAccountLifetime: Duration = Duration.ofDays(30),
    /**
     * The store review login (decision 2026-11-12): Google Play and App Store reviewers can't receive a text, so this
     * one number signs in with [reviewCode], which never changes and is never texted. Every other number, and every
     * other check (limits, lockout, attestation, one phone per account), works as usual. Both unset: no review login.
     */
    val reviewPhone: String? = null,
    val reviewCode: String? = null,
) {
    /** The fixed code for [phone] when it is the review number and the code is well formed, else null. */
    fun reviewCodeFor(phone: String): String? =
        reviewCode?.takeIf {
            reviewPhone != null && phone == reviewPhone && it.length == codeLength &&
                it.all(Char::isDigit)
        }
}
