// ABOUTME: Proves the export switch (issue 547, ADR 0044): off it pins the scrape shut, on it fixes every management
// ABOUTME: setting above any override, and a blank address stays on loopback.
package io.github.stevdrey.dokene.operations.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class MetricsExportEnvironmentTest {
    private final MockEnvironment environment = new MockEnvironment();

    @Test
    void offByDefaultManagementSettingsCannotOpenTheScrape() {
        environment.setProperty("management.endpoint.metrics.access", "read-only");
        environment.setProperty("management.endpoint.prometheus.access", "read-only");
        environment.setProperty("management.prometheus.metrics.export.enabled", "true");
        apply();

        assertThat(environment.getProperty("management.endpoint.metrics.access")).isEqualTo("none");
        assertThat(environment.getProperty("management.endpoint.prometheus.access")).isEqualTo("none");
        assertThat(environment.getProperty("management.prometheus.metrics.export.enabled")).isEqualTo("false");
        assertThat(environment.getProperty("management.server.port")).isNull();
    }

    @Test
    void theSwitchWinsOverManagementSettingsThatWouldExposeMore() {
        environment.setProperty(MetricsExportEnvironment.ENABLED, "yes");
        environment.setProperty("management.server.port", "8080");
        environment.setProperty("management.server.address", "0.0.0.0");
        environment.setProperty("management.endpoints.web.exposure.include", "*");
        environment.setProperty("management.endpoints.access.default", "unrestricted");
        apply();

        assertThat(environment.getProperty(MetricsExportEnvironment.ENABLED)).isEqualTo("true");
        assertThat(environment.getProperty("management.server.port")).isEqualTo("9464");
        assertThat(environment.getProperty("management.server.address")).isEqualTo("127.0.0.1");
        assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("prometheus");
        assertThat(environment.getProperty("management.endpoints.access.default")).isEqualTo("none");
        assertThat(environment.getProperty("management.endpoint.prometheus.access")).isEqualTo("read-only");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void aBlankAddressStaysOnLoopback(String blank) {
        environment.setProperty(MetricsExportEnvironment.ENABLED, "true");
        environment.setProperty(MetricsExportEnvironment.ADDRESS, blank);
        apply();

        assertThat(environment.getProperty("management.server.address")).isEqualTo("127.0.0.1");
    }

    @Test
    void aSwitchThatIsNotABooleanStopsStartup() {
        environment.setProperty(MetricsExportEnvironment.ENABLED, "maybe");

        assertThatThrownBy(this::apply).isInstanceOf(RuntimeException.class);
    }

    private void apply() {
        new MetricsExportEnvironment().postProcessEnvironment(environment, null);
    }
}
