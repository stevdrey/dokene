// ABOUTME: Pins the test-phone allocator's guarantees: distinct ASCII numbers, a fail-fast bound, thread safety and
// ABOUTME: locale independence. Uses private allocators so it never consumes or resets the shared integration one.
package io.github.stevdrey.dokene.tenant.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class TestPhoneAllocatorTest {

    @Test
    void firstAndLastNumbersAreValidDistinctLocalMobiles() {
        assertThat(new TestPhoneAllocator().next()).isEqualTo("88880000");
        assertThat(new TestPhoneAllocator(TestPhoneAllocator.CAPACITY - 1).next()).isEqualTo("88889999");
    }

    @Test
    void exhaustionFailsFastInsteadOfReusingANumber() {
        TestPhoneAllocator allocator = new TestPhoneAllocator(TestPhoneAllocator.CAPACITY - 1);
        allocator.next();

        assertThatThrownBy(allocator::next).isInstanceOf(IllegalStateException.class).hasMessageContaining("exhausted");
        assertThatThrownBy(allocator::next).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrentAllocationsNeverRepeat() throws Exception {
        TestPhoneAllocator allocator = new TestPhoneAllocator();
        Set<String> seen = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int task = 0; task < 8; task++) {
                futures.add(pool.submit(() -> {
                    for (int index = 0; index < 500; index++) {
                        assertThat(seen.add(allocator.next())).isTrue();
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(seen).hasSize(4_000);
    }

    @Test
    void digitsStayAsciiUnderANonLatinDefaultLocale() {
        Locale original = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));
            // Precondition: under this locale a default-locale format really does localize digits.
            assertThat(String.format("%d", 4)).isNotEqualTo("4");
            assertThat(new TestPhoneAllocator(42).next()).isEqualTo("88880042");
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, original);
        }
    }
}
