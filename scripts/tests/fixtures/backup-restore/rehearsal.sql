-- ABOUTME: Synthetic rows for `scripts/backup-restore.sh rehearse` (issue 467): two tenants with customers, phones and
-- ABOUTME: work in flight for the reconcile report. Loaded as the bootstrap role; every name and number is invented.

-- Fixed ids, so the rehearsal can name a tenant. The insert triggers add each tenant's and each customer's default
-- follow up policy row, so those tables are covered by the row count comparison too.
INSERT INTO dokene.tenants (id, display_name, status, created_at, updated_at) VALUES
    ('a0000000-0000-4000-8000-000000000001', 'Synthetic Tenant A', 'ACTIVE', now(), now()),
    ('b0000000-0000-4000-8000-000000000002', 'Synthetic Tenant B', 'ACTIVE', now(), now());

INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at) VALUES
    ('c0000000-0000-4000-8000-0000000000a1', 'a0000000-0000-4000-8000-000000000001', 'Synthetic Customer A1', 'ACTIVE', now(), now()),
    ('c0000000-0000-4000-8000-0000000000a2', 'a0000000-0000-4000-8000-000000000001', 'Synthetic Customer A2', 'ACTIVE', now(), now()),
    ('c0000000-0000-4000-8000-0000000000a3', 'a0000000-0000-4000-8000-000000000001', 'Synthetic Customer A3', 'ACTIVE', now(), now()),
    ('c0000000-0000-4000-8000-0000000000b1', 'b0000000-0000-4000-8000-000000000002', 'Synthetic Customer B1', 'ACTIVE', now(), now()),
    ('c0000000-0000-4000-8000-0000000000b2', 'b0000000-0000-4000-8000-000000000002', 'Synthetic Customer B2', 'ACTIVE', now(), now());

-- Numbers from the range reserved for fiction (+1 555 01xx).
INSERT INTO dokene.customer_phone_contacts (id, tenant_id, customer_id, normalized_phone, is_primary) VALUES
    ('d0000000-0000-4000-8000-0000000000a1', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a1', '+12025550101', TRUE),
    ('d0000000-0000-4000-8000-0000000000a2', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a2', '+12025550102', TRUE),
    ('d0000000-0000-4000-8000-0000000000b1', 'b0000000-0000-4000-8000-000000000002', 'c0000000-0000-4000-8000-0000000000b1', '+12025550103', TRUE);

-- Work that was in flight when the backup was taken, for `reconcile` (the counts the rehearsal expects per tenant):
--   tenant A: R1 claimed 1, R2 unknown outcome 2, R3 sending 1, R4 open 2
--   tenant B: R1 claimed 1, R2 unknown outcome 0, R3 sending 1, R4 open 1
INSERT INTO dokene.follow_up_candidates (id, tenant_id, customer_id, due_date, timing_source, effective_cadence_days, policy_version, generated_on, generated_at) VALUES
    ('e0000000-0000-4000-8000-0000000000a1', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a1', current_date, 'LAST_PURCHASE', 30, 0, current_date, now()),
    ('e0000000-0000-4000-8000-0000000000a2', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a2', current_date, 'LAST_PURCHASE', 30, 0, current_date, now()),
    ('e0000000-0000-4000-8000-0000000000a3', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a3', current_date, 'LAST_PURCHASE', 30, 0, current_date, now()),
    ('e0000000-0000-4000-8000-0000000000b1', 'b0000000-0000-4000-8000-000000000002', 'c0000000-0000-4000-8000-0000000000b1', current_date, 'LAST_PURCHASE', 30, 0, current_date, now());

-- R1: claimed and not finished.
INSERT INTO dokene.follow_up_work_items (candidate_id, tenant_id, customer_id, due_date, state, attempts, available_at, claim_token, claimed_by, claimed_at, claim_recorded_at, lease_expires_at, enqueued_at, updated_at) VALUES
    ('e0000000-0000-4000-8000-0000000000a1', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a1', current_date, 'CLAIMED', 1, now(), 'f0000000-0000-4000-8000-0000000000a1', 'rehearsal-instance', now(), now(), now() + interval '5 minutes', now(), now()),
    ('e0000000-0000-4000-8000-0000000000b1', 'b0000000-0000-4000-8000-000000000002', 'c0000000-0000-4000-8000-0000000000b1', current_date, 'CLAIMED', 1, now(), 'f0000000-0000-4000-8000-0000000000b1', 'rehearsal-instance', now(), now(), now() + interval '5 minutes', now(), now());

-- R2: given up with an outcome nobody knows.
INSERT INTO dokene.follow_up_work_items (candidate_id, tenant_id, customer_id, due_date, state, attempts, available_at, last_failure, enqueued_at, finished_at, updated_at) VALUES
    ('e0000000-0000-4000-8000-0000000000a2', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a2', current_date, 'EXHAUSTED', 1, now(), 'OUTCOME_UNKNOWN', now(), now(), now()),
    ('e0000000-0000-4000-8000-0000000000a3', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a3', current_date, 'EXHAUSTED', 1, now(), 'LEASE_EXPIRED', now(), now(), now());

-- R3 (SENDING) and R4 (PENDING_APPROVAL, APPROVED, QUEUED), plus one SENT message that no category counts.
INSERT INTO dokene.outbound_messages (id, tenant_id, customer_id, contact_id, recipient_phone, channel, status, action, template_intent, locale, origin, body, source_policy_version, send_key, created_by_membership_id, created_by_actor_id, created_at, updated_at) VALUES
    ('90000000-0000-4000-8000-0000000000a1', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a1', 'd0000000-0000-4000-8000-0000000000a1', '+12025550101', 'WHATSAPP', 'SENDING', 'GENERAL_CHECK_IN', 'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic message body A1 sending', 0, '80000000-0000-4000-8000-0000000000a1', '70000000-0000-4000-8000-000000000001', '60000000-0000-4000-8000-000000000001', now(), now()),
    ('90000000-0000-4000-8000-0000000000a2', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a2', 'd0000000-0000-4000-8000-0000000000a2', '+12025550102', 'WHATSAPP', 'PENDING_APPROVAL', 'GENERAL_CHECK_IN', 'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic message body A2 pending', 0, '80000000-0000-4000-8000-0000000000a2', '70000000-0000-4000-8000-000000000001', '60000000-0000-4000-8000-000000000001', now(), now()),
    ('90000000-0000-4000-8000-0000000000a3', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a3', 'd0000000-0000-4000-8000-0000000000a3', '+12025550104', 'WHATSAPP', 'APPROVED', 'GENERAL_CHECK_IN', 'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic message body A3 approved', 0, '80000000-0000-4000-8000-0000000000a3', '70000000-0000-4000-8000-000000000001', '60000000-0000-4000-8000-000000000001', now(), now()),
    ('90000000-0000-4000-8000-0000000000a4', 'a0000000-0000-4000-8000-000000000001', 'c0000000-0000-4000-8000-0000000000a1', 'd0000000-0000-4000-8000-0000000000a1', '+12025550101', 'WHATSAPP', 'SENT', 'GENERAL_CHECK_IN', 'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic message body A1 sent', 0, '80000000-0000-4000-8000-0000000000a4', '70000000-0000-4000-8000-000000000001', '60000000-0000-4000-8000-000000000001', now(), now()),
    ('90000000-0000-4000-8000-0000000000b1', 'b0000000-0000-4000-8000-000000000002', 'c0000000-0000-4000-8000-0000000000b1', 'd0000000-0000-4000-8000-0000000000b1', '+12025550103', 'WHATSAPP', 'QUEUED', 'GENERAL_CHECK_IN', 'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic message body B1 queued', 0, '80000000-0000-4000-8000-0000000000b1', '70000000-0000-4000-8000-000000000002', '60000000-0000-4000-8000-000000000002', now(), now()),
    ('90000000-0000-4000-8000-0000000000b2', 'b0000000-0000-4000-8000-000000000002', 'c0000000-0000-4000-8000-0000000000b2', 'd0000000-0000-4000-8000-0000000000b2', '+12025550105', 'WHATSAPP', 'SENDING', 'GENERAL_CHECK_IN', 'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic message body B2 sending', 0, '80000000-0000-4000-8000-0000000000b2', '70000000-0000-4000-8000-000000000002', '60000000-0000-4000-8000-000000000002', now(), now());
