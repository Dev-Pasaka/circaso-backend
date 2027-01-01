-- An admin's word that what holds a verified person back from a payment partner is all right (2027-01-01). For one
-- approval and the causes that were there: another session, or a cause more, is held again. It lets the partner be asked
-- and nothing else: no verification, badge or block changes. Every clearing is kept; the newest of an approval counts.
CREATE TABLE ramp.person_clearances (
    clearance_id uuid        PRIMARY KEY,
    user_id      uuid        NOT NULL,
    session_id   text        NOT NULL,                     -- the approved session it is about
    causes       text        NOT NULL,                     -- SHA-256 of each cause, comma separated; nothing of the person
    cleared_by   text        NOT NULL,                     -- a staff id; the reason is in ops.audit_log
    cleared_at   timestamptz NOT NULL
);
CREATE INDEX person_clearances_session_idx ON ramp.person_clearances (user_id, session_id, cleared_at DESC);
