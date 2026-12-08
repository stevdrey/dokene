-- ABOUTME: Sized synthetic load for `scripts/backup-restore.sh rehearse --customers N` (issue 467): per tenant, N
-- ABOUTME: customers with two purchases and one sent message each. Needs the psql variable `customers`.

INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at)
SELECT gen_random_uuid(), t.id, 'Synthetic Load Customer ' || g, 'ACTIVE', now(), now()
FROM dokene.tenants t CROSS JOIN generate_series(1, :customers) g;

INSERT INTO dokene.purchases (id, tenant_id, customer_id, purchased_at, description, status, idempotency_key, submission_fingerprint, created_at, updated_at)
SELECT gen_random_uuid(), c.tenant_id, c.id, now() - p * interval '30 days', 'Synthetic purchase ' || p, 'VALID',
    'load-' || c.id || '-' || p, md5(c.id::text || p) || md5(p || c.id::text), now(), now()
FROM dokene.customers c CROSS JOIN generate_series(1, 2) p
WHERE c.display_name LIKE 'Synthetic Load Customer %';

-- SENT, so the load adds nothing to the reconcile report. The number is from the range reserved for fiction.
INSERT INTO dokene.outbound_messages (id, tenant_id, customer_id, contact_id, recipient_phone, channel, status, action, template_intent, locale, origin, body, source_policy_version, send_key, created_by_membership_id, created_by_actor_id, created_at, updated_at)
SELECT gen_random_uuid(), c.tenant_id, c.id, gen_random_uuid(), '+12025550199', 'WHATSAPP', 'SENT', 'GENERAL_CHECK_IN',
    'GENERAL_FOLLOW_UP', 'es-MX', 'MANUAL', 'Synthetic load message body', 0, gen_random_uuid(), gen_random_uuid(),
    gen_random_uuid(), now(), now()
FROM dokene.customers c
WHERE c.display_name LIKE 'Synthetic Load Customer %';
