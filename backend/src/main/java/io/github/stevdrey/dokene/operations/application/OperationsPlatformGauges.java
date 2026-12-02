// ABOUTME: The platform gauges of the operations read model (issue 503, ADR 0042): backlog totals by state, the oldest
// ABOUTME: due age and the age of the scheduler's last run. No tenant value; one read per source per refresh period.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader.PlatformBacklog;
import io.github.stevdrey.dokene.operations.application.OperationsTelemetry.MetricsSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * A scrape reads every gauge, so each source is read once and remembered for the refresh period. The suppliers run
 * the bounded read only transaction themselves; this class only remembers and reports.
 */
public final class OperationsPlatformGauges implements MeterBinder {
    static final String BACKLOG_ITEMS = "dokene.followup.backlog.items";
    static final String OLDEST_DUE_AGE = "dokene.followup.backlog.oldest.due.age";
    static final String LAST_RAN_AGE = "dokene.followup.scheduler.last.ran.age";

    private final MemoizedRead<PlatformBacklog> backlog;
    private final MemoizedRead<Optional<Duration>> sinceLastRan;

    OperationsPlatformGauges(Supplier<PlatformBacklog> backlog, Supplier<Optional<Duration>> sinceLastRan,
            Duration refresh, OperationsTelemetry telemetry) {
        this(backlog, sinceLastRan, refresh, telemetry, System::nanoTime);
    }

    OperationsPlatformGauges(Supplier<PlatformBacklog> backlog, Supplier<Optional<Duration>> sinceLastRan,
            Duration refresh, OperationsTelemetry telemetry, LongSupplier nanoTime) {
        Objects.requireNonNull(telemetry, "Telemetry is required");
        this.backlog = new MemoizedRead<>(backlog, refresh, nanoTime,
                () -> telemetry.metricsReadFailed(MetricsSource.BACKLOG));
        this.sinceLastRan = new MemoizedRead<>(sinceLastRan, refresh, nanoTime,
                () -> telemetry.metricsReadFailed(MetricsSource.RUN));
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        items(registry, "PENDING", PlatformBacklog::pending);
        items(registry, "DUE", PlatformBacklog::due);
        items(registry, "CLAIMED", PlatformBacklog::claimed);
        items(registry, "EXPIRED_CLAIM", PlatformBacklog::expiredClaims);
        items(registry, "RETRY_DUE", PlatformBacklog::retryDue);
        items(registry, "EXHAUSTED", PlatformBacklog::exhausted);
        Gauge.builder(OLDEST_DUE_AGE, this,
                gauges -> seconds(gauges.backlog.current().flatMap(PlatformBacklog::oldestDueAge)))
                .baseUnit("seconds").register(registry);
        Gauge.builder(LAST_RAN_AGE, this, gauges -> seconds(gauges.sinceLastRan.current().flatMap(age -> age)))
                .baseUnit("seconds").register(registry);
    }

    private void items(MeterRegistry registry, String state, ToLongFunction<PlatformBacklog> total) {
        Gauge.builder(BACKLOG_ITEMS, this, gauges -> gauges.backlog.current()
                .map(read -> (double) total.applyAsLong(read)).orElse(Double.NaN))
                .tag("state", state).register(registry);
    }

    private static double seconds(Optional<Duration> age) {
        return age.map(value -> (double) value.toSeconds()).orElse(Double.NaN);
    }
}
