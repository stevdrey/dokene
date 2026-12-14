// ABOUTME: Read port for the follow-up backlog across all tenants (issue 503, ADR 0042), for the platform meters
// ABOUTME: only. It returns capped totals and one age: never a tenant id and never a value per tenant.
package io.github.stevdrey.dokene.followup.application;

import java.time.Duration;
import java.util.Optional;

public interface FollowUpPlatformBacklogReader {

    /** The ceiling V54's function applies on its own: a higher cap would be cut without the caller knowing. */
    int MAX_COUNT = 100_000;

    /**
     * Totals measured against the database clock of the one statement that read them, with the same meanings as
     * {@link FollowUpBacklogReader.FollowUpBacklog}. Each total stops at the cap the read was given.
     *
     * @param oldestDueAge how long the oldest due item of any active tenant has been claimable; empty when none is
     */
    record PlatformBacklog(long pending, long due, long claimed, long expiredClaims, long retryDue, long exhausted,
            Optional<Duration> oldestDueAge) {
    }

    /**
     * Reads the totals in one statement, joining the caller's transaction. It needs no tenant context.
     *
     * @param maxCount the ceiling of each total, from 1 to {@link #MAX_COUNT}
     * @throws RuntimeException when the totals could not be read; an unreadable backlog is never reported as zero
     */
    PlatformBacklog read(int maxCount);
}
