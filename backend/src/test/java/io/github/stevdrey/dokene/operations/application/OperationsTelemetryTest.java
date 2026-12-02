// ABOUTME: Proves the scheduler tick meters (spec 0025 AC-17): every tick outcome is counted, each count moves by
// ABOUTME: exactly the tick summary's value, tags come from closed sets, and a meter failure never leaves the observer.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary.Outcome;
import io.github.stevdrey.dokene.operations.application.OperationsTelemetry.MetricsSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class OperationsTelemetryTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final OperationsTelemetry telemetry = new OperationsTelemetry(registry);

    @Test
    void aTickMovesEachCounterByExactlyItsCount() {
        telemetry.onTick(new TickSummary(Outcome.RAN, 4, 7, 6, 5, 3, 2, 1, 9, true));

        assertThat(count(OperationsTelemetry.TICKS, "outcome", "RAN")).isEqualTo(1);
        assertThat(count(OperationsTelemetry.TICKS_CUT_SHORT)).isEqualTo(1);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "CANDIDATES_RECORDED")).isEqualTo(7);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "ENQUEUED")).isEqualTo(6);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "CLAIMED")).isEqualTo(5);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "COMPLETED")).isEqualTo(3);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "FAILURES")).isEqualTo(9);
        assertThat(count(OperationsTelemetry.TICK_TENANTS, "result", "VISITED")).isEqualTo(4);
        assertThat(count(OperationsTelemetry.TICK_TENANTS, "result", "DEFERRED")).isEqualTo(2);
        assertThat(count(OperationsTelemetry.TICK_TENANTS, "result", "NOT_ADMITTED")).isEqualTo(1);
    }

    @Test
    void countsAddUpOverTicksAndATickThatWasNotCutShortLeavesThatCounterAlone() {
        telemetry.onTick(new TickSummary(Outcome.RAN, 1, 2, 2, 2, 2, 0, 0, 0, false));
        telemetry.onTick(new TickSummary(Outcome.RAN, 1, 3, 3, 3, 1, 0, 0, 2, false));

        assertThat(count(OperationsTelemetry.TICKS, "outcome", "RAN")).isEqualTo(2);
        assertThat(count(OperationsTelemetry.TICKS_CUT_SHORT)).isZero();
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "CANDIDATES_RECORDED")).isEqualTo(5);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "COMPLETED")).isEqualTo(3);
        assertThat(count(OperationsTelemetry.TICK_ITEMS, "kind", "FAILURES")).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(Outcome.class)
    void everyOutcomeIsCountedUnderItsOwnName(Outcome outcome) {
        telemetry.onTick(new TickSummary(outcome, 0, 0, 0, 0, 0, 0, 0, 0, false));

        assertThat(count(OperationsTelemetry.TICKS, "outcome", outcome.name())).isEqualTo(1);
    }

    @Test
    void aFailedTickIsCountedAsFailed() {
        telemetry.onTickFailed();

        assertThat(count(OperationsTelemetry.TICKS, "outcome", "FAILED")).isEqualTo(1);
        assertThat(registry.find(OperationsTelemetry.TICK_ITEMS).counters()).isEmpty();
    }

    @Test
    void aFailedGaugeReadIsCountedBySource() {
        telemetry.metricsReadFailed(MetricsSource.BACKLOG);
        telemetry.metricsReadFailed(MetricsSource.RUN);
        telemetry.metricsReadFailed(MetricsSource.RUN);

        assertThat(count(OperationsTelemetry.METRICS_READ_FAILURES, "source", "BACKLOG")).isEqualTo(1);
        assertThat(count(OperationsTelemetry.METRICS_READ_FAILURES, "source", "RUN")).isEqualTo(2);
    }

    @Test
    void aRegistryFailureNeverLeavesTheObserver() {
        MeterRegistry broken = mock(MeterRegistry.class);
        when(broken.counter(anyString(), any(String[].class))).thenThrow(new IllegalStateException("registry closed"));
        OperationsTelemetry failing = new OperationsTelemetry(broken);

        assertThatCode(() -> failing.onTick(new TickSummary(Outcome.RAN, 1, 1, 1, 1, 1, 0, 0, 0, true)))
                .doesNotThrowAnyException();
        assertThatCode(failing::onTickFailed).doesNotThrowAnyException();
    }

    @Test
    void withoutARegistryNothingIsCountedAndNothingFails() {
        OperationsTelemetry silent = new OperationsTelemetry(null);

        assertThatCode(() -> silent.onTick(new TickSummary(Outcome.RAN, 1, 1, 1, 1, 1, 0, 0, 0, true)))
                .doesNotThrowAnyException();
        assertThatCode(silent::onTickFailed).doesNotThrowAnyException();
        assertThatCode(() -> silent.metricsReadFailed(MetricsSource.RUN)).doesNotThrowAnyException();
    }

    private double count(String name, String... tags) {
        return registry.get(name).tags(tags).counter().count();
    }
}
