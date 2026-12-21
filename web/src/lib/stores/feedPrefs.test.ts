import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from '../api/client';
import type { Feed } from '../api/types';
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
    const p2 = feedPrefs.ensureLoaded();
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
      id: 'pod-1',
      title: 'Show pod-1',
      feed_type: 'podcast',
      custom_playback_speed: 1.5,
      skip_intro_secs: 30,
      skip_ending_secs: 15,
      skip_silence: true,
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
});
