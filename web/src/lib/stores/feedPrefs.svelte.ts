import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import { clearInFlightFeedsList, fetchFeedsList } from '../api/feedsLoader';
import type { Feed, UpdateFeedRequest, VolumeBoost } from '../api/types';
import { clampPlaybackSpeed, clampTrimSeconds } from '../utils/playbackTrim';
import { normalizeVolumeBoost } from '../utils/podcastSettings';
import { toast } from './toast.svelte';

export interface FeedPlaybackPref {
  custom_playback_speed: number | null;
  skip_intro_secs: number;
  skip_ending_secs: number;
  volume_boost: VolumeBoost | null;
}

export interface UpdatePodcastPlaybackPrefsPatch {
  custom_playback_speed?: number | null;
  skip_intro_secs?: number;
  skip_ending_secs?: number;
  volume_boost?: VolumeBoost | null;
}

export interface FeedPrefsSyncSnapshot {
  readonly loadGen: number;
  readonly feedPatchGen: ReadonlyMap<string, number>;
}

function toFeedPlaybackPref(feed: Feed): FeedPlaybackPref {
  const speed =
    typeof feed.custom_playback_speed === 'number' && Number.isFinite(feed.custom_playback_speed)
      ? clampPlaybackSpeed(feed.custom_playback_speed)
      : null;
  return {
    custom_playback_speed: speed,
    skip_intro_secs: clampTrimSeconds(feed.skip_intro_secs ?? 0),
    skip_ending_secs: clampTrimSeconds(feed.skip_ending_secs ?? 0),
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

  #mergeFeeds(
    feeds: readonly Feed[],
    snapFeedPatchGen?: ReadonlyMap<string, number>,
  ): Record<string, FeedPlaybackPref> {
    const next: Record<string, FeedPlaybackPref> = {};
    for (const f of feeds) {
      if (snapFeedPatchGen) {
        const prevGen = snapFeedPatchGen.get(f.id) ?? 0;
        const currGen = this.#feedPatchGen.get(f.id) ?? 0;
        const existing = this.byId[f.id];
        if (currGen !== prevGen && existing) {
          next[f.id] = existing;
          continue;
        }
      }
      next[f.id] = toFeedPlaybackPref(f);
    }
    return next;
  }

  captureSyncSnapshot(): FeedPrefsSyncSnapshot {
    return {
      loadGen: this.#loadGen,
      feedPatchGen: new Map(this.#feedPatchGen),
    };
  }

  syncFromFeeds(feeds: readonly Feed[], snapshot?: FeedPrefsSyncSnapshot): void {
    if (snapshot && snapshot.loadGen !== this.#loadGen) {
      return;
    }
    this.#loadGen += 1;
    this.#inFlightLoad = null;
    this.byId = this.#mergeFeeds(feeds, snapshot?.feedPatchGen);
    this.loaded = true;
  }

  syncSingleFeed(feed: Feed): void {
    this.#feedPatchGen.set(feed.id, (this.#feedPatchGen.get(feed.id) ?? 0) + 1);
    this.byId = {
      ...this.byId,
      [feed.id]: toFeedPlaybackPref(feed),
    };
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
        const res = await fetchFeedsList({ force });
        if (myLoadGen !== this.#loadGen) {
          return;
        }
        this.byId = this.#mergeFeeds(res.feeds ?? [], snapFeedPatchGen);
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
    clearInFlightFeedsList();
    this.byId = {};
    this.loaded = false;
  }
}

export const feedPrefs = new FeedPrefsStore();
