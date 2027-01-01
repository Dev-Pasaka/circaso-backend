package com.circaso.ramp.domain.support

import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycProviders
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.IdentityClaimLost
import com.circaso.ramp.domain.models.PersonClaim
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.models.VerificationStatus
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.UserId

/**
 * Gives one person verified before the person key theirs, from the decision just read for them (2027-01-01): no new
 * check, and only the key is kept. It bars nobody and lifts nothing. Whoever can't be given one cleanly stays as they
 * are, for a person to look at; `RekeyIdentities` is what settles everybody, and is run by hand.
 */
class PersonKeys(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    private val identities: IdentityKeys,
    private val transactor: Transactor,
    providers: KycProviders,
) {
    private val documents = ApprovedDocuments(providers, identities)

    sealed interface Filled {
        data object Keyed : Filled

        /** The person is barred, holds another account ([other]), or may be somebody barred whom nobody can name. */
        data class Clash(val problem: String, val other: UserId? = null) : Filled

        /** Nothing can be said: what they were verified with isn't shown, or the approval isn't there any more. */
        data class Unknown(val problem: String) : Filled
    }

    /** Changes nothing unless [row] is still that very approval and has no key. */
    suspend fun fill(row: Verification, decision: KycDecision): Filled {
        val document = documents.documentIn(decision, row) ?: return Filled.Unknown("other_document")
        val personKey = identities.ofPerson(document) ?: return Filled.Unknown("no_id_number")
        return try {
            transactor.run("kyc.fill-person") { claim(row, personKey) }
        } catch (_: IdentityClaimLost) {
            // Another account of the same person claimed it at this moment.
            otherAccount(row, personKey)
        }
    }

    /** Under the lock a block takes too, so a block on the person and this never miss each other. */
    private suspend fun claim(row: Verification, personKey: String): Filled {
        val now = rows.lock(row.subject).firstOrNull { it.environment == row.environment }
        val isSameApproval =
            now?.status == VerificationStatus.VERIFIED &&
                now.sessionId == row.sessionId &&
                now.identityKey == row.identityKey
        if (now == null || !isSameApproval) return CHANGED
        if (now.personKey != null) return if (now.personKey == personKey) Filled.Keyed else CHANGED
        row.subject.userId
            ?.let { blocks.ofUser(it) }
            ?.let { return barred(it) }
        blocks.ofIdentity(listOfNotNull(row.identityKey, personKey))?.let { return barred(it) }
        if (blocks.hasUnknownPersons()) return Filled.Clash("a_block_names_no_person")
        return when (rows.claimPerson(now, personKey)) {
            PersonClaim.CLAIMED -> Filled.Keyed
            PersonClaim.TAKEN -> otherAccount(row, personKey)
            PersonClaim.CHANGED -> CHANGED
        }
    }

    private fun barred(block: Block) = Filled.Clash("person_barred", block.userId ?: block.sourceUserId)

    private suspend fun otherAccount(row: Verification, personKey: String): Filled {
        val holder = rows.byPersonKey(row.subject.kind, row.environment, personKey)
        return Filled.Clash("other_account", holder?.subject?.userId)
    }

    private companion object {
        val CHANGED = Filled.Unknown("approval_changed")
    }
}
