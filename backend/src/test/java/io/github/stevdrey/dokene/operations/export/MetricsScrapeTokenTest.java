// ABOUTME: Proves the scrape token (issue 547, ADR 0044): weak values and an exposed port stop startup without being
// ABOUTME: printed, and only the exact bearer value is accepted.
package io.github.stevdrey.dokene.operations.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class MetricsScrapeTokenTest {
    private static final String TOKEN = "synthetic-scrape-token-0123456789";

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"synthetic-31-characters-long-xx", "synthetic token with spaces 0123456789",
        "synthetic-token-with-a-newline-0123456789\n", "synthetic-token-señal-0123456789abcdef"})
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

        assertThatThrownBy(() -> configuration.metricsScrapeToken(TOKEN, 8080, 8080))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("server.port");
        for (int port : new int[] {-1, 0, 65_536}) {
            assertThatThrownBy(() -> configuration.metricsScrapeToken(TOKEN, port, 8080))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("export.port");
        }
    }
}
