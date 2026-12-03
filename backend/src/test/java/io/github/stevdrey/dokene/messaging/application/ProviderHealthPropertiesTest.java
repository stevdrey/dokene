// ABOUTME: Binds dokene.messaging.provider-health the way Spring Boot does (ADR 0038): the defaults, both modes, and
// ABOUTME: the refusal of an unknown mode, a value outside its bounds or a sub-millisecond lease, which stops startup.
package io.github.stevdrey.dokene.messaging.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.stevdrey.dokene.messaging.domain.ProviderHealthSettings;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthSettings.Mode;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class ProviderHealthPropertiesTest {
    private static final String PREFIX = "dokene.messaging.provider-health";

    @Test
    void nothingSetGivesEnforceWithTheDocumentedDefaults() {
        assertThat(new ProviderHealthProperties(null, null, null, null, null, null, null, null).settings())
                .isEqualTo(new ProviderHealthSettings(Mode.ENFORCE, 3, Duration.ofMinutes(2), 2,
                        Duration.ofMinutes(15), Duration.ofSeconds(30), Duration.ofMinutes(5),
                        Duration.ofSeconds(10)));
    }

    @Test
    void observeModeAndEverySettingBind() {
        ProviderHealthSettings settings = bind(Map.of(PREFIX + ".mode", "observe", PREFIX + ".outage-threshold", "5",
                PREFIX + ".outage-window", "1m", PREFIX + ".recovery-successes", "3", PREFIX + ".stale-after", "10m",
                PREFIX + ".cool-down-initial", "5s", PREFIX + ".cool-down-max", "1m", PREFIX + ".probe-lease",
                "20s")).settings();

        assertThat(settings).isEqualTo(new ProviderHealthSettings(Mode.OBSERVE, 5, Duration.ofMinutes(1), 3,
                Duration.ofMinutes(10), Duration.ofSeconds(5), Duration.ofMinutes(1), Duration.ofSeconds(20)));
    }

    @ParameterizedTest
    @CsvSource({"mode,off", "outage-threshold,0", "outage-window,5s", "recovery-successes,11", "stale-after,90s",
            "cool-down-initial,10m", "cool-down-max,2h", "probe-lease,2m"})
    void aValueOutsideItsBoundsFailsTheBinding(String setting, String value) {
        assertThatThrownBy(() -> bind(Map.of(PREFIX + "." + setting, value))).isInstanceOf(BindException.class);
    }

    @ParameterizedTest
    @CsvSource({"PT10.0000005S", "10000500us", "1500001ns"})
    void aProbeLeaseFinerThanAMillisecondFailsTheBindingAndNamesTheSetting(String value) {
        // Issue 477: the lease end is read back from a microsecond column, so a finer lease never matched its token.
        assertThatThrownBy(() -> bind(Map.of(PREFIX + ".probe-lease", value)))
                .isInstanceOf(BindException.class)
                .rootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Provider health probe-lease must be a whole number of milliseconds");
    }

    @Test
    void aProbeLeaseOfWholeMillisecondsBinds() {
        assertThat(bind(Map.of(PREFIX + ".probe-lease", "1500ms")).settings().probeLease())
                .isEqualTo(Duration.ofMillis(1500));
    }

    private static ProviderHealthProperties bind(Map<String, String> properties) {
        return new Binder(new MapConfigurationPropertySource(properties))
                .bind(PREFIX, ProviderHealthProperties.class).get();
    }
}
