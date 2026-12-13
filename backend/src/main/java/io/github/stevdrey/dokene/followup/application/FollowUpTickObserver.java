// ABOUTME: Port told about every scheduled follow-up tick after it ends (issue 502, ADR 0042), so another module can
// ABOUTME: record or count it. An observer can never change a tick's result or stop later ticks.
package io.github.stevdrey.dokene.followup.application;

/**
 * Called on the scheduler's own thread, outside any tenant scope, while the scheduler holds its tick lock. Direct calls
 * to {@code tick()} notify nobody. Once a stop has begun since a scheduled tick started, no further observer is told
 * about it, so a tick that ends during shutdown, or one that outlived a stop and a restart, may reach some observers
 * or none (issue 545).
 */
public interface FollowUpTickObserver {

    /** The scheduled tick returned this summary, whatever its outcome, unless a stop began meanwhile. */
    void onTick(FollowUpSchedulingCoordinator.TickSummary summary);

    /** The scheduled tick threw and the scheduler keeps running, unless a stop began meanwhile. */
    void onTickFailed();
}
