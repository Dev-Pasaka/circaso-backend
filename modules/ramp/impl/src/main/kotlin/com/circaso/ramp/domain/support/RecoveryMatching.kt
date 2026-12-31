package com.circaso.ramp.domain.support

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryReason
import com.circaso.integrations.api.KycProofs
import com.circaso.ramp.domain.models.RecoveryVerdict
import com.circaso.ramp.domain.models.Verification

/**
 * What is known when a recovery check has been approved. [accountPerson] is the account's person key, or the one
 * just read from its old approval; it is compared with and never written anywhere.
 */
class RecoveryFacts(
    val account: Verification,
    val accountPerson: String?,
    val personKey: String?,
    val identityKey: String,
    val proofs: KycProofs?,
    /** Our references for sessions that are no surprise: the account, this case, one before it that raised no doubt, the same person's merchant account. */
    val ownSubjects: Set<String>,
) {
    override fun toString(): String = "RecoveryFacts(***)"
}

/**
 * Is the person who passed the check the account's owner? Three proofs, and all of them: the provider approved the
 * document, the liveness and the face match; the ID number or the document is the account's; and the face is linked
 * to the very session the account was verified in. An ID number is no secret, so a good enough forgery could pass the
 * first two: only the face says it is the same person.
 *
 * The session is named, not only the account: whoever holds an unlocked phone can run a check of their own on the
 * account, and their face would then be linked to it as well.
 *
 * Whatever is missing or unclear is [RecoveryAnswer.UNSURE].
 */
object RecoveryMatching {
    fun judge(facts: RecoveryFacts): RecoveryVerdict {
        val isSamePerson = facts.accountPerson != null && facts.accountPerson == facts.personKey
        val isSameDocument = facts.account.identityKey == facts.identityKey
        val isOtherPerson = facts.accountPerson != null && facts.personKey != null && !isSamePerson
        val proofs = facts.proofs
        return when {
            isOtherPerson && !isSameDocument -> RecoveryVerdict(RecoveryAnswer.DIFFERENT)
            isOtherPerson -> unsure(RecoveryReason.KEYS_DISAGREE)
            !isSamePerson && !isSameDocument -> unsure(RecoveryReason.NOT_COMPARABLE)
            proofs == null || !proofs.areApproved -> unsure(RecoveryReason.CHECKS_INCOMPLETE)
            proofs.isDoubted -> unsure(RecoveryReason.DOCUMENT_DOUBTED)
            !isKnownOnlyHere(proofs, facts.ownSubjects) -> unsure(RecoveryReason.KNOWN_ELSEWHERE)
            !isFaceLinked(proofs, facts.account) -> unsure(RecoveryReason.FACE_NOT_LINKED)
            else -> RecoveryVerdict(RecoveryAnswer.SAME, matchedKey = matchedKey(facts, isSamePerson))
        }
    }

    fun unsure(reason: RecoveryReason) = RecoveryVerdict(RecoveryAnswer.UNSURE, reason)

    private val KycProofs.areApproved: Boolean
        get() = isDocumentApproved && isLivenessApproved && isFaceMatchApproved

    private fun isKnownOnlyHere(proofs: KycProofs, own: Set<String>): Boolean =
        proofs.hasEveryMatch &&
            (proofs.documentMatches + proofs.faceMatches).all { it.subject in own && it.isBlocklisted == false }

    private fun isFaceLinked(proofs: KycProofs, account: Verification): Boolean {
        val verifiedIn = account.approvedSessionId ?: return false
        return proofs.faceMatches.any { it.subject == account.subject.reference && it.sessionId == verifiedIn }
    }

    /** A key the account's row holds: one only read from its old approval isn't on it. */
    private fun matchedKey(facts: RecoveryFacts, isSamePerson: Boolean): String? =
        facts.account.personKey?.takeIf { isSamePerson } ?: facts.account.identityKey
}
