import { onDestroy, untrack } from 'svelte';
import { apiErrorMessage } from '../api/client';
import { refresh } from '../stores/refresh.svelte';

export function isAbortError(err: unknown): boolean {
  return (err instanceof DOMException || err instanceof Error) && err.name === 'AbortError';
}

export interface RouteFetchOptions {
  initialLoading?: boolean;
  fallbackError?: string;
}

export interface RouteFetchRunOptions<T> {
  /** Skip flipping `loading = true` at request start (e.g. background refresh or sort switch). */
  background?: boolean;
  /** Keep any existing `error` message visible until this request settles. */
  preserveError?: boolean;
  /** Default error message when a non-ApiError is thrown. */
  fallbackError?: string;
  /** Runs with the resolved payload only if the request is still active and the component is mounted. */
  onSuccess?: (value: T, signal: AbortSignal) => void | Promise<void>;
  /**
   * Handles non-abort errors for the active request. Return `false` to prevent setting `error`
   * (for example when surfacing the error via a toast while keeping stale data visible).
   */
  onError?: (err: unknown, message: string) => boolean | void;
  /** Runs in `finally` only when this run settles as the active, non-aborted request. */
  onFinally?: () => void;
}

export class RouteFetch {
  loading = $state(false);
  error = $state<string | null>(null);

  #controller: AbortController | null = null;
  #destroyed = false;
  #defaultFallbackError: string;

  constructor(options: RouteFetchOptions = {}) {
    this.loading = options.initialLoading ?? false;
    this.#defaultFallbackError = options.fallbackError ?? 'Unable to load data.';
  }

  get destroyed(): boolean {
    return this.#destroyed;
  }

  /** Cancels any in-flight request without marking the controller destroyed. */
  abort(): void {
    if (this.#controller) {
      this.#controller.abort();
      this.#controller = null;
    }
  }

  /** Cancels any in-flight request and clears `loading` and `error` state. */
  reset(): void {
    this.abort();
    this.loading = false;
    this.error = null;
  }

  /** Marks destroyed and aborts any in-flight request so post-unmount callbacks never run. */
  destroy(): void {
    this.#destroyed = true;
    this.abort();
  }

  /**
   * Aborts any prior in-flight request, runs `task(signal)` with a fresh `AbortController`,
   * suppresses `AbortError`s, guards stale/post-destroy callbacks, and manages `loading` & `error`.
   */
  async run<T>(
    task: (signal: AbortSignal) => Promise<T>,
    options: RouteFetchRunOptions<T> = {},
  ): Promise<T | undefined> {
    if (this.#destroyed) return undefined;
    this.abort();

    const controller = new AbortController();
    this.#controller = controller;
    const { signal } = controller;

    if (!options.background) {
      this.loading = true;
    }
    if (!options.preserveError) {
      this.error = null;
    }

    try {
      const value = await task(signal);
      if (this.#destroyed || signal.aborted || this.#controller !== controller) {
        return undefined;
      }
      this.error = null;
      if (options.onSuccess) {
        const hookResult = options.onSuccess(value, signal);
        if (
          hookResult !== undefined &&
          hookResult !== null &&
          typeof (hookResult as PromiseLike<void>).then === 'function'
        ) {
          await hookResult;
          if (this.#destroyed || signal.aborted || this.#controller !== controller) {
            return undefined;
          }
        }
      }
      return value;
    } catch (err) {
      if (
        this.#destroyed ||
        signal.aborted ||
        this.#controller !== controller ||
        isAbortError(err)
      ) {
        return undefined;
      }
      const message = apiErrorMessage(err, options.fallbackError ?? this.#defaultFallbackError);
      const shouldSetError = options.onError ? options.onError(err, message) !== false : true;
      if (shouldSetError) {
        this.error = message;
      }
      return undefined;
    } finally {
      if (this.#controller === controller) {
        this.#controller = null;
        if (!this.#destroyed && !signal.aborted) {
          this.loading = false;
          options.onFinally?.();
        }
      }
    }
  }
}

/**
 * Creates a component-scoped `RouteFetch` that automatically aborts and cleans up on unmount.
 */
export function createRouteFetch(options?: RouteFetchOptions): RouteFetch {
  const fetcher = new RouteFetch(options);
  onDestroy(() => fetcher.destroy());
  return fetcher;
}

export class DataRevisionTracker {
  #lastRevision: number;

  constructor(initialRevision: number) {
    this.#lastRevision = initialRevision;
  }

  /** Returns `true` and advances the tracked revision only when `currentRevision` changed. */
  check(currentRevision: number): boolean {
    if (currentRevision === this.#lastRevision) return false;
    this.#lastRevision = currentRevision;
    return true;
  }

  /** Synchronizes the tracked revision without triggering a reload. */
  sync(currentRevision: number): void {
    this.#lastRevision = currentRevision;
  }
}

export type DataRevisionTrigger = 'revision' | 'refresh';

export interface WatchDataRevisionOptions {
  /** Also subscribe to `refresh.onRefreshComplete` and invoke `onChange('refresh')` on completion. */
  onRefreshComplete?: boolean;
}

export function createDataRevisionWatcher(
  onChange: (trigger: DataRevisionTrigger) => void,
  options?: WatchDataRevisionOptions,
): {
  onRevisionEffect: () => void;
  onRefreshEffect: (() => () => void) | null;
  sync: () => void;
} {
  const tracker = new DataRevisionTracker(untrack(() => refresh.dataRevision));
  return {
    onRevisionEffect: () => {
      if (tracker.check(refresh.dataRevision)) {
        untrack(() => onChange('revision'));
      }
    },
    onRefreshEffect: options?.onRefreshComplete
      ? () => refresh.onRefreshComplete(() => untrack(() => onChange('refresh')))
      : null,
    sync: () => {
      tracker.sync(untrack(() => refresh.dataRevision));
    },
  };
}

/**
 * Watches `refresh.dataRevision` for subsequent changes after mount and runs `onChange` untracked.
 * Optionally also subscribes to `refresh.onRefreshComplete` with automatic Svelte `$effect` cleanup.
 * Call `sync()` after triggering `refresh.invalidateData()` yourself if you already reloaded locally.
 */
export function watchDataRevision(
  onChange: (trigger: DataRevisionTrigger) => void,
  options?: WatchDataRevisionOptions,
): { sync: () => void } {
  const watcher = createDataRevisionWatcher(onChange, options);
  $effect(watcher.onRevisionEffect);
  if (watcher.onRefreshEffect) {
    $effect(watcher.onRefreshEffect);
  }
  return { sync: watcher.sync };
}
