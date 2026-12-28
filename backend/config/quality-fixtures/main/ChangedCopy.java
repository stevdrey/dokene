package fixtures;

import java.util.List;

/** A verbatim copy of UnchangedOriginal; the tests treat it as added by the change. */
class ChangedCopy {

    int score(List<Integer> amounts, int limit) {
        int total = 0;
        int refused = 0;
        for (int amount : amounts) {
            if (amount < 0) {
                throw new IllegalArgumentException("Amounts must not be negative");
            }
            if (total + amount > limit) {
                refused++;
                continue;
            }
            total += amount;
        }
        if (refused > amounts.size() / 2) {
            return Math.max(0, total - refused * 10);
        }
        if (amounts.isEmpty()) {
            return Math.min(total, -1);
        }
        return refused == 0 ? total + 5 : total;
    }
}
