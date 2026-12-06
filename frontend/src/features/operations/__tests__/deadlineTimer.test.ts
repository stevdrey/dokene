// ABOUTME: Tests the bounded deadline timer behind the 429 cooldown (issue 464, NB01): it fires at the deadline and
// ABOUTME: never early, even when the wait exceeds what one setTimeout can hold, and it can be cancelled.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MAX_TIMER_DELAY_MS, runAtDeadline } from '../utils/deadlineTimer';

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-06T00:00:00Z') });
});

afterEach(() => {
  vi.useRealTimers();
});

describe('runAtDeadline', () => {
  it('fires at the deadline and not a millisecond before', () => {
    const done = vi.fn();
    runAtDeadline(Date.now() + 5_000, done);

    vi.advanceTimersByTime(4_999);
    expect(done).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(done).toHaveBeenCalledTimes(1);
  });

  it('waits the full time when the wait exceeds the largest timer delay', () => {
    const done = vi.fn();
    // The largest Retry-After the shared client accepts (nine digits), far past the 2^31-1 ms timer limit.
    const waitMs = 999_999_999 * 1000;
    runAtDeadline(Date.now() + waitMs, done);

    vi.advanceTimersByTime(1);
    expect(done).not.toHaveBeenCalled();
    vi.advanceTimersByTime(MAX_TIMER_DELAY_MS);
    expect(done).not.toHaveBeenCalled();
    vi.advanceTimersByTime(waitMs - MAX_TIMER_DELAY_MS - 2);
    expect(done).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(done).toHaveBeenCalledTimes(1);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('never schedules a single delay above the timer limit', () => {
    const spy = vi.spyOn(globalThis, 'setTimeout');
    runAtDeadline(Date.now() + 3 * MAX_TIMER_DELAY_MS, () => {});

    expect(spy.mock.calls.every(([, delay]) => (delay ?? 0) <= MAX_TIMER_DELAY_MS)).toBe(true);
  });

  it('fires nothing once cancelled, also between chunks', () => {
    const done = vi.fn();
    const cancel = runAtDeadline(Date.now() + 2 * MAX_TIMER_DELAY_MS, done);

    vi.advanceTimersByTime(MAX_TIMER_DELAY_MS);
    cancel();
    vi.advanceTimersByTime(2 * MAX_TIMER_DELAY_MS);
    expect(done).not.toHaveBeenCalled();
    expect(vi.getTimerCount()).toBe(0);
  });
});
