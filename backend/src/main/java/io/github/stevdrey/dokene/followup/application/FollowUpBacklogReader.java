// ABOUTME: Read port for one tenant's follow-up backlog counts (issue 502, ADR 0042). The follow-up module owns the
// ABOUTME: meaning of each count; every count is capped, so a read never scans an unbounded backlog.
package io.github.stevdrey.dokene.followup.application;

import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.time.Duration;
import java.util.Optional;

public interface FollowUpBacklogReader {

    /** {@code count} never exceeds the cap; {@code capped} says more rows matched than the cap. */
    record CappedCount(int count, boolean capped) {
    }

    /**
     * Counts measured against the database clock of the one statement that read them.
     *
     * @param pending items waiting for their first claim
     * @param due pending or retry items that may be claimed now
     * @param claimed items held by a worker
     * @param expiredClaims claimed items whose lease has run out
     * @param retry items waiting for another attempt
     * @param exhausted items out of attempts that the recovery list shows
     * @param oldestDueAge how long the oldest due item has been claimable; empty when nothing is due
     */
    record FollowUpBacklog(CappedCount pending, CappedCount due, CappedCount claimed, CappedCount expiredClaims,
            CappedCount retry, CappedCount exhausted, Optional<Duration> oldestDueAge) {
    }

    /**
     * Reads the backlog of {@code tenant} in one statement, joining the caller's transaction.
     *
     * @param countCap the ceiling of each count, at least 1
     */
    FollowUpBacklog read(TenantId tenant, int countCap);
}
