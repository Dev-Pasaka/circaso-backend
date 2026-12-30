-- USDC withdrawal addresses have no cooling-off by default (decided 2026-12-30): the delay is 0 on both networks and
-- for new settings rows, and addresses saved while there was one are usable now. Frozen ones (a lock) stay frozen.
-- Staff can still set a delay (0 to 720 hours) in the admin; it applies to addresses added after that.
ALTER TABLE ramp.settings ALTER COLUMN withdraw_destination_delay_hours SET DEFAULT 0;
UPDATE ramp.settings SET withdraw_destination_delay_hours = 0;
UPDATE ramp.withdrawal_destinations SET usable_at = created_at
    WHERE usable_at > created_at AND removed_at IS NULL AND frozen_at IS NULL;
