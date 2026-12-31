package com.circaso.identity.api

import com.circaso.shared.DeviceId
import com.circaso.shared.DomainEvent
import com.circaso.shared.InstantSerializer
import com.circaso.shared.Network
import com.circaso.shared.UserId
import kotlinx.serialization.Serializable
import java.time.Instant

/** The stream these are published on is `events:identity`. No raw phone number goes on it: only the HMAC. */

@Serializable
data class AccountActivated(val userId: UserId, val phoneHmac: String, val hints: Hints = Hints()) : DomainEvent {
    override val type: String get() = TYPE

    @Serializable
    data class Hints(val displayName: String? = null, val avatarUrl: String? = null)

    companion object {
        const val TYPE = "identity.AccountActivated"
    }
}

@Serializable
data class PhoneChanged(val userId: UserId, val oldPhoneHmac: String, val newPhoneHmac: String) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.PhoneChanged"
    }
}

@Serializable
data class DeviceReplaced(val userId: UserId, val oldDeviceId: DeviceId, val newDeviceId: DeviceId) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.DeviceReplaced"
    }
}

/**
 * [sessionId] is over and its phone must sign in again: it signed out (I8), or somebody used an old refresh token of
 * it (I7). The gateway tells that session's socket and closes it (decision 2026-10-25).
 */
@Serializable
data class SignedOut(val userId: UserId, val sessionId: SessionId) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.SignedOut"
    }
}

/**
 * The same phone signed in again, so a new session took over from [sessionId] (I2 `DONE`, or I6 on the same phone). The
 * gateway closes that session's socket **without** `session.revoked`: the phone may still be waiting for the answer
 * with its new session, and the frame would make it sign the person out.
 */
@Serializable
data class SessionReplaced(val userId: UserId, val sessionId: SessionId) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.SessionReplaced"
    }
}

/**
 * I10: the phone asked to be forgotten, which ended [sessionId]. The gateway closes that session's socket **without**
 * `session.revoked`: the phone asked for it itself, and the frame could reach it before the answer and interrupt the app
 * while it removes its key and the person's data.
 */
@Serializable
data class DeviceRemoved(val userId: UserId, val sessionId: SessionId) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.DeviceRemoved"
    }
}

@Serializable
data class AccountStatusChanged(val userId: UserId, val status: AccountStatus) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.AccountStatusChanged"
    }
}

@Serializable
data class AccountRelinked(val userId: UserId, val provider: String) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.AccountRelinked"
    }
}

@Serializable
data class AccountDeleted(val userId: UserId) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.AccountDeleted"
    }
}

/**
 * Ops created a support account (decision 2026-10-31). It is `ACTIVE` from the start, with no phone, device or
 * login, so it carries no `phoneHmac`; users makes its profile from [displayName] and claims [handle] for it.
 */
@Serializable
data class SupportAccountCreated(val userId: UserId, val displayName: String, val handle: String) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.SupportAccountCreated"
    }
}

/**
 * The person's PIN Vault was opened (2026-11-11): the phone fetched its ciphertext to decrypt the wallet PIN. The wallet
 * pauses outgoing payments for a while after it (`payment_holds`, reason `VAULT_OPENED`), counted from the envelope's
 * `occurredAt`, so whoever opened it can't empty the wallet before the owner hears about it.
 */
@Serializable
data class PinVaultOpened(
    val userId: UserId,
    /** The wallet network whose vault was opened (2026-11-18); payments pause on that network only. */
    val network: Network = Network.TESTNET,
) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.PinVaultOpened"
    }
}

/**
 * The verified badge (2026-11-24): whether the person's identity is verified now, with Didit's live environment (ramp
 * reports it; a sandbox approval never counts). [verifiedAt] is when, null when not verified. Published only when the
 * answer changed. Never a document, a name or anything read from the ID.
 */
@Serializable
data class IdentityVerificationChanged(
    val userId: UserId,
    val verified: Boolean,
    @Serializable(with = InstantSerializer::class) val verifiedAt: Instant? = null,
) : DomainEvent {
    override val type: String get() = TYPE

    companion object {
        const val TYPE = "identity.IdentityVerificationChanged"
    }
}
