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
import com.circaso.identity.domain.ports.ReleaseLog
import com.circaso.identity.domain.ports.Transactor
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.repositories.IdentityStore
import com.circaso.identity.domain.repositories.ProviderRepository
import com.circaso.identity.domain.support.IdentityConfig
import com.circaso.identity.domain.support.isCurrentFor
import com.circaso.identity.domain.support.randomToken
import com.circaso.identity.domain.support.sha256Hex
import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailGateway
import com.circaso.integrations.api.IntegrationError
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
    private val log: ReleaseLog,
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
        val holderEmail = providers.links(owner.userId).firstNotNullOfOrNull { it.email }
        val opened = open(otp.phoneHmac, release, command, holderEmail)
        if (opened is Resource.Error) return opened
        // The release stands, so nothing after it may fail the request. A code left behind opens nothing: the turn is
        // taken, and it expires in minutes.
        withContext(NonCancellable) { runCatching { cache.deleteOtp(command.verificationId) } }
        return Resource.success(releaseAt)
    }

    /**
     * Takes the number's one request per 7 days, then logs the [release], tells the holder and saves it. A request
     * that ends without a release, refused, failed or cancelled, gives its turn back, or the person would wait 7 days
     * for nothing.
     *
     * The holder is told before the save, so no release stands that they weren't told about, not even when the server
     * stops in between. The other way round, an email about a release that then failed, does no harm.
     */
    private suspend fun open(
        phoneHmac: String,
        release: PhoneRelease,
        command: ReleaseCommand,
        holderEmail: String?,
    ): Resource<Unit> {
        val turn = randomToken(16)
        var settled = false
        try {
            if (!cache.takeReleaseTurn(phoneHmac, turn)) {
                // Nothing of this request to undo; a release found now is the one of the request that has the turn.
                settled = true
                return Resource.error(SharedError.RateLimited(config.phoneReleaseNotice.seconds))
            }
            val logged = logRequest(command.principal, release.ownerUserId)
            if (logged is Resource.Error) return logged
            val told = holderEmail?.let { tell(it, command.verificationId) }
            if (told is Resource.Error) return told
            cache.savePhoneRelease(phoneHmac, release)
            settled = true
            return logged
        } finally {
            if (!settled) undo(phoneHmac, release, turn)
        }
    }

    /**
     * The key makes a repeat within the code's few minutes deliver once. Any failure answers alike: what is wrong with
     * the holder's address is not the requester's to know.
     */
    private suspend fun tell(holderEmail: String, verificationId: String): Resource<Unit> {
        val key = "phone-release-${sha256Hex(verificationId)}"
        return when (email.send(holderEmail, Email.RecoveryStarted, idempotencyKey = key)) {
            is Resource.Success -> Resource.success(Unit)
            is Resource.Error -> Resource.error(IntegrationError.Unavailable("Email"))
        }
    }

    /**
     * On the way out of a refusal or a failure: never throws over it, and runs even when cancelled. A save that failed
     * may still have reached Redis, so the release is looked for, and taken back if it is this request's: the
     * requester is being told it failed. Redis runs our commands in the order they were sent, so the answer counts for
     * that save. The turn goes last: when Redis can't answer, whether there is a release is unknown and the turn stays
     * taken.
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
            }.onFailure {
                log.turnKept(it::class.simpleName.orEmpty())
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
