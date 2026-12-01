// ABOUTME: Negative proof for the operations read rule (spec 0025 AC-16): a class in the operations module that
// ABOUTME: reaches the work ledger repository, which can claim work, must be reported.
package io.github.stevdrey.dokene.operations.archfixture;

import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedgerRepository;

public final class OperationsReachesLedgerFixture {
    private FollowUpWorkLedgerRepository ledger;

    public FollowUpWorkLedgerRepository ledger() {
        return ledger;
    }
}
