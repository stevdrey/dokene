// ABOUTME: Port told about every scheduled follow-up tick after it ends (issue 502, ADR 0042), so another module can
// ABOUTME: record or count it. An observer can never change a tick's result or stop later ticks.
package io.github.stevdrey.dokene.followup.application;

/** Called on the scheduler's own thread, outside any tenant scope. Direct calls to {@code tick()} notify nobody. */
public interface FollowUpTickObserver {

    /** The scheduled tick returned this summary, whatever its outcome. */
    void onTick(FollowUpSchedulingCoordinator.TickSummary summary);

    /** The scheduled tick threw and the scheduler keeps running. */
    void onTickFailed();
}
