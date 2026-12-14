-- ABOUTME: Gives the platform backlog count (V54, ADR 0042) an index on the state of open follow-up work, so it need
-- ABOUTME: not scan the finished work of the ledger to count one open state (issue 546).

-- ix_follow_up_work_items_available holds both open states and does not say which one a row is in. Without this index
-- the cached generic plan of V54 can count PENDING and RETRY_DUE with a sequential scan, as it did with a backlog above
-- the cap. The cost of that scan follows the history, which is never deleted. The plans and the rollout steps are in
-- docs/verification/issue-546-platform-backlog-query-plans.md.

-- Building the index needs a lock that conflicts with every ledger write, and writers queue behind the request while it
-- waits. This bounds the wait, not the build: after 5 seconds the migration fails with SQLSTATE 55P03, its transaction
-- leaves nothing behind, and it can be run again.
SET LOCAL lock_timeout = '5s';
CREATE INDEX ix_follow_up_work_items_open_state ON dokene.follow_up_work_items (state)
    WHERE state IN ('PENDING', 'RETRY_DUE');
