// ABOUTME: Test helper that runs one scheduled tick of a coordinator on the calling thread, the way the scheduler's
// ABOUTME: own thread does, so tests in other packages can prove what tick observers do (spec 0025 AC-8, AC-9).
package io.github.stevdrey.dokene.followup.application;

public final class ScheduledTickDriver {

    private ScheduledTickDriver() {
    }

    public static void run(FollowUpSchedulingCoordinator coordinator) {
        coordinator.scheduledTick();
    }
}
