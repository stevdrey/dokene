// ABOUTME: Proves the memo behind the platform gauges on its own (spec 0025 AC-19): the exact refresh boundary, a null
// ABOUTME: answer counted as a failed read, and that a read that works in between resets the one period of grace.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class MemoizedReadTest {
    private static final Duration REFRESH = Duration.ofSeconds(10);

    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 5);
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger failures = new AtomicInteger();
    private volatile Supplier<String> source = () -> "first";
    private final MemoizedRead<String> memo = new MemoizedRead<>(() -> {
        reads.incrementAndGet();
        return source.get();
    }, REFRESH, nanos::get, failures::incrementAndGet);

    @Test
    void theSourceIsNotReadUntilAValueIsAskedFor() {
        assertThat(reads).hasValue(0);

        assertThat(memo.current()).contains("first");
        assertThat(reads).hasValue(1);
    }

    @Test
    void aValueIsReadAgainExactlyWhenTheRefreshPeriodHasPassedEvenAcrossAClockWrap() {
        // System.nanoTime may be any value and may wrap; only differences count.
        memo.current();
        source = () -> "second";

        nanos.addAndGet(REFRESH.toNanos() - 1);
        assertThat(memo.current()).contains("first");
        nanos.addAndGet(1);
        assertThat(memo.current()).contains("second");
        assertThat(reads).hasValue(2);
    }

    @Test
    void aSourceThatAnswersNullIsAFailedReadAndNotAValue() {
        source = () -> null;

        assertThat(memo.current()).isEmpty();
        assertThat(failures).hasValue(1);
    }

    @Test
    void aFailedReadIsNotRetriedInsideTheSamePeriod() {
        source = () -> {
            throw new IllegalStateException("database unavailable");
        };

        memo.current();
        nanos.addAndGet(REFRESH.toNanos() - 1);
        memo.current();

        assertThat(reads).hasValue(1);
        assertThat(failures).hasValue(1);
    }

    @Test
    void aReadThatWorksBetweenTwoFailuresGivesTheNextFailureItsOwnPeriodOfGrace() {
        memo.current();
        failNextRead();
        assertThat(memo.current()).contains("first");

        source = () -> "recovered";
        nanos.addAndGet(REFRESH.toNanos());
        assertThat(memo.current()).contains("recovered");

        failNextRead();
        assertThat(memo.current()).contains("recovered");
        nanos.addAndGet(REFRESH.toNanos());
        assertThat(memo.current()).isEmpty();
        assertThat(failures).hasValue(3);
    }

    @Test
    void anErrorThatIsNotARuntimeExceptionIsNotSwallowed() {
        source = () -> {
            throw new OutOfMemoryError("fixture");
        };

        assertThatThrownBy(memo::current).isInstanceOf(OutOfMemoryError.class);
        assertThat(failures).hasValue(0);
    }

    private void failNextRead() {
        source = () -> {
            throw new IllegalStateException("database unavailable");
        };
        nanos.addAndGet(REFRESH.toNanos());
    }
}
