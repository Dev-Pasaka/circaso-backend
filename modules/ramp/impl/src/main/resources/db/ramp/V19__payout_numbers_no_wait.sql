-- Saved M-Pesa numbers have no cooling-off (decided 2026-12-30): numbers saved while there was one are usable now.
-- Numbers frozen by a lock stay frozen (frozen_at is checked on its own).
UPDATE ramp.payout_numbers SET usable_at = created_at WHERE usable_at > created_at AND removed_at IS NULL;
