package io.github.stevdrey.dokene.tenant.security;

import static io.github.stevdrey.dokene.tenant.security.FollowUpProviderHealthIntegrationTest.storeHealth;
import static io.github.stevdrey.dokene.tenant.security.FollowUpProviderHealthIntegrationTest.storedHealth;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.context;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.executeUpdate;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.migrationConnection;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.queryInt;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.runtimeConnection;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.runtimeConnectionWithoutContext;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedMembership;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedTenant;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.uniqueTestPhone;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.github.stevdrey.dokene.ai.application.AiProvider;
import io.github.stevdrey.dokene.audit.application.AuditExecutionContext;
import io.github.stevdrey.dokene.audit.testsupport.MutableClock;
import io.github.stevdrey.dokene.customer.application.ContactPolicyService;
import io.github.stevdrey.dokene.customer.application.CustomerService;
import io.github.stevdrey.dokene.customer.application.CustomerService.PhoneInput;
import io.github.stevdrey.dokene.customer.domain.ConsentStatus;
import io.github.stevdrey.dokene.customer.domain.ContactChannel;
import io.github.stevdrey.dokene.customer.domain.ContactIntentSource;
import io.github.stevdrey.dokene.customer.domain.Customer;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateAdmission;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateGenerator;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpCandidateRepository;
import io.github.stevdrey.dokene.followup.application.FollowUpProviderHealth;
import io.github.stevdrey.dokene.followup.application.FollowUpRetryPolicy;
import io.github.stevdrey.dokene.followup.application.FollowUpRetryProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingTenants;
import io.github.stevdrey.dokene.followup.application.FollowUpService;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkAdmission;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkHandler;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedger;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedgerRepository;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProcessor;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkRecoveryService;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkRecoveryService.Refusal;
import io.github.stevdrey.dokene.followup.application.RecordOnlyFollowUpWorkHandler;
import io.github.stevdrey.dokene.followup.domain.FollowUpCandidate;
import io.github.stevdrey.dokene.followup.domain.FollowUpRecoverableWork;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkAttemptResult;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkFailure;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkItem;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkRecoveryAction;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkState;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkerId;
import io.github.stevdrey.dokene.messaging.application.MessagingProvider;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthRecorder;
import io.github.stevdrey.dokene.messaging.application.ProviderReachabilityProbe;
import io.github.stevdrey.dokene.purchase.application.PurchaseService;
import io.github.stevdrey.dokene.template.application.TemplateProviderGateway;
import io.github.stevdrey.dokene.tenant.application.DatabaseContextSigner;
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
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Issue 465 (Phase 4 A5): a synthetic concurrency and fault harness for the composed Phase 4 scheduler against
 * PostgreSQL with forced RLS and the runtime role. Each coordinator is the real A1 to A4 composition (candidate
 * generator, work ledger, work processor, scheduling coordinator) with its own worker id and clock, standing for one
 * backend instance; the real B1 adapter supplies provider health where a test says so, and every generator counts
 * its candidates through the real B2 adapter ({@code FollowUpCandidateBudgetAdapter} over {@code AdmissionBudget},
 * issue 499), with each tenant allowed {@value #DAILY_CANDIDATES} candidates a day. Fixture ports stand in only where
 * the issue allows it: work handlers that stall, fail or begin an effect, and a claim pacing fixture where a test
 * needs a tick to claim fewer items than its batch. Production has no {@code FollowUpWorkAdmission} bean (ADR 0040
 * decision 9): the shared budget is spent at generation, so that fixture paces claims and stands in for nothing.
 *
 * <p>After every test, the provider ports (message send, reachability probe, template gateway and AI) must not have
 * been called at all, and no provider health signal may have been recorded: candidate generation and Phase 4
 * processing never reach a provider.
 */
@SpringBootTest(properties = {"dokene.ai.provider=fake", "dokene.admission.candidates.enabled=true",
        "dokene.admission.candidates.tenant-per-day="
                + FollowUpDistributedSchedulerSafetyIntegrationTest.DAILY_CANDIDATES})
// The pool size and budget settings are this class's own, so its context is closed rather than kept cached.
@DirtiesContext
class FollowUpDistributedSchedulerSafetyIntegrationTest {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final FollowUpWorkHandler RECORD_ONLY = new RecordOnlyFollowUpWorkHandler();
    static final int DAILY_CANDIDATES = 8;
    private static final String CANDIDATE_ADMISSIONS =
            "SELECT count(*) FROM dokene.tenant_budget_admissions WHERE tenant_id = ? AND kind = 'CANDIDATE'";

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        TenantSecurityIntegrationFixture.configure(registry);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "8");
    }

    @MockitoSpyBean MessagingProvider messagingProvider;
    @MockitoSpyBean ProviderReachabilityProbe reachabilityProbe;
    @MockitoSpyBean TemplateProviderGateway templateGateway;
    @MockitoSpyBean ProviderHealthRecorder healthRecorder;
    @MockitoSpyBean AiProvider aiProvider;

    @Autowired ObjectProvider<FollowUpProviderHealth> productionHealth;
    @Autowired FollowUpCandidateAdmission candidateAdmission;
    @Autowired ObjectProvider<FollowUpWorkAdmission> productionWorkAdmission;
    @Autowired FollowUpSchedulingTenants schedulingTenants;
    @Autowired FollowUpWorkLedgerRepository workRepository;
    @Autowired FollowUpWorkRecoveryService recovery;
    @Autowired FollowUpCandidateRepository candidates;
    @Autowired FollowUpService followUps;
    @Autowired ContactPolicyService contacts;
    @Autowired CustomerService customers;
    @Autowired PurchaseService purchases;
    @Autowired TenantRepository tenants;
    @Autowired TenantMembershipRepository memberships;
    @Autowired TenantContextProvider contexts;
    @Autowired AuditExecutionContext auditExecution;
    @Autowired DatabaseContextSigner signer;
    @Autowired PlatformTransactionManager transactionManager;

    private Tenant tenantA;
    private Tenant tenantB;
    private TenantContext ownerA;
    private TenantContext ownerB;
    private Instant now;
    private LocalDate today;

    @BeforeEach
    void setUp() throws Exception {
        now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        tenantA = seedTenant(tenants, contexts, "Distributed A " + UUID.randomUUID(), now);
        tenantB = seedTenant(tenants, contexts, "Distributed B " + UUID.randomUUID(), now);
        ownerA = member(tenantA);
        ownerB = member(tenantB);
    }

    @AfterEach
    void neverReachesAProvider() throws Exception {
        try {
            verifyNoInteractions(messagingProvider, reachabilityProbe, templateGateway, aiProvider);
            // The store behind the recorder also serves the B1 adapter's reads; no signal may ever be recorded.
            verify(healthRecorder, never()).record(any(), any());
            for (Tenant tenant : List.of(tenantA, tenantB)) {
                assertThat(outboundMessages(tenant)).as("messages created for a scheduler tenant").isZero();
            }
        } finally {
            FollowUpProviderHealthIntegrationTest.restoreSeededHealthRow();
        }
    }

    /** Two instances tick at once while their handlers are in flight: every cycle is handled exactly once. */
    @Test
    void twoInstancesWithHandlersInFlightHandleEachCycleExactlyOnce() throws Exception {
        List<Customer> dueA = dueCustomers(ownerA, 6, today);
        List<Customer> dueB = dueCustomers(ownerB, 6, today);
        storeHealth("HEALTHY", "now()", "NULL");
        String healthy = storedHealth();
        Map<UUID, AtomicInteger> handled = new ConcurrentHashMap<>();
        FollowUpWorkHandler slow = lease -> {
            handled.computeIfAbsent(lease.claim().candidateId(), id -> new AtomicInteger()).incrementAndGet();
            assertThat(lease.renew()).isTrue();
            sleep(Duration.ofMillis(15));
            return new FollowUpWorkAttemptResult.Completed();
        };
        ClaimPacingFixture budget = new ClaimPacingFixture(3);
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        FollowUpSchedulingCoordinator instanceA = coordinator("instance-a", clock, productionHealth, slow, budget);
        FollowUpSchedulingCoordinator instanceB = coordinator("instance-b", clock, productionHealth, slow, budget);
        int auditA = auditRows(tenantA);
        int auditB = auditRows(tenantB);
        CountDownLatch start = new CountDownLatch(1);
        List<TickSummary> summaries = new ArrayList<>();

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<List<TickSummary>> a = executor.submit(() -> tickRepeatedly(start, instanceA, 6));
            Future<List<TickSummary>> b = executor.submit(() -> tickRepeatedly(start, instanceB, 6));
            start.countDown();
            summaries.addAll(a.get(90, TimeUnit.SECONDS));
            summaries.addAll(b.get(90, TimeUnit.SECONDS));
        }

        for (Tenant tenant : List.of(tenantA, tenantB)) {
            List<FollowUpWorkItem> items = items(tenant);
            assertThat(items).hasSize(6).allSatisfy(item -> {
                assertThat(item.state()).isEqualTo(FollowUpWorkState.COMPLETED);
                assertThat(item.attempts()).isEqualTo(1);
                assertThat(handled.get(item.candidateId())).as("handler calls for one cycle").hasValue(1);
            });
            assertThat(candidates(tenant)).hasSize(6);
        }
        assertThat(handled).hasSize(12);
        assertThat(customerIds(tenantA)).containsExactlyInAnyOrderElementsOf(dueA.stream().map(c -> c.id().value())
                .toList());
        assertThat(customerIds(tenantB)).containsExactlyInAnyOrderElementsOf(dueB.stream().map(c -> c.id().value())
                .toList());
        // A tick visits two tenants. Each visit claims at most the 3 items the pacing fixture granted, and some tick
        // claimed more than 2, which only the real adapter's HEALTHY read allows: UNKNOWN, DEGRADED or a missing
        // monitor would cap every visit at one work claim (ADR 0039 decision 4).
        assertThat(summaries).extracting(TickSummary::itemsClaimed).allSatisfy(claimed ->
                assertThat(claimed).isLessThanOrEqualTo(6));
        assertThat(summaries).extracting(TickSummary::itemsClaimed).anySatisfy(claimed ->
                assertThat(claimed).isGreaterThan(2));
        assertThat(summaries.stream().mapToInt(TickSummary::itemsClaimed).sum()).isEqualTo(12);
        // The pacing fixture was asked for this harness's tenants only, always for the configured batch, and the real
        // adapter read the shared health row without writing it.
        assertThat(budget.tenantsAsked()).containsOnly(tenantA.id(), tenantB.id());
        assertThat(budget.requested()).containsOnly(5);
        assertThat(storedHealth()).isEqualTo(healthy);
        // A record, not an action: no audit event is written by scheduling.
        assertThat(auditRows(tenantA)).isEqualTo(auditA);
        assertThat(auditRows(tenantB)).isEqualTo(auditB);
    }

    /**
     * Two instances generate for the same tenants against the real B2 candidate budget: together they never record more
     * than a tenant's daily budget, a noisy tenant leaves its neighbour's budget untouched, and a cycle the budget
     * refused gets no candidate, no work item and no attempt, and is recorded and charged once the day has room again.
     * Both instances share the one budget bean of this JVM, so this proves the totals and the stored admission rows, not
     * enforcement across processes. {@code AdmissionBudgetContentionIntegrationTest} adds PostgreSQL contention between
     * separate connections and transactions, still in one JVM; B2 and the composed scheduler across separate processes
     * are not exercised here.
     */
    @Test
    void twoInstancesShareTheRealCandidateBudgetAndARefusedCycleStaysDueWithoutAnAttempt() throws Exception {
        List<Customer> noisy = dueCustomers(ownerA, DAILY_CANDIDATES + 3, today);
        dueCustomers(ownerB, 2, today);
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        // No claim admission, exactly as production: the shared budget is spent at generation only.
        FollowUpSchedulingCoordinator instanceA = coordinator("instance-a", clock, null, RECORD_ONLY, null);
        FollowUpSchedulingCoordinator instanceB = coordinator("instance-b", clock, null, RECORD_ONLY, null);
        CountDownLatch start = new CountDownLatch(1);
        List<TickSummary> summaries = new ArrayList<>();

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<List<TickSummary>> a = executor.submit(() -> tickRepeatedly(start, instanceA, 4));
            Future<List<TickSummary>> b = executor.submit(() -> tickRepeatedly(start, instanceB, 4));
            start.countDown();
            summaries.addAll(a.get(90, TimeUnit.SECONDS));
            summaries.addAll(b.get(90, TimeUnit.SECONDS));
        }

        assertThat(productionWorkAdmission.getIfAvailable()).isNull();
        assertThat(summaries).allSatisfy(summary -> assertThat(summary.failures()).isZero());
        assertThat(summaries.stream().mapToInt(TickSummary::candidatesRecorded).sum())
                .isEqualTo(DAILY_CANDIDATES + 2);
        assertThat(candidates(tenantA)).hasSize(DAILY_CANDIDATES);
        assertThat(candidateAdmissions(tenantA)).isEqualTo(DAILY_CANDIDATES);
        assertThat(candidates(tenantB)).hasSize(2);
        assertThat(candidateAdmissions(tenantB)).isEqualTo(2);
        assertOneCompletedItemPerCandidate(tenantA, DAILY_CANDIDATES);
        assertOneCompletedItemPerCandidate(tenantB, 2);
        Set<UUID> refused = new HashSet<>(noisy.stream().map(customer -> customer.id().value()).toList());
        customerIds(tenantA).forEach(refused::remove);
        assertThat(refused).hasSize(3);

        // The rolling day passes for tenant A: the refused cycles are still due, and are recorded and charged once.
        forgetCandidateAdmissions(tenantA);
        TickSummary later = instanceB.tick();

        assertThat(later.candidatesRecorded()).isEqualTo(3);
        assertThat(later.failures()).isZero();
        assertThat(candidateAdmissions(tenantA)).as("admissions charged after the reset").isEqualTo(3);
        assertThat(candidateAdmissions(tenantB)).isEqualTo(2);
        assertOneCompletedItemPerCandidate(tenantA, DAILY_CANDIDATES + 3);
        assertOneCompletedItemPerCandidate(tenantB, 2);
        assertThat(customerIds(tenantA)).containsExactlyInAnyOrderElementsOf(noisy.stream()
                .map(customer -> customer.id().value()).toList());
    }

    /** Exactly {@code count} candidates, each with exactly one work item, completed on its first attempt. */
    private void assertOneCompletedItemPerCandidate(Tenant tenant, int count) {
        List<FollowUpWorkItem> work = items(tenant);
        assertThat(work).hasSize(count).allSatisfy(item -> {
            assertThat(item.state()).isEqualTo(FollowUpWorkState.COMPLETED);
            assertThat(item.attempts()).isEqualTo(1);
        });
        assertThat(work).extracting(FollowUpWorkItem::candidateId).containsExactlyInAnyOrderElementsOf(
                candidates(tenant).stream().map(FollowUpCandidate::id).toList());
    }

    /**
     * An instance stalls in its handler past its lease (a long GC pause or a frozen pod). Another instance takes the item
     * over; when the stalled holder wakes up its outcome is fenced off and the takeover's completion stands.
     */
    @Test
    void aStalledHolderWhoseLeaseExpiredCannotCommitOverTheInstanceThatTookOver() throws Exception {
        dueCustomers(ownerA, 1, today);
        StallingHandler stalled = new StallingHandler(false);
        FollowUpSchedulingCoordinator instanceA = coordinator("stalled", Clock.fixed(now, ZoneOffset.UTC), null,
                stalled, null);
        AtomicInteger takeoverCalls = new AtomicInteger();
        FollowUpSchedulingCoordinator instanceB = coordinator("takeover",
                Clock.fixed(now.plus(LEASE).plusSeconds(1), ZoneOffset.UTC), null, lease -> {
                    takeoverCalls.incrementAndGet();
                    return new FollowUpWorkAttemptResult.Completed();
                }, null);

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<TickSummary> stalledTick = executor.submit(instanceA::tick);
            stalled.awaitEntered();
            TickSummary takeover = instanceB.tick();
            assertThat(takeover.itemsClaimed()).isEqualTo(1);
            assertThat(takeover.itemsCompleted()).isEqualTo(1);
            stalled.release();

            TickSummary late = stalledTick.get(30, TimeUnit.SECONDS);
            assertThat(late.itemsClaimed()).isEqualTo(1);
            assertThat(late.itemsCompleted()).as("the stale holder's completion").isZero();
        }

        assertThat(takeoverCalls).hasValue(1);
        assertThat(items(tenantA)).singleElement().satisfies(item -> {
            assertThat(item.state()).isEqualTo(FollowUpWorkState.COMPLETED);
            assertThat(item.attempts()).isEqualTo(2);
            assertThat(item.claimedBy()).contains(new FollowUpWorkerId("takeover"));
        });
    }

    /**
     * A holder that began an external effect and then lost its lease (it crashed or froze) is never taken over: the next
     * claim sends the item to recovery as an unknown outcome, which holds back the customer's newer cycle until a member
     * resolves it, and is never requeued.
     */
    @Test
    void aHolderLostAfterBeginningAnEffectSendsItsItemToRecoveryNeverToAnotherInstance() throws Exception {
        Customer customer = dueCustomers(ownerA, 1, today.minusDays(1)).getFirst();
        StallingHandler effectful = new StallingHandler(true);
        FollowUpSchedulingCoordinator instanceA = coordinator("effectful", Clock.fixed(now, ZoneOffset.UTC), null,
                effectful, null);
        AtomicInteger takeoverCalls = new AtomicInteger();
        FollowUpWorkHandler counting = lease -> {
            takeoverCalls.incrementAndGet();
            return new FollowUpWorkAttemptResult.Completed();
        };
        Instant afterLease = now.plus(LEASE).plusSeconds(1);

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<TickSummary> lostTick = executor.submit(instanceA::tick);
            effectful.awaitEntered();
            assertThat(effectful.effectBegan()).isTrue();
            assertThat(coordinator("instance-b", Clock.fixed(afterLease, ZoneOffset.UTC), null, counting, null).tick()
                    .itemsClaimed()).isZero();
            effectful.release();
            assertThat(lostTick.get(30, TimeUnit.SECONDS).itemsCompleted()).isZero();
        }

        assertThat(takeoverCalls).hasValue(0);
        UUID item = items(tenantA).getFirst().candidateId();
        assertThat(items(tenantA)).singleElement().satisfies(work -> {
            assertThat(work.state()).isEqualTo(FollowUpWorkState.EXHAUSTED);
            assertThat(work.attempts()).isEqualTo(1);
            assertThat(work.lastFailure()).contains(FollowUpWorkFailure.OUTCOME_UNKNOWN);
        });
        assertThat(inContext(ownerA, () -> recovery.recoverable(10))).singleElement()
                .satisfies(view -> assertThat(view.outcomeUnknown()).isTrue());
        assertThatThrownBy(() -> inContext(ownerA, () -> recovery.recover(item, FollowUpWorkRecoveryAction.REQUEUE, 0)))
                .isInstanceOfSatisfying(FollowUpWorkRecoveryService.RecoveryRefusedException.class,
                        refused -> assertThat(refused.refusal()).isEqualTo(Refusal.OUTCOME_UNKNOWN));

        // A newer cycle is recorded but waits behind the unknown outcome.
        inContext(ownerA, () -> followUps.configureCustomer(customer.id(), 7, today,
                followUps.customerPolicy(customer.id()).version()));
        TickSummary held = coordinator("instance-b", Clock.fixed(afterLease.plusSeconds(1), ZoneOffset.UTC), null,
                counting, null).tick();
        assertThat(held.candidatesRecorded()).isEqualTo(1);
        assertThat(held.itemsEnqueued()).isZero();
        assertThat(takeoverCalls).hasValue(0);

        // Once a member resolves it, the newer cycle is processed as its own follow-up, once.
        assertThat(inContext(ownerA, () -> recovery.recover(item, FollowUpWorkRecoveryAction.RESOLVE, 0)).applied())
                .isTrue();
        TickSummary released = coordinator("instance-b", Clock.fixed(afterLease.plusSeconds(2), ZoneOffset.UTC), null,
                counting, null).tick();
        assertThat(released.itemsEnqueued()).isEqualTo(1);
        assertThat(released.itemsCompleted()).isEqualTo(1);
        assertThat(takeoverCalls).hasValue(1);
    }

    /**
     * Transient failures alternate between two instances, back off between attempts and exhaust the item at the attempt
     * limit; nothing claims it again until a member requeues it, and the requeue is worked once.
     */
    @Test
    void transientFailuresAcrossInstancesBackOffAndExhaustAtTheAttemptLimit() throws Exception {
        dueCustomers(ownerA, 1, today);
        AtomicInteger attempts = new AtomicInteger();
        FollowUpWorkHandler failing = lease -> {
            attempts.incrementAndGet();
            return new FollowUpWorkAttemptResult.Transient(FollowUpWorkFailure.PROCESSING_ERROR);
        };
        MutableClock clockA = new MutableClock(now);
        MutableClock clockB = new MutableClock(now);
        FollowUpSchedulingCoordinator instanceA = coordinator("retry-a", clockA, null, failing, null);
        FollowUpSchedulingCoordinator instanceB = coordinator("retry-b", clockB, null, failing, null);

        assertThat(instanceA.tick().itemsClaimed()).isEqualTo(1);
        FollowUpWorkItem retrying = items(tenantA).getFirst();
        assertThat(retrying.state()).isEqualTo(FollowUpWorkState.RETRY_DUE);
        assertThat(retrying.availableAt()).isAfter(now).isBeforeOrEqualTo(now.plus(Duration.ofMinutes(1)));
        // Before the backoff ends, the other instance claims nothing.
        assertThat(instanceB.tick().itemsClaimed()).isZero();

        clockB.advance(Duration.ofMinutes(2));
        assertThat(instanceB.tick().itemsClaimed()).isEqualTo(1);
        clockA.advance(Duration.ofMinutes(5));
        assertThat(instanceA.tick().itemsClaimed()).isEqualTo(1);

        FollowUpWorkItem exhausted = items(tenantA).getFirst();
        assertThat(exhausted.state()).isEqualTo(FollowUpWorkState.EXHAUSTED);
        assertThat(exhausted.attempts()).isEqualTo(3);
        assertThat(exhausted.lastFailure()).contains(FollowUpWorkFailure.PROCESSING_ERROR);
        clockB.advance(Duration.ofHours(1));
        assertThat(instanceB.tick().itemsClaimed()).isZero();
        assertThat(attempts).hasValue(3);

        List<FollowUpRecoverableWork> awaiting = inContext(ownerA, () -> recovery.recoverable(10));
        assertThat(awaiting).singleElement().satisfies(view -> {
            assertThat(view.outcomeUnknown()).isFalse();
            assertThat(view.attempts()).isEqualTo(3);
        });
        assertThat(inContext(ownerA, () -> recovery.recover(exhausted.candidateId(), FollowUpWorkRecoveryAction.REQUEUE,
                0)).applied()).isTrue();
        TickSummary requeued = coordinator("retry-b", clockB, null, RECORD_ONLY, null).tick();
        assertThat(requeued.itemsClaimed()).isEqualTo(1);
        assertThat(requeued.itemsCompleted()).isEqualTo(1);
        assertThat(items(tenantA).getFirst().state()).isEqualTo(FollowUpWorkState.COMPLETED);
    }

    /**
     * Two instances tick across the US fall-back transition. Each cycle starts at the tenant's local midnight under the
     * offset in force that day (-04:00 before the transition, -05:00 after it), not at a UTC boundary or at a fixed
     * offset, and is recorded and completed once, including through the repeated local hour.
     */
    @Test
    void twoInstancesStartEachCycleAtLocalMidnightUnderTheOffsetInForceAcrossFallBack() throws Exception {
        inContext(ownerA, () -> followUps.configureTenant(1, NEW_YORK, 0));
        Customer customer = consentedCustomer(ownerA, "Fall back customer");
        // 12:00 EDT on 2025-11-01. New York returns to EST at 06:00Z on 2025-11-02, so the local 2025-11-02 runs from
        // 04:00Z to 05:00Z on 2025-11-03 and 01:00-02:00 local happens twice.
        inContext(ownerA, () -> purchases.record(customer.id(), Instant.parse("2025-11-01T16:00:00Z"), "Fall back",
                "fall-back-" + UUID.randomUUID()));
        // 11:00 EST on 2025-11-02: due on the local 2025-11-03, which starts at 05:00Z. A fixed -04:00 offset would
        // start it at 04:00Z instead, so the 04:59:59Z tick tells the zone rules apart from a fixed offset.
        Customer afterTransition = consentedCustomer(ownerA, "After transition customer");
        inContext(ownerA, () -> purchases.record(afterTransition.id(), Instant.parse("2025-11-02T16:00:00Z"),
                "After fall back", "after-fall-back-" + UUID.randomUUID()));
        List<TickSummary> ticks = new ArrayList<>();
        String[] instants = {"2025-11-02T03:59:59Z", "2025-11-02T04:00:00Z", "2025-11-02T05:30:00Z",
            "2025-11-02T06:30:00Z", "2025-11-03T04:59:59Z", "2025-11-03T05:00:00Z"};
        for (int index = 0; index < instants.length; index++) {
            String worker = index % 2 == 0 ? "dst-a" : "dst-b";
            ticks.add(coordinator(worker, Clock.fixed(Instant.parse(instants[index]), ZoneOffset.UTC), null,
                    RECORD_ONLY, null, Set.of(tenantA.id())).tick());
        }

        assertThat(ticks).extracting(TickSummary::candidatesRecorded).containsExactly(0, 1, 0, 0, 0, 1);
        assertThat(ticks).extracting(TickSummary::itemsCompleted).containsExactly(0, 1, 0, 0, 0, 1);
        assertThat(candidates(tenantA)).hasSize(2).allSatisfy(candidate -> {
            LocalDate expected = candidate.customerId().equals(customer.id()) ? LocalDate.parse("2025-11-02")
                    : LocalDate.parse("2025-11-03");
            assertThat(candidate.dueDate()).isEqualTo(expected);
            assertThat(candidate.generatedOn()).isEqualTo(expected);
        });
        assertThat(candidates(tenantA)).extracting(FollowUpCandidate::customerId)
                .containsExactlyInAnyOrder(customer.id(), afterTransition.id());
        assertThat(items(tenantA)).hasSize(2).allSatisfy(item -> {
            assertThat(item.state()).isEqualTo(FollowUpWorkState.COMPLETED);
            assertThat(item.attempts()).isEqualTo(1);
            assertThat(item.claimedBy()).contains(new FollowUpWorkerId("dst-b"));
        });
    }

    /** A tick refuses to start inside a tenant scope, and a tenant suspended after its page was read gets nothing. */
    @Test
    void ticksRunOnlyFromTrustedScopeAndSkipATenantSuspendedAfterThePageWasRead() throws Exception {
        dueCustomers(ownerA, 1, today);
        dueCustomers(ownerB, 1, today);
        ClaimPacingFixture budget = new ClaimPacingFixture(5);
        FollowUpSchedulingCoordinator coordinator = coordinator("scoped", Clock.fixed(now, ZoneOffset.UTC), null,
                RECORD_ONLY, budget);

        assertThatThrownBy(() -> contexts.callWithTenantId(tenantA.id(), coordinator::tick))
                .isInstanceOf(IllegalStateException.class);
        assertThat(candidates(tenantA)).isEmpty();

        // The page still lists tenant B, as a page read just before the suspension would.
        Tenant suspended = contexts.callWithTenantId(tenantB.id(), () -> tenants.findById(tenantB.id())).orElseThrow();
        suspended.suspend(now.plusSeconds(1));
        contexts.callWithTenantId(tenantB.id(), () -> tenants.save(suspended));
        FollowUpSchedulingTenants stalePage = (after, limit) -> after.isEmpty() ? List.of(tenantB.id()) : List.of();
        TickSummary summary = coordinator("scoped", Clock.fixed(now, ZoneOffset.UTC), null, RECORD_ONLY, budget,
                stalePage).tick();

        assertThat(summary.tenantsVisited()).isEqualTo(1);
        assertThat(summary.candidatesRecorded()).isZero();
        assertThat(summary.itemsEnqueued()).isZero();
        assertThat(summary.itemsClaimed()).isZero();
        assertThat(candidates(tenantB)).isEmpty();
        assertThat(items(tenantB)).isEmpty();
        assertThat(budget.tenantsAsked()).isEmpty();
        assertThat(candidateAdmissions(tenantB)).isZero();
    }

    /** What the scheduler writes stays inside its tenant: forced RLS hides it and the runtime role cannot delete it. */
    @Test
    void scheduledWorkStaysInsideItsTenantUnderForcedRowLevelSecurity() throws Exception {
        dueCustomers(ownerA, 2, today);
        dueCustomers(ownerB, 1, today);
        coordinator("isolation", Clock.fixed(now, ZoneOffset.UTC), null, RECORD_ONLY, null).tick();
        assertThat(items(tenantA)).hasSize(2);
        assertThat(items(tenantB)).hasSize(1);

        // Tenant B's scope sees none of tenant A's candidates or items, even when it asks for tenant A by id.
        assertThat(contexts.callWithTenantId(tenantB.id(), () -> workRepository.findItems(tenantA.id(), 100)))
                .isEmpty();
        assertThat(contexts.callWithTenantId(tenantB.id(), () -> candidates.findCandidates(tenantA.id(), 100)))
                .isEmpty();
        String countA = "SELECT count(*) FROM dokene.%s WHERE tenant_id = ?";
        try (Connection runtimeB = runtimeConnection(signer.issueTenantContext(tenantB.id()));
                Connection noContext = runtimeConnectionWithoutContext()) {
            for (String table : List.of("follow_up_candidates", "follow_up_work_items")) {
                assertThat(queryInt(runtimeB, countA.formatted(table), tenantA.id().value())).isZero();
                assertThat(queryInt(runtimeB, countA.formatted(table), tenantB.id().value())).isPositive();
                assertThat(queryInt(noContext, countA.formatted(table), tenantA.id().value())).isZero();
            }
            try (Statement delete = runtimeB.createStatement()) {
                assertThatThrownBy(() -> delete.executeUpdate("DELETE FROM dokene.follow_up_work_items"))
                        .isInstanceOfSatisfying(SQLException.class,
                                denied -> assertThat(denied.getSQLState()).isEqualTo("42501"));
            }
        }
        assertThat(items(tenantB)).hasSize(1);
    }

    /**
     * Consent withdrawn, or do-not-contact set, after a candidate was recorded: processing still only records the cycle,
     * the last-moment contact gate still refuses the customer, and no newer cycle is recorded while it stays withdrawn.
     */
    @Test
    void contactPolicyChangesAfterGenerationNeverLeadToAMessageAndStopNewCycles() throws Exception {
        List<Customer> due = dueCustomers(ownerA, 3, today.minusDays(1));
        Customer stays = due.get(0);
        Customer revoked = due.get(1);
        Customer doNotContact = due.get(2);
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        FollowUpSchedulingCoordinator generationOnly = coordinator(properties("generation", true, false), clock,
                null, RECORD_ONLY, null, Set.of(tenantA.id()));
        FollowUpSchedulingCoordinator processingOnly = coordinator(properties("processing", false, true), clock,
                null, RECORD_ONLY, null, Set.of(tenantA.id()));

        assertThat(generationOnly.tick().candidatesRecorded()).isEqualTo(3);
        UUID revokedContact = revoked.phones().getFirst().id();
        inContext(ownerA, () -> contacts.changeConsent(revoked.id(), revokedContact, ContactChannel.WHATSAPP,
                ConsentStatus.REVOKED, ContactIntentSource.CUSTOMER_WRITTEN, contacts.get(revoked.id()).version()));
        inContext(ownerA, () -> contacts.changeDoNotContact(doNotContact.id(), true,
                ContactIntentSource.CUSTOMER_WRITTEN, contacts.get(doNotContact.id()).version()));

        TickSummary processed = processingOnly.tick();
        assertThat(processed.itemsCompleted()).isEqualTo(3);
        for (Customer refused : List.of(revoked, doNotContact)) {
            UUID contactId = refused.phones().getFirst().id();
            assertThat(inContext(ownerA, () -> contacts.evaluate(refused.id(), contactId, ContactChannel.WHATSAPP))
                    .eligible()).as("last-moment contact gate").isFalse();
        }

        // A newer cycle for every customer: only the one who can still be contacted gets a candidate.
        for (Customer customer : due) {
            inContext(ownerA, () -> followUps.configureCustomer(customer.id(), 7, today,
                    followUps.customerPolicy(customer.id()).version()));
        }
        assertThat(generationOnly.tick().candidatesRecorded()).isEqualTo(1);
        assertThat(candidates(tenantA)).filteredOn(candidate -> candidate.dueDate().equals(today))
                .singleElement().satisfies(candidate -> assertThat(candidate.customerId()).isEqualTo(stays.id()));
    }

    private List<TickSummary> tickRepeatedly(CountDownLatch start, FollowUpSchedulingCoordinator coordinator,
            int ticks) {
        try {
            assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
        List<TickSummary> summaries = new ArrayList<>();
        for (int tick = 0; tick < ticks; tick++) {
            TickSummary summary = coordinator.tick();
            assertThat(summary.outcome()).isEqualTo(TickSummary.Outcome.RAN);
            assertThat(summary.failures()).isZero();
            summaries.add(summary);
        }
        return summaries;
    }

    private FollowUpSchedulingCoordinator coordinator(String worker, Clock clock,
            ObjectProvider<FollowUpProviderHealth> health, FollowUpWorkHandler handler, FollowUpWorkAdmission budget) {
        return coordinator(worker, clock, health, handler, budget, Set.of(tenantA.id(), tenantB.id()));
    }

    private FollowUpSchedulingCoordinator coordinator(String worker, Clock clock,
            ObjectProvider<FollowUpProviderHealth> health, FollowUpWorkHandler handler, FollowUpWorkAdmission budget,
            Set<TenantId> mine) {
        return coordinator(worker, clock, health, handler, budget, onlyThese(mine));
    }

    private FollowUpSchedulingCoordinator coordinator(String worker, Clock clock,
            ObjectProvider<FollowUpProviderHealth> health, FollowUpWorkHandler handler, FollowUpWorkAdmission budget,
            FollowUpSchedulingTenants page) {
        return coordinator(properties(worker, true, true), clock, health, handler, budget, page);
    }

    private FollowUpSchedulingCoordinator coordinator(FollowUpSchedulerProperties properties, Clock clock,
            ObjectProvider<FollowUpProviderHealth> health, FollowUpWorkHandler handler, FollowUpWorkAdmission budget,
            Set<TenantId> mine) {
        return coordinator(properties, clock, health, handler, budget, onlyThese(mine));
    }

    /**
     * One backend instance: the real A1 to A4 composition with its own worker id and clock. Without {@code health} the
     * processor gets a HEALTHY fixture; without {@code budget} the coordinator admits the configured batch, as production
     * does (ADR 0040 decision 9). The generator always counts candidates through the real B2 adapter.
     */
    private FollowUpSchedulingCoordinator coordinator(FollowUpSchedulerProperties properties, Clock clock,
            ObjectProvider<FollowUpProviderHealth> health, FollowUpWorkHandler handler, FollowUpWorkAdmission budget,
            FollowUpSchedulingTenants page) {
        FollowUpWorkProperties work = new FollowUpWorkProperties(20, LEASE, 3);
        FollowUpWorkLedger ledger = new FollowUpWorkLedger(workRepository, contexts, work, transactionManager, clock);
        FollowUpRetryPolicy retries = new FollowUpRetryPolicy(new FollowUpRetryProperties(Duration.ofMinutes(1),
                Duration.ofMinutes(5), 0.2, null));
        FollowUpWorkProcessor processor = new FollowUpWorkProcessor(ledger, retries,
                health != null ? health : beans(FollowUpProviderHealth.class,
                        (FollowUpProviderHealth) tenant -> FollowUpProviderHealth.Availability.HEALTHY), clock);
        FollowUpCandidateGenerator generator = new FollowUpCandidateGenerator(candidates, tenants, contexts,
                new FollowUpCandidateProperties(100), candidateAdmission, transactionManager, clock);
        return new FollowUpSchedulingCoordinator(page, generator, ledger, processor, handler,
                beans(FollowUpWorkAdmission.class, budget), contexts, properties, work, clock);
    }

    private static FollowUpSchedulerProperties properties(String worker, boolean generation, boolean processing) {
        return new FollowUpSchedulerProperties(true, generation, processing, null, 500, 5, null, null, worker);
    }

    /**
     * Only this test's tenants, through the real V51 finder, so other tests' tenants are never touched. The finder is
     * followed along its keyset cursor to the end, because the shared database may hold more tenants than one page.
     */
    private FollowUpSchedulingTenants onlyThese(Set<TenantId> mine) {
        return (after, limit) -> {
            if (after.isPresent()) {
                return List.of();
            }
            List<TenantId> found = new ArrayList<>();
            Optional<TenantId> cursor = Optional.empty();
            List<TenantId> page;
            do {
                page = schedulingTenants.activeTenantsAfter(cursor, 500);
                page.stream().filter(mine::contains).forEach(found::add);
                cursor = page.isEmpty() ? cursor : Optional.of(page.getLast());
            } while (page.size() == 500);
            return found;
        };
    }

    private static <T> ObjectProvider<T> beans(Class<T> type, T bean) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        if (bean != null) {
            factory.addBean(type.getSimpleName(), bean);
        }
        return factory.getBeanProvider(type);
    }

    private List<Customer> dueCustomers(TenantContext context, int count, LocalDate due) throws Exception {
        List<Customer> created = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            Customer customer = consentedCustomer(context, "Distributed customer " + index);
            inContext(context, () -> followUps.configureCustomer(customer.id(), 7, due, 0));
            created.add(customer);
        }
        return created;
    }

    private Customer consentedCustomer(TenantContext context, String name) throws Exception {
        Customer customer = inContext(context, () -> customers.create(name, null, List.of(new PhoneInput(
                uniqueTestPhone(), "CR", true))));
        var policy = inContext(context, () -> contacts.get(customer.id()));
        UUID contactId = customer.phones().getFirst().id();
        inContext(context, () -> contacts.changeConsent(customer.id(), contactId, ContactChannel.WHATSAPP,
                ConsentStatus.GRANTED, ContactIntentSource.CUSTOMER_WRITTEN, policy.version()));
        return customer;
    }

    private List<FollowUpWorkItem> items(Tenant tenant) {
        return contexts.callWithTenantId(tenant.id(), () -> workRepository.findItems(tenant.id(), 100));
    }

    private List<FollowUpCandidate> candidates(Tenant tenant) {
        return contexts.callWithTenantId(tenant.id(), () -> candidates.findCandidates(tenant.id(), 100));
    }

    private List<UUID> customerIds(Tenant tenant) {
        return items(tenant).stream().map(item -> item.customerId().value()).toList();
    }

    private TenantContext member(Tenant tenant) {
        return context(seedMembership(memberships, contexts, tenant.id(), new IdentityId(UUID.randomUUID()),
                TenantRole.OWNER, now));
    }

    private <T> T inContext(TenantContext context, Callable<T> operation) throws Exception {
        return auditExecution.callWithCorrelation(UUID.randomUUID(),
                () -> contexts.callWithContext(context, operation::call));
    }

    private static int outboundMessages(Tenant tenant) throws SQLException {
        try (Connection migration = migrationConnection()) {
            return queryInt(migration, "SELECT count(*) FROM dokene.outbound_messages WHERE tenant_id = ?",
                    tenant.id().value());
        }
    }

    private static int candidateAdmissions(Tenant tenant) throws SQLException {
        try (Connection migration = migrationConnection()) {
            return queryInt(migration, CANDIDATE_ADMISSIONS, tenant.id().value());
        }
    }

    /** Stands in for the rolling day passing: the tenant's earlier candidate admissions no longer count. */
    private static void forgetCandidateAdmissions(Tenant tenant) throws SQLException {
        try (Connection migration = migrationConnection()) {
            executeUpdate(migration,
                    "DELETE FROM dokene.tenant_budget_admissions WHERE tenant_id = ? AND kind = 'CANDIDATE'",
                    tenant.id().value());
        }
    }

    private static int auditRows(Tenant tenant) throws SQLException {
        try (Connection migration = migrationConnection()) {
            return queryInt(migration, "SELECT count(*) FROM dokene.audit_events WHERE tenant_id = ?",
                    tenant.id().value());
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /**
     * Claim pacing, not B2: grants at most {@code grant} items per visit and records what it was asked, so a test can
     * spread a tenant's work over several ticks. Production has no such bean (ADR 0040 decision 9).
     */
    private static final class ClaimPacingFixture implements FollowUpWorkAdmission {
        private final int grant;
        private final List<TenantId> asked = Collections.synchronizedList(new ArrayList<>());
        private final List<Integer> requested = Collections.synchronizedList(new ArrayList<>());

        private ClaimPacingFixture(int grant) {
            this.grant = grant;
        }

        @Override
        public int admit(TenantId tenant, int requestedItems) {
            asked.add(tenant);
            requested.add(requestedItems);
            return Math.min(grant, requestedItems);
        }

        private List<TenantId> tenantsAsked() {
            return List.copyOf(asked);
        }

        private List<Integer> requested() {
            return List.copyOf(requested);
        }
    }

    /** A handler that blocks once it holds the lease, optionally after beginning an external effect. */
    private static final class StallingHandler implements FollowUpWorkHandler {
        private final boolean beginEffect;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile boolean effectBegan;

        private StallingHandler(boolean beginEffect) {
            this.beginEffect = beginEffect;
        }

        @Override
        public FollowUpWorkAttemptResult handle(Lease lease) {
            if (beginEffect) {
                effectBegan = lease.beginEffect();
            }
            entered.countDown();
            try {
                if (!released.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("never released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            // The holder wakes up believing it finished; the fence must refuse the outcome.
            return new FollowUpWorkAttemptResult.Completed();
        }

        private void awaitEntered() throws InterruptedException {
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
        }

        private void release() {
            released.countDown();
        }

        private boolean effectBegan() {
            return effectBegan;
        }
    }
}
