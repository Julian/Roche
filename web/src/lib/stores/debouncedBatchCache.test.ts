import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DebouncedBatchCache } from './debouncedBatchCache.svelte';

describe('DebouncedBatchCache', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('evicts oldest entries and their retry bookkeeping once maxEntries is exceeded', async () => {
    const fetchChunk = vi.fn(async (keys: string[]) => {
      const hits = new Map<string, string>();
      const failedKeys = new Set<string>();
      for (const key of keys) {
        if (key === 'fail-1') {
          failedKeys.add(key);
        } else {
          hits.set(key, `val:${key}`);
        }
      }
      return { hits, failedKeys };
    });

    const cache = new DebouncedBatchCache<string>({
      debounceMs: 10,
      maxBatchSize: 10,
      maxEntries: 2,
      positiveTtlMs: 60_000,
      notFoundTtlMs: 30_000,
      failedRetryCooldownMs: 5_000,
      fetchChunk,
    });

    cache.getOrSchedule('fail-1');
    cache.getOrSchedule('ok-1');
    await vi.advanceTimersByTimeAsync(15);
    expect(cache.peek('fail-1')?.isTransientFailure).toBe(true);
    expect(cache.peek('ok-1')?.value).toBe('val:ok-1');
    expect(vi.getTimerCount()).toBe(1);

    // Inserting a third key evicts the oldest (`fail-1`) and clears its pending retry timer
    cache.getOrSchedule('ok-2');
    await vi.advanceTimersByTimeAsync(15);
    expect(cache.peek('fail-1')).toBeUndefined();
    expect(cache.peek('ok-1')?.value).toBe('val:ok-1');
    expect(cache.peek('ok-2')?.value).toBe('val:ok-2');
    expect(vi.getTimerCount()).toBe(0);
  });

  it('preserves a previously cached value on thrown chunk errors until cooldown expires', async () => {
    let callCount = 0;
    const fetchChunk = vi.fn(async (keys: string[]) => {
      callCount += 1;
      if (callCount === 1) {
        return { hits: new Map(keys.map((k) => [k, 'initial'])), failedKeys: new Set<string>() };
      }
      if (callCount === 2) {
        throw new Error('transient network failure');
      }
      return { hits: new Map(keys.map((k) => [k, 'refreshed'])), failedKeys: new Set<string>() };
    });

    const cache = new DebouncedBatchCache<string>({
      debounceMs: 10,
      maxBatchSize: 10,
      positiveTtlMs: 1_000,
      notFoundTtlMs: 500,
      failedRetryCooldownMs: 2_000,
      fetchChunk,
    });

    cache.getOrSchedule('k1');
    await vi.advanceTimersByTimeAsync(15);
    expect(cache.peek('k1')?.value).toBe('initial');

    // Expire positive TTL -> second fetch throws -> prior value preserved during cooldown
    await vi.advanceTimersByTimeAsync(1_000);
    cache.getOrSchedule('k1');
    await vi.advanceTimersByTimeAsync(15);
    expect(fetchChunk).toHaveBeenCalledTimes(2);
    expect(cache.peek('k1')?.value).toBe('initial');
    expect(cache.peek('k1')?.isTransientFailure).toBe(true);

    // During cooldown no refetch occurs
    cache.getOrSchedule('k1');
    await vi.advanceTimersByTimeAsync(1_000);
    expect(fetchChunk).toHaveBeenCalledTimes(2);

    // After cooldown expires, refetch succeeds
    await vi.advanceTimersByTimeAsync(1_100);
    cache.getOrSchedule('k1');
    await vi.advanceTimersByTimeAsync(15);
    expect(fetchChunk).toHaveBeenCalledTimes(3);
    expect(cache.peek('k1')?.value).toBe('refreshed');
  });
});
