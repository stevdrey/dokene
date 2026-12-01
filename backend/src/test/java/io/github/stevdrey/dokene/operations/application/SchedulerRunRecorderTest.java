// ABOUTME: Proves the run row observer records only RAN, TENANTS_UNAVAILABLE and a failed tick (spec 0025 AC-8), and
// ABOUTME: that a failed write is counted and never escapes to the scheduler (AC-9).
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary.Outcome;
import io.github.stevdrey.dokene.operations.application.SchedulerRunStore.RunOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.QueryTimeoutException;

class SchedulerRunRecorderTest {
    private final SchedulerRunStore runs = mock(SchedulerRunStore.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final SchedulerRunRecorder recorder = new SchedulerRunRecorder(runs, new OperationsTelemetry(registry));

    @Test
    void aTickThatRanIsRecordedWithItsCutShortFlag() {
        recorder.onTick(summary(Outcome.RAN, true));

        verify(runs).record(RunOutcome.RAN, true);
    }

    @Test
    void aTickThatCouldNotListTenantsIsRecordedWithoutTheFlag() {
        recorder.onTick(summary(Outcome.TENANTS_UNAVAILABLE, true));

        verify(runs).record(RunOutcome.TENANTS_UNAVAILABLE, false);
    }

    @Test
    void aFailedTickIsRecordedAsFailed() {
        recorder.onTickFailed();

        verify(runs).record(RunOutcome.FAILED, false);
    }

    @ParameterizedTest
    @EnumSource(value = Outcome.class, names = {"DISABLED", "STOPPED", "OVERLAPPING"})
    void anIdleTickWritesNothing(Outcome idle) {
        recorder.onTick(summary(idle, false));

        verifyNoInteractions(runs);
    }

    @Test
    void aFailedWriteIsCountedAndNeverEscapes() {
        doThrow(new QueryTimeoutException("lock not taken in time")).when(runs).record(any(), anyBoolean());

        assertThatCode(() -> recorder.onTick(summary(Outcome.RAN, false))).doesNotThrowAnyException();
        assertThatCode(recorder::onTickFailed).doesNotThrowAnyException();

        assertThat(registry.counter(OperationsTelemetry.RUN_RECORD_FAILURES).count()).isEqualTo(2.0);
    }

    @Test
    void withoutARegistryAFailedWriteStillNeverEscapes() {
        doThrow(new QueryTimeoutException("lock not taken in time")).when(runs).record(any(), anyBoolean());

        assertThatCode(() -> new SchedulerRunRecorder(runs, new OperationsTelemetry(null))
                .onTick(summary(Outcome.RAN, false))).doesNotThrowAnyException();
    }

    private static TickSummary summary(Outcome outcome, boolean cutShort) {
        return new TickSummary(outcome, 0, 0, 0, 0, 0, 0, 0, 0, cutShort);
    }
}
