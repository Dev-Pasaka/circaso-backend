package com.circaso.payments.domain.usecases

import com.circaso.integrations.api.PartnerUsdAmounts
import com.circaso.payments.api.PartnerKycAnswer
import com.circaso.payments.api.PartnerKycAsk
import com.circaso.payments.api.PartnerKycDecision
import com.circaso.payments.api.PartnerKycPage
import com.circaso.payments.api.PartnerKycReason
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.api.PartnerKycView
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.payments.domain.repositories.PartnerStandingRepository
import com.circaso.payments.domain.support.Confirmation
import com.circaso.payments.domain.support.Entry
import com.circaso.payments.domain.support.PartnerKycGate
import com.circaso.payments.domain.support.PartnerKycReads
import com.circaso.payments.domain.support.decision
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock

/** Whether a person may make one top-up through a partner, as far as identity goes. It keeps nothing. */
class CheckPartnerKyc(private val gate: PartnerKycGate) {
    suspend operator fun invoke(ask: PartnerKycAsk): PartnerKycDecision {
        val person = gate.personOf(ask.userId, ask.network, ask.partner) ?: return refused(PartnerKycReason.CLOSED)
        val entry =
            when (val entry = gate.entry(person)) {
                is Entry.Open -> entry
                is Entry.Closed -> return refused(entry.reason)
                Entry.CantSay -> return PartnerKycDecision(PartnerKycAnswer.CANT_SAY)
            }
        val given =
            when (val confirmation = gate.confirm(person, entry)) {
                is Confirmation.Given -> confirmation
                is Confirmation.Refused -> return refused(confirmation.reason)
                Confirmation.CantSay -> return PartnerKycDecision(PartnerKycAnswer.CANT_SAY)
            }
        val said = gate.ask(given, PartnerUsdAmounts(ask.depositUsd, ask.payoutUsd))
        return said?.decision() ?: PartnerKycDecision(PartnerKycAnswer.CANT_SAY)
    }

    /** Agreeing is the person's own next step, on the screen the partner's page is opened from. */
    private fun refused(reason: PartnerKycReason): PartnerKycDecision {
        val isNextStep = reason == PartnerKycReason.CONSENT_REQUIRED
        return PartnerKycDecision(if (isNextStep) PartnerKycAnswer.NEEDS_PAGE else PartnerKycAnswer.REFUSED, reason)
    }
}

/** Where a person stands with the partner they would top up through, and what they do next. */
class GetPartnerKyc(private val reads: PartnerKycReads) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<PartnerKycView> =
        reads.view(userId, network)
}

/**
 * Records that a person agreed to the wording that was on their screen; agreeing again keeps the first time. Only
 * somebody for whom it is the next step, so nobody agrees to what isn't offered to them.
 */
class AgreeToPartnerKyc(
    private val gate: PartnerKycGate,
    private val reads: PartnerKycReads,
    private val consents: ConsentRepository,
    private val clock: Clock,
) {
    suspend operator fun invoke(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<PartnerKycView> {
        val person = gate.personOf(userId, network) ?: return Resource.error(PaymentsError.PartnerKycClosed)
        if (version != person.wording.version) return Resource.error(PaymentsError.ConsentOutdated)
        val entry = gate.entry(person)
        if (entry == Entry.Closed(PartnerKycReason.IDENTITY_REQUIRED)) return Resource.error(PaymentsError.KycRequired)
        if (entry == Entry.Closed(PartnerKycReason.CONSENT_REQUIRED)) {
            consents.record(Consent(userId, person.partner, version, clock.instant()))
        }
        return reads.view(person)
    }
}

/**
 * A fresh link to the partner's own page. Also while a check is running: the partner counts one that was opened and
 * left as running for half an hour, and the same page goes on with it.
 */
class OpenPartnerKycPage(private val gate: PartnerKycGate, private val reads: PartnerKycReads) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<PartnerKycPage> {
        val person = gate.personOf(userId, network) ?: return Resource.error(PaymentsError.PartnerKycClosed)
        val read =
            when (val read = reads.read(person, isForPage = true)) {
                is Resource.Error -> return read
                is Resource.Success -> read.data
            }
        if (read.state == PartnerKycState.NEEDS_PAGE && read.pageUrl == null) {
            gate.pageMissing(person)
            return Resource.error(PaymentsError.PartnerKycUnavailable)
        }
        val isToOpen = read.state == PartnerKycState.NEEDS_PAGE || read.state == PartnerKycState.PENDING
        return Resource.success(PartnerKycPage(read.state, read.pageUrl.takeIf { isToOpen }))
    }
}

/** The stored states of one person on a network, for staff. It asks no partner. */
class ListPartnerStandings(private val rows: PartnerStandingRepository) {
    suspend operator fun invoke(userId: UserId, network: Network): Resource<List<PartnerStanding>> =
        Resource.success(rows.ofUser(userId, network))
}

/**
 * Forgets where a deleted person stood with every partner. Safe to run twice, and while the partner is being asked: the
 * answer finds no row, and nothing writes a new one for an account that isn't active.
 */
class ForgetPartnerStandings(private val rows: PartnerStandingRepository) {
    suspend operator fun invoke(userId: UserId): Resource<Unit> = Resource.success(rows.deleteAll(userId))
}
