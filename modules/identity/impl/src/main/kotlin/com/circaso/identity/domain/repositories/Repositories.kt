package com.circaso.identity.domain.repositories

import com.circaso.identity.api.SessionId
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.DeletionFeedback
import com.circaso.identity.domain.models.Device
import com.circaso.identity.domain.models.GroupKeyBackup
import com.circaso.identity.domain.models.GroupKeyPosition
import com.circaso.identity.domain.models.KeyBackupRoot
import com.circaso.identity.domain.models.PinVault
import com.circaso.identity.domain.models.ProviderLink
import com.circaso.identity.domain.models.SavedNames
import com.circaso.identity.domain.models.SecurityEvent
import com.circaso.identity.domain.models.SecurityEventType
import com.circaso.identity.domain.models.Session
import com.circaso.identity.domain.models.SignInEmailChange
import com.circaso.identity.domain.models.SupportRecovery
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.DeviceId
import com.circaso.shared.EventEnvelope
import com.circaso.shared.PhoneNumber
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

interface AccountRepository {
    suspend fun find(userId: UserId): Account?

    /**
     * The account, locked until the open transaction ends (`SELECT … FOR UPDATE`). Every operation that changes an
     * account, its devices, sessions or logins takes this lock first (the lock-order rule), so two requests for the
     * same person run one after the other and each decides on what the other committed. Only inside
     * `Transactor.run`.
     */
    suspend fun lock(userId: UserId): Account?

    /** The account that holds [phone], if any. */
    suspend fun findByPhone(phone: PhoneNumber): Account?

    /** A new account, written in the transaction that claims its Google/Apple login (or, for support, by ops). */
    suspend fun create(account: Account)

    /** Support accounts in user-id order (oldest first), [after] being the last id of the previous page. */
    suspend fun supportAccounts(after: UserId?, limit: Int): List<Account>

    /**
     * Claims [phone] for [account] (read under its lock, at its version) through the unique index on the number. True
     * when the number is now the account's; false when another account holds it. A false answer leaves the transaction
     * unusable (the database refused the row), so the caller returns an error from `Transactor.attempt`, which rolls
     * everything back.
     */
    suspend fun claimPhone(account: Account, phone: PhoneNumber): Boolean

    /**
     * Deletes up to [limit] accounts still `PENDING_PHONE` that were created before [createdBefore], with their
     * logins, devices, sessions and security log, in one transaction. Rows another transaction holds are skipped
     * this time, and an account whose login an open support case (I15) is waiting to move is spared while the case is
     * open. Returns how many accounts went; their numbers are free again.
     */
    suspend fun deleteAbandoned(createdBefore: Instant, limit: Int): Int

    /** Up to [limit] `DELETED` accounts whose grace period ended by [now], oldest first. */
    suspend fun dueForDeletion(now: Instant, limit: Int): List<UserId>

    /**
     * Deletes the account and every identity row of it (logins, devices, sessions, security log, support cases, PIN
     * Vault, key backup), but only if it is still `DELETED` with its grace ended by [now] (`DELETE … RETURNING`, so of two jobs
     * racing, one deletes and the other finds nothing). True when this call deleted it. Inside `Transactor.run`, with the event.
     */
    suspend fun completeDeletion(userId: UserId, now: Instant): Boolean
}

interface ProviderRepository {
    /** The account that owns a Google/Apple login. */
    suspend fun ownerOf(provider: SocialProvider, subject: String): UserId?

    /**
     * Claims [link]'s login for its account through the unique `(provider, subject)` index (`INSERT … ON CONFLICT DO
     * NOTHING`). True when the login is now the account's: newly written, already its own, or replacing the account's
     * other login of the same provider. False when another account holds it; a false answer may leave the transaction
     * unusable, so the caller returns an error from `Transactor.attempt`.
     */
    suspend fun claim(link: ProviderLink): Boolean

    /**
     * After the token of a login that is already linked was checked: refreshes whether [email] is [verified], if it is
     * the email stored for that login (whatever its case). True when it is another one and [verified], so it should
     * replace the stored email ([replaceEmail]) once the sign-in completes; nothing is changed for it here.
     *
     * Best effort, like [replaceEmail]: a failure is logged and answers false, because it must not stop anyone from
     * signing in. Call both outside `Transactor.run`, so that each is a transaction of its own: inside another one, a
     * refused statement would abort that one too, although nothing was thrown.
     */
    suspend fun refreshEmailVerified(
        provider: SocialProvider,
        subject: String,
        email: String,
        verified: Boolean,
    ): Boolean

    /**
     * After the sign-in that brought [change] gave an app session: stores its email, marked verified, if the login is
     * still [userId]'s. When it was linked doesn't move. Best effort: a failure is logged, never thrown.
     */
    suspend fun replaceEmail(userId: UserId, change: SignInEmailChange)

    /** The earliest linked first, so that whoever takes the first one keeps getting the same login. */
    suspend fun links(userId: UserId): List<ProviderLink>
}

interface DeviceRepository {
    suspend fun find(userId: UserId, deviceId: DeviceId): Device?

    /**
     * Moves the active phone's `last_seen_at` forward to [at] (never back, and never on a replaced or removed phone);
     * true when it moved. What the staff count of active people reads (decision 2026-11-08).
     */
    suspend fun touch(
        userId: UserId,
        deviceId: DeviceId,
        at: Instant,
    ): Boolean
}

interface SessionRepository {
    /** The session, unless it has expired (30 days after its last rotation). */
    suspend fun find(sessionId: SessionId): Session?

    /**
     * Ends the session if it is still active (`UPDATE … WHERE status = 'ACTIVE' RETURNING`): the revoked session, or
     * null when it had already ended, expired or never existed. Exactly one caller sees it end.
     */
    suspend fun revoke(sessionId: SessionId): Session?

    /** Ends every active session of [userId] the same way; the ones this call ended, for the gateway's deny-list. */
    suspend fun revokeAll(userId: UserId): List<SessionId>

    /**
     * Whether any session of [userId], ended since or not, was opened or refreshed at or after [since]. Reaches back
     * 30 days at most, when expired sessions are purged.
     */
    suspend fun usedSince(userId: UserId, since: Instant): Boolean
}

interface SecurityLogRepository {
    /** Newest first; [before] is the last event id of the previous page (keyset paging). */
    suspend fun list(
        userId: UserId,
        before: UUID?,
        limit: Int,
    ): List<SecurityEvent>

    /** Whether an event of [type] was logged for [userId] at or after [since]. */
    suspend fun hasSince(
        userId: UserId,
        type: SecurityEventType,
        since: Instant,
    ): Boolean
}

/**
 * The PIN Vault, one per account (2026-11-11). Changed only through [Changes.vaults] and [Changes.removedVaults], read
 * under the account's lock, so two phones saving at once run one after the other and the second sees the first's
 * version.
 */
interface VaultRepository {
    suspend fun find(userId: UserId): PinVault?
}

/**
 * The group key backup (2026-11-12): one sealed root and up to [MAX_GROUP_KEYS] group key blobs per account. Changed
 * only through [Changes.keyBackupRoots], [Changes.groupKeys] and [Changes.removedKeyBackups], read under the account's
 * lock, so two phones writing at once run one after the other.
 */
interface KeyBackupRepository {
    suspend fun findRoot(userId: UserId): KeyBackupRoot?

    suspend fun findGroupKey(
        userId: UserId,
        chatId: UUID,
        metaVersion: Int,
    ): GroupKeyBackup?

    /** Whether the account has backed up any key of [chatId], at any `metaVersion`. */
    suspend fun hasGroupKeys(userId: UserId, chatId: UUID): Boolean

    suspend fun countGroupKeys(userId: UserId): Int

    /** Keyset paging in `(chatId, metaVersion)` order, starting after [after] (from the start when null). */
    suspend fun listGroupKeys(
        userId: UserId,
        after: GroupKeyPosition?,
        limit: Int,
    ): List<GroupKeyBackup>

    /** The account's sealed saved names, or null when none were saved (changed through [Changes.savedNames]). */
    suspend fun findSavedNames(userId: UserId): SavedNames?

    companion object {
        const val MAX_GROUP_KEYS = 10_000
    }
}

interface RecoveryRepository {
    suspend fun find(requestId: UUID): SupportRecovery?
}

/** Everything one operation changes, written in one transaction together with its outbox rows. */
data class Changes(
    /** Accounts read in this transaction; each write checks the version it was read at. */
    val accounts: List<Account> = emptyList(),
    val devices: List<Device> = emptyList(),
    val sessions: List<Session> = emptyList(),
    val removedProviderLinks: List<ProviderLink> = emptyList(),
    val securityEvents: List<SecurityEvent> = emptyList(),
    val recoveries: List<SupportRecovery> = emptyList(),
    /** PIN Vaults written as they are now, each replacing the account's one vault. */
    val vaults: List<PinVault> = emptyList(),
    /** Accounts whose PIN Vault is deleted. */
    val removedVaults: List<UserId> = emptyList(),
    /** Key backup roots written as they are now, each replacing the account's one root. */
    val keyBackupRoots: List<KeyBackupRoot> = emptyList(),
    /** Group key blobs written as they are now, each replacing the one at its (account, chat, metaVersion). */
    val groupKeys: List<GroupKeyBackup> = emptyList(),
    /** Saved names blobs written as they are now, each replacing the account's one blob. */
    val savedNames: List<SavedNames> = emptyList(),
    /** Accounts whose whole key backup (root, every group key and the saved names) is deleted. */
    val removedKeyBackups: List<UserId> = emptyList(),
    /** Why people asked for their account to go (I17), stored apart from the account. */
    val deletionFeedback: List<DeletionFeedback> = emptyList(),
    /** Written to the outbox in the same transaction, then published once it commits. */
    val events: List<EventEnvelope> = emptyList(),
)

interface IdentityStore {
    /**
     * Writes [changes] and their outbox rows inside the open transaction. An account in [Changes.accounts] keeps its
     * number; a number is claimed only through `AccountRepository.claimPhone`.
     */
    suspend fun write(changes: Changes)

    /** Right after the commit: puts the events on the stream (a failure is left to the outbox relay). */
    suspend fun publish(changes: Changes)

    /** A convenience for an operation with no decision to make inside the transaction: [write] in one, then [publish]. */
    suspend fun commit(changes: Changes)
}
