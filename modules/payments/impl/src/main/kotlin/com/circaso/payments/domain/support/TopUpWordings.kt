package com.circaso.payments.domain.support

import com.circaso.payments.api.SharedDetail
import com.circaso.payments.domain.models.OnRampState

/** [isApproved] false: nobody has approved these words yet, so only people on the preview list may be shown them. */
class TopUpWording(val wording: PartnerWording, val isApproved: Boolean)

/**
 * What a person agrees to before a payment partner is told of them for topping up (2027-01-01). It is a wording of its
 * own: agreeing to one for cashing out says nothing about topping up. A partner without one is never offered.
 */
class TopUpWordings(private val all: Map<String, TopUpWording>) {
    fun of(partner: String): TopUpWording? = all[partner]

    /**
     * What people may be shown of [partner] while staff's switch says [state]; null: it is offered to nobody. The one
     * rule for the identity check, the price and the order, so that none of them opens what another keeps closed.
     */
    fun shownIn(state: OnRampState, partner: String): PartnerWording? =
        all[partner]?.takeIf { it.isApproved || state == OnRampState.PREVIEW }?.wording

    fun nameOf(partner: String): String = all[partner]?.wording?.partnerName ?: partner

    companion object {
        /** Everything a top-up hands to the partner; the text must name each of them. */
        private val SHARES =
            listOf(
                SharedDetail.EMAIL,
                SharedDetail.IP_ADDRESS,
                SharedDetail.COUNTRY,
                SharedDetail.PHONE,
                SharedDetail.WALLET_ADDRESS,
            )

        /**
         * The names are those of staff's settings. Pasaka approved Fonbnk's words on 2027-01-01. A change of the words
         * is a new version, and not approved.
         */
        val IN_FORCE =
            TopUpWordings(
                mapOf(
                    "fonbnk" to wording("Fonbnk", version = "fonbnk-topup-2027-01-01", isApproved = true),
                    "local" to wording("Test partner", version = "local-topup-2027-01-01", isApproved = true),
                ),
            )

        private fun wording(
            name: String,
            version: String,
            isApproved: Boolean,
        ) = TopUpWording(
            PartnerWording(
                partnerName = name,
                version = version,
                title = "Share your details with $name?",
                text =
                    "$name is the company that takes your shillings from M-Pesa and sends the USDC to your wallet. " +
                        "Once you agree, Circaso gives $name your sign-in email and your country, to ask whether " +
                        "$name needs to check your identity. When you top up, it also gives $name your IP address, " +
                        "your M-Pesa phone number and your wallet address. If $name needs to check your identity, " +
                        "you give your ID and a photo of your face to $name yourself, on its own page; Circaso " +
                        "doesn't send them. $name uses your details to make the payment and to meet its legal " +
                        "duties, and keeps them under its own privacy policy.",
                shares = SHARES,
            ),
            isApproved,
        )
    }
}
