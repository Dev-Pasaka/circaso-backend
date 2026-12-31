package com.circaso.ramp.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycStatus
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

    suspend fun of(row: Verification): Read {
        val sessionId = row.sessionId ?: return Read.Gone
        val provider = providers.named(row.provider) ?: return Read.Gone
        return when (val asked = provider.decision(row.environment, sessionId)) {
            is Resource.Success -> documentIn(asked.data, row)?.let { Read.Found(it) } ?: Read.Gone
            is Resource.Error -> if (asked.error is IntegrationError.Unavailable) Read.Down else Read.Gone
        }
    }

    private fun documentIn(decision: KycDecision, row: Verification): KycDocument? =
        decision
            .takeIf { it.status in APPROVED && it.subject in setOf(null, row.subject.reference) }
            ?.document
            ?.takeIf { identities.of(it) == row.identityKey }

    private companion object {
        val APPROVED = setOf(KycStatus.APPROVED, KycStatus.DOCUMENT_EXPIRED)
    }
}
