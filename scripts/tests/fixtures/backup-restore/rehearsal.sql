-- ABOUTME: Synthetic rows for `scripts/backup-restore.sh rehearse` (issue 467): two tenants with customers and phones.
-- ABOUTME: Loaded as the bootstrap role into a throwaway database; every name and number here is invented.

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
