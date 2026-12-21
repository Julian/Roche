import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { Feed, FeedType, UpdateFeedRequest, VolumeBoost } from '../api/types';
import { clampPlaybackSpeed, clampTrimSeconds } from '../utils/playbackTrim';
import { normalizeVolumeBoost } from '../utils/podcastSettings';
import { toast } from './toast.svelte';

export interface FeedPlaybackPref {
  id: string;
  title: string | null;
  feed_type: FeedType;
  custom_playback_speed: number | null;
  skip_intro_secs: number;
  skip_ending_secs: number;
  skip_silence: boolean | null;
  volume_boost: VolumeBoost | null;
}

export interface UpdatePodcastPlaybackPrefsPatch {
  custom_playback_speed?: number | null;
  skip_intro_secs?: number;
  skip_ending_secs?: number;
  volume_boost?: VolumeBoost | null;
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
    volume_boost: normalizeVolumeBoost(feed.volume_boost),
  };
}

class FeedPrefsStore {
  byId = $state<Record<string, FeedPlaybackPref>>({});
  loaded = $state(false);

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
    this.loaded = true;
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

    const run = (async () => {
      try {
        const res = await endpoints.feeds.list();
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
      } catch {
        // Ignore transient background preference fetch errors; callers retry on demand.
      } finally {
        if (myLoadGen === this.#loadGen) {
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
    if (patch.volume_boost !== undefined) {
      payload.volume_boost =
        patch.volume_boost === null ? null : normalizeVolumeBoost(patch.volume_boost);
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
          ...(payload.volume_boost !== undefined ? { volume_boost: payload.volume_boost } : {}),
        },
      };
    }

    try {
      const updated = await endpoints.feeds.update(feedId, payload);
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
    this.loaded = false;
  }
}

export const feedPrefs = new FeedPrefsStore();
