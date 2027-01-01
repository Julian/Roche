import { apiErrorMessage } from '../api/client';
import type { FeedBackfillResponse } from '../api/types';
import { toast } from '../stores/toast.svelte';
import { backfillYouTubeFeed, formatBackfillToast, type FeedBackfillCursor } from './video';

export interface FeedBackfillFingerprint {
  url?: string | null;
  includeShorts?: boolean | null;
}

export interface BackfillSuccessResult {
  toastMessage?: string;
}

export interface BackfillRunOptions {
  silent?: boolean;
  maxPages?: number;
  feedUrl?: string | null;
  includeShorts?: boolean | null;
  onSuccess?: (
    response: FeedBackfillResponse,
    addedToFeed: number,
  ) => void | BackfillSuccessResult | Promise<void | BackfillSuccessResult>;
  onError?: (message: string) => void;
}

/**
 * Shared Svelte 5 rune controller tracking per-feed YouTube backfill cursors and busy sets.
 */
export class YouTubeBackfillController {
  cursors = $state<Record<string, FeedBackfillCursor>>({});
  busyIds = $state<Set<string>>(new Set());
  #resetGeneration = 0;
  #feedGenerations = new Map<string, number>();
  #nextRunToken = 0;
  #activeRuns = new Map<string, number>();

  cursorFor(feedId: string, fingerprint?: FeedBackfillFingerprint): FeedBackfillCursor | null {
    const cursor = this.cursors[feedId] ?? null;
    if (!cursor) return null;
    if (fingerprint) {
      if (fingerprint.url != null && cursor.feedUrl != null && cursor.feedUrl !== fingerprint.url) {
        return null;
      }
      if (
        fingerprint.includeShorts != null &&
        cursor.includeShorts != null &&
        cursor.includeShorts !== fingerprint.includeShorts
      ) {
        return null;
      }
    }
    return cursor;
  }

  isBusy(feedId: string): boolean {
    return this.busyIds.has(feedId);
  }

  clearFeed(feedId: string): void {
    this.#feedGenerations.set(feedId, (this.#feedGenerations.get(feedId) ?? 0) + 1);
    this.#activeRuns.delete(feedId);
    if (this.busyIds.has(feedId)) {
      const nextBusy = new Set(this.busyIds);
      nextBusy.delete(feedId);
      this.busyIds = nextBusy;
    }
    if (!(feedId in this.cursors)) return;
    const next = { ...this.cursors };
    delete next[feedId];
    this.cursors = next;
  }

  reset(): void {
    this.#resetGeneration += 1;
    this.#feedGenerations.clear();
    this.#activeRuns.clear();
    this.cursors = {};
    this.busyIds = new Set();
  }

  markAutoPaused(feedId: string): void {
    const prev = this.cursors[feedId];
    if (!prev) return;
    this.cursors = {
      ...this.cursors,
      [feedId]: {
        ...prev,
        consecutiveZeroInserts: Math.max(1, prev.consecutiveZeroInserts ?? 0),
      },
    };
  }

  async backfill(
    feedId: string,
    options: BackfillRunOptions = {},
  ): Promise<FeedBackfillResponse | null> {
    if (this.busyIds.has(feedId)) return null;
    const silent = Boolean(options.silent);
    const startResetGen = this.#resetGeneration;
    const startFeedGen = this.#feedGenerations.get(feedId) ?? 0;
    const runToken = ++this.#nextRunToken;
    this.#activeRuns.set(feedId, runToken);
    const isStale = (): boolean =>
      this.#resetGeneration !== startResetGen ||
      (this.#feedGenerations.get(feedId) ?? 0) !== startFeedGen ||
      this.#activeRuns.get(feedId) !== runToken;

    const fingerprint: FeedBackfillFingerprint | undefined =
      options.feedUrl !== undefined || options.includeShorts !== undefined
        ? { url: options.feedUrl, includeShorts: options.includeShorts }
        : undefined;
    const initialCursor = this.cursorFor(feedId, fingerprint);

    this.busyIds = new Set([...this.busyIds, feedId]);
    try {
      const { response, nextCursor } = await backfillYouTubeFeed(feedId, initialCursor, {
        maxPages: options.maxPages,
        feedUrl: options.feedUrl,
        includeShorts: options.includeShorts,
      });
      if (isStale()) return null;

      this.cursors = {
        ...this.cursors,
        [feedId]: nextCursor,
      };
      const addedToFeed = response.inserted + (response.linked ?? 0);
      let customToast: string | undefined;
      if (options.onSuccess) {
        const hookOutcome = await options.onSuccess(response, addedToFeed);
        if (isStale()) return null;
        customToast = hookOutcome?.toastMessage;
      }
      if (!silent) {
        toast.show(customToast ?? formatBackfillToast(response));
      }
      return response;
    } catch (err) {
      if (isStale()) return null;
      const prev = this.cursorFor(feedId, fingerprint);
      this.cursors = {
        ...this.cursors,
        [feedId]: {
          continuation: prev?.continuation ?? null,
          apiKey: prev?.apiKey ?? null,
          clientVersion: prev?.clientVersion ?? null,
          oldestPublishedAt: prev?.oldestPublishedAt ?? null,
          hasMore: prev?.hasMore ?? true,
          loadedOnce: prev?.loadedOnce ?? false,
          failed: true,
          consecutiveZeroInserts: prev?.consecutiveZeroInserts ?? 0,
          feedUrl: options.feedUrl ?? prev?.feedUrl ?? null,
          includeShorts: options.includeShorts ?? prev?.includeShorts ?? null,
        },
      };
      const message = apiErrorMessage(err, 'Unable to load older videos.');
      if (options.onError) {
        options.onError(message);
      } else {
        toast.show(message, { isError: true });
      }
      return null;
    } finally {
      if (this.#activeRuns.get(feedId) === runToken) {
        this.#activeRuns.delete(feedId);
        if (this.busyIds.has(feedId)) {
          const next = new Set(this.busyIds);
          next.delete(feedId);
          this.busyIds = next;
        }
      }
    }
  }
}

/**
 * Session-scoped singleton shared between `HomePage` and `FeedsPage` so navigating to a video
 * and returning Back to the channel stream preserves the active continuation cursor.
 */
export const sharedYouTubeBackfill = new YouTubeBackfillController();
