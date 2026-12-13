import { api, ApiError } from '../api/client';
import type { Feed, FeedType, UpdateFeedRequest } from '../api/types';
import { clampPlaybackSpeed, clampTrimSeconds } from '../utils/playbackTrim';
import { toast } from './toast.svelte';

export interface FeedPlaybackPref {
  id: string;
  title: string | null;
  feed_type: FeedType;
  custom_playback_speed: number | null;
  skip_intro_secs: number;
  skip_ending_secs: number;
  skip_silence: boolean | null;
}

export interface UpdatePodcastPlaybackPrefsPatch {
  custom_playback_speed?: number | null;
  skip_intro_secs?: number;
  skip_ending_secs?: number;
}

function toFeedPlaybackPref(feed: Feed): FeedPlaybackPref {
  const speed =
    typeof feed.custom_playback_speed === 'number' && Number.isFinite(feed.custom_playback_speed)
      ? clampPlaybackSpeed(feed.custom_playback_speed)
      : null;
  return {
    id: feed.id,
    title: feed.title ?? null,
    feed_type: feed.feed_type,
    custom_playback_speed: speed,
    skip_intro_secs: clampTrimSeconds(feed.skip_intro_secs ?? 0),
    skip_ending_secs: clampTrimSeconds(feed.skip_ending_secs ?? 0),
    skip_silence: typeof feed.skip_silence === 'boolean' ? feed.skip_silence : null,
  };
}

class FeedPrefsStore {
  byId = $state<Record<string, FeedPlaybackPref>>({});
  loading = $state(false);
  loaded = $state(false);
  error = $state<string | null>(null);

  #inFlightLoad: Promise<void> | null = null;
  #loadGen = 0;
  #feedPatchGen = new Map<string, number>();

  get(feedId: string | null | undefined): FeedPlaybackPref | null {
    if (!feedId) return null;
    return this.byId[feedId] ?? null;
  }

  syncFromFeeds(feeds: readonly Feed[]): void {
    this.#loadGen += 1;
    this.#inFlightLoad = null;
    const next: Record<string, FeedPlaybackPref> = {};
    for (const f of feeds) {
      next[f.id] = toFeedPlaybackPref(f);
    }
    this.byId = next;
    this.loading = false;
    this.loaded = true;
    this.error = null;
  }

  syncSingleFeed(feed: Feed): void {
    this.byId = {
      ...this.byId,
      [feed.id]: toFeedPlaybackPref(feed),
    };
  }

  async ensureLoaded(): Promise<void> {
    return this.load(false);
  }

  async load(force = false): Promise<void> {
    if (this.loaded && !force) return;
    if (this.#inFlightLoad && !force) {
      return this.#inFlightLoad;
    }

    const myLoadGen = ++this.#loadGen;
    const snapFeedPatchGen = new Map(this.#feedPatchGen);
    this.loading = true;
    this.error = null;

    const run = (async () => {
      try {
        const res = await api.get<{ feeds: Feed[] }>('/api/v1/feeds');
        if (myLoadGen !== this.#loadGen) {
          return;
        }
        const next: Record<string, FeedPlaybackPref> = {};
        for (const f of res.feeds ?? []) {
          const prevGen = snapFeedPatchGen.get(f.id) ?? 0;
          const currGen = this.#feedPatchGen.get(f.id) ?? 0;
          const existing = this.byId[f.id];
          if (currGen !== prevGen && existing) {
            next[f.id] = existing;
          } else {
            next[f.id] = toFeedPlaybackPref(f);
          }
        }
        this.byId = next;
        this.loaded = true;
        this.error = null;
      } catch (err) {
        if (myLoadGen !== this.#loadGen) {
          return;
        }
        this.error = err instanceof ApiError ? err.message : 'Unable to load feed preferences.';
      } finally {
        if (myLoadGen === this.#loadGen) {
          this.loading = false;
          this.#inFlightLoad = null;
        }
      }
    })();

    this.#inFlightLoad = run;
    return run;
  }

  async updatePodcastPlaybackPrefs(
    feedId: string,
    patch: UpdatePodcastPlaybackPrefsPatch,
  ): Promise<Feed | null> {
    if (!feedId) return null;

    const payload: UpdateFeedRequest = {};
    if (patch.custom_playback_speed !== undefined) {
      payload.custom_playback_speed =
        patch.custom_playback_speed === null
          ? null
          : clampPlaybackSpeed(patch.custom_playback_speed);
    }
    if (patch.skip_intro_secs !== undefined) {
      payload.skip_intro_secs = clampTrimSeconds(patch.skip_intro_secs);
    }
    if (patch.skip_ending_secs !== undefined) {
      payload.skip_ending_secs = clampTrimSeconds(patch.skip_ending_secs);
    }

    const prevEntry = this.byId[feedId];
    const myFeedGen = (this.#feedPatchGen.get(feedId) ?? 0) + 1;
    this.#feedPatchGen.set(feedId, myFeedGen);

    // Optimistic local update for immediate player responsiveness
    if (prevEntry) {
      this.byId = {
        ...this.byId,
        [feedId]: {
          ...prevEntry,
          ...(payload.custom_playback_speed !== undefined
            ? { custom_playback_speed: payload.custom_playback_speed }
            : {}),
          ...(payload.skip_intro_secs !== undefined
            ? { skip_intro_secs: payload.skip_intro_secs }
            : {}),
          ...(payload.skip_ending_secs !== undefined
            ? { skip_ending_secs: payload.skip_ending_secs }
            : {}),
        },
      };
    }

    try {
      const updated = await api.patch<Feed>(
        `/api/v1/feeds/${encodeURIComponent(feedId)}`,
        payload,
      );
      if (this.#feedPatchGen.get(feedId) === myFeedGen) {
        this.byId = {
          ...this.byId,
          [updated.id]: toFeedPlaybackPref(updated),
        };
      }
      return updated;
    } catch (err) {
      if (this.#feedPatchGen.get(feedId) === myFeedGen) {
        if (prevEntry) {
          this.byId = { ...this.byId, [feedId]: prevEntry };
        }
      } else {
        void this.load(true);
      }
      toast.show(
        err instanceof ApiError ? err.message : 'Unable to save podcast playback settings.',
        { isError: true },
      );
      return null;
    }
  }

  reset(): void {
    this.#loadGen += 1;
    this.#inFlightLoad = null;
    this.#feedPatchGen.clear();
    this.byId = {};
    this.loading = false;
    this.loaded = false;
    this.error = null;
  }
}

export const feedPrefs = new FeedPrefsStore();
