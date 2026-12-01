// ABOUTME: Tick observer that keeps the scheduler run row current (issue 502, ADR 0042): it records RAN,
// ABOUTME: TENANTS_UNAVAILABLE and a failed tick, writes nothing for an idle tick, and never lets a failure escape.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpTickObserver;
import io.github.stevdrey.dokene.operations.application.SchedulerRunStore.RunOutcome;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class SchedulerRunRecorder implements FollowUpTickObserver {
    private static final Logger log = LoggerFactory.getLogger(SchedulerRunRecorder.class);

    private final SchedulerRunStore runs;
    private final OperationsTelemetry telemetry;

    public SchedulerRunRecorder(SchedulerRunStore runs, OperationsTelemetry telemetry) {
        this.runs = Objects.requireNonNull(runs, "Run store is required");
        this.telemetry = Objects.requireNonNull(telemetry, "Telemetry is required");
    }

    @Override
    public void onTick(TickSummary summary) {
        switch (summary.outcome()) {
            case RAN -> record(RunOutcome.RAN, summary.cutShort());
            case TENANTS_UNAVAILABLE -> record(RunOutcome.TENANTS_UNAVAILABLE, false);
            // An idle tick issues no statement, so a disabled scheduler stays silent on the database.
            case DISABLED, STOPPED, OVERLAPPING -> { }
        }
    }

    @Override
    public void onTickFailed() {
        record(RunOutcome.FAILED, false);
    }

    private void record(RunOutcome outcome, boolean cutShort) {
        try {
            runs.record(outcome, cutShort);
        } catch (RuntimeException failure) {
            telemetry.runRecordFailed();
            log.warn("Scheduler run not recorded; outcome={}, exceptionClass={}", outcome,
                    failure.getClass().getName());
        }
    }
}
