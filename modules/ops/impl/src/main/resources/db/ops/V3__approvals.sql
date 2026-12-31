-- Two ADMINs for one decision (2027-01-01): one asks, another one confirms, and only then the action is done. Where
-- there is only one ADMIN, they may confirm their own request after a wait (self_confirmable_from). A request is about one reading of its target (target_version), so nobody confirms something that changed since.
-- Never edit this script once applied; a change is a new script.

CREATE TABLE ops.approvals (
    approval_id        uuid        PRIMARY KEY,         -- UUIDv7: newest first by id, the list's keyset
    action             text        NOT NULL,            -- ApprovalAction's wire name; the audit log's action when done
    target_type        text        NOT NULL,            -- user | ramp_merchant
    target_id          text        NOT NULL,
    environment        text        NOT NULL,            -- SANDBOX | LIVE: a verification belongs to one
    target_version     timestamptz NOT NULL,            -- the target's updatedAt, as the requester read it
    reason             text        NOT NULL,            -- the requester's; never a personal detail
    requested_by       uuid        NOT NULL,            -- a staff id (a bootstrap admin has no row in ops.staff)
    requested_by_email text        NOT NULL,            -- as it was at the time
    requested_at       timestamptz NOT NULL,
    self_confirmable_from timestamptz,                  -- from when the requester may confirm; NULL: another ADMIN must
    expires_at         timestamptz NOT NULL,            -- to confirm, and once confirmed, to finish applying it
    state              text        NOT NULL CHECK (state IN
        ('OPEN', 'CONFIRMED', 'APPLIED', 'FAILED', 'REFUSED', 'WITHDRAWN', 'EXPIRED')),
    decided_by         uuid,                            -- who confirmed, refused or withdrew it
    decided_by_email   text,
    decided_at         timestamptz,
    decision_reason    text,
    applied_at         timestamptz,
    error_code         text,                            -- why a confirmed request couldn't be applied, or not yet
    CHECK (state <> 'APPLIED' OR applied_at IS NOT NULL),
    CHECK (state IN ('OPEN', 'EXPIRED') OR decided_by IS NOT NULL),
    -- Two people, or one who was allowed to wait and did, whatever the code does.
    CHECK (state NOT IN ('CONFIRMED', 'APPLIED', 'FAILED')
        OR (decided_by <> requested_by AND decided_by_email <> requested_by_email)
        OR (self_confirmable_from IS NOT NULL AND decided_at >= self_confirmable_from))
);
-- One request at a time for one action on one target; settles two admins asking at once.
CREATE UNIQUE INDEX approvals_pending_key ON ops.approvals (action, target_id, environment)
    WHERE state IN ('OPEN', 'CONFIRMED');
