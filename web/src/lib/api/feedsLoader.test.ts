import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from './client';
import { endpoints } from './endpoints';
import { clearInFlightFeedsList, fetchFeedsList } from './feedsLoader';
import type { Feed, FeedsListResponse } from './types';

function makeFeed(id: string): Feed {
  return {
    id,
    feed_type: 'rss',
    title: `Feed ${id}`,
    url: `https://example.com/${id}.xml`,
    site_url: null,
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    unread_count: 0,
    consumed_count: 0,
    entry_count: 0,
    latest_entry_at: null,
    created_at: '2026-01-01T00:00:00Z',
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
    volume_boost: null,
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: null,
  };
}

function makePayload(ids: string[]): FeedsListResponse {
  return {
    feeds: ids.map(makeFeed),
    title_plain: Object.fromEntries(ids.map((id) => [id, `Feed ${id}`])),
    favicon_candidates: {},
  };
}

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
}

function createDeferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe('feedsLoader', () => {
  beforeEach(() => {
    clearInFlightFeedsList();
  });

  afterEach(() => {
    clearInFlightFeedsList();
    vi.restoreAllMocks();
  });

  it('coalesces concurrent callers into a single endpoints.feeds.list call', async () => {
    const d = createDeferred<FeedsListResponse>();
    const listSpy = vi.spyOn(endpoints.feeds, 'list').mockImplementationOnce(() => d.promise);

    const c1 = new AbortController();
    const p1 = fetchFeedsList();
    const p2 = fetchFeedsList({ signal: c1.signal });
    const p3 = fetchFeedsList();

    expect(listSpy).toHaveBeenCalledTimes(1);

    const payload = makePayload(['f1', 'f2']);
    d.resolve(payload);

    const [r1, r2, r3] = await Promise.all([p1, p2, p3]);
    expect(r1).toBe(payload);
    expect(r2).toBe(payload);
    expect(r3).toBe(payload);
  });

  it('issues a fresh call after settlement so settled data is never cached stale', async () => {
    const payload1 = makePayload(['f1']);
    const payload2 = makePayload(['f1', 'f2']);
    const listSpy = vi
      .spyOn(endpoints.feeds, 'list')
      .mockResolvedValueOnce(payload1)
      .mockResolvedValueOnce(payload2);

    const first = await fetchFeedsList();
    expect(first).toBe(payload1);
    expect(listSpy).toHaveBeenCalledTimes(1);

    // Calling immediately after await must start a brand-new HTTP request.
    const second = await fetchFeedsList();
    expect(second).toBe(payload2);
    expect(listSpy).toHaveBeenCalledTimes(2);
  });

  it('force: true starts a fresh request without breaking earlier awaiters and becomes the coalesced target', async () => {
    const d1 = createDeferred<FeedsListResponse>();
    const d2 = createDeferred<FeedsListResponse>();
    const underlyingSignals: Array<AbortSignal | undefined> = [];

    const listSpy = vi
      .spyOn(endpoints.feeds, 'list')
      .mockImplementationOnce((signal) => {
        underlyingSignals.push(signal);
        return d1.promise;
      })
      .mockImplementationOnce((signal) => {
        underlyingSignals.push(signal);
        return d2.promise;
      });

    const pOld = fetchFeedsList();
    const pForced = fetchFeedsList({ force: true });
    const pJoinedNew = fetchFeedsList();

    expect(listSpy).toHaveBeenCalledTimes(2);
    expect(underlyingSignals[0]?.aborted).toBe(false);
    expect(underlyingSignals[1]?.aborted).toBe(false);

    // Resolving the earlier request first must NOT clear the newer forced in-flight slot.
    const payload1 = makePayload(['old']);
    d1.resolve(payload1);
    expect(await pOld).toBe(payload1);

    // Another non-forced caller while d2 is still pending should still coalesce onto d2.
    const pAlsoNew = fetchFeedsList();
    expect(listSpy).toHaveBeenCalledTimes(2);

    const payload2 = makePayload(['fresh']);
    d2.resolve(payload2);
    expect(await pForced).toBe(payload2);
    expect(await pJoinedNew).toBe(payload2);
    expect(await pAlsoNew).toBe(payload2);
  });

  it('rejects only the aborted caller while peer callers resolve undisturbed', async () => {
    const d = createDeferred<FeedsListResponse>();
    let underlyingSignal: AbortSignal | undefined;
    vi.spyOn(endpoints.feeds, 'list').mockImplementationOnce((signal) => {
      underlyingSignal = signal;
      return d.promise;
    });

    const c1 = new AbortController();
    const c2 = new AbortController();

    const p1 = fetchFeedsList({ signal: c1.signal });
    const p2 = fetchFeedsList({ signal: c2.signal });
    const pNoSignal = fetchFeedsList();

    c1.abort();

    await expect(p1).rejects.toMatchObject({ name: 'AbortError' });
    expect(underlyingSignal?.aborted).toBe(false);

    // Even if c2 also aborts, pNoSignal is still active so underlying fetch must stay alive.
    const customReason = new DOMException('Navigated away', 'AbortError');
    c2.abort(customReason);
    await expect(p2).rejects.toBe(customReason);
    expect(underlyingSignal?.aborted).toBe(false);

    const payload = makePayload(['ok']);
    d.resolve(payload);
    expect(await pNoSignal).toBe(payload);
  });

  it('aborts the underlying signal and clears in-flight state when all callers abort', async () => {
    const d1 = createDeferred<FeedsListResponse>();
    const d2 = createDeferred<FeedsListResponse>();
    let firstUnderlyingSignal: AbortSignal | undefined;

    const listSpy = vi
      .spyOn(endpoints.feeds, 'list')
      .mockImplementationOnce((signal) => {
        firstUnderlyingSignal = signal;
        signal?.addEventListener(
          'abort',
          () => d1.reject(new DOMException('Underlying aborted', 'AbortError')),
          { once: true },
        );
        return d1.promise;
      })
      .mockImplementationOnce(() => d2.promise);

    const c1 = new AbortController();
    const c2 = new AbortController();

    const p1 = fetchFeedsList({ signal: c1.signal });
    const p2 = fetchFeedsList({ signal: c2.signal });
    expect(listSpy).toHaveBeenCalledTimes(1);

    c1.abort();
    expect(firstUnderlyingSignal?.aborted).toBe(false);

    c2.abort();
    expect(firstUnderlyingSignal?.aborted).toBe(true);

    await expect(p1).rejects.toMatchObject({ name: 'AbortError' });
    await expect(p2).rejects.toMatchObject({ name: 'AbortError' });

    // A subsequent call starts a fresh underlying request instead of attaching to the aborted one.
    const p3 = fetchFeedsList();
    expect(listSpy).toHaveBeenCalledTimes(2);
    const payload = makePayload(['retry-after-abort']);
    d2.resolve(payload);
    expect(await p3).toBe(payload);
  });

  it('rejects already-aborted signals immediately without starting a request or disturbing in-flight work', async () => {
    const d = createDeferred<FeedsListResponse>();
    const listSpy = vi.spyOn(endpoints.feeds, 'list').mockImplementationOnce(() => d.promise);

    const aborted = new AbortController();
    aborted.abort();

    // No in-flight request: must not call endpoints.feeds.list at all.
    await expect(fetchFeedsList({ signal: aborted.signal })).rejects.toMatchObject({
      name: 'AbortError',
    });
    expect(listSpy).not.toHaveBeenCalled();

    // With an active in-flight request: must not start a new request even if force: true, nor disturb active caller.
    const pActive = fetchFeedsList();
    expect(listSpy).toHaveBeenCalledTimes(1);

    await expect(
      fetchFeedsList({ signal: aborted.signal, force: true }),
    ).rejects.toMatchObject({ name: 'AbortError' });
    expect(listSpy).toHaveBeenCalledTimes(1);

    const payload = makePayload(['still-ok']);
    d.resolve(payload);
    expect(await pActive).toBe(payload);
  });

  it('cleans up abort listeners when the shared request settles', async () => {
    const d = createDeferred<FeedsListResponse>();
    vi.spyOn(endpoints.feeds, 'list').mockImplementationOnce(() => d.promise);

    const c = new AbortController();
    const addSpy = vi.spyOn(c.signal, 'addEventListener');
    const removeSpy = vi.spyOn(c.signal, 'removeEventListener');

    const p = fetchFeedsList({ signal: c.signal });
    expect(addSpy).toHaveBeenCalledWith('abort', expect.any(Function), { once: true });

    const payload = makePayload(['clean']);
    d.resolve(payload);
    expect(await p).toBe(payload);

    expect(removeSpy).toHaveBeenCalledWith('abort', expect.any(Function));
    // Aborting after settlement must be a harmless no-op.
    expect(() => c.abort()).not.toThrow();
  });

  it('rejects all attached callers on error and clears in-flight state for immediate retry', async () => {
    const d1 = createDeferred<FeedsListResponse>();
    const payloadRetry = makePayload(['recovered']);
    const listSpy = vi
      .spyOn(endpoints.feeds, 'list')
      .mockImplementationOnce(() => d1.promise)
      .mockResolvedValueOnce(payloadRetry);

    const c = new AbortController();
    const p1 = fetchFeedsList();
    const p2 = fetchFeedsList({ signal: c.signal });

    const apiErr = new ApiError({ status: 503, message: 'Service unavailable' });
    d1.reject(apiErr);

    await expect(p1).rejects.toBe(apiErr);
    await expect(p2).rejects.toBe(apiErr);

    // Immediate retry must issue a fresh request.
    const recovered = await fetchFeedsList();
    expect(recovered).toBe(payloadRetry);
    expect(listSpy).toHaveBeenCalledTimes(2);
  });

  it('recovers cleanly when endpoints.feeds.list throws synchronously', async () => {
    const boom = new Error('Sync failure');
    const payloadOk = makePayload(['ok']);
    const listSpy = vi
      .spyOn(endpoints.feeds, 'list')
      .mockImplementationOnce(() => {
        throw boom;
      })
      .mockResolvedValueOnce(payloadOk);

    await expect(fetchFeedsList()).rejects.toBe(boom);
    expect(await fetchFeedsList()).toBe(payloadOk);
    expect(listSpy).toHaveBeenCalledTimes(2);
  });

  it('clearInFlightFeedsList aborts and detaches in-flight requests so stale session traffic cannot settle', async () => {
    const d1 = createDeferred<FeedsListResponse>();
    const d2 = createDeferred<FeedsListResponse>();
    let firstSignal: AbortSignal | undefined;
    let secondSignal: AbortSignal | undefined;

    const listSpy = vi
      .spyOn(endpoints.feeds, 'list')
      .mockImplementationOnce((signal) => {
        firstSignal = signal;
        signal?.addEventListener(
          'abort',
          () => d1.reject(new DOMException('Session reset', 'AbortError')),
          { once: true },
        );
        return d1.promise;
      })
      .mockImplementationOnce((signal) => {
        secondSignal = signal;
        return d2.promise;
      });

    const p1 = fetchFeedsList();
    expect(firstSignal?.aborted).toBe(false);

    clearInFlightFeedsList();
    expect(firstSignal?.aborted).toBe(true);
    await expect(p1).rejects.toMatchObject({ name: 'AbortError' });

    const p2 = fetchFeedsList();
    expect(listSpy).toHaveBeenCalledTimes(2);
    expect(secondSignal?.aborted).toBe(false);

    const payload2 = makePayload(['session-2']);
    d2.resolve(payload2);
    expect(await p2).toBe(payload2);
  });
});
