# Identity module

Identity answers "is this really the person behind this account, and is this request from their phone": it owns accounts, sign-in providers, the verified phone, devices, sessions and support-led recovery, and nothing about names, photos or friends. Schema `identity`, Redis prefix `idn:`, stream `events:identity`. The screen-by-screen flow, with each screen's call, is in Identity — sign-in flow.

## Overview

### Owns

- **Accounts** — `userId`, status (pending phone, active, recovery-pending, suspended, blocked, deleted), and kind: a person's (`PERSON`, every account people make) or Circaso's own support account (`SUPPORT`, made only by ops; decision 2026-10-31).
- **Sign-in providers** — Google and Apple, keyed on the provider's `sub`; one or both per account. The Google/Apple sign-in *is* the account.
- **Phone number** — exactly one verified number per account, one account per number.
- **Devices** — one active phone per account (model ready for several), each with a hardware-backed public key.
- **Sessions** — 15-minute access tokens and device-bound refresh tokens, with scopes `onboarding`, `app`, `agent`, `ops`.
- **Recovery eligibility** — whether the account completed identity verification (status and a reference only, never the documents). A lost Google/Apple login can only be relinked by support, and only for verified accounts. Since 2026-11-24 it is set from ramp's live identity verification (`ramp.UserVerificationChanged`, see "The verified badge" below), which is also what users shows as the verified badge.
- **Security log** — every sign-in, device change, verification and recovery.
- **PIN Vault and group key backup** — opaque blobs the phone sealed under a circaso.com passkey's PRF key: the wallet PIN (V1–V4) and the group meta keys under a backup root (KB1–KB5, 2026-11-12), and the person's names for their contacts as one blob under the same root (KB6–KB7). The server never sees a key.

### Contract (`identity:api`)

```kotlin
interface TokenVerifier {            // the gateway, on every request
    suspend fun verify(accessToken: String): Resource<Principal>   // userId, deviceId, scopes, sessionVersion; also checks the revoked-session deny-list
}

interface AccountDirectory {         // users (contact matching) and later modules
    suspend fun status(userId: UserId): AccountStatus?
    suspend fun kind(userId: UserId): AccountKind?          // PERSON | SUPPORT; wallet refuses SUPPORT (2026-10-31)
    suspend fun resolvePhones(phones: Set<PhoneNumber>): Map<PhoneNumber, UserId>
}

// The email of the Google/Apple sign-in, only for a payment partner the user agreed to (2026-12-31). Never log it, store
// it or put it on an event. Null unless an ACTIVE PERSON with an email the provider verified (V12); the earliest linked
// login that has one. An Apple relay address is handed out as it is.
interface SignInEmails {
    suspend fun of(userId: UserId): SignInEmail?            // toString hides the value
}

interface DeviceSignatures {         // device-bound actions; wallet transactions are signed with the Circle PIN instead
    suspend fun verify(userId: UserId, deviceId: DeviceId,
                       payload: ByteArray, signature: ByteArray): Resource<Unit>
}

// Implemented by the modules above identity (wallet first), wired in app.
// Identity asks every guard before scheduling a deletion and never depends on those modules.
interface DeletionGuard {
    suspend fun canDelete(userId: UserId): Resource<Unit>   // Error carries the guard's own code, e.g. wallet.funds_remaining
}

// Implemented by users, wired in app (decision 2026-10-31). The ops routes create support accounts, but the profile
// and the @handle are users'; identity asks through this instead of depending on users.
interface SupportProfiles {
    suspend fun checkHandle(handle: String): Resource<String>       // stored form, or users.handle_invalid / handle_taken
    suspend fun describe(ids: Set<UserId>): Map<UserId, SupportProfile>   // name and handle, for the ops list
}

// Implemented by messaging, wired in app (group key backup, 2026-11-12). KB4 asks it before storing a group key;
// identity never depends on messaging.
interface GroupMembership {
    suspend fun isMember(chatId: UUID, userId: UserId): Boolean   // false for a chat that doesn't exist
}

// Implemented by the ramp, wired in app (account recovery, 2026-12-31; nothing calls it yet). Who an account was
// verified as is the ramp's, which sits above identity. Rules: ramp.md, "Recovery checks".
interface RecoveryChecks {
    suspend fun canBeChecked(account: UserId): Boolean                    // verified live, and a key is held
    suspend fun start(caseId: UUID, account: UserId): Resource<RecoveryCheckLink>   // token, url: never stored; ramp.* codes
    suspend fun result(caseId: UUID): RecoveryCheckResult?                // PENDING | SAME | DIFFERENT | UNSURE | FAILED, reason, flags
    suspend fun stillMatches(caseId: UUID): Boolean                       // asked again just before the swap; false when unsure
}
```

```kotlin
// The number an ACTIVE PERSON's account was verified with, only for payments (2027-01-01): a payment partner sends its
// M-Pesa prompt there. Never logged, stored in the clear by the caller or put on an event; toString hides it.
interface VerifiedPhones {
    suspend fun of(userId: UserId): VerifiedPhone?
}
```

Apart from `VerifiedPhones`, the contract never hands out a user's phone number, and events carry only `phoneHmac`: HMAC-SHA256 of the E.164 number under the phone-HMAC key in `Secrets`, the same key users uses for waiting contacts. A module can match a number it already holds, but never learns one it doesn't.

### Integrations used

| Contract (`integrations:api`) | Used for | Provider now |
| --- | --- | --- |
| `PhoneVerificationGateway` | Optional: a vendor that makes, sends and checks the one-time code (`managesCodes = true`); then identity stores only a pending record marked as vendor-checked and `SmsGateway` is not used for codes | Twilio Verify |
| `SocialSignIn` | Verifying Google and Apple ID tokens; revoking Apple tokens when an account is deleted | Google, Apple |
| `CarrierPhoneVerification` | One-tap number check on Android | Firebase PNV |
| `SmsGateway` | Verification codes, sender ID "Circaso" | Africa's Talking |
| `EmailGateway` | Security alerts: new phone, support recovery started and completed; and one welcome when an account first becomes active (approved by Pasaka, 2026-10-22, since email is only held for Google/Apple sign-ins) | Resend |

Identity owns everything around these calls: generating and hashing codes, expiry, attempt limits, the wording of every message.

### Tokens

- **Access tokens:** JWTs signed with an Ed25519 key held by identity, 15 minutes, claims `sub` (userId), `did` (deviceId), `sid` (sessionId), `scp` (scope), `ver` (session version). An app session always carries two: the **user token** (`app`) and the **agent token** (`agent`).
- **Agent token:** issued with the user token whenever an app session is issued (I2 with `next: DONE`, I6) and re-issued with it on every refresh (I7), so the two always expire and rotate together. It shares the session's `sid`, has no refresh token of its own, and dies with the session (sign-out, new phone, suspension, recovery), because the gateway's deny-list is keyed on `sid`. It reaches only the read-only routes under `/v1/agent/`; the gateway refuses it everywhere else.
- **Refresh token:** `rt_<sessionId>.<secret>`, only its hash stored, rotated on every use, and accepted only with a signature from the phone it was issued to. Reuse of an old one revokes the whole session, with one exception: a **lost answer** (I7 below).
- **Session version (2026-12-31):** every token carries the account's `session_version` from when it was issued. An `onboarding` token (15 minutes) has no session row, so the version is what ends it: a suspension, a deletion and a phone take-over move it on, and I3–I6 and I15–I17 refuse a token of another version with `identity.session_revoked`, before any vendor call and again under the account's lock where they write (`domain/support/SessionVersions.kt`). An `app` or `agent` token ends with its session instead; its version isn't compared.
- **Key rotation:** public keys are published at `/v1/.well-known/jwks.json` with a key id, so a new key can be introduced without signing anyone out.

### Depends on

`shared`, `infrastructure:api` and `integrations:api`. Identity depends on no other business module, which makes it the foundation; what it needs to know from above (deletion guards, support profiles, group membership) it asks through interfaces in its own `api` that those modules implement.

## Endpoints

Seventeen app routes (plus the PIN Vault, V1–V4, and key backup, KB1–KB7): seven take a person from Google/Apple sign-in to an active session, the rest manage the session, the account and support recovery. OPS1–OPS2 (Circaso's support accounts) are served by the ops module on the separate ops gateway, through identity's `SupportAccounts` contract (decision 2026-11-08; see Staff contracts below). Paths are relative to `https://api.circaso.com/v1`; samples show only `data` from the `DefaultResponse` envelope (API conventions are on the Architecture tab).

| # | Route | Scope | Use case (domain) | Does |
| --- | --- | --- | --- | --- |
| I1 | `POST /auth/nonce` | none | `IssueNonce` | One-time nonce for the Google/Apple request, valid 5 min |
| I2 | `POST /auth/social` | none | `SignInWithProvider` | Verifies the ID token and decides the next step (see the decision table) |
| I3 | `POST /auth/phone/start` | onboarding | `StartPhoneVerification` | Sends a 6-digit SMS code through `SmsGateway` |
| I4 | `POST /auth/phone/verify` | onboarding | `VerifyPhoneCode` | Checks the code; claims the number on sign-up |
| I5 | `POST /auth/phone/carrier` | onboarding | `VerifyCarrierToken` | Same as I4, from a Firebase PNV token, no SMS |
| I6 | `POST /devices` | onboarding | `RegisterDevice` | Registers the phone's public key; activates the account on sign-up; issues the `app` session |
| I7 | `POST /auth/refresh` | none (device-signed) | `RefreshSession` | New token pair; old refresh token dies, except to ask for a lost answer again |
| I8 | `POST /auth/signout` | app | `SignOut` | Ends the session; the phone stays registered; the gateway closes that session's open socket (decision 2026-10-25) |
| I9 | `PUT /devices/current/push-token` | app | `UpdatePushToken` | Stores the FCM/APNs token |
| I9b | `PUT /devices/current/voip-token` | app | `UpdateVoipToken` | Stores the iPhone's PushKit token; incoming-call rings go to it as APNs VoIP pushes (2026-11-08). Cleared by sign-out, I10, a new registration, and APNs refusing it (`ClearVoipToken` via `PushRegistrations.forgetVoipToken`) |
| I10 | `DELETE /devices/current` | app | `RemoveDevice` | Forgets this phone; next sign-in anywhere re-verifies the number |
| I11 | `GET /account/security` | app | `GetSecurityOverview` | Phone, linked providers, this phone, verification status |
| I12 | `POST /account/providers` / `DELETE /account/providers/{provider}` | app | `LinkProvider` / `UnlinkProvider` | Link Google or Apple; unlink only if the other stays |
| I13 | `GET /account/security-log` | app | `ListSecurityEvents` | Paged, newest first |
| V1 | `GET /vault/status` | app | `GetVaultStatus` | The PIN Vault (2026-11-11): whether there is one, its `credentialId`, `version`, `updatedAt`; never the blob. Not an opening: no log, no email, no hold |
| V2 | `GET /vault` | app | `OpenVault` | Hands over the blob to decrypt. **An opening**: logs `VAULT_OPENED` (with the phone's model), writes `identity.PinVaultOpened` to the outbox in the same transaction (the wallet holds payments 24 h on it), and emails the owner (`PIN_VAULT_OPENED`, keyed by the event id; best effort). At most 5 per account per hour (`idn:vault-open:{userId}`, `request.rate_limited`). No push: the opener is the account's one active phone. `vault.not_found` when there is none |
| V3 | `PUT /vault` | app | `SaveVault` | Creates (version 1) or replaces (version + 1) the account's one vault under the account's lock, logs `VAULT_SAVED`; `expectedVersion` must match or `vault.version_conflict`. Shape checks in the mapper: `credentialId` base64url ≤ 1024 chars, `salt` base64 16–64 bytes, `ciphertext` base64 ≤ 8 KiB, `algorithm` ≤ 64 of `[A-Za-z0-9._+/-]` |
| V4 | `DELETE /vault` | app | `RemoveVault` | Deletes it and logs `VAULT_REMOVED`; succeeds (nothing logged) when there is none |
| KB1 | `GET /key-backup/root` | app | `GetKeyBackupRoot` | Group key backup (2026-11-12): the sealed root (`credentialId`, `salt`, `sealedRoot`, `algorithm`, `version`, `updatedAt`), or `exists: false` (200, never 404). Not sensitive: no log, no email, no hold, only the usual rate limit |
| KB2 | `PUT /key-backup/root` | app | `SaveKeyBackupRoot` | Creates (version 1, logs `KEY_BACKUP_ON`) or replaces (version + 1, logs `KEY_BACKUP_CHANGED`) the account's one root under the account's lock; `expectedVersion` must match or `key_backup.version_conflict`. Shape checks in the mapper: `credentialId` base64url ≤ 1024 chars, `salt` base64 16–64 bytes, `sealedRoot` base64 ≤ 1 KiB, `algorithm` ≤ 64 of `[A-Za-z0-9._+/-]`. Answers KB1's shape |
| KB3 | `DELETE /key-backup` | app | `RemoveKeyBackup` | Deletes the root, every group key and the saved names in one transaction and logs `KEY_BACKUP_OFF`; succeeds (nothing logged) when there is nothing. `data: null` |
| KB4 | `PUT /key-backup/group-keys/{chatId}/{metaVersion}` | app | `SaveGroupKey` | `{ ciphertext }` (base64 ≤ 512 bytes): one group meta key under the root key. Allowed when messaging's `GroupMembership.isMember` says yes, or the account already holds a key of that chat (it was a member then); asked before the transaction, else `key_backup.chat_not_found`. Then under the account's lock: a root must exist (`key_backup.not_found`, so a late upload can't outlive KB3), the same blob again writes nothing, a new (chat, metaVersion) is refused at 10,000 (`key_backup.too_many`). Not logged. `data: null` |
| KB5 | `GET /key-backup/group-keys` | app | `ListGroupKeys` | `?cursor=&limit=` (default 200, at most 500): `{ items: [{ chatId, metaVersion, ciphertext }], nextCursor? }` in primary-key order; the cursor is the last `(chatId, metaVersion)` as base64url, `request.malformed` when it isn't one |
| KB6 | `GET /key-backup/saved-names` | app | `GetSavedNames` | Saved names (2026-11-12): `{ exists, version, ciphertext, updatedAt }`; with none saved `exists: false`, `version: 0`, nulls (200, never 404). Logs nothing |
| KB7 | `PUT /key-backup/saved-names` | app | `SaveSavedNames` | `{ ciphertext, baseVersion }`: the whole blob (base64, 1 byte–512 KiB decoded, AES-256-GCM under the root key) → `{ version }` = `baseVersion + 1`. Under the account's lock: a root must exist (`identity.key_backup_off`), and `baseVersion` must be the stored version, 0 when none (`identity.saved_names_conflict`): a compare-and-set. Shape: `identity.saved_names_ciphertext_invalid`, `identity.saved_names_base_version_invalid`. Not logged |
| I14 | `DELETE /account` | app | `RequestAccountDeletion` | Schedules deletion once every `DeletionGuard` agrees (the wallet refuses while its US dollar stablecoins, added up over every chain, come to 0.01 or more, or it holds any amount of another asset; decision 2026-10-28). A guard's own error reaches the app as is: `wallet.funds_remaining`, or `wallet.custody_unavailable` when the wallet can't check (decision 2026-10-28; `identity.wallet_not_empty` was removed) |
| I15 | `POST /recovery/requests` | onboarding | `RequestSupportRecovery` | Opens a support case for a lost Google/Apple login |
| I16 | `POST /auth/phone/release` | onboarding | `RequestPhoneRelease` | Frees a number held by a lost, unverified account, after a 7-day notice |
| I17 | `GET /recovery/requests/{requestId}` | onboarding | `GetRecoveryRequest` | Status of the caller's own support case: received, verifying, notice sent (with relink time), relinked, rejected or cancelled |
| OPS1 | ops gateway, ADMIN (the ops module's route) | `SupportAccounts.create` → `CreateSupportAccount` | Creates a Circaso support account (display name, handle, the staff id for the log); see Support accounts below |
| OPS2 | ops gateway, ADMIN (the ops module's route) | `SupportAccounts.list` → `ListSupportAccounts` | Every support account, oldest first, with its name and handle from users; `cursor`, `limit` |
| AG1 | `GET /agent/identity/security` | agent | `GetSecuritySummary` | Asha's read of account and security (decision 2026-10-31), `AgentSecurityResponse` in `identity:api`: masked phone, account status, verification, `memberSince`, linked sign-ins (provider, masked email, when), the phone the account is on (platform, model, app version, registered, last seen) and the latest 10 security log lines (type, time, device model). No ids, keys, push tokens or log details |

Plus `GET /.well-known/jwks.json` (public keys for access tokens) and ops-only routes under `/ops/recoveries` for support agents (designed, not built).

### Support accounts (OPS1–OPS2)

Decision 2026-10-31. Circaso support is its own kind of account (`kind = SUPPORT`), never a person's own account.

- **Made only by ops.** OPS1 takes a display name (1–40 characters), a handle and the staff member's id (`createdBy`); the contract checks their shape (`request.malformed`). Identity first asks users, through `SupportProfiles.checkHandle`, whether the handle may be taken: reserved names (`circaso`, `support`, `help`, …) are allowed for a support account and for nobody else. It then writes the account (`ACTIVE`, no phone, no device, no Google/Apple login), a `SUPPORT_ACCOUNT_CREATED` line in its security log naming the staff member (`by <staff id>`), and `identity.SupportAccountCreated` in one transaction. Users makes the profile, marked `support`, and claims the handle from the event. The handle is checked, not held: if two creates race for one handle, the second account's profile has none, and OPS2 shows it.
- **Never on the app.** Every way into an `app` session refuses a support account with `identity.support_account_not_on_mobile` (403): I2 (with or without a device proof), I3, I4, I5, I6 and I7. `SessionOpener` itself throws the same error if a support account ever reaches it, so a path added later can't forget. A support account has no login to sign in with in the first place; these refusals are the second line.
- **No wallet.** Wallet asks `AccountDirectory.kind` and refuses (wallet → Support accounts).
- **The kind never changes.** It is written when the account is created and never updated, so a person's account can't be turned into support (or the reverse) by any route.
- **How ops reaches them.** Resolved 2026-11-08: staff sign in to the ops gateway with Cloudflare Access; the ops module serves OPS1–OPS2 to the ADMIN role, audits each call and calls `SupportAccounts`. The app gateway no longer mounts any `/ops/support-accounts` route.
- **Later phases.** A server-side support service will hold the support account's Signal keys (`org.signal:libsignal-client`) and answer its chats; the support dashboard (Next.js) calls it and these routes with an `ops` token. Neither is built; reach to and from a support account is decided with them.

### Staff contracts (`AccountAdmin`, `SupportAccounts`)

Decision 2026-11-08. Staff reach identity only through these two `identity:api` interfaces, bound in identity's Koin module for the ops module on the ops gateway; nothing of them is mounted on the app gateway. Phones go out as `PhoneNumber.masked()` and emails as the agent route masks them (`am•••@gmail.com`).

| Call | Use case | Notes |
| --- | --- | --- |
| `account`, `accounts(ids)` | `GetAccountRecords` | Any status and kind, with the Google/Apple sign-ins; two reads for any number of ids (at most 500) |
| `findByPhone` | `FindAccountByPhone` | The unique index on the number; any status (unlike contact sync) |
| `signInEmail` | `GetAccountRecords` | The sign-in's email, whole: only for the server to send a security notice to (ops' reset emails, 2027-01-01). Never shown to staff, never logged |
| `findByEmail` | `FindAccountsByEmail` | `lower(email)` on `provider_links` (`provider_links_email_idx`) |
| `newest(cursor, limit)` | `ListNewestAccounts` | Keyset on `(created_at, user_id) DESC` (`accounts_newest_idx`), opaque base64url cursor; `request.malformed` for a bad one |
| `devices` | `ListAccountDevices` | Newest first, the active one marked |
| `sessions` | `ListAccountSessions` | Not expired, revoked ones included, newest first (`sessions_user_idx`) |
| `suspend` | `SuspendAccount` | Under the account's lock in one transaction: `ACTIVE` → `SUSPENDED`, `session_version` + 1, every session revoked, a `SUSPENDED` log line, `AccountStatusChanged`; after the commit the event is published and every revoked session is put on the deny-list. Errors `identity.account_not_found`, `identity.account_not_active` |
| `unsuspend` | `UnsuspendAccount` | `SUSPENDED` → `ACTIVE`, an `UNSUSPENDED` log line, `AccountStatusChanged`; the revoked sessions stay revoked, so the person signs in again. Errors `identity.account_not_found`, `identity.account_not_suspended` |
| `signUps(from, to)` | `CountSignUps` | Person accounts not `PENDING_PHONE` or `DELETED`, by UTC day of `created_at`, every day of the range (zeros too); at most 366 days, else `request.malformed` (thrown as a `DomainException`, since the contract returns the stats) |
| `activeUsers(now)` | `CountActiveUsers` | Distinct accounts with an `ACTIVE` device whose `last_seen_at` is within 1, 7 and 30 days (`devices_seen_idx`). I7 moves the phone's `last_seen_at` (at most once an hour), so the count reflects use, not registration |
| `SupportAccounts.create`, `list` | `CreateSupportAccount`, `ListSupportAccounts` | OPS1–OPS2 |

While an account is suspended every way back in is refused: I2 answers `identity.account_suspended`, I6 the same (an `onboarding` token from before the suspension can't register a phone and reactivate it, and stays refused with `identity.session_revoked` once the account is given back), I7 answers `identity.session_revoked`, and the deny-list stops the access tokens already handed out. The other modules act on `AccountStatusChanged`: the gateway closes the sockets, users hides the profile, the wallet's sender rule answers `wallet.account_restricted`.

### I1 Nonce and I2 social sign-in

```json
// POST /auth/nonce → data
{ "nonce": "b8f3…", "expiresInSeconds": 300 }

// POST /auth/social ← request
{
  "provider": "google",                  // google | apple
  "idToken": "eyJ…",
  "nonce": "b8f3…",
  "appleName": { "given": "Amina", "family": "Otieno" },   // Apple, first sign-in only
  "device": { "deviceId": "0193…", "platform": "android", "model": "Samsung A54", "osVersion": "14", "appVersion": "1.0.0" },
  "deviceProof": { "timestamp": "2026-10-21T18:06:00Z", "signature": "MEUC…" }   // only if this phone already holds a device key
}

// → data
{
  "next": "VERIFY_PHONE",   // VERIFY_PHONE | REVERIFY_PHONE | REGISTER_DEVICE | DONE
  "maskedPhone": "+254 7•• ••• 678",   // when the account already has a number
  "session": { "accessToken": "eyJ…", "refreshToken": null, "expiresInSeconds": 900, "scope": "onboarding" },
  "agentSession": null   // set only with an app session (next = DONE)
}
```

`deviceProof.signature` signs `nonce + timestamp` with the device's private key; a valid proof from the registered active phone returns `next: DONE` with an `app` session and a refresh token.

### I3–I5 Phone verification

```json
// POST /auth/phone/start ← { "phone": "+254712345678" }
// → data
{ "verificationId": "0193…", "codeLength": 6, "expiresInSeconds": 300, "resendAfterSeconds": 30 }

// POST /auth/phone/verify ← { "verificationId": "0193…", "code": "482913" }
// POST /auth/phone/carrier ← { "carrierToken": "eyJ…" }
// → data (both)
{ "phoneVerified": true, "maskedPhone": "+254 7•• ••• 678", "next": "REGISTER_DEVICE" }
```

The SMS text ends with the app's SMS Retriever hash so Android reads it automatically: `Your Circaso code is 482913. Don't share it. FA+9qCX9VSu`. Identity generates, hashes and stores the code; `SmsGateway` only delivers it.

### I6 Register device

```json
// POST /devices ← request
{
  "deviceId": "0193…",
  "publicKey": "MFkwEwYH…",       // base64 SPKI, generated in Android Keystore / Secure Enclave
  "keyAlgorithm": "ES256",
  "pushToken": "fcm:…",
  "attestation": "…"               // Play Integrity or App Attest token
}

// → data
{
  "user": { "userId": "0193…", "status": "ACTIVE" },
  "session": { "accessToken": "eyJ…", "refreshToken": "rt_…", "expiresInSeconds": 900, "scope": "app" },
  "agentSession": { "accessToken": "eyJ…", "expiresInSeconds": 900, "scope": "agent" },   // read-only token for the assistant
  "replacedDevice": { "model": "Tecno Spark 10", "lastSeenAt": "2026-10-20T09:12:00Z" }   // null when none
}
```

**Attestation by environment.** The backend can't trust an app that says it is a debug build, so the rule is set by the environment the app talks to:

| Environment | Builds that reach it | Attestation (`identity.attestation`) |
| --- | --- | --- |
| Development, staging | Debug builds (separate `.debug` application id), internal testers | `LOG`: checked and recorded if present, never required |
| Production | Release builds installed from Google Play or the App Store | `ENFORCE`: Play Integrity must report a Play-recognised app on a device that meets device integrity; App Attest must verify. A failure returns `identity.device_attestation_failed` and no session |

Debug builds are compiled with the staging API address, so they can't reach production at all. A rooted or tampered phone fails the device-integrity check, so release builds don't run on them.

### I7 Refresh

```json
// POST /auth/refresh ← request
{ "refreshToken": "rt_…", "deviceId": "0193…", "timestamp": "2026-10-21T18:21:00Z", "signature": "MEUC…" }
// → data: a new session and agentSession (same shape as I6); both tokens rotate together
```

**A lost answer** (decision 2027-01-01). On a weak network the server may rotate the token and the phone never hear of it; it can then only ask again with the token it still holds. That one old token is no reuse when **all** of these hold: it is the token the live one replaced; the live one was never used; the rotation is at most **1 hour** old (`IdentityConfig.refreshRetryWindow`); and every check of a normal refresh passes (a fresh signature by the session's own phone, session, phone and account active). The answer is **the same refresh token the phone missed**, with a new pair of access tokens. Nothing is written, so asking again and again works but never restarts the hour, and two refreshes that race both get the same token. Any other old token is a reuse: the session is revoked and its socket closed.

- **No state for it.** A session's first refresh secret is random; each later one is `HMAC-SHA256(key, presented token)`, the key derived from `identity.signing-key` (`TokenIssuer.nextRefreshSecret`). So the server can work out what followed the presented token and compare its hash with `current_token_hash`; no new column, and still only a hash is stored.
- **What it can't tell apart: the token and the phone's key.** Someone who holds both looks exactly like the phone, and reuse detection doesn't stop them: they stay unseen for as long as the phone refreshes on time. The phone rotates to T2 at minute 0, the thief gets T3 with T2 at minute 5, and the phone, asking with T2 at minute 12, gets T3 too; both go on with T3. It shows only if the phone comes back more than an hour after the thief's rotation, or two rotations behind. Accepted because the key can't leave the phone's hardware (Android Keystore, Secure Enclave). That is the app's design, not a proof: the server doesn't check it today, since Play Integrity and App Attest aren't built. Without the key an old token gets `identity.device_proof_invalid` and changes nothing.
- **What it can't tell apart: a captured request.** Whoever captures a complete signed refresh request can send it again, without the key, until its signature is 5 minutes from its timestamp. If the live token is still unused, the answer is the live refresh token and a 15-minute app and agent token, and nothing is revoked (before this rule it ended the session). Accepted because whoever can read a signed refresh inside TLS can read the access tokens too, and could always have sent the request first; the refresh token is useless without the phone's key. Access gained this way ends at most about 20 minutes after the request's timestamp: 5 for the signature and 15 for the access token.
- **Why 1 hour.** It saves the person who closed the app before the answer came, and adds nothing for a captured request, which is dead after 5 minutes. Not longer, because a retry doesn't move `rotated_at`, which the phone release (I16) reads to see that a holder still uses the account. A phone that comes back later than that is still signed out, as before.
- **Logged**, to see how often each happens: one line when a lost answer is served (INFO) and one when a reuse ends a session (WARN), each with the seconds since the rotation and nothing about whose it is.
- **Rolling deploy, rollback, key change.** A token rotated by an instance without this rule, or presented to one, or rotated under another `identity.signing-key`, isn't recognised: a reuse, as before the rule.
- **The gateway's `Idempotency-Key` doesn't cover this.** It replays the first answer only for the same key from the same IP address (the route has no user), and the app makes a new key, timestamp and signature for each attempt.

### I11 Security overview

```json
{
  "maskedPhone": "+254 7•• ••• 678",
  "providers": [ { "provider": "google", "maskedEmail": "am•••@gmail.com", "linkedAt": "2026-10-21T18:06:00Z" } ],
  "device": { "model": "Samsung A54", "activeSince": "2026-10-21T18:07:00Z" },
  "verification": "NONE"   // NONE | PENDING | VERIFIED — recovery is only possible when VERIFIED
}
```

### I15 Support recovery and I16 phone release

```json
// POST /recovery/requests ← { "phone": "+254712345678", "contactEmail": "amina@example.com", "note": "Lost my Google account" }
// → data { "requestId": "0193…", "status": "RECEIVED" }

// POST /auth/phone/release ← { "verificationId": "0193…", "confirmAbandon": true }   // after I3/I4 proves the SIM
// → data { "releaseAt": "2026-10-28T18:30:00Z" }
```

Recovery requests only proceed for accounts with `verification = VERIFIED`; the agent checks ID and a live selfie, then the relink happens 48 h after the old phone and email are notified. The user id doesn't change, so the Circle user and its wallets carry over.

The case keeps the requester's new login (`new_provider`, `new_subject`), not their account id. It is written under the lock of the requester's account, so a clean-up of unfinished sign-ups either deletes the account first (I15 then answers `auth.token_invalid`) or sees the case and spares it. Nothing closes a case yet, so for now a spared account stays.

**Phone release, as built.** I16 checks that the caller proved the SIM, that another account holds the number and that it isn't verified, at most once per number per 7 days. It sends one email to the holder's sign-in address (`RECOVERY_STARTED`) and writes `PHONE_RELEASE_REQUESTED` in their security log; no push or SMS goes out, and none when the number moves. The number moves when the requester next verifies it (I4 or I5), after the 7 days and before the release expires 14 days after the request.

At that moment `PhoneOwnership` asks again whether the account is still abandoned (decision 2026-12-31), and otherwise closes nothing and answers `identity.phone_taken`:

- **Before the transaction:** every `DeletionGuard`, as for I14. The wallet refuses while the holder's wallets, or a group wallet they sign for, hold money, and when Circle can't answer. The release is then read again and must be the same one, because asking Circle can take seconds in which the owner may sign in. After a refusal by the wallet the release stays, so the requester can verify again later within its 14 days.
- **Under the holder's lock:** the account still holds the number; it is a person's; it is `ACTIVE`, `PENDING_PHONE` or `DELETED` (never `SUSPENDED`, `BLOCKED` or `RECOVERY_PENDING`); it isn't `VERIFIED` and ramp reported no change of its verification since the notice began; staff didn't give it back from a suspension since then (`UNSUSPENDED` in `security_log`); and none of its sessions, ended or not, was opened or refreshed since then (`sessions.rotated_at`; the notice began 7 days before `releaseAt`).

**A request that fails doesn't use up the 7 days** (2026-12-31). I16 takes the number's one request per 7 days, writes the log line, emails the holder, then saves the release in Redis. The email goes first so that no release stands its holder wasn't told about; when it can't be sent, I16 answers `integrations.unavailable` and opens none (a holder whose login has no email address can't be told, and doesn't stop it). If it ends without a release (refused under the lock, PostgreSQL, Redis or the email failing, cancelled), it gives its own request back, so the person can ask again at once. A save that failed may still have reached Redis: the release is looked for and removed first, since the requester is told it failed. When Redis can't answer that either, the request stays used and a warning is logged. The log line and the email of a failed attempt can stay.

**The holder keeps the account by using it.** A refresh or a completed sign-in is a session row, checked as above. (A lost answer served again, I7, moves nothing on the row: the rotation it repeats, at most an hour earlier, is what counts.) A sign-in with the holder's Google or Apple login also deletes the release from Redis as it starts, because on a new phone it stops at "verify your number" and opens no session; it does so for every status but `DELETED`, even when the sign-in is then refused. There is no route to cancel a release (open question in decisions.md).

I16 doesn't refuse an account that is in use or holds money: that would tell whoever holds the SIM so. An account its owner had already deleted gives up the number and keeps its `delete_after`.

**Release step (once, with the change of 2026-12-31).** On the older code a sign-in on a new phone left the release in place and no trace of itself, so the checks above can't see it. Once no instance of the older code runs:

1. Count the waiting releases in production. The keys hold phone HMACs, so print only the count: `redis-cli --scan --pattern 'idn:phone-release:*' | wc -l`.
2. If there are any, and only with Pasaka's yes, delete them, and only after that the `idn:phone-release-rate:*` keys, so the requesters can ask again at once. Keep this order: with the rate keys gone first, somebody could ask again in between, lose the new release to the second delete, and be locked out for 7 days. Their 7 days start over, with a new notice to the holder.

## Sign-in decision table

After verifying the Google/Apple token, `SignInWithProvider` looks up the provider claim, then the account and the device, and returns exactly one of these outcomes.

| Provider login known? | Account status | This phone | Returned `next` | Session | What the app does |
| --- | --- | --- | --- | --- | --- |
| No | — (new account created as `PENDING_PHONE`) | — | `VERIFY_PHONE` | onboarding | Phone number screen |
| Yes | `PENDING_PHONE` | any | `VERIFY_PHONE` | onboarding | "Finish setting up", phone screen |
| Yes | `ACTIVE` | Registered and active, valid `deviceProof` | `DONE` | app + refresh | Home |
| Yes | `ACTIVE` | New, or proof missing or invalid | `REVERIFY_PHONE` | onboarding | "New phone" screen, then verify the account's number |
| Yes | `ACTIVE`, phone verified on this device | Not yet registered | `REGISTER_DEVICE` | onboarding | Biometrics and device key step |
| Yes | `RECOVERY_PENDING` | any | error `identity.recovery_pending` (409) | none | "Your account is being recovered" with the time left |
| Yes | `SUSPENDED` | any | error `identity.account_suspended` (403) | none | Suspended screen |
| Yes | `BLOCKED` | any | error `identity.account_blocked` (403) | none | Blocked screen |
| Yes | `DELETED` (in grace period) | any | error `identity.account_deleted` (404), with the account's id as `details.userId` | none | "This account was deleted" |
| Yes | any, `kind = SUPPORT` | any | error `identity.support_account_not_on_mobile` (403) | none | Not reachable from the app: a support account has no login (decision 2026-10-31) |

**Rules the use case enforces**

- **The login's email** (2026-12-31). `provider_links.email_verified` (V12) is what the provider last said of the email stored in that row; both are written when a login is linked. On a later sign-in with it:
  - **The stored email again** (whatever its case) refreshes the flag as soon as the token is checked.
  - **A different email the provider verified**, or the first one for a login stored without any, is stored and marked verified **only once that sign-in has given an app session**: at once when I2 answers `DONE`, else at the end of I6, after the phone and device checks. Until then it waits in Redis (`idn:sign-in-email:{sessionId}`), under the session id of the `onboarding` token I2 gave and for that token's 15 minutes, so only the I6 of that very sign-in can use it. A token alone therefore never moves where the owner's alerts go, and I6's new-phone alert is sent to the old address before the email is replaced.
  - **A different unverified email**, or none (Apple can leave it out), changes nothing.
  - The login is always found by `(provider, subject)`, never by email, and `linked_at` doesn't move; two accounts may hold the same email. Every one of these writes is a transaction of its own, outside the sign-in's, and any failure (a refused statement, a pool with no free connection, Redis) is logged by its class and ignored: it never refuses a sign-in.
  - I12 linking a login the account already has stores its verified email at once: it needs an `app` session. It asks for no PIN or other step-up, as for any login it links.
  - Security alerts and staff's search use the stored email, so they follow the change; only `SignInEmails` reads the flag.
- **People from before V12** are unverified until their next sign-in; a token refresh (I7) is not one. The app asks for it: E3's flow shows one sign-in ("Confirm your email to continue") when someone without a verified email starts a cash-out. Nothing for it is built in identity.
- **Old and new servers side by side** (V12's deploy, or a rollback after it): a server from before V12 that replaces a login through I12 writes the new email and leaves the flag as it was, so an unverified email could keep the previous one's `true`. It takes a row a new server already marked verified and, before the old server is gone, the same person linking another login of the same provider through the old one. The deploy runs one app container and stops the old before it starts the new, so there is normally no such window; with a rolling deploy it is the seconds both run, and after a rollback as long as the old version serves. The next sign-in with that login that brings its email sets the flag right.
- A new provider login creates the account immediately as `PENDING_PHONE` and claims the provider subject through the unique index on `provider_links (provider, subject)` in the same transaction, so two taps on the button can't create two accounts.
- `REVERIFY_PHONE` only accepts the account's own number; a different number returns `identity.phone_mismatch` and points to support recovery.
- On sign-up, `VerifyPhoneCode` claims the number through the unique index on `accounts.phone`. A number already claimed by another account returns `identity.phone_taken`.
- The account turns `ACTIVE` and `AccountActivated` is written to the outbox when the first device is registered (I6), so every active account has a device and a session.
- Registering a new phone on an active account marks the old device `REPLACED`, ends its sessions (the gateway deny-list picks this up within one access-token lifetime), and writes `DeviceReplaced`.
- Pending accounts that never finish are deleted after 30 days by a scheduled sweep (`identity.sweep-pending-accounts`, hourly), with their logins and security log, which frees the number and the login. Such an account was never activated, so nothing is published. One whose Google or Apple login an open support case (I15: `RECEIVED`, `VERIFYING` or `NOTICE_SENT`) is waiting to move is spared until the case is closed (decision 2026-12-31); staff's clean-up spares it too and leaves it out of the count.
- A deleted account stays recoverable for 30 days (`identity.deletion-grace-days`; decision 2026-10-27). At its `delete_after`, `identity.complete-deletions` (every 15 minutes) deletes the account and every identity row of it (logins, devices, sessions, security log, support cases) and writes `AccountDeleted` to the outbox in the same transaction, one account per transaction; every module then deletes that user's data. A second run, or a second node, finds nothing to do.

## Data

Seven PostgreSQL tables in schema `identity` (role `identity`, Flyway location `db/identity`) and five Redis key families.

```sql
-- db/identity/V1__identity.sql (this is its shape; the script is the source of truth)

CREATE TABLE identity.accounts (
    user_id          uuid        PRIMARY KEY,
    phone            text,                              -- E.164, set once verified
    status           text        NOT NULL,              -- PENDING_PHONE | ACTIVE | RECOVERY_PENDING | SUSPENDED | BLOCKED | DELETED
    active_device_id uuid,
    verification     text        NOT NULL DEFAULT 'NONE', -- NONE | PENDING | VERIFIED (KYC)
    -- V10 (2026-11-24): verified_at timestamptz (set while VERIFIED), verification_changed_at timestamptz (orders ramp's reports)
    -- V11 (2026-11-24): accounts_verified_idx (created_at DESC, user_id DESC) WHERE verification = 'VERIFIED', for the
    --   admin's "Verified" filter (AccountAdmin.newest(verifiedOnly); AdminAccount carries verifiedAt)
    session_version  int         NOT NULL DEFAULT 1,    -- in every token; + 1 ends the onboarding tokens handed out so far
    delete_after     timestamptz,                       -- DELETED: when the grace period ends and deletion completes
    created_at       timestamptz NOT NULL,
    updated_at       timestamptz NOT NULL,
    version          bigint      NOT NULL DEFAULT 0,    -- optimistic lock
    kind             text        NOT NULL DEFAULT 'PERSON' -- PERSON | SUPPORT (V2__account_kind, 2026-10-31); set once
);
CREATE UNIQUE INDEX accounts_phone_key ON identity.accounts (phone);   -- one account per number
CREATE INDEX accounts_support_idx ON identity.accounts (user_id) WHERE kind = 'SUPPORT';
                                                        -- OPS2's list of support accounts (V2)
CREATE INDEX accounts_pending_idx ON identity.accounts (created_at) WHERE status = 'PENDING_PHONE';
                                                        -- the 30-day sweep of pending accounts
CREATE INDEX accounts_deleted_idx ON identity.accounts (delete_after) WHERE status = 'DELETED';
                                                        -- the job that completes deletion after the grace period
CREATE INDEX accounts_newest_idx ON identity.accounts (created_at DESC, user_id DESC);
                                                        -- staff: newest first and sign-ups per day (V3)

CREATE TABLE identity.provider_links (
    user_id   uuid        NOT NULL,
    provider  text        NOT NULL,                     -- GOOGLE | APPLE
    subject   text        NOT NULL,
    email     text,
    linked_at timestamptz NOT NULL,
    -- V12 (2026-12-31): email_verified boolean NOT NULL DEFAULT false, what the provider last said of the email above
    PRIMARY KEY (user_id, provider)
);
CREATE UNIQUE INDEX provider_links_login_key ON identity.provider_links (provider, subject);
                                                        -- one account per Google/Apple login
CREATE INDEX provider_links_email_idx ON identity.provider_links (lower(email));   -- staff: search by email (V3)

CREATE TABLE identity.devices (
    user_id       uuid        NOT NULL,
    device_id     uuid        NOT NULL,
    platform      text        NOT NULL,
    model         text        NOT NULL,
    app_version   text        NOT NULL,
    public_key    text        NOT NULL,
    key_algorithm text        NOT NULL,
    push_token    text,
    voip_token    text,                                 -- iPhone PushKit token (V3, 2026-11-08)
    status        text        NOT NULL,                 -- ACTIVE | REPLACED | REMOVED
    registered_at timestamptz NOT NULL,
    last_seen_at  timestamptz NOT NULL,                 -- I6, then I7 at most once an hour (2026-11-08)
    PRIMARY KEY (user_id, device_id)
);
CREATE INDEX devices_seen_idx ON identity.devices (last_seen_at) WHERE status = 'ACTIVE';
                                                        -- staff: people active in a day, a week, 30 days (V3)

CREATE TABLE identity.sessions (
    session_id         uuid        PRIMARY KEY,
    user_id            uuid        NOT NULL,
    device_id          uuid        NOT NULL,
    current_token_hash text        NOT NULL,            -- SHA-256 of the live refresh token (derived from the one before it, I7)
    scope              text        NOT NULL,
    status             text        NOT NULL,            -- ACTIVE | REVOKED
    created_at         timestamptz NOT NULL,
    rotated_at         timestamptz NOT NULL,
    expires_at         timestamptz NOT NULL             -- rotated_at + 30 days: unused for 30 days and the session is gone
);
CREATE INDEX sessions_expires_at_idx ON identity.sessions (expires_at);   -- for the purge
CREATE INDEX sessions_user_idx ON identity.sessions (user_id, created_at DESC);   -- staff: an account's sessions (V3)

CREATE TABLE identity.security_log (
    user_id      uuid NOT NULL,
    event_id     uuid NOT NULL,                         -- UUIDv7 made in the app; newest first by id
    type         text NOT NULL,                         -- SIGN_IN | NEW_PHONE | PHONE_VERIFIED | PROVIDER_LINKED | RECOVERY_REQUESTED | SUSPENDED | UNSUSPENDED | VAULT_SAVED | VAULT_OPENED | VAULT_REMOVED | KEY_BACKUP_ON | KEY_BACKUP_CHANGED | KEY_BACKUP_OFF | …
    device_model text,
    detail       text,
    PRIMARY KEY (user_id, event_id)                     -- I13 pages it by keyset, event_id DESC
);

CREATE TABLE identity.support_recoveries (
    request_id     uuid        PRIMARY KEY,             -- agents open a case by request id
    user_id        uuid        NOT NULL,
    status         text        NOT NULL,                -- RECEIVED | VERIFYING | NOTICE_SENT | RELINKED | REJECTED | CANCELLED
    contact_email  text        NOT NULL,
    note           text,
    id_check       text,
    selfie_match   text,
    agent_id       text,
    notice_sent_at timestamptz,
    relink_after   timestamptz,
    new_provider   text,
    new_subject    text
);
CREATE INDEX support_recoveries_user_idx ON identity.support_recoveries (user_id, request_id DESC);
CREATE INDEX support_recoveries_relink_idx ON identity.support_recoveries (relink_after) WHERE status = 'NOTICE_SENT';
                                                        -- the job that relinks 48 h after the notice
CREATE INDEX support_recoveries_status_idx ON identity.support_recoveries (status, request_id);
                                                        -- /ops/recoveries: the cases in a status, oldest first

CREATE TABLE identity.pin_vaults (                      -- V5 (2026-11-11): the PIN Vault, one per account
    user_id       uuid        PRIMARY KEY,
    credential_id text        NOT NULL,                 -- base64url WebAuthn credential id of the passkey
    salt          text        NOT NULL,                 -- base64, 16–64 bytes
    ciphertext    text        NOT NULL,                 -- base64, ≤ 8 KiB decoded; opaque to the server
    algorithm     text        NOT NULL,                 -- prf-hkdf-sha256+aes-256-gcm/v1
    version       int         NOT NULL,                 -- 1, then +1 on each replace
    created_at    timestamptz NOT NULL,
    updated_at    timestamptz NOT NULL
);

CREATE TABLE identity.key_backup_roots (               -- V6 (2026-11-12): group key backup's sealed root, one per account
    user_id       uuid        PRIMARY KEY,
    credential_id text        NOT NULL,                 -- base64url WebAuthn credential id of the passkey
    salt          text        NOT NULL,                 -- base64, 16–64 bytes
    sealed_root   text        NOT NULL,                 -- base64, ≤ 1 KiB decoded; opaque to the server
    algorithm     text        NOT NULL,
    version       int         NOT NULL,                 -- 1, then +1 on each replace
    created_at    timestamptz NOT NULL,
    updated_at    timestamptz NOT NULL
);

CREATE TABLE identity.group_key_backups (              -- V6: each group meta key under the backup root key
    user_id      uuid        NOT NULL,
    chat_id      uuid        NOT NULL,                  -- messaging's chat id (no foreign key: another schema)
    meta_version int         NOT NULL CHECK (meta_version >= 0),
    ciphertext   text        NOT NULL,                  -- base64, ≤ 512 bytes decoded; opaque to the server
    updated_at   timestamptz NOT NULL,
    PRIMARY KEY (user_id, chat_id, meta_version)        -- KB5's keyset order and KB4's per-account count
);

CREATE TABLE identity.saved_names (                    -- V8 (2026-11-12): a person's names for their contacts, one sealed blob
    user_id    uuid        PRIMARY KEY,
    ciphertext text        NOT NULL,                    -- base64, ≤ 512 KiB decoded; opaque to the server
    version    bigint      NOT NULL CHECK (version >= 1), -- 1, then + 1 on each save (KB7's compare-and-set)
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

-- identity.outbox: the shared outbox, created with the DDL in architecture.md → Durable events
-- (DatabaseModuleSpec(outbox = true); infrastructure writes and relays it)
```

| Table | Expiry | How the race is settled |
| --- | --- | --- |
| `accounts` | — (a `DELETED` account is removed by `identity.complete-deletions` at `delete_after`, 30 days after the request; a `PENDING_PHONE` one by the 30-day sweep, unless its recovery case is open) | The number is claimed by `AccountRepository.claimPhone` (setting `phone`) inside the verifying transaction (one `Transactor.attempt`); the unique index refuses a second account's write, `claimPhone` answers false, the transaction is rolled back and the answer is `identity.phone_taken`. A take-over after an I16 release checks again, under the holder's lock, that the account is still abandoned (see I16), then closes it in the same transaction, like a deletion (I14): `DELETED`, `delete_after` set, its sessions ended and `AccountStatusChanged` written; a lost claim rolls that back too. A repeated I14 changes nothing. Every write checks the `version` it read, and every operation that changes an account, its devices, sessions or logins locks the account row first (`SELECT … FOR UPDATE`), so two requests for one person run one after the other |
| `provider_links` | — | A new login claims the link with `insertIgnore` and inserts the account in the same transaction only when it won; `insertedCount = 0` means another tap won, so nothing is written and the winner's account is read |
| `devices` | — | Under the account's lock |
| `sessions` | `expires_at`, purged by `identity.purge-expired` | Sign-out is `UPDATE … WHERE status = 'ACTIVE' RETURNING`, so one caller ends a session; a refresh checks and rotates under the account's lock, so two refreshes with one token rotate it once and both get the same new token; an older token, or one that comes back more than an hour later, is a reuse (I7) |
| `security_log` | — | — |
| `support_recoveries` | — | — |
| `pin_vaults` | — (deleted with the account's other rows when its deletion completes, or by V4) | Under the account's lock: V3 reads the version and writes the next one in the same transaction |
| `key_backup_roots` | — (deleted with the account's other rows when its deletion completes, or by KB3) | Under the account's lock: KB2 reads the version and writes the next one in the same transaction |
| `group_key_backups` | — (as `key_backup_roots`) | Under the account's lock: KB4 checks the root, the existing row and the count, then upserts; KB3 deletes both tables in one transaction |
| `saved_names` | — (as `key_backup_roots`; KB3 deletes it with them) | Under the account's lock: KB7 checks the root and compares `baseVersion` with the stored version, then upserts at the next |
| `outbox` | Daily partitions, dropped after 7 days | — |

Refresh tokens have the form `rt_<sessionId>.<secret>`, so a refresh reads one row by `session_id` and compares hashes; no table is keyed by the token itself. Every read of `sessions` filters `expires_at > now()`.

**Redis (`idn:` prefix)**

| Key | Value | Expiry | Purpose |
| --- | --- | --- | --- |
| `idn:nonce:{nonce}` | `1` | 5 min | Single-use sign-in nonce; deleted on use |
| `idn:otp:{verificationId}` | hash: phone HMAC, code hash, attempts, userId | 5 min | Pending SMS code |
| `idn:otp-rate:phone:{phoneHmac}` / `idn:otp-rate:device:{deviceId}` | counter | 10 min / 24 h | 3 codes per number per 10 min, 10 per device per day |
| `idn:sign-in-email:{sessionId}` | hash: provider, subject, email | 15 min (the `onboarding` token's life) | A new verified email, waiting for the I6 of the sign-in that brought it; taken once |
| `idn:revoked:{sessionId}` | `1` | 15 min | Gateway deny-list for access tokens of a revoked session |
| `idn:phone-release:{phoneHmac}` | holder, requester, `releaseAt` | 14 days | Phone release: the 7-day notice, then 7 days to verify the number again; deleted when the holder signs in (I2) |
| `idn:phone-release-rate:{phoneHmac}` | a random value of the request that took it | 7 days | One release request per number per 7 days; the request deletes it again, and only its own, when it ends without a saved release |
| `idn:vault-open:{userId}` | counter | 1 h from the first opening | V2: at most 5 PIN Vault openings per account per hour |

## Events published

All on stream `events:identity`, in the envelope described on the Architecture tab. Identity consumes one other module's event (2026-11-24): `ramp.UserVerificationChanged`, below.

| Event | When | `data` | Consumers and what they do |
| --- | --- | --- | --- |
| `identity.AccountActivated` v1 | First device registered at sign-up (I6) | `userId`, `phoneHmac`, `hints: { displayName?, avatarUrl? }` | users: create the profile (prefilled from hints), turn waiting contacts for this number into contacts, send `contact.joined`; wallet later |
| `identity.PhoneChanged` v1 | Number changed through support recovery | `userId`, `oldPhoneHmac`, `newPhoneHmac` | users: re-check waiting contacts for the new number |
| `identity.DeviceReplaced` v1 | A new phone registered on an active account | `userId`, `oldDeviceId`, `newDeviceId` | gateway: close the old phone's socket, send `system.session.revoked` |
| `identity.SignedOut` v1 | A session signed out (I8), or an old refresh token of it was used (I7, a lost answer excepted), only when it goes from active to revoked | `userId`, `sessionId` | gateway: send `system.session.revoked` to that session's socket and close it (no push) |
| `identity.SessionReplaced` v1 | The same phone signed in again (I2 `DONE`, or I6 on the phone it already was): one for the session that ended | `userId`, `sessionId` | gateway: close that session's sockets on every node (1008 `session replaced`), with no frame first: the app would sign the person out |
| `identity.DeviceRemoved` v1 | The phone asked to be forgotten (I10) while its session was active | `userId`, `sessionId` | gateway: close that session's sockets on every node (1008 `phone removed`), with no frame first: it could interrupt the app while it removes its key and the person's data |
| `identity.AccountStatusChanged` v1 | Suspended, reinstated, blocked | `userId`, `status` | users: hide or restore the profile, clear cached reach decisions; gateway: close sockets when not active |
| `identity.AccountRelinked` v1 | Support recovery completed after the 48-hour notice | `userId`, `provider` | gateway: close old sockets; the user id is unchanged, so the Circle user and wallets carry over |
| `identity.IdentityVerificationChanged` v1 | The account's live identity verification changed its answer (2026-11-24) | `userId`, `verified`, `verifiedAt?` | users: show or drop the verified badge (`profiles.verified_at`), move the profile's version, send `profile.updated` |
| `identity.SupportAccountCreated` v1 | Ops created a support account (OPS1; decision 2026-10-31) | `userId`, `displayName`, `handle` (no `phoneHmac`: it has no phone) | users: make the profile marked `support` and claim the handle |
| `identity.PinVaultOpened` v1 | V2 handed over the PIN Vault's blob (2026-11-11) | `userId` | wallet: `payment_holds` row, reason `VAULT_OPENED`, until `occurredAt` + 24 h |
| `identity.AccountDeleted` v1 | Deletion completed, 30 days after I14 (written in the transaction that deletes the rows) | `userId` | users: delete profile, contacts, blocks; release the handle into its 30-day hold; every later module removes or anonymises its data |

No raw phone number goes on a stream: `AccountActivated` and `PhoneChanged` carry the number's HMAC only, so neither Redis nor its backups hold phone numbers.

```json
{
  "eventId": "0193f2c1-7a4e-7c21-9b1e-5f3d2a8c4e61",
  "type": "identity.AccountActivated",
  "version": 1,
  "occurredAt": "2026-10-21T18:07:12Z",
  "producer": "identity",
  "traceparent": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
  "data": {
    "userId": "0193f2bf-11aa-7e02-8c3d-2b9a4f7e1c50",
    "phoneHmac": "k3Jx9Q…",
    "hints": { "displayName": "Amina Otieno", "avatarUrl": "https://lh3.googleusercontent.com/…" }
  }
}
```

## Error codes

Identity's own codes; the shared `request.*`, `auth.*` and `internal.error` codes are on the Architecture tab.

| Code | Kind → status | When |
| --- | --- | --- |
| `identity.nonce_invalid` | INVALID → 400 | Nonce missing, used or expired |
| `identity.provider_token_invalid` | UNAUTHORIZED → 401 | Google/Apple token fails verification |
| `identity.account_suspended` | FORBIDDEN → 403 | Account suspended |
| `identity.account_blocked` | FORBIDDEN → 403 | Account blocked |
| `identity.account_deleted` | NOT_FOUND → 404 | Account deleted (grace period). At I2 `details.userId` is the account's id: the login was just verified and is linked to it. Not at I6. The app erases its data only if it remembers sending an I14 that was never answered, for that same id; an account taken over (I16) is `DELETED` too, and its owner asked for nothing |
| `identity.recovery_pending` | CONFLICT → 409 | A support recovery is running |
| `identity.phone_invalid` | INVALID → 400 | Not a valid E.164 number |
| `identity.phone_taken` | CONFLICT → 409 | Number belongs to another account, or its release (I16) isn't due or was refused because the account is no longer abandoned |
| `identity.phone_mismatch` | CONFLICT → 409 | New phone verifying a number that isn't the account's |
| `identity.code_invalid` | INVALID → 400 | Wrong SMS code; message says attempts left |
| `identity.code_expired` | INVALID → 400 | Code older than 5 min |
| `identity.code_locked` | RATE_LIMITED → 429 | 5 wrong codes; wait 10 min |
| `identity.sms_unavailable` | UPSTREAM → 502 | SMS provider down; app offers retry |
| `identity.carrier_unsupported` | INVALID → 400 | Carrier token refused; app falls back to SMS |
| `identity.device_attestation_failed` | FORBIDDEN → 403 | Play Integrity / App Attest rejected (production) |
| `identity.device_proof_invalid` | UNAUTHORIZED → 401 | Bad device signature on refresh |
| `identity.session_revoked` | UNAUTHORIZED → 401 | Session ended (replaced, signed out, suspended); on the `onboarding` routes, the account's sign-ins were ended since the token was issued |
| `identity.provider_last` | CONFLICT → 409 | Unlinking the only sign-in provider |
| `identity.provider_in_use` | CONFLICT → 409 | That Google/Apple login belongs to another account |
| `identity.recovery_not_eligible` | FORBIDDEN → 403 | Support recovery for an unverified account |
| `identity.release_not_allowed` | FORBIDDEN → 403 | Phone release for a verified account (recovery applies instead) |
| `identity.support_account_not_on_mobile` | FORBIDDEN → 403 | A support account on any way into an `app` session: I2, I3, I4, I5, I6, I7 (decision 2026-10-31) |
| `identity.account_not_found` | NOT_FOUND → 404 | Staff (`AccountAdmin.suspend`/`unsuspend`): no such account (decision 2026-11-08) |
| `identity.account_not_active` | CONFLICT → 409 | Staff: only an `ACTIVE` account can be suspended |
| `identity.account_not_suspended` | CONFLICT → 409 | Staff: only a `SUSPENDED` account can be given back |
| `vault.not_found` | NOT_FOUND → 404 | V2: no PIN Vault (the vault's codes are `vault.*`, 2026-11-11) |
| `vault.version_conflict` | CONFLICT → 409 | V3: `expectedVersion` isn't the stored version (or there is none) |
| `vault.credential_id_invalid` | INVALID → 400 | V3: `credentialId` empty, not base64url or over 1024 characters |
| `vault.salt_invalid` | INVALID → 400 | V3: `salt` not base64, or not 16–64 bytes |
| `vault.ciphertext_invalid` | INVALID → 400 | V3: `ciphertext` empty, not base64, or over 8 KiB |
| `vault.algorithm_invalid` | INVALID → 400 | V3: `algorithm` empty, over 64 characters or outside `[A-Za-z0-9._+/-]` |
| `vault.expected_version_invalid` | INVALID → 400 | V3: `expectedVersion` below 1 |
| `key_backup.not_found` | NOT_FOUND → 404 | KB4: group key backup is off (no root) |
| `key_backup.chat_not_found` | NOT_FOUND → 404 | KB4: the caller isn't in the chat (messaging's `GroupMembership`) and holds no key of it |
| `key_backup.version_conflict` | CONFLICT → 409 | KB2: `expectedVersion` isn't the stored version (or there is none) |
| `key_backup.too_many` | CONFLICT → 409 | KB4: the account already holds 10,000 group keys |
| `key_backup.credential_id_invalid` | INVALID → 400 | KB2: `credentialId` empty, not base64url or over 1024 characters |
| `key_backup.salt_invalid` | INVALID → 400 | KB2: `salt` not base64, or not 16–64 bytes |
| `key_backup.sealed_root_invalid` | INVALID → 400 | KB2: `sealedRoot` empty, not base64, or over 1 KiB |
| `key_backup.algorithm_invalid` | INVALID → 400 | KB2: `algorithm` empty, over 64 characters or outside `[A-Za-z0-9._+/-]` |
| `key_backup.expected_version_invalid` | INVALID → 400 | KB2: `expectedVersion` below 1 |
| `key_backup.chat_id_invalid` | INVALID → 400 | KB4: the path's `chatId` isn't a canonical UUID |
| `key_backup.meta_version_invalid` | INVALID → 400 | KB4: the path's `metaVersion` isn't an int of 0 or more |
| `key_backup.ciphertext_invalid` | INVALID → 400 | KB4: `ciphertext` empty, not base64, or over 512 bytes |
| `identity.saved_names_conflict` | CONFLICT → 409 | KB7: `baseVersion` isn't the stored version (0 when none) |
| `identity.key_backup_off` | CONFLICT → 409 | KB7: key backup is off (no root) |
| `identity.saved_names_ciphertext_invalid` | INVALID → 400 | KB7: `ciphertext` empty, not base64, or over 512 KiB |
| `identity.saved_names_base_version_invalid` | INVALID → 400 | KB7: `baseVersion` below 0 |

## PIN Vault and wallet networks (decision 2026-11-18)

The mainnet wallet has its own PIN, so a person may keep one PIN Vault per wallet network. V9 adds `network` (default `TESTNET`) to `pin_vaults`, primary key `(user_id, network)`. V1 to V4 are inside `authenticateOnNetwork` (`X-Wallet-Network`, decided by the wallet's `WalletNetworkGate`; a missing header is the wallet's fallback) and read, save and delete the vault of `currentNetwork()`. `PinVaultOpened` carries `network`, and the wallet pauses payments on that network only. Deleting the account deletes both.


## The verified badge (2026-11-24)

Decision 2026-11-24. Identity keeps whether the person's identity is verified, as ramp reports it; users shows it.

- **Consumed:** `ramp.UserVerificationChanged` (group `identity`, stream `events:ramp`), published by ramp for every move of a user's verification in Didit's **live** environment, and again by `ramp.announce-verifications` for rows that moved in the last 14 days. Sandbox verifications are never reported.
- **`ApplyIdentityVerification`:** locks the account; ignores the report when its `changedAt` is no newer than `verification_changed_at` (V10), or the account is unknown; otherwise sets `verification` to `VERIFIED` (with `verified_at` = the approval's time) or `NONE` (with `verified_at` null), stamps `verification_changed_at`, writes `IDENTITY_VERIFIED` / `IDENTITY_UNVERIFIED` in the security log when the answer flips, and publishes `identity.IdentityVerificationChanged` when the answer or its date changed.
- **Effects:** I11 and AG1 report `VERIFIED`; I15 support recovery becomes possible for the account; users shows the badge.
