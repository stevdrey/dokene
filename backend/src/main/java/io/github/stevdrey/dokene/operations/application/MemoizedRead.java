// ABOUTME: Remembers one read for a refresh period, for gauges that share a source (issue 503, ADR 0042). After a
// ABOUTME: failed read the last value stands for one more period, then there is no value until a read works.
package io.github.stevdrey.dokene.operations.application;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** The source is read only when a value is asked for, so nothing runs while nobody reads the registry. */
final class MemoizedRead<T> {
    private final Supplier<T> source;
    private final long refreshNanos;
    private final LongSupplier nanoTime;
    private final Runnable onFailure;
    private T remembered;
    private boolean lastReadFailed;
    private boolean everRead;
    private long readAtNanos;

    MemoizedRead(Supplier<T> source, Duration refresh, LongSupplier nanoTime, Runnable onFailure) {
        this.source = Objects.requireNonNull(source, "Source is required");
        this.refreshNanos = Objects.requireNonNull(refresh, "Refresh period is required").toNanos();
        this.nanoTime = Objects.requireNonNull(nanoTime, "Time source is required");
        this.onFailure = Objects.requireNonNull(onFailure, "Failure callback is required");
    }

    /** Empty when there is nothing to report: a stale value would look like a live answer. */
    synchronized Optional<T> current() {
        long now = nanoTime.getAsLong();
        if (!everRead || now - readAtNanos >= refreshNanos) {
            try {
                remembered = Objects.requireNonNull(source.get());
                lastReadFailed = false;
            } catch (RuntimeException unreadable) {
                if (lastReadFailed) {
                    remembered = null;
                }
                lastReadFailed = true;
                onFailure.run();
            }
            everRead = true;
            readAtNanos = now;
        }
        return Optional.ofNullable(remembered);
    }
}
