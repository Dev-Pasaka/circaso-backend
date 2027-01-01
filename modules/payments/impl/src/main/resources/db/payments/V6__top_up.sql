-- Topping up through a payment partner (2027-01-01): the same orders and quotes with a direction, so that one open
-- order a person stays one constraint; what a top-up keeps beside them; and its requests that are never sent twice, of
-- which a prompt may be made more than once, each with its own number. Additive: nothing of a cash-out changes.

ALTER TABLE payments.settings ADD COLUMN on_ramp_orders_allowed integer NOT NULL DEFAULT 0
    CONSTRAINT settings_on_ramp_orders_allowed_check CHECK (on_ramp_orders_allowed >= 0);

ALTER TABLE payments.quotes ADD COLUMN direction text NOT NULL DEFAULT 'CASH_OUT'
    CONSTRAINT quotes_direction_check CHECK (direction IN ('CASH_OUT', 'TOP_UP'));
ALTER TABLE payments.quotes ADD COLUMN deposit_usd text;              -- the partner's own figures, digit for digit:
ALTER TABLE payments.quotes ADD COLUMN payout_usd text;               -- its identity check is asked again with them

ALTER TABLE payments.orders ADD COLUMN direction text NOT NULL DEFAULT 'CASH_OUT'
    CONSTRAINT orders_direction_check CHECK (direction IN ('CASH_OUT', 'TOP_UP'));
ALTER TABLE payments.orders DROP CONSTRAINT orders_state_check;
ALTER TABLE payments.orders ADD CONSTRAINT orders_state_check CHECK
    ((direction = 'CASH_OUT' AND state IN
        ('CREATING', 'AWAITING_TRANSFER', 'FUNDED', 'PAYING_OUT', 'COMPLETED', 'REFUNDING',
         'REFUNDED', 'EXPIRED', 'CANCELLED', 'FAILED', 'REVIEW'))
     OR (direction = 'TOP_UP' AND state IN
        ('CREATING', 'AWAITING_PAYMENT', 'CHECKING', 'PAID', 'DELAYED', 'COMPLETED', 'REFUNDING',
         'REFUNDED', 'EXPIRED', 'CANCELLED', 'FAILED', 'REVIEW')));
-- As it was for a cash-out. A top-up is funded at the partner, which our wallet can't prove.
ALTER TABLE payments.orders DROP CONSTRAINT orders_funded_check;
ALTER TABLE payments.orders ADD CONSTRAINT orders_funded_check CHECK
    (direction <> 'CASH_OUT' OR state NOT IN ('FUNDED', 'PAYING_OUT', 'COMPLETED', 'REFUNDING', 'REFUNDED')
     OR (wallet_transfer_id IS NOT NULL AND funding_tx_hash IS NOT NULL AND funded_at IS NOT NULL));

ALTER TABLE payments.orders ADD COLUMN state_since       timestamptz;  -- a top-up's: what is late is counted from it
ALTER TABLE payments.orders ADD COLUMN prompt_attempts   integer;      -- as the partner last said; null: it doesn't say
ALTER TABLE payments.orders ADD COLUMN prompt_most       integer;
ALTER TABLE payments.orders ADD COLUMN prompt_open       boolean;      -- null: the partner said nothing of prompts
ALTER TABLE payments.orders ADD COLUMN prompt_executed   boolean;
ALTER TABLE payments.orders ADD COLUMN prompt_next_at    timestamptz;
ALTER TABLE payments.orders ADD COLUMN prompt_timeout_ms bigint;
ALTER TABLE payments.orders ADD COLUMN prompted_at       timestamptz;  -- when the last prompt is known to have gone out
ALTER TABLE payments.orders ADD COLUMN none_went_at      timestamptz;  -- when the partner last said that none had
ALTER TABLE payments.orders ADD COLUMN said_paid_at      timestamptz;  -- the person's "I've paid"
ALTER TABLE payments.orders ADD COLUMN reminded_at       timestamptz;
ALTER TABLE payments.orders ADD COLUMN money_seen_at     timestamptz;  -- when the partner first said it has the shillings
ALTER TABLE payments.orders ADD COLUMN mpesa_code        text;         -- typed by the person, for support; never logged
ALTER TABLE payments.orders ADD COLUMN payout_tx_hash    text;         -- as the partner gives it
ALTER TABLE payments.orders ADD COLUMN wallet_deposit_id uuid
    CONSTRAINT orders_wallet_deposit_key UNIQUE;                       -- one incoming transfer completes one top-up
ALTER TABLE payments.orders ADD COLUMN wallet_deposit_at timestamptz;
ALTER TABLE payments.orders ADD CONSTRAINT orders_top_up_check CHECK
    (direction <> 'TOP_UP' OR (state_since IS NOT NULL AND deposit_address IS NULL
        AND (state IN ('CREATING', 'FAILED') OR partner_order_id IS NOT NULL)));

-- Cash-out's kinds keep the number 0, so they stay once an order.
ALTER TABLE payments.partner_calls ADD COLUMN attempt integer NOT NULL DEFAULT 0
    CONSTRAINT partner_calls_attempt_check CHECK (attempt >= 0 AND (attempt = 0 OR kind = 'PROMPT_TOP_UP'));
ALTER TABLE payments.partner_calls DROP CONSTRAINT partner_calls_once_key;
ALTER TABLE payments.partner_calls ADD CONSTRAINT partner_calls_once_key UNIQUE (order_id, kind, attempt);
ALTER TABLE payments.partner_calls DROP CONSTRAINT partner_calls_kind_check;
ALTER TABLE payments.partner_calls ADD CONSTRAINT partner_calls_kind_check CHECK (kind IN
    ('CREATE_ORDER', 'CONFIRM_DEPOSIT', 'CANCEL_ORDER',
     'CREATE_TOP_UP', 'PROMPT_TOP_UP', 'CONFIRM_TOP_UP', 'CANCEL_TOP_UP'));

-- Staff's list of top-ups somebody says they paid and the partner hasn't settled, however old.
CREATE INDEX orders_said_paid_idx ON payments.orders (network, created_at DESC, order_id DESC)
    WHERE direction = 'TOP_UP' AND (said_paid_at IS NOT NULL OR mpesa_code IS NOT NULL) AND state NOT IN ('COMPLETED', 'REFUNDED');
