package com.circaso.identity.domain.ports

import com.circaso.identity.api.SessionId
import com.circaso.identity.domain.models.SignInEmailChange
import com.circaso.shared.DeviceId
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Scope
import com.circaso.shared.UserId
import java.time.Duration

/** Signs and publishes access tokens, and makes the secrets refresh tokens rotate to. */
interface TokenIssuer {
    fun issue(
        userId: UserId,
        deviceId: DeviceId,
        sessionId: SessionId,
        scope: Scope,
        sessionVersion: Int,
    ): IssuedToken

    /**
     * The secret of the refresh token that follows [refreshToken]: always the same one for the same token, and
     * impossible to work out from the token without the server's key. So a refresh whose answer was lost can be
     * answered again with the very token that was lost, though only hashes are stored.
     */
    fun nextRefreshSecret(refreshToken: String): String

    /** The public keys behind `/.well-known/jwks.json`, with a key id each. */
    fun publicKeys(): List<PublicKey>
}

data class IssuedToken(val token: String, val expiresInSeconds: Long)

/** An Ed25519 public key: [x] is the base64url raw key, as a JWK carries it. */
data class PublicKey(val keyId: String, val x: String)

/** Phone numbers as keyed hashes (events) and sealed text (the one place a number must wait in Redis). */
interface PhoneProtection {
    /** HMAC-SHA256 of the E.164 number under the phone-HMAC key shared with users. */
    fun hmac(phone: PhoneNumber): String

    fun seal(phone: PhoneNumber): String

    fun unseal(sealed: String): PhoneNumber?
}

/** Checks a signature made by a phone's hardware-backed key. */
interface DeviceKeyVerifier {
    fun verify(
        publicKey: String,
        algorithm: String,
        payload: ByteArray,
        signature: ByteArray,
    ): Boolean

    /** True if [publicKey] is a key of [algorithm] we can verify with. */
    fun isValid(publicKey: String, algorithm: String): Boolean
}

enum class AttestationMode { LOG, ENFORCE }

/** Play Integrity (Android) and App Attest (iOS). */
interface AttestationVerifier {
    /** True if the token proves a genuine app on a genuine phone. */
    suspend fun verify(
        platform: String,
        deviceId: DeviceId,
        attestation: String?,
    ): Boolean
}

/** The short-lived state identity keeps in Redis (`idn:` prefix). */
interface IdentityCache {
    // I1/I2: single-use nonce
    suspend fun saveNonce(nonce: String)

    suspend fun consumeNonce(nonce: String): Boolean

    // I3-I5: pending SMS code
    suspend fun saveOtp(verificationId: String, otp: PendingOtp)

    suspend fun otp(verificationId: String): PendingOtp?

    /** Adds one wrong attempt and returns the count, or null when the code is gone. */
    suspend fun recordWrongAttempt(verificationId: String): Long?

    suspend fun markOtpProven(verificationId: String)

    suspend fun deleteOtp(verificationId: String)

    /** Counts one code request; returns how many have been requested in the window. */
    suspend fun countCodeRequestForPhone(phoneHmac: String): Long

    suspend fun countCodeRequestForDevice(deviceId: DeviceId): Long

    suspend fun codeRequestRetryAfter(phoneHmac: String): Duration?

    suspend fun lockAccountCodes(userId: UserId)

    suspend fun codeLockRemaining(userId: UserId): Duration?

    // phone verified on this device, waiting for the device key (I6)
    suspend fun markPhoneVerified(userId: UserId, deviceId: DeviceId)

    suspend fun isPhoneVerified(userId: UserId, deviceId: DeviceId): Boolean

    // Gateway deny-list for access tokens of a revoked session
    suspend fun revoke(sessionId: SessionId)

    suspend fun isRevoked(sessionId: SessionId): Boolean

    /** The live session of a device, so replacing the phone can revoke it. */
    suspend fun rememberDeviceSession(
        userId: UserId,
        deviceId: DeviceId,
        sessionId: SessionId,
    )

    suspend fun deviceSession(userId: UserId, deviceId: DeviceId): SessionId?

    // Name and photo from the provider, kept until the account activates
    suspend fun saveHints(
        userId: UserId,
        displayName: String?,
        avatarUrl: String?,
    )

    suspend fun hints(userId: UserId): Hints?

    /**
     * A new email a sign-in brought (I2), kept for the I6 that completes that very sign-in: [onboarding] is the session
     * id of the `onboarding` token it was given, and the email expires with that token. Best effort, like
     * [takeEmailChange]: a failure is logged, never thrown.
     */
    suspend fun saveEmailChange(onboarding: SessionId, change: SignInEmailChange)

    /** Reads and deletes it; null when the sign-in brought none, it expired, or it couldn't be read. */
    suspend fun takeEmailChange(onboarding: SessionId): SignInEmailChange?

    // I15 rate limit and I16 release notice
    suspend fun countRecoveryRequest(phoneHmac: String): Long

    suspend fun savePhoneRelease(phoneHmac: String, release: PhoneRelease)

    suspend fun phoneRelease(phoneHmac: String): PhoneRelease?

    /** Calls off the release of a number, if one was asked for; the limit of one request per 7 days stays counted. */
    suspend fun cancelPhoneRelease(phoneHmac: String)

    /**
     * Takes the number's one release request per 7 days for [turn], a value only this request knows; false when
     * another request has it.
     */
    suspend fun takeReleaseTurn(phoneHmac: String, turn: String): Boolean

    /** Gives the request back if it is still [turn]'s; another request's stays taken. */
    suspend fun giveBackReleaseTurn(phoneHmac: String, turn: String)

    /** Counts one PIN Vault opening in the account's hour-long window; how many it holds, this one included. */
    suspend fun countVaultOpening(userId: UserId): Long

    /** How long until the account's opening window ends; null when none is open. */
    suspend fun vaultOpeningRetryAfter(userId: UserId): Duration?
}

/** What [PendingOtp.codeHash] holds when a vendor (Twilio Verify) makes and checks the code: there is no hash of ours to compare. */
const val VENDOR_CHECKED_CODE = "vendor"

data class PendingOtp(
    val phoneHmac: String,
    val sealedPhone: String,
    val codeHash: String,
    val userId: UserId,
    val deviceId: DeviceId,
    val proven: Boolean = false,
    val attempts: Long = 0,
)

data class Hints(val displayName: String?, val avatarUrl: String?)

/** I16's log lines (the domain doesn't log by itself); never the number or its HMAC. */
interface ReleaseLog {
    /** A request ended without a release and couldn't give its 7-day turn back; [error] is the exception's class. */
    fun turnKept(error: String)
}

data class PhoneRelease(val ownerUserId: UserId, val requesterUserId: UserId, val releaseAtEpochMillis: Long)

/** What a verified access token says. */
data class AccessClaims(
    val userId: UserId,
    val deviceId: DeviceId,
    val sessionId: SessionId,
    val scope: Scope,
    val sessionVersion: Int,
)

/** Checks an access token's signature (current and previous keys) and expiry. Null for anything that fails. */
interface AccessTokenVerifier {
    fun verify(token: String): AccessClaims?
}

/**
 * What came of a refresh token that isn't the live one (I7), for watching how often each happens. The time since the
 * session last rotated is all it is told: never whose session, or which token.
 */
interface RefreshLog {
    fun answeredAgain(rotatedAgo: Duration)

    fun reuseEndedSession(rotatedAgo: Duration)
}
