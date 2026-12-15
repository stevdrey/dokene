// ABOUTME: Pins the follow-up scheduler's orchestration (issue 463, ADR 0040) with fake candidate, ledger, processing,
// ABOUTME: tenant and budget ports: kill switches, bounds, fair rotation, overlap, trusted scope, admission and shutdown.
package io.github.stevdrey.dokene.followup.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.stevdrey.dokene.audit.testsupport.MutableClock;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary.Outcome;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkAttemptResult;
import io.github.stevdrey.dokene.followup.domain.FollowUpWorkerId;
import io.github.stevdrey.dokene.operations.application.OperationsTelemetry;
import io.github.stevdrey.dokene.operations.application.SchedulerRunRecorder;
import io.github.stevdrey.dokene.operations.application.SchedulerRunStore;
import io.github.stevdrey.dokene.tenant.application.ScopedValueTenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

class FollowUpSchedulingCoordinatorTest {
    private static final Instant NOW = Instant.parse("2026-11-27T12:00:00Z");
    private static final FollowUpWorkProperties WORK = new FollowUpWorkProperties(20, null, null);

    private final FollowUpCandidateGenerator generator = mock(FollowUpCandidateGenerator.class);
    private final FollowUpWorkLedger ledger = mock(FollowUpWorkLedger.class);
    private final FollowUpWorkProcessor processor = mock(FollowUpWorkProcessor.class);
    private final FollowUpWorkHandler handler = lease -> new FollowUpWorkAttemptResult.Completed();
    private final ScopedValueTenantContextProvider contexts = new ScopedValueTenantContextProvider();
    private final MutableClock clock = new MutableClock(NOW);
    private final List<TenantId> active = new ArrayList<>();
    private final List<Optional<TenantId>> pagesAfter = Collections.synchronizedList(new ArrayList<>());
    private final FollowUpSchedulingTenants tenants = (after, limit) -> {
        pagesAfter.add(after);
        return active.stream().sorted(Comparator.comparing(TenantId::value, FollowUpSchedulingCoordinatorTest::unsigned))
                .filter(tenant -> after.isEmpty() || unsigned(tenant.value(), after.get().value()) > 0)
                .limit(limit).toList();
    };

    @BeforeEach
    void scansAndBatchesSucceed() {
        // Null-safe, because re-stubbing with when(generator.generate(any())) calls this answer with a null tenant.
        when(generator.generate(any())).thenAnswer(invocation -> invocation.getArgument(0) == null ? null
                : new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                        FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false));
        when(processor.process(any(), any(), anyInt(), any())).thenReturn(
                new FollowUpWorkProcessor.RunSummary(FollowUpProviderHealth.Availability.HEALTHY, 2, 2, 0, 0, 0, 0, 0));
    }

    @Test
    void isOffByDefaultAndThenTouchesNothing() {
        tenants(3);
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(null, null, null, 10, 5), null);

        assertThat(coordinator.tick()).isEqualTo(TickSummary.idle(Outcome.DISABLED));
        coordinator.scheduledTick();

        assertThat(pagesAfter).isEmpty();
        verifyNoInteractions(generator, ledger, processor);
    }

    @Test
    void theGenerationKillSwitchStopsScansButKeepsProcessing() {
        tenants(2);

        TickSummary summary = coordinator(properties(true, false, true, 10, 5), null).tick();

        assertThat(summary.tenantsVisited()).isEqualTo(2);
        verifyNoInteractions(generator);
        verify(ledger, org.mockito.Mockito.times(2)).enqueue(any());
        verify(processor, org.mockito.Mockito.times(2)).process(any(), any(), eq(5), eq(handler));
    }

    @Test
    void theProcessingKillSwitchLeavesGenerationAloneAndNeverClaims() {
        tenants(2);

        TickSummary summary = coordinator(properties(true, true, false, 10, 5), null).tick();

        assertThat(summary.tenantsVisited()).isEqualTo(2);
        verify(generator, org.mockito.Mockito.times(2)).generate(any());
        // Generation never dispatches: with processing off, nothing is enqueued, claimed or handed to the handler.
        verifyNoInteractions(ledger, processor);
    }

    @Test
    void bothKillSwitchesOffListsNoTenantAndDoesNoWork() {
        tenants(2);

        assertThat(coordinator(properties(true, false, false, 10, 5), null).tick())
                .isEqualTo(TickSummary.idle(Outcome.DISABLED));

        // Neither stage would run, so the cross-tenant finder is not even asked.
        assertThat(pagesAfter).isEmpty();
        verifyNoInteractions(generator, ledger, processor);
    }

    @Test
    void visitsABoundedPageAndResumesAfterTheLastTenantSoEveryTenantGetsItsTurn() {
        List<TenantId> all = tenants(5);
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(true, true, true, 2, 5), null);
        List<TenantId> visited = new ArrayList<>();
        when(generator.generate(any())).thenAnswer(invocation -> {
            visited.add(invocation.getArgument(0));
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });

        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(2);
        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(2);
        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(1);
        // The short page wrapped the rotation back to the first tenant.
        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(2);

        assertThat(visited).containsExactly(all.get(0), all.get(1), all.get(2), all.get(3), all.get(4), all.get(0),
                all.get(1));
        assertThat(pagesAfter).containsExactly(Optional.empty(), Optional.of(all.get(1)), Optional.of(all.get(3)),
                Optional.empty());
    }

    @Test
    void aFailingTenantNeverKeepsTheOthersFromTheirTurn() {
        List<TenantId> all = tenants(3);
        when(generator.generate(all.get(0))).thenThrow(new IllegalStateException("customer text must not be logged"));
        when(ledger.enqueue(all.get(0))).thenThrow(new IllegalStateException("database down"));
        when(processor.process(eq(all.get(0)), any(), anyInt(), any())).thenThrow(new IllegalStateException("x"));
        when(ledger.enqueue(all.get(1))).thenReturn(4);

        TickSummary summary = coordinator(properties(true, true, true, 10, 5), null).tick();

        assertThat(summary.outcome()).isEqualTo(Outcome.RAN);
        assertThat(summary.tenantsVisited()).isEqualTo(3);
        assertThat(summary.failures()).isEqualTo(3);
        assertThat(summary.itemsEnqueued()).isEqualTo(4);
        // The failed tenant's enqueue did not stop its own processing: earlier items may still be claimable.
        verify(processor).process(eq(all.get(0)), any(), eq(5), eq(handler));
        verify(processor).process(eq(all.get(2)), any(), eq(5), eq(handler));
    }

    @Test
    void anInactiveTenantIsNeitherEnqueuedNorProcessed() {
        List<TenantId> all = tenants(1);
        when(generator.generate(all.get(0))).thenReturn(new FollowUpCandidateGeneration(all.get(0), NOW,
                FollowUpCandidateGeneration.Outcome.TENANT_INACTIVE, List.of(), false));

        coordinator(properties(true, true, true, 10, 5), null).tick();

        verifyNoInteractions(ledger, processor);
    }

    @Test
    void anUnreadableTenantPageSkipsTheTick() {
        FollowUpSchedulingTenants failing = (after, limit) -> {
            throw new IllegalStateException("database down");
        };
        FollowUpSchedulingCoordinator coordinator = new FollowUpSchedulingCoordinator(failing, generator, ledger,
                processor, handler, admissions(null), contexts, properties(true, true, true, 10, 5), WORK, clock);

        assertThat(coordinator.tick()).isEqualTo(TickSummary.idle(Outcome.TENANTS_UNAVAILABLE));
        verifyNoInteractions(generator, ledger, processor);
    }

    @Test
    void startsNoNewTenantOnceTheTickBudgetIsSpentAndResumesThereNextTick() {
        List<TenantId> all = tenants(3);
        when(generator.generate(any())).thenAnswer(invocation -> {
            clock.advance(Duration.ofSeconds(20));
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(true, true, true, 10, 5), null);

        TickSummary first = coordinator.tick();

        // 30 second budget: the second tenant started at +20s, the third would start at +40s.
        assertThat(first.tenantsVisited()).isEqualTo(2);
        assertThat(first.cutShort()).isTrue();
        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(1);
        assertThat(pagesAfter).containsExactly(Optional.empty(), Optional.of(all.get(1)));
    }

    @Test
    void theBudgetBoundsTheClaimAndADenialSpendsNoAttempt() {
        List<TenantId> all = tenants(3);
        FollowUpWorkAdmission budget = (tenant, requested) -> tenant.equals(all.get(0)) ? 2
                : tenant.equals(all.get(1)) ? 0 : requested;

        TickSummary summary = coordinator(properties(true, true, true, 10, 5), budget).tick();

        verify(processor).process(eq(all.get(0)), any(), eq(2), eq(handler));
        verify(processor, never()).process(eq(all.get(1)), any(), anyInt(), any());
        verify(processor).process(eq(all.get(2)), any(), eq(5), eq(handler));
        assertThat(summary.tenantsNotAdmitted()).isEqualTo(1);
    }

    @Test
    void anAdmissionFailureOrAnOutOfRangeAnswerAdmitsNothing() {
        List<TenantId> all = tenants(2);
        FollowUpWorkAdmission budget = (tenant, requested) -> {
            if (tenant.equals(all.get(0))) {
                throw new IllegalStateException("budget store down");
            }
            return requested + 1;
        };

        TickSummary summary = coordinator(properties(true, true, true, 10, 5), budget).tick();

        verifyNoInteractions(processor);
        assertThat(summary.tenantsNotAdmitted()).isEqualTo(2);
    }

    @Test
    void aBudgetBeanThatFailsToResolveDeniesOnlyThatTenant() {
        List<TenantId> all = tenants(2);
        @SuppressWarnings("unchecked")
        ObjectProvider<FollowUpWorkAdmission> flaky = mock(ObjectProvider.class);
        FollowUpWorkAdmission budget = (tenant, requested) -> requested;
        when(flaky.getIfAvailable()).thenThrow(new BeanCreationException("admission", "lazy init failed"))
                .thenReturn(budget);
        FollowUpSchedulingCoordinator coordinator = new FollowUpSchedulingCoordinator(tenants, generator, ledger,
                processor, handler, flaky, contexts, properties(true, true, true, 10, 5), WORK, clock);

        TickSummary summary = coordinator.tick();

        assertThat(summary.outcome()).isEqualTo(Outcome.RAN);
        assertThat(summary.tenantsVisited()).isEqualTo(2);
        assertThat(summary.tenantsNotAdmitted()).isEqualTo(1);
        // The denied tenant claims nothing, so its queued work keeps every attempt; the next tenant runs in full.
        verify(processor, never()).process(eq(all.get(0)), any(), anyInt(), any());
        verify(processor).process(eq(all.get(1)), any(), eq(5), eq(handler));
        verify(ledger).enqueue(all.get(0));
        verify(ledger).enqueue(all.get(1));
    }

    @Test
    void countsTenantsThatProviderHealthDeferred() {
        tenants(1);
        when(processor.process(any(), any(), anyInt(), any())).thenReturn(FollowUpWorkProcessor.RunSummary.deferred(
                FollowUpProviderHealth.Availability.UNAVAILABLE));

        assertThat(coordinator(properties(true, true, true, 10, 5), null).tick().tenantsDeferred()).isEqualTo(1);
    }

    @Test
    void claimsAsThisInstancesWorker() {
        tenants(1);
        FollowUpSchedulerProperties properties = new FollowUpSchedulerProperties(true, true, true, null, 10, 5, null,
                null, "pod-a");

        coordinator(properties, null).tick();

        verify(processor).process(any(), eq(new FollowUpWorkerId("pod-a")), eq(5), eq(handler));
    }

    @Test
    void refusesToRunInsideATenantScope() {
        tenants(1);
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(true, true, true, 10, 5), null);

        assertThatThrownBy(() -> contexts.callWithTenantId(TenantId.random(), coordinator::tick))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, ledger, processor);
    }

    @Test
    void aTickThatStartsWhileAnotherRunsDoesNothing() throws Exception {
        tenants(1);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(generator.generate(any())).thenAnswer(invocation -> {
            inside.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(true, true, true, 10, 5), null);

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<TickSummary> first = executor.submit(coordinator::tick);
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(coordinator.tick()).isEqualTo(TickSummary.idle(Outcome.OVERLAPPING));

            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).tenantsVisited()).isEqualTo(1);
        }
        verify(generator).generate(any());
        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(1);
    }

    @Test
    void twoInstancesTickIndependentlyAndEachClaimsUnderItsOwnWorker() {
        tenants(2);
        FollowUpSchedulingCoordinator a = coordinator(new FollowUpSchedulerProperties(true, true, true, null, 10, 5,
                null, null, "instance-a"), null);
        FollowUpSchedulingCoordinator b = coordinator(new FollowUpSchedulerProperties(true, true, true, null, 10, 5,
                null, null, "instance-b"), null);

        assertThat(a.tick().tenantsVisited()).isEqualTo(2);
        assertThat(b.tick().tenantsVisited()).isEqualTo(2);

        // Neither instance's tick lock or cursor holds the other back; the database deduplicates their work.
        verify(processor, org.mockito.Mockito.times(2)).process(any(), eq(new FollowUpWorkerId("instance-a")),
                eq(5), eq(handler));
        verify(processor, org.mockito.Mockito.times(2)).process(any(), eq(new FollowUpWorkerId("instance-b")),
                eq(5), eq(handler));
    }

    @Test
    void stoppingWaitsForTheTenantInProgressAndStartsNoOther() throws Exception {
        tenants(3);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(generator.generate(any())).thenAnswer(invocation -> {
            inside.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(true, true, true, 10, 5), null);
        coordinator.start();

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<TickSummary> tick = executor.submit(coordinator::tick);
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> stop = executor.submit((Runnable) () -> coordinator.stop());
            // stop() is waiting for the tick; let the tenant in progress finish.
            awaitStopWaiting(coordinator);
            assertThat(stop.isDone()).isFalse();
            release.countDown();
            stop.get(10, TimeUnit.SECONDS);

            TickSummary summary = tick.get(10, TimeUnit.SECONDS);
            assertThat(summary.tenantsVisited()).isEqualTo(1);
            assertThat(summary.cutShort()).isTrue();
        }
        assertThat(coordinator.isRunning()).isFalse();
        assertThat(coordinator.tick()).isEqualTo(TickSummary.idle(Outcome.STOPPED));
    }

    @Test
    void stoppingGivesUpWaitingAfterTheShutdownTimeout() throws Exception {
        tenants(1);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(generator.generate(any())).thenAnswer(invocation -> {
            inside.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });
        FollowUpSchedulingCoordinator coordinator = coordinator(new FollowUpSchedulerProperties(true, true, true,
                null, 10, 5, null, Duration.ofMillis(50), null), null);
        coordinator.start();

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<TickSummary> tick = executor.submit(coordinator::tick);
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            coordinator.stop();
            assertThat(coordinator.isRunning()).isFalse();
            release.countDown();
            tick.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aRestartAfterATimedOutStopNeverRevivesTheOldTick() throws Exception {
        tenants(2);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(generator.generate(any())).thenAnswer(invocation -> {
            inside.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });
        FollowUpSchedulingCoordinator coordinator = coordinator(new FollowUpSchedulerProperties(true, true, true,
                null, 10, 5, null, Duration.ofMillis(50), null), null);
        coordinator.start();

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<TickSummary> tick = executor.submit(coordinator::tick);
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            coordinator.stop();
            // Restarted while the old tick is still in its first tenant.
            coordinator.start();
            release.countDown();

            TickSummary summary = tick.get(10, TimeUnit.SECONDS);
            assertThat(summary.tenantsVisited()).isEqualTo(1);
            assertThat(summary.cutShort()).isTrue();
        } finally {
            coordinator.stop();
        }
    }

    @Test
    void aRestartedSchedulerTicksAgainFromTheFirstTenant() {
        List<TenantId> all = tenants(3);
        FollowUpSchedulingCoordinator coordinator = coordinator(properties(true, true, true, 2, 5), null);
        coordinator.start();
        coordinator.tick();
        coordinator.stop();
        assertThat(coordinator.tick().outcome()).isEqualTo(Outcome.STOPPED);

        coordinator.start();
        assertThat(coordinator.tick().tenantsVisited()).isEqualTo(1);
        // A new instance after a restart keeps no cursor; the database holds every durable state.
        FollowUpSchedulingCoordinator restarted = coordinator(properties(true, true, true, 2, 5), null);
        restarted.start();
        assertThat(restarted.tick().tenantsVisited()).isEqualTo(2);

        assertThat(pagesAfter).containsExactly(Optional.empty(), Optional.of(all.get(1)), Optional.empty());
        coordinator.stop();
        restarted.stop();
    }

    @Test
    void schedulesTicksOnlyWhileEnabledAndStopsThemOnShutdown() {
        FollowUpSchedulingCoordinator disabled = coordinator(properties(false, true, true, 10, 5), null);
        disabled.start();
        assertThat(disabled.ticksScheduled()).isFalse();
        disabled.stop();

        FollowUpSchedulingCoordinator enabled = coordinator(properties(true, true, true, 10, 5), null);
        enabled.start();
        assertThat(enabled.ticksScheduled()).isTrue();
        enabled.stop();
        assertThat(enabled.ticksScheduled()).isFalse();
        assertThat(enabled.isRunning()).isFalse();
    }

    @Test
    void aScheduledTickSurvivesAFailureSoLaterTicksStillRun() {
        FollowUpSchedulingTenants failing = (after, limit) -> {
            throw new AssertionError("an error from a dependency");
        };
        FollowUpSchedulingCoordinator coordinator = new FollowUpSchedulingCoordinator(failing, generator, ledger,
                processor, handler, admissions(null), contexts, properties(true, true, true, 10, 5), WORK, clock);

        coordinator.scheduledTick();
        coordinator.scheduledTick();
        verifyNoInteractions(generator, ledger, processor);
    }

    @Test
    void aScheduledTickSurvivesAStackOverflowButLetsOtherVirtualMachineErrorsThrough() {
        FollowUpSchedulingTenants overflowing = (after, limit) -> {
            throw new StackOverflowError();
        };
        FollowUpSchedulingCoordinator survivor = new FollowUpSchedulingCoordinator(overflowing, generator, ledger,
                processor, handler, admissions(null), contexts, properties(true, true, true, 10, 5), WORK, clock);
        survivor.scheduledTick();
        survivor.scheduledTick();

        FollowUpSchedulingTenants exhausted = (after, limit) -> {
            throw new OutOfMemoryError();
        };
        FollowUpSchedulingCoordinator fatal = new FollowUpSchedulingCoordinator(exhausted, generator, ledger,
                processor, handler, admissions(null), contexts, properties(true, true, true, 10, 5), WORK, clock);
        assertThatThrownBy(fatal::scheduledTick).isInstanceOf(OutOfMemoryError.class);
    }


    @Test
    void refusesAWorkBatchLargerThanTheLedgerAccepts() {
        assertThatThrownBy(() -> new FollowUpSchedulingCoordinator(tenants, generator, ledger, processor, handler,
                admissions(null), contexts, properties(true, true, true, 10, 21), WORK, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("work-batch-size");
    }

    @Test
    void aDisabledSchedulerNeverBlocksStartupOverItsWorkBatch() {
        new FollowUpSchedulingCoordinator(tenants, generator, ledger, processor, handler, admissions(null), contexts,
                properties(false, true, true, 10, 21), WORK, clock);
        new FollowUpSchedulingCoordinator(tenants, generator, ledger, processor, handler, admissions(null), contexts,
                properties(true, true, false, 10, 21), WORK, clock);
    }

    @Test
    void observersSeeEveryScheduledTickAndOnlyScheduledTicks() {
        tenants(1);
        RecordingObserver observer = new RecordingObserver();
        FollowUpSchedulingCoordinator disabled = observed(tenants, properties(null, null, null, 10, 5), observer);
        FollowUpSchedulingCoordinator enabled = observed(tenants, properties(true, true, true, 10, 5), observer);

        disabled.scheduledTick();
        enabled.scheduledTick();
        // A direct call notifies nobody.
        enabled.tick();

        assertThat(observer.summaries).extracting(TickSummary::outcome).containsExactly(Outcome.DISABLED, Outcome.RAN);
        assertThat(observer.failures).isZero();
    }

    @Test
    void observersHearOfAFailedTickButNotOfAFatalOne() {
        RecordingObserver observer = new RecordingObserver();
        observed((after, limit) -> {
            throw new AssertionError("an error from a dependency");
        }, properties(true, true, true, 10, 5), observer).scheduledTick();
        observed((after, limit) -> {
            throw new StackOverflowError();
        }, properties(true, true, true, 10, 5), observer).scheduledTick();
        assertThat(observer.failures).isEqualTo(2);

        FollowUpSchedulingCoordinator fatal = observed((after, limit) -> {
            throw new OutOfMemoryError();
        }, properties(true, true, true, 10, 5), observer);
        assertThatThrownBy(fatal::scheduledTick).isInstanceOf(OutOfMemoryError.class);
        assertThat(observer.failures).isEqualTo(2);
        assertThat(observer.summaries).isEmpty();
    }

    @Test
    void aFailingObserverNeverStopsTheOthersOrLaterTicks() {
        tenants(1);
        FollowUpTickObserver throwing = new FollowUpTickObserver() {
            @Override
            public void onTick(TickSummary summary) {
                throw new IllegalStateException("an observer failure");
            }

            @Override
            public void onTickFailed() {
                throw new AssertionError("an observer error");
            }
        };
        RecordingObserver after = new RecordingObserver();
        FollowUpSchedulingCoordinator running = observed(tenants, properties(true, true, true, 10, 5), throwing,
                after);
        FollowUpSchedulingCoordinator failing = observed((cursor, limit) -> {
            // A RuntimeException here would be a TENANTS_UNAVAILABLE tick, not a failed one.
            throw new AssertionError("a tick failure");
        }, properties(true, true, true, 10, 5), throwing, after);

        List<String> lines = coordinatorLogDuring(() -> {
            running.scheduledTick();
            running.scheduledTick();
            failing.scheduledTick();
        });

        assertThat(after.summaries).extracting(TickSummary::outcome).containsExactly(Outcome.RAN, Outcome.RAN);
        assertThat(after.failures).isEqualTo(1);
        assertThat(lines).filteredOn(line -> line.startsWith("Follow-up tick observer failed")).containsExactly(
                "Follow-up tick observer failed; exceptionClass=java.lang.IllegalStateException",
                "Follow-up tick observer failed; exceptionClass=java.lang.IllegalStateException",
                "Follow-up tick observer failed; exceptionClass=java.lang.AssertionError");
    }

    @Test
    void aVirtualMachineErrorInAnObserverIsNotSwallowed() {
        tenants(1);
        FollowUpTickObserver exhausted = new FollowUpTickObserver() {
            @Override
            public void onTick(TickSummary summary) {
                throw new OutOfMemoryError();
            }

            @Override
            public void onTickFailed() {
            }
        };

        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5), exhausted);

        List<String> lines = coordinatorLogDuring(
                () -> assertThatThrownBy(coordinator::scheduledTick).isInstanceOf(OutOfMemoryError.class));

        // Nothing else tells an operator why later ticks stopped.
        assertThat(lines).contains("Follow-up scheduler stopped by a virtual machine error in a tick observer; "
                + "no later tick runs until restart; exceptionClass=java.lang.OutOfMemoryError");
    }

    /**
     * Issue 545: a tick that ends while {@code stop()} waits for it writes no run row, so nothing reaches the pool that
     * closes once the lifecycle has stopped, and the run row observer logs no warning.
     */
    @Test
    void aTickEndingWhileTheSchedulerStopsWritesNoRunRow() throws Exception {
        tenants(2);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockFirstScan(inside, release);
        ClosingRunStore pool = new ClosingRunStore();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5),
                new SchedulerRunRecorder(pool, new OperationsTelemetry(registry)));
        coordinator.start();

        List<String> lines = logDuring(SchedulerRunRecorder.class, () -> {
            try (var executor = Executors.newFixedThreadPool(2)) {
                Future<?> tick = executor.submit(coordinator::scheduledTick);
                assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
                Future<?> stop = executor.submit(() -> {
                    coordinator.stop();
                    // The datasource closes once every lifecycle bean has stopped.
                    pool.close();
                });
                // stop() waits for the tick, which is finishing its tenant.
                awaitStopWaiting(coordinator);
                assertThat(stop.isDone()).isFalse();
                release.countDown();
                stop.get(10, TimeUnit.SECONDS);
                tick.get(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                release.countDown();
            }
        });

        assertThat(pool.writes).hasValue(0);
        assertThat(lines).noneMatch(line -> line.startsWith("Scheduler run not recorded"));
        assertThat(registry.counter("dokene.operations.run.record.failures").count()).isZero();
    }

    /** Issue 545: a tick that outlives a timed-out stop finishes after the pool closed and still writes nothing. */
    @Test
    void aTickOutlivingATimedOutStopWritesNoRunRow() throws Exception {
        tenants(1);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockFirstScan(inside, release);
        ClosingRunStore pool = new ClosingRunStore();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, new FollowUpSchedulerProperties(true, true, true,
                null, 10, 5, null, Duration.ofMillis(50), null),
                new SchedulerRunRecorder(pool, new OperationsTelemetry(registry)));
        coordinator.start();

        List<String> lines = logDuring(SchedulerRunRecorder.class, () -> {
            try (var executor = Executors.newSingleThreadExecutor()) {
                Future<?> tick = executor.submit(coordinator::scheduledTick);
                assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
                coordinator.stop();
                pool.close();
                release.countDown();
                tick.get(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });

        assertThat(pool.writes).hasValue(0);
        assertThat(lines).noneMatch(line -> line.startsWith("Scheduler run not recorded"));
        assertThat(registry.counter("dokene.operations.run.record.failures").count()).isZero();
    }

    /** Observers still hear of a tick that ran before any stop, and the run row is written then. */
    @Test
    void aTickBeforeShutdownStillWritesItsRunRow() {
        tenants(1);
        ClosingRunStore pool = new ClosingRunStore();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OperationsTelemetry telemetry = new OperationsTelemetry(registry);
        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5),
                new SchedulerRunRecorder(pool, telemetry), telemetry);
        coordinator.start();
        try {
            coordinator.scheduledTick();
        } finally {
            coordinator.stop();
        }

        assertThat(pool.writes).hasValue(1);
        assertThat(registry.counter("dokene.followup.scheduler.ticks", "outcome", "RAN").count()).isEqualTo(1);
        assertThat(registry.counter("dokene.operations.run.record.failures").count()).isZero();
    }

    /**
     * Issue 545 (F02): a run row write already running when stop begins is waited for within the shutdown budget, so it
     * lands before the pool closes; no later observer is told.
     */
    @Test
    void aRunRowWriteAlreadyRunningIsWaitedForWithinTheShutdownBudget() throws Exception {
        tenants(1);
        ClosingRunStore pool = new ClosingRunStore();
        pool.blockWrites();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RecordingObserver later = new RecordingObserver();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5),
                new SchedulerRunRecorder(pool, new OperationsTelemetry(registry)), later);
        coordinator.start();

        List<String> lines = logDuring(SchedulerRunRecorder.class, () -> {
            try (var executor = Executors.newFixedThreadPool(2)) {
                Future<?> tick = executor.submit(coordinator::scheduledTick);
                assertThat(pool.writing.await(10, TimeUnit.SECONDS)).isTrue();
                Future<?> stop = executor.submit(() -> {
                    coordinator.stop();
                    pool.close();
                });
                awaitStopWaiting(coordinator);
                assertThat(stop.isDone()).isFalse();
                pool.finishWrite.countDown();
                stop.get(10, TimeUnit.SECONDS);
                tick.get(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                pool.finishWrite.countDown();
            }
        });

        assertThat(pool.writes).hasValue(1);
        assertThat(pool.writesAfterClose).hasValue(0);
        assertThat(lines).noneMatch(line -> line.startsWith("Scheduler run not recorded"));
        assertThat(registry.counter("dokene.operations.run.record.failures").count()).isZero();
        assertThat(later.summaries).isEmpty();
    }

    /**
     * Issue 545 (F02), the documented limit: shutdown stays bounded, so a run row write still running when the wait times
     * out is not interrupted. It meets the closed pool and is counted and logged once as a failed write; no later
     * observer is told.
     */
    @Test
    void aRunRowWriteOutlastingTheShutdownBudgetIsCountedAsAFailedWrite() throws Exception {
        tenants(1);
        ClosingRunStore pool = new ClosingRunStore();
        pool.blockWrites();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RecordingObserver later = new RecordingObserver();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, new FollowUpSchedulerProperties(true, true, true,
                null, 10, 5, null, Duration.ofMillis(50), null),
                new SchedulerRunRecorder(pool, new OperationsTelemetry(registry)), later);
        coordinator.start();

        List<String> lines = logDuring(SchedulerRunRecorder.class, () -> {
            try (var executor = Executors.newSingleThreadExecutor()) {
                Future<?> tick = executor.submit(coordinator::scheduledTick);
                assertThat(pool.writing.await(10, TimeUnit.SECONDS)).isTrue();
                Instant stopping = Instant.now();
                coordinator.stop();
                // Bounded: the stop gives up after its timeout rather than waiting for the write.
                assertThat(Duration.between(stopping, Instant.now())).isLessThan(Duration.ofSeconds(5));
                pool.close();
                pool.finishWrite.countDown();
                tick.get(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                pool.finishWrite.countDown();
            }
        });

        assertThat(pool.writesAfterClose).hasValue(1);
        assertThat(lines).filteredOn(line -> line.startsWith("Scheduler run not recorded")).containsExactly(
                "Scheduler run not recorded; outcome=RAN, exceptionClass="
                        + CannotGetJdbcConnectionException.class.getName());
        assertThat(registry.counter("dokene.operations.run.record.failures").count()).isEqualTo(1);
        assertThat(later.summaries).isEmpty();
    }

    /**
     * Issue 545 (F01): a scheduled tick makes one attempt at the tick lock. Refused while another tick runs, it runs no
     * tick even when the lock frees right after the attempt, and its observers hear only of an overlap.
     */
    @Test
    void aRefusedScheduledTickRunsNoTickEvenWhenTheLockFreesRightAfter() throws Exception {
        tenants(1);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockFirstScan(inside, release);
        RecordingObserver observer = new RecordingObserver();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5), observer);

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<TickSummary> direct = executor.submit(coordinator::tick);
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            coordinator.onAdmissionAttempt(() -> {
                // The attempt was refused; the other tick now ends and frees the lock before this tick goes on.
                release.countDown();
                try {
                    assertThat(direct.get(10, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.RAN);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });

            coordinator.scheduledTick();
        } finally {
            release.countDown();
        }

        assertThat(observer.summaries).containsExactly(TickSummary.idle(Outcome.OVERLAPPING));
        // Only the direct tick scanned its tenant.
        verify(generator, org.mockito.Mockito.times(1)).generate(any());
    }

    /**
     * Issue 545 (NB01): one stop generation covers the whole scheduled tick. A stop and a restart between taking it and
     * the lock leave the tick idle and its observers untold, instead of a tick that runs but is not reported.
     */
    @Test
    void aStopAndRestartBeforeTheLockLeaveTheTickIdleAndUntold() {
        tenants(1);
        RecordingObserver observer = new RecordingObserver();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5), observer);
        coordinator.start();
        coordinator.onAdmissionAttempt(() -> {
            coordinator.stop();
            coordinator.start();
        });
        try {
            coordinator.scheduledTick();
        } finally {
            coordinator.stop();
        }

        assertThat(observer.summaries).isEmpty();
        assertThat(observer.failures).isZero();
        verifyNoInteractions(generator, ledger, processor);
    }

    /** Issue 545: the stop is checked before each observer, so one that begins after a stop is not told. */
    @Test
    void anObserverStartingAfterStopIsNotTold() {
        tenants(1);
        RecordingObserver later = new RecordingObserver();
        List<FollowUpSchedulingCoordinator> self = new ArrayList<>();
        FollowUpTickObserver stopping = new FollowUpTickObserver() {
            @Override
            public void onTick(TickSummary summary) {
                // The tick lock is reentrant, so this stop does not wait; it stands for one that timed out meanwhile.
                self.getFirst().stop();
            }

            @Override
            public void onTickFailed() {
            }
        };
        FollowUpSchedulingCoordinator coordinator = observed(tenants, properties(true, true, true, 10, 5), stopping,
                later);
        self.add(coordinator);
        coordinator.start();

        coordinator.scheduledTick();

        assertThat(coordinator.isRunning()).isFalse();
        assertThat(later.summaries).isEmpty();
        assertThat(later.failures).isZero();
    }

    /** Issue 545: a tick that outlives a timed-out stop and a restart tells nobody, as the stop count moved. */
    @Test
    void aTickOutlivingARestartNotifiesNobody() throws Exception {
        tenants(1);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockFirstScan(inside, release);
        RecordingObserver observer = new RecordingObserver();
        FollowUpSchedulingCoordinator coordinator = observed(tenants, new FollowUpSchedulerProperties(true, true, true,
                null, 10, 5, null, Duration.ofMillis(50), null), observer);
        coordinator.start();

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?> tick = executor.submit(coordinator::scheduledTick);
            assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
            coordinator.stop();
            // Restarted while the old tick is still in its first tenant.
            coordinator.start();
            release.countDown();
            tick.get(10, TimeUnit.SECONDS);
        } finally {
            coordinator.stop();
        }

        assertThat(observer.summaries).isEmpty();
        assertThat(observer.failures).isZero();
    }

    /** Waits, boundedly, until stop() is queued for the tick lock; no elapsed-time guess. */
    private static void awaitStopWaiting(FollowUpSchedulingCoordinator coordinator) throws InterruptedException {
        Instant giveUp = Instant.now().plusSeconds(10);
        while (!coordinator.waitingForTickLock()) {
            assertThat(Instant.now()).as("stop() waiting for the tick lock").isBefore(giveUp);
            Thread.sleep(1);
        }
    }

    private void blockFirstScan(CountDownLatch inside, CountDownLatch release) {
        when(generator.generate(any())).thenAnswer(invocation -> {
            inside.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new FollowUpCandidateGeneration(invocation.getArgument(0), NOW,
                    FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false);
        });
    }

    /** A run store over a pool that refuses every connection once closed, as a shut down datasource does. */
    private static final class ClosingRunStore implements SchedulerRunStore {
        private volatile boolean closed;
        private volatile boolean blocking;
        private final AtomicInteger writes = new AtomicInteger();
        private final AtomicInteger writesAfterClose = new AtomicInteger();
        private final CountDownLatch writing = new CountDownLatch(1);
        private final CountDownLatch finishWrite = new CountDownLatch(1);

        void close() {
            closed = true;
        }

        /** Each write then waits, once inside, until {@link #finishWrite} opens. */
        void blockWrites() {
            blocking = true;
        }

        @Override
        public void record(RunOutcome outcome, boolean cutShort) {
            writes.incrementAndGet();
            if (blocking) {
                writing.countDown();
                try {
                    assertThat(finishWrite.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            if (closed) {
                writesAfterClose.incrementAndGet();
                throw new CannotGetJdbcConnectionException("the pool is closed");
            }
        }

        @Override
        public SchedulerRun read() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Duration> sinceLastRan() {
            throw new UnsupportedOperationException();
        }
    }

    private static List<String> coordinatorLogDuring(Runnable action) {
        return logDuring(FollowUpSchedulingCoordinator.class, action);
    }

    private static List<String> logDuring(Class<?> source, Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(source);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            action.run();
        } finally {
            logger.detachAppender(events);
        }
        return events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void thePhaseFourHandlerOnlyRecordsTheCycle() {
        FollowUpWorkHandler.Lease lease = mock(FollowUpWorkHandler.Lease.class);

        assertThat(new RecordOnlyFollowUpWorkHandler().handle(lease))
                .isEqualTo(new FollowUpWorkAttemptResult.Completed());
        // No external effect is begun, so nothing can be sent.
        verifyNoInteractions(lease);
    }

    private List<TenantId> tenants(int count) {
        IntStream.range(0, count).forEach(index -> active.add(TenantId.random()));
        return active.stream().sorted(Comparator.comparing(TenantId::value, FollowUpSchedulingCoordinatorTest::unsigned))
                .toList();
    }

    private FollowUpSchedulingCoordinator coordinator(FollowUpSchedulerProperties properties,
            FollowUpWorkAdmission budget) {
        return new FollowUpSchedulingCoordinator(tenants, generator, ledger, processor, handler, admissions(budget),
                contexts, properties, WORK, clock);
    }

    private FollowUpSchedulingCoordinator observed(FollowUpSchedulingTenants source,
            FollowUpSchedulerProperties properties, FollowUpTickObserver... observers) {
        return new FollowUpSchedulingCoordinator(source, generator, ledger, processor, handler, admissions(null),
                contexts, properties, WORK, clock, List.of(observers));
    }

    private static final class RecordingObserver implements FollowUpTickObserver {
        private final List<TickSummary> summaries = new ArrayList<>();
        private int failures;

        @Override
        public void onTick(TickSummary summary) {
            summaries.add(summary);
        }

        @Override
        public void onTickFailed() {
            failures++;
        }
    }

    private static FollowUpSchedulerProperties properties(Boolean enabled, Boolean generation, Boolean processing,
            int tenantsPerTick, int workBatchSize) {
        return new FollowUpSchedulerProperties(enabled, generation, processing, null, tenantsPerTick, workBatchSize,
                null, null, null);
    }

    private static ObjectProvider<FollowUpWorkAdmission> admissions(FollowUpWorkAdmission budget) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (budget != null) {
            beans.addBean("admission", budget);
        }
        return beans.getBeanProvider(FollowUpWorkAdmission.class);
    }

    /** PostgreSQL orders UUIDs by unsigned bytes. */
    private static int unsigned(UUID left, UUID right) {
        int high = Long.compareUnsigned(left.getMostSignificantBits(), right.getMostSignificantBits());
        return high != 0 ? high : Long.compareUnsigned(left.getLeastSignificantBits(), right.getLeastSignificantBits());
    }
}
