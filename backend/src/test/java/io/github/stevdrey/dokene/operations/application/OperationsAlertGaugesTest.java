// ABOUTME: Proves when a scheduler run is expected (issue 547, ADR 0044): only where a stage is on, and only once the
// ABOUTME: instance has been up for the interval, twice the longest tick and one gauge refresh.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.operations.application.OperationsProperties.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class OperationsAlertGaugesTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong(-5);

    @Test
    void aRunIsExpectedOnlyOnceTheFirstOneHadTimeToShow() {
        bind(true);

        assertThat(runExpected()).isZero();
        nanos.addAndGet(Duration.ofMinutes(16).toNanos());
        assertThat(runExpected()).isZero();
        nanos.incrementAndGet();
        assertThat(runExpected()).isEqualTo(1);
    }

    @Test
    void noRunIsExpectedWhereTheSchedulerIsOff() {
        bind(false);
        nanos.addAndGet(Duration.ofDays(1).toNanos());

        assertThat(runExpected()).isZero();
    }

    /** Interval 10m, longest tick 30s and refresh 5m: the first run shows after 16 minutes at the latest. */
    private void bind(boolean enabled) {
        FollowUpSchedulerProperties scheduler = new FollowUpSchedulerProperties(enabled, true, true,
                Duration.ofMinutes(10), null, null, Duration.ofSeconds(30), null, null);
        OperationsProperties operations = new OperationsProperties(null, Duration.ofMinutes(15),
                new Metrics(Duration.ofMinutes(5), null, null));
        new OperationsAlertGauges(operations, scheduler, nanos::get).bindTo(registry);
    }

    private double runExpected() {
        return registry.get(OperationsAlertGauges.RUN_EXPECTED).gauge().value();
    }
}
