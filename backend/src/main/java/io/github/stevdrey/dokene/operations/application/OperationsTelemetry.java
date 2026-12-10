// ABOUTME: Counters of the operations read model (issues 502 and 503, ADR 0042): run row and summary counters, the
// ABOUTME: scheduler tick meters and failed gauge reads. Tags come from closed sets only; no tenant or identity value.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpTickObserver;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Also a tick observer (issue 503): every scheduled tick, whatever its outcome, moves the scheduler tick meters by
 * the counts of its summary. A tick that ends once a stop has begun is not counted: the scheduler tells no observer
 * then (issue 545).
 */
public class OperationsTelemetry implements FollowUpTickObserver {
    private static final Logger log = LoggerFactory.getLogger(OperationsTelemetry.class);
    static final String RUN_RECORD_FAILURES = "dokene.operations.run.record.failures";
    static final String SUMMARY_SECTIONS = "dokene.operations.summary.sections";
    static final String SUMMARY_REFUSALS = "dokene.operations.summary.refusals";
    static final String TICKS = "dokene.followup.scheduler.ticks";
    static final String TICKS_CUT_SHORT = "dokene.followup.scheduler.ticks.cut.short";
    static final String TICK_ITEMS = "dokene.followup.scheduler.tick.items";
    static final String TICK_TENANTS = "dokene.followup.scheduler.tick.tenants";
    static final String METRICS_READ_FAILURES = "dokene.operations.metrics.read.failures";
    /** A tick that threw has no summary, so it is counted under this outcome and nothing else moves. */
    private static final String FAILED = "FAILED";

    /** The three sections of the tenant summary. */
    public enum Section {
        BACKLOG,
        LAST_RUN,
        PROVIDER_HEALTH
    }

    /** What a platform gauge reads: the backlog totals or the scheduler run row. */
    public enum MetricsSource {
        BACKLOG,
        RUN
    }

    private final MeterRegistry registry;

    /** {@code registry} may be null: nothing is counted then. */
    public OperationsTelemetry(MeterRegistry registry) {
        this.registry = registry;
    }

    void runRecordFailed() {
        if (registry != null) {
            registry.counter(RUN_RECORD_FAILURES).increment();
        }
    }

    void sectionRead(Section section, boolean available) {
        if (registry != null) {
            registry.counter(SUMMARY_SECTIONS, "section", section.name(), "availability",
                    available ? "AVAILABLE" : "UNAVAILABLE").increment();
        }
    }

    void summaryRefused() {
        if (registry != null) {
            registry.counter(SUMMARY_REFUSALS).increment();
        }
    }

    void metricsReadFailed(MetricsSource source) {
        if (registry != null) {
            registry.counter(METRICS_READ_FAILURES, "source", source.name()).increment();
        }
    }

    @Override
    public void onTick(TickSummary summary) {
        if (registry == null) {
            return;
        }
        try {
            registry.counter(TICKS, "outcome", summary.outcome().name()).increment();
            // Counted by zero when the tick was not cut short, so the series exists from the first tick.
            registry.counter(TICKS_CUT_SHORT).increment(summary.cutShort() ? 1 : 0);
            items("CANDIDATES_RECORDED", summary.candidatesRecorded());
            items("ENQUEUED", summary.itemsEnqueued());
            items("CLAIMED", summary.itemsClaimed());
            items("COMPLETED", summary.itemsCompleted());
            items("FAILURES", summary.failures());
            tenants("VISITED", summary.tenantsVisited());
            tenants("DEFERRED", summary.tenantsDeferred());
            tenants("NOT_ADMITTED", summary.tenantsNotAdmitted());
        } catch (RuntimeException failure) {
            log.warn("Scheduler tick not counted; exceptionClass={}", failure.getClass().getName());
        }
    }

    @Override
    public void onTickFailed() {
        if (registry == null) {
            return;
        }
        try {
            registry.counter(TICKS, "outcome", FAILED).increment();
        } catch (RuntimeException failure) {
            log.warn("Failed scheduler tick not counted; exceptionClass={}", failure.getClass().getName());
        }
    }

    private void items(String kind, int count) {
        registry.counter(TICK_ITEMS, "kind", kind).increment(count);
    }

    private void tenants(String result, int count) {
        registry.counter(TICK_TENANTS, "result", result).increment(count);
    }
}
