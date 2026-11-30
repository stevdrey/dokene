// ABOUTME: Issue 481: the real provider health reader (ADR 0038) gates the real follow-up work processor (ADR 0039)
// ABOUTME: against PostgreSQL: bounded batches per state, stale state, store failure and recovery, with no health write.
package io.github.stevdrey.dokene.tenant.security;

import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.context;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedMembership;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedTenant;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.audit.application.AuditExecutionContext;
import io.github.stevdrey.dokene.customer.application.ContactPolicyService;
import io.github.stevdrey.dokene.customer.application.CustomerService;
import io.github.stevdrey.dokene.customer.application.CustomerService.PhoneInput;
import io.github.stevdrey.dokene.customer.domain.ConsentStatus;
import io.github.stevdrey.dokene.customer.domain.ContactChannel;
import io.github.stevdrey.dokene.customer.domain.ContactIntentSource;
import io.github.stevdrey.dokene.customer.domain.Customer;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateGenerator;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateRepository;
import io.github.stevdrey.dokene.followup.application.FollowUpProviderHealth;
import io.github.stevdrey.dokene.followup.application.FollowUpProviderHealth.Availability;
import io.github.stevdrey.dokene.followup.application.FollowUpRetryPolicy;
import io.github.stevdrey.dokene.followup.application.FollowUpRetryProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpService;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkHandler;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedger;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedgerRepository;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProcessor;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProcessor.RunSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProperties;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkAttemptResult;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkItem;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkState;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkerId;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(properties = "dokene.ai.provider=fake")
class FollowUpProviderHealthIntegrationTest {
    private static final FollowUpWorkerId WORKER = new FollowUpWorkerId("health-instance");
    private static final int BATCH = 3;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        TenantSecurityIntegrationFixture.configure(registry);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
    }

    @Autowired ApplicationContext application;
    @Autowired ObjectProvider<FollowUpProviderHealth> health;
    @Autowired FollowUpWorkProcessor wiredProcessor;
    @Autowired FollowUpWorkLedgerRepository repository;
    @Autowired FollowUpCandidateRepository candidates;
    @Autowired FollowUpService followUps;
    @Autowired ContactPolicyService contacts;
    @Autowired CustomerService customers;
    @Autowired TenantRepository tenants;
    @Autowired TenantMembershipRepository memberships;
    @Autowired TenantContextProvider contexts;
    @Autowired AuditExecutionContext auditExecution;
    @Autowired PlatformTransactionManager transactionManager;

    private final AtomicInteger handled = new AtomicInteger();
    /** Record only: it counts the attempt and reports completion, with no external effect. */
    private final FollowUpWorkHandler recordOnly = lease -> {
        handled.incrementAndGet();
        return new FollowUpWorkAttemptResult.Completed();
    };

    private Tenant tenant;
    private TenantContext owner;
    private Instant now;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        tenant = seedTenant(tenants, contexts, "Provider health " + UUID.randomUUID(), now);
        owner = context(seedMembership(memberships, contexts, tenant.id(), new IdentityId(UUID.randomUUID()),
                TenantRole.OWNER, now));
    }

    @AfterEach
    void restoreSeededHealth() throws Exception {
        restoreSeededHealthRow();
    }

    /** The row is platform state shared by every suite on the database: leave it as V49 seeds it. */
    static void restoreSeededHealthRow() throws SQLException {
        migrate("""
                UPDATE dokene.provider_health
                SET state = 'UNKNOWN', state_changed_at = now(), last_signal_at = NULL, last_signal_kind = NULL,
                    consecutive_outage_signals = 0, first_outage_signal_at = NULL, consecutive_successes = 0,
                    cool_down_until = NULL, cool_down_step = 0, probe_lease_until = NULL
                WHERE provider = 'META_WHATSAPP'
                """);
    }

    @Test
    void exactlyOneProductionAdapterSuppliesTheWiredProcessor() throws Exception {
        Map<String, FollowUpProviderHealth> adapters = application.getBeansOfType(FollowUpProviderHealth.class);
        assertThat(adapters).hasSize(1);
        assertThat(adapters.values().iterator().next().getClass().getSimpleName())
                .isEqualTo("FollowUpProviderHealthAdapter");

        enqueue(3);
        storeHealth("HEALTHY", "now()", "NULL");
        String before = storedHealth();

        RunSummary healthy = wiredProcessor.process(tenant.id(), WORKER, 2, recordOnly);

        assertThat(healthy.availability()).isEqualTo(Availability.HEALTHY);
        assertThat(healthy.claimed()).isEqualTo(2);
        assertThat(healthy.completed()).isEqualTo(2);
        assertThat(storedHealth()).isEqualTo(before);
    }

    @Test
    void stateChangesAcrossInvocationsBoundTheBatchAndRecoveryRestoresIt() throws Exception {
        enqueue(9);

        // An outage claims nothing, runs no handler and spends no attempt.
        storeHealth("UNAVAILABLE", "now()", "now() + interval '30 seconds'");
        Map<UUID, String> beforeOutage = snapshot();
        assertRun(Availability.UNAVAILABLE, 0);
        assertThat(handled).hasValue(0);
        assertThat(snapshot()).isEqualTo(beforeOutage);
        assertThat(items()).allSatisfy(item -> {
            assertThat(item.state()).isEqualTo(FollowUpWorkState.PENDING);
            assertThat(item.attempts()).isZero();
        });

        // Degraded and unknown each allow exactly one claim.
        storeHealth("DEGRADED", "now()", "NULL");
        assertRun(Availability.DEGRADED, 1);
        storeHealth("UNKNOWN", "NULL", "NULL");
        assertRun(Availability.UNKNOWN, 1);

        // A healthy row whose last signal is older than stale-after (15 minutes) reads as unknown.
        storeHealth("HEALTHY", "now() - interval '1 hour'", "NULL");
        assertRun(Availability.UNKNOWN, 1);
        // So does a degraded row with no recent signal.
        storeHealth("DEGRADED", "now() - interval '1 hour'", "NULL");
        assertRun(Availability.UNKNOWN, 1);

        // A new outage, even with its cool down over, defers again: only B1's request-driven probe leaves it.
        storeHealth("UNAVAILABLE", "now()", "now() - interval '1 second'");
        Map<UUID, String> beforeSecondOutage = snapshot();
        assertRun(Availability.UNAVAILABLE, 0);
        assertThat(snapshot()).isEqualTo(beforeSecondOutage);

        // Recovery to a fresh healthy state restores the configured batch.
        storeHealth("HEALTHY", "now()", "NULL");
        assertRun(Availability.HEALTHY, BATCH);

        assertThat(handled).hasValue(1 + 1 + 1 + 1 + BATCH);
        assertThat(items().stream().filter(item -> item.state() == FollowUpWorkState.COMPLETED)).hasSize(7);
        assertThat(items().stream().filter(item -> item.state() == FollowUpWorkState.PENDING)).hasSize(2);
    }

    @Test
    void anUnreadableHealthRowIsUnknownAndClaimsOneItemNeverTheBatch() throws Exception {
        enqueue(4);
        storeHealth("HEALTHY", "now()", "NULL");
        String before = storedHealth();

        RunSummary summary;
        migrate("REVOKE SELECT ON TABLE dokene.provider_health FROM dokene_runtime");
        try {
            summary = processor().process(tenant.id(), WORKER, BATCH, recordOnly);
        } finally {
            migrate("GRANT SELECT ON TABLE dokene.provider_health TO dokene_runtime");
        }

        assertThat(summary.availability()).isEqualTo(Availability.UNKNOWN);
        assertThat(summary.claimed()).isEqualTo(1);
        assertThat(handled).hasValue(1);
        assertThat(storedHealth()).isEqualTo(before);
    }

    private void assertRun(Availability expected, int claimed) throws Exception {
        String before = storedHealth();
        RunSummary summary = processor().process(tenant.id(), WORKER, BATCH, recordOnly);
        assertThat(summary.availability()).isEqualTo(expected);
        assertThat(summary.claimed()).isEqualTo(claimed);
        assertThat(summary.completed()).isEqualTo(claimed);
        // The adapter only reads: no probe lease, signal or state change is written by follow-up processing.
        assertThat(storedHealth()).isEqualTo(before);
    }

    /** The real processor over the real ledger, with the provider health the application context supplies. */
    private FollowUpWorkProcessor processor() {
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        return new FollowUpWorkProcessor(
                new FollowUpWorkLedger(repository, contexts, new FollowUpWorkProperties(20, Duration.ofSeconds(30), 3),
                        transactionManager, clock),
                new FollowUpRetryPolicy(new FollowUpRetryProperties(Duration.ofMinutes(1), Duration.ofMinutes(5), 0.2,
                        null)),
                health, clock);
    }

    private void enqueue(int count) throws Exception {
        for (int index = 0; index < count; index++) {
            dueCustomer("Health customer " + index, index);
        }
        new FollowUpCandidateGenerator(candidates, tenants, contexts, new FollowUpCandidateProperties(100),
                admitted -> true, transactionManager, Clock.fixed(now, ZoneOffset.UTC)).generate(tenant.id());
        assertThat(new FollowUpWorkLedger(repository, contexts, new FollowUpWorkProperties(20, Duration.ofSeconds(30),
                3), transactionManager, Clock.fixed(now, ZoneOffset.UTC)).enqueue(tenant.id())).isEqualTo(count);
    }

    private Customer dueCustomer(String name, int index) throws Exception {
        Customer customer = inContext(() -> customers.create(name, null, List.of(new PhoneInput(
                "8888" + String.format("%04d", index), "CR", true))));
        var policy = inContext(() -> contacts.get(customer.id()));
        UUID contactId = customer.phones().getFirst().id();
        inContext(() -> contacts.changeConsent(customer.id(), contactId, ContactChannel.WHATSAPP,
                ConsentStatus.GRANTED, ContactIntentSource.CUSTOMER_WRITTEN, policy.version()));
        inContext(() -> followUps.configureCustomer(customer.id(), 7, today, 0));
        return customer;
    }

    private List<FollowUpWorkItem> items() {
        return contexts.callWithTenantId(tenant.id(), () -> repository.findItems(tenant.id(), 100));
    }

    /** Each item's state, attempts and availability, to prove a deferred run changed nothing. */
    private Map<UUID, String> snapshot() {
        return items().stream().collect(Collectors.toMap(FollowUpWorkItem::candidateId,
                item -> item.state() + "/" + item.attempts() + "/" + item.availableAt() + "/" + item.claimedBy()));
    }

    private <T> T inContext(Callable<T> operation) throws Exception {
        return auditExecution.callWithCorrelation(UUID.randomUUID(),
                () -> contexts.callWithContext(owner, operation::call));
    }

    /** Sets the one shared health row directly under the migration role; times come from the database. */
    static void storeHealth(String state, String lastSignalAt, String coolDownUntil) throws Exception {
        migrate("""
                UPDATE dokene.provider_health
                SET state = '%s', state_changed_at = now(), last_signal_at = %s,
                    last_signal_kind = CASE WHEN %s IS NULL THEN NULL ELSE 'SUCCESS' END,
                    consecutive_outage_signals = 0, first_outage_signal_at = NULL, consecutive_successes = 0,
                    cool_down_until = %s, cool_down_step = 0, probe_lease_until = NULL
                WHERE provider = 'META_WHATSAPP'
                """.formatted(state, lastSignalAt, lastSignalAt, coolDownUntil));
    }

    static String storedHealth() throws SQLException {
        try (Connection connection = TenantSecurityIntegrationFixture.migrationConnection();
                var result = connection.createStatement().executeQuery(
                        "SELECT row_to_json(h)::text FROM dokene.provider_health h")) {
            assertThat(result.next()).isTrue();
            return result.getString(1);
        }
    }

    private static void migrate(String sql) throws SQLException {
        try (Connection connection = TenantSecurityIntegrationFixture.migrationConnection();
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
