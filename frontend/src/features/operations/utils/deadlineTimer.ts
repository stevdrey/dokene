// ABOUTME: Runs a callback once a wall-clock deadline has passed, however far away it is (issue 464, NB01).
// ABOUTME: setTimeout fires at once above 2^31-1 ms, so a long wait is scheduled in bounded chunks until the deadline.

/** The largest delay setTimeout honours; anything above it fires almost immediately in browsers. */
export const MAX_TIMER_DELAY_MS = 2_147_483_647;

/**
 * Calls `onDeadline` once `Date.now()` reaches `deadlineMs`, never earlier. Returns a function that cancels it.
 */
export function runAtDeadline(deadlineMs: number, onDeadline: () => void): () => void {
  let handle: ReturnType<typeof setTimeout> | null = null;
  const schedule = () => {
    const remaining = deadlineMs - Date.now();
    if (remaining <= 0) {
      handle = null;
      onDeadline();
      return;
    }
    handle = setTimeout(schedule, Math.min(remaining, MAX_TIMER_DELAY_MS));
  };
  schedule();
  return () => {
    if (handle !== null) clearTimeout(handle);
    handle = null;
  };
}
