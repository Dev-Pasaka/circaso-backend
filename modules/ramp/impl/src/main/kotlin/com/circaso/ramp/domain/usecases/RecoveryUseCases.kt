package com.circaso.ramp.domain.usecases

import com.circaso.identity.api.RecoveryAnswer
import com.circaso.identity.api.RecoveryCheckLink
import com.circaso.identity.api.RecoveryCheckResult
import com.circaso.identity.api.RecoveryFlags
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.KycProvider
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycSession
import com.circaso.integrations.api.KycSessionRequest
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.RecoveryCheck
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.RecoveryCheckRepository
import com.circaso.ramp.domain.support.RecoveryCheckBook
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** Whether an account holds a verified person's key, so somebody asking for it can be compared with its owner. */
class CanCheckRecovery(private val book: RecoveryCheckBook) {
    suspend operator fun invoke(account: UserId): Boolean = book.personOf(account) != null
}

/**
 * Starts a recovery case's check, or hands out the open one's link again. An attempt is taken in the database before
 * the provider is asked and given back when it starts nothing, so three is the most a case can cost whoever races.
 *
 * The link is never kept: for an open check the provider is asked for it again, which gives the same session while
 * that one is unfinished. When it gives another instead, that one is counted before its link is handed out.
 */
class StartRecoveryCheck(
    private val book: RecoveryCheckBook,
    private val checks: RecoveryCheckRepository,
    private val providers: KycProviders,
    private val identities: IdentityKeys,
    private val alerts: RampAlerts,
    private val clock: Clock,
) {
    suspend operator fun invoke(caseId: UUID, account: UserId): Resource<RecoveryCheckLink> {
        val settings = book.liveSettings() ?: return Resource.error(RampError.KycNotConfigured)
        val provider = providers.named(settings.kycProvider)
        if (provider == null || !provider.isAvailable(RecoveryCheckBook.LIVE) || !identities.isAvailable) {
            return Resource.error(RampError.KycNotConfigured)
        }
        book.personOf(account) ?: return Resource.error(RampError.RecoveryNothingToCompare)
        val known = checks.find(caseId)
        if (known != null && known.account != account) return Resource.error(RampError.RecoveryCheckClosed)
        if (known == null || !known.isOpen || known.sessionId == null) {
            return begin(caseId, account, settings, provider)
        }
        val now = book.refresh(known)
        return when {
            !now.isAnswered -> Resource.error(RampError.KycUnavailable)
            now.check.isOpen && now.isWithPerson -> resume(now.check, settings, provider)
            now.check.isOpen -> Resource.error(RampError.RecoveryCheckClosed)
            else -> begin(caseId, account, settings, provider)
        }
    }

    private suspend fun begin(
        caseId: UUID,
        account: UserId,
        settings: RampSettings,
        provider: KycProvider,
    ): Resource<RecoveryCheckLink> {
        val now = clock.instant()
        val reserved =
            checks.reserve(caseId, account, settings.kycProvider, now, now.minus(ABANDONED_AFTER))
                ?: return Resource.error(refusalOf(checks.find(caseId)))
        val session =
            when (val opened = open(reserved, settings, provider)) {
                is Resource.Error -> return opened.also { checks.release(reserved, clock.instant()) }
                is Resource.Success -> opened.data
            }
        checks.attach(reserved, session.sessionId, session.expiresAt, clock.instant())
            ?: return Resource.error(RampError.KycUnavailable)
        return Resource.success(linkOf(session))
    }

    private suspend fun resume(
        check: RecoveryCheck,
        settings: RampSettings,
        provider: KycProvider,
    ): Resource<RecoveryCheckLink> {
        val session =
            when (val opened = open(check, settings, provider)) {
                is Resource.Error -> return opened
                is Resource.Success -> opened.data
            }
        if (session.sessionId != check.sessionId) {
            checks.replaceSession(check, session.sessionId, session.expiresAt, clock.instant())
                ?: return Resource.error(
                    if (check.isLast) RampError.RecoveryAttemptsExceeded else RampError.KycUnavailable,
                )
        }
        return Resource.success(linkOf(session))
    }

    private suspend fun open(
        check: RecoveryCheck,
        settings: RampSettings,
        provider: KycProvider,
    ): Resource<KycSession> {
        val request =
            KycSessionRequest(
                environment = RecoveryCheckBook.LIVE,
                subject = check.reference,
                workflowId = settings.kycWorkflowRecovery,
                validFor = settings.kycPendingFor,
            )
        val opened = provider.startSession(request)
        if (opened !is Resource.Error) return opened
        if (opened.error is IntegrationError.Rejected) alerts.stuck("recovery.start", "refused_by_provider")
        val isConfigured = opened.error !is IntegrationError.NotConfigured
        return Resource.error(if (isConfigured) RampError.KycUnavailable else RampError.KycNotConfigured, opened.cause)
    }

    /** Why no attempt could be taken. */
    private fun refusalOf(check: RecoveryCheck?): RampError =
        when {
            // Another tap is starting this one now, or gave it back a moment ago.
            check == null || check.isOpen -> RampError.KycUnavailable

            check.answer != RecoveryAnswer.FAILED -> RampError.RecoveryCheckClosed

            check.isLast -> RampError.RecoveryAttemptsExceeded

            else -> RampError.KycUnavailable
        }

    private fun linkOf(session: KycSession) = RecoveryCheckLink(session.token, session.url, session.expiresAt)

    private companion object {
        /** Longer than a call to the provider can take. */
        val ABANDONED_AFTER: Duration = Duration.ofMinutes(1)
    }
}

/** Where a case's check stands, with what staff should know beside it. */
class GetRecoveryResult(
    private val book: RecoveryCheckBook,
    private val checks: RecoveryCheckRepository,
    private val blocks: BlockRepository,
) {
    suspend operator fun invoke(caseId: UUID): RecoveryCheckResult? {
        val check = checks.find(caseId)?.let { book.refreshIfDue(it) } ?: return null
        val account = book.personOf(check.account)
        return RecoveryCheckResult(
            answer = check.answer,
            reason = check.reason.takeUnless { check.isOpen },
            flags =
                RecoveryFlags(
                    isBarred = blocks.isBlocked(check.account, account?.identityKeys.orEmpty()),
                    accountVerifiedAt = account?.verifiedAt,
                ),
        )
    }
}

/**
 * The last look before an account changes hands. The provider is asked again (a reviewer may have taken the approval
 * back) and the account must still hold the key the person was matched with. Any doubt is false.
 */
class ConfirmRecoveryMatch(private val book: RecoveryCheckBook, private val checks: RecoveryCheckRepository) {
    suspend operator fun invoke(caseId: UUID): Boolean {
        val check = checks.find(caseId)?.takeIf { it.answer == RecoveryAnswer.SAME } ?: return false
        val matchedKey = check.matchedKey ?: return false
        val now = book.refresh(check)
        if (!now.isAnswered || now.check.answer != RecoveryAnswer.SAME) return false
        return matchedKey in book.personOf(check.account)?.identityKeys.orEmpty()
    }
}

/**
 * Part of `ramp.sweep-verifications`: open recovery checks whose webhook never came are read again, one the person
 * left unfinished past its time is ended, and matched keys nobody can need any more are forgotten. A check the
 * provider is still deciding waits as long as it takes.
 */
class SweepRecoveryChecks(
    private val book: RecoveryCheckBook,
    private val checks: RecoveryCheckRepository,
    private val clock: Clock,
) {
    suspend operator fun invoke(): Int {
        val now = clock.instant()
        val open = checks.open(checkedBefore = now.minus(RECHECK), createdAfter = now.minus(KEPT), LIMIT)
        open.forEach { check ->
            val read = book.refresh(check)
            val isPast = read.check.sessionExpiresAt?.isBefore(now) == true
            if (read.check.isOpen && read.hasLeftIt && isPast) book.expire(read.check)
        }
        return open.size + checks.forgetKeys(now.minus(KEPT))
    }

    private companion object {
        const val LIMIT = 100
        val RECHECK: Duration = Duration.ofMinutes(5)

        /** Past the longest a case can run: 72 hours to pass, 14 days to decide, 48 hours' notice and 7 days more. */
        val KEPT: Duration = Duration.ofDays(30)
    }
}
