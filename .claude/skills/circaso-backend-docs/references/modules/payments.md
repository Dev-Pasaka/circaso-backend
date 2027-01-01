# Payments module

How does a user's USDC become shillings through a company that pays out for us? Schema `payments`, Redis prefix `pay:` (nothing stored yet), stream `events:payments`.

**Status (2026-12-31):** E2 and E3 are built: settings and the switch, the choice of partner, the record of requests that must never be sent twice, people's cash-outs, and the staff routes. No real order has been made. The app's routes are the ramp's. The partner's own identity check is read, and done on its own page (E4, 2027-01-01); no person has been through it. Everything starts `OFF`, with no partner, no orders allowed and an empty preview list.

## Overview

### Owns

- Each network's switch (`OFF`, `PREVIEW`, `ON`), its partners in the order tried, and who may try it in `PREVIEW`.
- Which partner takes a payout.
- One row per create, confirm and cancel sent to a partner, and finding out how it ended.
- The prices given, the cash-out orders and their history, and who agreed to share their details.

It never holds USDC and never signs for it. It knows no partner's name in code.

### Contract (`payments:api`)

- `PaymentOrderId`: one payout. Also the reference the partner echoes.
- `PartnerCashOut`: offer, consent, quote, order, list and cancel, for the ramp's routes.
- `CashOutPolicy` (may this person trade; do they have a merchant's order open) and `CashOutOrderListener` (an order moved): declared here, **bound by the ramp**, looked up when needed. Without a ramp everybody is refused.
- `PaymentsAdmin`: settings, preview list and the partner check, for ops only. `PaymentOrdersAdmin`: the orders, for ops only.
- `PartnerTopUps` (offer, quote, order, prompt, confirm, cancel, M-Pesa code) and `TopUpListener` (**bound by the ramp**): the same for topping up.
- `TopUpOrdersAdmin`: the top-ups, for ops only.
- `PartnerKyc`: may this person top up through this partner for these amounts. For the top-up orders. `PartnerKycScreen`: the person's own screen, for the ramp's R11.
- `PartnerKycPolicy` (do we stand behind this person) and `PartnerKycListener` (their state moved): declared here, **bound by the ramp**, like `CashOutPolicy`. An answer and no detail of the person. Without a ramp nobody is named to a partner.
- `CashOutMoved` and `TopUpMoved` on `events:payments`: ids and state, no amount.

### Integrations used

- `PaymentPartners` and `PaymentPartner`. When integrations binds none, payments behaves as if no partner were offered.
- `PaymentPartnerNotifications`: bound here; a partner's webhook rings it.
- `CustodySetups` and `CustodySeeds`: our USDC contract on each chain.

### Depends on

- `identity:api`: `AccountDirectory` (the number is the account's own), `SignInEmails` (the email for the partner) and `VerifiedPhones` (the number that pays for a top-up).
- `wallet:api`: `Wallets` (the proof of a payment, and the USDC a top-up brought), and `RampSaleDeposits`, bound here as `payments.sale-deposits`.
- It hears `wallet.transfer.confirmed` and `identity.AccountDeleted` as group `payments`.

Ramp calls `payments:api`; payments never depends on ramp.

## Settings

`SettingsBook` keeps the rows for at most 10 seconds. A network without a row is seeded once, closed. If the table can't be read, the last values stay in force; if nothing was ever read, payments are `OFF`.

`PaymentGate.open(userId, network)` is asked before a **new** quote or order: `OFF` refuses everyone, `PREVIEW` lets the list through, `ON` everyone. A refusal is `payments.unavailable`. The switch never stops an order already made: reading back and the doorbell don't look at it.

`orders_allowed` is how many more orders may be made on the network, whatever the state. Each takes one, in the transaction that writes the order, and it isn't given back. At 0 nobody can start, and R1 says so. Taking one doesn't change the row's version, so an order never makes a staff change fail.

**Topping up has its own switch and partners** (2027-01-01): `on_ramp_state` and `on_ramp_partners`, `OFF` and empty until staff open them, with the same preview list. `PaymentGate.openOnRamp(userId, network)` answers as `open` does. A staff change that leaves them out leaves them as they are, so an older admin page can't change them by not knowing them. What is wrong with the partners of one never stops the other from being turned `OFF`. **`ON` needs a partner that can let people in:** one that is available on the network, takes top-ups and has an approved wording (`TopUpWordings`). Otherwise a save that changes the top-up part is `payments.top_up_wording_not_approved`, because `ON` also closes the merchants to everybody. `PREVIEW` and `OFF` are always allowed.

**Turning payments `OFF` is always accepted**, even when a chosen partner is no longer offered. `PREVIEW` and `ON` refuse a partner this server doesn't offer.

**`ON` can't mislead people.** They are told they can cash out only while a partner is offered, orders are allowed and its live limits were just read. Without a partner that has a consent wording, everybody stays with the merchants.

**R1 doesn't wait long for a partner, and a silent one hides nobody.** `LiveLimits` asks all of staff's partners at once and gives them two seconds for routes and limits together, since the same screen also sells USDC. The first in staff's order that has answered counts. For 15 seconds nobody waits again for one that hasn't, or that failed. Its question goes on in the background, one at a time per partner, so one that is only slow is back in its place for the next look. Without any answer Sell is unavailable.

## Choosing a partner

`PartnerChoice.forPayout(network, way, amount)` takes the way a payout must go (`PayoutWay`: the chain the USDC is on, the kind and, for mobile money, the payee's `MobileOperator`) and picks the first partner, in staff's order, that passes all of these:

1. This server offers it, has its keys, and it works on the network.
2. It has a route for exactly that way, from USDC to KES in Kenya. A route whose operator the adapter doesn't know never matches.
3. The route's USDC contract is the one custody's settings name on that chain. EVM addresses are compared without case, others exactly. A difference closes the route and alerts.
4. Its live limits, step included, fit the amount. They are the only limits.

When only the amount stands in the way, the answer is `payments.limit_exceeded` with the live limits of the first such partner. Otherwise it is `payments.partner_unavailable`.

`PartnerReads` keeps routes and limits for 60 seconds in memory. A failed read isn't kept, and an old answer never replaces it.

A price that asks the person for a **one-time code** (Fonbnk's "End-user OTP", which it can turn off for us) is no price: the app has no step for it. The person reads `payments.partner_unavailable`, and staff are alerted with the partner and the network (`PartnerRefusal.ONE_TIME_CODE`). The staff partner check asks for no price, so it only says what the partner lists for a top-up (`topUps.oneTimeCode`): `NOT_LISTED`; `POSSIBLE` (beside the plain prompt, and only a price tells which it is); `REQUIRED` (nothing else is listed); `UNKNOWN`.

A payee is never moved to another operator or the USDC to another chain, even when the amount only fits there. When a partner lists more than one route for the same way, none is used, no later partner is tried, and staff are alerted. The answer is `payments.partner_unavailable`, or `payments.limit_exceeded` when an earlier partner failed only on the amount.

## Requests sent once

Create, confirm and cancel go through `PartnerCalls.once(key, send)` and nothing else.

1. Insert the row (`order_id`, `kind`, `attempt` unique; `attempt` is 0 except for a top-up's prompts) as `SENDING` and **commit**. Whoever finds a row already there gets `AlreadyMade` and sends nothing.
2. Send once.
3. Record the outcome.

The caller gets one of three answers:

- `Replied`: how it ended. Only a create is ever `Refused` here, and that is final.
- `BeingChecked(reason)`: the partner refused a confirmation or cancellation. Not a final no, because the order may have moved on already; it is read back like an unknown one. Show it as being checked.
- `AlreadyMade(call)`: made before, with its whole row.

All three steps run to the end even if the caller goes away. An exception while sending counts as `UNKNOWN`. Never call it inside a transaction.

| Outcome | Means | Settled |
| --- | --- | --- |
| `SENDING` | Claimed, perhaps sent (or the server stopped) | no |
| `UNKNOWN` | It may have been carried out. With a `reason`: a confirmation or cancellation the partner refused, being checked | no |
| `ACCEPTED` | The partner said so, or its order shows it. A `reason` left from a refusal stays | yes |
| `REFUSED` | The partner refused a create (`reason`) | yes |
| `NOT_SENT` | It provably never left. Only a cash-out's confirmation, and a top-up's prompt, confirmation and cancellation, may be claimed again from here, for the same partner order, under a new `call_id` | yes |
| `ABSENT` | The partner has no such order | yes |
| `NEEDS_STAFF` | Reading didn't settle it; a person must look at the partner | yes |

**Job `payments.reconcile-calls`** (app process, every 30 seconds) takes every `UNKNOWN` row and each `SENDING` row older than two minutes, and only reads:

| Kind | Reads | Settles as |
| --- | --- | --- |
| Create | the order by our reference | Found: `ACCEPTED`. None after 10 minutes and two answers: `ABSENT`. Only a real "no such order" counts as an answer. An order with another reference, or none, is never taken: alert |
| Confirm | the order | Deposit taken up (checking, paying out, delayed, completed, refunding, refunded, deposit invalid): `ACCEPTED`. Anything else after 10 minutes, expired and cancelled included: `NEEDS_STAFF` |
| Cancel | the order | No longer awaiting its deposit: `ACCEPTED` (the order may have moved on instead of being cancelled, so its own status decides what follows). Still awaiting, or a status we don't know, after 10 minutes: `NEEDS_STAFF` |

A failed read changes nothing; staff are alerted at 30 minutes, and at once when the partner refuses our keys.

The same job alerts, once per order, on a confirmation still `NOT_SENT` five minutes after its **first** try (`first_claimed_at`): the USDC may already be at the partner.

The orders (`CashOutAnswers`) hear the outcome through `PartnerCallOutcomes` **before** the row is closed, so they may hear it twice, and the second may differ (`ABSENT`, then `ACCEPTED`): the last one stands.

## Cash-out (E3)

The person signs an ordinary W4 from their own wallet to the partner's address. Circaso never holds the USDC, so nothing that has left can be called back or refunded by us.

### Who, and before the first order

`CashOutGate.enter` refuses, in this order: account not active, switch, no partner with a wording, barred, identity not verified (both from `CashOutPolicy`). `CashOutPolicy` throwing is a refusal.

The consent wording lives in one place, `PartnerWordings`, by partner and version. A version is `<partner>-<date>` and belongs to one partner only, so an agreement is recorded for exactly the partner whose wording was on the screen, even if staff changed the order meanwhile; a version nobody offered has is `payments.consent_outdated`. Changing the text means a new version, and everybody agrees again. A partner without a wording is never offered. It names the sign-in email, IP address, country, phone number and wallet address.

The email is `SignInEmails`' (verified only). Without one: `payments.email_unconfirmed`; the app signs the person in once more with I1 and I2, which stores it.

### Price

A Safaricom number of the account's own is checked **before** the partner is asked (`SafaricomNumbers`, by prefix: a number carried over from another network is refused). The price holds a minute at most and never past the partner's own. Fees are the partner's, already inside both amounts, and passed on as they are, each in its own unit. **Both sides of the price must be inside the live limits**, not only the one that was typed: otherwise `payments.limit_exceeded`, with the limits of the side that is outside. The step counts for the typed side only.

### Order

`StartCashOut`, for one quote:

1. The same quote again answers the order it made.
2. Gates, consent, email, wallet address, contract, no other open order here or with a merchant.
3. One transaction: the allowance, then the row as `CREATING`. The unique quote and the unique open place settle two callers.
4. `PartnerCalls.once` sends the create.
5. `PartnerWord.created` checks the answer: the partner kept its own quote; pay, receive and deposit amount are the quote's; the reference is ours; it waits for a deposit; the address is a real one that isn't ours or the coin's; at least 3 minutes to pay. An adapter that isn't told which coin the order is in holds the address back, so the order ends here too. Only then is the address stored and shown.

`pay_by` is 15 minutes, or 20 minutes before the partner's own deadline if that is sooner: a W4 prepared at the last moment can still be signed 15 minutes later.

A create whose end isn't known is **never** picked up again, even if the order turns up: a later read can't show which coin or price it was made with. The order ends `FAILED` (`not_started`) and the person takes a new quote.

### Payment

W4 accepts only the order's exact payment ([wallet.md](wallet.md)). `wallet.transfer.confirmed` is a bell: the transfer is read from the wallet, and payer, signer, chain, contract, address, coin and amount must all be the order's. Then `FUNDED`, and the partner is told the hash **once**. A confirmation that provably never left goes again; one that may have arrived never does, and when the partner, read after 2 minutes, still waits, the order goes to `REVIEW` (from `FUNDED` only).

**A partner that can't be read is told all the same.** The order is read before the confirmation only to save a needless one. When reads still fail 90 seconds after the payment was proven and the partner's last word was that it waits, the one confirmation is sent unread, through the same `PartnerCalls.once`. If its last word was anything else, it isn't. A read's `Retry-After` can't hold back an order that nobody has confirmed: it is looked at again at 90 seconds and at 5 minutes, and each minute while a confirmation still hasn't left this server. A confirmation answered `429` is an unknown outcome and never goes again. While the partner can't be read, nothing goes to `REVIEW` for its confirmation.

**A partner that answers "no such order"** for one that was paid is not one that can't be read. Every such answer is kept on the order (`partner_missing_since`, `partner_missing_at`) until the partner finds it again, however old that news is; a failed read in between changes nothing. One line of history says `no_such_order`, one says when it is over, and `partner_raw_status` stays the partner's own last word.

- After **1 minute** of the same answer staff are alerted, once (`MISSING_AT_PARTNER`).
- After **10 minutes** the order goes to `REVIEW` (`partner_missing`), as long as `ReconcileCalls` looks for an order whose create is unknown. A partner may take a moment to show an order everywhere, but it had shown this one before the person paid. Two answers at least 10 minutes apart are enough, when nothing could be read in between.
- Meanwhile nothing is sent: the partner would refuse the one confirmation, and it is kept for when the order is found.
- Found again, the order goes on from what the partner says. One that waits for its deposit goes back to `FUNDED` and gets its one confirmation, through the same `PartnerCalls.once`; if it had been paying out before, it stays with staff (`partner_mismatch`). Being missing never ends an order as paid, refunded or `not_started`.

### What the partner says

`PartnerWord.applied` takes a read made just now. Only that moves an order to `PAYING_OUT`, `COMPLETED`, `REFUNDING` or `REFUNDED`; no staff route, webhook or timer does. A read older than the one held is ignored, a final state never moves, and without the wallet's proof a status is only noted.

| Goes to `REVIEW` | Reason |
| --- | --- |
| The partner's order expired or was cancelled after the USDC left | `sent_after_expiry` |
| The payment isn't the order's | `transfer_mismatch` |
| Told of the deposit, it still waits | `confirm_unresolved` |
| It says the deposit is invalid | `deposit_invalid` |
| It has been saying for 10 minutes that it has no such order (above) | `partner_missing` |
| Its amounts, address, hash or reference aren't ours, or it goes backwards | `partner_mismatch` |

A later clear word from the partner takes an order out of `REVIEW`. Like a merchant's, an order in `REVIEW` doesn't stop its person from starting another.

### Jobs (the app's processes)

- **`payments.cash-outs`**, every 10 seconds: takes each order whose `next_check_at` is due as far as it can go (`CashOutDriver`), whatever the switch says. It makes up for lost events, lost webhooks and stopped servers. Unpaid orders past `pay_by` become `EXPIRED`; `EXPIRED` and `CANCELLED` are looked at for 72 hours more, for a late payment. A `Retry-After` is obeyed, except by a paid order whose partner hasn't been told (above).
- **`payments.compare-cash-outs`**, every 6 hours, so also at least daily on servers that are restarted: reads each order of the last 7 days, and each older one that may still hold USDC, from the wallet and the partner. Differences are alerted once a process as `DIFFERS`: `payment_missing`, `payment_hash`, `refund_hash`, `unfinished` (24 hours), `status`, `missing_at_partner`, `paid_at_partner` (ended here unpaid, but the partner has USDC), or the first of `reference`, `pay`, `receive`, `deposit_amount`, `deposit_address`, `deposit_hash`. It moves nothing. It goes by our orders: the partner's contract can't list its own by date, so an order we have no record of isn't found.
- **`payments.purge-expired`**, every 10 minutes: old quotes and outbox partitions.

### The partner on a developer's machine

`local` ("Test partner") calls nobody and pays nobody. Only `CIRCASO_ENV` **set** to `local` offers it; no other setting can bring it to a server, and neither can leaving the variable out, although unset means local everywhere else. It works on testnet, `BASE-SEPOLIA`, with the custody settings' own USDC contract, and keeps its orders in memory. The last two digits of the whole shillings choose the story: `01` payout delayed two minutes, `02` refunded, `03` expired before it sees the USDC, anything else paid within half a minute.

With `INTEGRATIONS_CUSTODY_PROVIDER=log` and `INTEGRATIONS_CUSTODY_LOG_PAYS=true` (default `false`) the USDC side runs by itself too, on testnet of a developer's machine only, by the same rule (`LocalTransfers`). Leave it off otherwise: a wallet that is never empty can't be closed, so its account can't be deleted. With it, every wallet always holds 1 000 USDC and a prepared W4 is confirmed after 3 seconds, as nobody can sign there, even one cancelled at the PIN page. `INTEGRATIONS_CUSTODY_LOG_PAYS_AFTER_SECONDS` (default `3`) changes that time and turns nothing on: with 600, a sale that still waits can be cancelled, or left to run out. `PartnerCashOutWiringTest` walks the whole of it.

To try it: `PUT /v1/ops/payments/settings?network=TESTNET` with `offRampState` `PREVIEW` or `ON`, `offRampPartners` `["local"]` and `ordersAllowed` above 0. The person needs a verified email, and identity where the ramp asks for it.

### Runbook

- **Before the first `PREVIEW` or `ON`: partner cash-out stays `OFF` until no old server instance is running.** The wallet before this release doesn't check `rampOrderId` against the partner's order, so an old instance would let through a payment that isn't exactly the order's.
- **Every refund, while volumes are small (decision 2026-12-31): check it on chain by hand.** Nothing in Circaso proves that a refund arrived. Open the order in ops (`GET /v1/ops/payments/orders?state=REFUNDED`, then the order), take `refundTxHash` to the chain's explorer (`blockchain`), and check that it succeeded, moved our USDC contract, went to the address that `fundingTxHash` came from (the person's own wallet), and for what amount (the partner may keep a network fee; the amount isn't in our data). No hash (`REFUND_WITHOUT_HASH`), or anything that doesn't match: ask the partner, by `partnerOrderId`.
- **`NEEDS_REVIEW`**: read the order, its events and its calls in ops, then ask the partner by `partnerOrderId`. "Check now" reads it again. Only the partner's own later answer moves it on.
- **`MISSING_AT_PARTNER`**: the partner says it has no such order, about one that was paid. Send it `partnerOrderId`, `orderId` (its reference) and `fundingTxHash` at once: the person's USDC is at the order's `depositAddress`. "Check now", then the order again after ten seconds: `partnerMissingAt` is the partner's newest such answer, and both fields are empty once it has the order. The order can still stay in `REVIEW` with `partner_missing` after that: the partner has it, but its answer had a status we don't know, or was older than the one we hold. Then ask the partner what became of it.
- **`UNCONFIRMED`**: the USDC left 5 minutes ago and nobody has tried to tell the partner, because its last word wasn't that it waits, or it isn't offered here any more. Give the partner `fundingTxHash` and `partnerOrderId`.

### Known limits

- **USDC sent to a partner's address outside the order's own W4** (another wallet, a second payment) is found only when the partner reports a deposit for an unpaid order. A W4 that names an order must name one of the payer's own (wallet.md); one that names none can't be recognised. Accepted while only Pasaka's account may use this (decision 2026-12-31); look at it again before opening it to anybody else.
- **Follow-up: an order in `REVIEW` whose confirmation was never sent has no staff action.** Staff can only tell the partner themselves.
- **R1's two ranges are each side's own.** Near an end of one, the other side may be outside, so an amount inside R1's limits can still be `payments.limit_exceeded` once it is priced. Only a price says what an amount comes to.
- **R2 and R7 wait for a partner that accepts the connection and says nothing** until the adapter gives up (30 seconds), before the next partner is tried. Only R1 is held to two seconds.
- **Follow-up: the wallet's own limits (a payment, 24 hours) are found out at W4**, after the partner's order exists, which then expires unpaid. `wallet:api` has no question for them yet.

## Topping up (2027-01-01)

The person pays shillings from their own M-Pesa to the partner, and the partner sends USDC to their own wallet. Circaso holds neither. One table holds both directions (`payments.orders.direction`), so that one open order a person stays one database constraint. Nothing of a cash-out changes.

### Who

`TopUpGate.enter` refuses, in this order: switch (`onRampState`), no partner that does top-ups, account not active, barred, our own identity check. Then the number, the wallet and `onRampOrdersAllowed`. **Every question nobody can answer is a no.** While no `PartnerKyc` is bound, R1 already says `canBuy` false.

- **The payer is the account's verified number** (`VerifiedPhones`), with a Safaricom prefix. The app can't send another: R3's `phone` is ignored.
- **The wallet address is ours**, read from the wallet module both for the order and to check the partner's answer.
- **The partner's identity check** (`PartnerKyc`) is asked with the price's own dollar figures, before a price is shown and again before the order is made. `PASSED` and `NOT_NEEDED` go on, so it works whether the partner has its check on or off. `NEEDS_PAGE` and `PENDING` are `payments.partner_kyc_required`; a refusal is `payments.partner_kyc_refused` or the reason's own code; no answer, or no such figures in the price, is `payments.partner_unavailable`. No Didit details are sent.

### Price

As for a cash-out: a minute at most, both sides inside the live limits, whole shillings. A price that asks the person for a one-time code is no price (above). Circaso adds no fee.

**Never a merchant instead.** Somebody staff have topping up on for (`ON`, or `PREVIEW` and on the list) reads `payments.partner_unavailable` when no partner can take them, at the price as after it, also when no partner is set at all. Everybody else buys from merchants as before.

### Order

| State | Means |
| --- | --- |
| `CREATING` | Being made, or its answer was lost and it is looked for |
| `AWAITING_PAYMENT` | The partner waits for the shillings |
| `CHECKING` | The person says they paid, or the partner is checking |
| `PAID`, `DELAYED` | The partner has the shillings; the USDC is on its way, or late |
| `COMPLETED` | The partner's final word |
| `REFUNDING`, `REFUNDED` | The shillings go, or went, back |
| `EXPIRED`, `CANCELLED`, `FAILED` | Ended unpaid, as far as anybody knows |
| `REVIEW` | A person's to look into, with an alert |

1. One transaction: the allowance, the used-up price, the open place, the row as `CREATING`. Then `PartnerCalls.once` sends the create.
2. `TopUpWord.problemOf` checks the whole answer: the quote was kept; pay, receive, the amount the prompt asks for, the coin's contract, the wallet address and our reference are exactly ours; there is a deadline; it is paid by prompt. Anything else ends the order `FAILED`, alerts (`ANSWER_REFUSED`) and sends the partner one cancellation. We never send a prompt for it; whether the partner could send one by itself is unknown, so `charge` stays `UNKNOWN`. The person gets that order as the answer, not an error: `partner_unavailable` is only ever said when the partner has nothing of the request.
3. **Making the order sends no prompt of ours.** The person asks for it (R12). One the partner sends by itself as it makes the order, also seen only when a lost order is found again, counts as gone out from when we read of it: "I've paid", the reminder and the next prompt's time go by it.

**A create whose answer was lost** is looked for by our reference, and never sent again. Found within 10 minutes and exactly as accepted, it goes on. After 10 minutes and three answers of "none" it ends `FAILED` (`partner_missing`), and is still looked for during 7 days: one that turns up is cancelled, never offered for payment.

### Prompt, "I've paid", cancel

All three first read the order from the partner; if it can't be read, nothing is sent. Each goes through `PartnerCalls.once`, a prompt once for each `attempt`.

- **Prompt:** never while an earlier one is unsettled, never before the partner's own next time or before "I've paid" can be said (the later of the two is `sendAgainAt`, so a repeat always stands beside "I've paid"), never once the person typed an M-Pesa code, and only while the partner's cap leaves one. **While none of ours went or may have gone**, one is enough, also the cap's last; if the partner's count says it sent one itself, its next time is waited for, and both its numbers must be known. A next time without a count means that one may have gone: no first prompt, "I've paid" opens, and no `NO_PROMPT`; a partner that gives neither gets one. **After one of ours**, the last is kept back, since a request past the cap ends the order. So with caps of 1, 2 and 3 we send at most 1, 1 and 2, and 0, 1 and 1 when the partner had sent one. The person must not be barred. The order is read again under its lock in the transaction that claims the prompt, so "I've paid", a code or a cancellation from another phone stops it (`prompt_not_available`). A lost answer is settled by reading the partner's count, never by sending.
- **"I've paid":** only from the person, once, after the last prompt had its time (the partner's, held between 15 and 120 seconds; 60 if it doesn't say). It proves nothing: only the partner's word makes an order `PAID`. If the request provably never left, the person may say it again.
- **Cancel:** before "I've paid" only. The order is `CANCELLED` once the partner says so; until then a prompt on the phone can still be paid.

`charge` on the order says what is known of the person's money: `NONE` only when the create never left or was refused, so that no order can ever charge, otherwise `UNKNOWN`, `CHARGED` or `RETURNED`.

**What holds a second request back** is the row in `payments.partner_calls`, claimed and committed before the partner is called. The gateway forgets an `Idempotency-Key` after any 5xx, so a repeat does run the request again, with the same key or another: the unsettled row makes it `prompt_not_available`, or answers the order as it is. Tested through the app's routes with a server that falls over after the partner was called (`PartnerCashOutWiringTest`).

**`CHECKING` goes back to `AWAITING_PAYMENT`** only when no "I've paid" was claimed, or it provably never left. `updatedAt` always grows, by a microsecond when the clock didn't move, so that an app which keeps the newest sees it.

**An ended order that isn't settled** (`PartnerTopUps.unsettled`): the newest one in `EXPIRED`, `CANCELLED` or `FAILED` that is still watched (7 days), or in `REVIEW`, with a charge that isn't `NONE` and a prompt that went or may have gone. For the app to ask about; it blocks nothing.

### What the partner says

Only a read made just now moves an order (`TopUpWord.applied`); older news is ignored. Different amounts, coin, contract, wallet or reference, or a step backwards, is `REVIEW` (`partner_mismatch`), and so are `deposit_invalid`, `unknown_status` and 10 minutes of "no such order" (`partner_missing`). From `REVIEW` only a final word takes it on (`COMPLETED`, `REFUNDED`), and only one it hadn't said before.

**A payment after the end.** An order that ended unpaid is looked at for 7 days. If the partner then has the money, the order goes on, without taking the person's open place back.

**The USDC in the wallet.** When the partner says `COMPLETED` with a transaction, `Wallets.incoming` looks for a confirmed incoming transfer of exactly that amount, to that person, with that hash, whichever of the two comes first. One transfer completes one order (`wallet_deposit_id` unique): when the partner names the same one for a second order, that order is `REVIEW` (`partner_mismatch`). Another amount is `REVIEW` (`partner_mismatch`); nothing after 30 minutes is `REVIEW` (`usdc_not_seen`), and it goes back to `COMPLETED` when it lands. The wallet alone never moves an order to paid.

**Job `payments.top-ups`** (app process, every 10 seconds) looks at each order whose `next_check_at` is due, whatever the switch says. It never sends a prompt or "I've paid". It has the person asked once, "Did you pay?", when a prompt went out and the time is nearly over.

### Alerts about a top-up (`TopUpAlert`)

`ANSWER_REFUSED`, `NEEDS_REVIEW`, `CHECKING_LONG`, `PAYOUT_DELAYED`, `REFUND_FAILED`, `SAID_PAID_THEN_ENDED`, `MISSING_AT_PARTNER`, `QUIET`, `NO_PROMPT` (waits for payment, no prompt is known to have gone out, and none can be sent, for a minute by now). The person is told to cancel (`actions.noPrompt`) only when the partner itself says that none went out (a count of 0), in a reading made after that minute (`none_went_at`). If it doesn't say, one may be on the phone: staff hear of it, and the person isn't told to start again). Ids and codes only.

### Runbook

- **Somebody says they paid and has nothing:** `GET /v1/ops/payments/top-ups?saidPaid=true` has every such order the partner hasn't settled, however old. A typed M-Pesa code says it too, also without "I've paid", and is on the order; `SAID_PAID_THEN_ENDED` comes for either. Ask the partner by `partnerOrderId`.
- **`ROUTE_CLOSED_TO_US`** (a route's `problem` in the partner check, and an alert when somebody is refused a price for it): the partner keeps the route closed to our account. Fonbnk says it as `QUOTE_REQUIRED` with `supported` false; its production did for cash-out on 2027-01-01. Our keys work; only the partner can open it, for each direction.
- **The partner check says `oneTimeCode` `REQUIRED`, or the one-time-code alert came:** ask the partner to turn "End-user OTP" off for our account. Until then no price can be given, in either direction.
- **No rollback below V6 once a top-up exists** (release note): an older server doesn't know their states and call kinds, and its jobs would fail on those rows. Turn `onRampState` `OFF` instead; orders already made go on.

### Left open

- `// TODO(decision: …)` none. What the partner hasn't told us is in "decisions.md" (2027-01-01), each on its safe side.
- The `local` partner takes top-ups too, but nothing lands in the wallet of a developer's machine, so such an order ends in `REVIEW` (`usdc_not_seen`).

## A partner's doorbell

`PaymentPartnerNotifications.onOrderChanged` carries ids only. If the reference is an order we asked that partner for, on that network, `PartnerOrderBell` (`CashOutAnswers`) is rung and reads the order itself; its error makes the partner ring again. An unknown order is acknowledged and logged by the partner's id. A ring without our reference is passed on for the orders to judge.

## The partner's identity check

A partner checks a person's identity itself before it takes shillings from them. This first version (2027-01-01) has our consent, the state read from the partner, and a fresh link to **the partner's own page**. We send it no name, document or photo: that part of the design isn't built ([decisions.md](decisions.md)).

**Asking the partner is already sharing**: reading somebody's state gives it their email and country. So every contact goes through `PartnerKycGate`, in this order, and stops at the first no:

1. topping up is open to them, through a partner this server offers and that has a wording;
2. our own rows stand behind them (`PartnerKycPolicy.known`, bound by the ramp);
3. they agreed to the wording in force for topping up. It is of its own: agreeing for cash-out doesn't count;
4. their account is `ACTIVE` and has a confirmed sign-in email;
5. our identity provider, asked now, still stands by its approval and doesn't know the person elsewhere (`PartnerKycPolicy.confirmed`). Then the account and the switch are looked at once more, as they may have closed while it answered.

**"Can't say" is always a no**, at every step, and an ERROR line tells staff (partner, network, user id, a code), once an hour for each person and cause.

**The wording** (`TopUpWordings`) is versioned, and each says whether it is approved. **Fonbnk's is, by Pasaka on 2027-01-01** (`fonbnk-topup-2027-01-01`). An unapproved wording is shown only in `PREVIEW`, to people on the preview list: with the switch `ON` nobody can start until it is approved. `TopUpWordings.shownIn` is the one rule for the identity check (R11), the price and the order. The wordings for cashing out (`PartnerWordings`) play no part: agreeing to one never counts for topping up. R11 without a partner named shows the first one offered, so with two top-up partners the person can be priced at one they haven't been checked at; build a choice before offering a second. A changed text is a new version, and everybody agrees again.

**The state** comes from the partner alone. `payments.partner_kyc` is what it last said, for the screen and for staff; **no order is ever decided on it**. `PartnerKyc.check` asks both companies every time, for the amounts of that order, and remembers no yes.

- Nothing required, or its checks are off for our account: `NOT_NEEDED`. Off must be said in full (empty lists and a limit that isn't reached), and a reply without `requiredKycType` is no answer. What is required was passed: `PASSED`. Under way there: `PENDING`. No tries left: `LIMIT`; waiting gives none back, only the partner can. Else `NEEDS_PAGE`.
- The screen's state is about the person in general and counts only an advanced check as passed. An order's amounts can need less.
- The screen asks the partner at most every five seconds. `checked_at` is the claim: one reader at a time asks, and only the holder writes the answer. `updated_at` is when the partner last answered: while it is older than the claim, where the person stood before isn't shown to them (`payments.partner_kyc_unavailable`). Nothing polls in the background.

**The link** is asked for on every tap and passed straight to the person. It is never stored, logged or put in a frame, and the answer is `no-store`. It is also given while `PENDING`: a check that was opened and left is gone on with there. Fonbnk signs the link itself, with a URL signature secret that exists only in its dashboard (Integration page): no setting of ours. Without an active one it gives no link: `payments.partner_kyc_unavailable`, and an ERROR line names the secret.

### Releasing it

This release brings the top-up code together with ramp V21 to V25, ops V3 and payments V5. On that day **nobody at all has a person key**: it is V21's.

1. Everything stays `OFF`: `on_ramp_state` is `OFF` after the migration. Migrate, then deploy.
2. Wait until no older server runs, app or ops. An older one still approves people without the key.
3. **Read the count of blocks whose person isn't known** (the second query in [ramp.md](ramp.md) → "As built: a payment partner's own identity check"), before anybody is let in.
   - `0`: go on. Each person gets their key at their first contact with the partner. `RekeyIdentities` needn't run first.
   - Not `0`: **everybody verified before the release is `HELD`** and can't top up; nothing else of theirs changes. Don't open it. Once the new ops server runs, bar each barred account again (`POST /ops/ramp/blocks`, the same person): it reads who they are from their own approval, and the count goes down. What is left had its verification reset, or shows no ID number: lift such a block if it was wrong, else don't open. `RekeyIdentities` can't name those either.
4. In Fonbnk's dashboard, Integration page: an **active URL signature secret** exists. It isn't copied to our server. Without it nobody gets a link, and an ERROR line says so.
5. `PREVIEW` with the partner, and one person on the list. `ON` opens it to nobody until the wording is approved.

**Known limit, for the release list:** when one of a person's accounts is barred, another of theirs from before the key goes on with everything but the partner, where it is held. Only `RekeyIdentities` closes that, so its run stays on the list. Once it has run, an account it barred through the person's other one is barred in its own right only when staff bar it too; until then, lifting the other's block frees it.

## What a deletion leaves

Identity's `AccountDeleted` comes when an account is gone for good, 30 days after the person asked. Payments then deletes their `partner_kyc` rows. It is safe twice, and while a read is running: a late answer finds no row and writes nothing, and no new read starts, as the account hasn't been `ACTIVE` for those 30 days. **The partner keeps what it has**; nothing tells it of a deletion.

Not built, written down for Pasaka. **How long each is kept is his decision**; until then all of it stays for good:

| What stays | Where | Proposal for the end of the period |
| --- | --- | --- |
| The **full phone number** of each purchase, sale and top-up of float | `ramp.orders.payer_phone`, `ramp.topups.payer_phone` | Keep it while the order can still be disputed or matched with M-Pesa, then mask it as payments' orders are. Amounts, states and receipts stay for the books |
| The full number of a merchant's payouts, test payout and contact | `ramp.payout_numbers.phone`, `ramp.kes_withdrawals.phone`, `ramp.test_payouts.payee_phone`, `ramp.merchants.contact_phone` | The same; a merchant isn't an account, so their own closing starts the period |
| The **hashes of the ID** (`identity_key`, `person_key`) and the sessions at Didit | `ramp.verifications` | Delete the row, so that the person can verify again on a new account. Until then the ID stays taken, and only a staff reset frees it. Before that, Didit's own copy has to be deleted there too |
| The hashes on a **block** | `ramp.blocks` | Keep them for as long as the block stands: deleting the account must not lift it |
| Who agreed to what, and when | `payments.consents` | Keep it as proof for as long as the orders |
| The masked number, the wallet address and the amounts of a cash-out | `payments.orders` | Stay with the books |

The hashes can't be read back without our key, but they still single a person out, so they count as personal data. Nobody may delete rows by hand before the period is decided.

## Staff routes

`/v1/ops/payments`: see [ops.md](ops.md) → Payments.

## Data

`V1__payments.sql`:

- `payments.settings`: one row per network: `off_ramp_state`, `off_ramp_partners` (comma separated), `orders_allowed` (V3), `updated_by`, `updated_at`, `version`. No limits.
- `payments.preview_access`: primary key `(user_id, network)`; index `(network, created_at DESC)` for the staff list.
- `payments.partner_calls`: `UNIQUE (order_id, kind)` settles who sends, and stops a second partner; partial index on `claimed_at` where the outcome is `SENDING` or `UNKNOWN`, for the job. V2 adds `first_claimed_at`, kept when an unsent confirmation is claimed again, and a partial index on it for the ones still unsent. `lookups` counts the partner's "no such order" answers. Ids and codes only. Rows are never deleted.

`V3__cash_out.sql`:

- `payments.quotes`: prices given, with the partner's own quote id. Purged a day after they expire.
- `payments.orders`: `UNIQUE (quote_id)`: a price makes one order. Partial unique index on `user_id` where `holds_slot`: one open order a person. `UNIQUE (wallet_transfer_id)` and `(funding_tx_hash)`: a payment funds one order. A check refuses `FUNDED`, `PAYING_OUT`, `COMPLETED`, `REFUNDING` and `REFUNDED` without the wallet's proof. `next_check_at` is when the job looks next.
- `payments.order_events`: append only: from, to, the partner's word, reason, who moved it, when.
- `payments.consents`: `(user_id, partner, version)` and when.
- `payments.outbox`.

`V4__missing_at_partner.sql` adds `partner_missing_since` and `partner_missing_at` to `payments.orders`, both or neither.

`V5__partner_kyc.sql` adds `on_ramp_state` and `on_ramp_partners` to `payments.settings`, and:

- `payments.partner_kyc`: primary key `(user_id, partner, network)`: where a person stands with the partner's own identity check as it last said (`state`; null: asked, not answered), the wording they agreed to and when, `checked_at`, `passed_at`. Never a name, a document, an email, a link or the partner's words.

`state` is null too when the partner never answered. `AccountDeleted` deletes the rows.

`V6__top_up.sql`, for topping up; additive:

- `payments.settings.on_ramp_orders_allowed`: 0 until staff allow some.
- `payments.quotes`: `direction`, and `deposit_usd` and `payout_usd`, the partner's own dollar figures for its identity check.
- `payments.orders`: `direction`; the states by direction; `state_since`; what the partner last said of prompts (`prompt_…`), `prompted_at`, `none_went_at` (when it last said that none had gone), `said_paid_at`, `reminded_at`, `money_seen_at`, `mpesa_code`, `payout_tx_hash`, `wallet_deposit_id` (unique) and `wallet_deposit_at`. A cash-out's checks are as before. A top-up never has a `deposit_address`, and has a `partner_order_id` in every state but `CREATING` and `FAILED`. Partial index `orders_said_paid_idx` for staff's list.
- `payments.partner_calls`: `attempt`, in the unique key, above 0 only for prompts; the four top-up kinds.

The payee and the payer are kept masked. Neither the email nor the IP address is stored.

## Alerts and metrics

ERROR lines with ids and codes only: keys refused, access denied, USDC contract not ours, a call unsettled for 30 minutes, a call that needs a person (with the partner's refusal, if any), a confirmation that hasn't left, an order that doesn't carry our reference, several routes for one way, a status we don't know. Steps that will be tried again are WARN. About one order (`OrderAlert`): what the partner made isn't what was asked, it went to `REVIEW`, no end 30 minutes after the USDC left, no confirmation tried 5 minutes after it (`UNCONFIRMED`), a paid order the partner has said for a minute it doesn't have (`MISSING_AT_PARTNER`), payout delayed, unknown status, payer barred after paying, a payment for an order that was over, a refund without its transaction, and `DIFFERS` with a code (above; `transfer_…` when a payment naming the order isn't its own). What stays wrong is said once a process (`OrderAlerts`, which forgets what hasn't been found for a day; the comparison job keeps its own), and the job says `REVIEW` for every order it finds there, so a server that stops between moving an order and saying so loses nothing.

- `circaso_payments_calls_total` by `partner`, `kind`, `outcome`.
- `circaso_payments_unsettled_calls` by `partner`. One node at a time runs the job, and one that stops counting reports 0 after five minutes: take the maximum.

## Error codes

| Code | When |
| --- | --- |
| `payments.unavailable` | The switch is off for this person |
| `payments.partner_unavailable` | No partner can take the payout now |
| `payments.limit_exceeded` | Outside the partner's live limits, which `details.fields` states |
| `payments.settings_invalid` | Staff: a state or partner that can't be saved |
| `payments.settings_changed` | Staff: someone saved meanwhile |
| `payments.top_up_wording_not_approved` | Staff (409): topping up `ON` while none of its partners is ready with an approved wording |
| `payments.partner_unknown` | Staff: a partner this server doesn't offer |
| `payments.partner_kyc_closed` | The partner's check isn't open to this person |
| `payments.partner_kyc_unavailable` | The partner or our identity provider couldn't say; try again |
| `payments.order_over` | Staff: "check now" on an order that has ended for good |

The rest (`PaymentErrorCodes`: consent, email, phone, price, quote, order, identity, block) reach the app in the ramp's words: see [ramp.md](ramp.md) → "As built: selling through a payment partner".
