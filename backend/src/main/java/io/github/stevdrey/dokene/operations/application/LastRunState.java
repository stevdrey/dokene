// ABOUTME: The closed state a tenant is shown for the follow-up scheduler's last run (issue 502, ADR 0042), and the
// ABOUTME: pure rule that decides it from the run row, the stale threshold and this instance's scheduler switches.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.operations.application.SchedulerRunStore.RunOutcome;
import io.github.stevdrey.dokene.operations.application.SchedulerRunStore.SchedulerRun;
import java.time.Duration;

public enum LastRunState {
    /** A tick ran lately. */
    OK,
    /** The latest recorded tick failed or could not list tenants. */
    FAILED,
    /** No tick was recorded for longer than the stale threshold. */
    STALE,
    /** No tick was ever recorded. */
    NEVER_RAN,
    /** Nothing fresh is recorded and the scheduler is switched off on the instance that answered. */
    DISABLED;

    /**
     * Stale wins over the outcome, so an old failure reads as stale. {@code DISABLED} replaces only {@code NEVER_RAN}
     * and {@code STALE}: a fresh row written by another instance is reported as it is.
     *
     * @param schedulerActiveHere whether generation or processing is active on the serving instance
     */
    public static LastRunState decide(SchedulerRun run, Duration staleAfter, boolean schedulerActiveHere) {
        LastRunState base = base(run, staleAfter);
        return !schedulerActiveHere && (base == NEVER_RAN || base == STALE) ? DISABLED : base;
    }

    private static LastRunState base(SchedulerRun run, Duration staleAfter) {
        if (run.sinceRecorded().isEmpty() || run.lastOutcome().isEmpty()) {
            return NEVER_RAN;
        }
        if (run.sinceRecorded().get().compareTo(staleAfter) > 0) {
            return STALE;
        }
        return run.lastOutcome().get() == RunOutcome.RAN ? OK : FAILED;
    }
}
