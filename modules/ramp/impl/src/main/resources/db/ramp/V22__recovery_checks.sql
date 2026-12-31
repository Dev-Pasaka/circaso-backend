-- Account recovery (2026-12-31): the identity check of somebody asking for an account back. Apart from
-- ramp.verifications on purpose: a check here verifies nobody, holds no identity and lifts no block. Only adds.

CREATE TABLE ramp.recovery_checks (
    case_id            uuid        PRIMARY KEY,          -- identity's recovery case; the provider is told recovery:<case_id>
    account_id         uuid        NOT NULL,             -- the account asked for
    answer             text        NOT NULL
        CHECK (answer IN ('PENDING', 'SAME', 'DIFFERENT', 'UNSURE', 'FAILED')),
    reason             text,                             -- our own code; never the provider's text
    provider           text        NOT NULL,             -- who holds the session (didit)
    session_id         text,                             -- null while one is being started; its link is never stored
    session_expires_at timestamptz,
    attempts           integer     NOT NULL CHECK (attempts BETWEEN 1 AND 3),
    matched_key        text,                             -- the account's key (an HMAC) the person matched; forgotten 30 days on
    checked_at         timestamptz NOT NULL,             -- when the provider was last asked: the sweep's order
    decided_at         timestamptz,
    created_at         timestamptz NOT NULL,
    updated_at         timestamptz NOT NULL,
    CONSTRAINT recovery_checks_match_check CHECK (matched_key IS NULL OR answer = 'SAME')
);
CREATE UNIQUE INDEX recovery_checks_session_key ON ramp.recovery_checks (session_id) WHERE session_id IS NOT NULL;
-- ramp.sweep-verifications: the open ones, least recently asked first; and the matched keys to forget.
CREATE INDEX recovery_checks_open_idx ON ramp.recovery_checks (checked_at) WHERE answer = 'PENDING';
CREATE INDEX recovery_checks_matched_idx ON ramp.recovery_checks (decided_at) WHERE matched_key IS NOT NULL;

-- The provider's workflow for a recovery check. Empty: none can be started.
ALTER TABLE ramp.settings ADD COLUMN kyc_workflow_recovery text NOT NULL DEFAULT '';
