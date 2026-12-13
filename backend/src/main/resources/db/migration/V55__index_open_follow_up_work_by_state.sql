-- ABOUTME: Lets the platform backlog count (V54, ADR 0042) read open follow-up work by state from an index alone, so
-- ABOUTME: a total above its cap never walks the finished work of the ledger (issue 546).

-- ix_follow_up_work_items_available holds both open states and does not say which one a row is in. Without this index
-- the cached generic plan of V54 can count PENDING and RETRY_DUE with a sequential scan, as it did with a backlog above
-- the cap. The cost of that scan follows the history, which is never deleted. The plans are in docs/verification/issue-546-platform-backlog-query-plans.md.
CREATE INDEX ix_follow_up_work_items_open_state ON dokene.follow_up_work_items (state)
    WHERE state IN ('PENDING', 'RETRY_DUE');
