// ABOUTME: The scrape listener of the operations meters (issue 547, ADR 0044), present only when the export is on:
// ABOUTME: validates its settings, limits the registry to the exported meters and guards the whole management port.
package io.github.stevdrey.dokene.operations.export;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.util.WebUtils;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = Type.SERVLET)
@ConditionalOnProperty(name = MetricsExportEnvironment.ENABLED, havingValue = "true")
class MetricsExportConfiguration {
    static final String SCRAPE_PATH = "/actuator/prometheus";
    /** The namespace Spring Boot gives the context that serves a separate management port. */
    private static final String MANAGEMENT_NAMESPACE = "management";

    /**
     * Not a properties record: a record prints its components, and the token must not reach a log.
     *
     * @throws IllegalStateException when a setting would expose the meters, which stops the application
     */
    @Bean
    MetricsScrapeToken metricsScrapeToken(
            ConfigurableEnvironment environment,
            @Value("${management.server.port}") int exportPort,
            @Value("${server.port:8080}") int applicationPort) {
        if (exportPort < 1 || exportPort > 65_535) {
            throw new IllegalStateException(MetricsExportEnvironment.PORT + " must be between 1 and 65535");
        }
        // On the application's own port the endpoint would sit on the tenant facing surface.
        if (exportPort == applicationPort) {
            throw new IllegalStateException(MetricsExportEnvironment.PORT + " must differ from server.port");
        }
        return new MetricsScrapeToken(token(environment));
    }

    /**
     * Not {@code @Value}, which would evaluate a "#{" inside the token and quote the token in its error. A "${" is
     * refused too: Spring would replace it silently, or quote the token when it cannot.
     */
    private static String token(ConfigurableEnvironment environment) {
        boolean placeholder = environment.getPropertySources().stream()
                .map(source -> source.getProperty(MetricsExportEnvironment.TOKEN_VARIABLE))
                .anyMatch(value -> value != null && value.toString().contains("${"));
        if (!placeholder) {
            try {
                return environment.getProperty(MetricsExportEnvironment.TOKEN, "");
            } catch (IllegalArgumentException quotesTheToken) {
                // Not passed on as the cause: its message holds the value.
            }
        }
        throw new IllegalStateException(MetricsExportEnvironment.TOKEN + " must not contain a placeholder");
    }

    /**
     * @throws IllegalStateException when a setting would leave the scrape without meters: a global tag makes each one
     *         unlisted, and a disabled meter is not registered. The alert rules would then have nothing to compare.
     */
    @Bean
    MeterRegistryCustomizer<PrometheusMeterRegistry> exportedMetersOnly(Environment environment) {
        for (String setting : new String[] {"management.metrics.tags", "management.metrics.enable"}) {
            if (!Binder.get(environment).bind(setting, Bindable.mapOf(String.class, String.class))
                    .orElse(Map.of()).isEmpty()) {
                throw new IllegalStateException(setting + " must not be set when the metrics export is enabled");
            }
        }
        return registry -> registry.config().meterFilter(new ExportedMeters());
    }

    /**
     * Serves every request of the management port and none of the application port, whatever the path, so neither the
     * login routes nor the webhook of the other chains answer there. Only the scrape with the token gets through.
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain metricsExportSecurityFilterChain(HttpSecurity http, MetricsScrapeToken token)
            throws Exception {
        RequestMatcher managementPort = request -> {
            WebApplicationContext context =
                    WebApplicationContextUtils.getWebApplicationContext(request.getServletContext());
            return WebServerApplicationContext.hasServerNamespace(context, MANAGEMENT_NAMESPACE);
        };
        RequestMatcher scrape = request -> HttpMethod.GET.matches(request.getMethod())
                && SCRAPE_PATH.equals(request.getRequestURI());
        // Set by the container, never by a client, when a scrape this chain let through failed: it stays a 500.
        RequestMatcher containerErrorPage =
                request -> request.getAttribute(WebUtils.ERROR_STATUS_CODE_ATTRIBUTE) != null;
        http.securityMatcher(managementPort)
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(containerErrorPage).permitAll()
                        .requestMatchers(scrape).authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(new MetricsScrapeAuthenticationFilter(token), AnonymousAuthenticationFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .securityContext(context -> context.disable())
                // Stays on, like the webhook chain: no other method is served, so none ever needs a valid token. The
                // default repository would answer a refused POST with a new session.
                .csrf(csrf -> csrf.csrfTokenRepository(new SessionFreeCsrfTokenRepository()))
                .cors(cors -> cors.disable())
                .requestCache(cache -> cache.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, denied) -> {
                            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                            response.setStatus(HttpStatus.UNAUTHORIZED.value());
                        })
                        .accessDeniedHandler((request, response, denied) ->
                                response.setStatus(HttpStatus.FORBIDDEN.value())));
        return http.build();
    }

    /** Issues a throwaway token and stores none, so no request can ever present a matching one. */
    private static final class SessionFreeCsrfTokenRepository implements CsrfTokenRepository {
        @Override
        public CsrfToken generateToken(HttpServletRequest request) {
            return new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", UUID.randomUUID().toString());
        }

        @Override
        public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
        }

        @Override
        public CsrfToken loadToken(HttpServletRequest request) {
            return null;
        }
    }
}
