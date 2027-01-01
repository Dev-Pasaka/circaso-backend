package com.circaso.payments.domain.support

import com.circaso.payments.api.PartnerKycListener
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.PartnerKycView
import com.circaso.payments.api.PartnerKycWording
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.models.PartnerStandingKey
import com.circaso.payments.domain.repositories.PartnerStandingRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.delay
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * The verification screen's reads. One reader at a time asks the partner about a person: the row's `checked_at` is the
 * claim, and only whoever holds it writes the answer. It is taken once our own provider has confirmed them, so it is
 * also when the partner was last told of them. A row that was deleted meanwhile is never written again.
 */
class PartnerKycReads(
    private val gate: PartnerKycGate,
    private val rows: PartnerStandingRepository,
    private val clock: Clock,
    private val listener: () -> PartnerKycListener?,
) {
    /** [pageUrl] only right after the partner gave it. */
    class Read(val state: PartnerKycState, val pageUrl: String? = null) {
        override fun toString(): String = "Read($state, ***)"
    }

    suspend fun view(userId: UserId, network: Network): Resource<PartnerKycView> {
        val person = gate.personOf(userId, network) ?: return Resource.success(PartnerKycView(PartnerKycState.OFF))
        return view(person)
    }

    suspend fun view(person: TopUpPerson): Resource<PartnerKycView> =
        when (val read = read(person, isForPage = false)) {
            is Resource.Error -> read
            is Resource.Success -> Resource.success(viewOf(person, read.data.state))
        }

    /**
     * Where [person] stands. [isForPage]: what the partner said some seconds ago won't do, since its link is wanted;
     * a tap right after another read waits a moment instead.
     */
    suspend fun read(person: TopUpPerson, isForPage: Boolean): Resource<Read> {
        val entry =
            when (val entry = gate.entry(person)) {
                is Entry.Open -> entry
                is Entry.Closed -> return closed(entry.reason)
                Entry.CantSay -> return unavailable()
            }
        if (!isForPage && isJustAsked(person)) return lastSaid(person)
        val given =
            when (val confirmation = gate.confirm(person, entry)) {
                is Confirmation.Given -> confirmation
                is Confirmation.Refused -> return closed(confirmation.reason)
                Confirmation.CantSay -> return unavailable()
            }
        if (!isForPage) return claim(person, entry, RECHECK)?.let { asked(given, it) } ?: lastSaid(person)
        val claim = claim(person, entry, PAGE_GAP) ?: delay(PAGE_GAP.toMillis()).let { claim(person, entry, PAGE_GAP) }
        return claim?.let { asked(given, it) } ?: unavailable()
    }

    private suspend fun isJustAsked(person: TopUpPerson): Boolean =
        rows.find(keyOf(person))?.checkedAt?.isAfter(clock.instant().minus(RECHECK)) == true

    /**
     * What the partner answered a moment ago. One that is being asked right now gets a moment to answer; one that
     * didn't has said nothing, and where the person stood before is never shown as where they stand.
     */
    private suspend fun lastSaid(person: TopUpPerson): Resource<Read> {
        val said = answered(person) ?: delay(PAGE_GAP.toMillis()).let { answered(person) }
        return said?.let { Resource.success(Read(it)) } ?: unavailable()
    }

    private suspend fun answered(person: TopUpPerson): PartnerKycState? =
        rows.find(keyOf(person))?.takeIf { it.isAnswered }?.state

    private suspend fun claim(
        person: TopUpPerson,
        entry: Entry.Open,
        gap: Duration,
    ): PartnerStanding? {
        // As the column keeps it, so the claim is found again by its time.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return rows.claim(keyOf(person), entry.consent, now, notSince = now.minus(gap))
    }

    private suspend fun asked(given: Confirmation.Given, claim: PartnerStanding): Resource<Read> {
        val verification = gate.ask(given) ?: return unavailable()
        val state = verification.state()
        val isSaved = rows.settle(claim, state, clock.instant())
        if (isSaved && state != claim.state) listener()?.stateMoved(claim.key.userId, claim.key.network, state)
        return Resource.success(Read(state, verification.pageUrl))
    }

    private fun closed(reason: PartnerKycReason): Resource<Read> =
        when (reason) {
            PartnerKycReason.CONSENT_REQUIRED -> Resource.success(Read(PartnerKycState.CONSENT))
            PartnerKycReason.IDENTITY_REQUIRED -> Resource.success(Read(PartnerKycState.VERIFY_FIRST))
            PartnerKycReason.UNDER_REVIEW -> Resource.success(Read(PartnerKycState.HELD))
            PartnerKycReason.LIMIT_REACHED -> Resource.success(Read(PartnerKycState.LIMIT))
            PartnerKycReason.EMAIL_UNCONFIRMED -> Resource.error(PaymentsError.EmailUnconfirmed)
            PartnerKycReason.ACCOUNT_RESTRICTED -> Resource.error(PaymentsError.AccountRestricted)
            PartnerKycReason.BLOCKED -> Resource.error(PaymentsError.Blocked)
            PartnerKycReason.CLOSED -> Resource.error(PaymentsError.PartnerKycClosed)
        }

    private fun viewOf(person: TopUpPerson, state: PartnerKycState): PartnerKycView {
        val words = person.wording.takeIf { state == PartnerKycState.CONSENT }
        return PartnerKycView(
            state = state,
            partnerName = person.wording.partnerName,
            consent = words?.let { PartnerKycWording(it.version, it.title, it.text, it.shares) },
        )
    }

    private fun keyOf(person: TopUpPerson) = PartnerStandingKey(person.userId, person.partner, person.network)

    private fun unavailable(): Resource<Nothing> = Resource.error(PaymentsError.PartnerKycUnavailable)

    private companion object {
        val RECHECK: Duration = Duration.ofSeconds(5)
        val PAGE_GAP: Duration = Duration.ofSeconds(1)
    }
}
