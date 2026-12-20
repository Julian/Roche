import { sendProgressBeacon } from '../api/client';
import type { ProgressSource } from '../api/types';

export type ProgressSender = (
  itemId: string,
  progress: number,
  source: ProgressSource | null,
  keepalive: boolean,
) => void | Promise<void>;

export interface ProgressReporterOptions {
  source: ProgressSource | null;
  /** Minimum milliseconds between periodic reports (default: 5,000ms). */
  minIntervalMs?: number;
  /** Minimum fraction delta for periodic reports (0 disables delta filtering; default: 0.005). */
  minPeriodicDelta?: number;
  /** Minimum fraction delta for repeat flushes after a post (0 disables filtering; default: 0.005). */
  minFlushDelta?: number;
  send?: ProgressSender;
  now?: () => number;
}

export function clampProgressFraction(raw: number): number {
  if (!Number.isFinite(raw)) return 0;
  return Math.max(0, Math.min(1, raw));
}

export function computePlaybackFraction(currentTime: number, duration: number): number | null {
  if (
    !Number.isFinite(duration) ||
    duration <= 0 ||
    !Number.isFinite(currentTime) ||
    currentTime < 0
  ) {
    return null;
  }
  return clampProgressFraction(currentTime / duration);
}

/**
 * Throttles periodic playback progress beacons and deduplicates repeat flush calls
 * while preserving keepalive semantics for lifecycle boundaries (pause, switch, unload).
 */
export class ProgressReporter {
  readonly #source: ProgressSource | null;
  readonly #minIntervalMs: number;
  readonly #minPeriodicDelta: number;
  readonly #minFlushDelta: number;
  readonly #send: ProgressSender;
  readonly #now: () => number;
  #lastPostedProgress = 0;
  #lastPostTs = 0;
  #lastPostKeepalive = false;

  constructor(options: ProgressReporterOptions) {
    this.#source = options.source;
    this.#minIntervalMs = options.minIntervalMs ?? 5_000;
    this.#minPeriodicDelta = options.minPeriodicDelta ?? 0.005;
    this.#minFlushDelta = options.minFlushDelta ?? 0.005;
    this.#send = options.send ?? sendProgressBeacon;
    this.#now = options.now ?? (() => Date.now());
  }

  get lastPostedProgress(): number {
    return this.#lastPostedProgress;
  }

  get lastPostTimestamp(): number {
    return this.#lastPostTs;
  }

  reset(initialProgress = 0): void {
    this.#lastPostedProgress = clampProgressFraction(initialProgress);
    this.#lastPostTs = 0;
    this.#lastPostKeepalive = false;
  }

  /**
   * Sends a periodic progress beacon when both the interval and delta thresholds are met.
   * Returns `true` if a beacon was dispatched.
   */
  reportPeriodic(itemId: string, fraction: number, keepalive = false): boolean {
    const frac = clampProgressFraction(fraction);
    const now = this.#now();
    if (now - this.#lastPostTs < this.#minIntervalMs) {
      return false;
    }
    if (this.#minPeriodicDelta > 0 && Math.abs(frac - this.#lastPostedProgress) < this.#minPeriodicDelta) {
      return false;
    }
    this.#lastPostTs = now;
    this.#lastPostedProgress = frac;
    this.#lastPostKeepalive = keepalive;
    void this.#send(itemId, frac, this.#source, keepalive);
    return true;
  }

  /**
   * Flushes current progress immediately unless a previous beacon already recorded a
   * nearly identical position within `minFlushDelta`. Upgrading from a non-keepalive post
   * to `keepalive: true` is never suppressed so unload beacons are guaranteed to fire.
   * Returns `true` if dispatched.
   */
  flush(itemId: string, fraction: number, keepalive: boolean): boolean {
    const frac = clampProgressFraction(fraction);
    const upgradingKeepalive = keepalive && !this.#lastPostKeepalive;
    if (
      !upgradingKeepalive &&
      this.#lastPostTs > 0 &&
      this.#minFlushDelta > 0 &&
      Math.abs(frac - this.#lastPostedProgress) < this.#minFlushDelta
    ) {
      return false;
    }
    this.#lastPostTs = this.#now();
    this.#lastPostedProgress = frac;
    this.#lastPostKeepalive = keepalive;
    void this.#send(itemId, frac, this.#source, keepalive);
    return true;
  }

  /** Unconditionally dispatches a progress beacon (e.g. completion at `1`) and records it. */
  force(itemId: string, fraction: number, keepalive: boolean): void {
    const frac = clampProgressFraction(fraction);
    this.#lastPostTs = this.#now();
    this.#lastPostedProgress = frac;
    this.#lastPostKeepalive = keepalive;
    void this.#send(itemId, frac, this.#source, keepalive);
  }
}
