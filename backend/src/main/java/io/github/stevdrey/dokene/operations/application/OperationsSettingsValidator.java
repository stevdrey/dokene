// ABOUTME: Startup checks of dokene.operations that need other settings (issue 502, ADR 0042): the read timeout
// ABOUTME: against the datasource statement timeout, and the stale threshold against the scheduler's own timing.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import java.time.Duration;

class OperationsSettingsValidator {

    /**
     * @throws IllegalStateException when a rule is broken, which stops the application
     */
    OperationsSettingsValidator(OperationsProperties operations, FollowUpSchedulerProperties scheduler,
            Duration datasourceStatementTimeout) {
        if (operations.summary().readTimeout().compareTo(datasourceStatementTimeout) >= 0) {
            throw new IllegalStateException("dokene.operations.summary.read-timeout must be shorter than "
                    + "dokene.datasource.statement-timeout");
        }
        // A tick can overrun its deadline by the tenant in progress, hence twice the tick duration. A shorter
        // threshold would report a healthy scheduler as stale. Not checked where the scheduler does not run.
        Duration longestHealthyGap = scheduler.interval().plus(scheduler.maxTickDuration().multipliedBy(2));
        if ((scheduler.generationActive() || scheduler.processingActive())
                && operations.lastRunStaleAfter().compareTo(longestHealthyGap) <= 0) {
            throw new IllegalStateException("dokene.operations.last-run-stale-after must be greater than "
                    + "dokene.follow-up.scheduler.interval plus twice dokene.follow-up.scheduler.max-tick-duration");
        }
    }
}
