package com.circaso.identity.domain.support

import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.AccountStatusChanged
import com.circaso.identity.api.DeletionGuard
import com.circaso.identity.api.Principal
import com.circaso.identity.domain.errors.IdentityError
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.NextStep
import com.circaso.identity.domain.models.PhoneVerifiedResult
import com.circaso.identity.domain.models.SecurityEvent
import com.circaso.identity.domain.models.SecurityEventType
import com.circaso.identity.domain.models.Verification
import com.circaso.identity.domain.ports.IdentityCache
import com.circaso.identity.domain.ports.PhoneProtection
import com.circaso.identity.domain.ports.PhoneRelease
import com.circaso.identity.domain.ports.Transactor
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.repositories.IdentityStore
import com.circaso.identity.domain.repositories.SecurityLogRepository
import com.circaso.identity.domain.repositories.SessionRepository
import com.circaso.shared.EventBus
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.UserId
import com.circaso.shared.envelope
import java.time.Clock
import java.time.Instant

/**
 * What a proven SIM means, whether it was proven by an SMS code (I4) or a carrier token (I5): on sign-up the
 * number is claimed for the account; on a new phone it must be the account's own number. One account per number,
 * never merged. A number held by an abandoned, unverified account is taken over once its 7-day release notice
 * (I16) has run out, only by the person who asked for the release, and only if it is still abandoned by then.
 *
 * The claim is a write through the unique index on `accounts.phone` (`AccountRepository.claimPhone`), inside
 * `Transactor.attempt`: a number another account holds is refused, and everything the operation wrote before is
 * rolled back, so two sign-ups racing for one number can't both win.
 */
class PhoneOwnership(
    private val transactor: Transactor,
    private val accounts: AccountRepository,
    private val sessions: SessionRepository,
    private val securityLog: SecurityLogRepository,
    private val guards: List<DeletionGuard>,
    private val store: IdentityStore,
    private val cache: IdentityCache,
    private val phones: PhoneProtection,
    private val bus: EventBus,
    private val config: IdentityConfig,
    private val clock: Clock,
) {
    /** [account] as read just now, and [principal] the onboarding token that proved the SIM. */
    suspend fun confirm(
        account: Account,
        phone: PhoneNumber,
        principal: Principal,
    ): Resource<PhoneVerifiedResult> {
        if (!principal.isCurrentFor(account)) return Resource.error(IdentityError.SessionRevoked)
        return when (account.status) {
            AccountStatus.ACTIVE -> {
                if (account.phone != phone) return Resource.error(IdentityError.PhoneMismatch)
                cache.markPhoneVerified(account.userId, principal.deviceId)
                Resource.success(PhoneVerifiedResult(phone.masked(), NextStep.REGISTER_DEVICE))
            }

            AccountStatus.PENDING_PHONE -> {
                claimForSignUp(phone, principal)
            }

            else -> {
                Resource.error(IdentityError.PhoneMismatch)
            }
        }
    }

    private suspend fun claimForSignUp(phone: PhoneNumber, principal: Principal): Resource<PhoneVerifiedResult> {
        val holder = accounts.findByPhone(phone)
        val claimed =
            when {
                holder == null || holder.userId == principal.userId -> claim(phone, principal)
                else -> takeOverIfReleased(phone, holder.userId, principal)
            }
        if (claimed is Resource.Error) return claimed
        cache.markPhoneVerified(principal.userId, principal.deviceId)
        return Resource.success(PhoneVerifiedResult(phone.masked(), NextStep.REGISTER_DEVICE))
    }

    /** Sets the number on the still-pending account, unless another account got it first. */
    private suspend fun claim(phone: PhoneNumber, principal: Principal): Resource<Unit> =
        transactor.attempt("accounts.claim-phone") {
            val account = accounts.lock(principal.userId) ?: return@attempt Resource.error(SharedError.TokenInvalid)
            if (!principal.isCurrentFor(account)) return@attempt Resource.error(IdentityError.SessionRevoked)
            if (account.status != AccountStatus.PENDING_PHONE) return@attempt Resource.error(IdentityError.PhoneTaken)
            claimAndLog(account, phone)
        }

    /**
     * Closes the abandoned account and gives its number to the requester in one transaction, if the notice they
     * started has run out. The closed account is deleted like any other (I14): `deleteAfter` set, its sessions ended
     * and `AccountStatusChanged` written, so it is completed after the grace period. The release lives in Redis, so it
     * is read before the transaction; the event is published and the sessions denied after the commit.
     *
     * The request checked only that the account wasn't verified, and that was a week ago or more, so whether it is
     * abandoned is decided here. The [guards] are asked before the transaction (the wallet refuses while the account
     * holds funds and when it can't say); what identity knows itself is checked under the holder's lock
     * ([isStillAbandoned]). The release is read again after the guards: the wallet may take seconds to ask Circle, and
     * an owner who signs in meanwhile calls the release off. Every refusal about the holder is `identity.phone_taken`,
     * the answer the app already gives for a number that isn't free.
     */
    private suspend fun takeOverIfReleased(
        phone: PhoneNumber,
        holderId: UserId,
        principal: Principal,
    ): Resource<Unit> {
        val requester = principal.userId
        val phoneHmac = phones.hmac(phone)
        val release =
            cache.phoneRelease(phoneHmac)?.takeIf { isDue(it, holderId, requester) }
                ?: return Resource.error(IdentityError.PhoneTaken)
        if (guards.any { it.canDelete(holderId) is Resource.Error }) return Resource.error(IdentityError.PhoneTaken)
        if (cache.phoneRelease(phoneHmac) != release) return Resource.error(IdentityError.PhoneTaken)
        val noticeStart = Instant.ofEpochMilli(release.releaseAtEpochMillis).minus(config.phoneReleaseNotice)
        val closed = Changes(events = listOf(bus.envelope(AccountStatusChanged(holderId, AccountStatus.DELETED))))
        val ended =
            transactor.attempt("accounts.take-over-phone") {
                // Two accounts are always locked in the same order, so two operations can't wait for each other.
                val locked = listOf(holderId, requester).sortedBy { it.value }.associateWith { accounts.lock(it) }
                val account = locked[requester] ?: return@attempt Resource.error(SharedError.TokenInvalid)
                if (!principal.isCurrentFor(account)) return@attempt Resource.error(IdentityError.SessionRevoked)
                val holder = locked[holderId]?.takeIf { it.phone == phone }
                val isPending = account.status == AccountStatus.PENDING_PHONE
                if (holder == null || !isPending || !isStillAbandoned(holder, noticeStart)) {
                    return@attempt Resource.error(IdentityError.PhoneTaken)
                }
                val ended = sessions.revokeAll(holderId)
                // The abandoned account lets go of the number first, so the claim below doesn't meet itself.
                store.write(closed.copy(accounts = listOf(close(holder))))
                when (val claimed = claimAndLog(account, phone)) {
                    is Resource.Error -> claimed
                    is Resource.Success -> Resource.success(ended)
                }
            }
        val closedSessions =
            when (ended) {
                is Resource.Success -> ended.data
                is Resource.Error -> return ended
            }
        store.publish(closed)
        closedSessions.forEach { cache.revoke(it) }
        return Resource.success(Unit)
    }

    /** Inside the transaction: the claim, then its log entry; refused when another account holds the number. */
    private suspend fun claimAndLog(account: Account, phone: PhoneNumber): Resource<Unit> {
        if (!accounts.claimPhone(account, phone)) return Resource.error(IdentityError.PhoneTaken)
        store.write(
            Changes(
                securityEvents =
                    listOf(
                        SecurityEvent(account.userId, null, SecurityEventType.PHONE_VERIFIED, null, null),
                    ),
            ),
        )
        return Resource.success(Unit)
    }

    /**
     * Inside the transaction, on the locked [holder]: nobody came back to it since [noticeStart]. It isn't verified,
     * and no verification was reported since; no session was opened or refreshed since; staff didn't give it back
     * from a suspension since; and it isn't suspended, blocked or being recovered, which are staff's to end, nor a
     * support account.
     */
    private suspend fun isStillAbandoned(holder: Account, noticeStart: Instant): Boolean {
        if (holder.isSupport || holder.status !in RELEASABLE) return false
        if (holder.verification == Verification.VERIFIED) return false
        if (holder.verificationChangedAt?.isBefore(noticeStart) == false) return false
        if (securityLog.hasSince(holder.userId, SecurityEventType.UNSUSPENDED, noticeStart)) return false
        return !sessions.usedSince(holder.userId, noticeStart)
    }

    /** An account its owner had already deleted is still deleted on the day it was promised. */
    private fun close(holder: Account) =
        holder
            .copy(
                status = AccountStatus.DELETED,
                phone = null,
                activeDeviceId = null,
                deleteAfter = holder.deleteAfter ?: clock.instant().plus(config.deletionGrace),
            ).withSignInsEnded()

    private fun isDue(
        release: PhoneRelease,
        holderId: UserId,
        requester: UserId,
    ): Boolean =
        release.ownerUserId == holderId &&
            release.requesterUserId == requester &&
            release.releaseAtEpochMillis <= clock.millis()

    private companion object {
        /** In use, never finished signing up, or already on its way out by its owner's own request (I14). */
        val RELEASABLE = setOf(AccountStatus.ACTIVE, AccountStatus.PENDING_PHONE, AccountStatus.DELETED)
    }
}
