import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError, apiErrorMessage } from '../api/client';
import { refresh } from '../stores/refresh.svelte';
import {
  createDataRevisionWatcher,
  DataRevisionTracker,
  isAbortError,
  RouteFetch,
} from './routeFetch.svelte';

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe('isAbortError', () => {
  it('recognizes DOMException and Error AbortErrors while rejecting normal errors', () => {
    expect(isAbortError(new DOMException('The operation was aborted.', 'AbortError'))).toBe(true);
    const customAbort = new Error('aborted');
    customAbort.name = 'AbortError';
    expect(isAbortError(customAbort)).toBe(true);
    expect(isAbortError(new Error('network error'))).toBe(false);
    expect(isAbortError(new ApiError({ status: 500, message: 'Server error' }))).toBe(false);
    expect(isAbortError('AbortError')).toBe(false);
    expect(isAbortError(null)).toBe(false);
  });
});

describe('RouteFetch', () => {
  it('tracks loading state and resolves payload through onSuccess', async () => {
    const fetcher = new RouteFetch({ initialLoading: true, fallbackError: 'Load failed.' });
    expect(fetcher.loading).toBe(true);
    expect(fetcher.error).toBeNull();

    const d = deferred<{ count: number }>();
    const onSuccess = vi.fn();
    const onFinally = vi.fn();

    const promise = fetcher.run(() => d.promise, { onSuccess, onFinally });
    expect(fetcher.loading).toBe(true);

    d.resolve({ count: 7 });
    const result = await promise;

    expect(result).toEqual({ count: 7 });
    expect(onSuccess).toHaveBeenCalledWith({ count: 7 }, expect.any(AbortSignal));
    expect(onFinally).toHaveBeenCalledTimes(1);
    expect(fetcher.loading).toBe(false);
    expect(fetcher.error).toBeNull();
  });

  it('aborts superseded requests and ignores stale resolutions, rejections, and finally callbacks', async () => {
    const fetcher = new RouteFetch();
    const first = deferred<string>();
    const second = deferred<string>();
    let firstSignal!: AbortSignal;
    let secondSignal!: AbortSignal;

    const firstSuccess = vi.fn();
    const firstError = vi.fn();
    const firstFinally = vi.fn();
    const secondSuccess = vi.fn();
    const secondFinally = vi.fn();

    const p1 = fetcher.run(
      (sig) => {
        firstSignal = sig;
        return first.promise;
      },
      { onSuccess: firstSuccess, onError: firstError, onFinally: firstFinally },
    );

    const p2 = fetcher.run(
      (sig) => {
        secondSignal = sig;
        return second.promise;
      },
      { onSuccess: secondSuccess, onFinally: secondFinally },
    );

    expect(firstSignal.aborted).toBe(true);
    expect(secondSignal.aborted).toBe(false);
    expect(fetcher.loading).toBe(true);

    first.resolve('stale');
    expect(await p1).toBeUndefined();
    expect(firstSuccess).not.toHaveBeenCalled();
    expect(firstFinally).not.toHaveBeenCalled();
    expect(fetcher.loading).toBe(true);

    second.resolve('fresh');
    expect(await p2).toBe('fresh');
    expect(secondSuccess).toHaveBeenCalledWith('fresh', secondSignal);
    expect(secondFinally).toHaveBeenCalledTimes(1);
    expect(fetcher.loading).toBe(false);
  });

  it('extracts ApiError messages, applies fallbackError, and supports toast-only onError suppression', async () => {
    const fetcher = new RouteFetch({ fallbackError: 'Default failure.' });

    await fetcher.run(() => Promise.reject(new ApiError({ status: 404, message: 'Item not found' })));
    expect(fetcher.error).toBe('Item not found');
    expect(fetcher.loading).toBe(false);

    await fetcher.run(() => Promise.reject(new Error('boom')));
    expect(fetcher.error).toBe('Default failure.');

    const onError = vi.fn(() => false);
    await fetcher.run(() => Promise.reject(new Error('boom')), {
      fallbackError: 'Custom fallback.',
      onError,
    });
    expect(onError).toHaveBeenCalledWith(expect.any(Error), 'Custom fallback.');
    expect(fetcher.error).toBeNull();
  });

  it('suppresses AbortError rejections and clears loading when background run supersedes foreground run', async () => {
    const fetcher = new RouteFetch();
    const fg = deferred<string>();
    const bg = deferred<string>();

    const pFg = fetcher.run(() => fg.promise);
    expect(fetcher.loading).toBe(true);

    const pBg = fetcher.run(() => bg.promise, { background: true });
    fg.reject(new DOMException('Aborted', 'AbortError'));
    await pFg;
    expect(fetcher.error).toBeNull();
    expect(fetcher.loading).toBe(true);

    bg.resolve('ok');
    expect(await pBg).toBe('ok');
    expect(fetcher.loading).toBe(false);
  });

  it('aborts in-flight requests on destroy(), ignores post-destroy settlements, and supports reset()', async () => {
    const fetcher = new RouteFetch();
    const d1 = deferred<string>();
    let sig1!: AbortSignal;

    const p1 = fetcher.run((sig) => {
      sig1 = sig;
      return d1.promise;
    });
    fetcher.reset();
    expect(sig1.aborted).toBe(true);
    expect(fetcher.loading).toBe(false);
    expect(fetcher.error).toBeNull();
    d1.resolve('ignored');
    expect(await p1).toBeUndefined();

    const d2 = deferred<string>();
    let sig2!: AbortSignal;
    const onSuccess = vi.fn();
    const p2 = fetcher.run(
      (sig) => {
        sig2 = sig;
        return d2.promise;
      },
      { onSuccess },
    );

    fetcher.destroy();
    expect(fetcher.destroyed).toBe(true);
    expect(sig2.aborted).toBe(true);
    d2.resolve('too-late');
    expect(await p2).toBeUndefined();
    expect(onSuccess).not.toHaveBeenCalled();

    const postDestroyTask = vi.fn(() => Promise.resolve('nope'));
    expect(await fetcher.run(postDestroyTask)).toBeUndefined();
    expect(postDestroyTask).not.toHaveBeenCalled();
  });

  it('aborts cleanly if superseded while async onSuccess is still pending', async () => {
    const fetcher = new RouteFetch();
    const hook = deferred<void>();
    let abortedAfterAwait = false;

    const p1 = fetcher.run(() => Promise.resolve('v1'), {
      onSuccess: async (_value, signal) => {
        await hook.promise;
        abortedAfterAwait = signal.aborted;
      },
    });
    await Promise.resolve();

    const p2 = fetcher.run(() => Promise.resolve('v2'));
    hook.resolve();

    expect(await p1).toBeUndefined();
    expect(await p2).toBe('v2');
    expect(abortedAfterAwait).toBe(true);
    expect(fetcher.loading).toBe(false);
  });

  it('settles loading and onFinally synchronously before microtask aborts when onSuccess is synchronous', async () => {
    const fetcher = new RouteFetch();
    const onFinally = vi.fn();

    const result = await fetcher.run(() => Promise.resolve('canonical'), {
      onSuccess: () => {
        queueMicrotask(() => fetcher.abort());
      },
      onFinally,
    });

    await Promise.resolve();
    expect(result).toBe('canonical');
    expect(fetcher.loading).toBe(false);
    expect(onFinally).toHaveBeenCalledTimes(1);
  });
});

describe('DataRevisionTracker', () => {
  it('fires only when revision advances and honors sync()', () => {
    const tracker = new DataRevisionTracker(3);

    expect(tracker.check(3)).toBe(false);
    expect(tracker.check(4)).toBe(true);
    expect(tracker.check(4)).toBe(false);

    tracker.sync(5);
    expect(tracker.check(5)).toBe(false);
    expect(tracker.check(6)).toBe(true);
  });
});

describe('apiErrorMessage', () => {
  it('returns ApiError.message for ApiError and fallback for all other values', () => {
    expect(
      apiErrorMessage(new ApiError({ status: 422, message: 'Invalid URL' }), 'Fallback.'),
    ).toBe('Invalid URL');
    expect(apiErrorMessage(new Error('network failure'), 'Fallback.')).toBe('Fallback.');
    expect(apiErrorMessage('raw string', 'Fallback.')).toBe('Fallback.');
    expect(apiErrorMessage(null, 'Fallback.')).toBe('Fallback.');
    expect(apiErrorMessage(undefined, 'Fallback.')).toBe('Fallback.');
  });
});

describe('createDataRevisionWatcher', () => {
  afterEach(() => {
    refresh.reset();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('tracks dataRevision updates with revision trigger, honors sync(), and omits refresh subscription by default', () => {
    const onChange = vi.fn();
    const watcher = createDataRevisionWatcher(onChange);

    expect(watcher.onRefreshEffect).toBeNull();

    // Initial effect run without a revision bump does not fire.
    watcher.onRevisionEffect();
    expect(onChange).not.toHaveBeenCalled();

    // External invalidation fires with 'revision'.
    refresh.invalidateData();
    watcher.onRevisionEffect();
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenLastCalledWith('revision');

    // Local invalidation followed by sync() suppresses redundant reload.
    refresh.invalidateData();
    watcher.sync();
    watcher.onRevisionEffect();
    expect(onChange).toHaveBeenCalledTimes(1);
  });

  it('subscribes to refresh.onRefreshComplete when enabled and unsubscribes on effect cleanup', async () => {
    vi.useFakeTimers();
    vi.spyOn(api, 'get').mockResolvedValue({
      status: 'ok',
      unread_items_count: 3,
      is_refreshing: false,
      active_refresh_count: 0,
      timestamp: '2026-10-01T00:00:00Z',
    });

    const onChange = vi.fn();
    const watcher = createDataRevisionWatcher(onChange, { onRefreshComplete: true });
    expect(watcher.onRefreshEffect).not.toBeNull();

    const cleanup = watcher.onRefreshEffect!();
    refresh.startPolling(1);
    await vi.advanceTimersByTimeAsync(1_200);
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenLastCalledWith('refresh');

    // After Svelte effect cleanup runs, subsequent refresh completions do not invoke onChange.
    cleanup();
    refresh.startPolling(3);
    await vi.advanceTimersByTimeAsync(1_200);
    expect(onChange).toHaveBeenCalledTimes(1);
  });
});
