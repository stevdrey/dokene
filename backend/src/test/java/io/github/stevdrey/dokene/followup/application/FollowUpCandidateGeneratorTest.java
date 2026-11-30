package io.github.stevdrey.dokene.followup.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.stevdrey.dokene.customer.domain.CustomerId;
import io.github.stevdrey.dokene.followup.domain.FollowUpCandidate;
import io.github.stevdrey.dokene.followup.domain.FollowUpStatus;
import io.github.stevdrey.dokene.followup.domain.FollowUpTimingSource;
import io.github.stevdrey.dokene.tenant.application.ScopedValueTenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.function.BooleanSupplier;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;

class FollowUpCandidateGeneratorTest {
    private static final Instant NOW = Instant.parse("2026-03-08T05:00:00Z");
    private static final LocalDate TODAY = LocalDate.parse("2026-03-08");

    private final FollowUpCandidateRepository candidates = mock(FollowUpCandidateRepository.class);
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ScopedValueTenantContextProvider contexts = new ScopedValueTenantContextProvider();
    private final TenantId tenantId = TenantId.random();
    /** Admissions left; each admitted candidate takes one, and a rollback to a savepoint gives back what it took. */
    private final AtomicInteger budget = new AtomicInteger(Integer.MAX_VALUE);
    private final List<String> savepoints = new ArrayList<>();
    private final List<TenantId> admitted = new ArrayList<>();

    /** A savepoint records what it did and, when rolled back, gives back the admissions granted under it. */
    @BeforeEach
    void savepointsGiveBackTheirAdmissions() {
        when(candidates.underSavepoint(any())).thenAnswer(invocation -> {
            savepoints.add("create");
            int mark = admitted.size();
            boolean kept = invocation.<BooleanSupplier>getArgument(0).getAsBoolean();
            if (kept) {
                savepoints.add("release");
            } else {
                savepoints.add("rollback");
                budget.addAndGet(admitted.size() - mark);
                admitted.subList(mark, admitted.size()).clear();
            }
            return kept;
        });
    }

    @Test
    void scansUnderTheTenantScopeAtTheClockInstantWithTheConfiguredBatch() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        AtomicReference<Optional<TenantId>> scope = new AtomicReference<>();
        FollowUpCandidate candidate = candidate(TODAY);
        when(candidates.recordDueCandidates(tenantId, NOW, 5)).thenAnswer(invocation -> {
            scope.set(contexts.currentTenantId());
            return List.of(candidate);
        });

        FollowUpCandidateGeneration result = generator(5).generate(tenantId);

        assertThat(scope.get()).contains(tenantId);
        assertThat(contexts.currentTenantId()).isEmpty();
        assertThat(result.outcome()).isEqualTo(FollowUpCandidateGeneration.Outcome.SCANNED);
        assertThat(result.evaluatedAt()).isEqualTo(NOW);
        assertThat(result.recorded()).containsExactly(candidate);
        assertThat(result.batchFull()).isFalse();
        assertThat(result.admissionDenied()).isFalse();
        assertThat(admitted).containsExactly(tenantId);
        assertThat(savepoints).containsExactly("create", "release");
    }

    @Test
    void aPartialAdmissionRecordsAgainOnlyTheAdmittedPrefix() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        when(candidates.recordDueCandidates(tenantId, NOW, 5))
                .thenReturn(List.of(candidate(TODAY), candidate(TODAY), candidate(TODAY)));
        FollowUpCandidate first = candidate(TODAY);
        when(candidates.recordDueCandidates(tenantId, NOW, 2)).thenReturn(List.of(first, candidate(TODAY)));
        budget.set(2);

        FollowUpCandidateGeneration result = generator(5).generate(tenantId);

        assertThat(result.recorded()).hasSize(2).first().isEqualTo(first);
        assertThat(result.admissionDenied()).isTrue();
        assertThat(result.batchFull()).isFalse();
        assertThat(savepoints).containsExactly("create", "rollback", "create", "release");
        assertThat(budget).hasValue(0);
    }

    @Test
    void aDenialOfTheFirstAdmissionSkipsTheInsertAndSpendsNothing() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        when(candidates.recordDueCandidates(tenantId, NOW, 5)).thenReturn(List.of(candidate(TODAY)));
        budget.set(0);

        FollowUpCandidateGeneration result = generator(5).generate(tenantId);

        assertThat(result.outcome()).isEqualTo(FollowUpCandidateGeneration.Outcome.SCANNED);
        assertThat(result.recorded()).isEmpty();
        assertThat(result.admissionDenied()).isTrue();
        assertThat(savepoints).containsExactly("create", "rollback");
        verify(candidates, never()).recordDueCandidates(any(), any(), anyInt());
    }

    /**
     * The flag is scan-level: the first admission is asked before due cycles are evaluated, so an idle tenant whose
     * budget is off or full is reported as denied without any insert, and nothing is spent.
     */
    @Test
    void anIdleTenantRefusedBeforeEvaluationIsReportedDeniedWithoutAnInsert() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        when(candidates.recordDueCandidates(tenantId, NOW, 5)).thenReturn(List.of());
        budget.set(0);

        FollowUpCandidateGeneration result = generator(5).generate(tenantId);

        assertThat(result.recorded()).isEmpty();
        assertThat(result.admissionDenied()).isTrue();
        assertThat(budget).hasValue(0);
        assertThat(admitted).isEmpty();
        verify(candidates, never()).recordDueCandidates(any(), any(), anyInt());
    }

    /** ADR 0041 decision 11: no generator log line ties a tenant id to an admission denial, at any level. */
    @Test
    void admissionDenialsAreNeverLoggedWithTheTenantId() {
        Logger logger = (Logger) LoggerFactory.getLogger(FollowUpCandidateGenerator.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        Level previous = logger.getLevel();
        logger.setLevel(Level.TRACE);
        logger.addAppender(events);
        try {
            when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
            when(candidates.recordDueCandidates(tenantId, NOW, 5)).thenReturn(List.of(candidate(TODAY)));
            budget.set(0);
            assertThat(generator(5).generate(tenantId).admissionDenied()).isTrue();
            assertThat(events.list).isEmpty();

            // A partial admission keeps the operational INFO line for what was recorded, with nothing on admission.
            when(candidates.recordDueCandidates(tenantId, NOW, 5))
                    .thenReturn(List.of(candidate(TODAY), candidate(TODAY), candidate(TODAY)));
            when(candidates.recordDueCandidates(tenantId, NOW, 2))
                    .thenReturn(List.of(candidate(TODAY), candidate(TODAY)));
            budget.set(2);
            assertThat(generator(5).generate(tenantId).admissionDenied()).isTrue();
            assertThat(events.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).contains("recorded=2").doesNotContainIgnoringCase("admission");
            });
        } finally {
            logger.detachAppender(events);
            logger.setLevel(previous);
        }
    }

    @Test
    void aScanWithNothingDueUndoesItsOneAdmissionAndSpendsNothing() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        when(candidates.recordDueCandidates(tenantId, NOW, 5)).thenReturn(List.of());
        budget.set(4);

        FollowUpCandidateGeneration result = generator(5).generate(tenantId);

        assertThat(result.recorded()).isEmpty();
        assertThat(result.admissionDenied()).isFalse();
        assertThat(admitted).isEmpty();
        assertThat(budget).hasValue(4);
        assertThat(savepoints).containsExactly("create", "rollback");
    }

    @Test
    void aFailingBudgetFailsTheScan() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        when(candidates.recordDueCandidates(tenantId, NOW, 5)).thenReturn(List.of(candidate(TODAY)));
        FollowUpCandidateGenerator generator = new FollowUpCandidateGenerator(candidates, tenants, contexts,
                new FollowUpCandidateProperties(5), tenant -> {
                    throw new IllegalStateException("budget outage");
                }, transactions, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> generator.generate(tenantId)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reportsAFullBatchSoTheCallerKnowsMoreCyclesMayRemain() {
        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ACTIVE)));
        when(candidates.recordDueCandidates(tenantId, NOW, 1)).thenReturn(List.of(candidate(TODAY)));

        assertThat(generator(1).generate(tenantId).batchFull()).isTrue();
    }

    @Test
    void skipsMissingAndInactiveTenantsWithoutScanning() {
        when(tenants.findById(tenantId)).thenReturn(Optional.empty());
        assertThat(generator(5).generate(tenantId).outcome())
                .isEqualTo(FollowUpCandidateGeneration.Outcome.TENANT_INACTIVE);

        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.SUSPENDED)));
        FollowUpCandidateGeneration suspended = generator(5).generate(tenantId);
        assertThat(suspended.outcome()).isEqualTo(FollowUpCandidateGeneration.Outcome.TENANT_INACTIVE);
        assertThat(suspended.recorded()).isEmpty();

        when(tenants.findById(tenantId)).thenReturn(Optional.of(tenant(TenantStatus.ARCHIVED)));
        assertThat(generator(5).generate(tenantId).outcome())
                .isEqualTo(FollowUpCandidateGeneration.Outcome.TENANT_INACTIVE);
        verify(candidates, never()).recordDueCandidates(any(), any(), anyInt());
    }

    @Test
    void refusesToRunInsideAnAmbientTenantScope() {
        TenantId other = TenantId.random();
        assertThatThrownBy(() -> contexts.callWithTenantId(other, () -> generator(5).generate(tenantId)))
                .isInstanceOf(IllegalStateException.class);
        verify(candidates, never()).recordDueCandidates(any(), any(), anyInt());
    }

    @Test
    void boundsTheBatchSize() {
        assertThat(new FollowUpCandidateProperties(null).batchSize())
                .isEqualTo(FollowUpCandidateProperties.DEFAULT_BATCH_SIZE);
        assertThatThrownBy(() -> new FollowUpCandidateProperties(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FollowUpCandidateProperties(FollowUpCandidateProperties.MAX_BATCH_SIZE + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void candidatesNeedACycleAnchorAndAReachedDueDate() {
        assertThat(candidate(TODAY).statusWhenGenerated()).isEqualTo(FollowUpStatus.DUE);
        assertThat(candidate(TODAY.minusDays(1)).statusWhenGenerated()).isEqualTo(FollowUpStatus.OVERDUE);
        assertThatThrownBy(() -> candidate(TODAY.plusDays(1))).isInstanceOf(IllegalArgumentException.class);
        for (FollowUpTimingSource source : List.of(FollowUpTimingSource.SNOOZE, FollowUpTimingSource.NONE)) {
            assertThatThrownBy(() -> new FollowUpCandidate(UUID.randomUUID(), tenantId,
                    new CustomerId(UUID.randomUUID()), TODAY, source, 30, 1, TODAY, NOW))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new FollowUpCandidate(UUID.randomUUID(), tenantId,
                new CustomerId(UUID.randomUUID()), TODAY, FollowUpTimingSource.LAST_PURCHASE, 0, 1, TODAY, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private FollowUpCandidateGenerator generator(int batchSize) {
        return new FollowUpCandidateGenerator(candidates, tenants, contexts,
                new FollowUpCandidateProperties(batchSize), this::admit, transactions,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private boolean admit(TenantId tenant) {
        assertThat(contexts.currentTenantId()).contains(tenant);
        if (budget.get() <= 0) {
            return false;
        }
        budget.decrementAndGet();
        admitted.add(tenant);
        return true;
    }

    private Tenant tenant(TenantStatus status) {
        return Tenant.restore(tenantId, "Tenant", status, NOW, NOW, 0);
    }

    private FollowUpCandidate candidate(LocalDate dueDate) {
        return new FollowUpCandidate(UUID.randomUUID(), tenantId, new CustomerId(UUID.randomUUID()), dueDate,
                FollowUpTimingSource.LAST_PURCHASE, 30, 1, TODAY, NOW);
    }
}
