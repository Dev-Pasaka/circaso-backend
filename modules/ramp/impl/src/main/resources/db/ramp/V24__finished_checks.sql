-- How many checks the provider has decided for a subject, and the last session counted (2027-01-01): after five the
-- person talks to support. Rows from before this start at 0. An older server counts nothing and leaves both alone, so
-- a check decided by one during a deploy is at worst not counted.
ALTER TABLE ramp.verifications ADD COLUMN finished_checks integer NOT NULL DEFAULT 0;
ALTER TABLE ramp.verifications ADD COLUMN finished_session_id text;
