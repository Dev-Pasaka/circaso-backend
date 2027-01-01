package com.circaso.ramp.domain.support

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryReason
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycDecision
import com.circaso.integrations.api.KycDeclineReason
import com.circaso.integrations.api.KycDocument
import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.RecoveryCheck
import com.circaso.ramp.domain.models.RecoveryVerdict
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.repositories.RecoveryCheckRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Recovery checks (2026-12-31): asking the provider about one and writing what it comes to, as [Verifications] does for
 * verifications and never touching those: it reads who an account was verified as and changes none of it.
 *
 * Only the live environment counts, whichever network's settings name the workflow: a sandbox approval says nothing
 * about who anybody is. While the provider can't be asked the answer stays what it was.
 */
class RecoveryCheckBook(
    private val checks: RecoveryCheckRepository,
    private val verifications: VerificationRepository,
    private val providers: KycProviders,
    private val identities: IdentityKeys,
    private val settings: SettingsBook,
    private val alerts: RampAlerts,
    private val clock: Clock,
) {
    private val documents = ApprovedDocuments(providers, identities)

    /**
     * [isAnswered] is false when the provider couldn't be asked. [isWithPerson] says the check waits on the person
     * rather than on the provider; [hasLeftIt] that the provider said outright that they haven't finished.
     */
    class Refreshed(
        val check: RecoveryCheck,
        val isAnswered: Boolean,
        val isWithPerson: Boolean = false,
        val hasLeftIt: Boolean = false,
    )

    /** The settings recovery checks run under (mainnet's first), or null while staff have named no workflow. */
    suspend fun liveSettings(): RampSettings? =
        Network.entries
            .sortedByDescending { it == Network.MAINNET }
            .map { settings.of(it) }
            .firstOrNull { it.kycEnvironment == LIVE && it.kycWorkflowRecovery.isNotBlank() }

    /** The account's live verification, when somebody was verified there and it holds a key to compare with. */
    suspend fun personOf(account: UserId): Verification? =
        verifications.find(Subject.user(account), LIVE)?.takeIf { it.wasVerified && it.identityKeys.isNotEmpty() }

    /** [refresh], for an open check the provider wasn't asked about in the last few seconds. */
    suspend fun refreshIfDue(check: RecoveryCheck): RecoveryCheck {
        val isDue = check.checkedAt.plus(RECHECK).isBefore(clock.instant())
        return if (check.isOpen && isDue) refresh(check).check else check
    }

    /** Asks the provider what became of [check]'s session. An answered check may still change: a reviewer can. */
    suspend fun refresh(check: RecoveryCheck): Refreshed {
        val sessionId = check.sessionId ?: return Refreshed(check, isAnswered = false)
        val provider = providers.named(check.provider)?.takeIf { it.isAvailable(LIVE) } ?: return unanswered(check)
        return when (val asked = provider.decision(LIVE, sessionId)) {
            is Resource.Success -> {
                apply(check, sessionId, asked.data)
            }

            is Resource.Error -> {
                // The provider has no such session: an open check can never finish, an answered one stands.
                val isGone = asked.error is IntegrationError.Rejected && check.isOpen
                if (isGone) settled(check, sessionId, failed(RecoveryReason.SESSION_EXPIRED)) else unanswered(check)
            }
        }
    }

    /** Ends a check nobody finished in time, so another may be started. */
    suspend fun expire(check: RecoveryCheck) {
        check.sessionId?.let { settled(check, it, failed(RecoveryReason.SESSION_EXPIRED)) }
    }

    private suspend fun apply(
        check: RecoveryCheck,
        sessionId: String,
        decision: KycDecision,
    ): Refreshed {
        if (decision.subject != null && decision.subject != check.reference) {
            alerts.stuck("recovery.decision", "subject_mismatch")
            return unanswered(check)
        }
        return when (decision.status) {
            KycStatus.PENDING, KycStatus.RESUBMIT -> {
                waiting(check, sessionId, isWithPerson = decision.isSubmitted != true, decision.isSubmitted == false)
            }

            KycStatus.IN_REVIEW -> {
                waiting(check, sessionId, isWithPerson = false, hasLeftIt = false)
            }

            KycStatus.DECLINED -> {
                settled(check, sessionId, failed(reasonOf(decision.declineReason)))
            }

            KycStatus.EXPIRED -> {
                settled(check, sessionId, failed(RecoveryReason.SESSION_EXPIRED))
            }

            KycStatus.DOCUMENT_EXPIRED -> {
                settled(check, sessionId, failed(RecoveryReason.DOCUMENT_EXPIRED))
            }

            KycStatus.APPROVED -> {
                judge(check, decision)?.let { settled(check, sessionId, it) } ?: unanswered(check)
            }
        }
    }

    private suspend fun waiting(
        check: RecoveryCheck,
        sessionId: String,
        isWithPerson: Boolean,
        hasLeftIt: Boolean,
    ): Refreshed {
        // One we ended for time stays ended: the provider ends it too, a moment later.
        val isOver = check.answer == RecoveryAnswer.FAILED && check.reason == RecoveryReason.SESSION_EXPIRED
        val now = if (isOver) check else settled(check, sessionId, RecoveryVerdict(RecoveryAnswer.PENDING)).check
        return Refreshed(now, isAnswered = true, isWithPerson = isWithPerson, hasLeftIt = hasLeftIt)
    }

    /** What an approval says about the account; null when something it needs can't be asked right now. */
    private suspend fun judge(check: RecoveryCheck, decision: KycDecision): RecoveryVerdict? {
        if (decision.subject == null) return RecoveryMatching.unsure(RecoveryReason.CHECKS_INCOMPLETE)
        val document = decision.document ?: return RecoveryMatching.unsure(RecoveryReason.DOCUMENT_UNREADABLE)
        val account = personOf(check.account) ?: return RecoveryMatching.unsure(RecoveryReason.NOTHING_TO_COMPARE)
        val identityKey =
            identities.of(document) ?: return null.also { alerts.stuck("recovery.identity_key", "no_master_key") }
        val personKey = identities.ofPerson(document)
        val accountPerson =
            when (
                val read =
                    olderPersonOf(
                        account,
                        isNeeded = personKey != null && account.identityKey != identityKey,
                    )
            ) {
                ApprovedDocuments.Read.Down -> return null
                ApprovedDocuments.Read.Gone -> account.personKey
                is ApprovedDocuments.Read.Found -> personKeyOf(read.document)
            }
        val keys = setOfNotNull(identityKey, personKey, accountPerson) + account.identityKeys
        val matched = decision.proofs?.let { it.documentMatches + it.faceMatches }.orEmpty()
        val own =
            matched
                .mapNotNull { it.subject }
                .toSet()
                .filter { isMerchantOf(keys, it) || isEarlierCaseOf(check.account, it) } +
                listOf(account.subject.reference, check.reference)
        val verdict =
            RecoveryMatching.judge(
                RecoveryFacts(
                    account = account,
                    accountPerson = accountPerson,
                    personKey = personKey,
                    identityKey = identityKey,
                    proofs = decision.proofs,
                    ownSubjects = own.toSet(),
                ),
            )
        return if (verdict.answer == RecoveryAnswer.SAME) confirmed(verdict, account) else verdict
    }

    /**
     * An approval another check has replaced on the row is asked about once more: had the provider taken it back
     * since, no webhook would have found it. Null while it can't be asked.
     */
    private suspend fun confirmed(verdict: RecoveryVerdict, account: Verification): RecoveryVerdict? {
        if (account.sessionId == account.approvedSessionId) return verdict
        val stands = documents.stillStands(account) ?: return null
        return if (stands) verdict else RecoveryMatching.unsure(RecoveryReason.FACE_NOT_LINKED)
    }

    private fun personKeyOf(document: KycDocument): String? = identities.ofPerson(document)

    /**
     * An account verified before the person key, seen now with another document: its old approval still says who it
     * was, while the provider shows it. [ApprovedDocuments.Read.Gone] too where there is nothing to read.
     */
    private suspend fun olderPersonOf(account: Verification, isNeeded: Boolean): ApprovedDocuments.Read {
        val isOlder = account.personKey == null && account.keyedSessionId != null
        return if (isOlder && isNeeded) documents.of(account) else ApprovedDocuments.Read.Gone
    }

    /** Whether [reference] is a merchant account verified as the very same person: one person may have both. */
    private suspend fun isMerchantOf(keys: Set<String>, reference: String): Boolean {
        val id = reference.removePrefix(MERCHANT).takeIf { it != reference } ?: return false
        val merchantId = runCatching { UUID.fromString(id) }.getOrNull() ?: return false
        val merchant = verifications.find(Subject.merchant(MerchantId(merchantId)), LIVE) ?: return false
        return merchant.keyedSessionId != null && merchant.identityKeys.any { it in keys }
    }

    /**
     * Whether [reference] is an earlier recovery case of the same account that raised no doubt: an owner who asks a
     * second time has been seen before. One that did stays a surprise, so a forger's earlier tries still count.
     */
    private suspend fun isEarlierCaseOf(account: UserId, reference: String): Boolean {
        val earlier = RecoveryCheck.caseOf(reference)?.let { checks.find(it) } ?: return false
        return earlier.account == account && earlier.endedWithoutDoubt
    }

    private suspend fun settled(
        check: RecoveryCheck,
        sessionId: String,
        verdict: RecoveryVerdict,
    ): Refreshed {
        val now = clock.instant()
        val moved = checks.settle(check.caseId, sessionId, verdict, now)
        if (moved == null) checks.touch(check.caseId, now)
        return Refreshed(moved ?: checks.find(check.caseId) ?: check, isAnswered = true)
    }

    private suspend fun unanswered(check: RecoveryCheck): Refreshed {
        checks.touch(check.caseId, clock.instant())
        return Refreshed(check, isAnswered = false)
    }

    private fun failed(reason: RecoveryReason) = RecoveryVerdict(RecoveryAnswer.FAILED, reason)

    private fun reasonOf(reason: KycDeclineReason?): RecoveryReason =
        when (reason) {
            KycDeclineReason.DOCUMENT -> RecoveryReason.DOCUMENT
            KycDeclineReason.DOCUMENT_EXPIRED -> RecoveryReason.DOCUMENT_EXPIRED
            KycDeclineReason.LIVENESS -> RecoveryReason.LIVENESS
            KycDeclineReason.FACE_MATCH -> RecoveryReason.FACE_MATCH
            KycDeclineReason.SCREENING, KycDeclineReason.REFUSED -> RecoveryReason.NOT_APPROVED
            KycDeclineReason.OTHER, null -> RecoveryReason.DECLINED
        }

    companion object {
        val LIVE = KycEnvironment.LIVE

        /** How often a read of the result may ask the provider about an open check. */
        val RECHECK: Duration = Duration.ofSeconds(5)
        private const val MERCHANT = "merchant:"
    }
}
