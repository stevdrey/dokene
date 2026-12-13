// ABOUTME: Proves the platform meters against PostgreSQL (spec 0025 slice B): the capability gated count function and
// ABOUTME: its totals, the gauges' bounded reads, a scheduled tick reaching the tick meters, and the registry tag scan.
package io.github.stevdrey.dokene.operations.application;

import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.executeUpdate;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.migrationConnection;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.queryInt;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.runtimeConnectionWithoutContext;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedTenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.FollowUpBacklog;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateGenerator;
import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader.PlatformBacklog;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingTenants;
import io.github.stevdrey.dokene.followup.application.FollowUpTickObserver;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkAdmission;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedger;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProcessor;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProperties;
import io.github.stevdrey.dokene.followup.application.ScheduledTickDriver;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkAttemptResult;
import io.github.stevdrey.dokene.followup.persistence.jdbc.JdbcFollowUpPlatformBacklogReader;
import io.github.stevdrey.dokene.tenant.application.DatabaseContextSigner;
import io.github.stevdrey.dokene.tenant.application.MaintenanceTask;
import io.github.stevdrey.dokene.tenant.application.SignedDatabaseContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.security.RecordedStatements;
import io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(properties = {"dokene.ai.provider=fake", "dokene.operations.summary.read-timeout=500ms",
    "dokene.operations.metrics.count-cap=3"})
@Import(RecordedStatements.Configuration.class)
// This context is used by no other class (its DataSource records statements), so it is not kept in the cache.
@DirtiesContext
class OperationsPlatformMetersIntegrationTest {
    private static final String COUNT = "SELECT * FROM dokene.count_follow_up_backlog(?::text, ?::text, ?::integer)";
    private static final Duration REFRESH = Duration.ofSeconds(60);
    private static final String WORKER = "fixture-worker-9c1e";
    /** Every meter this feature may add, with the only tag keys and values each may carry (spec 0025, Metrics). */
    private static final Map<String, Map<String, Set<String>>> ALLOWED_TAGS = Map.ofEntries(
            Map.entry("dokene.operations.run.record.failures", Map.of()),
            Map.entry("dokene.operations.summary.sections", Map.of(
                    "section", Set.of("BACKLOG", "LAST_RUN", "PROVIDER_HEALTH"),
                    "availability", Set.of("AVAILABLE", "UNAVAILABLE"))),
            Map.entry("dokene.operations.summary.refusals", Map.of()),
            Map.entry("dokene.followup.scheduler.ticks", Map.of("outcome",
                    Set.of("RAN", "DISABLED", "STOPPED", "OVERLAPPING", "TENANTS_UNAVAILABLE", "FAILED"))),
            Map.entry("dokene.followup.scheduler.ticks.cut.short", Map.of()),
            Map.entry("dokene.followup.scheduler.tick.items", Map.of("kind",
                    Set.of("CANDIDATES_RECORDED", "ENQUEUED", "CLAIMED", "COMPLETED", "FAILURES"))),
            Map.entry("dokene.followup.scheduler.tick.tenants", Map.of("result",
                    Set.of("VISITED", "DEFERRED", "NOT_ADMITTED"))),
            Map.entry("dokene.followup.scheduler.last.ran.age", Map.of()),
            Map.entry("dokene.followup.backlog.items", Map.of("state",
                    Set.of("PENDING", "DUE", "CLAIMED", "EXPIRED_CLAIM", "RETRY_DUE", "EXHAUSTED"))),
            Map.entry("dokene.followup.backlog.capped", Map.of("state",
                    Set.of("PENDING", "DUE", "CLAIMED", "EXPIRED_CLAIM", "RETRY_DUE", "EXHAUSTED"))),
            Map.entry("dokene.followup.backlog.oldest.due.age", Map.of()),
            Map.entry("dokene.operations.metrics.read.failures", Map.of("source", Set.of("BACKLOG", "RUN"))));

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws SQLException {
        TenantSecurityIntegrationFixture.configure(registry);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
    }

    @Autowired TenantRepository tenants;
    @Autowired TenantContextProvider contexts;
    @Autowired DatabaseContextSigner signer;
    @Autowired FollowUpPlatformBacklogReader platformBacklog;
    @Autowired FollowUpBacklogReader tenantBacklog;
    @Autowired SchedulerRunStore runs;
    @Autowired List<FollowUpTickObserver> observers;
    @Autowired OperationsTelemetry applicationTelemetry;
    @Autowired MeterRegistry meters;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired RecordedStatements statements;

    private final List<String> fixtureIdentifiers = new ArrayList<>();
    private final AtomicLong nanos = new AtomicLong(1_000);
    /** Held here because a registry keeps only a weak reference to what its gauges read. */
    private OperationsPlatformGauges testGauges;
    private Tenant tenantA;
    private Tenant tenantB;

    @BeforeEach
    void setUp() throws SQLException {
        // Every integration class shares one database and the totals are platform wide, so each test starts from an
        // empty ledger and the seeded run row.
        migrate("DELETE FROM dokene.follow_up_work_items");
        migrate("DELETE FROM dokene.scheduler_runs");
        migrate("INSERT INTO dokene.scheduler_runs (scheduler) VALUES ('FOLLOW_UP')");
        Instant now = Instant.now();
        tenantA = seedTenant(tenants, contexts, "Platform meters A " + UUID.randomUUID(), now);
        tenantB = seedTenant(tenants, contexts, "Platform meters B " + UUID.randomUUID(), now);
        statements.clear();
    }

    @Test
    void theCountFunctionAnswersOnlyAValidCapabilityForItsOwnTask() throws Exception {
        everyState(tenantA);
        SignedDatabaseContext capability = signer.issueMaintenanceContext(MaintenanceTask.OPERATIONS_BACKLOG);
        SignedDatabaseContext otherTask = signer.issueMaintenanceContext(MaintenanceTask.FOLLOW_UP_SCHEDULING);
        SignedDatabaseContext tenantScope = signer.issueTenantContext(tenantA.id());

        try (Connection runtime = runtimeConnectionWithoutContext()) {
            assertThat(rows(runtime, capability.payload(), capability.signature(), 1000)).isEqualTo(1);
            assertThat(rows(runtime, null, null, 1000)).isZero();
            assertThat(rows(runtime, capability.payload(), "0".repeat(64), 1000)).isZero();
            assertThat(rows(runtime, otherTask.payload(), otherTask.signature(), 1000)).isZero();
            assertThat(rows(runtime, tenantScope.payload(), tenantScope.signature(), 1000)).isZero();
            assertThat(rows(runtime, capability.payload(), capability.signature(), 0)).isZero();
            assertThat(rows(runtime, capability.payload(), capability.signature(), null)).isZero();
            // Without the function, tenant RLS hides every work item from a session with no tenant context.
            assertThat(queryInt(runtime, "SELECT count(*) FROM dokene.follow_up_work_items")).isZero();
        }
        try (Connection migration = migrationConnection()) {
            assertThat(queryInt(migration, "SELECT count(*) FROM pg_proc p WHERE p.proname = ? AND p.prosecdef "
                    + "AND p.provolatile = 's' "
                    + "AND NOT has_function_privilege('public', p.oid, 'EXECUTE') "
                    + "AND has_function_privilege('dokene_runtime', p.oid, 'EXECUTE')",
                    "count_follow_up_backlog")).isEqualTo(1);
            // The whole answer is six totals and one age: there is no column a tenant id could travel in.
            assertThat(queryInt(migration, "SELECT count(*) FROM pg_proc WHERE proname = ? AND proargnames = "
                    + "ARRAY['capability_payload', 'capability_signature', 'max_count', 'pending', 'due', 'claimed', "
                    + "'expired_claims', 'retry_due', 'exhausted', 'oldest_due_seconds'] "
                    + "AND prosrc LIKE '%LEAST(max_count, 100000)%'", "count_follow_up_backlog")).isEqualTo(1);
        }
    }

    @Test
    void theTotalsAddEveryTenantUpWithTheMeaningsTheTenantSummaryUses() throws Exception {
        everyState(tenantA);
        everyState(tenantB);
        item(tenantB, "PENDING", -900, 0);

        PlatformBacklog totals = platformBacklog.read(100_000);

        assertThat(totals.pending()).isEqualTo(5);
        assertThat(totals.due()).isEqualTo(5);
        assertThat(totals.claimed()).isEqualTo(4);
        assertThat(totals.expiredClaims()).isEqualTo(2);
        assertThat(totals.retryDue()).isEqualTo(4);
        assertThat(totals.exhausted()).isEqualTo(2);
        // The oldest due item of any tenant: tenant B's, claimable for 900 seconds; tenant A's oldest is 340.
        assertThat(totals.oldestDueAge()).hasValueSatisfying(age ->
                assertThat(age).isBetween(Duration.ofSeconds(900), Duration.ofSeconds(960)));

        // The same predicates define both views: the platform totals are the sum of what each tenant is shown.
        FollowUpBacklog a = contexts.callWithTenantId(tenantA.id(), () -> tenantBacklog.read(tenantA.id(), 1000));
        FollowUpBacklog b = contexts.callWithTenantId(tenantB.id(), () -> tenantBacklog.read(tenantB.id(), 1000));
        assertThat(totals.pending()).isEqualTo(a.pending().count() + b.pending().count());
        assertThat(totals.due()).isEqualTo(a.due().count() + b.due().count());
        assertThat(totals.claimed()).isEqualTo(a.claimed().count() + b.claimed().count());
        assertThat(totals.expiredClaims()).isEqualTo(a.expiredClaims().count() + b.expiredClaims().count());
        assertThat(totals.retryDue()).isEqualTo(a.retry().count() + b.retry().count());
        assertThat(totals.exhausted()).isEqualTo(a.exhausted().count() + b.exhausted().count());
        assertThat(a.oldestDueAge()).hasValueSatisfying(age -> assertThat(age).isLessThan(Duration.ofSeconds(400)));
    }

    @Test
    void theOldestDueAgeLooksAtActiveTenantsOnly() throws Exception {
        item(tenantA, "PENDING", -340, 0);
        item(tenantB, "RETRY_DUE", -900, 0);
        migrate("UPDATE dokene.tenants SET status = 'SUSPENDED' WHERE id = '" + tenantB.id().value() + "'");

        PlatformBacklog totals = platformBacklog.read(100_000);

        assertThat(totals.oldestDueAge()).hasValueSatisfying(age ->
                assertThat(age).isBetween(Duration.ofSeconds(340), Duration.ofSeconds(400)));
        // The totals have no tenant filter, so a suspended tenant's rows still count.
        assertThat(totals.due()).isEqualTo(2);
    }

    @Test
    void eachTotalStopsAtTheCapAndAnEmptyLedgerReadsZeroWithNoAge() throws Exception {
        assertThat(platformBacklog.read(100_000))
                .isEqualTo(new PlatformBacklog(0, 0, 0, 0, 0, 0, Optional.empty()));

        for (int index = 0; index < 5; index++) {
            item(index % 2 == 0 ? tenantA : tenantB, "PENDING", 3600, 0);
        }

        assertThat(platformBacklog.read(3).pending()).isEqualTo(3);
        assertThat(platformBacklog.read(5).pending()).isEqualTo(5);
        assertThat(platformBacklog.read(3).due()).isZero();
        // The repository's exception translation wraps the argument check.
        assertThatThrownBy(() -> platformBacklog.read(0)).hasMessageContaining("Count cap must be positive");
        // V54 would cut a higher cap to 100000 in silence, and a cut total would then read as not capped.
        assertThatThrownBy(() -> platformBacklog.read(100_001)).hasMessageContaining("Count cap must be at most 100000");
    }

    /** Without this index the open state totals can scan the finished work of the whole ledger (V55, issue 546). */
    @Test
    void theOpenStateTotalsHaveAnIndexOfTheirOwn() throws Exception {
        try (Connection migration = migrationConnection()) {
            assertThat(queryInt(migration, "SELECT count(*) FROM pg_indexes WHERE schemaname = 'dokene' "
                    + "AND tablename = 'follow_up_work_items' AND indexname = ? AND indexdef LIKE '%(state) WHERE%' "
                    + "AND indexdef LIKE '%PENDING%' AND indexdef LIKE '%RETRY_DUE%'",
                    "ix_follow_up_work_items_open_state")).isEqualTo(1);
        }
    }

    @Test
    void aRefusedCapabilityIsAFailedReadAndNeverABacklogOfZero() {
        DatabaseContextSigner wrongTask = mock(DatabaseContextSigner.class);
        when(wrongTask.issueMaintenanceContext(MaintenanceTask.OPERATIONS_BACKLOG))
                .thenReturn(signer.issueMaintenanceContext(MaintenanceTask.FOLLOW_UP_SCHEDULING));

        assertThatThrownBy(() -> new JdbcFollowUpPlatformBacklogReader(jdbc, wrongTask).read(1000))
                .isInstanceOf(EmptyResultDataAccessException.class);
    }

    @Test
    void theGaugesReadEachSourceOncePerPeriodInABoundedTransactionWithNoTenantContext() throws Exception {
        everyState(tenantA);
        everyState(tenantB);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        gauges(registry);
        assertThat(statements.onThisThread()).isEmpty();

        assertThat(items(registry, "PENDING")).isEqualTo(4);
        assertThat(items(registry, "DUE")).isEqualTo(4);
        assertThat(items(registry, "CLAIMED")).isEqualTo(4);
        assertThat(items(registry, "EXPIRED_CLAIM")).isEqualTo(2);
        assertThat(items(registry, "RETRY_DUE")).isEqualTo(4);
        assertThat(items(registry, "EXHAUSTED")).isEqualTo(2);
        assertThat(registry.get("dokene.followup.backlog.oldest.due.age").gauge().value()).isBetween(340.0, 400.0);
        // No tick has run yet: there is no age to report.
        assertThat(registry.get("dokene.followup.scheduler.last.ran.age").gauge().value()).isNaN();

        // One bounded transaction per source: the timeout first, then the one read.
        assertThat(statements.onThisThread()).filteredOn(sql -> sql.contains("statement_timeout")).hasSize(2);
        assertThat(statements.onThisThread()).filteredOn(sql -> sql.contains("count_follow_up_backlog")).hasSize(1);
        assertThat(statements.onThisThread()).filteredOn(sql -> sql.contains("scheduler_runs")).hasSize(1);
        assertThat(statements.onThisThread().getFirst()).contains("statement_timeout");
        assertThat(statements.onThisThread()).noneMatch(sql -> sql.contains("FROM dokene.follow_up_work_items"));

        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));
        nanos.addAndGet(REFRESH.toNanos());
        assertThat(registry.get("dokene.followup.scheduler.last.ran.age").gauge().value()).isBetween(0.0, 30.0);
    }

    @Test
    void aGaugeReadThatOutlastsTheReadTimeoutIsCountedAndReportedAsNoValue() throws Exception {
        everyState(tenantA);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        gauges(registry);
        assertThat(items(registry, "PENDING")).isEqualTo(2);
        double failuresBefore = readFailures("BACKLOG");

        try (Connection blocker = migrationConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.createStatement()) {
                lock.execute("LOCK TABLE dokene.follow_up_work_items IN ACCESS EXCLUSIVE MODE");
            }
            nanos.addAndGet(REFRESH.toNanos());
            long started = System.nanoTime();
            // The last value stands for one period after a failed read.
            assertThat(items(registry, "PENDING")).isEqualTo(2);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
            nanos.addAndGet(REFRESH.toNanos());
            assertThat(items(registry, "PENDING")).isNaN();
            blocker.rollback();
        }
        assertThat(readFailures("BACKLOG") - failuresBefore).isEqualTo(2);

        nanos.addAndGet(REFRESH.toNanos());
        assertThat(items(registry, "PENDING")).isEqualTo(2);
    }

    @Test
    void aScheduledTickMovesTheTickMetersOfTheApplicationRegistry() {
        assertThat(observers).contains(applicationTelemetry);
        double ranBefore = ticks("RAN");
        double unavailableBefore = ticks("TENANTS_UNAVAILABLE");
        double failedBefore = ticks("FAILED");
        double visitedBefore = meters.counter("dokene.followup.scheduler.tick.tenants", "result", "VISITED").count();

        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));
        ScheduledTickDriver.run(scheduler((after, limit) -> {
            throw new IllegalStateException("the tenant page cannot be read");
        }));
        ScheduledTickDriver.run(scheduler((after, limit) -> {
            throw new AssertionError("an uncaught tick failure");
        }));

        assertThat(ticks("RAN") - ranBefore).isEqualTo(1);
        assertThat(ticks("TENANTS_UNAVAILABLE") - unavailableBefore).isEqualTo(1);
        assertThat(ticks("FAILED") - failedBefore).isEqualTo(1);
        assertThat(meters.counter("dokene.followup.scheduler.tick.tenants", "result", "VISITED").count()
                - visitedBefore).isZero();
        // The run row observer of slice A still hears the same ticks.
        assertThat(runs.read().lastOutcome()).contains(SchedulerRunStore.RunOutcome.FAILED);
        assertThat(runs.sinceLastRan()).hasValueSatisfying(age ->
                assertThat(age).isLessThan(Duration.ofSeconds(30)));
    }

    /** covers: AC-19. The only test that reads the application's own gauges, whose memo outlives a test. */
    @Test
    void theApplicationsOwnGaugesReadThroughTheConfiguredCapAndTimeout() throws Exception {
        for (int index = 0; index < 5; index++) {
            item(tenantA, "PENDING", 3600, 0);
        }
        item(tenantB, "RETRY_DUE", -120, 0);
        statements.clear();

        double pending = meters.get("dokene.followup.backlog.items").tags("state", "PENDING").gauge().value();
        double retryDue = meters.get("dokene.followup.backlog.items").tags("state", "RETRY_DUE").gauge().value();
        double oldestDueAge = meters.get("dokene.followup.backlog.oldest.due.age").gauge().value();

        // dokene.operations.metrics.count-cap is 3 here: five pending items read as three.
        assertThat(pending).isEqualTo(3);
        assertThat(retryDue).isEqualTo(1);
        assertThat(capped("PENDING")).isEqualTo(1);
        assertThat(capped("RETRY_DUE")).isZero();
        assertThat(capped("EXHAUSTED")).isZero();
        assertThat(oldestDueAge).isBetween(120.0, 180.0);
        assertThat(statements.onThisThread()).filteredOn(sql -> sql.contains("count_follow_up_backlog")).hasSize(1);
        assertThat(statements.onThisThread().getFirst()).contains("statement_timeout");
    }

    /** covers: AC-19, AC-12. */
    @Test
    void aBoundedReadIsReadOnlyCarriesTheTimeoutAndLeavesNothingBehindOnTheConnection() {
        BoundedReadTransaction reads = new BoundedReadTransaction(jdbc, transactionManager, Duration.ofMillis(500));
        String settings = "SELECT current_setting('transaction_read_only') || '|' || current_setting('statement_timeout')";

        assertThat(reads.read(() -> jdbc.queryForObject(settings, String.class))).isEqualTo("on|500ms");
        assertThatThrownBy(() -> reads.read(() -> jdbc.update(
                "UPDATE dokene.scheduler_runs SET last_cut_short = true WHERE scheduler = 'FOLLOW_UP'")))
                .hasMessageContaining("read-only transaction");
        // The timeout was set for the transaction only: the pooled connection does not keep it.
        assertThat(jdbc.queryForObject(settings, String.class)).startsWith("off|").doesNotContain("500ms");
    }

    /** covers: AC-17, AC-8. */
    @Test
    void aDisabledSchedulerIsStillCountedAndStillIssuesNoStatement() {
        double disabledBefore = ticks("DISABLED");
        statements.clear();

        ScheduledTickDriver.run(scheduler((after, limit) -> {
            throw new AssertionError("a disabled scheduler lists no tenant");
        }, false));

        assertThat(ticks("DISABLED") - disabledBefore).isEqualTo(1);
        assertThat(statements.onThisThread()).isEmpty();
        assertThat(runs.read().lastOutcome()).isEmpty();
    }

    @Test
    void everyMeterOfTheFeatureCarriesOnlyItsListedTagKeysAndValues() throws Exception {
        everyState(tenantA);
        ScheduledTickDriver.run(scheduler((after, limit) -> List.of()));
        ScheduledTickDriver.run(scheduler((after, limit) -> {
            throw new AssertionError("an uncaught tick failure");
        }));
        applicationTelemetry.metricsReadFailed(OperationsTelemetry.MetricsSource.BACKLOG);
        applicationTelemetry.metricsReadFailed(OperationsTelemetry.MetricsSource.RUN);
        applicationTelemetry.sectionRead(OperationsTelemetry.Section.BACKLOG, false);
        applicationTelemetry.summaryRefused();
        applicationTelemetry.runRecordFailed();
        fixtureIdentifiers.addAll(List.of(tenantA.id().value().toString(), tenantB.id().value().toString()));

        List<Meter.Id> featureMeters = meters.getMeters().stream().map(Meter::getId)
                .filter(id -> id.getName().startsWith("dokene.operations.")
                        || id.getName().startsWith("dokene.followup."))
                .toList();

        // The application's own registry holds every meter of the feature, the bound gauges included.
        assertThat(featureMeters).extracting(Meter.Id::getName).containsAll(ALLOWED_TAGS.keySet());
        assertThat(featureMeters).allSatisfy(id -> {
            assertThat(ALLOWED_TAGS).containsKey(id.getName());
            Map<String, Set<String>> allowed = ALLOWED_TAGS.get(id.getName());
            assertThat(id.getTags()).extracting(Tag::getKey).containsExactlyInAnyOrderElementsOf(allowed.keySet());
            assertThat(id.getTags()).allSatisfy(tag -> {
                assertThat(allowed.get(tag.getKey())).contains(tag.getValue());
                assertThat(tag.getValue()).doesNotContain(fixtureIdentifiers).matches("[A-Z_]+");
            });
        });
    }

    /** Gauges over the real readers and the real bounded transaction, with a memo this test can move. */
    private void gauges(MeterRegistry registry) {
        BoundedReadTransaction reads = new BoundedReadTransaction(jdbc, transactionManager, Duration.ofMillis(500));
        testGauges = new OperationsPlatformGauges(100_000, cap -> reads.read(() -> platformBacklog.read(cap)),
                () -> reads.read(runs::sinceLastRan), REFRESH, applicationTelemetry, nanos::get);
        testGauges.bindTo(registry);
    }

    private static double items(MeterRegistry registry, String state) {
        return registry.get("dokene.followup.backlog.items").tags("state", state).gauge().value();
    }

    private double capped(String state) {
        return meters.get("dokene.followup.backlog.capped").tags("state", state).gauge().value();
    }

    private double ticks(String outcome) {
        return meters.counter("dokene.followup.scheduler.ticks", "outcome", outcome).count();
    }

    private double readFailures(String source) {
        return meters.counter("dokene.operations.metrics.read.failures", "source", source).count();
    }

    private static int rows(Connection connection, String payload, String signature, Integer maxCount)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(COUNT)) {
            statement.setString(1, payload);
            statement.setString(2, signature);
            statement.setObject(3, maxCount);
            try (ResultSet result = statement.executeQuery()) {
                int rows = 0;
                while (result.next()) {
                    rows++;
                }
                return rows;
            }
        }
    }

    /** A scheduler that is switched on, sees the given tenant page and reports to the application's observers. */
    private FollowUpSchedulingCoordinator scheduler(FollowUpSchedulingTenants page) {
        return scheduler(page, true);
    }

    private FollowUpSchedulingCoordinator scheduler(FollowUpSchedulingTenants page, boolean enabled) {
        return new FollowUpSchedulingCoordinator(page, mock(FollowUpCandidateGenerator.class),
                mock(FollowUpWorkLedger.class), mock(FollowUpWorkProcessor.class),
                lease -> new FollowUpWorkAttemptResult.Completed(),
                new StaticListableBeanFactory().getBeanProvider(FollowUpWorkAdmission.class), contexts,
                new FollowUpSchedulerProperties(enabled, true, true, null, 10, 5, null, null,
                        "platform-meters-test"),
                new FollowUpWorkProperties(20, null, null), Clock.systemUTC(), observers);
    }

    /** Two pending, two retry, two claimed (one expired), one exhausted and one completed item. */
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
                    VALUES (?, ?, 'Platform meters fixture', 'ACTIVE', now(), now(), 0)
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

    private static void migrate(String sql) throws SQLException {
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute(sql);
        }
    }
}
