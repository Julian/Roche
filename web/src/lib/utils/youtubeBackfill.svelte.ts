import { ApiError } from '../api/client';
import type { FeedBackfillResponse } from '../api/types';
import { toast } from '../stores/toast.svelte';
import {
  backfillYouTubeFeed,
  formatBackfillToast,
  type FeedBackfillCursor,
} from './video';

export interface BackfillRunOptions {
  silent?: boolean;
  onSuccess?: (response: FeedBackfillResponse, addedToFeed: number) => void | Promise<void>;
}

/**
 * Shared Svelte 5 rune controller tracking per-feed YouTube backfill cursors and busy sets.
 */
export class YouTubeBackfillController {
  cursors = $state<Record<string, FeedBackfillCursor>>({});
  busyIds = $state<Set<string>>(new Set());

  cursorFor(feedId: string): FeedBackfillCursor | null {
    return this.cursors[feedId] ?? null;
  }

  isBusy(feedId: string): boolean {
    return this.busyIds.has(feedId);
  }

  clearFeed(feedId: string): void {
    if (!(feedId in this.cursors)) return;
    const next = { ...this.cursors };
    delete next[feedId];
    this.cursors = next;
  }

  async backfill(
    feedId: string,
    options: BackfillRunOptions = {},
  ): Promise<FeedBackfillResponse | null> {
    if (this.busyIds.has(feedId)) return null;
    const silent = Boolean(options.silent);
    this.busyIds = new Set([...this.busyIds, feedId]);
    try {
      const { response, nextCursor } = await backfillYouTubeFeed(
        feedId,
        this.cursors[feedId] ?? null,
      );
      this.cursors = {
        ...this.cursors,
        [feedId]: nextCursor,
      };
      if (!silent) {
        toast.show(formatBackfillToast(response));
      }
      const addedToFeed = response.inserted + (response.linked ?? 0);
      await options.onSuccess?.(response, addedToFeed);
      return response;
    } catch (err) {
      const prev = this.cursors[feedId];
      this.cursors = {
        ...this.cursors,
        [feedId]: {
          continuation: prev?.continuation ?? null,
          apiKey: prev?.apiKey ?? null,
          clientVersion: prev?.clientVersion ?? null,
          hasMore: prev?.hasMore ?? true,
          loadedOnce: prev?.loadedOnce ?? false,
          failed: true,
          consecutiveZeroInserts: prev?.consecutiveZeroInserts ?? 0,
        },
      };
      toast.show(err instanceof ApiError ? err.message : 'Unable to load older videos.', {
        isError: true,
      });
      return null;
    } finally {
      const next = new Set(this.busyIds);
      next.delete(feedId);
      this.busyIds = next;
    }
  }
}
