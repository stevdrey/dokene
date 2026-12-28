package fixtures;

import java.util.List;

/** UnchangedOriginal with every identifier renamed: only CPD with normalized identifiers matches it. */
class RenamedNearMiss {

    int rate(List<Integer> weights, int ceiling) {
        int sum = 0;
        int skipped = 0;
        for (int weight : weights) {
            if (weight < 0) {
                throw new IllegalArgumentException("Amounts must not be negative");
            }
            if (sum + weight > ceiling) {
                skipped++;
                continue;
            }
            sum += weight;
        }
        if (skipped > weights.size() / 2) {
            return Math.max(0, sum - skipped * 10);
        }
        if (weights.isEmpty()) {
            return Math.min(sum, -1);
        }
        return skipped == 0 ? sum + 5 : sum;
    }
}
