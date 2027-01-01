package com.circaso.payments.domain.support

import com.circaso.payments.api.SharedDetail

/** A partner's name for people, and what they agree to before their details go to it. */
data class PartnerWording(
    val partnerName: String,
    /**
     * `<partner>-<date>`, no other partner's: what a person agrees to is found by it. It changes with every change of
     * [title] or [text], and people then agree again.
     */
    val version: String,
    val title: String,
    val text: String,
    val shares: List<SharedDetail>,
)

/**
 * The one place the consent wording lives (decision 2026-12-31). A partner without one is never offered to anybody:
 * their details can't go to a company they weren't told about.
 */
class PartnerWordings(private val all: Map<String, PartnerWording>) {
    init {
        val versions = all.values.map { it.version }
        require(versions.toSet().size == versions.size) { "Two partners' wordings share a version" }
    }

    fun of(partner: String): PartnerWording? = all[partner]

    companion object {
        /** Everything `PartnerCustomer` and the payout carry; the text must name each of them. */
        private val SHARES =
            listOf(
                SharedDetail.EMAIL,
                SharedDetail.IP_ADDRESS,
                SharedDetail.COUNTRY,
                SharedDetail.PHONE,
                SharedDetail.WALLET_ADDRESS,
            )

        /** The names are those of staff's settings. */
        val IN_FORCE =
            PartnerWordings(
                mapOf(
                    "fonbnk" to wording("Fonbnk", version = "fonbnk-2026-12-31"),
                    // Offered on a developer's machine only; it pays nobody and is told nothing over the network.
                    "local" to wording("Test partner", version = "local-2026-12-31"),
                ),
            )

        private fun wording(name: String, version: String) =
            PartnerWording(
                partnerName = name,
                version = version,
                title = "Share your details with $name?",
                text =
                    "$name is the company that sends the shillings to your M-Pesa. When you cash out, Circaso shares " +
                        "these details with $name: your sign-in email, your IP address, your country, your M-Pesa " +
                        "phone number and your wallet address. $name uses them to make the payment, to send your " +
                        "USDC back if it can't, and to meet its legal duties, and keeps them under its own privacy " +
                        "policy. Circaso shares them only when you cash out.",
                shares = SHARES,
            )
    }
}
