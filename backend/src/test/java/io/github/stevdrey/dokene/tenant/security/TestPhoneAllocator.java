// ABOUTME: Hands out distinct, valid CR mobile numbers for integration-test customers. Phones are unique per tenant,
// ABOUTME: so a bounded counter replaces random suffixes that could collide, and fails fast instead of wrapping.
package io.github.stevdrey.dokene.tenant.security;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/** A thread-safe allocator of local CR mobile numbers {@code 8888NNNN}, each returned at most once. */
final class TestPhoneAllocator {
    static final int CAPACITY = 10_000;
    private static final String PREFIX = "8888";

    private final AtomicInteger next;

    TestPhoneAllocator() {
        this(0);
    }

    /** Starts at {@code first}, so a test can exercise the end of the range without draining a shared allocator. */
    TestPhoneAllocator(int first) {
        if (first < 0 || first > CAPACITY) {
            throw new IllegalArgumentException("First suffix must be within 0.." + CAPACITY + ": " + first);
        }
        this.next = new AtomicInteger(first);
    }

    String next() {
        int suffix = next.getAndIncrement();
        if (suffix < 0 || suffix >= CAPACITY) {
            next.set(CAPACITY);
            throw new IllegalStateException("Test phone numbers exhausted after " + CAPACITY
                    + " allocations; widen the range rather than reusing numbers");
        }
        return PREFIX + String.format(Locale.ROOT, "%04d", suffix);
    }
}
