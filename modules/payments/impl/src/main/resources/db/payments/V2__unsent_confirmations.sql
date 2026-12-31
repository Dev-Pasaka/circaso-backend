-- A confirmation that never left the server may be claimed again, which moves claimed_at. The first claim is kept too,
-- so that one tried over and over is still seen to be late: USDC may already be at the partner.

ALTER TABLE payments.partner_calls ADD COLUMN first_claimed_at timestamptz;
UPDATE payments.partner_calls SET first_claimed_at = claimed_at;
ALTER TABLE payments.partner_calls ALTER COLUMN first_claimed_at SET NOT NULL;

CREATE INDEX partner_calls_unsent_confirm_idx ON payments.partner_calls (first_claimed_at)
    WHERE kind = 'CONFIRM_DEPOSIT' AND outcome = 'NOT_SENT';  -- the alert of payments.reconcile-calls

COMMENT ON COLUMN payments.partner_calls.lookups IS 'How often the partner said it has no order with our reference';
COMMENT ON COLUMN payments.partner_calls.reason IS
    'PartnerRefusal; kept when a refused confirmation or cancellation is settled by reading the order';
