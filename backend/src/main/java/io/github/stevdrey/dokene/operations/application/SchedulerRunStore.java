// ABOUTME: Port over the one platform row that holds the follow-up scheduler's last recorded outcome (issue 502,
// ABOUTME: ADR 0042). The row has no tenant and no counts, so every tenant may be shown what is derived from it.
package io.github.stevdrey.dokene.operations.application;

import java.time.Duration;
import java.util.Optional;

public interface SchedulerRunStore {

    /** What a recorded tick did. Idle ticks (disabled, stopped, overlapping) are never recorded. */
    enum RunOutcome {
        RAN,
        TENANTS_UNAVAILABLE,
        FAILED
    }

    /**
     * The row as read, with its age taken from the database clock of the same statement.
     *
     * @param lastOutcome empty until the first recorded tick
     * @param sinceRecorded time since the latest recorded tick; empty until the first one
     */
    record SchedulerRun(Optional<RunOutcome> lastOutcome, Optional<Duration> sinceRecorded) {
    }

    /**
     * Writes the outcome in a bounded transaction of its own. {@code cutShort} is stored only for {@code RAN}.
     *
     * @throws RuntimeException when the row could not be written in time or is missing
     */
    void record(RunOutcome outcome, boolean cutShort);

    /** Reads the row, joining the caller's transaction. */
    SchedulerRun read();

    /**
     * Time since a tick last ran, in whole seconds from the database clock, joining the caller's transaction. Empty
     * until the first tick that ran. For the platform meters only: no tenant is shown this value.
     */
    Optional<Duration> sinceLastRan();
}
