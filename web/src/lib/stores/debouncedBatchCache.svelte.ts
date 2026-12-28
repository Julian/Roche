import { untrack } from 'svelte';
import { SvelteMap } from 'svelte/reactivity';

const DEFAULT_MAX_CACHED_ENTRIES = 2_000;

export interface CachedBatchEntry<TValue> {
  value: TValue | null;
  expiresAtMs: number;
  isTransientFailure: boolean;
}

export interface BatchFetchResult<TValue> {
  hits: ReadonlyMap<string, TValue>;
  failedKeys?: ReadonlySet<string>;
}

export interface DebouncedBatchCacheOptions<TValue> {
  debounceMs: number;
  maxBatchSize: number;
  maxEntries?: number;
  positiveTtlMs: number;
  notFoundTtlMs: number;
  failedRetryCooldownMs: number;
  isEnabled?: () => boolean;
  onSessionReset?: () => void;
  fetchChunk: (keys: string[], signal: AbortSignal) => Promise<BatchFetchResult<TValue>>;
}

/**
 * Reactive, debounced, chunked batch-fetching LRU cache with in-flight deduplication,
 * AbortController + epoch invalidation, auth gating, positive/not-found/failure TTLs,
 * and earliest-expiry retry wakeups.
 */
export class DebouncedBatchCache<TValue> {
  readonly #debounceMs: number;
  readonly #maxBatchSize: number;
  readonly #maxEntries: number;
  readonly #positiveTtlMs: number;
  readonly #notFoundTtlMs: number;
  readonly #failedRetryCooldownMs: number;
  readonly #isEnabled?: () => boolean;
  readonly #onSessionReset?: () => void;
  readonly #fetchChunk: (
    keys: string[],
    signal: AbortSignal,
  ) => Promise<BatchFetchResult<TValue>>;

  #authenticated = $state(true);
  #entries = new SvelteMap<string, CachedBatchEntry<TValue>>();
  #retryTick = new SvelteMap<string, number>();

  // Non-reactive scheduling state so reading inside `$derived` never mutates `$state`.
  #pendingKeys = new Set<string>();
  #inFlightKeys = new Set<string>();
  #retryAtByKey = new Map<string, number>();
  #flushTimer: ReturnType<typeof setTimeout> | null = null;
  #retryTimer: ReturnType<typeof setTimeout> | null = null;
  #activeAbortControllers = new Set<AbortController>();
  #epoch = 0;

  constructor(opts: DebouncedBatchCacheOptions<TValue>) {
    this.#debounceMs = opts.debounceMs;
    this.#maxBatchSize = opts.maxBatchSize;
    this.#maxEntries = opts.maxEntries ?? DEFAULT_MAX_CACHED_ENTRIES;
    this.#positiveTtlMs = opts.positiveTtlMs;
    this.#notFoundTtlMs = opts.notFoundTtlMs;
    this.#failedRetryCooldownMs = opts.failedRetryCooldownMs;
    this.#isEnabled = opts.isEnabled;
    this.#onSessionReset = opts.onSessionReset;
    this.#fetchChunk = opts.fetchChunk;
  }

  get authenticated(): boolean {
    return this.#authenticated;
  }

  setAuthenticated(next: boolean): void {
    const prev = this.#authenticated;
    this.#authenticated = next;
    if (!next && prev) {
      this.#resetSession();
    } else if (!next) {
      this.#abortAndCancelNetwork();
    }
  }

  #resetSession(): void {
    this.#epoch += 1;
    this.#abortAndCancelNetwork();
    this.#entries.clear();
    this.#retryTick.clear();
    this.#onSessionReset?.();
  }

  /** Cancels timers/in-flight batches and bumps epoch without evicting cached entries. */
  pauseAndAbort(): void {
    this.#epoch += 1;
    this.#abortAndCancelNetwork();
  }

  /** Re-arms retry timers for any cached transient failures (e.g. after re-enabling). */
  rearmTransientFailures(): void {
    for (const [key, entry] of this.#entries.entries()) {
      if (entry.isTransientFailure) {
        this.#retryAtByKey.set(key, entry.expiresAtMs);
      }
    }
    this.#armRetryTimer();
  }

  /** Side-effect-free reactive read of a cached entry (never schedules a fetch). */
  peek(key: string): CachedBatchEntry<TValue> | undefined {
    return this.#entries.get(key);
  }

  /**
   * Reactively reads a cached entry and schedules a debounced fetch if uncached or expired.
   * Safe to call inside `$derived` because scheduling mutates only non-reactive state.
   */
  getOrSchedule(key: string): CachedBatchEntry<TValue> | undefined {
    // Subscribe to auth readiness and per-key retry tick so mounted consumers recover automatically.
    const canFetch = this.#canFetch();
    void this.#retryTick.get(key);
    const cached = this.#entries.get(key);
    const now = Date.now();
    const isExpired = cached !== undefined && now >= cached.expiresAtMs;

    if (canFetch && (!cached || isExpired) && !this.#inFlightKeys.has(key)) {
      this.#scheduleFetch(key);
    }

    return cached;
  }

  /**
   * Proactively queues fetches for any uncached or expired keys without subscribing the caller
   * to cache mutations.
   */
  prefetch(keys: Iterable<string>): void {
    if (!this.#canFetch()) return;
    const now = Date.now();
    for (const key of keys) {
      if (!key || this.#inFlightKeys.has(key)) continue;
      const cached = untrack(() => this.#entries.get(key));
      if (!cached || now >= cached.expiresAtMs) {
        this.#scheduleFetch(key);
      }
    }
  }

  /** Resets all state cleanly between unit tests. */
  resetForTests(): void {
    this.#epoch += 1;
    this.#abortAndCancelNetwork();
    this.#authenticated = true;
    this.#entries.clear();
    this.#retryTick.clear();
  }

  #canFetch(): boolean {
    return this.#authenticated && (this.#isEnabled ? this.#isEnabled() : true);
  }

  #setCacheEntry(key: string, entry: CachedBatchEntry<TValue>): void {
    if (this.#entries.has(key)) {
      this.#entries.delete(key);
    }
    this.#entries.set(key, entry);
    while (this.#entries.size > this.#maxEntries) {
      const oldest = this.#entries.keys().next().value;
      if (oldest === undefined) break;
      this.#entries.delete(oldest);
      this.#retryAtByKey.delete(oldest);
      this.#retryTick.delete(oldest);
    }
  }

  #recordTransientFailure(key: string, retryAt: number): void {
    const prev = this.#entries.get(key);
    this.#setCacheEntry(key, {
      value: prev?.value ?? null,
      expiresAtMs: retryAt,
      isTransientFailure: true,
    });
    this.#retryAtByKey.set(key, retryAt);
  }

  #armFlushTimer(epoch = this.#epoch): void {
    if (this.#flushTimer !== null) return;
    this.#flushTimer = setTimeout(() => {
      this.#flushTimer = null;
      if (epoch !== this.#epoch || !this.#canFetch()) {
        this.#pendingKeys.clear();
        return;
      }
      void this.#flushPending(epoch);
    }, this.#debounceMs);
  }

  #scheduleFetch(key: string): void {
    this.#pendingKeys.add(key);
    this.#armFlushTimer();
  }

  #armRetryTimer(): void {
    if (this.#retryTimer !== null) {
      clearTimeout(this.#retryTimer);
      this.#retryTimer = null;
    }
    if (!this.#canFetch() || this.#retryAtByKey.size === 0) return;

    let soonest = Infinity;
    for (const ts of this.#retryAtByKey.values()) {
      if (ts < soonest) soonest = ts;
    }
    if (!Number.isFinite(soonest)) return;

    const delayMs = Math.max(0, soonest - Date.now());
    const epoch = this.#epoch;
    this.#retryTimer = setTimeout(() => {
      this.#retryTimer = null;
      if (epoch !== this.#epoch || !this.#canFetch()) return;
      const now = Date.now();
      for (const [key, retryAt] of Array.from(this.#retryAtByKey.entries())) {
        if (now >= retryAt) {
          this.#retryAtByKey.delete(key);
          // Wake ONLY mounted consumers subscribed to this specific failed key.
          this.#retryTick.set(key, (this.#retryTick.get(key) ?? 0) + 1);
        }
      }
      this.#armRetryTimer();
    }, delayMs);
  }

  #abortAndCancelNetwork(): void {
    if (this.#flushTimer !== null) {
      clearTimeout(this.#flushTimer);
      this.#flushTimer = null;
    }
    if (this.#retryTimer !== null) {
      clearTimeout(this.#retryTimer);
      this.#retryTimer = null;
    }
    for (const ac of this.#activeAbortControllers) {
      ac.abort();
    }
    this.#activeAbortControllers.clear();
    this.#pendingKeys.clear();
    this.#inFlightKeys.clear();
    this.#retryAtByKey.clear();
  }

  async #flushPending(epoch: number): Promise<void> {
    if (this.#pendingKeys.size === 0 || !this.#canFetch() || epoch !== this.#epoch) {
      return;
    }

    const batch = Array.from(this.#pendingKeys);
    this.#pendingKeys.clear();

    // Mark the entire batch in-flight upfront so settling chunk 1 never triggers duplicate fetches
    // for remaining chunks.
    for (const key of batch) {
      this.#inFlightKeys.add(key);
    }

    const ac = new AbortController();
    this.#activeAbortControllers.add(ac);

    try {
      for (let offset = 0; offset < batch.length; offset += this.#maxBatchSize) {
        if (epoch !== this.#epoch || !this.#canFetch() || ac.signal.aborted) {
          break;
        }
        const chunk = batch.slice(offset, offset + this.#maxBatchSize);
        try {
          const result = await this.#fetchChunk(chunk, ac.signal);
          if (epoch !== this.#epoch || !this.#canFetch() || ac.signal.aborted) {
            break;
          }
          const now = Date.now();
          for (const key of chunk) {
            if (result.hits.has(key)) {
              this.#setCacheEntry(key, {
                value: result.hits.get(key) ?? null,
                expiresAtMs: now + this.#positiveTtlMs,
                isTransientFailure: false,
              });
              this.#retryAtByKey.delete(key);
            } else if (result.failedKeys?.has(key)) {
              this.#recordTransientFailure(key, now + this.#failedRetryCooldownMs);
            } else {
              this.#setCacheEntry(key, {
                value: null,
                expiresAtMs: now + this.#notFoundTtlMs,
                isTransientFailure: false,
              });
              this.#retryAtByKey.delete(key);
            }
          }
        } catch {
          if (epoch !== this.#epoch || !this.#canFetch() || ac.signal.aborted) {
            break;
          }
          const retryAt = Date.now() + this.#failedRetryCooldownMs;
          for (const key of chunk) {
            this.#recordTransientFailure(key, retryAt);
          }
        }
      }
    } finally {
      this.#activeAbortControllers.delete(ac);
      if (epoch === this.#epoch) {
        for (const key of batch) {
          this.#inFlightKeys.delete(key);
        }
        if (this.#canFetch()) {
          this.#armRetryTimer();
          if (this.#pendingKeys.size > 0) {
            this.#armFlushTimer(epoch);
          }
        }
      }
    }
  }
}
