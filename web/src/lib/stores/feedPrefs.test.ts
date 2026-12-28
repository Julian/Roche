import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import { fetchFeedsList } from '../api/feedsLoader';
import type { Feed, FeedsListResponse } from '../api/types';
import { feedPrefs } from './feedPrefs.svelte';
import { toast } from './toast.svelte';

function makePodcastFeed(id: string, overrides: Partial<Feed> = {}): Feed {
  return {
    id,
    feed_type: 'podcast',
    title: `Show ${id}`,
    url: `https://podcast.example/${id}.xml`,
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
    ...overrides,
  };
}

describe('FeedPrefsStore', () => {
  beforeEach(() => {
    feedPrefs.reset();
    toast.items = [];
  });

  afterEach(() => {
    feedPrefs.reset();
    toast.items = [];
    vi.restoreAllMocks();
  });

  it('deduplicates concurrent loads and caches per-feed playback preferences', async () => {
    let resolveFeeds: ((val: { feeds: Feed[] }) => void) | null = null;
    const getSpy = vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<{ feeds: Feed[] }>((resolve) => {
          resolveFeeds = resolve;
        }),
    );

    const p1 = feedPrefs.load();
    const p2 = feedPrefs.load();
    expect(getSpy).toHaveBeenCalledTimes(1);

    resolveFeeds!({
      feeds: [
        makePodcastFeed('pod-1', {
          custom_playback_speed: 1.5,
          skip_intro_secs: 30,
          skip_ending_secs: 15,
          skip_silence: true,
          volume_boost: 'medium_boost',
        }),
      ],
    });
    await Promise.all([p1, p2]);

    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-1')).toEqual({
      custom_playback_speed: 1.5,
      skip_intro_secs: 30,
      skip_ending_secs: 15,
      volume_boost: 'medium_boost',
    });
    expect(feedPrefs.get('missing')).toBeNull();
  });

  it('syncs from FeedsPage without refetching and resets cleanly on logout', () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('pod-a', { custom_playback_speed: 1.75, skip_intro_secs: 45 }),
    ]);
    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-a')?.custom_playback_speed).toBe(1.75);
    expect(feedPrefs.get('pod-a')?.skip_intro_secs).toBe(45);

    feedPrefs.reset();
    expect(feedPrefs.loaded).toBe(false);
    expect(feedPrefs.get('pod-a')).toBeNull();
  });

  it('sends minimal partial PATCH distinguishing omitted vs explicit null and rolls back on error', async () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('pod-1', {
        custom_playback_speed: 1.5,
        skip_intro_secs: 20,
        skip_ending_secs: 10,
      }),
    ]);

    const patchSpy = vi
      .spyOn(api, 'patch')
      .mockResolvedValueOnce(
        makePodcastFeed('pod-1', {
          custom_playback_speed: 1.5,
          skip_intro_secs: 45,
          skip_ending_secs: 10,
        }),
      )
      .mockResolvedValueOnce(
        makePodcastFeed('pod-1', {
          custom_playback_speed: null,
          skip_intro_secs: 45,
          skip_ending_secs: 10,
        }),
      )
      .mockRejectedValueOnce(new ApiError({ status: 500, message: 'Save failed' }));

    // Partial update: only skip_intro_secs sent (custom_playback_speed omitted)
    await feedPrefs.updatePodcastPlaybackPrefs('pod-1', { skip_intro_secs: 45 });
    expect(patchSpy).toHaveBeenNthCalledWith(1, '/api/v1/feeds/pod-1', {
      skip_intro_secs: 45,
    });
    expect(feedPrefs.get('pod-1')?.skip_intro_secs).toBe(45);
    expect(feedPrefs.get('pod-1')?.custom_playback_speed).toBe(1.5);

    // Explicit null clears custom_playback_speed
    await feedPrefs.updatePodcastPlaybackPrefs('pod-1', { custom_playback_speed: null });
    expect(patchSpy).toHaveBeenNthCalledWith(2, '/api/v1/feeds/pod-1', {
      custom_playback_speed: null,
    });
    expect(feedPrefs.get('pod-1')?.custom_playback_speed).toBeNull();

    // Error rolls back optimistic update and shows error toast
    const failed = await feedPrefs.updatePodcastPlaybackPrefs('pod-1', { skip_ending_secs: 90 });
    expect(failed).toBeNull();
    expect(feedPrefs.get('pod-1')?.skip_ending_secs).toBe(10);
    expect(toast.items.at(-1)?.isError).toBe(true);
  });

  it('updates volume_boost optimistically and clears back to null explicitly', async () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('pod-vb', { volume_boost: null })]);
    const patchSpy = vi
      .spyOn(api, 'patch')
      .mockResolvedValueOnce(makePodcastFeed('pod-vb', { volume_boost: 'light_reduction' }))
      .mockResolvedValueOnce(makePodcastFeed('pod-vb', { volume_boost: null }));

    await feedPrefs.updatePodcastPlaybackPrefs('pod-vb', { volume_boost: 'light_reduction' });
    expect(patchSpy).toHaveBeenNthCalledWith(1, '/api/v1/feeds/pod-vb', {
      volume_boost: 'light_reduction',
    });
    expect(feedPrefs.get('pod-vb')?.volume_boost).toBe('light_reduction');

    await feedPrefs.updatePodcastPlaybackPrefs('pod-vb', { volume_boost: null });
    expect(patchSpy).toHaveBeenNthCalledWith(2, '/api/v1/feeds/pod-vb', {
      volume_boost: null,
    });
    expect(feedPrefs.get('pod-vb')?.volume_boost).toBeNull();
  });

  it('completes cold-start load() even when syncSingleFeed and updatePodcastPlaybackPrefs run mid-flight', async () => {
    let resolveLoad: ((val: { feeds: Feed[] }) => void) | null = null;
    vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<{ feeds: Feed[] }>((resolve) => {
          resolveLoad = resolve;
        }),
    );
    vi.spyOn(api, 'patch').mockResolvedValueOnce(
      makePodcastFeed('pod-1', { custom_playback_speed: 2.0, skip_intro_secs: 60 }),
    );

    // Start cold-start load()
    const loadPromise = feedPrefs.load();

    // ReaderPage calls syncSingleFeed while load() is in flight
    feedPrefs.syncSingleFeed(makePodcastFeed('pod-1', { custom_playback_speed: 1.25 }));

    // User also edits pod-1 while load() is still in flight
    await feedPrefs.updatePodcastPlaybackPrefs('pod-1', {
      custom_playback_speed: 2.0,
      skip_intro_secs: 60,
    });

    // Now cold-start load() resolves with stale pod-1 (1.0x) plus pod-2 (1.5x)
    resolveLoad!({
      feeds: [
        makePodcastFeed('pod-1', { custom_playback_speed: 1.0, skip_intro_secs: 0 }),
        makePodcastFeed('pod-2', { custom_playback_speed: 1.5, skip_ending_secs: 25 }),
      ],
    });
    await loadPromise;

    // load() must complete with loaded === true, populate pod-2, AND preserve newer pod-1 patch
    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-2')?.custom_playback_speed).toBe(1.5);
    expect(feedPrefs.get('pod-2')?.skip_ending_secs).toBe(25);
    expect(feedPrefs.get('pod-1')?.custom_playback_speed).toBe(2.0);
    expect(feedPrefs.get('pod-1')?.skip_intro_secs).toBe(60);
  });

  it('coalesces with concurrent route fetchFeedsList({ signal }) and survives route abort', async () => {
    let resolveFeeds: ((val: FeedsListResponse) => void) | null = null;
    const getSpy = vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<FeedsListResponse>((resolve) => {
          resolveFeeds = resolve;
        }),
    );

    const routeController = new AbortController();
    const routePromise = fetchFeedsList({ signal: routeController.signal });
    const prefsPromise = feedPrefs.load();

    // Shared coalescer ensures only one GET /api/v1/feeds request is issued.
    expect(getSpy).toHaveBeenCalledTimes(1);

    // Aborting the route (e.g. navigating away) must reject only the route caller.
    routeController.abort();
    await expect(routePromise).rejects.toMatchObject({ name: 'AbortError' });

    resolveFeeds!({
      feeds: [makePodcastFeed('pod-shared', { custom_playback_speed: 1.75, skip_intro_secs: 15 })],
      title_plain: {},
      favicon_candidates: {},
    });
    await prefsPromise;

    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-shared')).toEqual({
      custom_playback_speed: 1.75,
      skip_intro_secs: 15,
      skip_ending_secs: 0,
      volume_boost: null,
    });
  });

  it('preserves concurrent updatePodcastPlaybackPrefs patches when an in-flight route syncFromFeeds resolves', async () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('pod-1', {
        custom_playback_speed: 1.0,
        skip_intro_secs: 0,
        volume_boost: null,
      }),
    ]);

    // Route starts fetching feeds and captures snapshot before user edits playback settings
    const routeSnap = feedPrefs.captureSyncSnapshot();

    vi.spyOn(api, 'patch').mockResolvedValueOnce(
      makePodcastFeed('pod-1', {
        custom_playback_speed: 2.0,
        skip_intro_secs: 45,
        volume_boost: 'medium_boost',
      }),
    );

    await feedPrefs.updatePodcastPlaybackPrefs('pod-1', {
      custom_playback_speed: 2.0,
      skip_intro_secs: 45,
      volume_boost: 'medium_boost',
    });

    // Older route fetch now settles with stale pod-1 values plus newly discovered pod-2
    feedPrefs.syncFromFeeds(
      [
        makePodcastFeed('pod-1', {
          custom_playback_speed: 1.0,
          skip_intro_secs: 0,
          volume_boost: null,
        }),
        makePodcastFeed('pod-2', {
          custom_playback_speed: 1.5,
          skip_ending_secs: 20,
        }),
      ],
      routeSnap,
    );

    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-1')).toEqual({
      custom_playback_speed: 2.0,
      skip_intro_secs: 45,
      skip_ending_secs: 0,
      volume_boost: 'medium_boost',
    });
    expect(feedPrefs.get('pod-2')).toEqual({
      custom_playback_speed: 1.5,
      skip_intro_secs: 0,
      skip_ending_secs: 20,
      volume_boost: null,
    });
  });

  it('ignores stale syncFromFeeds snapshots superseded by feedPrefs.load(true) or reset()', async () => {
    let resolveForced: ((val: FeedsListResponse) => void) | null = null;
    vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<FeedsListResponse>((resolve) => {
          resolveForced = resolve;
        }),
    );

    // 1. Route starts an earlier fetch before a newer feedPrefs.load(true) begins
    const olderSnapWhileInFlight = feedPrefs.captureSyncSnapshot();
    const forcedLoad = feedPrefs.load(true);

    // Older route response arrives while load(true) is still in flight: must NOT overwrite or cancel load(true)
    feedPrefs.syncFromFeeds(
      [makePodcastFeed('pod-1', { custom_playback_speed: 1.0 })],
      olderSnapWhileInFlight,
    );
    expect(feedPrefs.loaded).toBe(false);
    expect(feedPrefs.get('pod-1')).toBeNull();

    // Newer forced load finishes and applies fresh server state
    resolveForced!({
      feeds: [makePodcastFeed('pod-1', { custom_playback_speed: 1.75 })],
      title_plain: {},
      favicon_candidates: {},
    });
    await forcedLoad;
    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-1')?.custom_playback_speed).toBe(1.75);

    // 2. Older route response arriving AFTER load(true) already completed must NOT overwrite it
    feedPrefs.syncFromFeeds(
      [makePodcastFeed('pod-1', { custom_playback_speed: 0.75 })],
      olderSnapWhileInFlight,
    );
    expect(feedPrefs.get('pod-1')?.custom_playback_speed).toBe(1.75);

    // 3. Pre-logout route response arriving AFTER reset() must NOT repopulate feedPrefs
    const preResetSnap = feedPrefs.captureSyncSnapshot();
    feedPrefs.reset();
    feedPrefs.syncFromFeeds(
      [makePodcastFeed('pod-1', { custom_playback_speed: 1.25 })],
      preResetSnap,
    );
    expect(feedPrefs.loaded).toBe(false);
    expect(feedPrefs.get('pod-1')).toBeNull();
  });

  it('coalesces HomePage cold mount + App feedPrefs.load() into 1 request regardless of start order', async () => {
    // Order 1: HomePage mounts first (captures snapshot + fetchFeedsList), then App calls feedPrefs.load()
    let resolveFirst: ((val: FeedsListResponse) => void) | null = null;
    const getSpy = vi.spyOn(api, 'get').mockImplementationOnce(
      () =>
        new Promise<FeedsListResponse>((resolve) => {
          resolveFirst = resolve;
        }),
    );

    const routeSnap1 = feedPrefs.captureSyncSnapshot();
    const routeFetch1 = fetchFeedsList({ signal: new AbortController().signal, force: false });
    const appLoad1 = feedPrefs.load();
    expect(getSpy).toHaveBeenCalledTimes(1);

    resolveFirst!({
      feeds: [makePodcastFeed('pod-order-1', { custom_playback_speed: 1.5 })],
      title_plain: {},
      favicon_candidates: {},
    });
    const [routeRes1] = await Promise.all([routeFetch1, appLoad1]);
    feedPrefs.syncFromFeeds(routeRes1.feeds, routeSnap1);
    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-order-1')?.custom_playback_speed).toBe(1.5);

    // Order 2: App calls feedPrefs.load() first (e.g. login redirect), then HomePage mounts
    feedPrefs.reset();
    let resolveSecond: ((val: FeedsListResponse) => void) | null = null;
    getSpy.mockImplementationOnce(
      () =>
        new Promise<FeedsListResponse>((resolve) => {
          resolveSecond = resolve;
        }),
    );

    const appLoad2 = feedPrefs.load();
    const routeSnap2 = feedPrefs.captureSyncSnapshot();
    const routeFetch2 = fetchFeedsList({ signal: new AbortController().signal, force: false });
    expect(getSpy).toHaveBeenCalledTimes(2);

    resolveSecond!({
      feeds: [makePodcastFeed('pod-order-2', { custom_playback_speed: 1.75 })],
      title_plain: {},
      favicon_candidates: {},
    });
    const [routeRes2] = await Promise.all([routeFetch2, appLoad2]);
    feedPrefs.syncFromFeeds(routeRes2.feeds, routeSnap2);
    expect(feedPrefs.loaded).toBe(true);
    expect(feedPrefs.get('pod-order-2')?.custom_playback_speed).toBe(1.75);
  });
});
