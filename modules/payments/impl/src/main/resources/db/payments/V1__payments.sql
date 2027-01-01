-- Payments' first tables (E2, decision 2026-12-31): each network's switch and partners, who may try it in PREVIEW, and
-- one row per request to a partner that must never be sent twice. The limits are the partner's own, read live, so none
-- are kept here. Orders, quotes and the outbox arrive with E3. Never edit this script once applied; a change is a new
-- script.

CREATE TABLE payments.settings (                         -- one row per network; edited in the admin, seeded once, OFF
    network           text        PRIMARY KEY CHECK (network IN ('MAINNET', 'TESTNET')),
    off_ramp_state    text        NOT NULL CHECK (off_ramp_state IN ('OFF', 'PREVIEW', 'ON')),
    off_ramp_partners text        NOT NULL,              -- names in the order tried, comma separated; empty: none
    updated_by        text,
    updated_at        timestamptz NOT NULL,
    version           bigint      NOT NULL DEFAULT 0
);

CREATE TABLE payments.preview_access (                   -- who may cash out while a network is PREVIEW
    user_id    uuid        NOT NULL,
    network    text        NOT NULL CHECK (network IN ('MAINNET', 'TESTNET')),
    granted_by text,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, network)
);
CREATE INDEX preview_access_network_idx ON payments.preview_access (network, created_at DESC);

-- One row per POST that must never be repeated. Ids and codes only: no person, payee or amount.
CREATE TABLE payments.partner_calls (
    call_id          uuid        PRIMARY KEY,            -- UUIDv7; new when an unsent confirmation is claimed again
    order_id         uuid        NOT NULL,               -- ours; also the reference the partner echoes
    kind             text        NOT NULL CHECK (kind IN ('CREATE_ORDER', 'CONFIRM_DEPOSIT', 'CANCEL_ORDER')),
    partner          text        NOT NULL,
    network          text        NOT NULL CHECK (network IN ('MAINNET', 'TESTNET')),
    partner_order_id text,
    outcome          text        NOT NULL CHECK (outcome IN
                       ('SENDING', 'ACCEPTED', 'REFUSED', 'NOT_SENT', 'UNKNOWN', 'ABSENT', 'NEEDS_STAFF')),
    reason           text,                               -- PartnerRefusal
    lookups          integer     NOT NULL DEFAULT 0,     -- how often the partner answered when asked what became of it
    claimed_at       timestamptz NOT NULL,
    settled_at       timestamptz,
    CONSTRAINT partner_calls_once_key UNIQUE (order_id, kind)   -- the claim; also stops a second partner
);
CREATE INDEX partner_calls_unsettled_idx ON payments.partner_calls (claimed_at)
    WHERE outcome IN ('SENDING', 'UNKNOWN');             -- payments.reconcile-calls
