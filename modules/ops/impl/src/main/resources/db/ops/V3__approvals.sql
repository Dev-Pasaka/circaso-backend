-- Two ADMINs for one decision (2027-01-01): one asks, another one confirms, and only then the action is done. Where
-- there is only one ADMIN, they may confirm their own request after a wait (waits_until). A request is about
-- one reading of its target (target_version), so nobody confirms something that changed since.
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
    waits_until        timestamptz,                     -- nobody confirms before it, and then its requester may too
    expires_at         timestamptz NOT NULL,            -- to confirm, and once confirmed, to finish applying it
    state              text        NOT NULL CHECK (state IN
        ('OPEN', 'CONFIRMED', 'APPLIED', 'FAILED', 'REFUSED', 'WITHDRAWN', 'EXPIRED')),
    decided_by         uuid,                            -- who confirmed, refused or withdrew it
    decided_by_email   text,
    decided_at         timestamptz,
    decision_reason    text,
    applied_at         timestamptz,
    error_code         text,                            -- why a confirmed request couldn't be applied, or not yet
    announced_from     timestamptz,                     -- the earliest time the emails give; NULL: none tried yet
    admins_told_at     timestamptz,                     -- the email service took every ADMIN's email
    owner_told_at      timestamptz,                     -- and the account owner's
    notice_due_at      timestamptz NOT NULL,            -- the next try to send what is missing
    CHECK (state <> 'APPLIED' OR applied_at IS NOT NULL),
    CHECK (state IN ('OPEN', 'EXPIRED') OR decided_by IS NOT NULL),
    -- Two people, or a wait that is over, whatever the code does.
    CHECK (state NOT IN ('CONFIRMED', 'APPLIED', 'FAILED')
        OR (waits_until IS NULL AND decided_by <> requested_by AND decided_by_email <> requested_by_email)
        OR (waits_until IS NOT NULL AND decided_at >= waits_until))
);
-- One request at a time for one action on one target; settles two admins asking at once.
CREATE UNIQUE INDEX approvals_pending_key ON ops.approvals (action, target_id, environment)
    WHERE state IN ('OPEN', 'CONFIRMED');

-- The ADMINs whose email about an approval was taken, so that nobody gets it again because of somebody else's.
CREATE TABLE ops.approval_notices (
    approval_id    uuid        NOT NULL REFERENCES ops.approvals (approval_id),
    staff_id       uuid        NOT NULL,                -- as approvals.requested_by: maybe without a row in ops.staff
    announced_from timestamptz NOT NULL,                -- the earliest time their last email gave
    PRIMARY KEY (approval_id, staff_id)
);
