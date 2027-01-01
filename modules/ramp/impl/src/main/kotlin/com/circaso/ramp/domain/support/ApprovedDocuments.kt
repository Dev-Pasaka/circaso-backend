package com.circaso.ramp.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.domain.models.ApprovalStanding
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.shared.Resource

/**
 * The document an account was approved with, read again from the provider: what gives a verification from before the
 * person key its person. It is believed only when it is the very document the row's identity key was made from.
 */
class ApprovedDocuments(private val providers: KycProviders, private val identities: IdentityKeys) {
    sealed interface Read {
        class Found(val document: KycDocument) : Read {
            override fun toString(): String = "Found(***)"
        }

        /** The provider answered, and doesn't show that document (any more), or nobody can be asked. */
        data object Gone : Read

        /** The provider couldn't be reached: asking again later may work. */
        data object Down : Read
    }

    /** From the approval the account's keys came from, whatever was started since. */
    suspend fun of(row: Verification): Read {
        val sessionId = row.keyedSessionId ?: row.sessionId ?: return Read.Gone
        val provider = providers.named(row.provider) ?: return Read.Gone
        return when (val asked = provider.decision(row.environment, sessionId)) {
            is Resource.Success -> documentIn(asked.data, row)?.let { Read.Found(it) } ?: Read.Gone
            is Resource.Error -> if (asked.error is IntegrationError.Unavailable) Read.Down else Read.Gone
        }
    }

    /**
     * Whether the provider still stands by the approval in [Verification.approvedSessionId]: once another check has
     * replaced it on the row, nothing else would tell us it was taken back. Null while it can't be asked.
     */
    suspend fun stillStands(row: Verification): Boolean? {
        val sessionId = row.approvedSessionId ?: return false
        val provider = providers.named(row.provider) ?: return false
        return when (val asked = provider.decision(row.environment, sessionId)) {
            is Resource.Success -> asked.data.status in APPROVED && asked.data.subject == row.subject.reference
            is Resource.Error -> if (asked.error is IntegrationError.Rejected) false else null
        }
    }

    /**
     * How the approval in [Verification.approvedSessionId] stands at the provider now, for giving an account back to
     * its owner. It counts as good only when it shows the very document the account's key was made from; a word about
     * anybody else is none. Null while nobody can be asked: that isn't an answer.
     */
    suspend fun standing(row: Verification): ApprovalStanding? {
        val sessionId = row.approvedSessionId ?: return ApprovalStanding.NONE
        // Without the key no document could be recognised, and a good approval would be called an expired one.
        if (!identities.isAvailable) return null
        val provider = providers.named(row.provider) ?: return null
        val decision =
            when (val asked = provider.decision(row.environment, sessionId)) {
                is Resource.Success -> asked.data
                is Resource.Error -> return ApprovalStanding.NONE.takeIf { asked.error is IntegrationError.Rejected }
            }
        return when {
            decision.status !in APPROVED || decision.subject != row.subject.reference -> ApprovalStanding.NONE
            decision.status == KycStatus.APPROVED && documentIn(decision, row) != null -> ApprovalStanding.APPROVED
            else -> ApprovalStanding.DOCUMENT_EXPIRED
        }
    }

    /** The document in [decision], when it is the very one [row]'s identity key was made from. */
    fun documentIn(decision: KycDecision, row: Verification): KycDocument? =
        decision
            .takeIf { it.status in APPROVED && it.subject in setOf(null, row.subject.reference) }
            ?.document
            ?.takeIf { identities.of(it) == row.identityKey }

    private companion object {
        val APPROVED = setOf(KycStatus.APPROVED, KycStatus.DOCUMENT_EXPIRED)
    }
}
