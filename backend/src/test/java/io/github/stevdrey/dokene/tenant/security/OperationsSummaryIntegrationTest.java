// ABOUTME: Proves the operations summary against PostgreSQL (spec 0025 slice A): the exact backlog counts and cap,
// ABOUTME: tenant isolation, roles, the run row from a scheduled tick to the HTTP answer, section isolation, the call
// ABOUTME: budget with zero statements after a refusal, and that no identifier leaves the response, the row or the logs.
package io.github.stevdrey.dokene.tenant.security;

import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.executeUpdate;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.migrationConnection;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.queryInt;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedMembership;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedTenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.stevdrey.dokene.audit.security.AuditRequestFilter;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.CappedCount;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.FollowUpBacklog;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateGenerator;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingTenants;
import io.github.stevdrey.dokene.followup.application.FollowUpTickObserver;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkAdmission;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkAttemptResult;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedger;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProcessor;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProperties;
import io.github.stevdrey.dokene.followup.application.ScheduledTickDriver;
import io.github.stevdrey.dokene.tenant.security.AuthenticatedTenantIdentity;
import io.github.stevdrey.dokene.tenant.application.TenantAccessDeniedException;
import io.github.stevdrey.dokene.tenant.application.TenantAuthorizationService;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantPermission;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(properties = {"dokene.ai.provider=fake", "dokene.operations.summary.count-cap=3",
    "dokene.operations.summary.read-timeout=500ms", "dokene.operations.summary.actor-calls-per-minute=5"})
@Import(RecordedStatements.Configuration.class)
// This context is used by no other class (its DataSource records statements), so it is not kept in the cache.
@DirtiesContext
class OperationsSummaryIntegrationTest {
    private static final String SUMMARY = "/api/operations/summary";
    private static final String WORKER = "fixture-worker-7f3a";
    private static final String RUN_RECORD_FAILURES = "dokene.operations.run.record.failures";
    /** What marks a statement as issued by the feature, as opposed to the session and membership lookups. */
    private static final List<String> FEATURE_SQL = List.of("follow_up_work_items", "scheduler_runs",
            "provider_health", "statement_timeout");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws SQLException {
        TenantSecurityIntegrationFixture.configure(registry);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
    }

    MockMvc mvc;
    @Autowired WebApplicationContext webApplicationContext;
    @Autowired AuditRequestFilter auditRequestFilter;
    @Autowired TenantRepository tenants;
    @Autowired TenantMembershipRepository memberships;
    @Autowired TenantContextProvider contexts;
    @Autowired FollowUpBacklogReader backlogReader;
    @Autowired FollowUpSchedulingCoordinator configuredScheduler;
    @Autowired List<FollowUpTickObserver> observers;
    @Autowired RecordedStatements statements;
    @Autowired MeterRegistry meters;
    @MockitoSpyBean TenantAuthorizationService authorization;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger applicationLogger = (Logger) LoggerFactory.getLogger("io.github.stevdrey.dokene");
    private final List<String> fixtureIdentifiers = new ArrayList<>();
    private Tenant tenantA;
    private Tenant tenantB;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(auditRequestFilter).apply(springSecurity()).build();
        Instant now = Instant.now();
        tenantA = seedTenant(tenants, contexts, "Operations A " + UUID.randomUUID(), now);
        tenantB = seedTenant(tenants, contexts, "Operations B " + UUID.randomUUID(), now);
        logs.start();
        applicationLogger.addAppender(logs);
    }

    @AfterEach
    void restoreSharedRows() throws SQLException {
        applicationLogger.detachAppender(logs);
        statements.clear();
        // Every integration class shares one database, so the two platform rows go back to their seeded values.
        migrate("DELETE FROM dokene.scheduler_runs");
        migrate("INSERT INTO dokene.scheduler_runs (scheduler) VALUES ('FOLLOW_UP')");
        FollowUpProviderHealthIntegrationTest.restoreSeededHealthRow();
    }

    @Test
    void aMemberSeesTheirOwnBacklogTheLastRunAndTheProviderHealth() throws Exception {
        everyState(tenantA);
        everyState(tenantB);
        migrate("""
                UPDATE dokene.provider_health
                SET state = 'UNAVAILABLE', state_changed_at = now(), last_signal_at = now(),
                    last_signal_kind = 'OUTAGE', consecutive_outage_signals = 3, first_outage_signal_at = now(),
                    cool_down_until = now() + interval '5 minutes', cool_down_step = 1
                WHERE provider = 'META_WHATSAPP'
                """);

        summary(member(tenantA, TenantRole.OPERATOR), tenantA)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.*", hasSize(3)))
                .andExpect(jsonPath("$.backlog.*", hasSize(8)))
                .andExpect(jsonPath("$.backlog.availability").value("AVAILABLE"))
                .andExpect(jsonPath("$.backlog.pending.count").value(2))
                .andExpect(jsonPath("$.backlog.pending.capped").value(false))
                .andExpect(jsonPath("$.backlog.due.count").value(2))
                .andExpect(jsonPath("$.backlog.claimed.count").value(2))
                .andExpect(jsonPath("$.backlog.expiredClaims.count").value(1))
                .andExpect(jsonPath("$.backlog.retry.count").value(2))
                .andExpect(jsonPath("$.backlog.exhausted.count").value(1))
                .andExpect(jsonPath("$.backlog.exhausted.capped").value(false))
                // The oldest due row became claimable 340 seconds before it was inserted.
                .andExpect(jsonPath("$.backlog.oldestDueAgeSeconds", allOf(greaterThanOrEqualTo(340), lessThan(400))))
                .andExpect(jsonPath("$.lastRun.*", hasSize(2)))
                .andExpect(jsonPath("$.lastRun.availability").value("AVAILABLE"))
                // No tick was ever recorded and the scheduler is off on this instance.
                .andExpect(jsonPath("$.lastRun.state").value("DISABLED"))
                .andExpect(jsonPath("$.providerHealth.*", hasSize(4)))
                .andExpect(jsonPath("$.providerHealth.availability").value("AVAILABLE"))
                .andExpect(jsonPath("$.providerHealth.provider").value("META_WHATSAPP"))
                .andExpect(jsonPath("$.providerHealth.state").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.providerHealth.stateChangedAt",
                        matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z")));
    }

    @Test
    void aRowDueInTheFutureOrALeaseStillRunningIsNotCountedAsDueOrExpired() throws Exception {
        item(tenantA, "PENDING", 2, 0);
        item(tenantA, "RETRY_DUE", 2, 0);
        item(tenantA, "CLAIMED", 0, 2);
        item(tenantA, "COMPLETED", -60, 0);

        summary(member(tenantA, TenantRole.VIEWER), tenantA)
                .andExpect(jsonPath("$.backlog.pending.count").value(1))
                .andExpect(jsonPath("$.backlog.retry.count").value(1))
                .andExpect(jsonPath("$.backlog.claimed.count").value(1))
                .andExpect(jsonPath("$.backlog.due.count").value(0))
                .andExpect(jsonPath("$.backlog.expiredClaims.count").value(0))
                .andExpect(jsonPath("$.backlog.exhausted.count").value(0))
                .andExpect(jsonPath("$.backlog.oldestDueAgeSeconds").value(nullValue()));
    }

    @Test
    void anEmptyTenantReadsZeroEverywhereAndNoAge() throws Exception {
        everyState(tenantB);

        summary(member(tenantA, TenantRole.VIEWER), tenantA)
                .andExpect(status().isOk())
                // The age is present and null, not left out.
                .andExpect(jsonPath("$.backlog.*", hasSize(8)))
                .andExpect(jsonPath("$.backlog.oldestDueAgeSeconds").value(nullValue()))
                .andExpect(jsonPath("$.backlog.pending.count").value(0))
                .andExpect(jsonPath("$.backlog.pending.capped").value(false))
                .andExpect(jsonPath("$.backlog.due.count").value(0))
                .andExpect(jsonPath("$.backlog.claimed.count").value(0))
                .andExpect(jsonPath("$.backlog.expiredClaims.count").value(0))
                .andExpect(jsonPath("$.backlog.retry.count").value(0))
                .andExpect(jsonPath("$.backlog.exhausted.count").value(0));
    }

    @Test
    void aCountAboveTheCapReadsAsTheCapAndCapped() throws Exception {
        for (int index = 0; index < 5; index++) {
            item(tenantA, "PENDING", 3600, 0);
        }
        for (int index = 0; index < 3; index++) {
            item(tenantA, "RETRY_DUE", 3600, 0);
        }

        summary(member(tenantA, TenantRole.ADMIN), tenantA)
                .andExpect(jsonPath("$.backlog.pending.count").value(3))
                .andExpect(jsonPath("$.backlog.pending.capped").value(true))
                // Exactly at the cap is not capped.
                .andExpect(jsonPath("$.backlog.retry.count").value(3))
                .andExpect(jsonPath("$.backlog.retry.capped").value(false))
                .andExpect(jsonPath("$.backlog.due.count").value(0))
                .andExpect(jsonPath("$.backlog.due.capped").value(false));
    }

    @Test
    void anotherTenantsRowsNeverChangeTheSummary() throws Exception {
        item(tenantA, "PENDING", 3600, 0);
        item(tenantA, "CLAIMED", 0, 600);
        item(tenantA, "EXHAUSTED", -60, 0);
        IdentityId viewer = member(tenantA, TenantRole.VIEWER);
        String before = summary(viewer, tenantA).andReturn().getResponse().getContentAsString();

        everyState(tenantB);
        everyState(tenantB);

        assertThat(summary(viewer, tenantA).andReturn().getResponse().getContentAsString()).isEqualTo(before)
                .contains("\"pending\":{\"count\":1,\"capped\":false}");
        // Row level security alone also hides them: asking for tenant B's backlog under tenant A's scope, or under
        // no scope at all, counts nothing.
        FollowUpBacklog empty = new FollowUpBacklog(zero(), zero(), zero(), zero(), zero(), zero(), Optional.empty());
        assertThat(contexts.callWithTenantId(tenantA.id(), () -> backlogReader.read(tenantB.id(), 3)))
                .isEqualTo(empty);
        assertThat(backlogReader.read(tenantB.id(), 3)).isEqualTo(empty);
        assertThat(contexts.callWithTenantId(tenantB.id(), () -> backlogReader.read(tenantB.id(), 3)).pending())
                .isEqualTo(new CappedCount(3, true));
    }

    @ParameterizedTest
    @EnumSource(TenantRole.class)
    void everyRoleMayRead(TenantRole role) throws Exception {
        summary(member(tenantA, role), tenantA).andExpect(status().isOk());
    }

    @Test
    void aCallerWithoutASessionOrWithoutThePermissionGetsAnEmptyRefusal() throws Exception {
        mvc.perform(get(SUMMARY).header("X-Tenant-Id", tenantA.id().value()))
                .andExpect(status().isUnauthorized()).andExpect(content().string(""));

        IdentityId viewer = member(tenantA, TenantRole.VIEWER);
        doThrow(new TenantAccessDeniedException()).when(authorization)
                .requirePermission(TenantPermission.FOLLOWUP_READ);
        statements.clear();
        summary(viewer, tenantA).andExpect(status().isForbidden()).andExpect(content().string(""));
        assertThat(featureStatements()).isEmpty();
    }

    @Test
    void aCallerWhoIsNotAMemberOfTheSelectedTenantIsRefusedBeforeAnyQuery() throws Exception {
        IdentityId outsider = member(tenantB, TenantRole.OWNER);
        everyState(tenantA);
        statements.clear();

        summary(outsider, tenantA).andExpect(status().isForbidden()).andExpect(content().string(""));

        assertThat(featureStatements()).isEmpty();
    }

    @Test
    void aRequestWithNoSelectedTenantRunsNoQuery() throws Exception {
        IdentityId viewer = member(tenantA, TenantRole.VIEWER);
        statements.clear();

        mvc.perform(get(SUMMARY).with(user(viewer))).andExpect(status().isForbidden())
                .andExpect(content().string(""));
        // A malformed selector is refused the same way, with the tenant module's own status.
        mvc.perform(get(SUMMARY).with(user(viewer)).header("X-Tenant-Id", "not-a-tenant-id"))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));

        assertThat(featureStatements()).isEmpty();
    }

    @Test
    void aScheduledTickIsRecordedAndShownAsTheLastRunState() throws Exception {
        IdentityId viewer = member(tenantA, TenantRole.VIEWER);

        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));
        assertThat(runRow()).isEqualTo("RAN|recorded|ran|false");
        // A fresh row written by an instance that runs the scheduler is reported as it is, though this one is off.
        summary(viewer, tenantA).andExpect(jsonPath("$.lastRun.state").value("OK"));

        migrate("UPDATE dokene.scheduler_runs SET last_ran_at = TIMESTAMPTZ '2026-01-01T00:00:00Z'");
        ScheduledTickDriver.run(scheduler((after, limit) -> {
            throw new IllegalStateException("the tenant page cannot be read");
        }));
        assertThat(runRow()).isEqualTo("TENANTS_UNAVAILABLE|recorded|2026-01-01|false");
        summary(viewer, tenantA).andExpect(jsonPath("$.lastRun.state").value("FAILED"));

        ScheduledTickDriver.run(scheduler((after, limit) -> {
            throw new AssertionError("an uncaught tick failure");
        }));
        assertThat(runRow()).isEqualTo("FAILED|recorded|2026-01-01|false");
        summary(viewer, tenantA).andExpect(jsonPath("$.lastRun.state").value("FAILED"));

        // Older than the stale threshold, and the scheduler is off here: the row no longer says anything fresh.
        migrate("UPDATE dokene.scheduler_runs SET last_recorded_at = now() - interval '6 minutes'");
        summary(viewer, tenantA).andExpect(jsonPath("$.lastRun.state").value("DISABLED"))
                .andExpect(jsonPath("$.lastRun.*", hasSize(2)));
    }

    @Test
    void aDisabledSchedulerIssuesNoStatementAndLeavesTheRowAlone() throws Exception {
        statements.clear();

        ScheduledTickDriver.run(configuredScheduler);

        assertThat(statements.onThisThread()).isEmpty();
        assertThat(runRow()).isEqualTo("null|never|never|false");
        // The same counter does see a tick that ran.
        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));
        assertThat(statements.onThisThread()).anyMatch(sql -> sql.contains("scheduler_runs"));
    }

    @Test
    void aLockedRunRowCostsABoundedWaitAndNeverStopsTheScheduler() throws Exception {
        FollowUpSchedulingCoordinator scheduler = scheduler((after, limit) -> List.of());
        double failuresBefore = meters.counter(RUN_RECORD_FAILURES).count();

        try (Connection other = migrationConnection()) {
            other.setAutoCommit(false);
            queryInt(other, "SELECT 1 FROM dokene.scheduler_runs WHERE scheduler = 'FOLLOW_UP' FOR UPDATE");
            Instant started = Instant.now();
            ScheduledTickDriver.run(scheduler);
            // The lock wait is cut at the read timeout of 500 ms.
            assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(5));
            other.rollback();
        }
        assertThat(meters.counter(RUN_RECORD_FAILURES).count()).isEqualTo(failuresBefore + 1);
        assertThat(runRow()).isEqualTo("null|never|never|false");
        assertThat(runNotRecordedLines()).hasSize(1);

        // The next tick runs and is recorded.
        ScheduledTickDriver.run(scheduler);
        assertThat(runRow()).isEqualTo("RAN|recorded|ran|false");
    }

    @Test
    void aMissingRunRowCountsAsAFailedWrite() throws Exception {
        double failuresBefore = meters.counter(RUN_RECORD_FAILURES).count();
        migrate("DELETE FROM dokene.scheduler_runs");

        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));

        assertThat(meters.counter(RUN_RECORD_FAILURES).count()).isEqualTo(failuresBefore + 1);
        assertThat(runNotRecordedLines()).hasSize(1);
        // With no row the section cannot be read, and that is never shown as a state.
        summary(member(tenantA, TenantRole.VIEWER), tenantA).andExpect(status().isOk())
                .andExpect(jsonPath("$.lastRun.*", hasSize(1)))
                .andExpect(jsonPath("$.lastRun.availability").value("UNAVAILABLE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"follow_up_work_items:backlog", "scheduler_runs:lastRun", "provider_health:providerHealth"})
    void aSectionThatCannotBeReadInTimeIsUnavailableAndTheOthersAnswer(String tableAndSection) throws Exception {
        String table = tableAndSection.split(":")[0];
        String section = tableAndSection.split(":")[1];
        item(tenantA, "PENDING", 3600, 0);
        IdentityId viewer = member(tenantA, TenantRole.VIEWER);
        double unavailableBefore = sectionReads(section, "UNAVAILABLE");
        double storeFailuresBefore = providerHealthStoreReadFailures();
        int logsBefore;
        synchronized (logs) {
            // Logback appends under the appender's own lock; other application threads may log meanwhile.
            logsBefore = logs.list.size();
        }

        String body;
        try (Connection other = migrationConnection()) {
            other.setAutoCommit(false);
            // A row lock does not block a plain read; a table lock does, until the section's statement timeout.
            executeUpdate(other, "LOCK TABLE dokene." + table + " IN ACCESS EXCLUSIVE MODE");
            Instant started = Instant.now();
            body = summary(viewer, tenantA).andExpect(status().isOk())
                    .andExpect(jsonPath("$." + section + ".*", hasSize(1)))
                    .andExpect(jsonPath("$." + section + ".availability").value("UNAVAILABLE"))
                    .andExpect(jsonPath("$..[?(@.availability == 'AVAILABLE')]", hasSize(2)))
                    .andReturn().getResponse().getContentAsString();
            // The section's own read timeout of 500 ms cuts the wait, not the far longer one of the connection pool.
            assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(5));
            other.rollback();
        }

        assertThat(body).contains("\"" + section + "\":{\"availability\":\"UNAVAILABLE\"}");
        assertThat(sectionReads(section, "UNAVAILABLE")).isEqualTo(unavailableBefore + 1);
        // The feature's own log lines hold closed values and class names only.
        List<ILoggingEvent> logged;
        synchronized (logs) {
            logged = List.copyOf(logs.list.subList(logsBefore, logs.list.size()));
        }
        assertThat(logged).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(line -> line.contains(tenantA.id().value().toString()));
        // One failed read is one warning (issue 545). The provider health store already logs and counts its own read
        // failure, so the summary adds no second line; that store meter still moves, because the read really failed.
        // MockMvc serves the request on this thread, so a warning of another application thread is not counted.
        String requestThread = Thread.currentThread().getName();
        List<String> warnings = logged.stream().filter(event -> event.getLevel() == Level.WARN)
                .filter(event -> requestThread.equals(event.getThreadName()))
                .map(ILoggingEvent::getFormattedMessage).toList();
        if (section.equals("providerHealth")) {
            assertThat(warnings).singleElement().asString()
                    .startsWith("Provider health not readable; provider=META_WHATSAPP, errorType=");
            assertThat(providerHealthStoreReadFailures()).isEqualTo(storeFailuresBefore + 1);
        } else {
            assertThat(warnings).singleElement().asString()
                    .startsWith("Operations summary section unavailable; section=");
            assertThat(providerHealthStoreReadFailures()).isEqualTo(storeFailuresBefore);
        }
    }

    private double providerHealthStoreReadFailures() {
        return meters.counter("dokene.messaging.provider.health.store.failures", "provider", "META_WHATSAPP",
                "operation", "READ").count();
    }

    @Test
    void aCallOverTheBudgetIsRefusedWithoutAnyStatement() throws Exception {
        IdentityId busy = member(tenantA, TenantRole.OPERATOR);
        IdentityId colleague = member(tenantA, TenantRole.OPERATOR);
        statements.clear();
        for (int call = 0; call < 5; call++) {
            summary(busy, tenantA).andExpect(status().isOk());
        }
        // The counter does see the statements of an admitted call.
        assertThat(featureStatements()).hasSizeGreaterThanOrEqualTo(6 * 5);
        double refusalsBefore = meters.counter("dokene.operations.summary.refusals").count();
        statements.clear();

        summary(busy, tenantA).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", matchesPattern("[1-9]\\d*")))
                .andExpect(content().string(""));

        assertThat(featureStatements()).isEmpty();
        assertThat(meters.counter("dokene.operations.summary.refusals").count()).isEqualTo(refusalsBefore + 1);
        summary(colleague, tenantA).andExpect(status().isOk());
    }

    @Test
    void noIdentifierLeavesTheResponseTheRunRowOrTheLogs() throws Exception {
        everyState(tenantA);
        IdentityId viewer = member(tenantA, TenantRole.VIEWER);
        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));

        String body = summary(viewer, tenantA).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        fixtureIdentifiers.add(tenantA.id().value().toString());
        fixtureIdentifiers.add(viewer.value().toString());
        assertThat(fixtureIdentifiers).hasSizeGreaterThan(20).contains(WORKER);
        assertThat(body).doesNotContain(fixtureIdentifiers).doesNotContain("lastSignal", "coolDown", "cutShort",
                "tenant", "worker");
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.contains("perations") || line.contains("cheduler"))
                .allSatisfy(line -> assertThat(line).doesNotContain(fixtureIdentifiers));
        try (Connection migration = migrationConnection()) {
            // The run row has exactly these columns: no tenant and no count can be stored in it.
            assertThat(queryInt(migration, """
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'dokene' AND table_name = 'scheduler_runs' AND column_name NOT IN
                        ('scheduler', 'last_outcome', 'last_recorded_at', 'last_ran_at', 'last_cut_short')
                    """)).isZero();
            assertThat(queryInt(migration, "SELECT count(*) FROM dokene.scheduler_runs")).isEqualTo(1);
            // The runtime role may read and update the row, and can neither add a scheduler nor delete one.
            try (var grants = migration.createStatement().executeQuery("""
                    SELECT string_agg(privilege_type, ',' ORDER BY privilege_type)
                    FROM information_schema.role_table_grants
                    WHERE grantee = 'dokene_runtime' AND table_schema = 'dokene' AND table_name = 'scheduler_runs'
                    """)) {
                assertThat(grants.next()).isTrue();
                assertThat(grants.getString(1)).isEqualTo("SELECT,UPDATE");
            }
        }
    }

    /** The recorder's warning for a write that did not land: the closed outcome and an exception class, no more. */
    private List<String> runNotRecordedLines() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.startsWith("Scheduler run not recorded"))
                .peek(line -> assertThat(line).matches(
                        "Scheduler run not recorded; outcome=RAN, exceptionClass=[A-Za-z0-9_.$]+"))
                .toList();
    }

    private List<String> featureStatements() {
        return statements.onThisThread().stream()
                .filter(sql -> FEATURE_SQL.stream().anyMatch(sql::contains)).toList();
    }

    private double sectionReads(String section, String availability) {
        String tag = switch (section) {
            case "backlog" -> "BACKLOG";
            case "lastRun" -> "LAST_RUN";
            default -> "PROVIDER_HEALTH";
        };
        return meters.counter("dokene.operations.summary.sections", "section", tag, "availability", availability)
                .count();
    }

    /** A scheduler that is switched on, sees the given tenant page and reports to the application's observers. */
    private FollowUpSchedulingCoordinator scheduler(FollowUpSchedulingTenants page) {
        return new FollowUpSchedulingCoordinator(page, mock(FollowUpCandidateGenerator.class),
                mock(FollowUpWorkLedger.class), mock(FollowUpWorkProcessor.class),
                lease -> new FollowUpWorkAttemptResult.Completed(),
                new StaticListableBeanFactory().getBeanProvider(FollowUpWorkAdmission.class), contexts,
                new FollowUpSchedulerProperties(true, true, true, null, 10, 5, null, null, "operations-test"),
                new FollowUpWorkProperties(20, null, null), Clock.systemUTC(), observers);
    }

    /** The run row as outcome, recorded or never, the ran date or never, and the cut short flag. */
    private String runRow() throws SQLException {
        try (Connection migration = migrationConnection(); var statement = migration.createStatement();
                var row = statement.executeQuery("""
                        SELECT last_outcome, last_recorded_at, last_ran_at, last_cut_short,
                               last_ran_at > now() - interval '1 minute' AS ran_now
                        FROM dokene.scheduler_runs WHERE scheduler = 'FOLLOW_UP'
                        """)) {
            assertThat(row.next()).isTrue();
            String ran = row.getTimestamp("last_ran_at") == null ? "never"
                    : row.getBoolean("ran_now") ? "ran" : row.getTimestamp("last_ran_at").toInstant().toString()
                            .substring(0, 10);
            return row.getString("last_outcome") + "|" + (row.getTimestamp("last_recorded_at") == null ? "never"
                    : "recorded") + "|" + ran + "|" + row.getBoolean("last_cut_short");
        }
    }

    /**
     * Two pending, two retry, two claimed (one expired), one exhausted and one completed item. An exhausted item that
     * was collapsed into another cannot be stored: ck_follow_up_work_items_collapsed allows it only when completed.
     */
    private void everyState(Tenant tenant) throws SQLException {
        item(tenant, "PENDING", -340, 0);
        item(tenant, "PENDING", 3600, 0);
        item(tenant, "RETRY_DUE", -10, 0);
        item(tenant, "RETRY_DUE", 3600, 0);
        item(tenant, "CLAIMED", 0, 600);
        item(tenant, "CLAIMED", 0, -5);
        item(tenant, "EXHAUSTED", -60, 0);
        item(tenant, "COMPLETED", -60, 0);
    }

    /** One work item with a customer and a candidate of its own, written past row level security. */
    private void item(Tenant tenant, String state, int availableInSeconds, int leaseEndsInSeconds)
            throws SQLException {
        UUID customer = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        UUID claimToken = UUID.randomUUID();
        fixtureIdentifiers.addAll(List.of(customer.toString(), candidate.toString(), claimToken.toString(), WORKER));
        boolean claimed = state.equals("CLAIMED");
        boolean finished = state.equals("EXHAUSTED") || state.equals("COMPLETED");
        boolean failed = state.equals("EXHAUSTED") || state.equals("RETRY_DUE");
        try (Connection migration = migrationConnection()) {
            executeUpdate(migration, """
                    INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at, version)
                    VALUES (?, ?, 'Operations fixture', 'ACTIVE', now(), now(), 0)
                    """, customer, tenant.id().value());
            executeUpdate(migration, """
                    INSERT INTO dokene.follow_up_candidates
                        (id, tenant_id, customer_id, due_date, timing_source, effective_cadence_days, policy_version,
                         generated_on, generated_at)
                    VALUES (?, ?, ?, current_date - 1, 'EXPLICIT_DATE', 7, 1, current_date, now())
                    """, candidate, tenant.id().value(), customer);
            executeUpdate(migration, """
                    INSERT INTO dokene.follow_up_work_items
                        (candidate_id, tenant_id, customer_id, due_date, state, attempts, available_at, claim_token,
                         claimed_by, claimed_at, claim_recorded_at, lease_expires_at, last_failure, enqueued_at,
                         finished_at, updated_at)
                    VALUES (?, ?, ?, current_date - 1, ?, ?, now() + make_interval(secs => ?), ?, ?,
                        CASE WHEN ? THEN now() - interval '1 hour' END, CASE WHEN ? THEN now() - interval '1 hour' END,
                        CASE WHEN ? THEN now() + make_interval(secs => ?) END, ?, now(),
                        CASE WHEN ? THEN now() END, now())
                    """, candidate, tenant.id().value(), customer, state, state.equals("PENDING") ? 0 : 1,
                    availableInSeconds, claimed ? claimToken : null, claimed ? WORKER : null, claimed, claimed,
                    claimed, leaseEndsInSeconds, failed ? "PROCESSING_ERROR" : null, finished);
        }
    }

    private static CappedCount zero() {
        return new CappedCount(0, false);
    }

    private ResultActions summary(IdentityId identity, Tenant tenant) throws Exception {
        return mvc.perform(get(SUMMARY).with(user(identity)).header("X-Tenant-Id", tenant.id().value()));
    }

    private IdentityId member(Tenant tenant, TenantRole role) {
        IdentityId identity = new IdentityId(UUID.randomUUID());
        seedMembership(memberships, contexts, tenant.id(), identity, role, Instant.now());
        return identity;
    }

    private static void migrate(String sql) throws SQLException {
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute(sql);
        }
    }

    private RequestPostProcessor user(IdentityId identityId) {
        return authentication(new UsernamePasswordAuthenticationToken(new TestPrincipal(identityId), "test",
                List.of()));
    }

    private record TestPrincipal(IdentityId identityId) implements AuthenticatedTenantIdentity {
    }
}
