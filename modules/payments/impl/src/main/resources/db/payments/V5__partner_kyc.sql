-- Topping up through a payment partner (2027-01-01): its own switch and partners beside cash-out's, closed until staff
-- open it, and where a person stands with a partner's own identity check, as the partner last said.

ALTER TABLE payments.settings ADD COLUMN on_ramp_state text NOT NULL DEFAULT 'OFF'
    CONSTRAINT settings_on_ramp_state_check CHECK (on_ramp_state IN ('OFF', 'PREVIEW', 'ON'));
ALTER TABLE payments.settings ADD COLUMN on_ramp_partners text NOT NULL DEFAULT '';   -- as off_ramp_partners

-- Never a name, a document, an email, a link or the partner's own words. Deleted with the account.
CREATE TABLE payments.partner_kyc (
    user_id         uuid        NOT NULL,
    partner         text        NOT NULL,
    network         text        NOT NULL CHECK (network IN ('MAINNET', 'TESTNET')),
    state           text        CHECK (state IN ('NOT_NEEDED', 'NEEDS_PAGE', 'PENDING', 'PASSED', 'LIMIT')),
                                                         -- null: asked, and not answered yet
    consent_version text        NOT NULL,                -- the wording in force when the partner was last asked
    consented_at    timestamptz NOT NULL,
    checked_at      timestamptz NOT NULL,                -- when the partner was last asked; also the claim to ask it
    passed_at       timestamptz,                         -- when we first saw it passed
    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (user_id, partner, network)
);
