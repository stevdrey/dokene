-- ABOUTME: Platform backlog totals for the operations meters (issue 503, ADR 0042): the one cross-tenant read of the
-- ABOUTME: follow-up work ledger, returning capped totals and one age, never a tenant id or a per-tenant value.

-- The meters are read outside any tenant scope, so tenant RLS hides every work item from them. Like the other
-- maintenance functions (V35, V51), this one needs a short-lived capability signed for its own task and bounds its
-- work. The six predicates are the ones JdbcFollowUpBacklogReader gives a tenant, without the tenant filter; each
-- total stops counting at LEAST(max_count, 100000) rows. The oldest due age is one probe of
-- ix_follow_up_work_items_available per active tenant, so its cost follows the number of tenants, not of rows.
CREATE FUNCTION dokene.count_follow_up_backlog(capability_payload TEXT, capability_signature TEXT,
    max_count INTEGER)
RETURNS TABLE (pending BIGINT, due BIGINT, claimed BIGINT, expired_claims BIGINT, retry_due BIGINT,
    exhausted BIGINT, oldest_due_seconds BIGINT)
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, dokene
AS $$
DECLARE
    count_limit INTEGER;
BEGIN
    IF max_count IS NULL OR max_count < 1
            OR NOT dokene.has_maintenance_capability(capability_payload, capability_signature,
                '00000000-0000-0000-0000-000000000005') THEN
        RETURN;
    END IF;
    count_limit := LEAST(max_count, 100000);

    RETURN QUERY
    SELECT
        (SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items AS items
            WHERE items.state = 'PENDING' LIMIT count_limit) AS matched),
        (SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items AS items
            WHERE items.state IN ('PENDING', 'RETRY_DUE') AND items.available_at <= statement_timestamp()
            LIMIT count_limit) AS matched),
        (SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items AS items
            WHERE items.state = 'CLAIMED' LIMIT count_limit) AS matched),
        (SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items AS items
            WHERE items.state = 'CLAIMED' AND items.lease_expires_at < statement_timestamp()
            LIMIT count_limit) AS matched),
        (SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items AS items
            WHERE items.state = 'RETRY_DUE' LIMIT count_limit) AS matched),
        (SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items AS items
            WHERE items.state = 'EXHAUSTED' AND items.collapsed_into IS NULL LIMIT count_limit) AS matched),
        (SELECT floor(extract(epoch FROM statement_timestamp() - min(oldest.available_at)))::bigint
            FROM dokene.tenants AS tenants
            CROSS JOIN LATERAL (SELECT items.available_at FROM dokene.follow_up_work_items AS items
                WHERE items.tenant_id = tenants.id AND items.state IN ('PENDING', 'RETRY_DUE')
                    AND items.available_at <= statement_timestamp()
                ORDER BY items.available_at LIMIT 1) AS oldest
            WHERE tenants.status = 'ACTIVE');
END;
$$;

REVOKE ALL ON FUNCTION dokene.count_follow_up_backlog(TEXT, TEXT, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION dokene.count_follow_up_backlog(TEXT, TEXT, INTEGER) TO dokene_runtime;
