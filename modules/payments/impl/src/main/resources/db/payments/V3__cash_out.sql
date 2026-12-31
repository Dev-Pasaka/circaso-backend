-- Cash-out through a partner (E3, decision 2026-12-31): prices, orders and their history, who agreed to share their
-- details, how many orders may still be made, and the outbox. Additive. The payee is kept masked and no email or IP
-- address is stored.

ALTER TABLE payments.settings ADD COLUMN orders_allowed integer NOT NULL DEFAULT 0
    CONSTRAINT settings_orders_allowed_check CHECK (orders_allowed >= 0);  -- each order takes one; staff raise it

CREATE TABLE payments.consents (                         -- the wording lives in the code, by version
    user_id   uuid        NOT NULL,
    partner   text        NOT NULL,
    version   text        NOT NULL,
    agreed_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, partner, version)
);

CREATE TABLE payments.quotes (
    quote_id           uuid        PRIMARY KEY,
    user_id            uuid        NOT NULL,
    network            text        NOT NULL CHECK (network IN ('MAINNET', 'TESTNET')),
    partner            text        NOT NULL,
    partner_quote_id   text        NOT NULL,
    partner_expires_at timestamptz NOT NULL,
    blockchain         text        NOT NULL,
    token_address      text        NOT NULL,
    destination_kind   text        NOT NULL,             -- MOBILE_MONEY; another kind is a new word, not a new column
    country_iso        text        NOT NULL,
    operator           text,
    carrier            text,                             -- the partner's own code, handed back to it
    asked_side         text        NOT NULL CHECK (asked_side IN ('PAY', 'RECEIVE')),
    asset_minor        bigint      NOT NULL CHECK (asset_minor > 0),
    fiat_minor         bigint      NOT NULL CHECK (fiat_minor > 0),
    currency           text        NOT NULL,
    fees               text        NOT NULL,             -- typed JSON; inside the amounts, never added to them
    needs              text        NOT NULL,
    valid_until        timestamptz NOT NULL,             -- what the person was told
    created_at         timestamptz NOT NULL,
    expires_at         timestamptz NOT NULL              -- purged by payments.purge-expired, a day later
);
CREATE INDEX quotes_expires_idx ON payments.quotes (expires_at);

CREATE TABLE payments.orders (
    order_id           uuid        PRIMARY KEY,          -- UUIDv7; the partner's reference and the wallet's rampOrderId
    quote_id           uuid        NOT NULL CONSTRAINT orders_quote_key UNIQUE,   -- a price makes one order
    user_id            uuid        NOT NULL,
    network            text        NOT NULL CHECK (network IN ('MAINNET', 'TESTNET')),
    partner            text        NOT NULL,
    state              text        NOT NULL CHECK (state IN
                         ('CREATING', 'AWAITING_TRANSFER', 'FUNDED', 'PAYING_OUT', 'COMPLETED', 'REFUNDING',
                          'REFUNDED', 'EXPIRED', 'CANCELLED', 'FAILED', 'REVIEW')),
    failure_reason     text,
    holds_slot         boolean     NOT NULL,
    blockchain         text        NOT NULL,
    token_address      text        NOT NULL,
    asset_minor        bigint      NOT NULL CHECK (asset_minor > 0),
    fiat_minor         bigint      NOT NULL CHECK (fiat_minor > 0),
    currency           text        NOT NULL,
    fees               text        NOT NULL,
    destination_kind   text        NOT NULL,
    destination_masked text        NOT NULL,
    user_address       text        NOT NULL,
    deposit_address    text,                             -- only once every check on the partner's answer has passed
    pay_by             timestamptz NOT NULL,
    partner_order_id   text,
    partner_status     text,
    partner_raw_status text,
    partner_updated_at timestamptz,
    wallet_transfer_id uuid        CONSTRAINT orders_wallet_transfer_key UNIQUE,  -- one payment funds one order
    funding_tx_hash    text        CONSTRAINT orders_funding_tx_key UNIQUE,
    funded_at          timestamptz,
    payout_reference   text,
    refund_tx_hash     text,
    next_check_at      timestamptz,                      -- payments.cash-outs looks then; null: never by itself
    created_at         timestamptz NOT NULL,
    updated_at         timestamptz NOT NULL,
    CONSTRAINT orders_partner_order_key UNIQUE (partner, network, partner_order_id),
    -- Only a payment of ours that is proven may be called paid, being paid or returned.
    CONSTRAINT orders_funded_check CHECK
        (state NOT IN ('FUNDED', 'PAYING_OUT', 'COMPLETED', 'REFUNDING', 'REFUNDED')
         OR (wallet_transfer_id IS NOT NULL AND funding_tx_hash IS NOT NULL AND funded_at IS NOT NULL)),
    CONSTRAINT orders_payable_check CHECK
        (state <> 'AWAITING_TRANSFER' OR (deposit_address IS NOT NULL AND partner_order_id IS NOT NULL))
);
CREATE UNIQUE INDEX orders_open_slot_key ON payments.orders (user_id) WHERE holds_slot;  -- one open order a person
CREATE INDEX orders_user_idx ON payments.orders (user_id, network, created_at DESC, order_id DESC);
CREATE INDEX orders_network_idx ON payments.orders (network, created_at DESC, order_id DESC);
CREATE INDEX orders_next_check_idx ON payments.orders (next_check_at) WHERE next_check_at IS NOT NULL;

CREATE TABLE payments.order_events (                     -- append only
    event_id       uuid        PRIMARY KEY,
    order_id       uuid        NOT NULL,
    from_state     text,
    to_state       text        NOT NULL,
    partner_status text,                                 -- the partner's own word
    reason         text,
    moved_by       text        NOT NULL,                 -- PERSON | PARTNER | WALLET | SWEEP
    at             timestamptz NOT NULL
);
CREATE INDEX order_events_order_idx ON payments.order_events (order_id, event_id);

-- The shared outbox shape (architecture.md → Durable events).
CREATE TABLE payments.outbox (
    event_id     uuid        NOT NULL,
    occurred_at  timestamptz NOT NULL,
    type         text        NOT NULL,
    payload      text        NOT NULL,
    published_at timestamptz,
    PRIMARY KEY (event_id, occurred_at)
) PARTITION BY RANGE (occurred_at);
CREATE INDEX outbox_unpublished_idx ON payments.outbox (occurred_at) WHERE published_at IS NULL;
