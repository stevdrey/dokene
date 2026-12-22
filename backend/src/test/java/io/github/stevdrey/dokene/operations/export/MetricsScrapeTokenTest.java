// ABOUTME: Proves the scrape token (issue 547, ADR 0044): weak values and an exposed port stop startup without being
// ABOUTME: printed, and only the exact bearer value is accepted.
package io.github.stevdrey.dokene.operations.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class MetricsScrapeTokenTest {
    private static final String TOKEN = "synthetic-scrape-token-0123456789";

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"synthetic-31-characters-long-xx", "synthetic token with spaces 0123456789",
        "synthetic-token-with-a-newline-0123456789\n", "synthetic-token-señal-0123456789abcdef",
        "synthetic-token-#{-0123456789-abcdef", "synthetic-text-=-in-the-middle-of-a-value"})
    void aMissingOrWeakTokenIsRefusedWithoutPrintingIt(String weak) {
        assertThatThrownBy(() -> new MetricsScrapeToken(weak)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dokene.operations.metrics.export.token").hasMessageNotContaining("synthetic");
    }

    @Test
    void onlyTheExactBearerValueIsAccepted() {
        MetricsScrapeToken token = new MetricsScrapeToken(TOKEN);

        assertThat(token.accepts("Bearer " + TOKEN)).isTrue();
        assertThat(token.accepts("bearer " + TOKEN)).isTrue();
        for (String refused : new String[] {null, "", "Bearer", "Bearer ", TOKEN, "Basic " + TOKEN,
            "Bearer  " + TOKEN, "Bearer " + TOKEN + " ", "Bearer " + TOKEN.substring(1),
            "Bearer " + TOKEN.toUpperCase()}) {
            assertThat(token.accepts(refused)).as("%s", refused).isFalse();
        }
        assertThat(token.toString()).doesNotContain(TOKEN);
    }

    @Test
    void theApplicationPortAndPortsOutOfRangeAreRefused() {
        MetricsExportConfiguration configuration = new MetricsExportConfiguration();
        MockEnvironment environment = new MockEnvironment().withProperty(MetricsExportEnvironment.TOKEN, TOKEN);

        assertThatThrownBy(() -> configuration.metricsScrapeToken(environment, 8080, 8080))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("server.port");
        for (int port : new int[] {-1, 0, 65_536}) {
            assertThatThrownBy(() -> configuration.metricsScrapeToken(environment, port, 8080))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("export.port");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"synthetic-token-#{-0123456789-abcdef", "synthetic-token-#{1+1}-0123456789-abcdef",
        "synthetic-token-${missing}-0123456789", "synthetic-token-${known}-0123456789-abcdef"})
    void aTokenThatReadsAsAnExpressionIsRefusedWithoutPrintingIt(String token) {
        MockEnvironment environment = new MockEnvironment().withProperty("known", "value")
                .withProperty(MetricsExportEnvironment.TOKEN_VARIABLE, token)
                .withProperty(MetricsExportEnvironment.TOKEN, "${" + MetricsExportEnvironment.TOKEN_VARIABLE + ":}");

        assertThatThrownBy(() -> new MetricsExportConfiguration().metricsScrapeToken(environment, 9464, 8080))
                .isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining("synthetic");
    }

    @ParameterizedTest
    @ValueSource(strings = {"management.metrics.tags.application", "management.metrics.enable.dokene"})
    void aSettingThatWouldEmptyTheScrapeIsRefused(String setting) {
        MetricsExportConfiguration configuration = new MetricsExportConfiguration();

        assertThatThrownBy(() -> configuration.exportedMetersOnly(new MockEnvironment().withProperty(setting, "false")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("management.metrics.");
        assertThat(configuration.exportedMetersOnly(new MockEnvironment())).isNotNull();
    }
}
