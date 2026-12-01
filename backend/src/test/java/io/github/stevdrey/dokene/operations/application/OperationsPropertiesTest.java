// ABOUTME: Proves dokene.operations stops startup on any value outside its bounds (spec 0025 AC-15), including the
// ABOUTME: rules that compare it with the scheduler timing and the datasource statement timeout.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.operations.application.OperationsProperties.Summary;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OperationsPropertiesTest {
    private static final Duration DATASOURCE_TIMEOUT = Duration.ofSeconds(25);

    @Test
    void missingValuesTakeTheDefaults() {
        OperationsProperties properties = new OperationsProperties(null, null);

        assertThat(properties.lastRunStaleAfter()).isEqualTo(Duration.ofMinutes(5));
        assertThat(properties.summary()).isEqualTo(new Summary(1000, Duration.ofSeconds(2), 30, 600));
    }

    @Test
    void theBoundsThemselvesAreAccepted() {
        assertThatCode(() -> new Summary(1, Duration.ofMillis(100), 1, 1)).doesNotThrowAnyException();
        assertThatCode(() -> new Summary(10_000, Duration.ofSeconds(10), 600, 600)).doesNotThrowAnyException();
        assertThatCode(() -> new OperationsProperties(null, Duration.ofHours(24))).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "countCap={0}, readTimeout={1}, actorCalls={2}, tenantCalls={3} names {4}")
    @CsvSource({
        "0,     PT2S,    30,  600, count-cap",
        "10001, PT2S,    30,  600, count-cap",
        "1000,  PT0.099S, 30, 600, read-timeout",
        "1000,  PT10.001S, 30, 600, read-timeout",
        "1000,  PT2S,    0,   600, actor-calls-per-minute",
        "1000,  PT2S,    601, 601, actor-calls-per-minute",
        "1000,  PT2S,    30,  29,  tenant-calls-per-minute"
    })
    void aSummaryValueOutsideItsRangeIsRefused(int countCap, Duration readTimeout, int actorCalls, int tenantCalls,
            String setting) {
        assertThatThrownBy(() -> new Summary(countCap, readTimeout, actorCalls, tenantCalls))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(setting);
    }

    @ParameterizedTest
    @CsvSource({"PT0S", "PT-1S", "PT24H0.001S"})
    void aStaleThresholdOutsideItsRangeIsRefused(Duration staleAfter) {
        assertThatThrownBy(() -> new OperationsProperties(null, staleAfter))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("last-run-stale-after");
    }

    @Test
    void theReadTimeoutMustBeShorterThanTheDatasourceStatementTimeout() {
        OperationsProperties properties = new OperationsProperties(
                new Summary(null, Duration.ofSeconds(5), null, null), null);

        assertThatThrownBy(() -> new OperationsSettingsValidator(properties, scheduler(false), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("read-timeout");
        assertThatCode(() -> new OperationsSettingsValidator(properties, scheduler(false),
                Duration.ofMillis(5001))).doesNotThrowAnyException();
    }

    @Test
    void theStaleThresholdMustOutlastAHealthyGapBetweenTicksWhereTheSchedulerRuns() {
        // Interval 1 minute plus twice the 30 second tick deadline: a healthy gap is up to 2 minutes.
        OperationsProperties atTheGap = new OperationsProperties(null, Duration.ofMinutes(2));
        OperationsProperties pastTheGap = new OperationsProperties(null, Duration.ofMinutes(2).plusMillis(1));

        assertThatThrownBy(() -> new OperationsSettingsValidator(atTheGap, scheduler(true), DATASOURCE_TIMEOUT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("last-run-stale-after");
        assertThatCode(() -> new OperationsSettingsValidator(pastTheGap, scheduler(true), DATASOURCE_TIMEOUT))
                .doesNotThrowAnyException();
    }

    @Test
    void aShortStaleThresholdIsAcceptedWhereTheSchedulerIsOff() {
        OperationsProperties shortThreshold = new OperationsProperties(null, Duration.ofSeconds(1));

        assertThatCode(() -> new OperationsSettingsValidator(shortThreshold, scheduler(false), DATASOURCE_TIMEOUT))
                .doesNotThrowAnyException();
        // The master switch is on but both stages are off: nothing runs here either.
        assertThatCode(() -> new OperationsSettingsValidator(shortThreshold, new FollowUpSchedulerProperties(true,
                false, false, null, null, null, null, null, null), DATASOURCE_TIMEOUT)).doesNotThrowAnyException();
    }

    private static FollowUpSchedulerProperties scheduler(boolean enabled) {
        return new FollowUpSchedulerProperties(enabled, null, null, Duration.ofMinutes(1), null, null,
                Duration.ofSeconds(30), null, null);
    }
}
