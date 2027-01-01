# Wallet module

Wallet answers "what do I hold, and how do I send it to someone": it gives each user a Circle user-controlled wallet on request, prepares transfers that only the user can sign, and keeps the record of every transaction for statements and audit. It never holds keys and never moves money on its own: the backend prepares, the user signs with their Circle PIN, the chain executes. Schema `wallet`, Redis prefix `wal:`, stream `events:wallet`.

Status: draft, 2026-10-25. Proposals marked **Proposed** are listed again under Open questions; Circle details are from Circle's user-controlled wallets docs and API reference as read on 2026-10-25.

## Overview

### Owns

- **Circle users and wallets**: the link between a Circaso account and its Circle user (Circle never sees our user id) and the user's wallet, created when the user taps "Create wallet" in the wallet section (decision 2026-10-25), on one or more chains (decision 2026-10-28): one Circle wallet, with its own address, per chain.
- **Transfers**: a payment from one wallet, to a Circaso contact or to an outside address, from preparing it to its final state on chain.
- **Transaction records**: every incoming and outgoing transaction per user, for the history screen, monthly statements and audit. Circle stays the source of truth for balances (Architecture principle 11).
- **Payment rules** checked before a transfer is prepared: reach, the hold after a support restore, limits, account status.

### How a Circle user-controlled wallet works

Circle splits each wallet key between Circle and the user (2-of-2 MPC). Every action that signs needs the user's own authorisation in the Circle SDK on the phone; the backend can only create **challenges**.

| Step | Backend (API key) | Phone (Circle SDK) |
| --- | --- | --- |
| Create the Circle user | `POST /v1/w3s/users` with our `circleUserId` | — |
| Session | `POST /v1/w3s/users/token` → `userToken` (60 min) and `encryptionKey` | Receives both from W2 or W3 |
| Create the wallet | `POST /v1/w3s/user/initialize` with `X-User-Token`, `accountType`, `blockchains` → `challengeId` | `execute(challengeId)`: the user sets a 6-digit PIN and security questions; Circle creates the wallet |
| Send | `POST /v1/w3s/user/transactions/transfer` with `walletId`, `tokenId`, `destinationAddress`, `amounts`, `idempotencyKey`, `refId` → `challengeId` | `execute(challengeId)`: the user enters the PIN (or biometrics); Circle signs and broadcasts |
| Follow it | Webhook notifications to `/v1/hooks/circle`; `GET /v1/w3s/transactions/{id}` as a fallback | — |
| Change or forget the PIN | `PUT /v1/w3s/user/pin` / `POST /v1/w3s/user/pin/restore` → `challengeId` | The user changes the PIN, or answers the security questions to set a new one |

**Authentication method: PIN with security questions** (Proposed; identity's `DeviceSignatures` already says "wallet transactions are signed with the Circle PIN"). Circle also offers social login and email OTP, but those add a second Google/Apple sign-in through Circle's SDK or an email OTP over our own SMTP, and make the wallet only as safe as that email account. With the PIN, three wrong tries lock PIN entry for 30 minutes, and Circle can't recover a lost PIN: the security questions are the only way back. The app offers biometrics in place of typing the PIN where the SDK supports it.

### Chain, account type and gas

**Decided 2026-10-28 (Pasaka): a wallet can be on several chains, with several assets on each.** Supported at launch: **Base, Polygon, Ethereum and Solana**, USDC on each. The supported list (chains, and the assets offered on each) is server configuration in integrations (`INTEGRATIONS_CUSTODY_CHAINS`, below), so a chain or an asset is added by configuration, not by a new model. A new wallet starts on **Base** (the default chain); the user adds the other supported chains themselves from wallet management (W12), each with its own address. Removing a chain from a wallet is not offered (Open questions).

**Retiring a chain (decided 2026-10-28).** A chain is never taken out of `INTEGRATIONS_CUSTODY_CHAINS` while any wallet holds funds on it. It is retired with its receive switch, `INTEGRATIONS_CUSTODY_CHAIN_<CHAIN>_RECEIVE_DISABLED=true` (`CustodyChain.receiveEnabled = false`): it stays readable (W1 shows it with `receiveEnabled: false`), the deletion guard keeps checking it, W12 doesn't add it (and lists it only to wallets already on it), and W4 and W9 pay nobody inside Circaso on it; its wallets can still send out to an outside address, so it empties. The default chain can't be retired. A chain that is unconfigured anyway stays fail-closed: W1 shows it with nothing on it and the deletion guard refuses with `wallet.custody_unavailable`.

**Proposed: smart-contract accounts (`SCA`) on the EVM chains, gas paid by Circaso through Circle Gas Station.**

- **Base:** low fees, native USDC, and Circle supports user-controlled wallets and Gas Station on it. Dev and staging use the testnets (`BASE-SEPOLIA`, `MATIC-AMOY`, `ETH-SEPOLIA`, `SOL-DEVNET`) with test USDC.
- **SCA:** an ERC-4337 account, which Gas Station needs on EVM chains. Users never hold ETH or see a gas fee. **Solana has no SCA**: its wallets are `EOA` (Gas Station pays there as fee payer). The account type is per chain in integrations' settings.
- **Gas Station:** Circaso pays the gas plus Circle's 5% fee on it, billed to the Circle account, under a sponsorship policy with per-wallet limits set in Circle's console.
- **Chain-agnostic model:** one wallet per user (`circle_users`), one row per chain under it (`wallets`: Circle wallet id, chain, address), every row storing the `blockchain` the contract returned. Addresses are compared per chain: EVM in lowercase, Solana's base58 as given.
- **Assets:** each chain offers a configured list of assets (symbol, token address or mint, decimals, whether it is a US dollar stablecoin), USDC on every chain at launch. Balances are read for every offered asset; amounts that may pass a `Long` (18-decimal tokens) are big integers. Transfers stay USDC only (`Asset.USDC` in `shared`) until a later decision says otherwise.
- **Amounts on the wire (decided 2026-10-28):** strings across the whole wallet module: `amountMinor` (the exact integer in the asset's smallest unit) and `amount` (whole units, for display), in requests and responses (W1, W4–W7), frames and events.

### Paying a person

- **A transfer names its chain (decided 2026-10-28):** W4 carries `blockchain` and the transfer is sent from the user's wallet on that chain.
- **Reach rule:** paying a Circaso user needs `users.ReachPolicy.canReach(sender, recipient)`, like a message. Inside a chat, paying a member also works through `messaging.ChatDirectory.isMember` for both people (`chatId`), unless either has blocked the other (a shared chat never overrides a block).
- **The recipient needs a wallet on that chain.** The backend can't create one for them: creating it takes their PIN. If they have none, W9 says `NO_WALLET` and the app offers to remind them ("Amina hasn't set up her wallet yet"); the reminder goes as the `wallet/setup.requested` frame with a push. If they have a wallet but not on the transfer's chain (or only on a retired one), W9 says `NO_WALLET_ON_CHAIN` and lists the chains they can be paid on, and W4 answers `wallet.recipient_not_on_chain`. Nothing is held for them in the meantime.
- **To an outside address:** an address valid on the transfer's own chain, checked with Circle's `validateAddress` first (W11 lets the app check it before W4). Paying your own address is `wallet.self_transfer`; one of our wallets on a retired chain can't be paid. The app shows a warning that payments on chain can't be reversed.
- **Pay in a chat:** the payment card is an end-to-end encrypted chat message that carries the `transferId`; the wallet only records the `chatId` (which the server already knows). A note written with the payment travels in the encrypted message and is never stored by the wallet.
- **From Asha** (Phase B): the app calls W4 with the user token and the `proposalId`; the transfer records `origin: ASHA`. The PIN is still required. Until Phase B is built, W4 refuses a non-null `proposalId` with `request.malformed` (field `proposalId`), since nothing can check it against the assistant's proposal yet.

### Support accounts

**Decided 2026-10-31 (Pasaka): Circaso's support accounts never hold a wallet.** Wallet asks identity (`AccountDirectory.kind`) through `SupportAccountRule` and answers `wallet.support_account_has_no_wallet` (403):

- **W2, W12, W13** for a support account: no Circle user is ever claimed for it and Circle is never called.
- **W4** with a support account on either side: it can't pay (checked first among the sender rules, before the account status) and can't be paid (checked right after `wallet.self_transfer`, before reach).
- **W9** for a support account: it can't receive, whichever chain is asked (an error, not a new `status` value, so older apps that only know the three statuses show the message).
- **W10**: nobody is reminded to set one up.

### Contract (`wallet:api`)

```kotlin
interface Wallets {                  // read by the assistant later (Phase B proposals)
    suspend fun hasWallet(userId: UserId): Boolean
    // What reached the person's own wallet in one transaction, CONFIRMED only (2027-01-01), for payments' top-ups.
    // The hash is compared without case. Usually one; empty until it lands.
    suspend fun incoming(userId: UserId, blockchain: String, txHash: String): List<IncomingTransfer>
}
```

Wallet also implements identity's `DeletionGuard` (built in WS2): it refuses with `wallet.funds_remaining` while the US dollar stablecoins it holds, **added up over every chain**, come to 0.01 or more, or while it holds any amount of any other asset (decided 2026-10-28: 0.009 USDC on each of four chains is 0.036, refused). It reads Circle, never the cache, for every wallet Circle lists for the user (a second wallet on a chain, which `wallets_user_chain_key` keeps out of our rows, included) and every open row of ours, retired chains included. When Circle can't answer, or a wallet sits on a chain that is unconfigured anyway (never done while funds are on it: chains are retired instead, above), it refuses with `wallet.custody_unavailable` and, for the chain, logs a WARN with the chain and Circle's wallet id. It also implements `RealtimeReplay` (module `wallet`), and `CustodyNotifications` from integrations (below).

**Staff contract `WalletReports`** (decision 2026-11-08), read-only, bound in the wallet's Koin module for the ops module on the separate ops gateway, never mounted on the app gateway. Dollar figures are micro-dollars (1 USD = 1,000,000), coin amounts exact minor units. Each call is a keyset page or an aggregate bounded by its range, on the V9__staff_reports indexes (the ops process uses the normal pools; there is no read-only pool).

**Staff contract `FeeAdmin`** (decision 2026-11-08), for the ops module only: every version of every fee and limit rule with its status, and the fee bounds; create a rule, add a version (`baseVersion`, terms only, the scope is fixed), end a rule, change the bounds (refused while a live rule would fall outside). One transaction per write: fee writes lock `fee_bounds` first, limit writes lock the rule's versions, and then read the versions again. Rules are read from the table on every quote, so a new version takes effect for the next quote after it starts; a quote already shown keeps its fee. Codes: `wallet.rule_not_found` (404), `wallet.rule_changed` (409), `wallet.rule_ended` (409), `wallet.rule_change_pending` (409), `wallet.rule_scope_taken` (409), `wallet.rule_invalid` (400), `wallet.fee_rate_out_of_bounds` (400), `wallet.fee_bounds_exclude_rules` (409). `OpsTransfer` also carries `fromGroupId`, `toGroupId`, `feeAddress` and `toFeeWallet` (the destination is the configured fee wallet on its chain).

| Call | Use case | Notes |
| --- | --- | --- |
| `holdings(holderId)` | `GetStaffHoldings` | A person's or a group's wallet. Our rows say which chains; each open chain's balances through `HoldingsReader.cached` (15 s cache, Circle behind it), priced by `HoldingPrices`; `usdMicros` = amount × price, exact, `HALF_UP` once; the total over priced balances. No Circle wallet sync, no setup progress, no `ActiveWallets.touch`. Circle failing is `balancesAvailable = false` with the wallets listed, never an error; no wallet is `hasWallet = false` |
| `transfersOf(userId, cursor, limit)` | `ListTransfersOf` | Sent or received: two keyset reads (`transfers_sender_idx`, `transfers_recipient_idx`) merged, a payment to oneself once |
| `feesPaidBy(userId)` | `SumFeesPaid` | `sum(fee_usd_minor)` of the holder's `COLLECTED` fee legs (`fee_ledger_collected_idx`) |
| `transfers(filter, cursor, limit)` | `ListStaffTransfers` | Newest first on `transfers_newest_idx` (`transfers_confirmed_idx` for `CONFIRMED`; with a person, as `transfersOf`); an unknown state is `request.malformed` |
| `transfer(id)` | `GetStaffTransfer` | Any sender |
| `report(from, to, bucket)` | `BuildFinanceReport` | `CONFIRMED` transfers by `date_trunc(<unit>, created_at AT TIME ZONE 'UTC')` (unit from the enum only; ISO weeks), count and `sum(usd_total_minor)`; collected fees by the same period; by chain and coin with `sum(amount_minor)` exact; every period of the range, zeros too; at most 366 days, else `request.malformed` (thrown as a `DomainException`, since the contract returns the report) |
| `groupWalletCount`, `groupWallets`, `groupWalletsOf` | `CountGroupWallets`, `ListGroupWallets`, `FindGroupWallets` | `wallet_owners` `GROUP` rows newest first by keyset (`wallet_owners_groups_newest_idx`); by chat through `wallet_owners_chat_key` |

A transfer's `kind`, in this order: `EXTERNAL` (no recipient and no group on the other side), `GROUP_OUT` (`from_group_id`), `GROUP_IN` (`to_group_id`), else `PERSON`. Cursors are opaque base64url; one that doesn't decode answers `request.malformed`.

### Integrations used

**All Circle setup and configuration lives in integrations, as for every other vendor; the wallet module only calls the contract.** The wallet never sees the Circle API key, the app id, the account types, token ids or a Circle user token's lifetime: `CircleCustody` reads them from its own settings and `Secrets`, and the wallet stores whatever the contract returns (wallet id, address, chain). The supported chains and their assets reach the wallet only through `StablecoinCustody.supported`.

`StablecoinCustody` in `integrations:api`, implemented by `CircleCustody` in `integrations/impl/.../circle/` over `HttpClients.named("circle")`, base URL `https://api.circle.com`. Chosen and configured like the others:

| Setting | Example | Purpose |
| --- | --- | --- |
| `INTEGRATIONS_CUSTODY_PROVIDER` | `log` \| `fake` \| `circle` | `log` locally and on the sandbox, `fake` in tests, `circle` once real wallets are wanted |
| `CIRCLE_API_KEY` (secret) | `TEST_API_KEY:…` | Circle API key; testnet and mainnet keys are separate |
| `INTEGRATIONS_CUSTODY_APP_ID` | `…` | Circle app id, handed to the phone's SDK |
| `INTEGRATIONS_CUSTODY_CHAINS` | `BASE-SEPOLIA,MATIC-AMOY,ETH-SEPOLIA,SOL-DEVNET` (`BASE,MATIC,ETH,SOL` in production) | The supported chains, by Circle's names. Read by every custody provider, so `log` and `fake` offer what `circle` would; unset, the four testnets |
| `INTEGRATIONS_CUSTODY_DEFAULT_CHAIN` | `BASE-SEPOLIA` (`BASE` in production) | The chain a new wallet starts on (W2) |
| `INTEGRATIONS_CUSTODY_CHAIN_<CHAIN>_ASSETS` | `USDC:0x036C…CF7e:6:usd` | The assets offered on one chain (`<CHAIN>` with `-` as `_`), comma separated, each `SYMBOL:tokenAddress:decimals`, `:usd` after a US dollar stablecoin, empty address for the native coin. Default for the four testnets: their USDC; a mainnet chain must name its assets. Transfers name the token by address + blockchain (Circle's token ids are resolved to it once and cached) |
| `INTEGRATIONS_CUSTODY_CHAIN_<CHAIN>_ACCOUNT_TYPE` | `SCA` | Account type for wallets on that chain: `SCA` by default, `EOA` by default on Solana |
| `INTEGRATIONS_CUSTODY_CHAIN_<CHAIN>_RECEIVE_DISABLED` | `true` | Retires a chain (decided 2026-10-28): readable and checked by the deletion guard, never added by W12, nobody paid on it. **Operators never remove a chain from `INTEGRATIONS_CUSTODY_CHAINS` while any wallet holds funds on it: disable receive instead.** Not allowed on the default chain |

These replace WS1's single-chain `INTEGRATIONS_CUSTODY_BLOCKCHAIN`, `_ACCOUNT_TYPE` and `_USDC_TOKEN_ADDRESS` (changed in WS2).

Our language in and out. Circle user tokens are the vendor's business: `CircleCustody` asks Circle for one when it needs it and keeps it in memory per node until 5 minutes before it expires, so the wallet only passes our `circleUserId`. Where the phone needs to run a challenge, the result carries the SDK values with it.

```kotlin
interface StablecoinCustody {
    val supported: SupportedChains                                                            // default chain, chains, assets per chain
    suspend fun createUser(circleUserId: String): Resource<Unit>                              // already-exists is success
    suspend fun createWallet(circleUserId: String, idempotencyKey: UUID): Resource<Challenge> // initialize, on the default chain
    suspend fun addWallet(circleUserId: String, blockchain: String, idempotencyKey: UUID): Resource<Challenge> // one more chain
    suspend fun sdkSession(circleUserId: String): Resource<SdkSession>                        // appId, userToken, encryptionKey, expiresAt
    suspend fun wallets(circleUserId: String): Resource<List<CustodyWallet>>                  // one per chain: id, address, chain, state
    suspend fun balance(circleUserId: String, walletId: String, asset: Asset): Resource<Money>
    suspend fun balances(circleUserId: String, walletId: String, blockchain: String): Resource<List<AssetBalance>> // every offered asset
    suspend fun prepareTransfer(circleUserId: String, request: TransferRequest): Resource<Challenge> // blockchain, idempotencyKey, refId
    suspend fun transaction(circleUserId: String, circleTxId: String): Resource<CustodyTransaction>
    suspend fun transactions(circleUserId: String, since: Instant, limit: Int): Resource<List<CustodyTransaction>>  // the jobs: GET /v1/w3s/transactions?from=&pageSize= as the user
    suspend fun validateAddress(blockchain: String, address: String): Resource<Boolean>
    suspend fun pinChallenge(circleUserId: String, kind: PinChallenge, idempotencyKey: UUID): Resource<Challenge>
}

data class SupportedChains(val default: String, val chains: List<CustodyChain>)
data class CustodyChain(val blockchain: String, val assets: List<CustodyAsset>)
data class CustodyAsset(val symbol: String, val tokenAddress: String, val decimals: Int, val usdPegged: Boolean)
data class AssetBalance(val asset: CustodyAsset, val amountMinor: BigInteger)   // zero for an offered asset not held
data class Challenge(val challengeId: String, val sdk: SdkSession)

interface CustodyNotifications {     // implemented by wallet, wired in app; integrations never depend on wallet
    suspend fun onTransaction(update: CustodyTransaction): Resource<Unit>
}
```

**Contract details (as built in WS1).** `createWallet` for a user Circle has already initialized returns a `Challenge` with an empty `challengeId` and `needsSignature == false`; the caller then reads `wallets()`. `CustodyWallet` has id, address, blockchain, account type and state (`LIVE`, `FROZEN`, as Circle reports them; Circle lists a wallet only once it exists, so `SETTING_UP` is the wallet module's own state, not custody's). `CustodyTransaction` has circleTxId, circleUserId, walletId, blockchain, direction (`IN`, `OUT`), state, amount (`Money`), source and destination address, refId, txHash, failure reason and `updatedAt` (to ignore out-of-order updates). States: Circle's INITIATED, CLEARED, QUEUED, SENT → `SUBMITTED`; STUCK → `STUCK`; CONFIRMED, COMPLETE → `CONFIRMED`; FAILED, DENIED, CANCELLED → `FAILED`. Errors in our language: `PinLocked`, `InsufficientFunds`, `AddressInvalid`, plus `Rejected` with a vendor-neutral message and `Unavailable` naming the vendor, as every integration does. **Addresses are returned exactly as the chain gives them**; the wallet module normalises per chain when it compares or indexes them (EVM chains such as Base: lowercase; Solana: unchanged).

**Several chains (WS2).** `addWallet` is Circle's `POST /v1/w3s/user/wallets` (`idempotencyKey`, `accountType`, `blockchains`) as the user: the challenge the user signs with the PIN, after which Circle lists the new wallet. `balances` reads `GET /v1/w3s/wallets/{id}/balances` and answers one line per asset offered on the chain (configured order; zero when not held), ignoring tokens that aren't offered. A chain that isn't supported is `Rejected` without calling Circle. Transactions in assets other than USDC are not translated yet (Open questions).

The `log` provider answers with made-up wallets and challenges and prints what it was asked; `fake` records calls for tests.

Circle's error codes stay inside the vendor package. "User already initialized" (`155106`) becomes success with the existing wallet; a locked PIN, insufficient funds or an invalid address become `ErrorKind.INVALID` with a wallet code; everything else is `UPSTREAM`. Every POST to Circle carries the idempotency key in the body, so the HTTP client may retry it.

**Webhooks:** Circle posts to `/v1/hooks/circle`. Each notification is signed with ECDSA over SHA-256: the signature in `X-Circle-Signature`, the key id in `X-Circle-Key-Id`, the public key from `GET /v2/notifications/publicKey/{keyId}`, cached for good by key id (it never changes). Verified against the raw body. `CircleWebhook` translates `transactions.inbound` and `transactions.outbound` into `CustodyTransaction` and hands it to `CustodyNotifications`; a failure returns non-200 so Circle retries. `WebhookVendor.verifySignature` is `suspend` (built in WS1), so a new key id is fetched on first sight, at most 10 a minute per node.

### Depends on

`shared`, `infrastructure:api`, `integrations:api`, `identity:api` (account status, `DeletionGuard`), `users:api` (`ReachPolicy`, `Profiles`) and `messaging:api` (`ChatDirectory`, for payments inside a group). Messaging never depends on `wallet:api`, so there is no cycle: the app learns who can be paid from W9, and messaging can react to `wallet.WalletCreated` if it ever needs to.

### New in shared code

- Done in WS1: `WebhookVendor.verifySignature` is `suspend`, `WebhookVendor.answersAfterTranslation`, `HEAD /v1/hooks/{vendor}`, and `CustodyNotifications` in `integrations:api`.
- Done in WS3: push wording for wallet frames in `GatewayRealtime.pushFor` (the gateway depends on `wallet:api` for the frame classes); `CustodyChain.receiveEnabled` in `integrations:api`.

## Endpoints

Paths relative to `https://api.circaso.com/v1`, all `app` scope. Every POST takes an `Idempotency-Key`. Responses never include the Circle API key; the `userToken` and `encryptionKey` only ever go to the app, never to the agent token.

| # | Route | Use case (domain) | Does |
| --- | --- | --- | --- |
| W1 | `GET /wallet?currency=KES` | `GetWallet` | Status (`NONE`, `SETTING_UP`, `ACTIVE`), each chain the wallet is on with its address and every asset offered there (balances from Circle), the totals per asset over all chains, and any hold. With `currency` (ISO 4217, the person's country-of-origin currency, chosen by the app), also `fiat { currency, amount, rate, asOf, partial }` at USDC = 1 USD: only US dollar stablecoins are priced, `partial` says something held has no price yet; null when no rate is available, never an error. An unknown code answers `request.malformed` |
| W2 | `POST /wallet` | `CreateWallet` | Creates the Circle user if needed and the initialize challenge; returns what the SDK needs |
| W3 | `POST /wallet/session` | `OpenSession` | The SDK values (`appId`, `userToken`, `encryptionKey`) from `StablecoinCustody.sdkSession` |
| W4 | `POST /wallet/transfers` | `PrepareTransfer` | Checks the rules and creates a transfer challenge, on the chain the request names, for the user to sign |
| W5 | `GET /wallet/transfers/{transferId}` | `GetTransfer` | One transfer and its state |
| W6 | `GET /wallet/transactions?month=2026-10&cursor=&limit=` | `ListTransactions` | The user's payments, newest first, paged: one UTC month with `month`, every month without it (decision 2026-10-31) |
| W7 | `GET /wallet/statements/{month}` | `GetStatement` | Totals in and out for a month, with the transactions; the app renders or exports it |
| W8 | `POST /wallet/pin/change` / `POST /wallet/pin/restore` | `ChangePin` / `RestorePin` | PIN challenges: change with the current PIN, or set a new one through the security questions |
| W9 | `GET /wallet/recipients/{userId}?blockchain=BASE&chatId=…` | `CheckRecipient` | Whether this person can be paid: `CAN_RECEIVE`, `NO_WALLET` or `NO_WALLET_ON_CHAIN`, with the chains they can be paid on (reach failures answer `users.not_reachable`) |
| W10 | `POST /wallet/recipients/{userId}/remind` | `RequestSetup` | Tells a contact without a wallet that someone wants to pay them; once per pair per day |
| W11 | `POST /wallet/addresses/validate` | `ValidateAddress` | Checks an outside address on a chain: `{ blockchain, address }` → `valid` |
| W12 | `GET /wallet/chains` / `POST /wallet/chains` | `ListChains` / `AddChain` | The supported chains with the assets offered on each and whether the wallet is on each (`ENABLED`, `ADDING`, `AVAILABLE`); adding one returns the Circle challenge that creates the wallet there (decision 2026-10-28) |

### W1 The wallet

```json
// GET /wallet?currency=KES → data
{
  "status": "ACTIVE",
  "chains": [
    {
      "blockchain": "BASE", "address": "0x5a3c…", "state": "ACTIVE", "receiveEnabled": true,
      "assets": [ { "symbol": "USDC", "tokenAddress": "0x8335…2913", "decimals": 6,
                    "amountMinor": "20500000", "amount": "20.5", "fiatAmount": "2649.63" } ]
    },
    { "blockchain": "SOL", "address": "7xKX…", "state": "ACTIVE", "assets": [ … ] }
  ],
  "totals": [ { "symbol": "USDC", "decimals": 6, "amountMinor": "21750000", "amount": "21.75" } ],
  "fiat": { "currency": "KES", "amount": "2811.19", "rate": "129.25", "asOf": "2026-10-28T00:00:00Z", "partial": false },
  "hold": null
}
```

Amounts of crypto assets are strings (`amountMinor` in the smallest unit, `amount` in whole units for display): an 18-decimal token passes what a JSON number holds exactly. Fiat amounts are decimal strings rounded half up to the currency's minor unit. `SETTING_UP` means the Circle user exists and no chain's wallet does yet: it is derived (a `circle_users` row with no `wallets` row), not stored. While `SETTING_UP`, or while a chain is being added (`wal:adding`), W1 reads Circle's wallet list first and records any new wallet; balances come through `wal:balance` (15 s). `hold` is the caller's `payment_holds` row in force (`{ until, reason }`; built 2026-11-11 for the PIN Vault), else null. `receiveEnabled: false` marks a chain retired from receiving: the app doesn't show its address to be paid, but it can still send out.

### W12 Chains

```json
// GET /wallet/chains → data
{ "defaultChain": "BASE", "chains": [ { "blockchain": "BASE", "assets": ["USDC"], "status": "ENABLED", "receiveEnabled": true },
                                      { "blockchain": "SOL", "assets": ["USDC"], "status": "AVAILABLE", "receiveEnabled": true } ] }
// POST /wallet/chains ← { "blockchain": "SOL" }
// → data
{ "blockchain": "SOL", "status": "ADDING", "challengeId": "c7a3…", "sdk": { … } }
```

A chain already on the wallet answers `ENABLED` with no challenge, so a repeat is harmless. Circle's idempotency key for `addWallet` is derived from the user, the chain and the current hour (decided 2026-10-28), not from the request's `Idempotency-Key`, so two adds of the same chain at once (two taps, two phones) get the same Circle challenge. A chain retired from receiving is never added (`wallet.chain_unsupported`), and `GET` lists it only to a wallet already on it, with `receiveEnabled: false`. Otherwise Circle's wallet list is **always** read and recorded before asking for a challenge, whatever `wal:adding` says, so a user who has signed (on this phone or another) doesn't get a second challenge and a second wallet on that chain; Circle being down answers `wallet.custody_unavailable` and asks for nothing. A chain that isn't supported answers `wallet.chain_unsupported`; a wallet still `SETTING_UP` answers `wallet.not_ready`. The new chain shows in W1 once Circle has made the wallet, and `wallet.WalletCreated` goes out for it.

### W2 Create wallet

```json
// POST /wallet ← {}
// → data
{
  "status": "SETTING_UP",
  "challengeId": "c7a1…",
  "sdk": { "appId": "…", "userToken": "eyJ…", "encryptionKey": "Pq1…", "expiresAt": "2026-10-25T10:00:00Z" }
}
```

The app runs the challenge; the user sets the PIN and security questions, and Circle creates the wallet on the default chain. When Circle reports the wallet (W1 polls Circle's wallet list while `SETTING_UP`, and the first webhook confirms it), the status turns `ACTIVE` and `wallet.WalletCreated` is published. Calling W2 again while `SETTING_UP` returns a fresh challenge for the same Circle user; once `ACTIVE` it returns `wallet.already_exists`. When Circle has nothing left to sign (the PIN is set) but lists no wallet yet, W2 answers `SETTING_UP` with `challengeId: null`. Circle's idempotency key is a name-based UUID of the user, the operation and the request's `Idempotency-Key` (as W4).

### W4 Prepare a transfer

```json
// POST /wallet/transfers ← request
{
  "blockchain": "BASE",                          // the chain to send on (decided 2026-10-28)
  "to": { "userId": "0193…" },                   // or { "address": "0x…" }, valid on that chain
  "amount": { "asset": "USDC", "amountMinor": "20000000" },   // or "amount": "20"; both only if they agree
  "chatId": "0193…",                             // optional: paid from this chat
  "proposalId": null,                            // set when confirming an Asha proposal
  "rampOrderId": null                            // the off-ramp: the ramp order this transfer funds (2026-11-23)
}
// → data
{ "transferId": "0193…", "state": "AWAITING_SIGNATURE", "blockchain": "BASE",
  "amount": { "asset": "USDC", "amountMinor": "20000000", "amount": "20" },
  "challengeId": "c7a2…", "sdk": { "appId": "…", "userToken": "eyJ…", "encryptionKey": "Pq1…", "expiresAt": "…" },
  "fee": { "asset": "USDC", "amountMinor": "0", "amount": "0" }, "expiresAt": "2026-10-25T09:15:00Z" }
```

Checks, in order: account `ACTIVE` (`identity.AccountDirectory`; else `wallet.account_restricted`); the chain supported and the wallet `ACTIVE` on it (`wallet.chain_unsupported`, `wallet.not_found`, `wallet.not_ready`, `wallet.not_on_chain`); no payment hold; amount above zero, an asset offered on the chain, and within the per-payment and daily limits; the recipient reachable (or a member of `chatId` with the sender, unless blocked) and holding a wallet on that chain that still receives, or the address valid on that chain; balance (from Circle, never the cache) on that chain enough. Then the amount is reserved in today's limit (`wal:sent`), and the transfer row is written as `AWAITING_SIGNATURE` with the sender's `OUT` row in one transaction, **before** Circle is asked, so two requests with one key never make two transfers. Then `StablecoinCustody.prepareTransfer` creates Circle's transfer challenge with `idempotencyKey` derived from the request's `Idempotency-Key` (the same UUID is the row's `idempotency_key`) and `refId = transferId`, so the webhook leads back to it. When Circle refuses (insufficient funds, invalid address, a locked PIN), the transfer turns `FAILED` with the wallet code as `failure_reason` and its `TransferFailed` written to the outbox in the same transaction (published after the commit, once per transfer), the reservation is given back and the code is answered; when Circle is down the transfer stays `AWAITING_SIGNATURE` and the same request asks again. If the user doesn't sign within 15 minutes the transfer becomes `EXPIRED` (WS4's job). A transfer is unique per sender and `Idempotency-Key` for good, so a reused key returns the same transfer (with Circle's same challenge while it can still be signed, else none), even after the gateway's 24-hour replay window.

**`rampOrderId` (2026-11-23, the off-ramp; ramp.md → "As built: the off-ramp").** Optional. The ramp's R7 gives the app a merchant's float address, an amount and an order id; the app pays it with an ordinary W4 signed with the PIN, naming the order. The wallet stores the id on the transfer (`transfers.ramp_order_id`, V14), echoes it on `wallet.TransferConfirmed`, `wallet.TransferFailed` and `Wallets.transfer` (`TransferSummary.rampOrderId`), and checks two things about it: **it is a sale of the payer's own** (below), and **one order is funded by one transfer that isn't `FAILED`** (`transfers_ramp_order_key`, a partial unique index; an `EXPIRED` transfer still holds the order, since it may yet land, WS4). A second W4 for the same order answers `wallet.ramp_order_funded` (409); repeating the first request with its own `Idempotency-Key` answers the same transfer as always. A malformed id is `request.malformed` (field `rampOrderId`). Wallet never depends on ramp: the id is opaque here, and whether the money reached the merchant is the ramp's to confirm (it reads the merchant wallet's own deposit record; the wallet's `CustodyUpdates` still drops every developer-wallet update).

**A sale's funding carries no fee (decision 2026-11-24, Pasaka: Cash Out is free of the wallet's send fee).** W17 and W4 waive Circaso's fee on a payment that funds the payer's own open sale exactly: `PaymentPlanner` asks `RampSaleDeposits.awaiting(rampOrderId)` (`wallet:api`; ramp implements it with `FindSaleDeposit` and binds it, `getOrNull` here, so without ramp nothing is waived), and the fee is zero only when every one of these holds: ramp answers a `SaleDeposit` (the sale is `AWAITING_TRANSFER`, no transfer is known and its deadline hasn't passed); the payment leaves the sender's **own personal wallet** and the sale's `payer` is them; it goes on the sale's chain to its deposit address (an address payee, not a person); the coin is the USDC contract the sale names; and the amount is **exactly** the sale's `amountMinor`. Otherwise it is priced as any outside payment: another address, no `rampOrderId`, or **any other amount** (more or less: the ramp refunds a wrong amount whole, so a waived one would be a free round trip). The waived fee is priced as "no rule, no fee" is (`FeeCalculator.waived`): no rule, no fee leg, no network cost passed on, Circle not asked for an estimate; `fee.reason` and `no_fee_reason` on `fee_quotes` and `fee_ledger` are `RAMP_SALE`. **Gas:** with no fee leg W4 asks Circle for a plain transfer, whose gas Circle Gas Station sponsors on the SCA wallets (fee payer on Solana), exactly as for a payment no rule prices; Circaso bears it. A quote held at zero for a sale (`RAMP_SALE`) holds only while the sale does: once ramp no longer answers it (expired, cancelled, funded), W4 prices the payment again and, with a fee now, answers `wallet.fee_changed` with the new fee and quote. A payment that is waived now is charged nothing whatever an earlier quote said. Limits still count the amount. Tests: `RampSaleFeeTest` (wallet), `SaleDepositTest` (ramp).

**A payment partner's order takes its exact payment or none (2026-12-31).** What reaches a partner's address can't be given back by Circaso, so `RampSaleDeposits.mustMatch(orderId)` (default false; true for every order of `payments`, whatever its state) turns "price it as any payment" into a refusal: when it is true and any of the conditions above fails, W17 and W4 answer `wallet.ramp_order_mismatch` (409) before Circle is asked for anything. `awaiting` answers null once the order no longer waits (past its pay-by time, cancelled, paid, or its owner barred), so those are refused too. A W4 **repeated** with the same key asks again before it hands the challenge out: a challenge that was already handed out can't be recalled, but a second copy isn't given. Merchants' sales behave as before. Ramp and payments each bind their own `RampSaleDeposits` under a Koin name; `SaleDeposits` asks them all, and one that fails, fails the payment. `Wallets.transferForOrder(orderId)` finds the order's transfer (not `FAILED`; `EXPIRED` included) for a module that missed its event, and `TransferSummary.tokenAddress` is the coin's contract. The wallet can't recognise a payment to a partner's address that names **no** order: the app never offers one. Tests: `PartnerOrderPaymentTest`.

**The sale must exist and be the payer's (2026-12-31).** `RampSaleDeposits.payerOf(orderId)` says whose sale an id is, whatever its state, null when it is none of that module's (a purchase included). When a payment names an order and doesn't fund it exactly, W17 and W4 ask every module, and refuse with `wallet.ramp_order_mismatch` when it is nobody's or somebody else's: at a partner's address that USDC could be neither matched nor given back. The payer's **own** merchant sale is priced as before, also when it is late or the amount is wrong, since the ramp refunds those. It costs one read by primary key per module, only for a payment that names an order and isn't its exact payment. Where no module binds `RampSaleDeposits` nothing is refused.

Fees and limits are rules in the database since phase 2F (V4: `fee_rules` with `fee_bounds`, `limit_rules`, `fee_quotes`, `fee_ledger`; transfers carry `fee_minor` and `fee_address`): the fee is quoted by W17, held 15 minutes and charged by W4 in the same signature (EVM: `executeBatch` on the sender's own SCA, the payee and Circaso's fee wallet from `wallet.fees.chain.<chain>.address`); limits run over a rolling 24 hours, fees included, counting transfers awaiting a signature, submitted or confirmed (people 500 a payment and 1 000, groups 10 000, spaces none). See docs/mobile-integration.md, "Fees and limits". **Since 2026-11-08 the fee is gas inclusive** (V10): `ceil_cent(network cost × (1 + gas_margin_bps)) + half_up_cent(rate × min(amount, cap_base_usd))`, raised to `min_fee_usd` when set (`minimum` means only that); the network cost always passes through, so a 0 % rule charges it alone, and nothing is charged without one (no rule, no fee leg on Solana, no fee wallet). `gas_share_max_bps` is kept and stored but prices nothing. `NetworkCosts` prices the network cost on the 75th percentile of the last 50 `COLLECTED` fee-ledger rows with `actual_gas_minor` over 30 days for the chain and coin (else the chain's coins together; `fee_ledger_actual_gas_idx`), read once a minute per node; with fewer than 5 rows, Circle's estimate for the exact call (still asked on every new estimate key, since it checks the call can run). `gas_source` (`RECENT` \| `ESTIMATE`) on `fee_quotes` and `fee_ledger` says which priced it. `FeeAdmin.feeRules()` carries `networkCosts` per chain for the staff editor. The settlement alert (`gasAboveShare`) now fires when the chain's actual cost is above the whole fee. The two SPACE fee rules were ended by V10 (spaces archived 2026-11-05); a payment involving a space wallet falls to the general INTERNAL rule, and new rules naming SPACE are refused (`wallet.rule_invalid`).

**Amount bands (decision 2026-11-24, Pasaka, "the band sets the rate"; V15).** A fee rule may carry an ordered list of bands `[from, to) → rate` in dollars (`FeeRuleTerms.bands: [{fromUsdMicros, toUsdMicros | null, rateBps}]`): the band the payment's dollar amount falls in sets the rate for the **whole** amount, so the formula above is unchanged with `rate` = that band's. The network cost, the cap base and `min_fee_usd` work as before. Bands start at 0, each ends where the next starts (no gap, no overlap, no empty band), only the last is open-ended, at most 20, every rate 0 to 10 000 bps and **within `fee_bounds`** (`wallet.rule_invalid` names the field, e.g. `bands[1].fromUsdMicros`; out of bounds is `wallet.fee_rate_out_of_bounds`; the trigger `fee_rules_in_bounds` now checks every band too, and `updateFeeBounds` is refused while any band of a live rule falls outside). No bands is one band at `rate_bps`, exactly the flat rate, so every existing rule kept its numbers; a write of one open band from 0 is stored as the flat rate; with bands, `rate_bps` holds the first band's rate for readers that know one rate. Boundaries are cliffs (just above can cost less than just below); the admin editor warns about each one, saving is not blocked. Storage: `fee_rules.bands` (text, a typed JSON list; null for flat). Versions stay immutable. **Recorded:** `fee_quotes.band_from_usd` and `fee_ledger.band_from_usd` (the band's lower end; null for a flat rule), and `rate_bps` on both is the band's rate. W17's `fee.rateBps` is the band's rate, so the app's "network + x %" stays right; nothing else app-facing changed. "Send all" (`maxAmount`) searches each band's stretch of amounts on its own, since the total no longer only grows with the amount. `FeeAdmin.feeRules()` always returns `bands` (one band for a flat rule).

**Transfer states:** `AWAITING_SIGNATURE` → `SUBMITTED` (Circle `INITIATED`, `QUEUED`, `SENT`) → `CONFIRMED` (`CONFIRMED`, `COMPLETE`) or `FAILED` (`FAILED`, `DENIED`, `CANCELLED`); `EXPIRED` if never signed; `STUCK` is shown as submitted and handled by the stuck-transfer job. The transition guard's allowed predecessors: `SUBMITTED` ← `AWAITING_SIGNATURE`, `EXPIRED`; `CONFIRMED` and `FAILED` ← `AWAITING_SIGNATURE`, `SUBMITTED`, `EXPIRED`; `EXPIRED` ← `AWAITING_SIGNATURE`. An `EXPIRED` transfer still follows Circle: if the chain says it was signed after all, the chain is right.

### W5 One transfer

`GET /wallet/transfers/{transferId}` → `{ transferId, direction, state, blockchain, from, to: { userId?, address }, amount, fee, chatId, origin?, proposalId?, txHash, failureReason, createdAt, updatedAt, expiresAt }`, amounts as strings. Shown to the sender (`direction: OUT`) and to the person paid (`IN`, so the chat's payment card works for both); `origin` and `proposalId` only to the sender (whether the sender used Asha is theirs to know); anyone else gets `wallet.transfer_not_found`.

### W9 Can this person be paid

`GET /wallet/recipients/{userId}?blockchain=BASE&chatId=…` (both optional) → `{ userId, status, canReceive, blockchains }`. `status` is `CAN_RECEIVE`, `NO_WALLET` (no wallet at all: offer W10) or `NO_WALLET_ON_CHAIN` (none on the chain asked for, or on no chain that still receives when none was asked); `blockchains` lists the chains they can be paid on now. Reach as in W4 (`chatId` stands in for it unless blocked); `users.not_reachable` otherwise, never saying why. Yourself is `wallet.self_transfer`; an unknown chain `wallet.chain_unsupported`.

### W10 Remind a contact

`POST /wallet/recipients/{userId}/remind` → `{ status }`: `SENT` (the contact gets `wallet/setup.requested` with a push), `ALREADY_SENT` (within 24 hours, `wal:remind`) or `HAS_WALLET` (they can be paid). Reach required.

### W11 Validate an address

`POST /wallet/addresses/validate` ← `{ blockchain, address }` → `{ blockchain, address, valid }`, `address` as it will be paid (EVM lowercase). `valid: false` is an answer, not an error; Circle down is `wallet.custody_unavailable`.

### W6 Transactions

```json
// GET /wallet/transactions?month=2026-10&limit=50   (month optional; cursor = the previous page's nextCursor)
// → data
{
  "transactions": [
    {
      "id": "0193…", "transferId": "0193…", "direction": "OUT", "state": "CONFIRMED", "blockchain": "BASE",
      "amount": { "asset": "USDC", "amountMinor": "20000000", "amount": "20" },
      "counterparty": { "userId": "0193…", "displayName": "Bob", "handle": "bob", "avatarUrl": "https://…",
                        "address": "0x5a3c…" },          // an outside address: { "address": "0x…" } only
      "chatId": "0193…", "origin": "APP", "txHash": "0x…",
      "occurredAt": "2026-10-25T09:02:11Z"
    }
  ],
  "nextCursor": "MjAyNi0xMC0yNVQwOTowMjoxMVp8MDE5My4uLg"
}
```

Only the caller's own rows (`user_id`), in `SUBMITTED`, `CONFIRMED` or `FAILED`: an unsigned or never-signed transfer moved no money and stays out. Newest first by `(occurred_at, id)`, paged by keyset over `transactions_user_idx`; the cursor is the last row's position, so it works with and without `month`. Without `month` the list runs back through every month (the wallet tab's recent list); with it, only `[first of month, first of next month)` in UTC. `limit` defaults to 50, at most 200 (more is read as 200). `transferId` is set on `OUT` rows (open it with W5) and null on `IN`; `origin` only on `OUT`, as in W5. `counterparty` names the other person from one batched `Profiles.get` per page (no name when their account is gone) and always carries the on-chain address when known. Its own rate-limit bucket: 60 per user per minute. Errors: `request.malformed` (`month`, `cursor`, `limit`).

### Agent routes (read-only, for Asha)

Built 2026-10-31. Scope `agent`, `GET` only, the caller's own wallet only; answers are `wallet:api` types (`AgentRoutes.kt`) in a smaller shape than the app's, amounts in whole units as exact strings, `fiat` at today's rate when `currency` (ISO 4217) is given. Service `WalletAgentService` (reads only).

| Route | Use case | Answers |
| --- | --- | --- |
| `GET /v1/agent/wallet?currency=` | `GetWallet` (W1's) | `AgentWalletResponse`: status, balances per chain and asset, totals, chains with their receiving addresses, `fiatTotal`, `rate` |
| `GET /v1/agent/wallet/transactions` | `ListTransactions` (W6's, with filters) | `AgentTransactionsResponse`: newest first, `limit` default 20, at most 50, `cursor` |
| `GET /v1/agent/wallet/transactions/summary` | `SummariseTransactions` | `AgentSummaryResponse`: in, out and net per asset, the `top` counterparties (default 5, at most 20), month by month; `SUBMITTED` and `CONFIRMED` only; reads at most 5,000 matching rows and says `truncated` past that |
| `GET /v1/agent/wallet/transactions/{transactionId}` | `GetTransaction` | `AgentTransactionResponse`; someone else's row or one W6 doesn't show is `wallet.transfer_not_found` |

Filters on the history routes: `from`, `to` (dates, UTC, both inclusive), `month` (`YYYY-MM`; with dates, the overlap), `direction` (`IN`, `OUT`), `counterparty` (a user id, or an address, normalised), `asset`, `blockchain`, `currency`; a value that doesn't read is `request.malformed` on its field. They are pushed into the `transactions` query (`HistoryFilter`), walking `transactions_user_idx`. No route under `/v1/agent/` can prepare a transfer or open a Circle session.

## Data

PostgreSQL tables in schema `wallet` (role `wallet`, Flyway location `db/wallet`), and Redis keys under `wal:`.

```sql
-- V1__wallet.sql (WS2: circle_users, wallets, outbox); V2__transfers.sql (WS3: transfers, transactions, realtime);
-- payment_holds: V11 (2026-11-11), below

CREATE TABLE wallet.circle_users (                      -- one per user: the wallet itself, whatever chains it is on
    user_id        uuid        PRIMARY KEY,
    circle_user_id uuid        NOT NULL UNIQUE,         -- random; what Circle knows us by, never our user id
    created_at     timestamptz NOT NULL
);

CREATE TABLE wallet.wallets (                           -- one per chain the user's wallet is on
    circle_wallet_id text        PRIMARY KEY,           -- webhooks carry Circle's wallet id
    user_id          uuid        NOT NULL,
    blockchain       text        NOT NULL,              -- Circle's name: BASE | MATIC | ETH | SOL (testnets: BASE-SEPOLIA …)
    account_type     text        NOT NULL,              -- SCA on EVM chains, EOA on Solana
    address          text        NOT NULL,              -- EVM: lowercase hex; Solana: base58 as given
    state            text        NOT NULL,              -- ACTIVE | FROZEN | CLOSED (SETTING_UP is derived: no row yet)
    created_at       timestamptz NOT NULL
);
CREATE UNIQUE INDEX wallets_user_chain_key ON wallet.wallets (user_id, blockchain);  -- a user's wallets; one per chain
CREATE UNIQUE INDEX wallets_address_key ON wallet.wallets (address, blockchain);    -- inbound webhooks and paying a contact

CREATE TABLE wallet.transfers (
    transfer_id         uuid        PRIMARY KEY,        -- Circle's refId
    sender_id           uuid        NOT NULL,
    sender_wallet_id    text        NOT NULL,
    blockchain          text        NOT NULL,           -- the chain the transfer is sent on (decision 2026-10-28)
    idempotency_key     uuid        NOT NULL,           -- derived from the W4 request's Idempotency-Key; Circle's too
    recipient_id        uuid,                           -- NULL for an outside address
    destination_address text        NOT NULL,
    amount_minor        bigint      NOT NULL CHECK (amount_minor > 0),
    asset               text        NOT NULL,
    state               text        NOT NULL,           -- AWAITING_SIGNATURE | SUBMITTED | CONFIRMED | FAILED | EXPIRED
    circle_tx_id        text,
    tx_hash             text,
    chat_id             uuid,
    origin              text        NOT NULL,           -- APP | ASHA
    proposal_id         uuid,
    failure_reason      text,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    version             bigint      NOT NULL DEFAULT 0  -- only for read-modify-write edits; states move by the transition guard
);
CREATE UNIQUE INDEX transfers_idempotency_key ON wallet.transfers (sender_id, idempotency_key);
CREATE INDEX transfers_open_idx ON wallet.transfers (state, created_at)
    WHERE state IN ('AWAITING_SIGNATURE', 'SUBMITTED');                      -- ExpireUnsignedTransfers, StuckTransfers
-- V9__staff_reports (2026-11-08), WalletReports on the ops gateway:
CREATE INDEX transfers_newest_idx ON wallet.transfers (created_at DESC, transfer_id DESC);
CREATE INDEX transfers_confirmed_idx ON wallet.transfers (created_at DESC, transfer_id DESC) WHERE state = 'CONFIRMED';
CREATE INDEX transfers_sender_idx ON wallet.transfers (sender_id, created_at DESC, transfer_id DESC);
CREATE INDEX transfers_recipient_idx ON wallet.transfers (recipient_id, created_at DESC, transfer_id DESC)
    WHERE recipient_id IS NOT NULL;
CREATE INDEX fee_ledger_collected_idx ON wallet.fee_ledger (holder_id) WHERE state = 'COLLECTED';
CREATE INDEX wallet_owners_groups_newest_idx ON wallet.wallet_owners (created_at DESC, wallet_id DESC)
    WHERE owner_type = 'GROUP';

CREATE TABLE wallet.transactions (                      -- history and statements
    id                   uuid        PRIMARY KEY,       -- OrderedIds
    user_id              uuid        NOT NULL,
    direction            text        NOT NULL,          -- IN | OUT
    state                text        NOT NULL,
    amount_minor         bigint      NOT NULL,
    asset                text        NOT NULL,
    blockchain           text        NOT NULL,
    counterparty_id      uuid,
    counterparty_address text,
    transfer_id          uuid,                          -- set for outgoing transfers prepared here
    circle_tx_id         text,                          -- NULL until Circle reports an outgoing transfer
    tx_hash              text,
    chat_id              uuid,
    origin               text        NOT NULL DEFAULT 'APP',
    occurred_at          timestamptz NOT NULL
);
CREATE INDEX transactions_user_idx ON wallet.transactions (user_id, occurred_at DESC, id DESC);
                                                        -- W6 and W7: a month is a range of occurred_at, paged by keyset
CREATE UNIQUE INDEX transactions_circle_key ON wallet.transactions (circle_tx_id, user_id);
                                                        -- a webhook finds the rows it updates; a repeated inbound one inserts nothing
CREATE UNIQUE INDEX transactions_transfer_key ON wallet.transactions (transfer_id) WHERE transfer_id IS NOT NULL;
CREATE INDEX transactions_occurred_idx ON wallet.transactions (occurred_at);   -- ReconcileWallets: the day's activity

CREATE TABLE wallet.payment_holds (
    user_id    uuid        PRIMARY KEY,
    reason     text        NOT NULL,                    -- VAULT_OPENED (24 h, built 2026-11-11) | RELINKED (48 h, WS4)
    expires_at timestamptz NOT NULL                     -- the end of the hold
);

CREATE TABLE wallet.realtime (user_id, seq, frame, sent_at);  -- the same shape as users' realtime: daily partitions, 7 days
CREATE TABLE wallet.outbox (…);                         -- the same shape as identity's outbox: daily partitions, 7 days
```

| Table | Expiry | How the race is settled |
| --- | --- | --- |
| `circle_users` | — | W2 inserts with `insertIgnore` on the primary key and reads the winner's row in the same transaction, so two taps share one Circle user id |
| `wallets` | — | A wallet Circle reports is inserted with `insertIgnore` (primary key, `wallets_user_chain_key`, `wallets_address_key`) together with its `WalletCreated` outbox row; only the insert that lands writes and publishes the event, however many reads see the new wallet at once |
| `transfers` | — | W4 inserts with `insertIgnore` on `(sender_id, idempotency_key)`, before asking Circle; `insertedCount = 0` returns the transfer already prepared for that key. A state moves only by a **transition guard**: `UPDATE … SET state = :next WHERE transfer_id = ? AND state IN (<allowed predecessors of :next>) RETURNING …`; 0 rows means the transfer is already past that state, so a late or repeated webhook changes nothing |
| `transactions` | — (kept for the retention period) | An inbound webhook inserts the `IN` row with `insertIgnore` on `(circle_tx_id, user_id)`, so a repeated webhook adds nothing. `state` moves by the same transition guard as transfers (`WHERE id = ? AND state IN (…)`) |
| `payment_holds` | `expires_at`, purged by `wallet.purge-expired` | — |
| `realtime`, `outbox` | Daily partitions, 7 days | — |

Every read of `payment_holds` filters `expires_at > now()`.

A payment between two Circaso users writes two `transactions` rows: the sender's `OUT`, created when the transfer is prepared and updated from `transactions.outbound`, and the recipient's `IN`, created from `transactions.inbound` (the recipient is found through `wallets_address_key`). Payments from outside addresses only have the `IN` row. The transfer, the `OUT` row and the outbox row for an event are written in one transaction.

**Redis (`wal:` prefix)**

| Key | Value | Expiry | Purpose |
| --- | --- | --- | --- |
| `wal:balance:{circleWalletId}` | JSON list of the chain's holdings (symbol, token address, decimals, US dollar peg, amount in minor units as a string) | 15 s, cleared on any webhook for the wallet | W1 without calling Circle on every open; the deletion guard never reads it |
| `wal:adding:{userId}` | hash: field per chain being added (W12) | 1 h from the last add (a challenge's session lasts 60 min) | Only tells W1 and W12's list when to poll Circle's wallet list, so the new chain shows as soon as Circle has it; a field goes when its wallet is recorded. W12's add never relies on it: it reads Circle every time |
| `wal:sent:{userId}:{date}` | USDC minor units prepared today (UTC) | 2 days | Daily limit: W4 reserves a transfer's amount (`INCRBY`, given back at once if it passes the limit). A transfer's amount is given back **exactly once**: on `FAILED` from an open state (`AWAITING_SIGNATURE`, `SUBMITTED`: a refusal at prepare or Circle's update), or on `EXPIRED` by WS4's job; `FAILED` from `EXPIRED` gives nothing back. An `EXPIRED` → `SUBMITTED`/`CONFIRMED` move takes the amount again (WS4) |
| `wal:remind:{from}:{to}` | `1` | 24 h | W10 once a day per pair (`SET NX`) |
| `wal:seq:{userId}` | counter | 8 days, renewed on use | Next realtime seq for wallet frames |
| `wal:active` | hash: field per user id, value the epoch ms of their last W1 read or W3 session | the active window (30 min) from the last write; stale fields dropped by the job | Who `wallet.reconcile-active` checks at Circle; recording it never fails W1 or W3 |
| `wal:stuck:{transferId}` | `1` | 2 days | `wallet.stuck-transfers` reports a transfer stuck after an hour once (`SET NX`) |

**Scheduled jobs** (Architecture → Scheduled jobs)

| Job (scheduler name) | Every | Does |
| --- | --- | --- |
| `ExpireUnsignedTransfers` (`wallet.expire-unsigned`) | 1 min | `AWAITING_SIGNATURE` older than 15 min → `EXPIRED` through the transition guard, with its `OUT` row; the amount goes back to `wal:sent` and the sender gets `transfer.updated`. No event. Circle's later `SUBMITTED`/`CONFIRMED` still applies and takes the amount again |
| `StuckTransfers` (`wallet.stuck-transfers`) | 1 min (`WALLET_JOBS_STUCK_INTERVAL_SECONDS`; 5 min is enough in production) | `SUBMITTED` older than 30 s (`WALLET_JOBS_STUCK_AFTER_SECONDS`) and younger than 24 h: read the transaction from Circle (`StablecoinCustody.transaction`) and apply it through the webhook's own path; still stuck an hour after it was prepared → WARN once (`wal:stuck`). Telling the sender it's taking longer waits for a frame (Open questions) |
| `ReconcileWallets`, light pass (`wallet.reconcile-active`) | 2 min (`WALLET_JOBS_RECONCILE_INTERVAL_SECONDS`) | Users active in the last 30 min (a W1 read or W3 session in `wal:active`, or a `transactions` row on either side): list their Circle transactions of the last hour (`StablecoinCustody.transactions`) and apply each through the webhook's own path, so a lost inbound inserts the `IN` row and sends `payment.received` within minutes |
| `SettleSplitPayments` (`wallet.unsettled-splits`) | 2 min (`WALLET_JOBS_SPLIT_INTERVAL_SECONDS`) | Split payments (a fee leg) no Circle transaction has moved yet (`AWAITING_SIGNATURE` or `EXPIRED`, `circle_tx_id` null, `transfers_unsettled_split_idx`), prepared 2 min (`_SPLIT_AFTER_SECONDS`) to 3 days (`_SPLIT_MAX_AGE_MINUTES`) ago: list the sender's Circle transactions since then and apply each contract execution of that wallet through the webhook's own path, which matches it by its legs (2026-11-05) |
| `ReconcileWallets`, daily pass (`wallet.reconcile-daily`) | daily | For users with a `transactions` row that day, compare Circle's transaction list (last 26 h) with ours the same way and fill or correct missing rows (a lost webhook) |

Every job applies what Circle says through the one path the webhook takes (`CustodyUpdates`: `OutgoingUpdates` by `refId`, `IncomingUpdates` by wallet), so the transfer, its rows, its event, the frames, the push and the chat's payment card end the same whichever came first; the transition guard and the unique keys make the second one change nothing. Each run is bounded (`WALLET_JOBS_TRANSFER_BATCH`, `_ACTIVE_BATCH`, `_DAILY_BATCH`, `_TRANSACTIONS_PER_USER`); the first time Circle can't be reached a run stops and the job skips its next 1, 2, 4 … 16 runs.

## Events

**Consumed**

| Stream (group `wallet`) | Event | What wallet does |
| --- | --- | --- |
| `events:identity` | `identity.PinVaultOpened` | Places a `payment_holds` row, reason `VAULT_OPENED`, until the event's `occurredAt` + 24 h (built 2026-11-11). Insert, or for a person already on hold `UPDATE … WHERE expires_at < :until`: a hold only gets longer, so replays and late deliveries are harmless |
| `events:identity` | `identity.AccountRelinked` | Writes a 48-hour `payment_holds` row, if the hold is kept (Open questions) |
| `events:identity` | `identity.AccountStatusChanged` | Suspended or blocked: W4 refuses; wallets aren't frozen at Circle, which we can't do for user-controlled wallets |
| `events:identity` | `identity.AccountDeleted` | Deletion only happens once the guard has seen an empty wallet; marks the wallet `CLOSED` and keeps transaction records for the retention period (Open questions) |

**From Circle** (through `CustodyNotifications`, not a stream): an outgoing update finds its transfer by `refId` and moves it and its `OUT` row through the transition guard, writing `TransferConfirmed` or `TransferFailed` to the outbox in the same transaction; only the update that moves it publishes and sends `transfer.updated`. An update whose wallet isn't the transfer's sending wallet is not applied (a WARN names the transfer and the wallet). An outgoing transaction without a `refId` of ours is recorded as an `OUT` row only. **A split payment's batch** (an outgoing `CONTRACT_EXECUTION`: no token, no amount) carries no `refId`: Circle doesn't keep the one we send with a user's contract execution (2026-11-05, a real payment stayed "Sending"). It finds its transfer by Circle's transaction id once an earlier update stored it (`transfers_circle_tx_idx`), else by its legs (`SplitPayments`): `StablecoinCustody.chainTransaction` lists Circle's records of the same `txHash` across all wallets with the API key, and a transfer of the sending wallet not yet moved by Circle matches when its fee leg (fee address, fee) is among the inbound records from the sender's address and its payee leg is too (or the payee address has no Circle record: an outside address); of several, the newest, with a WARN. Then it moves exactly as a plain transfer's update. An execution that matches nothing (no `txHash` yet, or any other contract call) is ignored, never an `OUT` row; `wallet.unsettled-splits` catches what the webhook missed. Notifications about Circaso's developer-controlled wallets (`custodyType: DEVELOPER`, the fee wallets) are acknowledged and ignored. A notification integrations can't read (no id or type) is acknowledged (200) with a WARN naming its fields and which ones were present, never values: Circle retrying it changes nothing. An incoming update finds the receiving wallet by Circle's wallet id, inserts the recipient's `IN` row once per `(circle_tx_id, user_id)` (the sender is named when the source address is a Circaso wallet, `wallets_address_key`) and moves it by the guard; `payment.received` goes out once, when it is `CONFIRMED`. A wallet we haven't recorded yet is first looked up at Circle by its user (which records it and sends `wallet.ready`); a wallet that isn't ours is acknowledged with a WARN. Every update clears that wallet's cached balance. Updates are ordered by meaning (the guard), not by `updatedAt`.

**Published** (stream `events:wallet`)

| Event | `data` | Consumers |
| --- | --- | --- |
| `wallet.WalletCreated` v1 | `userId`, `blockchain` | gateway (frames). One per chain: the first when the wallet turns `ACTIVE`, then one for each chain added (W12) |
| `wallet.TransferConfirmed` v1 | `transferId`, `senderId`, `recipientId?`, `blockchain`, `amount { asset, amountMinor, amount }` (strings), `origin`, `proposalId?`, `rampOrderId?` (2026-11-23) | assistant (outcome of a proposal), chama, spaces, ramp (the off-ramp: a transfer naming a ramp order), auditor |
| `wallet.TransferFailed` v1 | `transferId`, `senderId`, `reason` (Circle's, `FAILED`, or the wallet code when Circle refused at prepare) | assistant, auditor. Exactly once for every transfer that ends `FAILED`, including a refusal at prepare |

**Realtime frames** (module `wallet`)

| Type | `data` | Goes to | Push if offline |
| --- | --- | --- | --- |
| `transfer.updated` | `transferId`, `state`, `blockchain`, `amount`, `txHash?`, `failureReason?` | The sender, each time a transfer moves | Yes on `CONFIRMED` and `FAILED`: "Payment sent" / "Payment failed" |
| `payment.received` | `transactionId`, `blockchain`, `amount`, `fromUserId?`, `fromName?` | The recipient, once the money is confirmed on chain | Yes: "Amina sent you money" ("You received money" from an outside address; no amount on the lock screen) |
| `wallet.ready` | `blockchain` | The user, when the wallet turns `ACTIVE` (its first chain only) | No |
| `setup.requested` | `fromUserId`, `fromName` | A contact someone wants to pay (W10) | Yes: "Amina wants to send you money. Set up your wallet" |

Frame classes are in `wallet:api` (`WalletFrames`), so the gateway words the pushes typed; amounts are `{ asset, amountMinor, amount }` strings.

Wallet implements `RealtimeReplay` with its `realtime` table, as users does.

## Error codes

| Code | Kind → status | When |
| --- | --- | --- |
| `wallet.not_found` | NOT_FOUND → 404 | The user has no wallet yet |
| `wallet.already_exists` | CONFLICT → 409 | W2 when the wallet is already active |
| `wallet.not_ready` | CONFLICT → 409 | The wallet is still being set up |
| `wallet.not_on_chain` | CONFLICT → 409 | W4 on a chain the wallet isn't on (or isn't active on): add it first (W12) |
| `wallet.ramp_order_funded` | CONFLICT → 409 | W4 naming a ramp order another transfer (not `FAILED`) already funds (2026-11-23) |
| `wallet.ramp_order_mismatch` | CONFLICT → 409 | W4 or W17 naming an order that is nobody's or somebody else's, or a payment partner's order without being exactly its payment while it waits (2026-12-31) |
| `wallet.account_restricted` | FORBIDDEN → 403 | W4 from an account that isn't `ACTIVE` (suspended, blocked, being deleted) |
| `wallet.on_hold` | FORBIDDEN → 403 | Outgoing payments are paused (`payment_holds`): 24 h after the PIN Vault was opened, or after a support restore; W1's `hold.until` says when they resume |
| `wallet.amount_invalid` | INVALID → 400 | Zero, negative, more decimals than the asset has, `amountMinor` and `amount` that disagree, or an asset not offered on the chain |
| `wallet.insufficient_funds` | INVALID → 400 | Balance below the amount |
| `wallet.limit_exceeded` | INVALID → 400 | Over the per-payment or daily limit |
| `wallet.recipient_no_wallet` | CONFLICT → 409 | The contact hasn't set up a wallet |
| `wallet.recipient_not_on_chain` | CONFLICT → 409 | The contact has a wallet, but can't receive on the transfer's chain (not on it, or the chain is retired); also one of our wallets on a retired chain paid by address |
| `wallet.address_invalid` | INVALID → 400 | Not a valid address on the transfer's chain |
| `wallet.pin_locked` | INVALID → 400 | Circle locked PIN entry after wrong tries |
| `wallet.self_transfer` | INVALID → 400 | Paying your own wallet |
| `wallet.transfer_not_found` | NOT_FOUND → 404 | No such transfer, or not this user's |
| `wallet.chain_unsupported` | INVALID → 400 | A blockchain that isn't in the supported list (W4, W9, W11, W12), or W12 adding a chain retired from receiving |
| `wallet.funds_remaining` | CONFLICT → 409 | `DeletionGuard`: the US dollar stablecoins (USDC) the wallet holds, added up over every chain, come to 0.01 or more, or it holds any amount of another asset. Reaches the app as is (decision 2026-10-28) |
| `wallet.support_account_has_no_wallet` | FORBIDDEN → 403 | W2, W12, W13 for a Circaso support account, and W4, W9, W10 with one on either side (decision 2026-10-31) |
| `wallet.network_unavailable` | FORBIDDEN → 403 | The network in `X-Wallet-Network` isn't one this person may use now (off, in preview for staff, no custody key, or a testnet that was never theirs) |
| `wallet.network_settings_invalid` / `wallet.network_settings_changed` | INVALID → 400 / CONFLICT → 409 | Staff's change to a network's settings breaks a rule (the field is named), or was built on a stale version |
| `wallet.custody_unavailable` | UPSTREAM → 502 | Circle is down or the circuit is open; also the `DeletionGuard` when a wallet sits on a chain that is unconfigured (never done while funds are on it; its balance can't be read, so deletion is refused; a WARN names the chain and Circle's wallet id) |

## Networks (decision 2026-11-18)

One server talks to Circle's **testnet** and **mainnet** accounts side by side. Everything about money carries `network` (`MAINNET` | `TESTNET`, `shared.Network`); mainnet is a separate Circle user per holder (a new wallet, a new PIN). Everything above this section describes one network: read "the wallet" as "the wallet on the request's network". Decisions and reasons: decisions.md, 2026-11-18.

**How the network reaches the code.** It is a coroutine context element, `WalletNetwork` (`shared`), read with `currentNetwork()`; with none set, work is for the testnet. It is set at every way in:

| Way in | Sets it from |
| --- | --- |
| App and agent routes | `authenticateOnNetwork(scope) { }` (`shared-web`): `X-Wallet-Network` through the wallet's `WalletNetworkGate` (`NetworkAccess`), which the gateway puts on the application. Used by every wallet controller, chama's, identity's PIN Vault, and Asha's chat (her agent tools pass the header on) |
| Jobs | `WalletJobsService.onEachNetwork`: each job once per network custody can reach |
| Circle webhooks | The account: `/v1/hooks/circle` is testnet, `/v1/hooks/circle-mainnet` mainnet; `WalletCustodyNotifications` falls back to the update's chain |
| Events | `PinVaultOpened.network`; chama reads a transfer event's chain |
| Staff reads | `networkFiltered { }` on the ops routes: `?network=`; none means both (`networkFilter()` is null) |
| `DeletionGuard` | Both networks, the first refusal wins |

Repositories read it: `circle_users`, `wallets`, `wallet_owners`, `payment_holds`, a holder's `transactions`, `spentSince`, `lockHolder` and the jobs' lists are all filtered by it. Redis keys about a holder carry it on mainnet only (`wal:mainnet:adding:{userId}`, `…:active`, `…:setup:{holder}`, `…:setups`, `…:setupcheck:{holder}`, `…:remind:{from}:{to}`; testnet keys are unchanged). `StablecoinCustody` is `NetworkCustody` (integrations): one custody per network, each with its own API key, client (`circle`, `circle-mainnet`), user-token cache and webhook; `custody.chains()` is the network's chain list (`supported` is the testnet's, kept for old callers).

**Who may use a network** (`NetworkAccess`). Mainnet: `ON` → everyone; `PREVIEW` → people with a mainnet row; `OFF`, or no `CIRCLE_MAINNET_API_KEY` → nobody. Testnet: `ON` → people with a testnet row, and everyone while mainnet isn't `ON`; `PREVIEW` → people with a row. A request names its network in `X-Wallet-Network`; one it may not use is `wallet.network_unavailable` (403), a value that is no network `request.malformed`. No header: testnet if usable, else mainnet if usable, else testnet. Starting a testnet wallet before mainnet is `ON` writes an `AUTO` row.

**W20 `GET /wallet/networks`** (`ListNetworks`, scope `app`, outside the network group): `{ networks: [ { network, walletStatus } ], default }`, only the usable ones, mainnet first; `default` is mainnet when usable.

**Data (V12__networks.sql).**

```sql
CREATE FUNCTION wallet.network_of(blockchain text) RETURNS text IMMUTABLE;   -- suffix SEPOLIA|AMOY|DEVNET|FUJI|TESTNET → TESTNET
-- circle_users: + network (default TESTNET), PRIMARY KEY (user_id, network)
-- wallets, transfers, transactions, fee_quotes, fee_ledger: + network GENERATED ALWAYS AS (wallet.network_of(blockchain)) STORED
-- wallet_owners: + network; wallet_owners_chat_key and _space_key on (…, network)
-- payment_holds: + network, PRIMARY KEY (user_id, network)
-- limit_rules, fee_rules: + network NULL (null: both networks)
CREATE TABLE wallet.network_access (user_id, network, source GRANDFATHERED|ADMIN|AUTO, granted_by, reason, created_at, PRIMARY KEY (user_id, network));
CREATE TABLE wallet.network_settings (network PRIMARY KEY, state OFF|PREVIEW|ON, app_id, default_chain, version, updated_by, updated_at);
CREATE TABLE wallet.network_chains (blockchain PRIMARY KEY, network, position, enabled, receive_enabled, account_type SCA|EOA);
CREATE TABLE wallet.network_assets (blockchain, position, symbol, token_address, decimals, usd_pegged, PRIMARY KEY (blockchain, position));
CREATE TABLE wallet.chain_fees (blockchain PRIMARY KEY, network GENERATED, fee_address, native_usd, updated_at);
```

V12 backfills `network_access` with a `GRANDFATHERED` testnet row for every person with a Circle user of their own and every group wallet's signer. Chama's V5 and identity's V9 add `network` to `goals`, `group_settings` (both keyed by chat and network), `contributions`, `requests`, `direct_payouts` and `pin_vaults` (keyed by user and network).

**Settings** (`Networks`). The environment holds keys and secrets only: `CIRCLE_API_KEY`, `CIRCLE_MAINNET_API_KEY` (absent: mainnet unavailable, the server still starts). The state, app id, default chain, chains, assets, account types, receive switches and fee addresses are the tables above; the fee wallets' own secrets (`CIRCLE_ENTITY_SECRET`, `CIRCLE_MAINNET_ENTITY_SECRET`) are read by the ops process only (Fee wallets, below). A network with no row is seeded once from `CustodySeeds` (integrations: the built-in chains, mainnet `BASE` (default), `MATIC`, `ETH`, `SOL` with USDC, merged with the old `INTEGRATIONS_CUSTODY_*` variables and `INTEGRATIONS_CUSTODY_MAINNET_APP_ID`) and `WALLET_FEES_CHAIN_<CHAIN>_ADDRESS` / `_NATIVE_USD`; testnet starts `ON`, mainnet `OFF`. After that the tables win. They are read at most every 10 seconds per process; custody reads them through `CustodySetups`, the fees through `StoredFees` (`FeeConfig`). The `INTEGRATIONS_CUSTODY_*` table earlier in this document now describes the testnet's seed only.

**Staff contract `NetworkAdmin`** (ops only): `access(userId)`, `setAccess(userId, network, enabled, by, reason)`, `settings()`, `updateSettings(settings, by)`. An update runs in one transaction under a lock on the network's row; refused with `wallet.network_settings_invalid` (400, field and problem) unless every chain belongs to the network and is named once, account types are `SCA`/`EOA` (Solana `EOA`), an enabled chain has an asset, the default chain is enabled and receiving, every chain a wallet is on is still there and enabled, and a network that isn't `OFF` has its app id; `wallet.network_settings_changed` (409) when the version sent is stale. `WalletReports` reads take `network` (null: both); rows carry it, a report's series has one row per period per network, and `byNetwork` has the totals.

## Fee wallets (decision 2026-11-18, built 2026-11-19)

Circaso's fee wallet is a Circle **developer-controlled** wallet: an externally owned account (EOA) Circle signs for with Circaso's **entity secret**, no person and no PIN. One per network, at the **same address on every enabled chain that can carry a fee** (EVM chains; never `SOL*`), in the wallet set `Circaso fees`, every wallet under the `refId` `circaso-fees`. The address fees are charged to is still `wallet.chain_fees.fee_address` (`FeeConfig.feeAddress`, in force within 10 s on both servers; null: no fee on that chain); the tables below say which Circle wallet is behind it.

**Only the ops process holds the entity secrets.** `CIRCLE_ENTITY_SECRET` (testnet; may be absent) and `CIRCLE_MAINNET_ENTITY_SECRET` are read by integrations' `treasuryModule`, which `OpsMain` loads and the app's `serve` never does. The app's processes have no `TreasuryCustody` bound, never ask for those secrets (`TreasuryModuleTest`), and start and behave exactly as before with or without them. Fee collection is unchanged: a payment's fee leg goes to `chain_fees.fee_address`, signed by the payer.

**Contract `TreasuryCustody`** (`integrations:api`, bound by `CircleTreasury`): `access(network)` = `NO_ACCOUNT` (no API key), `READ_ONLY` (key, no entity secret) or `FULL`; `createWalletSet`, `createWallets`, `deriveWallet`, `findWallets`, `balances`, `estimateTransfer`, `send`, `transaction`. Each call names its network. Circle's endpoints, checked against developers.circle.com on 2026-11-19:

| Call | Endpoint | Needs the entity secret |
| --- | --- | --- |
| entity public key | `GET /v1/w3s/config/entity/publicKey` → `data.publicKey` (PEM), kept an hour | no |
| create wallet set | `POST /v1/w3s/developer/walletSets` `{idempotencyKey, entitySecretCiphertext, name}` → `data.walletSet.id` | yes |
| create wallets | `POST /v1/w3s/developer/wallets` `{idempotencyKey, entitySecretCiphertext, walletSetId, blockchains, count, accountType, metadata[{name, refId}]}` → `data.wallets[]` | yes |
| derive on another chain | `PUT /v1/w3s/developer/wallets/{id}/blockchains/{blockchain}` `{metadata}` → `data.wallet` (EVM only; 200 when it exists) | no |
| list wallets | `GET /v1/w3s/wallets?address=&blockchain=&refId=&pageSize=50` → `data.wallets[]` (`custodyType` `DEVELOPER` are ours) | no |
| balances | `GET /v1/w3s/wallets/{id}/balances` → `data.tokenBalances[]` (decimal strings, `token.isNative`) | no |
| estimate a transfer's fee | `POST /v1/w3s/transactions/transfer/estimateFee` `{walletId, tokenId, amounts, destinationAddress}` → `data.medium.networkFee` (native coin) | no |
| transfer | `POST /v1/w3s/developer/transactions/transfer` `{idempotencyKey, entitySecretCiphertext, walletId, tokenId, amounts[decimal], destinationAddress, feeLevel: MEDIUM, refId}` → `data.{id, state}` | yes |
| transaction | `GET /v1/w3s/transactions/{id}` → `data.transaction` (`state`, `txHash`, `errorReason`) | no |

The **entity secret ciphertext** (`EntitySecret`): the 32 secret bytes (64 hex characters in the environment) encrypted with the account's entity public key, RSA-OAEP with SHA-256 for both the OAEP hash and MGF1 and no label, base64 (Circle's `w3s-entity-secret-sample-code`), with the JDK's own `Cipher`: no new dependency. A new one is made for every request (Circle refuses a ciphertext it has seen), so a body carrying one is sent **without** the `Idempotency-Key` header and the shared HTTP client never repeats it after a timeout; what makes a repeat safe is Circle's idempotency key in the body. The secret, the ciphertext and the API key are never logged; a refusal keeps Circle's HTTP status and error code only (`TreasuryRefusal`).

**Created at start-up** (`FeeWalletSetup`, the ops process's `OpsJob` `wallet.fee-wallets`: once as the process starts, then every 10 minutes, under the scheduler's Redis lock). Per network:

1. **Import, never replace.** A chain whose `chain_fees.fee_address` is already set (the testnet's, seeded from `WALLET_FEES_CHAIN_<CHAIN>_ADDRESS`) keeps it. Its wallet is looked up at Circle by that address (as stored, then lower case, then among the wallets under our `refId`) and its id recorded (`IMPORTED`). Not found: the address stays, fees keep being collected, and the row is `ADDRESS_ONLY` (no balance, no withdrawals), tried again on the next run.
2. **Create what is missing.** A chain with no address gets a wallet: derived from a fee wallet the network already has (same address); else adopted from wallets Circle already has under `refId` `circaso-fees` (the database was restored, or a server stopped between Circle's answer and the insert); else created: the wallet set, one EOA wallet on the default chain, then derived on the others. The row and `chain_fees.fee_address` are written in one transaction, the address **only where the chain had none**. An address cleared by hand afterwards is not put back.
3. **Idempotent and safe on two servers**: a chain's row is its primary key; nothing is created that a row or Circle already shows; every creation carries the same idempotency key each time (`FeeChains.creationKey(network, step)`, a SHA-256 of the step shaped as a version-4 UUID), so a repeat gets Circle's first answer; deriving is idempotent at Circle; the wallet set id is stored the moment it is made. A chain enabled later gets its wallet on the next run.
4. **It never stops the server.** The outcome is the network's row: `READY` (every fee-carrying chain has an address), `NOT_CREATED` (some has none and nothing failed: no API key, no entity secret, custody isn't Circle) or `FAILED` (a creation was tried and Circle refused or was down), with a `reason` that names what is missing (the secret's name, never a value) or Circle's status and code. A `READY` network without the secret says withdrawals aren't available.

**Destinations** (`FeeDestinations`): one address on one fee-carrying chain, with a label, added by an ADMIN. Checked: the chain is one of the network's, the address is an EVM address and valid there by the wallet's own check (`StablecoinCustody.validateAddress`, W11's), it isn't one of Circaso's fee wallets on any chain of either network (`fees.destination_is_fee_wallet`), and it isn't already a live destination on that chain (`fees.destination_exists`). It can be withdrawn to only from `usableAt` = `createdAt` + the delay, `fee_wallet_settings.destination_delay_hours` (24; a database setting, read-only in the API). Removing keeps the row (`removed_at`): withdrawals name it. Adding it again starts the delay again.

**Withdrawals** (`FeeWithdrawals`), `PENDING → SENT → CONFIRMED | FAILED` (`WithdrawalState.mayBecome`; nothing else moves):

- Checked first, in this order: the network can sign and the chain's wallet has a Circle id (`fees.withdrawals_unavailable`, saying which is missing); the destination is live, on that chain, past `usableAt` (`fees.destination_not_ready`) and not a fee wallet; the coin is the chain's own or one offered on the chain, matched by its contract, never by its name (`fees.asset_unsupported`); the wallet holds the amount after the open withdrawals of the same coin (`fees.insufficient_balance`); and it holds enough of the chain's own coin for the network fee (`fees.insufficient_gas`): Circle's estimate rounded up to the wei, or when Circle refuses to estimate, `FeeChains.gasFloor` (0.005 ETH on Ethereum, 0.05 POL, 0.005 AVAX, 0.0002 ETH on the rollups). An EOA pays its own gas: Gas Station doesn't cover it.
- The row is inserted `PENDING` with `circle_key`, the idempotency key every attempt carries. Circle accepts: `SENT` with Circle's transaction id. Circle refuses: `FAILED`, and staff get `fees.withdrawal_refused`. Circle unreachable or its answer unreadable: it **stays `PENDING`** (Circle may have it) and the job sends it again with the same key until Circle says which. A row can't be `SENT` or `CONFIRMED` without `circle_tx_id` (a `CHECK`), so a failed call never looks sent.
- The ops process's `OpsJob` `wallet.fee-withdrawals` (every 15 s): re-sends a `PENDING` one after 2 minutes, reads each `SENT` one (`GET /transactions/{id}`), records `tx_hash` as soon as Circle has it, and moves it to `CONFIRMED` (Circle's `CONFIRMED`/`COMPLETE`) or `FAILED` (`FAILED`/`DENIED`/`CANCELLED`, with `errorReason`).
- The same `Idempotency-Key` from the same staff member is the same withdrawal (`UNIQUE (requested_by, idempotency_key)`).
- Amounts are minor units (`BigInteger`, `numeric(78,0)`) end to end; the one decimal string is made exactly at Circle's door (`BigDecimal(minor, decimals)`), never through a floating-point number.

**Circle's webhook.** A developer-controlled wallet's transactions arrive on the same webhook as the users'. `CustodyUpdates` drops every update of a developer wallet (`custodyType: DEVELOPER`: the fee legs arriving in the fee wallet, and its withdrawals), and, for a body that leaves `custodyType` out, an outgoing transfer whose `refId` starts `circaso-fee-withdrawal:` or whose source is the chain's fee address. So a fee wallet's transfers are never anyone's payment and never an "unknown wallet" warning; withdrawals are followed by polling only. A withdrawal that lands in a person's Circaso wallet is that person's ordinary incoming payment.

**Staff contract `FeeWalletAdmin`** (ops only): `wallets(network)` (status, reason, each chain's address with `balances`, `nativeBalance`, `balancesKnown`, `withdrawable`, `unavailableReason`, read from Circle on each call, and `destinationDelayHours`), `destinations(network?)`, `destination(id)`, `addDestination`, `removeDestination`, `withdrawals(network?, cursor, limit)` (newest first; the cursor is the last id), `withdraw`.

```sql
CREATE TABLE wallet.fee_wallet_networks (network PRIMARY KEY, wallet_set_id, status READY|NOT_CREATED|FAILED, reason, updated_at);
CREATE TABLE wallet.fee_wallets (blockchain PRIMARY KEY, network GENERATED, address, circle_wallet_id UNIQUE NULL, wallet_set_id, origin CREATED|IMPORTED|ADDRESS_ONLY, created_at, updated_at);
CREATE TABLE wallet.fee_destinations (destination_id PRIMARY KEY, blockchain, network GENERATED, address, label, created_by, created_by_email, created_at, removed_at, removed_by);  -- UNIQUE (blockchain, address) WHERE removed_at IS NULL
CREATE TABLE wallet.fee_withdrawals (withdrawal_id PRIMARY KEY, blockchain, network GENERATED, asset, token_address, decimals, amount_minor numeric(78,0), destination_id, destination_address, destination_label, circle_wallet_id, token_id, circle_key UNIQUE, state, circle_tx_id, tx_hash, failure_reason, reason, requested_by, requested_by_email, idempotency_key, created_at, updated_at);  -- UNIQUE (requested_by, idempotency_key)
CREATE TABLE wallet.fee_wallet_settings (id = 1, destination_delay_hours DEFAULT 24, updated_at);
```

Error codes (`FeeWalletError`): `fees.invalid` (400, field and problem), `fees.destination_is_fee_wallet`, `fees.asset_unsupported` (400), `fees.destination_not_found` (404), `fees.destination_exists`, `fees.destination_not_ready`, `fees.insufficient_balance`, `fees.insufficient_gas`, `fees.withdrawals_unavailable`, `fees.withdrawal_refused` (409), `fees.custody_unavailable` (502).

## Not in v1

Chama treasuries (a group-owned wallet needs multi-party approval, which user-controlled wallets don't give us directly); payment requests and splitting a bill; recurring payments; cash in and cash out through M-PESA (`MobileMoney`); sending assets other than USDC.

## Exchange rates

Rates come from an `ExchangeRates` contract in `integrations` (`INTEGRATIONS_RATES_PROVIDER` = log | fake | open-er-api), the real one over `HttpClients.named("exchangerate")` calling `GET https://open.er-api.com/v6/latest/USD` once a day: the whole table is cached in Redis until the source's `time_next_update_utc`, so a balance read never waits on the source. When the source is down the last table is used while it is under 48 hours old, then the fiat part is left out. The wallet module only calls the contract.

As built (WS2): `ExchangeRates.usdRate(currency)` returns the rate or null, never an error. `OpenErApiRates` keeps the table under `fx:usd` (integrations' own Redis prefix) for 48 hours from its publication and refetches once `time_next_update_unix` has passed; after a failed fetch it doesn't ask the source again for 5 minutes (`fx:usd:failed`). Only US dollar stablecoins (`usdPegged` assets) get a fiat value, at one dollar each.

## Open questions

Decided 2026-10-28 (see decisions.md): a transfer names its chain; amounts are strings across the wallet; the deletion threshold is summed over every chain; a chain is retired with its receive switch, never removed while funded; W12's Circle key comes from user, chain and hour; `wallet.funds_remaining` is the deletion code the app sees; balances can be shown in the person's fiat currency (by country of origin, passed by the app) from an open exchange-rate source; the 48-hour payment hold after a support restore stays; a wallet can be on several chains (Base, Polygon, Ethereum and Solana at launch, USDC on each), starting on Base, the user adding others (W12).

- **Telling the sender a payment is taking longer** (`StuckTransfers`, after an hour): no frame or push for it exists yet; until one is decided the job only warns operators and the app keeps showing `SUBMITTED` (`TODO(decision: …)` in `CheckStuckTransfers`).

These also go into `decisions.md`.

- **Removing a chain.** Not offered in v1 (decision 2026-10-28). Whether a user can take a chain off the wallet (and what happens to anything still on it), or only hide it. (An operator retiring a chain is decided: the receive switch, above.)
- **Crypto price source.** Assets that aren't US dollar stablecoins have no price; their fiat value is left out and the total says `partial`. Which source prices them, if any.
- **Dust threshold for other assets.** The deletion guard ignores less than 0.01 of US dollar stablecoins summed over every chain, but refuses any amount of another asset. A threshold per asset?
- **Transactions in other assets.** `CustodyTransaction.amount` is `Money` (the `Asset` enum, USDC); a transaction in another offered asset isn't translated yet. Decide with the first non-USDC asset (WS3/WS4 record USDC only).
- **Chain.** Decided 2026-10-28: Base (default), Polygon, Ethereum and Solana. Still proposed: SCA accounts and Gas Station on the EVM chains; Solana EOA with Gas Station as fee payer; Arc (Circle's chain, USDC as gas) once it's on mainnet.
- **Authentication method.** Proposed: PIN with security questions, plus biometrics. Social login or email OTP instead?
- **Who pays gas.** Proposed: Circaso sponsors all gas in v1, with per-wallet daily caps in the Gas Station policy. A small fee on outside transfers later?
- **Limits and KYC.** Per-payment and daily limits for accounts that aren't KYC-verified, and higher ones for verified accounts (identity's `verification`). Linked to Kenya's Virtual Asset Service Providers Act, 2025 and whether Circaso needs a licence for user-controlled wallets: a legal question to settle before money moves in production.
- **Record retention.** How long transaction records are kept after an account is deleted (financial records usually have a statutory minimum; the Data Protection Act question already open).
