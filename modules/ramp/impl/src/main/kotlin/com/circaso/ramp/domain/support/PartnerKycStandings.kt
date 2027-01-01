package com.circaso.ramp.domain.support

import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycSharing
import com.circaso.integrations.api.KycStatus
import com.circaso.payments.api.PartnerKycStanding
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.Network
import com.circaso.shared.OnceIn
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether we stand behind a person whom a payment partner is about to be told of (2027-01-01). Passing our own check is
 * not enough: the person has to be the only one we know behind their document and face, and their provider has to say
 * so now. Anything that can't be told is [PartnerKycStanding.CANT_SAY]. Nothing about the person leaves here.
 *
 * Somebody seen elsewhere, or doubted, is held for staff, who can clear it ([PersonHolds]).
 *
 * A no that isn't final ([PartnerKycStanding.UNDER_REVIEW], [PartnerKycStanding.CANT_SAY]) is remembered for a few
 * seconds on this server, and staff hear of each cause, and each other account behind it, once an hour for one person.
 * A yes is never remembered.
 *
 * On the testnet our rows are enough: its checks are simulated, and no real partner works there.
 */
class PartnerKycStandings(
    private val gates: Gates,
    private val rows: VerificationRepository,
    private val providers: KycProviders,
    private val verifications: Verifications,
    private val personKeys: PersonKeys,
    private val holds: PersonHolds,
    private val alerts: RampAlerts,
    private val clock: Clock,
) {
    private val tells = OnceIn(Duration.ofHours(1), clock)
    private val noes = ConcurrentHashMap<String, No>()

    suspend fun known(userId: UserId, network: Network): PartnerKycStanding {
        val settings = gates.settingsOf(network)
        when (gates.refusal(userId, settings)) {
            null -> Unit
            RampError.KycRequired -> return PartnerKycStanding.IDENTITY_REQUIRED
            else -> return PartnerKycStanding.BLOCKED
        }
        if (network == Network.TESTNET) return PartnerKycStanding.CLEAR
        if (settings.kycEnvironment != KycEnvironment.LIVE) return PartnerKycStanding.CANT_SAY
        val row = rows.find(Subject.user(userId), KycEnvironment.LIVE)
        return when {
            row?.status != VerificationStatus.VERIFIED -> PartnerKycStanding.IDENTITY_REQUIRED

            // No key of the person's yet is fine here (V21): [confirmed] gives them theirs, or says no.
            row.sessionId == null || row.identityKey == null -> PartnerKycStanding.CANT_SAY

            else -> PartnerKycStanding.CLEAR
        }
    }

    /** [known], the provider's word on the approval, and [known] again: they may have been barred meanwhile. */
    suspend fun confirmed(userId: UserId, network: Network): PartnerKycStanding {
        val before = known(userId, network)
        if (before != PartnerKycStanding.CLEAR || network == Network.TESTNET) return before
        val row = rows.find(Subject.user(userId), KycEnvironment.LIVE) ?: return PartnerKycStanding.CANT_SAY
        val said = lastNo(row) ?: providerOn(row).also { remember(row, it) }
        if (said.problem != null && tells.isFirst("$userId ${said.problem} ${said.other}")) {
            alerts.partnerKycHeld(userId, said.problem, said.other)
        }
        if (said.standing != PartnerKycStanding.CLEAR) return said.standing
        val isSameCheck = rows.find(row.subject, row.environment)?.sessionId == row.sessionId
        return if (isSameCheck) known(userId, network) else PartnerKycStanding.CANT_SAY
    }

    /** [problem] is our code for staff, null when there is nothing for them; [other] the account it is about. */
    private class Said(val standing: PartnerKycStanding, val problem: String? = null, val other: UserId? = null)

    /** What was said of this very approval a moment ago, when it wasn't yes: asking again at once changes nothing. */
    private fun lastNo(row: Verification): Said? =
        noes[row.subject.reference]
            ?.takeIf { it.sessionId == row.sessionId && it.at.plus(REMEMBERED).isAfter(clock.instant()) }
            ?.said

    private fun remember(row: Verification, said: Said) {
        val now = clock.instant()
        noes.values.removeIf { !it.at.plus(REMEMBERED).isAfter(now) }
        if (said.problem != null) noes[row.subject.reference] = No(row.sessionId, said, now)
    }

    private class No(val sessionId: String?, val said: Said, val at: Instant)

    private suspend fun providerOn(row: Verification): Said {
        val provider = providers.named(row.provider)?.takeIf { it.isAvailable(row.environment) }
        val sessionId = row.sessionId
        if (provider == null || sessionId == null) return cantSay("provider_not_offered")
        val decision =
            provider.decision(row.environment, sessionId).getOrNull() ?: return cantSay("provider_silent")
        if (decision.subject != row.subject.reference) return cantSay("about_somebody_else")
        if (decision.status != KycStatus.APPROVED) return takenBack(row, decision)
        return when (decision.sharing) {
            KycSharing.CLEAR -> named(row, decision)
            KycSharing.KNOWN_ELSEWHERE, KycSharing.SUSPECT -> unlessCleared(row, sessionId, decision)
            null -> cantSay("not_readable")
        }
    }

    /** Held, unless an admin cleared these very causes and nobody behind them is barred. Then it is as if clear. */
    private suspend fun unlessCleared(
        row: Verification,
        sessionId: String,
        decision: KycDecision,
    ): Said {
        val hold = holds.of(row, sessionId, decision)
        val problem = hold.problem
        val block = hold.block
        return when {
            problem == null || !hold.isHeld -> named(row, decision)
            hold.isCleared && block != null -> held("person_barred", block.userId ?: block.sourceUserId)
            else -> held(problem.code)
        }
    }

    private suspend fun named(row: Verification, decision: KycDecision): Said =
        if (row.personKey == null) keyed(row, decision) else CLEAR

    /** Somebody verified before people had a key of their own: without it nobody can tell who else they are. */
    private suspend fun keyed(row: Verification, decision: KycDecision): Said =
        when (val filled = personKeys.fill(row, decision)) {
            PersonKeys.Filled.Keyed -> CLEAR
            is PersonKeys.Filled.Clash -> held(filled.problem, filled.other)
            is PersonKeys.Filled.Unknown -> cantSay(filled.problem)
        }

    /** The provider no longer stands by the approval. Applied as any news of it is, so the whole app says the same. */
    private suspend fun takenBack(row: Verification, decision: KycDecision): Said {
        val now = verifications.takeBack(row, decision) ?: return cantSay("status_unclear")
        val isStillVerified = now.status == VerificationStatus.VERIFIED
        return if (isStillVerified) held("approval_withdrawn") else Said(PartnerKycStanding.IDENTITY_REQUIRED)
    }

    private fun held(problem: String, other: UserId? = null) = Said(PartnerKycStanding.UNDER_REVIEW, problem, other)

    private fun cantSay(problem: String) = Said(PartnerKycStanding.CANT_SAY, problem)

    private companion object {
        val CLEAR = Said(PartnerKycStanding.CLEAR)
        val REMEMBERED: Duration = Duration.ofSeconds(30)
    }
}
