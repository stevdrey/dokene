// ABOUTME: Negative proof for the narrowed operations read rule (issue 545): a class in the operations module that
// ABOUTME: reaches a followup.application class outside the allowed read ports, here the scheduler, must be reported.
package io.github.stevdrey.dokene.operations.archfixture;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator;

public final class OperationsReachesSchedulerFixture {
    private FollowUpSchedulingCoordinator scheduler;

    public FollowUpSchedulingCoordinator scheduler() {
        return scheduler;
    }
}
