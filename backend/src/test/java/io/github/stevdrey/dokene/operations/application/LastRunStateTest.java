// ABOUTME: Proves the pure last run rule of the operations summary (spec 0025 AC-7): every base state with the local
// ABOUTME: scheduler on and off, the exact stale boundary, and a fresh row that DISABLED never hides.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.operations.application.SchedulerRunStore.RunOutcome;
import io.github.stevdrey.dokene.operations.application.SchedulerRunStore.SchedulerRun;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LastRunStateTest {
    private static final Duration STALE_AFTER = Duration.ofMinutes(5);

    @ParameterizedTest(name = "outcome={0}, secondsAgo={1}, schedulerActive={2} gives {3}")
    @CsvSource(nullValues = "-", value = {
        "-,                   -,   true,  NEVER_RAN",
        "-,                   -,   false, DISABLED",
        "RAN,                 0,   true,  OK",
        "RAN,                 300, true,  OK",
        "RAN,                 301, true,  STALE",
        "RAN,                 301, false, DISABLED",
        "RAN,                 300, false, OK",
        "TENANTS_UNAVAILABLE, 10,  true,  FAILED",
        "TENANTS_UNAVAILABLE, 10,  false, FAILED",
        "FAILED,              10,  true,  FAILED",
        "FAILED,              10,  false, FAILED",
        "FAILED,              301, true,  STALE",
        "FAILED,              301, false, DISABLED"
    })
    void decidesTheState(RunOutcome outcome, Long secondsAgo, boolean schedulerActive, LastRunState expected) {
        SchedulerRun run = new SchedulerRun(Optional.ofNullable(outcome),
                Optional.ofNullable(secondsAgo).map(Duration::ofSeconds));

        assertThat(LastRunState.decide(run, STALE_AFTER, schedulerActive)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"300000, OK", "300001, STALE"})
    void staleStartsStrictlyAfterTheThreshold(long millisAgo, LastRunState expected) {
        SchedulerRun run = new SchedulerRun(Optional.of(RunOutcome.RAN), Optional.of(Duration.ofMillis(millisAgo)));

        assertThat(LastRunState.decide(run, STALE_AFTER, true)).isEqualTo(expected);
    }
}
