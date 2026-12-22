// ABOUTME: Turns the one switch dokene.operations.metrics.export.enabled (issue 547, ADR 0044) into the management
// ABOUTME: settings of the scrape listener, above every other source. Off, the default, it pins the scrape shut.
package io.github.stevdrey.dokene.operations.export;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * The settings only protect together (own port, loopback address, one endpoint, read only), so a deployment sets
 * the switch and cannot leave one of them out or override it with a {@code MANAGEMENT_*} variable. The values are
 * checked by {@link MetricsExportConfiguration}, which stops startup.
 */
public final class MetricsExportEnvironment implements EnvironmentPostProcessor, Ordered {
    static final String PREFIX = "dokene.operations.metrics.export.";
    static final String ENABLED = PREFIX + "enabled";
    static final String PORT = PREFIX + "port";
    static final String ADDRESS = PREFIX + "address";
    static final String TOKEN = PREFIX + "token";
    /** The name application.yml reads the token from: an environment variable or a mounted secret file. */
    static final String TOKEN_VARIABLE = "DOKENE_OPERATIONS_METRICS_EXPORT_TOKEN";
    static final int DEFAULT_PORT = 9464;
    static final String LOOPBACK = "127.0.0.1";
    static final String PROPERTY_SOURCE = "dokeneMetricsExport";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.getProperty(ENABLED, Boolean.class, false)) {
            // Otherwise MANAGEMENT_* overrides could serve the unfiltered registry on the application port,
            // through the scrape or through Spring Boot's own metrics endpoint.
            environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE, Map.of(
                    "management.endpoint.metrics.access", "none",
                    "management.endpoint.prometheus.access", "none",
                    "management.prometheus.metrics.export.enabled", "false")));
            return;
        }
        String address = environment.getProperty(ADDRESS, "");
        Map<String, Object> settings = new LinkedHashMap<>();
        // Normalized, so the conditions below see the same answer for "yes" or "on" as this class did.
        settings.put(ENABLED, "true");
        settings.put("management.server.port", environment.getProperty(PORT, Integer.class, DEFAULT_PORT));
        // A blank address would bind every interface.
        settings.put("management.server.address", address.isBlank() ? LOOPBACK : address.strip());
        settings.put("management.server.base-path", "");
        settings.put("management.endpoints.access.default", "none");
        settings.put("management.endpoints.web.base-path", "/actuator");
        settings.put("management.endpoints.web.path-mapping.prometheus", "prometheus");
        settings.put("management.endpoints.web.discovery.enabled", "false");
        settings.put("management.endpoints.web.exposure.include", "prometheus");
        settings.put("management.endpoint.metrics.access", "none");
        settings.put("management.endpoint.prometheus.access", "read-only");
        settings.put("management.prometheus.metrics.export.enabled", "true");
        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE, settings));
    }

    /** After the configuration files are read, since the switch is declared in application.yml. */
    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }
}
