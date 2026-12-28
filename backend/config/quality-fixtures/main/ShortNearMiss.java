package fixtures;

import java.util.List;

/** Shares only the first lines of UnchangedOriginal, fewer tokens than the CPD minimum. */
class ShortNearMiss {

    int score(List<Integer> amounts, int limit) {
        int total = 0;
        int refused = 0;
        for (int amount : amounts) {
            if (amount < 0) {
                throw new IllegalArgumentException("Amounts must not be negative");
            }
            total = Math.addExact(total, amount);
        }
        return Math.min(total, limit);
    }
}
