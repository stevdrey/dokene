// ABOUTME: Issue 499: recurring candidate generation counted against the shared admission budget (ADR 0041) in the
// ABOUTME: production composition, against PostgreSQL with forced RLS and the runtime role, across racing instances.
package io.github.stevdrey.dokene.tenant.security;

import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.context;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.executeUpdate;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.migrationConnection;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.queryInt;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedMembership;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedTenant;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.uniqueTestPhone;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

import io.github.stevdrey.dokene.admission.AdmissionBudget;
import io.github.stevdrey.dokene.admission.AdmissionDecision;
import io.github.stevdrey.dokene.ai.application.AiProvider;
import io.github.stevdrey.dokene.audit.application.AuditExecutionContext;
import io.github.stevdrey.dokene.customer.application.ContactPolicyService;
import io.github.stevdrey.dokene.customer.application.CustomerService;
import io.github.stevdrey.dokene.customer.application.CustomerService.PhoneInput;
import io.github.stevdrey.dokene.customer.domain.ConsentStatus;
import io.github.stevdrey.dokene.customer.domain.ContactChannel;
import io.github.stevdrey.dokene.customer.domain.ContactIntentSource;
import io.github.stevdrey.dokene.customer.domain.Customer;
import io.github.stevdrey.dokene.customer.domain.CustomerId;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateGeneration;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateGenerator;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateRepository;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkAdmission;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkHandler;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProcessor;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpService;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedger;
import io.github.stevdrey.dokene.followup.domain.FollowUpCandidate;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkItem;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkState;
import io.github.stevdrey.dokene.messaging.application.MessagingProvider;
import io.github.stevdrey.dokene.messaging.application.ProviderReachabilityProbe;
import io.github.stevdrey.dokene.template.application.TemplateProviderGateway;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The generator here is the application bean, so every scan goes through {@code FollowUpCandidateBudgetAdapter} and
 * {@code DefaultAdmissionBudget} exactly as in production. Each tenant may admit {@value #DAILY_BUDGET} candidates.
 */
@SpringBootTest(properties = {"dokene.ai.provider=fake", "dokene.admission.candidates.enabled=true",
        "dokene.admission.candidates.tenant-per-day=" + FollowUpCandidateBudgetIntegrationTest.DAILY_BUDGET,
        "dokene.admission.lock-timeout=200ms"})
// The pool size and budget settings are this class's own, so its context is closed rather than kept cached.
@DirtiesContext
class FollowUpCandidateBudgetIntegrationTest {
    static final int DAILY_BUDGET = 3;
    private static final String CANDIDATE_ADMISSIONS =
            "SELECT count(*) FROM dokene.tenant_budget_admissions WHERE tenant_id = ? AND kind = 'CANDIDATE'";

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        TenantSecurityIntegrationFixture.configure(registry);
        // Each racing scan and the lock holder need a connection of their own, so the database decides the race.
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "6");
    }

    @Autowired FollowUpCandidateGenerator generator;
    @Autowired FollowUpCandidateRepository candidates;
    @Autowired FollowUpWorkLedger ledger;
    @Autowired FollowUpWorkProcessor processor;
    @Autowired FollowUpWorkHandler handler;
    @Autowired FollowUpWorkProperties work;
    @Autowired ObjectProvider<FollowUpWorkAdmission> workAdmission;
    @Autowired AdmissionBudget budget;
    @Autowired FollowUpService followUps;
    @Autowired ContactPolicyService contacts;
    @Autowired CustomerService customers;
    @Autowired TenantRepository tenants;
    @Autowired TenantMembershipRepository memberships;
    @Autowired TenantContextProvider contexts;
    @Autowired AuditExecutionContext auditExecution;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoSpyBean MessagingProvider messagingProvider;
    @MockitoSpyBean ProviderReachabilityProbe reachabilityProbe;
    @MockitoSpyBean TemplateProviderGateway templateGateway;
    @MockitoSpyBean AiProvider aiProvider;

    private final ExecutorService instances = Executors.newFixedThreadPool(3);
    private final LocalDate today = LocalDate.ofInstant(Instant.now(), ZoneOffset.UTC);

    @BeforeEach
    void noTenantInScope() {
        assertThat(contexts.currentTenantId()).isEmpty();
    }

    /** Admitted or denied, generation reaches no messaging, template or AI provider. */
    @AfterEach
    void stopInstancesAndCheckNoProviderWasCalled() {
        instances.shutdownNow();
        verifyNoInteractions(messagingProvider, reachabilityProbe, templateGateway, aiProvider);
    }

    @Test
    void aScanRecordsOnlyTheEarliestCyclesItsBudgetAdmitsAndTheRestStayDue() throws Exception {
        Tenant tenant = tenant("Budget scan");
        List<Customer> due = dueCustomers(tenant, 5);

        FollowUpCandidateGeneration first = generator.generate(tenant.id());

        // The earliest due dates first, as the due order puts them, and exactly one admission per kept candidate.
        assertThat(first.recorded()).extracting(FollowUpCandidate::customerId)
                .containsExactly(due.get(0).id(), due.get(1).id(), due.get(2).id());
        assertThat(first.admissionDenied()).isTrue();
        assertThat(first.batchFull()).isFalse();
        assertThat(admissions(tenant)).isEqualTo(DAILY_BUDGET);

        // A denied scan keeps nothing and spends nothing.
        FollowUpCandidateGeneration denied = generator.generate(tenant.id());
        assertThat(denied.recorded()).isEmpty();
        assertThat(denied.admissionDenied()).isTrue();
        assertThat(stored(tenant)).hasSize(DAILY_BUDGET);
        assertThat(admissions(tenant)).isEqualTo(DAILY_BUDGET);

        // Once the day has room again, the cycles the budget refused are still due and are recorded then.
        forgetAdmissions(tenant);
        FollowUpCandidateGeneration later = generator.generate(tenant.id());
        assertThat(later.recorded()).extracting(FollowUpCandidate::customerId)
                .containsExactly(due.get(3).id(), due.get(4).id());
        assertThat(later.admissionDenied()).isFalse();
        assertThat(admissions(tenant)).isEqualTo(2);
    }

    @Test
    void racingInstancesTogetherNeverRecordMoreThanTheTenantsBudget() throws Exception {
        Tenant tenant = tenant("Budget race");
        dueCustomers(tenant, 6);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<FollowUpCandidateGeneration>> scans = new ArrayList<>();
        for (int instance = 0; instance < 3; instance++) {
            scans.add(instances.submit(() -> {
                await(start);
                return generator.generate(tenant.id());
            }));
        }
        start.countDown();

        int recorded = 0;
        for (Future<FollowUpCandidateGeneration> scan : scans) {
            recorded += scan.get(60, TimeUnit.SECONDS).recorded().size();
        }

        assertThat(recorded).isEqualTo(DAILY_BUDGET);
        assertThat(stored(tenant)).hasSize(DAILY_BUDGET)
                .extracting(FollowUpCandidate::customerId).doesNotHaveDuplicates();
        assertThat(admissions(tenant)).isEqualTo(DAILY_BUDGET);
    }

    @Test
    void aNoisyTenantSpendsOnlyItsOwnBudget() throws Exception {
        Tenant noisy = tenant("Budget noisy");
        Tenant quiet = tenant("Budget quiet");
        dueCustomers(noisy, 6);
        dueCustomers(quiet, 2);

        assertThat(generator.generate(noisy.id()).recorded()).hasSize(DAILY_BUDGET);
        assertThat(generator.generate(noisy.id()).recorded()).isEmpty();
        FollowUpCandidateGeneration quietScan = generator.generate(quiet.id());

        assertThat(quietScan.recorded()).hasSize(2);
        assertThat(quietScan.admissionDenied()).isFalse();
        assertThat(admissions(noisy)).isEqualTo(DAILY_BUDGET);
        assertThat(admissions(quiet)).isEqualTo(2);
    }

    @Test
    void aBudgetStateThatCannotBeTrustedRecordsNothing() throws Exception {
        Tenant tenant = tenant("Budget locked");
        dueCustomers(tenant, 2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // Another instance holds the tenant's candidate lock past this instance's lock timeout.
        Future<AdmissionDecision> holder = instances.submit(() -> contexts.callWithTenantId(tenant.id(),
                () -> new TransactionTemplate(transactionManager).execute(status -> {
                    AdmissionDecision decision = budget.admitCandidate(tenant.id());
                    locked.countDown();
                    await(release);
                    status.setRollbackOnly();
                    return decision;
                })));
        await(locked);

        FollowUpCandidateGeneration blocked;
        try {
            blocked = generator.generate(tenant.id());
        } finally {
            release.countDown();
        }

        assertThat(holder.get(30, TimeUnit.SECONDS)).isInstanceOf(AdmissionDecision.Admitted.class);
        assertThat(blocked.outcome()).isEqualTo(FollowUpCandidateGeneration.Outcome.SCANNED);
        assertThat(blocked.recorded()).isEmpty();
        assertThat(blocked.admissionDenied()).isTrue();
        assertThat(stored(tenant)).isEmpty();
        assertThat(admissions(tenant)).isZero();
    }

    @Test
    void aRefusedCycleNeverReachesTheLedgerSoItSpendsNoAttempt() throws Exception {
        Tenant tenant = tenant("Budget ledger");
        dueCustomers(tenant, 5);

        List<CustomerId> admitted = generator.generate(tenant.id()).recorded().stream()
                .map(FollowUpCandidate::customerId).toList();
        int enqueued = ledger.enqueue(tenant.id());

        List<FollowUpWorkItem> items = ledger.items(tenant.id(), 100);
        assertThat(enqueued).isEqualTo(DAILY_BUDGET);
        assertThat(items).extracting(FollowUpWorkItem::customerId).containsExactlyInAnyOrderElementsOf(admitted);
        assertThat(items).allSatisfy(item -> {
            assertThat(item.state()).isEqualTo(FollowUpWorkState.PENDING);
            assertThat(item.attempts()).isZero();
            assertThat(item.lastFailure()).isEmpty();
        });
    }

    @Test
    void schedulerTicksInTheProductionCompositionNeverRecordMoreThanTheBudget() throws Exception {
        Tenant tenant = tenant("Budget tick");
        dueCustomers(tenant, 5);
        // The application's generator, ledger, processor and handler. Only the tenant page is this test's, so other
        // classes' tenants are never visited; no work admission bean exists, so each tick admits its batch.
        FollowUpSchedulingCoordinator coordinator = new FollowUpSchedulingCoordinator(
                (after, limit) -> after.isPresent() ? List.of() : List.of(tenant.id()), generator, ledger, processor,
                handler, workAdmission, contexts,
                new FollowUpSchedulerProperties(true, true, true, null, 50, 5, null, null, "budget-tick"), work,
                Clock.systemUTC());

        List<TickSummary> ticks = new ArrayList<>();
        for (int tick = 0; tick < 4; tick++) {
            ticks.add(coordinator.tick());
        }

        assertThat(workAdmission.getIfAvailable()).isNull();
        assertThat(ticks).extracting(TickSummary::outcome).containsOnly(TickSummary.Outcome.RAN);
        assertThat(ticks).extracting(TickSummary::candidatesRecorded).containsExactly(DAILY_BUDGET, 0, 0, 0);
        assertThat(ticks.stream().mapToInt(TickSummary::itemsEnqueued).sum()).isEqualTo(DAILY_BUDGET);
        assertThat(ticks).allSatisfy(summary -> assertThat(summary.failures()).isZero());
        assertThat(ledger.items(tenant.id(), 100)).hasSize(DAILY_BUDGET)
                .allSatisfy(item -> assertThat(item.attempts()).isLessThanOrEqualTo(1));
        assertThat(admissions(tenant)).isEqualTo(DAILY_BUDGET);
    }

    private Tenant tenant(String name) {
        return seedTenant(tenants, contexts, name + " " + UUID.randomUUID(), Instant.now());
    }

    /** {@code count} consented customers, each due one day later than the one before, the first a week ago. */
    private List<Customer> dueCustomers(Tenant tenant, int count) throws Exception {
        TenantContext context = context(seedMembership(memberships, contexts, tenant.id(),
                new IdentityId(UUID.randomUUID()), TenantRole.OWNER, Instant.now()));
        List<Customer> due = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            Customer customer = inContext(context, () -> customers.create("Budget customer", null,
                    List.of(new PhoneInput(uniqueTestPhone(), "CR", true))));
            var policy = inContext(context, () -> contacts.get(customer.id()));
            UUID contactId = customer.phones().getFirst().id();
            inContext(context, () -> contacts.changeConsent(customer.id(), contactId, ContactChannel.WHATSAPP,
                    ConsentStatus.GRANTED, ContactIntentSource.CUSTOMER_WRITTEN, policy.version()));
            LocalDate dueDate = today.minusDays(7 - index);
            inContext(context, () -> followUps.configureCustomer(customer.id(), 30, dueDate, 0));
            due.add(customer);
        }
        return due;
    }

    private List<FollowUpCandidate> stored(Tenant tenant) {
        return contexts.callWithTenantId(tenant.id(), () -> candidates.findCandidates(tenant.id(), 100));
    }

    private static int admissions(Tenant tenant) throws SQLException {
        try (Connection connection = migrationConnection()) {
            return queryInt(connection, CANDIDATE_ADMISSIONS, tenant.id().value());
        }
    }

    /** Stands in for the rolling day passing: the tenant's earlier admissions no longer count. */
    private static void forgetAdmissions(Tenant tenant) throws SQLException {
        try (Connection connection = migrationConnection()) {
            executeUpdate(connection, "DELETE FROM dokene.tenant_budget_admissions WHERE tenant_id = ?",
                    tenant.id().value());
        }
    }

    private <T> T inContext(TenantContext context, Callable<T> operation) throws Exception {
        return auditExecution.callWithCorrelation(UUID.randomUUID(),
                () -> contexts.callWithContext(context, operation::call));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new AssertionError("Latch not released");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }
}
