-- When the session in approved_session_id was approved (2027-01-01). A new check clears verified_at, and an account
-- given back to its owner needs the date it had. Null where nobody knows, and while the row's own session is the
-- approved one: verified_at says it then. An older server never writes it, so it is cleared as soon as it no longer
-- belongs to approved_session_id: an unknown date counts as recent, a wrong old one would not.
ALTER TABLE ramp.verifications ADD COLUMN approved_at timestamptz;
