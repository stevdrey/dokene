-- ABOUTME: Synthetic ledger for the issue 546 plan capture. Every value is generated: no real tenant, customer or name.
-- ABOUTME: History is loaded first and open work last, so open rows sit behind the finished ones, as in a live ledger.
-- Variables: pending, retry_due, claimed, exhausted (open rows; their sum is at most the number of customers).

-- Skips triggers and foreign key checks during the load. The rows satisfy them by construction.
SET session_replication_role = replica;

INSERT INTO dokene.tenants (id, display_name, status, created_at, updated_at)
SELECT md5('tenant' || t)::uuid, 'Synthetic ' || t, CASE WHEN t <= 5000 THEN 'ACTIVE' ELSE 'SUSPENDED' END, now(), now()
FROM generate_series(1, 5100) AS t;

INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at)
SELECT md5('customer' || c)::uuid, md5('tenant' || (c % 5100 + 1))::uuid, 'Synthetic ' || c, 'ACTIVE', now(), now()
FROM generate_series(0, 299999) AS c;

-- Five candidates per customer: g 1 to 4 are history, g 5 is the one that may be open.
INSERT INTO dokene.follow_up_candidates (id, tenant_id, customer_id, due_date, timing_source, effective_cadence_days,
    policy_version, generated_on, generated_at)
SELECT md5('candidate' || g || '-' || c)::uuid, md5('tenant' || (c % 5100 + 1))::uuid, md5('customer' || c)::uuid,
    current_date - (6 - g) * 7, 'EXPLICIT_DATE', 7, 1, current_date, now()
FROM generate_series(1, 5) AS g CROSS JOIN generate_series(0, 299999) AS c;

INSERT INTO dokene.follow_up_work_items (candidate_id, tenant_id, customer_id, due_date, state, attempts, available_at,
    enqueued_at, finished_at, updated_at)
SELECT md5('candidate' || g || '-' || c)::uuid, md5('tenant' || (c % 5100 + 1))::uuid, md5('customer' || c)::uuid,
    current_date - (6 - g) * 7, 'COMPLETED', 1, now() - make_interval(days => (6 - g) * 7),
    now() - make_interval(days => (6 - g) * 7), now() - make_interval(days => (6 - g) * 7), now()
FROM generate_series(1, 4) AS g CROSS JOIN generate_series(0, 299999) AS c;

-- The states are dealt over a pseudo random order of the customers, so each one is spread over every tenant.
-- Three of four PENDING or RETRY_DUE rows are due; one of four CLAIMED rows has an expired lease.
WITH dealt AS (
    SELECT c, row_number() OVER (ORDER BY md5('deal' || c)) AS n FROM generate_series(0, 299999) AS c
), stated AS (
    SELECT c, n, CASE
        WHEN n <= :pending THEN 'PENDING'
        WHEN n <= :pending + :retry_due THEN 'RETRY_DUE'
        WHEN n <= :pending + :retry_due + :claimed THEN 'CLAIMED'
        WHEN n <= :pending + :retry_due + :claimed + :exhausted THEN 'EXHAUSTED' END AS state
    FROM dealt
)
INSERT INTO dokene.follow_up_work_items (candidate_id, tenant_id, customer_id, due_date, state, attempts, available_at,
    claim_token, claimed_by, claimed_at, claim_recorded_at, lease_expires_at, last_failure, enqueued_at, finished_at,
    updated_at)
SELECT md5('candidate5-' || c)::uuid, md5('tenant' || (c % 5100 + 1))::uuid, md5('customer' || c)::uuid,
    current_date - 7, state, CASE WHEN state = 'PENDING' THEN 0 ELSE 1 END,
    now() + CASE WHEN n % 4 = 0 THEN interval '30 days' ELSE make_interval(secs => -(n % 86400)::int) END,
    CASE WHEN state = 'CLAIMED' THEN md5('token' || c)::uuid END, CASE WHEN state = 'CLAIMED' THEN 'synthetic' END,
    CASE WHEN state = 'CLAIMED' THEN now() - interval '1 hour' END,
    CASE WHEN state = 'CLAIMED' THEN now() - interval '1 hour' END,
    CASE WHEN state = 'CLAIMED' THEN now() + CASE WHEN n % 4 = 0 THEN interval '-1 minute' ELSE interval '30 days' END END,
    CASE WHEN state IN ('RETRY_DUE', 'EXHAUSTED') THEN 'PROCESSING_ERROR' END,
    now() - interval '1 day', CASE WHEN state = 'EXHAUSTED' THEN now() END, now()
FROM stated WHERE state IS NOT NULL ORDER BY md5('insert' || c);

VACUUM (ANALYZE) dokene.tenants, dokene.follow_up_work_items;
