-- When a partner says it has no such order about one that was paid: since when, and the last time it said so. Both are
-- empty again as soon as it finds the order.

ALTER TABLE payments.orders ADD COLUMN partner_missing_since timestamptz;
ALTER TABLE payments.orders ADD COLUMN partner_missing_at timestamptz;
ALTER TABLE payments.orders ADD CONSTRAINT orders_partner_missing_check
    CHECK ((partner_missing_since IS NULL) = (partner_missing_at IS NULL));
