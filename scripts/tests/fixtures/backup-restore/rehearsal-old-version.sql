-- ABOUTME: Reduced synthetic rows for the older migration version case of `scripts/backup-restore.sh rehearse`
-- ABOUTME: (issue 467). Touches only tenants and customers, so it loads into a schema two versions behind.

INSERT INTO dokene.tenants (id, display_name, status, created_at, updated_at) VALUES
    ('a0000000-0000-4000-8000-000000000001', 'Synthetic Tenant A', 'ACTIVE', now(), now()),
    ('b0000000-0000-4000-8000-000000000002', 'Synthetic Tenant B', 'ACTIVE', now(), now());

INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at) VALUES
    ('c0000000-0000-4000-8000-0000000000a1', 'a0000000-0000-4000-8000-000000000001', 'Synthetic Customer A1', 'ACTIVE', now(), now()),
    ('c0000000-0000-4000-8000-0000000000b1', 'b0000000-0000-4000-8000-000000000002', 'Synthetic Customer B1', 'ACTIVE', now(), now());
