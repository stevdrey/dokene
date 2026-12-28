// ABOUTME: Proves the metrics export over real HTTP (issue 547, ADR 0044): off by default, and when on only a bearer
// ABOUTME: token reads it, only on its own port, only the listed meters, and the alert rules match what is exported.
package io.github.stevdrey.dokene.operations.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import io.github.stevdrey.dokene.DokeneApplication;
import io.github.stevdrey.dokene.audit.security.AuditRequestFilter;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import io.github.stevdrey.dokene.tenant.security.AuthenticatedTenantIdentity;
import io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.servlet.Filter;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.util.TestSocketUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.yaml.snakeyaml.Yaml;

/**
 * Runs the application itself and not {@code @SpringBootTest}: the test support switches metrics exports off, and it
 * adds its properties after {@link MetricsExportEnvironment} has run.
 */
class MetricsExportSystemTest {
    private static final String TOKEN = "synthetic-scrape-token-0123456789";
    private static final Pattern SAMPLE = Pattern.compile("^([a-z_]+)(?:\\{(.*)})? \\S+$");

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static int exportPort;
    private static ConfigurableApplicationContext exporting;

    @BeforeAll
    static void start() throws Exception {
        exportPort = TestSocketUtils.findAvailableTcpPort();
        exporting = run("--dokene.operations.metrics.export.enabled=true",
                "--dokene.operations.metrics.export.port=" + exportPort,
                "--dokene.operations.metrics.export.token=" + TOKEN,
                "--dokene.operations.last-run-stale-after=7m",
                "--dokene.operations.metrics.oldest-due-age-limit=90m");
    }

    @AfterAll
    static void stop() {
        if (exporting != null) {
            exporting.close();
        }
    }

    private static ConfigurableApplicationContext run(String... settings) throws Exception {
        List<String> arguments = new ArrayList<>(List.of("--server.port=0", "--dokene.ai.provider=fake"));
        TenantSecurityIntegrationFixture.configure((name, value) -> arguments.add("--" + name + "=" + value.get()));
        arguments.addAll(List.of(settings));
        return new SpringApplicationBuilder(DokeneApplication.class).run(arguments.toArray(String[]::new));
    }

    @Test
    void theTokenReadsTheListedMetersAndNothingElse() throws Exception {
        HttpResponse<String> response = scrape("Bearer " + TOKEN);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(samples(response.body()).keySet())
                .contains("dokene_followup_backlog_items", "dokene_followup_backlog_oldest_due_age_seconds",
                        "dokene_followup_scheduler_last_ran_age_seconds", "dokene_messaging_provider_health_state",
                        "dokene_operations_metrics_read_failures_total")
                .allMatch(name -> ExportedMeters.ALLOWED.keySet().stream()
                        .anyMatch(meter -> name.startsWith(meter.replace('.', '_'))));
        assertThat(response.body()).doesNotContain("jvm_", "http_server", "hikaricp");
    }

    @Test
    void theConfiguredAlertLimitsAreExported() throws Exception {
        String body = scrape("Bearer " + TOKEN).body();

        assertThat(body).contains("dokene_operations_alert_threshold_seconds{signal=\"LAST_RAN_AGE\"} 420.0",
                "dokene_operations_alert_threshold_seconds{signal=\"OLDEST_DUE_AGE\"} 5400.0",
                "dokene_followup_scheduler_active{stage=\"GENERATION\"} 0.0",
                "dokene_followup_scheduler_active{stage=\"PROCESSING\"} 0.0",
                "dokene_operations_metrics_read_failures_total{source=\"BACKLOG\"} 0.0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Bearer ", "Bearer wrong-scrape-token-0123456789abcd", "Basic dXNlcjpwYXNz"})
    void withoutTheTokenTheScrapeIsRefusedWithAnEmptyBodyAndNoSession(String authorization) throws Exception {
        HttpResponse<String> response = scrape(authorization);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/error", "/actuator", "/actuator/", "/actuator/health", "/actuator/env",
        "/actuator/prometheus/", "/actuator/prometheus/x", "/api/session", "/api/operations/summary",
        "/oauth2/authorization/dokene", "/login", "/webhooks/whatsapp"})
    void theExportPortServesNoOtherPath(String path) throws Exception {
        assertThat(send(exportPort, path, "GET", "").statusCode()).isEqualTo(401);
        assertThat(send(exportPort, path, "GET", "Bearer " + TOKEN).statusCode()).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "DELETE", "HEAD", "OPTIONS"})
    void onlyGetIsServed(String method) throws Exception {
        for (String authorization : new String[] {"", "Bearer " + TOKEN}) {
            HttpResponse<String> response = send(exportPort, "/actuator/prometheus", method, authorization);
            assertThat(response.statusCode()).isIn(401, 403);
            assertThat(response.body()).isEmpty();
            assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
        }
    }

    @Test
    void theApplicationPortNeverServesTheMetersNotEvenWithTheToken() throws Exception {
        HttpResponse<String> response =
                send(applicationPort(exporting), "/actuator/prometheus", "GET", "Bearer " + TOKEN);

        assertThat(response.statusCode()).isIn(302, 401, 403);
        assertThat(response.body()).doesNotContain("dokene_");
    }

    @Test
    void aSignedInTenantMemberCannotReadTheMetersOnEitherPort() throws Exception {
        // 404 and not 403: the member passes the security chain, and there is no endpoint behind it.
        assertThat(asTenantOwner(exporting, "/actuator/prometheus").getStatus()).isEqualTo(404);

        // The same signed in session presented to the management port, through the application's real filter chains.
        WebApplicationContext management = mock(WebApplicationContext.class,
                withSettings().extraInterfaces(WebServerApplicationContext.class));
        when(((WebServerApplicationContext) management).getServerNamespace()).thenReturn("management");
        MockServletContext servletContext = new MockServletContext();
        servletContext.setAttribute(WebApplicationContext.ROOT_WEB_APPLICATION_CONTEXT_ATTRIBUTE, management);
        MockHttpServletRequest request =
                new MockHttpServletRequest(servletContext, "GET", "/actuator/prometheus");
        request.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(new TestingAuthenticationToken("member", null, "ROLE_OWNER")));
        MockHttpServletResponse onTheManagementPort = new MockHttpServletResponse();
        MockFilterChain endpoint = new MockFilterChain();
        exporting.getBean("springSecurityFilterChain", Filter.class)
                .doFilter(request, onTheManagementPort, endpoint);

        assertThat(onTheManagementPort.getStatus()).isEqualTo(401);
        assertThat(endpoint.getRequest()).as("the endpoint was not reached").isNull();
    }

    @Test
    void offByDefaultThereIsNoExporterNoListenerAndNoReadableEndpointWhateverTheManagementSettings() throws Exception {
        int unused = TestSocketUtils.findAvailableTcpPort();
        try (ConfigurableApplicationContext standard = run("--dokene.operations.metrics.export.port=" + unused,
                "--dokene.operations.metrics.export.token=" + TOKEN,
                "--management.endpoints.web.exposure.include=prometheus,metrics",
                "--management.endpoint.metrics.access=read-only",
                "--management.endpoint.prometheus.access=read-only",
                "--management.prometheus.metrics.export.enabled=true")) {
            assertThat(standard.getBeansOfType(PrometheusMeterRegistry.class)).isEmpty();
            assertThat(standard.getBeansOfType(MetricsScrapeToken.class)).isEmpty();
            assertThatThrownBy(() -> send(unused, "/actuator/prometheus", "GET", "Bearer " + TOKEN))
                    .isInstanceOf(ConnectException.class);
            HttpResponse<String> response =
                    send(applicationPort(standard), "/actuator/prometheus", "GET", "Bearer " + TOKEN);
            assertThat(response.statusCode()).isIn(302, 401, 403);
            for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics",
                "/actuator/metrics/dokene.followup.backlog.items"}) {
                assertThat(asTenantOwner(standard, path).getStatus()).as(path).isEqualTo(404);
            }
        }
    }

    @Test
    void theExportDoesNotStartWithoutAToken() {
        assertThatThrownBy(() -> run("--dokene.operations.metrics.export.enabled=true",
                "--dokene.operations.metrics.export.port=" + TestSocketUtils.findAvailableTcpPort()))
                .hasStackTraceContaining("dokene.operations.metrics.export.token must be at least 32");
    }

    @Test
    void aTokenThatReadsAsAnExpressionStopsStartupWithoutBeingPrinted() {
        assertThatThrownBy(() -> run("--dokene.operations.metrics.export.enabled=true",
                "--dokene.operations.metrics.export.port=" + TestSocketUtils.findAvailableTcpPort(),
                "--DOKENE_OPERATIONS_METRICS_EXPORT_TOKEN=synthetic-token-#{-0123456789-abcdef"))
                .satisfies(failure -> assertThat(org.assertj.core.util.Throwables.getStackTrace(failure))
                        .contains("dokene.operations.metrics.export.token must be at least 32")
                        .doesNotContain("synthetic-token"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyAlertRuleReadsAnExportedMeterWithAnExportedLabelValue() throws Exception {
        Map<String, Set<String>> exported = samples(scrape("Bearer " + TOKEN).body());
        Map<String, Object> file = new Yaml().load(Files.readString(Path.of(
                System.getProperty("dokene.test.alert-rules"))));
        List<Map<String, Object>> rules = ((List<Map<String, Object>>) file.get("groups")).stream()
                .flatMap(group -> ((List<Map<String, Object>>) group.get("rules")).stream()).toList();

        assertThat(rules).extracting(rule -> rule.get("alert")).contains("DokeneSchedulerStale",
                "DokeneOldestDueWorkTooOld", "DokeneMetricsReadFailing", "DokeneProviderUnhealthy");
        Pattern selector = Pattern.compile("(dokene_[a-z_]+)(?:\\{([a-z]+)=~?\"([^\"]+)\"})?");
        for (Map<String, Object> rule : rules) {
            Matcher used = selector.matcher((String) rule.get("expr"));
            while (used.find()) {
                assertThat(exported).as("%s", rule.get("alert")).containsKey(used.group(1));
                if (used.group(2) != null) {
                    for (String value : used.group(3).split("\\|")) {
                        assertThat(exported.get(used.group(1))).as("%s", rule.get("alert"))
                                .anyMatch(labels -> labels.contains(used.group(2) + "=\"" + value + "\""));
                    }
                }
            }
            String runbook = ((Map<String, String>) rule.get("annotations")).get("runbook");
            assertThat(Path.of("..", runbook)).as("%s", rule.get("alert")).exists();
        }
    }

    /** A path asked for on the application port by a signed in owner with a selected tenant. */
    private static MockHttpServletResponse asTenantOwner(ConfigurableApplicationContext context, String path)
            throws Exception {
        TenantContextProvider contexts = context.getBean(TenantContextProvider.class);
        Tenant tenant = TenantSecurityIntegrationFixture.seedTenant(context.getBean(TenantRepository.class), contexts,
                "Metrics export", Instant.now());
        IdentityId identity = new IdentityId(UUID.randomUUID());
        TenantSecurityIntegrationFixture.seedMembership(context.getBean(TenantMembershipRepository.class), contexts,
                tenant.id(), identity, TenantRole.OWNER, Instant.now());
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .addFilters(context.getBean(AuditRequestFilter.class)).apply(springSecurity()).build()
                .perform(get(path).header("X-Tenant-Id", tenant.id().value().toString())
                        .with(authentication(UsernamePasswordAuthenticationToken.authenticated(
                                new Owner(identity), null, List.of()))))
                .andReturn().getResponse();
    }

    private record Owner(IdentityId identityId) implements AuthenticatedTenantIdentity {
    }

    /** Sample name to the label sets it was exported with. */
    private static Map<String, Set<String>> samples(String body) {
        return body.lines().filter(line -> !line.startsWith("#")).map(line -> {
            Matcher sample = SAMPLE.matcher(line);
            assertThat(sample.matches()).as(line).isTrue();
            return sample.toMatchResult();
        }).collect(Collectors.groupingBy(sample -> sample.group(1), Collectors.mapping(
                sample -> sample.group(2) == null ? "" : sample.group(2), Collectors.toSet())));
    }

    private static int applicationPort(ConfigurableApplicationContext context) {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    private static HttpResponse<String> scrape(String authorization) throws IOException, InterruptedException {
        return send(exportPort, "/actuator/prometheus", "GET", authorization);
    }

    private static HttpResponse<String> send(int port, String path, String method, String authorization)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (!authorization.isEmpty()) {
            request.header("Authorization", authorization);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
