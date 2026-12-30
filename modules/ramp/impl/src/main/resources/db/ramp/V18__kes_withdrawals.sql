-- M-Pesa withdrawals from the FinoQ payment wallet (2026-12-30, RM22 and RM23). The owner: merchants can withdraw their
-- USDC but not the shillings they topped up; let them send those to destinations they set, in the portal ("after all,
-- it's their own money"). Only the FinoQ payment wallet (the only one with a documented way out, the payout sales
-- already use), and only to saved M-Pesa numbers, each usable after the same cooling-off delay as USDC addresses.

-- A merchant's saved M-Pesa numbers. Not by network: one FinoQ account serves both. Removing keeps the row
-- (withdrawals name it); a lock freezes the ones still cooling off.
CREATE TABLE ramp.payout_numbers (
    number_id   uuid        PRIMARY KEY,                  -- UUIDv7
    merchant_id uuid        NOT NULL,
    phone       text        NOT NULL,                     -- E.164, a Kenyan mobile number
    label       text        NOT NULL,
    created_at  timestamptz NOT NULL,
    usable_at   timestamptz NOT NULL,                     -- created_at + the delay in force when it was added
    removed_at  timestamptz,
    frozen_at   timestamptz
);
CREATE UNIQUE INDEX payout_numbers_live_key ON ramp.payout_numbers (merchant_id, phone) WHERE removed_at IS NULL;
CREATE INDEX payout_numbers_merchant_idx ON ramp.payout_numbers (merchant_id, created_at DESC);

-- One withdrawal: written SENDING before the payout is asked for, sent once, settled only by the provider's lookup.
CREATE TABLE ramp.kes_withdrawals (
    withdrawal_id       uuid        PRIMARY KEY,          -- UUIDv7; the payout's reference
    merchant_id         uuid        NOT NULL,
    network             text        NOT NULL CHECK (network IN ('MAINNET', 'TESTNET')),   -- the portal's, for its log
    provider            text        NOT NULL,
    number_id           uuid        NOT NULL,
    phone               text        NOT NULL,             -- the number as it was when requested
    label               text        NOT NULL,
    amount_minor        bigint      NOT NULL CHECK (amount_minor > 0),   -- KES, whole shillings
    fee_minor           bigint,                           -- the provider's published fee, when it was known
    fee_source          text,
    state               text        NOT NULL CHECK (state IN
                            ('SENDING', 'ACCEPTED', 'UNKNOWN', 'PAID', 'FAILED', 'NOT_SENT', 'UNRESOLVED')),
    failure             text,
    outcome             text,
    idempotency_key     text,
    provider_reference  text,
    secondary_reference text,
    receipt             text,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    closed_at           timestamptz
);
CREATE UNIQUE INDEX kes_withdrawals_open_key
    ON ramp.kes_withdrawals (merchant_id) WHERE state IN ('SENDING', 'ACCEPTED', 'UNKNOWN');
CREATE UNIQUE INDEX kes_withdrawals_idempotency_key
    ON ramp.kes_withdrawals (merchant_id, idempotency_key) WHERE idempotency_key IS NOT NULL;
CREATE INDEX kes_withdrawals_merchant_idx ON ramp.kes_withdrawals (merchant_id, created_at DESC, withdrawal_id DESC);
CREATE INDEX kes_withdrawals_open_idx
    ON ramp.kes_withdrawals (updated_at) WHERE state IN ('SENDING', 'ACCEPTED', 'UNKNOWN');

-- A withdrawal holds its amount and fee at the provider as a sale does, keyed by its id, so routing and RM2 see less.
ALTER TABLE ramp.payout_holds
    ADD COLUMN kind text NOT NULL DEFAULT 'SALE' CHECK (kind IN ('SALE', 'WITHDRAWAL'));
