import { describe, expect, it, vi } from 'vitest';
import {
  clampProgressFraction,
  computePlaybackFraction,
  ProgressReporter,
} from './progressReporter';

describe('ProgressReporter', () => {
  it('clamps fractions and rejects invalid playback durations or negative times', () => {
    expect(clampProgressFraction(-0.2)).toBe(0);
    expect(clampProgressFraction(0.45)).toBe(0.45);
    expect(clampProgressFraction(1.5)).toBe(1);
    expect(clampProgressFraction(Number.NaN)).toBe(0);

    expect(computePlaybackFraction(50, 200)).toBe(0.25);
    expect(computePlaybackFraction(250, 200)).toBe(1);
    expect(computePlaybackFraction(0, 200)).toBe(0);
    expect(computePlaybackFraction(-1, 200)).toBeNull();
    expect(computePlaybackFraction(10, 0)).toBeNull();
    expect(computePlaybackFraction(10, Number.NaN)).toBeNull();
  });

  it('throttles periodic reports by both interval and delta', () => {
    let clock = 10_000;
    const send = vi.fn();
    const reporter = new ProgressReporter({
      source: 'audio',
      minIntervalMs: 5_000,
      minPeriodicDelta: 0.005,
      minFlushDelta: 0.0005,
      send,
      now: () => clock,
    });

    reporter.reset(0.2);

    // Below delta threshold -> skipped even though never posted yet
    expect(reporter.reportPeriodic('ep-1', 0.203, false)).toBe(false);
    expect(send).not.toHaveBeenCalled();

    // Meets both interval (10_000 - 0 >= 5_000) and delta (>= 0.005)
    expect(reporter.reportPeriodic('ep-1', 0.21, false)).toBe(true);
    expect(send).toHaveBeenCalledTimes(1);
    expect(send).toHaveBeenLastCalledWith('ep-1', 0.21, 'audio', false);

    // Large delta but too soon (only 3s elapsed) -> skipped
    clock += 3_000;
    expect(reporter.reportPeriodic('ep-1', 0.35, false)).toBe(false);
    expect(send).toHaveBeenCalledTimes(1);

    // 5s elapsed and delta sufficient -> sent
    clock += 2_000;
    expect(reporter.reportPeriodic('ep-1', 0.35, false)).toBe(true);
    expect(send).toHaveBeenCalledTimes(2);
    expect(send).toHaveBeenLastCalledWith('ep-1', 0.35, 'audio', false);
  });

  it('flushes initial progress before first post and deduplicates repeat flushes within minFlushDelta', () => {
    let clock = 10_000;
    const send = vi.fn();
    const reporter = new ProgressReporter({
      source: 'video',
      minIntervalMs: 5_000,
      minPeriodicDelta: 0.005,
      minFlushDelta: 0.005,
      send,
      now: () => clock,
    });

    // Even when initial progress equals flush progress, first flush sends before any prior post
    reporter.reset(0.1);
    expect(reporter.flush('vid-1', 0.1, false)).toBe(true);
    expect(send).toHaveBeenCalledTimes(1);
    expect(send).toHaveBeenLastCalledWith('vid-1', 0.1, 'video', false);

    // Repeat non-keepalive flush within minFlushDelta is deduplicated
    clock += 500;
    expect(reporter.flush('vid-1', 0.102, false)).toBe(false);
    expect(send).toHaveBeenCalledTimes(1);

    // Upgrading from non-keepalive to keepalive during unload is NOT suppressed by minFlushDelta
    expect(reporter.flush('vid-1', 0.102, true)).toBe(true);
    expect(send).toHaveBeenCalledTimes(2);
    expect(send).toHaveBeenLastCalledWith('vid-1', 0.102, 'video', true);

    // Subsequent duplicate keepalive flush within minFlushDelta IS deduplicated
    clock += 100;
    expect(reporter.flush('vid-1', 0.103, true)).toBe(false);
    expect(send).toHaveBeenCalledTimes(2);

    // Flush with >= minFlushDelta goes through immediately regardless of minIntervalMs
    expect(reporter.flush('vid-1', 0.11, true)).toBe(true);
    expect(send).toHaveBeenCalledTimes(3);
    expect(send).toHaveBeenLastCalledWith('vid-1', 0.11, 'video', true);
  });

  it('allows keepalive flush immediately after a non-keepalive periodic report', () => {
    let clock = 10_000;
    const send = vi.fn();
    const reporter = new ProgressReporter({
      source: 'audio',
      minIntervalMs: 5_000,
      minPeriodicDelta: 0.005,
      minFlushDelta: 0.005,
      send,
      now: () => clock,
    });

    expect(reporter.reportPeriodic('ep-9', 0.4, false)).toBe(true);
    expect(send).toHaveBeenCalledTimes(1);

    // Page unload immediately after periodic tick must still send keepalive beacon
    clock += 200;
    expect(reporter.flush('ep-9', 0.401, true)).toBe(true);
    expect(send).toHaveBeenCalledTimes(2);
    expect(send).toHaveBeenLastCalledWith('ep-9', 0.401, 'audio', true);

    // Duplicate unload hook (e.g. pagehide + visibilitychange) stays deduplicated
    expect(reporter.flush('ep-9', 0.401, true)).toBe(false);
    expect(send).toHaveBeenCalledTimes(2);
  });

  it('supports time-only periodic throttling when minPeriodicDelta is 0 and unconditional force()', () => {
    let clock = 20_000;
    const send = vi.fn();
    const reporter = new ProgressReporter({
      source: 'video',
      minIntervalMs: 5_000,
      minPeriodicDelta: 0,
      minFlushDelta: 0,
      send,
      now: () => clock,
    });

    expect(reporter.reportPeriodic('vid-2', 0.0, false)).toBe(true);
    expect(send).toHaveBeenCalledTimes(1);

    clock += 4_999;
    expect(reporter.reportPeriodic('vid-2', 0.5, false)).toBe(false);

    clock += 1;
    expect(reporter.reportPeriodic('vid-2', 0.0, false)).toBe(true);
    expect(send).toHaveBeenCalledTimes(2);

    // force() always sends immediately (e.g. completion at 1.0) and resets the throttle window
    reporter.force('vid-2', 1.2, true);
    expect(send).toHaveBeenCalledTimes(3);
    expect(send).toHaveBeenLastCalledWith('vid-2', 1, 'video', true);
    expect(reporter.lastPostedProgress).toBe(1);
    clock += 4_999;
    expect(reporter.reportPeriodic('vid-2', 1, false)).toBe(false);
    clock += 1;
    expect(reporter.reportPeriodic('vid-2', 1, false)).toBe(true);
  });
});
