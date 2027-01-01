package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.PartnerCheckLevel
import com.circaso.integrations.api.PartnerVerification
import com.circaso.integrations.api.PartnerVerificationAsk
import java.net.URI

/** Fonbnk's identity check (docs.fonbnk.com, Get user KYC state and KYC flow, read 2027-01-01). */
internal object FonbnkVerification {
    const val PATH = "/api/v2/user/kyc"

    /** All four amount fields or none: Fonbnk refuses some of them. */
    fun queryOf(ask: PartnerVerificationAsk): List<Pair<String, String>> {
        val person = listOf("userEmail" to ask.email, "countryIsoCode" to ask.countryIso)
        val amounts = ask.amounts ?: return person
        return person +
            listOf(
                "depositCurrencyType" to "fiat",
                "depositAmountUsd" to amounts.deposit.toPlainString(),
                "payoutCurrencyType" to "crypto",
                "payoutAmountUsd" to amounts.payout.toPlainString(),
            )
    }

    /** Null when it can't be read beyond doubt: a level we don't know may be less than we need. */
    fun read(reply: KycReply): PartnerVerification? {
        if (isOff(reply)) return OFF
        val isLimitReached = reply.reachedKycLimit ?: return null
        val passed = reply.passedKycType?.let { levelOf(it) ?: return null }
        val required = reply.requiredKycType?.let { levelOf(it) ?: return null }
        return PartnerVerification(
            isOn = true,
            passed = passed,
            required = required,
            isLimitReached = isLimitReached,
            isInProgress = reply.currentKycStatus == "initiated",
            pageUrl = reply.kycUrls?.advanced?.takeIf(::isFonbnksPage),
        )
    }

    /**
     * Why somebody who may need the page gets no link to it, in our words; null when nothing is wrong. Fonbnk signs its
     * links itself: the secret it does that with is only in its dashboard, and no setting of ours.
     */
    fun missingLink(reply: KycReply): String? {
        val said = read(reply)
        val needsNone = said == null || !said.isOn || said.isLimitReached || said.passed == PartnerCheckLevel.ADVANCED
        if (needsNone) return null
        val link = reply.kycUrls?.advanced
        return when {
            link == null && reply.kycUrls == null -> NO_SECRET
            link == null -> "no advanced check is offered in this country"
            !isFonbnksPage(link) -> "the link isn't to $PAGE_HOST"
            else -> null
        }
    }

    /**
     * Off lets everybody through, so it has to be said in full: the lists are there and empty, and the limit isn't
     * reached. A message alone doesn't say so: there is one too when a link can't be signed, and may be on an error.
     */
    private fun isOff(reply: KycReply): Boolean =
        reply.message != null &&
            reply.kycDocuments?.isEmpty() == true &&
            reply.kycSettings?.isEmpty() == true &&
            reply.reachedKycLimit == false &&
            reply.passedKycType == null &&
            reply.requiredKycType.isNullOrEmpty() &&
            reply.currentKycStatus == null

    private fun levelOf(word: String): PartnerCheckLevel? =
        when (word) {
            "basic" -> PartnerCheckLevel.BASIC
            "advanced" -> PartnerCheckLevel.ADVANCED
            else -> null
        }

    /** People give their ID there, so nothing but Fonbnk's own page is ever opened. */
    private fun isFonbnksPage(link: String): Boolean {
        val address = runCatching { URI(link) }.getOrNull() ?: return false
        return address.scheme == "https" && address.host == PAGE_HOST && address.userInfo == null && address.port == -1
    }

    private const val PAGE_HOST = "pay.fonbnk.com"
    private const val NO_SECRET =
        "the project has no active URL signature secret: create one in Fonbnk's dashboard, Integration page"

    private val OFF =
        PartnerVerification(
            isOn = false,
            passed = null,
            required = null,
            isLimitReached = false,
            isInProgress = false,
            pageUrl = null,
        )
}
