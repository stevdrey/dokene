// ABOUTME: What an alert rule compares the platform gauges with (issue 547, ADR 0044): the configured age limits and
// ABOUTME: which scheduler stages this instance runs. Exported, so no rule repeats a dokene.operations setting.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;

/** Settings are read once at startup, so every value here is constant for the life of the instance. */
final class OperationsAlertGauges implements MeterBinder {
    static final String THRESHOLD = "dokene.operations.alert.threshold";
    static final String SCHEDULER_ACTIVE = "dokene.followup.scheduler.active";

    private final Duration lastRanAge;
    private final Duration oldestDueAge;
    private final boolean generationActive;
    private final boolean processingActive;

    OperationsAlertGauges(OperationsProperties operations, FollowUpSchedulerProperties scheduler) {
        this.lastRanAge = operations.lastRunStaleAfter();
        this.oldestDueAge = operations.metrics().oldestDueAgeLimit();
        this.generationActive = scheduler.generationActive();
        this.processingActive = scheduler.processingActive();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        threshold(registry, "LAST_RAN_AGE", lastRanAge);
        threshold(registry, "OLDEST_DUE_AGE", oldestDueAge);
        active(registry, "GENERATION", generationActive);
        active(registry, "PROCESSING", processingActive);
    }

    /** By stage: with processing off nothing drains on purpose, while the scheduler itself still has to run. */
    private static void active(MeterRegistry registry, String stage, boolean active) {
        Gauge.builder(SCHEDULER_ACTIVE, () -> active ? 1 : 0).strongReference(true)
                .tag("stage", stage).register(registry);
    }

    private static void threshold(MeterRegistry registry, String signal, Duration limit) {
        Gauge.builder(THRESHOLD, () -> limit.toMillis() / 1000.0).strongReference(true)
                .baseUnit("seconds").tag("signal", signal).register(registry);
    }
}
