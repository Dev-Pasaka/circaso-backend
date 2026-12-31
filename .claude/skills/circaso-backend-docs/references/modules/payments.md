# Payments module

How does a user's USDC become shillings through a company that pays out for us? Schema `payments`, Redis prefix `pay:` (nothing stored yet), no stream until E3.

**Status (2026-12-31):** E2 is built: settings and the switch, the choice of partner, the record of requests that must never be sent twice, and the staff routes. There are no app routes, quotes or orders yet (E3), and no identity check for partners (E4). Everything starts `OFF`, with no partner and an empty preview list.

## Overview

### Owns

- Each network's switch (`OFF`, `PREVIEW`, `ON`), its partners in the order tried, and who may try it in `PREVIEW`.
- Which partner takes a payout.
- One row per create, confirm and cancel sent to a partner, and finding out how it ended.

It never holds USDC and never signs for it. It knows no partner's name in code.

### Contract (`payments:api`)

- `PaymentOrderId`: one payout. Also the reference the partner echoes.
- `PaymentsAdmin`: settings, preview list and the partner check, for ops only.

### Integrations used

- `PaymentPartners` and `PaymentPartner`. When integrations binds none, payments behaves as if no partner were offered.
- `PaymentPartnerNotifications`: bound here; a partner's webhook rings it.
- `CustodySetups` and `CustodySeeds`: our USDC contract on each chain.

### Depends on

Nothing yet. Ramp will call `payments:api`; payments never depends on ramp.

## Settings

`SettingsBook` keeps the rows for at most 10 seconds. A network without a row is seeded once, closed. If the table can't be read, the last values stay in force; if nothing was ever read, payments are `OFF`.

`PaymentGate.open(userId, network)` is asked before a **new** quote or order: `OFF` refuses everyone, `PREVIEW` lets the list through, `ON` everyone. A refusal is `payments.unavailable`. The switch never stops an order already made: reading back and the doorbell don't look at it.

## Choosing a partner

`PartnerChoice.forPayout(network, way, amount)` takes the way a payout must go (`PayoutWay`: the chain the USDC is on, the kind and, for mobile money, the payee's `MobileOperator`) and picks the first partner, in staff's order, that passes all of these:

1. This server offers it, has its keys, and it works on the network.
2. It has a route for exactly that way, from USDC to KES in Kenya. A route whose operator the adapter doesn't know never matches.
3. The route's USDC contract is the one custody's settings name on that chain. EVM addresses are compared without case, others exactly. A difference closes the route and alerts.
4. Its live limits, step included, fit the amount. They are the only limits.

When only the amount stands in the way, the answer is `payments.limit_exceeded` with the live limits of the first such partner. Otherwise it is `payments.partner_unavailable`.

`PartnerReads` keeps routes and limits for 60 seconds in memory. A failed read isn't kept, and an old answer never replaces it.

A payee is never moved to another operator or the USDC to another chain, even when the amount only fits there. When a partner lists more than one route for the same way, none is used, no later partner is tried, and staff are alerted. The answer is `payments.partner_unavailable`, or `payments.limit_exceeded` when an earlier partner failed only on the amount.

## Requests sent once

Create, confirm and cancel go through `PartnerCalls.once(key, send)` and nothing else.

1. Insert the row (`order_id`, `kind` unique) as `SENDING` and **commit**. Whoever finds a row already there gets `AlreadyMade` and sends nothing.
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
| `NOT_SENT` | It provably never left. Only a confirmation may be claimed again from here, for the same partner order, under a new `call_id` | yes |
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

The orders hear the outcome through `PartnerCallOutcomes` **before** the row is closed, so they may hear it twice, and the second may differ (`ABSENT`, then `ACCEPTED`): the last one stands. Until E3 binds it, nothing is sent and an open row would stay open.

## A partner's doorbell

`PaymentPartnerNotifications.onOrderChanged` carries ids only. If the reference is an order we asked that partner for, on that network, `PartnerOrderBell` (E3) is rung and reads the order itself; its error makes the partner ring again. An unknown order is acknowledged and logged by the partner's id. A ring without our reference is passed on for the orders to judge.

## Staff routes

`/v1/ops/payments`: see [ops.md](ops.md) → Payments.

## Data

`V1__payments.sql`:

- `payments.settings`: one row per network: `off_ramp_state`, `off_ramp_partners` (comma separated), `updated_by`, `updated_at`, `version`. No limits.
- `payments.preview_access`: primary key `(user_id, network)`; index `(network, created_at DESC)` for the staff list.
- `payments.partner_calls`: `UNIQUE (order_id, kind)` settles who sends, and stops a second partner; partial index on `claimed_at` where the outcome is `SENDING` or `UNKNOWN`, for the job. V2 adds `first_claimed_at`, kept when an unsent confirmation is claimed again, and a partial index on it for the ones still unsent. `lookups` counts the partner's "no such order" answers. Ids and codes only. Rows are never deleted.

## Alerts and metrics

ERROR lines with ids and codes only: keys refused, access denied, USDC contract not ours, a call unsettled for 30 minutes, a call that needs a person (with the partner's refusal, if any), a confirmation that hasn't left, an order that doesn't carry our reference, several routes for one way, a status we don't know. Steps that will be tried again are WARN.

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
| `payments.partner_unknown` | Staff: a partner this server doesn't offer |

## Handed to E3

- `PaymentGate`, `PartnerChoice` and `PartnerCalls`; and two interfaces to bind, `PartnerCallOutcomes` and `PartnerOrderBell`.
- Write the order's row before calling `once`: an order without a `partner_calls` row was never sent.
- **Its sweep must call `once` again for a confirmation that is `NOT_SENT`.** Nothing here does that; staff are only alerted.
- **Its sweep must recover settled rows itself.** If the server stops after `once` settled a row and before the order was saved, nothing tells the orders again: `PartnerCallOutcomes` hears only of calls that were open. Calling `once` again answers `AlreadyMade` with the whole row, and `ACCEPTED`, `REFUSED` and `NOT_SENT` must each be handled from it. For an accepted create, read the order from the partner by the row's `partner_order_id`.
- Treat `BeingChecked`, and `AlreadyMade` with an open outcome, as "being checked", never as a failure.
- Work out the payee's `MobileOperator` before asking for a partner.
