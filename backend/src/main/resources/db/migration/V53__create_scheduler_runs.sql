-- ABOUTME: Issue 502 (ADR 0042): one platform wide row with the last recorded outcome of the follow-up scheduler,
-- ABOUTME: shared by every backend instance. It holds a closed outcome, two times and a flag: no tenant and no counts.

-- Expand only: a backend of the previous release never reads or writes the new table.
CREATE TABLE dokene.scheduler_runs (
    scheduler TEXT NOT NULL,
    -- Null until the first recorded tick.
    last_outcome TEXT,
    -- The database clock of the latest recorded tick, whatever its outcome.
    last_recorded_at TIMESTAMPTZ,
    -- Changes only when the outcome is RAN.
    last_ran_at TIMESTAMPTZ,
    last_cut_short BOOLEAN NOT NULL DEFAULT false,
    CONSTRAINT pk_scheduler_runs PRIMARY KEY (scheduler),
    CONSTRAINT ck_scheduler_runs_scheduler CHECK (scheduler IN ('FOLLOW_UP')),
    CONSTRAINT ck_scheduler_runs_last_outcome CHECK (last_outcome IN ('RAN', 'TENANTS_UNAVAILABLE', 'FAILED')),
    CONSTRAINT ck_scheduler_runs_recorded CHECK ((last_outcome IS NULL) = (last_recorded_at IS NULL))
);

INSERT INTO dokene.scheduler_runs (scheduler) VALUES ('FOLLOW_UP');

-- Platform state, not tenant data: there is no tenant_id column and so no tenant row level security policy. The
-- runtime reads and updates the seeded row; it can neither add a scheduler nor delete one.
REVOKE ALL ON TABLE dokene.scheduler_runs FROM PUBLIC;
GRANT SELECT, UPDATE ON TABLE dokene.scheduler_runs TO dokene_runtime;
