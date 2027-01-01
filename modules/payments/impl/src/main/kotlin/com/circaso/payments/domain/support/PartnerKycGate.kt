package com.circaso.payments.domain.support

import com.circaso.identity.api.AccountDirectory
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.SignInEmails
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerUsdAmounts
import com.circaso.integrations.api.PartnerVerification
import com.circaso.integrations.api.PartnerVerificationAsk
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.api.PartnerKycPolicy
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.shared.Network
import com.circaso.shared.OnceIn
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import java.time.Clock
import java.time.Duration

/** Somebody who would top up through a partner. */
class TopUpPerson(
    val userId: UserId,
    val network: Network,
    val partner: String,
    val wording: PartnerWording,
    val adapter: PaymentPartner,
)

/** What stands between a person and being named to a partner. */
sealed interface Entry {
    class Open(val email: String, val consent: Consent) : Entry {
        override fun toString(): String = "Open(***)"
    }

    data class Closed(val reason: PartnerKycReason) : Entry

    data object CantSay : Entry
}

/** Whether our own identity provider stands by a person now. */
sealed interface Confirmation {
    /** The only thing a partner can be asked with, and only [PartnerKycGate.confirm] gives it. */
    class Given(val person: TopUpPerson, val email: String) : Confirmation {
        override fun toString(): String = "Given(***)"
    }

    data class Refused(val reason: PartnerKycReason) : Confirmation

    data object CantSay : Confirmation
}

/**
 * Who may be named to a partner for topping up. Reading somebody's state already tells the partner their email, and may
 * register them there, so **every** contact takes [entry] and then [confirm]: an `ACTIVE` account that isn't barred, our
 * own identity check confirmed by its provider just before, a verified email, and agreement to the wording in force.
 * Whatever can't be said is a no, and staff hear of it.
 */
class PartnerKycGate(
    private val gate: PaymentGate,
    private val partners: PaymentPartners,
    private val wordings: TopUpWordings,
    private val consents: ConsentRepository,
    private val accounts: AccountDirectory,
    private val emails: SignInEmails,
    private val alerts: PaymentAlerts,
    clock: Clock,
    private val policy: () -> PartnerKycPolicy?,
) {
    private val tells = OnceIn(Duration.ofHours(1), clock)

    /**
     * [userId] with [partner], or with the first one offered when it is null; null when topping up isn't open to them
     * there. Words nobody has approved are for the preview list only, so with them `ON` opens it to nobody.
     */
    suspend fun personOf(
        userId: UserId,
        network: Network,
        partner: String? = null,
    ): TopUpPerson? {
        val settings = gate.openOnRamp(userId, network).getOrNull() ?: return null
        return settings.onRampPartners
            .filter { partner == null || it == partner }
            .firstNotNullOfOrNull { offered(userId, settings, it) }
    }

    private fun offered(
        userId: UserId,
        settings: PaymentSettings,
        name: String,
    ): TopUpPerson? {
        val words =
            wordings.of(name)?.takeIf { it.isApproved || settings.onRampState == OnRampState.PREVIEW } ?: return null
        return partners.named(name)?.let { TopUpPerson(userId, settings.network, name, words.wording, it) }
    }

    /** What our own rows say. It asks nobody outside. */
    suspend fun entry(person: TopUpPerson): Entry {
        if (accounts.status(person.userId) != AccountStatus.ACTIVE) return closed(PartnerKycReason.ACCOUNT_RESTRICTED)
        when (val standing = policy()?.known(person.userId, person.network)) {
            PartnerKycStanding.CLEAR -> Unit
            null, PartnerKycStanding.CANT_SAY -> return Entry.CantSay.also { tellStaff(person, IDENTITY_UNKNOWN) }
            else -> return closed(reasonOf(standing))
        }
        val email = emails.of(person.userId) ?: return closed(PartnerKycReason.EMAIL_UNCONFIRMED)
        val consent =
            consents.find(person.userId, person.partner, person.wording.version)
                ?: return closed(PartnerKycReason.CONSENT_REQUIRED)
        return Entry.Open(email.value, consent)
    }

    /**
     * Asks our own identity provider about [person] again, and then once more what may have changed while it was
     * answering: the account and staff's switch. The partner is told nothing yet.
     */
    suspend fun confirm(person: TopUpPerson, entry: Entry.Open): Confirmation =
        when (val standing = policy()?.confirmed(person.userId, person.network)) {
            PartnerKycStanding.CLEAR -> stillOpen(person, entry)
            null, PartnerKycStanding.CANT_SAY -> Confirmation.CantSay.also { tellStaff(person, IDENTITY_UNKNOWN) }
            else -> Confirmation.Refused(reasonOf(standing))
        }

    private suspend fun stillOpen(person: TopUpPerson, entry: Entry.Open): Confirmation {
        if (accounts.status(person.userId) != AccountStatus.ACTIVE) {
            return Confirmation.Refused(PartnerKycReason.ACCOUNT_RESTRICTED)
        }
        personOf(person.userId, person.network, person.partner)
            ?: return Confirmation.Refused(PartnerKycReason.CLOSED)
        return Confirmation.Given(person, entry.email)
    }

    /** What the partner says of a person just confirmed; null when it didn't say, which staff hear of. */
    suspend fun ask(given: Confirmation.Given, amounts: PartnerUsdAmounts? = null): PartnerVerification? {
        val person = given.person
        val ask = PartnerVerificationAsk(given.email, COUNTRY, amounts)
        return when (val answer = person.adapter.verification(person.network, ask)) {
            is Resource.Success -> {
                answer.data
            }

            is Resource.Error -> {
                val error = answer.error
                if (error is IntegrationError.PartnerRefused) {
                    alerts.refused(person.partner, person.network, error.reason)
                }
                tellStaff(person, error.problemCode())
                null
            }
        }
    }

    /** The partner needs the person on its page and gave no link to it: its dashboard has no active link secret. */
    fun pageMissing(person: TopUpPerson) = tellStaff(person, "no_page")

    /** Once an hour for one person and cause: a screen that is opened again and again is one line. */
    private fun tellStaff(person: TopUpPerson, problem: String) {
        if (!tells.isFirst("${person.userId} ${person.partner} ${person.network} $problem")) return
        alerts.verificationUnknown(person.partner, person.network, person.userId, problem)
    }

    private fun closed(reason: PartnerKycReason): Entry = Entry.Closed(reason)

    private fun reasonOf(standing: PartnerKycStanding): PartnerKycReason =
        when (standing) {
            PartnerKycStanding.IDENTITY_REQUIRED -> PartnerKycReason.IDENTITY_REQUIRED
            PartnerKycStanding.BLOCKED -> PartnerKycReason.BLOCKED
            else -> PartnerKycReason.UNDER_REVIEW
        }

    private companion object {
        /** People pay from M-Pesa in Kenya; no other country is offered. */
        const val COUNTRY = "KE"
        const val IDENTITY_UNKNOWN = "identity_unknown"
    }
}
