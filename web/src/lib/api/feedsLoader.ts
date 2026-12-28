// Shared in-flight request coalescer for `GET /api/v1/feeds`.
// Deduplicates concurrent fetches without caching settled results, while isolating per-caller AbortSignals.

import { endpoints } from './endpoints';
import type { FeedsListResponse } from './types';

export interface FetchFeedsListOptions {
  signal?: AbortSignal;
  force?: boolean;
}

interface InFlightFeedsRequest {
  controller: AbortController;
  promise: Promise<FeedsListResponse>;
  activeSubscribers: number;
  settled: boolean;
}

let inFlight: InFlightFeedsRequest | null = null;

function createAbortError(signal: AbortSignal): unknown {
  if (signal.reason !== undefined) {
    return signal.reason;
  }
  return new DOMException('Aborted', 'AbortError');
}

function detachSubscriber(req: InFlightFeedsRequest): void {
  req.activeSubscribers = Math.max(0, req.activeSubscribers - 1);
  if (!req.settled && req.activeSubscribers === 0) {
    req.settled = true;
    if (inFlight === req) {
      inFlight = null;
    }
    req.controller.abort();
  }
}

/**
 * Fetches `GET /api/v1/feeds` while coalescing concurrent in-flight requests.
 *
 * - In-flight deduplication only: clears immediately on settlement (resolve or reject) so
 *   subsequent reloads and post-mutation fetches always hit the server.
 * - `force: true` always starts a fresh HTTP request without disrupting awaiters on an earlier one.
 * - Per-caller `AbortSignal` isolation: aborting one caller rejects only that caller; the underlying
 *   HTTP request is aborted only when every attached caller has aborted.
 */
export function fetchFeedsList(
  options: FetchFeedsListOptions = {},
): Promise<FeedsListResponse> {
  const { signal, force = false } = options;

  if (signal?.aborted) {
    return Promise.reject(createAbortError(signal));
  }

  let req: InFlightFeedsRequest;
  if (!force && inFlight && !inFlight.settled) {
    req = inFlight;
  } else {
    const controller = new AbortController();
    let promise: Promise<FeedsListResponse>;
    try {
      promise = endpoints.feeds.list(controller.signal);
    } catch (err) {
      return Promise.reject(err);
    }

    const nextReq: InFlightFeedsRequest = {
      controller,
      promise,
      activeSubscribers: 0,
      settled: false,
    };
    inFlight = nextReq;

    const markSettled = () => {
      nextReq.settled = true;
      if (inFlight === nextReq) {
        inFlight = null;
      }
    };

    // Attached before any caller awaits `promise` so `inFlight` clears prior to caller continuations.
    promise.then(markSettled, markSettled);
    req = nextReq;
  }

  req.activeSubscribers += 1;

  if (!signal) {
    return req.promise;
  }

  return new Promise<FeedsListResponse>((resolve, reject) => {
    let done = false;

    const cleanup = () => {
      signal.removeEventListener('abort', onAbort);
    };

    const onAbort = () => {
      if (done) return;
      done = true;
      cleanup();
      detachSubscriber(req);
      reject(createAbortError(signal));
    };

    signal.addEventListener('abort', onAbort, { once: true });

    req.promise.then(
      (value) => {
        if (done) return;
        done = true;
        cleanup();
        resolve(value);
      },
      (err) => {
        if (done) return;
        done = true;
        cleanup();
        reject(err);
      },
    );
  });
}

/**
 * Aborts and detaches any currently tracked in-flight request so stale pre-logout/pre-expiry
 * traffic cannot settle into a new session and subsequent callers start fresh.
 */
export function clearInFlightFeedsList(): void {
  const prev = inFlight;
  inFlight = null;
  if (prev && !prev.settled) {
    prev.settled = true;
    prev.controller.abort();
  }
}
