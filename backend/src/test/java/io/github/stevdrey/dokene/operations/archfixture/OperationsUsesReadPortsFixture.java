// ABOUTME: Positive proof for the narrowed operations read rule (issue 545): a class in the operations module that
// ABOUTME: uses only the allowed followup read ports, the tick summary and the scheduler settings passes the rule.
package io.github.stevdrey.dokene.operations.archfixture;

import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator.TickSummary;
import io.github.stevdrey.dokene.followup.application.FollowUpTickObserver;

public final class OperationsUsesReadPortsFixture implements FollowUpTickObserver {
    private FollowUpBacklogReader backlog;
    private FollowUpPlatformBacklogReader platformBacklog;
    private FollowUpSchedulerProperties scheduler;
    private TickSummary.Outcome lastOutcome;

    @Override
    public void onTick(TickSummary summary) {
        lastOutcome = summary.outcome();
    }

    @Override
    public void onTickFailed() {
    }
}
