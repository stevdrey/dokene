// ABOUTME: Proves the platform gauges' memo with a fake time source (spec 0025 AC-19): one read per refresh period for
// ABOUTME: all gauges of a source, last value then no value after failed reads, and every failed read counted.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader.PlatformBacklog;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class OperationsPlatformGaugesTest {
    private static final Duration REFRESH = Duration.ofSeconds(60);
    private static final int COUNT_CAP = 100;
    private static final List<String> STATES = List.of("PENDING", "DUE", "CLAIMED", "EXPIRED_CLAIM", "RETRY_DUE",
            "EXHAUSTED");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final OperationsTelemetry telemetry = new OperationsTelemetry(registry);
    private final AtomicLong nanos = new AtomicLong(1_000);
    private final AtomicInteger backlogReads = new AtomicInteger();
    private final AtomicInteger runReads = new AtomicInteger();
    private volatile Supplier<PlatformBacklog> backlog = () -> new PlatformBacklog(12, 4, 3, 1, 2, 5,
            Optional.of(Duration.ofSeconds(340)));
    private volatile Supplier<Optional<Duration>> sinceLastRan = () -> Optional.of(Duration.ofSeconds(42));
    /** Held here because a registry keeps only a weak reference to what its gauges read. */
    private OperationsPlatformGauges gauges;

    @Test
    void nothingIsReadUntilSomethingReadsTheRegistry() {
        bind();

        assertThat(backlogReads).hasValue(0);
        assertThat(runReads).hasValue(0);
    }

    @Test
    void eachGaugeReportsItsOwnValueFromOneReadPerSource() {
        bind();

        assertThat(items()).containsExactly(12.0, 4.0, 3.0, 1.0, 2.0, 5.0);
        assertThat(oldestDueAge()).isEqualTo(340.0);
        assertThat(lastRanAge()).isEqualTo(42.0);
        assertThat(backlogReads).hasValue(1);
        assertThat(runReads).hasValue(1);
    }

    /** Issue 546. */
    @Test
    void aStateIsCappedFromTheCapUpAndNotBelowItForEachStateOnItsOwn() {
        bind();
        assertThat(capped()).containsOnly(0.0);

        for (int index = 0; index < STATES.size(); index++) {
            long[] totals = new long[STATES.size()];
            Arrays.fill(totals, COUNT_CAP - 1);
            totals[index] = COUNT_CAP;
            backlog = () -> new PlatformBacklog(totals[0], totals[1], totals[2], totals[3], totals[4], totals[5],
                    Optional.empty());
            nanos.addAndGet(REFRESH.toNanos());

            List<Double> expected = new ArrayList<>(Collections.nCopies(STATES.size(), 0.0));
            expected.set(index, 1.0);
            assertThat(capped()).as(STATES.get(index)).isEqualTo(expected);
        }
        // The signal and the totals come from the same remembered read.
        items();
        assertThat(backlogReads).hasValue(1 + STATES.size());
    }

    /** ADR 0042 accepts this: each gauge asks the memo on its own, so one scrape is not one snapshot. */
    @Test
    void aRefreshBetweenTwoGaugesCanPairATotalAtTheCapWithAFlagOfZero() {
        backlog = () -> new PlatformBacklog(COUNT_CAP, 0, 0, 0, 0, 0, Optional.empty());
        bind();
        assertThat(capped().getFirst()).isEqualTo(1.0);
        backlog = () -> new PlatformBacklog(40, 0, 0, 0, 0, 0, Optional.empty());

        nanos.addAndGet(REFRESH.toNanos() - 1);
        assertThat(items().getFirst()).isEqualTo(COUNT_CAP);
        nanos.addAndGet(1);
        assertThat(capped().getFirst()).isZero();

        // The next scrape agrees again.
        assertThat(items().getFirst()).isEqualTo(40.0);
    }

    @Test
    void theCappedFlagOutlivesOneFailedReadThenHasNoValueUntilAReadWorks() {
        backlog = () -> new PlatformBacklog(COUNT_CAP, 1, 0, 0, 0, 0, Optional.empty());
        bind();
        assertThat(capped()).containsExactly(1.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        backlog = () -> {
            throw new IllegalStateException("database unavailable");
        };

        nanos.addAndGet(REFRESH.toNanos());
        assertThat(capped()).containsExactly(1.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertThat(failures("BACKLOG")).isEqualTo(1);

        nanos.addAndGet(REFRESH.toNanos());
        assertThat(capped()).allSatisfy(value -> assertThat(value).isNaN());
        assertThat(failures("BACKLOG")).isEqualTo(2);

        backlog = () -> new PlatformBacklog(1, COUNT_CAP, 0, 0, 0, 0, Optional.empty());
        nanos.addAndGet(REFRESH.toNanos());
        assertThat(capped()).containsExactly(0.0, 1.0, 0.0, 0.0, 0.0, 0.0);
        // Six flags and six totals per period, one read.
        items();
        assertThat(backlogReads).hasValue(4);
        assertThat(failures("BACKLOG")).isEqualTo(2);
    }

    @Test
    void twoScrapesInOnePeriodRunOneQueryAndTheNextPeriodReadsAgain() {
        bind();
        items();
        lastRanAge();
        backlog = () -> new PlatformBacklog(1, 1, 0, 0, 0, 0, Optional.of(Duration.ofSeconds(7)));
        sinceLastRan = () -> Optional.of(Duration.ofSeconds(9));

        nanos.addAndGet(REFRESH.toNanos() - 1);
        assertThat(items()).containsExactly(12.0, 4.0, 3.0, 1.0, 2.0, 5.0);
        assertThat(lastRanAge()).isEqualTo(42.0);
        assertThat(backlogReads).hasValue(1);
        assertThat(runReads).hasValue(1);

        nanos.addAndGet(1);
        assertThat(items()).containsExactly(1.0, 1.0, 0.0, 0.0, 0.0, 0.0);
        assertThat(oldestDueAge()).isEqualTo(7.0);
        assertThat(lastRanAge()).isEqualTo(9.0);
        assertThat(backlogReads).hasValue(2);
        assertThat(runReads).hasValue(2);
    }

    @Test
    void nothingDueAndNeverRanAreNoValue() {
        backlog = () -> new PlatformBacklog(2, 0, 0, 0, 0, 0, Optional.empty());
        sinceLastRan = Optional::empty;
        bind();

        assertThat(items()).containsExactly(2.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertThat(oldestDueAge()).isNaN();
        assertThat(lastRanAge()).isNaN();
    }

    @Test
    void aFailedBacklogReadKeepsTheLastValueForOnePeriodThenNoValueUntilAReadWorks() {
        bind();
        items();
        backlog = () -> {
            throw new IllegalStateException("database unavailable");
        };

        nanos.addAndGet(REFRESH.toNanos());
        assertThat(items()).containsExactly(12.0, 4.0, 3.0, 1.0, 2.0, 5.0);
        assertThat(oldestDueAge()).isEqualTo(340.0);
        assertThat(failures("BACKLOG")).isEqualTo(1);

        nanos.addAndGet(REFRESH.toNanos());
        assertThat(items()).allSatisfy(value -> assertThat(value).isNaN());
        // Unknown is never reported as "not capped".
        assertThat(capped()).allSatisfy(value -> assertThat(value).isNaN());
        assertThat(oldestDueAge()).isNaN();
        assertThat(failures("BACKLOG")).isEqualTo(2);
        // The other source keeps answering.
        assertThat(lastRanAge()).isEqualTo(42.0);
        assertThat(failures("RUN")).isZero();

        backlog = () -> new PlatformBacklog(8, 0, 0, 0, 0, 0, Optional.empty());
        nanos.addAndGet(REFRESH.toNanos());
        assertThat(items()).containsExactly(8.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertThat(failures("BACKLOG")).isEqualTo(2);
    }

    @Test
    void aFailedRunReadKeepsTheLastValueForOnePeriodThenNoValue() {
        bind();
        lastRanAge();
        sinceLastRan = () -> {
            throw new IllegalStateException("database unavailable");
        };

        nanos.addAndGet(REFRESH.toNanos());
        assertThat(lastRanAge()).isEqualTo(42.0);
        nanos.addAndGet(REFRESH.toNanos());
        assertThat(lastRanAge()).isNaN();
        assertThat(failures("RUN")).isEqualTo(2);
    }

    @Test
    void aFirstReadThatFailsIsNoValue() {
        backlog = () -> {
            throw new IllegalStateException("database unavailable");
        };
        bind();

        assertThat(items()).allSatisfy(value -> assertThat(value).isNaN());
        assertThat(capped()).allSatisfy(value -> assertThat(value).isNaN());
        assertThat(backlogReads).hasValue(1);
        assertThat(failures("BACKLOG")).isEqualTo(1);
    }

    private void bind() {
        gauges = new OperationsPlatformGauges(COUNT_CAP, cap -> {
            assertThat(cap).isEqualTo(COUNT_CAP);
            backlogReads.incrementAndGet();
            return backlog.get();
        }, () -> {
            runReads.incrementAndGet();
            return sinceLastRan.get();
        }, REFRESH, telemetry, nanos::get);
        gauges.bindTo(registry);
    }

    /** The backlog gauges in the order of {@link #STATES}. */
    private List<Double> items() {
        return byState(OperationsPlatformGauges.BACKLOG_ITEMS);
    }

    private List<Double> capped() {
        return byState(OperationsPlatformGauges.BACKLOG_CAPPED);
    }

    private List<Double> byState(String meter) {
        return STATES.stream().map(state -> registry.get(meter).tags("state", state).gauge().value()).toList();
    }

    private double oldestDueAge() {
        return registry.get(OperationsPlatformGauges.OLDEST_DUE_AGE).gauge().value();
    }

    private double lastRanAge() {
        return registry.get(OperationsPlatformGauges.LAST_RAN_AGE).gauge().value();
    }

    private double failures(String source) {
        var counter = registry.find(OperationsTelemetry.METRICS_READ_FAILURES).tags("source", source).counter();
        return counter == null ? 0 : counter.count();
    }
}
