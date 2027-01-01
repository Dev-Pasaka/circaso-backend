package com.circaso.identity.domain.models

import com.circaso.identity.api.AccountKind
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.SessionId
import com.circaso.integrations.api.SocialIdentity
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.DeviceId
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Scope
import com.circaso.shared.UserId
import java.time.Instant
import java.util.UUID

enum class Verification { NONE, PENDING, VERIFIED }

data class Account(
    val userId: UserId,
    val phone: PhoneNumber?,
    val status: AccountStatus,
    val activeDeviceId: DeviceId?,
    val verification: Verification,
    val sessionVersion: Int,
    val createdAt: Instant,
    /** Set when the account turns `DELETED`: when its grace period ends. */
    val deleteAfter: Instant? = null,
    /** The row's version when it was read; a write checks it, so a stale copy never overwrites a newer one. */
    val version: Long = 0,
    /** Set at creation and never changed: a support account can't become a person's, or the other way round. */
    val kind: AccountKind = AccountKind.PERSON,
    /** When the identity was verified with Didit's live environment (the verified badge); null unless [verification] is `VERIFIED`. */
    val verifiedAt: Instant? = null,
    /** When ramp last said where the verification stands: a report no newer than this is ignored. */
    val verificationChangedAt: Instant? = null,
) {
    /** A support account never gets an `app` session (decision 2026-10-31); ops reaches it instead. */
    val isSupport: Boolean get() = kind == AccountKind.SUPPORT
}

data class ProviderLink(
    val userId: UserId,
    val provider: SocialProvider,
    val subject: String,
    val email: String?,
    val linkedAt: Instant,
    /** Whether the provider said [email] is verified; false for a login without an email. */
    val emailVerified: Boolean = false,
) {
    companion object {
        /** The login [identity] proves, as an account's link made at [linkedAt]. */
        fun of(
            userId: UserId,
            identity: SocialIdentity,
            linkedAt: Instant,
        ) = ProviderLink(
            userId = userId,
            provider = identity.provider,
            subject = identity.subject,
            email = identity.email,
            linkedAt = linkedAt,
            emailVerified = identity.email != null && identity.emailVerified,
        )
    }
}

/**
 * A verified email a sign-in brought that isn't the one stored for its login. It is stored only once that sign-in has
 * given an app session: until then the token alone must not move where the owner's security alerts go.
 */
class SignInEmailChange(val provider: SocialProvider, val subject: String, val email: String) {
    override fun toString(): String = "SignInEmailChange(***)"
}

enum class DeviceStatus { ACTIVE, REPLACED, REMOVED }

data class Device(
    val userId: UserId,
    val deviceId: DeviceId,
    val platform: String,
    val model: String,
    val appVersion: String,
    val publicKey: String,
    val keyAlgorithm: String,
    val pushToken: String?,
    /** The iPhone's PushKit token, for incoming-call rings sent straight to APNs; null elsewhere. */
    val voipToken: String?,
    val status: DeviceStatus,
    val registeredAt: Instant,
    val lastSeenAt: Instant,
)

enum class SessionStatus { ACTIVE, REVOKED }

data class Session(
    val sessionId: SessionId,
    val userId: UserId,
    val deviceId: DeviceId,
    /** SHA-256 of the live refresh token; the token itself is never stored. */
    val currentTokenHash: String,
    val scope: Scope,
    val status: SessionStatus,
    val createdAt: Instant,
    val rotatedAt: Instant,
)

enum class SecurityEventType {
    SIGN_IN,
    SIGN_OUT,
    NEW_PHONE,
    PHONE_VERIFIED,
    PROVIDER_LINKED,
    PROVIDER_UNLINKED,
    DEVICE_REMOVED,
    DELETION_REQUESTED,
    RECOVERY_REQUESTED,
    PHONE_RELEASE_REQUESTED,
    SESSION_REUSE,
    SUPPORT_ACCOUNT_CREATED,

    /** Staff suspended the account on the ops gateway (decision 2026-11-08); every session ended with it. */
    SUSPENDED,

    /** Staff gave a suspended account back; the person signs in again. */
    UNSUSPENDED,

    /** The PIN Vault was created or replaced (2026-11-11); [SecurityEvent.detail] is its new version. */
    VAULT_SAVED,

    /** The PIN Vault's ciphertext was fetched to be decrypted: payments pause for 24 hours and the owner is told. */
    VAULT_OPENED,

    /** The PIN Vault was deleted by its owner. */
    VAULT_REMOVED,

    /** Group key backup was turned on (2026-11-12): its first root saved; [SecurityEvent.detail] is its version. */
    KEY_BACKUP_ON,

    /** The group key backup's root was replaced; [SecurityEvent.detail] is its new version. */
    KEY_BACKUP_CHANGED,

    /** Group key backup was turned off: its root and every group key deleted by the owner. */
    KEY_BACKUP_OFF,

    /** The person's identity was verified (Didit live, through ramp; 2026-11-24): the verified badge. */
    IDENTITY_VERIFIED,

    /** The verification was taken back, expired or reset by staff: the badge went away. */
    IDENTITY_UNVERIFIED,
}

data class SecurityEvent(
    val userId: UserId,
    /** Time-ordered UUID; null until stored. */
    val eventId: UUID?,
    val type: SecurityEventType,
    val deviceModel: String?,
    val detail: String?,
)

enum class RecoveryStatus {
    RECEIVED,
    VERIFYING,
    NOTICE_SENT,
    RELINKED,
    REJECTED,
    CANCELLED,
    ;

    companion object {
        /** Still being decided: the person who asked must keep the account that holds their new login. */
        val OPEN = setOf(RECEIVED, VERIFYING, NOTICE_SENT)
    }
}

data class SupportRecovery(
    val userId: UserId,
    val requestId: UUID,
    val status: RecoveryStatus,
    val contactEmail: String,
    val note: String?,
    val idCheck: String?,
    val selfieMatch: String?,
    val agentId: String?,
    val noticeSentAt: Instant?,
    val relinkAfter: Instant?,
    val newProvider: SocialProvider?,
    val newSubject: String?,
)
