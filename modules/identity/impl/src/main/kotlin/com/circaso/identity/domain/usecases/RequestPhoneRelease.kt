package com.circaso.identity.domain.usecases

import com.circaso.identity.api.Principal
import com.circaso.identity.domain.errors.IdentityError
import com.circaso.identity.domain.models.ReleaseCommand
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
import com.circaso.identity.domain.repositories.ProviderRepository
import com.circaso.identity.domain.support.IdentityConfig
import com.circaso.identity.domain.support.isCurrentFor
import com.circaso.identity.domain.support.randomToken
import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailGateway
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.UserId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant

/**
 * I16: frees a number held by a lost, unverified account, 7 days after the SIM was proven and the old account
 * declared abandoned. Verified accounts are recovered by support instead. The number changes hands the next time
 * the same person verifies it after the notice has run out (see `PhoneOwnership`). One request per number per 7 days.
 *
 * The holder calls it off by coming back: signing in, refreshing or being verified before the number moves.
 *
 * TODO(decision: how the old phone cancels the release) there is no route to do it without using the account.
 */
class RequestPhoneRelease(
    private val transactor: Transactor,
    private val cache: IdentityCache,
    private val accounts: AccountRepository,
    private val providers: ProviderRepository,
    private val phones: PhoneProtection,
    private val store: IdentityStore,
    private val email: EmailGateway,
    private val config: IdentityConfig,
    private val clock: Clock,
) {
    suspend operator fun invoke(command: ReleaseCommand): Resource<Instant> {
        if (!command.confirmAbandon) {
            return Resource.error(
                SharedError.Malformed("confirmAbandon", "must be true"),
            )
        }
        val userId = command.principal.userId
        val requester = accounts.find(userId) ?: return Resource.error(SharedError.TokenInvalid)
        if (!command.principal.isCurrentFor(requester)) return Resource.error(IdentityError.SessionRevoked)
        val otp = cache.otp(command.verificationId)
        if (otp == null || !otp.proven || otp.userId != userId) return Resource.error(IdentityError.CodeExpired)

        val phone = phones.unseal(otp.sealedPhone) ?: return Resource.error(IdentityError.CodeExpired)
        val owner = accounts.findByPhone(phone) ?: return Resource.error(IdentityError.ReleaseNotAllowed)
        if (owner.userId == userId ||
            owner.verification == Verification.VERIFIED
        ) {
            return Resource.error(IdentityError.ReleaseNotAllowed)
        }
        val releaseAt = clock.instant().plus(config.phoneReleaseNotice)
        val release = PhoneRelease(owner.userId, userId, releaseAt.toEpochMilli())
        val opened = open(otp.phoneHmac, release, command.principal)
        if (opened is Resource.Error) return opened
        cache.deleteOtp(command.verificationId)
        providers
            .links(
                owner.userId,
            ).firstNotNullOfOrNull { it.email }
            ?.let { email.send(it, Email.RecoveryStarted) }
        return Resource.success(releaseAt)
    }

    /**
     * Takes the number's one request per 7 days, then logs and saves the [release]. A request that ends without a
     * release, refused, failed or cancelled, gives its turn back, or the person would wait 7 days for nothing.
     */
    private suspend fun open(
        phoneHmac: String,
        release: PhoneRelease,
        principal: Principal,
    ): Resource<Unit> {
        val turn = randomToken(16)
        var saved = false
        try {
            if (!cache.takeReleaseTurn(phoneHmac, turn)) {
                return Resource.error(SharedError.RateLimited(config.phoneReleaseNotice.seconds))
            }
            val logged = logRequest(principal, release.ownerUserId)
            if (logged is Resource.Error) return logged
            cache.savePhoneRelease(phoneHmac, release)
            saved = true
            return logged
        } finally {
            if (!saved) undo(phoneHmac, release, turn)
        }
    }

    /**
     * On the way out of a refusal or a failure: never throws over it, and runs even when cancelled. A save that failed
     * may still have reached Redis, so the release is looked for, and taken back if it is this request's: its holder
     * was never told. Redis runs our commands in the order they were sent, so the answer counts for that save. The
     * turn goes last: when Redis can't answer, whether there is a release is unknown and the turn stays taken.
     */
    private suspend fun undo(
        phoneHmac: String,
        release: PhoneRelease,
        turn: String,
    ) {
        withContext(NonCancellable) {
            runCatching {
                if (cache.phoneRelease(phoneHmac) == release) cache.cancelPhoneRelease(phoneHmac)
                cache.giveBackReleaseTurn(phoneHmac, turn)
            }
        }
    }

    /**
     * Before the release is saved, since it lives in Redis: the requester's lock settles whether their token still
     * counts, and a refusal leaves no release behind.
     */
    private suspend fun logRequest(principal: Principal, ownerId: UserId): Resource<Unit> =
        transactor.attempt("accounts.request-phone-release") {
            val requester = accounts.lock(principal.userId) ?: return@attempt Resource.error(SharedError.TokenInvalid)
            if (!principal.isCurrentFor(requester)) return@attempt Resource.error(IdentityError.SessionRevoked)
            store.write(
                Changes(
                    securityEvents =
                        listOf(SecurityEvent(ownerId, null, SecurityEventType.PHONE_RELEASE_REQUESTED, null, null)),
                ),
            )
            Resource.success(Unit)
        }
}
