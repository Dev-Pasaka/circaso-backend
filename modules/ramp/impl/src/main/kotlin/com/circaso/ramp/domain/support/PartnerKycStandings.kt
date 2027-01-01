package com.circaso.ramp.domain.support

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
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull

/**
 * Whether we stand behind a person whom a payment partner is about to be told of (2027-01-01). Passing our own check is
 * not enough: the person has to be the only one we know behind their document and face, and their provider has to say
 * so now. Anything that can't be told is [PartnerKycStanding.CANT_SAY]. Nothing about the person leaves here.
 *
 * On the testnet our rows are enough: its checks are simulated, and no real partner works there.
 */
class PartnerKycStandings(
    private val gates: Gates,
    private val rows: VerificationRepository,
    private val providers: KycProviders,
    private val verifications: Verifications,
    private val alerts: RampAlerts,
) {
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

            // Verified before people had a key of their own: nobody can tell who else they are.
            row.personKey == null || row.sessionId == null -> PartnerKycStanding.CANT_SAY

            else -> PartnerKycStanding.CLEAR
        }
    }

    /** [known], the provider's word on the approval, and [known] again: they may have been barred meanwhile. */
    suspend fun confirmed(userId: UserId, network: Network): PartnerKycStanding {
        val before = known(userId, network)
        if (before != PartnerKycStanding.CLEAR || network == Network.TESTNET) return before
        val row = rows.find(Subject.user(userId), KycEnvironment.LIVE) ?: return PartnerKycStanding.CANT_SAY
        val said = providerOn(row)
        if (said != PartnerKycStanding.CLEAR) return said.also { tellStaff(userId, it) }
        val isSameCheck = rows.find(row.subject, row.environment)?.sessionId == row.sessionId
        return if (isSameCheck) known(userId, network) else PartnerKycStanding.CANT_SAY
    }

    private suspend fun providerOn(row: Verification): PartnerKycStanding {
        val sessionId = row.sessionId ?: return PartnerKycStanding.CANT_SAY
        val provider =
            providers.named(row.provider)?.takeIf { it.isAvailable(row.environment) }
                ?: return PartnerKycStanding.CANT_SAY
        val decision =
            provider.decision(row.environment, sessionId).getOrNull() ?: return PartnerKycStanding.CANT_SAY
        if (decision.subject != row.subject.reference) return PartnerKycStanding.CANT_SAY
        if (decision.status != KycStatus.APPROVED) return takenBack(row)
        return when (decision.sharing) {
            KycSharing.CLEAR -> PartnerKycStanding.CLEAR
            KycSharing.KNOWN_ELSEWHERE, KycSharing.SUSPECT -> PartnerKycStanding.UNDER_REVIEW
            null -> PartnerKycStanding.CANT_SAY
        }
    }

    /** The provider no longer stands by the approval. Applied as any news of it is, so the whole app says the same. */
    private suspend fun takenBack(row: Verification): PartnerKycStanding {
        val isStillVerified = verifications.refresh(row).verification.status == VerificationStatus.VERIFIED
        return if (isStillVerified) PartnerKycStanding.UNDER_REVIEW else PartnerKycStanding.IDENTITY_REQUIRED
    }

    private fun tellStaff(userId: UserId, standing: PartnerKycStanding) {
        if (standing != PartnerKycStanding.IDENTITY_REQUIRED) alerts.partnerKycHeld(userId, standing.name)
    }
}
