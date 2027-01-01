import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, api } from '../api/client';
import type { AudioQueueResponse, Feed, Item } from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { router } from '../router.svelte';
import { audioQueue } from './audioQueue.svelte';
import { auth } from './auth.svelte';
import { feedPrefs } from './feedPrefs.svelte';
import { player } from './player.svelte';
import { STORAGE_KEY } from './player/storage';
import { toast } from './toast.svelte';

function makePodcastFeed(id: string, overrides: Partial<Feed> = {}): Feed {
  return {
    id,
    feed_type: 'podcast',
    title: `Podcast ${id}`,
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

function makeQueuedEpisode(id: string, title: string, duration = 1200): Item {
  return {
    id,
    entry_kind: 'podcast_episode',
    feed_id: 'feed-1',
    feed_url: 'https://podcast.example/feed.xml',
    feed_title: 'Podcast Show',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    url: `https://podcast.example/${id}`,
    title,
    author: 'Host',
    summary: null,
    content_html: null,
    content_type: 'audio',
    published_at: '2026-05-01T10:00:00Z',
    thumbnail_url: null,
    audio_url: `https://cdn.example/${id}.mp3`,
    duration,
    status: 'unread',
    inbox_state: 'unread',
    is_favorite: false,
    is_finished: false,
    in_want_to_read: false,
    read_progress: 0,
    read_at: null,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
    created_at: '2026-05-01T10:00:00Z',
  };
}

function queueRes(items: Item[]): AudioQueueResponse {
  const total = items.reduce((s, i) => s + (i.duration ?? 0), 0);
  return {
    items,
    remaining_duration_secs: total,
  };
}

interface MockAudio {
  src: string;
  currentTime: number;
  duration: number;
  paused: boolean;
  playbackRate: number;
  volume: number;
  readyState: number;
  play: ReturnType<typeof vi.fn<() => Promise<void>>>;
  pause: ReturnType<typeof vi.fn<() => void>>;
  removeAttribute: ReturnType<typeof vi.fn<(name: string) => void>>;
  load: ReturnType<typeof vi.fn<() => void>>;
}

function createMockAudio(duration = 1800, readyState = 0): MockAudio {
  let resolvedSrc = '';
  const mock: MockAudio = {
    get src() {
      return resolvedSrc;
    },
    set src(val: string) {
      resolvedSrc = val ? new URL(val, 'https://roche.example').href : '';
    },
    currentTime: 0,
    duration,
    paused: true,
    playbackRate: 1,
    volume: 1,
    readyState,
    play: vi.fn(() => {
      mock.paused = false;
      return Promise.resolve();
    }),
    pause: vi.fn(() => {
      mock.paused = true;
    }),
    removeAttribute: vi.fn(() => {
      resolvedSrc = '';
    }),
    load: vi.fn(),
  };
  return mock;
}

describe('AudioPlayerStore chapter seek via playOrToggle(startTimeSeconds)', () => {
  beforeEach(() => {
    vi.spyOn(api, 'patch').mockResolvedValue(undefined);
    if (typeof window === 'undefined') {
      vi.stubGlobal('window', { location: { origin: 'https://roche.example' } });
    }
  });

  afterEach(() => {
    chromecast.isConnected = false;
    chromecast.duration = 0;
    player.close();
    player.bindAudioElement(null);
    player.setSpeed(1, { rememberForPodcast: false });
    audioQueue.reset();
    feedPrefs.reset();
    toast.items = [];
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('starts an unloaded episode at the exact chapter startTimeSeconds instead of saved progress', () => {
    const audio = createMockAudio(1800, 0);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playOrToggle({
      itemId: 'ep-chapters-1',
      title: 'Chaptered Episode',
      feed: 'Tech Podcast',
      audioUrl: 'https://cdn.example/ep1.mp3',
      progress: 0.5,
      durationSeconds: 1800,
      startTimeSeconds: 754,
    });

    expect(player.track?.itemId).toBe('ep-chapters-1');
    expect(player.track?.currentTime).toBe(754);
    expect(audio.play).toHaveBeenCalledTimes(1);

    // Once metadata loads, pending seek applies cleanly to the <audio> element
    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(754);
    expect(player.track?.currentTime).toBe(754);
  });

  it('allows starting an unloaded episode at chapter 0 (0s) without jumping to saved progress', () => {
    const audio = createMockAudio(1200, 0);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playOrToggle({
      itemId: 'ep-chapters-zero',
      title: 'Zero Start Episode',
      progress: 0.4,
      durationSeconds: 1200,
      startTimeSeconds: 0,
    });

    expect(player.track?.currentTime).toBe(0);
    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(0);
    expect(player.track?.currentTime).toBe(0);
  });

  it('seeks immediately and resumes playback when clicking a chapter on an already-loaded episode', () => {
    const audio = createMockAudio(2000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playOrToggle({
      itemId: 'ep-loaded',
      title: 'Already Loaded',
      durationSeconds: 2000,
    });
    expect(audio.play).toHaveBeenCalledTimes(1);

    // Pause playback, then click a chapter at 420s -> should seek AND start playing
    audio.pause();
    expect(audio.paused).toBe(true);

    player.playOrToggle({
      itemId: 'ep-loaded',
      title: 'Already Loaded',
      durationSeconds: 2000,
      startTimeSeconds: 420,
    });

    expect(audio.currentTime).toBe(420);
    expect(player.track?.currentTime).toBe(420);
    expect(audio.paused).toBe(false);
    expect(audio.play).toHaveBeenCalledTimes(2);

    // Clicking another chapter while already playing seeks without toggling pause
    player.playOrToggle({
      itemId: 'ep-loaded',
      title: 'Already Loaded',
      durationSeconds: 2000,
      startTimeSeconds: 0,
    });

    expect(audio.currentTime).toBe(0);
    expect(player.track?.currentTime).toBe(0);
    expect(audio.pause).toHaveBeenCalledTimes(1);
    expect(audio.paused).toBe(false);

    // Explicit pause() pauses active local playback cleanly (used for audio/video mutual exclusion)
    player.pause();
    expect(audio.paused).toBe(true);
    expect(audio.pause).toHaveBeenCalledTimes(2);
  });

  it('auto-advances to the next queued episode on completion and removes the finished episode', async () => {
    const ep1 = makeQueuedEpisode('ep-q1', 'First Episode', 1000);
    const ep2 = makeQueuedEpisode('ep-q2', 'Second Episode', 1500);
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([ep1, ep2]));
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce(queueRes([ep2]));

    await audioQueue.load();
    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playItem(ep1);
    expect(player.track?.itemId).toBe('ep-q1');
    expect(player.hasNextQueued).toBe(true);

    // Episode finishes -> silently removes ep-q1 from queue and starts ep-q2
    player.handleEnded();
    await Promise.resolve();

    expect(deleteSpy).toHaveBeenCalledWith('/api/v1/audio-queue/items/ep-q1');
    expect(player.track?.itemId).toBe('ep-q2');
    expect(player.hasNextQueued).toBe(false);
    expect(toast.items.some((t) => t.message === 'Up next: Second Episode')).toBe(true);
  });

  it('supports skipToNext() by saving progress, moving active item to end, and playing next', async () => {
    const ep1 = makeQueuedEpisode('ep-s1', 'Skip Source', 1000);
    const ep2 = makeQueuedEpisode('ep-s2', 'Skip Target', 1200);
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([ep1, ep2]));
    const putSpy = vi.spyOn(api, 'put').mockResolvedValueOnce(queueRes([ep2, ep1]));
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);

    await audioQueue.load();
    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playItem(ep1);
    audio.currentTime = 250;
    expect(player.hasNextQueued).toBe(true);

    expect(player.skipToNext()).toBe(true);
    await Promise.resolve();

    expect(patchSpy).toHaveBeenCalledWith(
      '/api/v1/items/ep-s1',
      { read_progress: 0.25, progress_source: 'audio' },
      expect.objectContaining({ keepalive: true }),
    );
    expect(putSpy).toHaveBeenCalledWith('/api/v1/audio-queue/order', {
      entry_ids: ['ep-s2', 'ep-s1'],
    });
    expect(player.track?.itemId).toBe('ep-s2');
    expect(toast.items.at(-1)?.message).toBe('Up next: Skip Target');
  });

  it('skips cleanly to top of queue when active episode is not in Up Next', async () => {
    const epQueued = makeQueuedEpisode('ep-queued', 'Queued Show', 900);
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([epQueued]));
    const putSpy = vi.spyOn(api, 'put');

    await audioQueue.load();
    const audio = createMockAudio(600, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playOrToggle({
      itemId: 'ep-unlisted',
      title: 'Unlisted Episode',
      durationSeconds: 600,
    });
    expect(player.hasNextQueued).toBe(true);

    expect(player.skipToNext()).toBe(true);
    expect(putSpy).not.toHaveBeenCalled();
    expect(player.track?.itemId).toBe('ep-queued');
  });

  it('applies per-podcast custom playback speed and supports remembering/clearing podcast speed', async () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-fast', { custom_playback_speed: 1.75 }),
      makePodcastFeed('feed-default', { custom_playback_speed: null }),
    ]);

    const audio = createMockAudio(1800, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.setSpeed(1.25, { rememberForPodcast: false });
    expect(player.globalRate).toBe(1.25);

    // Podcast with custom speed override applies 1.75x
    player.playOrToggle({
      itemId: 'ep-fast',
      feedId: 'feed-fast',
      title: 'Fast Podcast Episode',
      feed: 'Fast Show',
      durationSeconds: 1800,
    });
    expect(player.rate).toBe(1.75);
    expect(audio.playbackRate).toBe(1.75);
    expect(player.hasPodcastSpeedOverride).toBe(true);

    // Podcast without custom speed falls back to globalRate (1.25x)
    player.playOrToggle({
      itemId: 'ep-default',
      feedId: 'feed-default',
      title: 'Default Podcast Episode',
      feed: 'Default Show',
      durationSeconds: 1800,
    });
    expect(player.rate).toBe(1.25);
    expect(audio.playbackRate).toBe(1.25);
    expect(player.hasPodcastSpeedOverride).toBe(false);

    // Toggle "Remember speed for podcast" -> saves current speed via PATCH
    const patchSpy = vi.spyOn(api, 'patch');
    patchSpy.mockClear();
    patchSpy
      .mockResolvedValueOnce(makePodcastFeed('feed-default', { custom_playback_speed: 1.5 }))
      .mockResolvedValueOnce(makePodcastFeed('feed-default', { custom_playback_speed: null }));

    player.setSpeed(1.5, { rememberForPodcast: false });
    await expect(player.setRememberSpeedForPodcast(true)).resolves.toBe(true);
    expect(patchSpy).toHaveBeenNthCalledWith(1, '/api/v1/feeds/feed-default', {
      custom_playback_speed: 1.5,
    });
    expect(player.hasPodcastSpeedOverride).toBe(true);

    // Uncheck "Remember speed" -> sends explicit null and reverts to globalRate
    await expect(player.setRememberSpeedForPodcast(false)).resolves.toBe(true);
    expect(patchSpy).toHaveBeenNthCalledWith(2, '/api/v1/feeds/feed-default', {
      custom_playback_speed: null,
    });
    expect(player.hasPodcastSpeedOverride).toBe(false);
    expect(player.rate).toBe(1.5);
  });

  it('applies skip_intro_secs on fresh metadata load and never re-triggers after manual seek to 0', () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-intro', { skip_intro_secs: 45 })]);

    const audio = createMockAudio(1800, 0);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    player.playOrToggle({
      itemId: 'ep-intro-fresh',
      feedId: 'feed-intro',
      title: 'Intro Episode',
      durationSeconds: 0,
      progress: 0,
    });

    // Metadata arrives with real duration 1800s -> jumps to 45s
    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(45);
    expect(player.track?.currentTime).toBe(45);

    // User manually seeks back to 0:00 -> stays at 0:00 (does not re-skip)
    player.seekTo(0);
    expect(audio.currentTime).toBe(0);
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(0);

    // Short trailer (40s) with 45s skip_intro -> safety guard prevents skipping past end
    const shortAudio = createMockAudio(40, 0);
    player.bindAudioElement(shortAudio as unknown as HTMLAudioElement);
    player.playOrToggle({
      itemId: 'ep-short-trailer',
      feedId: 'feed-intro',
      title: 'Trailer',
      durationSeconds: 0,
      progress: 0,
    });
    shortAudio.readyState = 1;
    player.handleLoadedMetadata();
    expect(shortAudio.currentTime).toBe(0);
  });

  it('enforces skip_ending_secs to auto-finish & advance queue, and bypasses when manually scrubbing into outro', async () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-outro', { skip_ending_secs: 30 })]);

    const ep1 = { ...makeQueuedEpisode('ep-o1', 'Outro Episode 1', 1000), feed_id: 'feed-outro' };
    const ep2 = { ...makeQueuedEpisode('ep-o2', 'Next Up Episode', 1200), feed_id: 'feed-outro' };
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([ep1, ep2]));
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValueOnce(queueRes([ep2]));
    await audioQueue.load();

    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playItem(ep1);

    // Manual scrub directly into the outro zone (972s >= 1000 - 30) bypasses skip ending
    player.seekTo(972);
    audio.currentTime = 976;
    player.handleTimeUpdate();
    expect(player.track?.itemId).toBe('ep-o1');
    expect(deleteSpy).not.toHaveBeenCalled();

    // Seeking back before outro threshold (900s < 970s) re-arms skip ending
    player.seekTo(900);
    audio.currentTime = 971;
    player.handleTimeUpdate();
    await Promise.resolve();

    // Crossing into outro normally marks finished, removes ep-o1, and advances to ep-o2
    expect(deleteSpy).toHaveBeenCalledWith('/api/v1/audio-queue/items/ep-o1');
    expect(player.track?.itemId).toBe('ep-o2');
    expect(toast.items.some((t) => t.message.includes('Skipped 30s outro'))).toBe(true);
  });

  it('prevents snap-finish when raising outro at current position and re-arms when lowering outro ahead of ct', () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-trim', { skip_ending_secs: 0 })]);

    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playOrToggle({
      itemId: 'ep-trim',
      feedId: 'feed-trim',
      title: 'Trim Episode',
      durationSeconds: 1000,
    });

    // Playback is at 955s (45s remaining); user clicks Set Outro (45s)
    audio.currentTime = 955;
    player.syncSkipEndingSetting('feed-trim', 45, { bypassCurrent: true });
    feedPrefs.syncSingleFeed(makePodcastFeed('feed-trim', { skip_ending_secs: 45 }));

    // Next timeupdate at 956s must NOT snap-finish the episode
    audio.currentTime = 956;
    player.handleTimeUpdate();
    expect(player.track?.itemId).toBe('ep-trim');
    expect(audio.paused).toBe(false);

    // Editing FeedsPage to increase outro at/near ct (ct + 1.5 >= dur - nextSkipEndingSecs) also bypasses
    player.syncSkipEndingSetting('feed-trim', 43);
    audio.currentTime = 957;
    player.handleTimeUpdate();
    expect(player.track?.itemId).toBe('ep-trim');

    // Lowering outro to 20s (threshold 980s, ahead of ct 957s) re-arms skip ending!
    feedPrefs.syncSingleFeed(makePodcastFeed('feed-trim', { skip_ending_secs: 20 }));
    player.syncSkipEndingSetting('feed-trim', 20);

    // Advancing past 980s now triggers skip ending and pauses cleanly when queue is empty
    audio.currentTime = 981;
    player.handleTimeUpdate();
    expect(audio.paused).toBe(true);
    expect(toast.items.some((t) => t.message.includes('Skipped 20s outro'))).toBe(true);
  });

  it('ignores async handleSeeked events triggered by programmatic intro/resume seeks', () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-async', { skip_intro_secs: 30, skip_ending_secs: 30 }),
    ]);

    const audio = createMockAudio(100, 0);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playOrToggle({
      itemId: 'ep-async-seek',
      feedId: 'feed-async',
      title: 'Async Seek Episode',
      durationSeconds: 0,
      progress: 0,
    });

    // Programmatic intro seek on loadedmetadata sets currentTime = 30
    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(30);

    // Async browser `seeked` fires later at ~30s -> ignored as internal seek (does NOT bypass outro)
    audio.currentTime = 30.2;
    player.handleSeeked();

    // Crossing outro threshold at 71s (100 - 30 = 70) still triggers normally
    audio.currentTime = 71;
    player.handleTimeUpdate();
    expect(audio.paused).toBe(true);
    expect(toast.items.some((t) => t.message.includes('Skipped 30s outro'))).toBe(true);
  });

  it('syncs Media Session metadata, playback/position state, and action handlers when supported', async () => {
    const handlers = new Map<MediaSessionAction, MediaSessionActionHandler | null>();
    const setPositionState = vi.fn();
    const mockMediaSession = {
      metadata: null as { title?: string; artist?: string; artwork?: MediaImage[] } | null,
      playbackState: 'none' as MediaSessionPlaybackState,
      setActionHandler: vi.fn(
        (action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
          handlers.set(action, handler);
        },
      ),
      setPositionState,
    };
    class MockMediaMetadata {
      title: string;
      artist: string;
      artwork: MediaImage[];
      constructor(init: MediaMetadataInit = {}) {
        this.title = init.title ?? '';
        this.artist = init.artist ?? '';
        this.artwork = init.artwork ?? [];
      }
    }
    vi.stubGlobal('navigator', { mediaSession: mockMediaSession });
    vi.stubGlobal('MediaMetadata', MockMediaMetadata);

    const ep1 = makeQueuedEpisode('ep-ms-1', 'Media Session Ep 1', 1200);
    ep1.thumbnail_url = 'https://cdn.example/art1.jpg';
    const ep2 = makeQueuedEpisode('ep-ms-2', 'Media Session Ep 2', 900);
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([ep1, ep2]));
    vi.spyOn(api, 'put').mockResolvedValueOnce(queueRes([ep2, ep1]));
    await audioQueue.load();

    const audio = createMockAudio(1200, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playItem(ep1);

    expect(mockMediaSession.metadata).toEqual({
      title: 'Media Session Ep 1',
      artist: 'Podcast Show',
      artwork: [{ src: 'https://cdn.example/art1.jpg' }],
    });
    expect(setPositionState).toHaveBeenCalledWith({
      duration: 1200,
      playbackRate: 1,
      position: 0,
    });

    player.handlePlay();
    expect(mockMediaSession.playbackState).toBe('playing');

    // Media Session pause & play handlers
    handlers.get('pause')?.({ action: 'pause' });
    expect(audio.paused).toBe(true);
    player.handlePause();
    expect(mockMediaSession.playbackState).toBe('paused');

    handlers.get('play')?.({ action: 'play' });
    expect(audio.paused).toBe(false);

    // Media Session seekforward (+30s default), seekbackward (-15s default), and seekto
    audio.currentTime = 100;
    handlers.get('seekforward')?.({ action: 'seekforward' });
    expect(audio.currentTime).toBe(130);
    handlers.get('seekbackward')?.({ action: 'seekbackward' });
    expect(audio.currentTime).toBe(115);
    handlers.get('seekto')?.({ action: 'seekto', seekTime: 400 });
    expect(audio.currentTime).toBe(400);

    // Media Session nexttrack/previoustrack fast-forward +30s / rewind -15s for podcast episodes
    handlers.get('nexttrack')?.({ action: 'nexttrack' });
    expect(audio.currentTime).toBe(430);
    expect(player.track?.itemId).toBe('ep-ms-1');
    handlers.get('previoustrack')?.({ action: 'previoustrack' });
    expect(audio.currentTime).toBe(415);

    // For a song, nexttrack advances the queue and previoustrack restarts at 0
    const song1: Item = {
      ...makeQueuedEpisode('song-ms-1', 'Media Session Song 1', 210),
      entry_kind: 'song',
      thumbnail_url: 'https://cdn.example/song1.jpg',
    };
    player.playItem(song1);
    audio.currentTime = 95;
    expect(handlers.get('seekforward')).toBeNull();
    expect(handlers.get('seekbackward')).toBeNull();
    handlers.get('previoustrack')?.({ action: 'previoustrack' });
    expect(audio.currentTime).toBe(0);
    handlers.get('nexttrack')?.({ action: 'nexttrack' });
    expect(player.track?.itemId).toBe('ep-ms-1');
    expect(mockMediaSession.metadata).toEqual({
      title: 'Media Session Ep 1',
      artist: 'Podcast Show',
      artwork: [{ src: 'https://cdn.example/art1.jpg' }],
    });

    // Closing player clears metadata, state, and action handlers
    player.close();
    expect(mockMediaSession.metadata).toBeNull();
    expect(mockMediaSession.playbackState).toBe('none');
    expect(handlers.get('play')).toBeNull();
    expect(handlers.get('pause')).toBeNull();
    expect(handlers.get('nexttrack')).toBeNull();
    expect(handlers.get('previoustrack')).toBeNull();
  });

  it('clears Media Session position state on unknown duration, guards NaN positions, clamps Chromecast rate, and wires nexttrack dynamically', async () => {
    const handlers = new Map<MediaSessionAction, MediaSessionActionHandler | null>();
    const setPositionState = vi.fn();
    const mockMediaSession = {
      metadata: null as { title?: string; artist?: string; artwork?: MediaImage[] } | null,
      playbackState: 'none' as MediaSessionPlaybackState,
      setActionHandler: vi.fn(
        (action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
          handlers.set(action, handler);
        },
      ),
      setPositionState,
    };
    vi.stubGlobal('navigator', { mediaSession: mockMediaSession });

    const audio = createMockAudio(1200, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // 1. For spoken word with an empty queue, nexttrack & previoustrack stay bound (+30s / -15s)
    player.playOrToggle({
      itemId: 'ep-solo',
      title: 'Solo Episode',
      durationSeconds: 1200,
    });
    expect(typeof handlers.get('nexttrack')).toBe('function');
    expect(typeof handlers.get('previoustrack')).toBe('function');
    expect(setPositionState).toHaveBeenLastCalledWith({
      duration: 1200,
      playbackRate: 1,
      position: 0,
    });

    // 2. Switching to a track with duration: 0 resets OS position state via setPositionState()
    setPositionState.mockClear();
    player.playOrToggle({
      itemId: 'ep-unknown-dur',
      title: 'Unknown Duration Episode',
      durationSeconds: 0,
    });
    expect(setPositionState).toHaveBeenCalledTimes(1);
    expect(setPositionState).toHaveBeenCalledWith();

    // 3. NaN currentTime falls back cleanly to 0 instead of throwing/passing NaN
    audio.duration = 600;
    audio.currentTime = Number.NaN;
    if (player.track) {
      player.track.duration = 600;
      player.track.currentTime = Number.NaN;
    }
    setPositionState.mockClear();
    player.handlePlay();
    expect(setPositionState).toHaveBeenLastCalledWith({
      duration: 600,
      playbackRate: 1,
      position: 0,
    });

    // 3b. Duration drift >= 1s during playback re-syncs Media Session position state
    audio.currentTime = 120;
    audio.duration = 605;
    setPositionState.mockClear();
    player.handleTimeUpdate();
    expect(setPositionState).toHaveBeenCalledTimes(1);
    expect(setPositionState).toHaveBeenLastCalledWith({
      duration: 605,
      playbackRate: 1,
      position: 120,
    });

    // Sub-second duration jitter (< 1s) does not spam setPositionState on every timeupdate
    audio.currentTime = 121;
    audio.duration = 605.4;
    setPositionState.mockClear();
    player.handleTimeUpdate();
    expect(setPositionState).not.toHaveBeenCalled();

    // 4. Chromecast connected: switching to duration: 0 resets stale Cast position & pauses while
    //    buffering; once Cast reports duration, playbackRate clamps to [0.5, 2]
    vi.spyOn(chromecast, 'loadMedia').mockImplementation(() => {
      chromecast.duration = 0;
      return Promise.resolve(true);
    });
    vi.spyOn(chromecast, 'setPlaybackRate').mockImplementation(() => {});
    vi.spyOn(chromecast, 'seekTo').mockImplementation(() => {});
    vi.spyOn(chromecast, 'stopMedia').mockImplementation(() => {});
    chromecast.isConnected = true;
    chromecast.duration = 999; // Previous Cast episode's stale duration
    player.setSpeed(2.5, { rememberForPodcast: false });
    setPositionState.mockClear();
    player.playOrToggle({
      itemId: 'ep-cast',
      title: 'Cast Episode',
      audioUrl: 'https://cdn.example/cast.mp3',
      durationSeconds: 0,
    });
    expect(setPositionState).toHaveBeenCalledTimes(1);
    expect(setPositionState).toHaveBeenCalledWith();
    expect(mockMediaSession.playbackState).toBe('paused');

    // Once Cast reports the new episode's duration, position syncs with rate clamped to 2x
    chromecast.duration = 1800;
    setPositionState.mockClear();
    player.seekBy(15);
    expect(setPositionState).toHaveBeenLastCalledWith({
      duration: 1800,
      playbackRate: 2,
      position: 15,
    });

    // 5. For a music track, empty queue clears nexttrack; loading Up Next enables it; resetting clears it
    chromecast.isConnected = false;
    player.playOrToggle({
      itemId: 'song-solo',
      entryKind: 'song',
      title: 'Solo Song',
      durationSeconds: 240,
      skipAutoEnqueue: true,
    });
    expect(handlers.get('nexttrack')).toBeNull();
    expect(typeof handlers.get('previoustrack')).toBe('function');

    const queued = makeQueuedEpisode('ep-next-up', 'Next Up', 900);
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([queued]));
    await audioQueue.load(true);
    player.syncMediaSessionTransport();
    expect(typeof handlers.get('nexttrack')).toBe('function');

    audioQueue.reset();
    player.syncMediaSessionTransport();
    expect(handlers.get('nexttrack')).toBeNull();
  });

  it('shows an undoable "Skipped <clock> intro" toast with "Start at 0:00" that seeks back to 0', async () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-intro-toast', { skip_intro_secs: 45 })]);

    const audio = createMockAudio(1800, 0);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playOrToggle({
      itemId: 'ep-intro-toast',
      feedId: 'feed-intro-toast',
      title: 'Intro Toast Episode',
      durationSeconds: 0,
      progress: 0,
      skipAutoEnqueue: true,
    });

    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(45);

    const introToast = toast.items.find((t) => t.message === 'Skipped 45s intro');
    expect(introToast).toBeDefined();
    expect(introToast?.undoLabel).toBe('Start at 0:00');
    expect(introToast?.onUndo).toBeTypeOf('function');

    await toast.triggerUndo(introToast!.id);
    expect(audio.currentTime).toBe(0);
    expect(player.track?.currentTime).toBe(0);
  });

  it('bypasses outro skip on restore() when sessionStorage restores inside the outro zone', async () => {
    const storeMap = new Map<string, string>();
    storeMap.set(
      'roche_active_audio_v1',
      JSON.stringify({
        itemId: 'ep-restored-outro',
        feedId: 'feed-restore',
        title: 'Restored Outro Episode',
        feed: 'Restore Show',
        src: '/api/v1/items/ep-restored-outro/audio',
        audioUrl: 'https://cdn.example/restore.mp3',
        artworkUrl: null,
        currentTime: 975,
        duration: 1000,
        rate: 1,
      }),
    );
    vi.stubGlobal('sessionStorage', {
      getItem: (k: string) => storeMap.get(k) ?? null,
      setItem: (k: string, v: string) => storeMap.set(k, v),
      removeItem: (k: string) => storeMap.delete(k),
    });

    // Simulate cold start where feedPrefs resolves asynchronously after restore()
    vi.spyOn(api, 'get').mockResolvedValueOnce({
      feeds: [makePodcastFeed('feed-restore', { skip_ending_secs: 30 })],
    });

    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.restore();

    // Wait for async hydrateRestoredOutroBypass -> feedPrefs.load()
    await Promise.resolve();
    await Promise.resolve();

    audio.currentTime = 976;
    player.handleTimeUpdate();
    // Must NOT snap-finish on Play after reload inside outro zone
    expect(audio.paused).toBe(true);
    expect(toast.items.some((t) => t.message.includes('Skipped 30s outro'))).toBe(false);
  });

  it('restores Up Next and clears auto-finish state on Undo after skip-ending auto-advance', async () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-undo', { skip_ending_secs: 30 })]);

    const ep1 = { ...makeQueuedEpisode('ep-u1', 'Undo Episode 1', 1000), feed_id: 'feed-undo' };
    const ep2 = { ...makeQueuedEpisode('ep-u2', 'Undo Episode 2', 1200), feed_id: 'feed-undo' };
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([ep1, ep2]));
    vi.spyOn(api, 'delete').mockResolvedValueOnce(queueRes([ep2]));
    await audioQueue.load();

    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playItem(ep1);

    // Trigger skip ending while advancing to ep2
    audio.currentTime = 975;
    player.handleTimeUpdate();
    await Promise.resolve();

    expect(player.track?.itemId).toBe('ep-u2');
    const skipToast = toast.items.find((t) => t.message.includes('Skipped 30s outro · Up next'));
    expect(skipToast).toBeDefined();
    expect(skipToast?.onUndo).toBeTypeOf('function');

    const postSpy = vi
      .spyOn(api, 'post')
      .mockResolvedValueOnce(ep1) // unfinish
      .mockResolvedValueOnce(queueRes([ep1, ep2])); // audioQueue.add('ep-u1', 'top', ...)

    await toast.triggerUndo(skipToast!.id);

    expect(postSpy).toHaveBeenNthCalledWith(1, '/api/v1/items/ep-u1/unfinish', { requeue: true });
    expect(postSpy).toHaveBeenNthCalledWith(2, '/api/v1/audio-queue/items', {
      entry_id: 'ep-u1',
      placement: 'top',
      active_entry_id: null,
    });
    expect(audioQueue.has('ep-u1')).toBe(true);
  });

  it('auto-enqueues unqueued playable episodes at top of Up Next on Play and skips finished/archived items', async () => {
    const existing = makeQueuedEpisode('ep-already', 'Already Queued', 1000);
    const fresh = makeQueuedEpisode('ep-fresh', 'Fresh Playable', 1200);
    const finished = { ...makeQueuedEpisode('ep-done', 'Finished Ep', 1200), is_finished: true };
    const archived = {
      ...makeQueuedEpisode('ep-arch', 'Archived Ep', 1200),
      status: 'archived' as const,
    };

    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([existing]));
    await audioQueue.load();

    const postSpy = vi.spyOn(api, 'post').mockResolvedValue(queueRes([fresh, existing]));
    const audio = createMockAudio(1200, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // 1. Already in queue -> does NOT re-enqueue
    player.playItem(existing);
    await Promise.resolve();
    expect(postSpy).not.toHaveBeenCalled();

    // 2. Unqueued active episode -> silently enqueued at top
    player.playItem(fresh);
    await Promise.resolve();
    await Promise.resolve();
    expect(postSpy).toHaveBeenCalledTimes(1);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/audio-queue/items', {
      entry_id: 'ep-fresh',
      placement: 'top',
      active_entry_id: null,
    });
    expect(toast.items.some((t) => t.message === 'Moved to top of Up Next')).toBe(false);

    // 3. Finished & archived episodes -> never auto-enqueued (prevents 400)
    postSpy.mockClear();
    player.playItem(finished);
    player.playItem(archived);
    await Promise.resolve();
    await Promise.resolve();
    expect(postSpy).not.toHaveBeenCalled();
  });

  it('bypasses skip-ending after clicking Undo on an empty-queue outro skip so user can finish listening', async () => {
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-solo-outro', { skip_ending_secs: 30 })]);

    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playOrToggle({
      itemId: 'ep-solo-outro',
      feedId: 'feed-solo-outro',
      title: 'Solo Outro Episode',
      durationSeconds: 1000,
      skipAutoEnqueue: true,
    });

    // Cross into outro with empty Up Next -> pauses and shows undoable toast
    audio.currentTime = 972;
    player.handleTimeUpdate();
    expect(audio.paused).toBe(true);

    const skipToast = toast.items.find((t) =>
      t.message.includes('Skipped 30s outro · Finished episode'),
    );
    expect(skipToast).toBeDefined();

    vi.spyOn(api, 'post').mockResolvedValueOnce(
      makeQueuedEpisode('ep-solo-outro', 'Solo Outro Episode', 1000),
    );
    await toast.triggerUndo(skipToast!.id);

    // User resumes playing inside the outro (973s -> 975s) -> must NOT immediately re-finish!
    toast.items = [];
    await audio.play();
    expect(audio.paused).toBe(false);
    audio.currentTime = 975;
    player.handleTimeUpdate();

    expect(audio.paused).toBe(false);
    expect(player.track?.itemId).toBe('ep-solo-outro');
    expect(toast.items.some((t) => t.message.includes('Skipped 30s outro'))).toBe(false);
  });

  it('preserves user audio volume while scaling attenuation and restoring base volume on boost/default/close', () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-normal', { volume_boost: null }),
      makePodcastFeed('feed-reduce', { volume_boost: 'light_reduction' }),
      makePodcastFeed('feed-heavy-boost', { volume_boost: 'heavy_boost' }),
    ]);

    const audio = createMockAudio(1000, 1);
    audio.volume = 0.4;
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // Normal and boosted tracks must NOT clobber the user's 0.4 volume back to 1.0
    player.playOrToggle({
      itemId: 'ep-normal',
      feedId: 'feed-normal',
      title: 'Normal Podcast Ep',
      durationSeconds: 1000,
      skipAutoEnqueue: true,
    });
    expect(audio.volume).toBeCloseTo(0.4);
    expect(player.activeVolumeBoost).toBeNull();

    player.playOrToggle({
      itemId: 'ep-boost',
      feedId: 'feed-heavy-boost',
      title: 'Quiet Podcast Ep',
      durationSeconds: 1000,
      skipAutoEnqueue: true,
    });
    expect(audio.volume).toBeCloseTo(0.4);
    expect(player.activeVolumeBoost).toBe('heavy_boost');
    expect(player.hasActivePodcastOverrides).toBe(true);

    // Reduction scales relative to user's 0.4 base volume (0.4 * 0.5 = 0.2, 0.4 * 0.2 = 0.08)
    player.playOrToggle({
      itemId: 'ep-reduce',
      feedId: 'feed-reduce',
      title: 'Loud Podcast Ep',
      durationSeconds: 1000,
      skipAutoEnqueue: true,
    });
    expect(audio.volume).toBeCloseTo(0.2);
    // Programmatic volumechange echo must not overwrite base volume
    player.handleVolumeChange();

    player.syncVolumeBoostSetting('feed-reduce', 'heavy_reduction');
    expect(audio.volume).toBeCloseTo(0.08);
    player.handleVolumeChange();

    // Switching back to boost/default restores user's 0.4 base volume (not 1.0)
    player.syncVolumeBoostSetting('feed-reduce', 'heavy_boost');
    expect(audio.volume).toBeCloseTo(0.4);
    player.handleVolumeChange();

    // User adjusts volume slider while normal -> preserved across tracks and scaled on reduction
    audio.volume = 0.6;
    player.handleVolumeChange();
    player.playOrToggle({
      itemId: 'ep-normal-2',
      feedId: 'feed-normal',
      title: 'Another Normal Ep',
      durationSeconds: 1000,
      skipAutoEnqueue: true,
    });
    expect(audio.volume).toBeCloseTo(0.6);

    player.syncVolumeBoostSetting('feed-normal', 'light_reduction');
    expect(audio.volume).toBeCloseTo(0.3);

    // Closing restores user's 0.6 base volume (not hardcoded 1.0)
    player.close();
    expect(audio.volume).toBeCloseTo(0.6);
  });

  it('resolves podcast feed_thumbnail_url, local thumbnail_media_id, and secondary fallback artwork in playItem()', () => {
    const audio = createMockAudio(1200, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    const epWithFeedArt: Item = {
      ...makeQueuedEpisode('ep-art-feed', 'Episode Without Own Art', 1200),
      thumbnail_url: null,
      feed_thumbnail_url: 'https://cdn.example/podcast-show.jpg',
    };
    player.playItem(epWithFeedArt, { skipAutoEnqueue: true });
    expect(player.track?.artworkUrl).toBe('https://cdn.example/podcast-show.jpg');
    expect(player.track?.artworkFallbackUrl).toBeNull();

    const epWithLocalThumb: Item = {
      ...makeQueuedEpisode('ep-art-local', 'Episode With Local Art', 1200),
      thumbnail_media_id: 'thumb-42',
      thumbnail_url: 'https://cdn.example/remote.jpg',
      feed_thumbnail_url: 'https://cdn.example/podcast-show.jpg',
    };
    player.playItem(epWithLocalThumb, { skipAutoEnqueue: true });
    expect(player.track?.artworkUrl).toBe('/api/v1/media/thumb-42');
    expect(player.track?.artworkFallbackUrl).toBe('https://cdn.example/remote.jpg');

    const epWithEpisodeAndShowArt: Item = {
      ...makeQueuedEpisode('ep-art-both', 'Episode With Remote And Show Art', 1200),
      thumbnail_url: 'https://cdn.example/episode.jpg',
      feed_thumbnail_url: 'https://cdn.example/podcast-show.jpg',
    };
    player.playItem(epWithEpisodeAndShowArt, { skipAutoEnqueue: true });
    expect(player.track?.artworkUrl).toBe('https://cdn.example/episode.jpg');
    expect(player.track?.artworkFallbackUrl).toBe('https://cdn.example/podcast-show.jpg');

    // Non-podcast articles with a feed_id must not misclassify feed_thumbnail_url as podcast cover art
    const rssArticleAudio: Item = {
      ...makeQueuedEpisode('rss-audio-1', 'Spoken RSS Essay', 600),
      entry_kind: 'article',
      feed_id: 'rss-feed-1',
      thumbnail_url: null,
      feed_thumbnail_url: 'https://blog.example/site-logo.png',
    };
    player.playItem(rssArticleAudio, { skipAutoEnqueue: true });
    expect(player.track?.artworkUrl).toBeNull();
    expect(player.track?.artworkFallbackUrl).toBeNull();
  });

  it('applies music-safe defaults for songs and isolates song speed from globalRate and feed prefs', async () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-pod', {
        custom_playback_speed: 1.75,
        skip_intro_secs: 45,
        skip_ending_secs: 30,
        volume_boost: 'light_reduction',
      }),
    ]);

    const audio = createMockAudio(240, 0);
    audio.volume = 0.8;
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.setSpeed(1.5, { rememberForPodcast: false });
    expect(player.globalRate).toBe(1.5);

    const song: Item = {
      ...makeQueuedEpisode('song-safe-1', 'Ambient Track', 240),
      entry_kind: 'song',
      feed_id: 'feed-pod',
    };
    player.playItem(song, { skipAutoEnqueue: true });

    expect(player.track?.mediaCategory).toBe('music');
    expect(player.isMusicTrack).toBe(true);
    expect(player.rate).toBe(1);
    expect(audio.playbackRate).toBe(1);
    expect(player.activeSkipIntroSecs).toBe(0);
    expect(player.activeSkipEndingSecs).toBe(0);
    expect(player.activeVolumeBoost).toBeNull();
    expect(audio.volume).toBeCloseTo(0.8);

    // Metadata load does not apply skip_intro_secs; playing into outro does not auto-finish
    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(0);
    audio.currentTime = 225;
    player.handleTimeUpdate();
    expect(audio.paused).toBe(false);
    expect(player.track?.itemId).toBe('song-safe-1');

    // syncVolumeBoostSetting, syncSkipEndingSetting, and setRememberSpeedForPodcast are no-ops on music
    player.syncVolumeBoostSetting('feed-pod', 'heavy_reduction');
    expect(audio.volume).toBeCloseTo(0.8);
    player.syncSkipEndingSetting('feed-pod', 60);
    audio.currentTime = 230;
    player.handleTimeUpdate();
    expect(audio.paused).toBe(false);

    const patchSpy = vi.spyOn(api, 'patch');
    patchSpy.mockClear();
    await expect(player.setRememberSpeedForPodcast(true)).resolves.toBe(false);
    expect(patchSpy).not.toHaveBeenCalled();

    // Adjusting speed during a song does not overwrite globalRate or podcast feed overrides
    player.setSpeed(1.25, { rememberForPodcast: true });
    expect(player.rate).toBe(1.25);
    expect(player.globalRate).toBe(1.5);
    expect(patchSpy).not.toHaveBeenCalled();

    // Same-track category flip (music -> spoken_word -> music) updates volumeBoost immediately
    player.playOrToggle({
      itemId: 'song-safe-1',
      feedId: 'feed-pod',
      entryKind: 'podcast_episode',
      title: 'Ambient Track',
      durationSeconds: 240,
      skipAutoEnqueue: true,
    });
    expect(player.track?.mediaCategory).toBe('spoken_word');
    expect(audio.volume).toBeCloseTo(0.4);

    player.playOrToggle({
      itemId: 'song-safe-1',
      feedId: 'feed-pod',
      entryKind: 'song',
      title: 'Ambient Track',
      durationSeconds: 240,
      skipAutoEnqueue: true,
    });
    expect(player.track?.mediaCategory).toBe('music');
    expect(audio.volume).toBeCloseTo(0.8);

    // Switching back to a podcast restores podcast speed, trim, and volume boost
    const podEp: Item = {
      ...makeQueuedEpisode('pod-after-song', 'Back To Podcast', 1200),
      entry_kind: 'podcast_episode',
      feed_id: 'feed-pod',
    };
    player.playItem(podEp, { skipAutoEnqueue: true });
    expect(player.track?.mediaCategory).toBe('spoken_word');
    expect(player.rate).toBe(1.75);
    expect(player.activeSkipIntroSecs).toBe(45);
    expect(player.activeSkipEndingSecs).toBe(30);
    expect(player.activeVolumeBoost).toBe('light_reduction');
    expect(audio.volume).toBeCloseTo(0.4);
  });

  it('restores persisted music tracks without applying feed volume boost, outro trim, or globalRate fallback', () => {
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-restore-music', {
        custom_playback_speed: 1.75,
        skip_ending_secs: 30,
        volume_boost: 'light_reduction',
      }),
    ]);

    const storeMap = new Map<string, string>();
    storeMap.set(
      'roche_active_audio_v1',
      JSON.stringify({
        itemId: 'song-restored-1',
        feedId: 'feed-restore-music',
        title: 'Restored Song',
        feed: 'Album',
        src: '/api/v1/items/song-restored-1/audio',
        audioUrl: 'https://cdn.example/song-restored.mp3',
        artworkUrl: null,
        mediaCategory: 'music',
        currentTime: 225,
        duration: 240,
      }),
    );
    vi.stubGlobal('sessionStorage', {
      getItem: (k: string) => storeMap.get(k) ?? null,
      setItem: (k: string, v: string) => storeMap.set(k, v),
      removeItem: (k: string) => storeMap.delete(k),
    });

    const audio = createMockAudio(240, 1);
    audio.volume = 0.8;
    player.setSpeed(1.6, { rememberForPodcast: false });
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.restore();

    expect(player.track?.mediaCategory).toBe('music');
    expect(player.rate).toBe(1);
    expect(audio.playbackRate).toBe(1);
    expect(audio.volume).toBeCloseTo(0.8);
    expect(player.activeVolumeBoost).toBeNull();
    expect(player.activeSkipEndingSecs).toBe(0);

    // Playing inside feed's outro window does not auto-finish the restored song
    audio.paused = false;
    audio.currentTime = 226;
    player.handleTimeUpdate();
    expect(audio.paused).toBe(false);
    expect(toast.items.some((t) => t.message.includes('Skipped'))).toBe(false);
  });

  it('persists every 3s during playback, supports persistCurrentTrack(), clears on empty-queue finish, re-persists on Undo, and clears on auth.logout()', async () => {
    const localMap = new Map<string, string>();
    const stubStorage = {
      getItem: (k: string) => localMap.get(k) ?? null,
      setItem: (k: string, v: string) => localMap.set(k, v),
      removeItem: (k: string) => localMap.delete(k),
    };
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: stubStorage,
    });
    vi.stubGlobal('localStorage', stubStorage);

    let now = 1_750_000_000_000;
    vi.spyOn(Date, 'now').mockImplementation(() => now);
    feedPrefs.syncFromFeeds([makePodcastFeed('feed-persist', { skip_ending_secs: 30 })]);

    const audio = createMockAudio(10_000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.playOrToggle({
      itemId: 'ep-persist-1',
      feedId: 'feed-persist',
      title: 'Long Podcast Episode',
      durationSeconds: 10_000,
      skipAutoEnqueue: true,
    });
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).currentTime).toBe(0);

    // Tiny progress delta (< 0.5% network threshold) after 1s -> does NOT write yet
    now += 1_000;
    audio.currentTime = 1;
    player.handleTimeUpdate();
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).currentTime).toBe(0);

    // After 3s -> local persistence updates independently of network delta
    now += 2_500;
    audio.currentTime = 3.5;
    player.handleTimeUpdate();
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).currentTime).toBe(3.5);

    // persistCurrentTrack() syncs live <audio> currentTime/duration (used on pagehide)
    now += 500;
    audio.currentTime = 42;
    audio.duration = 10_050;
    player.persistCurrentTrack();
    const afterPagehide = JSON.parse(localMap.get(STORAGE_KEY)!);
    expect(afterPagehide.currentTime).toBe(42);
    expect(afterPagehide.duration).toBe(10_050);

    // Empty-queue outro skip clears persisted track so reload doesn't resurrect finished episode
    audio.currentTime = 10_025;
    player.handleTimeUpdate();
    expect(localMap.has(STORAGE_KEY)).toBe(false);

    // Clicking Undo on empty-queue finish re-persists the active track cleanly
    const skipToast = toast.items.find((t) => t.message.includes('Skipped 30s outro'));
    expect(skipToast).toBeDefined();
    vi.spyOn(api, 'post').mockResolvedValueOnce(
      makeQueuedEpisode('ep-persist-1', 'Long Podcast Episode', 10_050),
    );
    await toast.triggerUndo(skipToast!.id);
    expect(localMap.has(STORAGE_KEY)).toBe(true);
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).itemId).toBe('ep-persist-1');

    // Empty-queue natural handleEnded() also clears persisted track
    player.handleEnded();
    expect(localMap.has(STORAGE_KEY)).toBe(false);

    // auth.logout() closes player and clears localStorage persistence
    player.playOrToggle({
      itemId: 'ep-logout-1',
      title: 'Before Logout',
      durationSeconds: 600,
      skipAutoEnqueue: true,
    });
    expect(localMap.has(STORAGE_KEY)).toBe(true);
    vi.spyOn(api, 'post').mockResolvedValueOnce(undefined);
    vi.spyOn(router, 'navigate').mockImplementation(() => {});
    await auth.logout();
    expect(player.track).toBeNull();
    expect(localMap.has(STORAGE_KEY)).toBe(false);
  });

  it('reconciles restored tracks asynchronously against server state (404, finished, newer progress, offline, race guard)', async () => {
    const localMap = new Map<string, string>();
    const stubStorage = {
      getItem: (k: string) => localMap.get(k) ?? null,
      setItem: (k: string, v: string) => localMap.set(k, v),
      removeItem: (k: string) => localMap.delete(k),
    };
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: stubStorage,
    });
    vi.stubGlobal('localStorage', stubStorage);

    const savedAtMs = 1_750_000_000_000;
    const seedStored = (itemId: string, currentTime = 200, duration = 1000) => {
      localMap.set(
        STORAGE_KEY,
        JSON.stringify({
          itemId,
          feedId: null,
          title: `Episode ${itemId}`,
          feed: 'Show',
          src: `/api/v1/items/${itemId}/audio`,
          audioUrl: `https://cdn.example/${itemId}.mp3`,
          artworkUrl: null,
          mediaCategory: 'spoken_word',
          currentTime,
          duration,
          rate: 1,
          savedAtMs,
        }),
      );
    };

    const flushMicrotasks = async () => {
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
    };

    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue(undefined);
    const getSpy = vi.spyOn(api, 'get');
    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // 1. 404 from server -> silently closes player & clears storage without PATCH flush
    seedStored('ep-404');
    getSpy.mockRejectedValueOnce(new ApiError({ status: 404, message: 'Not found' }));
    player.restore();
    expect(player.track?.itemId).toBe('ep-404');
    await flushMicrotasks();
    expect(player.track).toBeNull();
    expect(localMap.has(STORAGE_KEY)).toBe(false);
    expect(patchSpy).not.toHaveBeenCalled();

    // 2. Server reports is_finished: true -> silently closes player without PATCH flush
    seedStored('ep-fin');
    getSpy.mockResolvedValueOnce({
      detail: { ...makeQueuedEpisode('ep-fin', 'Finished', 1000), is_finished: true },
    });
    player.restore();
    await flushMicrotasks();
    expect(player.track).toBeNull();
    expect(localMap.has(STORAGE_KEY)).toBe(false);
    expect(patchSpy).not.toHaveBeenCalled();

    // 3. Strictly newer server progress -> updates paused position, <audio>.currentTime, and storage
    seedStored('ep-newer', 200, 1000);
    getSpy.mockResolvedValueOnce({
      detail: {
        ...makeQueuedEpisode('ep-newer', 'Synced Episode', 1000),
        read_progress: 0.75,
        interaction_updated_at: new Date(savedAtMs + 60_000).toISOString(),
      },
    });
    player.restore();
    await flushMicrotasks();
    expect(player.track?.itemId).toBe('ep-newer');
    expect(player.track?.currentTime).toBe(750);
    expect(audio.currentTime).toBe(750);
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).currentTime).toBe(750);
    player.close({ flush: false });

    // 4. Offline / transient error -> preserves locally restored track intact
    seedStored('ep-offline', 310, 1000);
    getSpy.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    player.restore();
    await flushMicrotasks();
    expect(player.track?.itemId).toBe('ep-offline');
    expect(player.track?.currentTime).toBe(310);
    expect(localMap.has(STORAGE_KEY)).toBe(true);
    player.close({ flush: false });

    // 5. Race guard: if user starts playing Track B while restore of A is in flight, A's 404 is ignored
    seedStored('ep-race-a', 150, 1000);
    let rejectDeferred!: (err: unknown) => void;
    getSpy.mockReturnValueOnce(
      new Promise((_, reject) => {
        rejectDeferred = reject;
      }),
    );
    player.restore();
    expect(player.track?.itemId).toBe('ep-race-a');
    player.playOrToggle({
      itemId: 'ep-race-b',
      title: 'Episode B',
      durationSeconds: 900,
      skipAutoEnqueue: true,
    });
    rejectDeferred(new ApiError({ status: 404, message: 'Not found' }));
    await flushMicrotasks();
    expect(player.track?.itemId).toBe('ep-race-b');
    expect(localMap.has(STORAGE_KEY)).toBe(true);
  });

  it('preserves restored currentTime and savedAtMs on persistCurrentTrack() at readyState 0 and on paused loadedmetadata', () => {
    const localMap = new Map<string, string>();
    const stubStorage = {
      getItem: (k: string) => localMap.get(k) ?? null,
      setItem: (k: string, v: string) => localMap.set(k, v),
      removeItem: (k: string) => localMap.delete(k),
    };
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: stubStorage,
    });
    vi.stubGlobal('localStorage', stubStorage);

    const originalSavedAt = 1_750_000_000_000;
    const laterNow = originalSavedAt + 3_600_000;
    vi.spyOn(Date, 'now').mockReturnValue(laterNow);
    vi.spyOn(api, 'get').mockReturnValue(new Promise(() => {}));

    localMap.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-cold-0',
        feedId: null,
        title: 'Cold Episode',
        feed: 'Show',
        src: '/api/v1/items/ep-cold-0/audio',
        audioUrl: 'https://cdn.example/ep-cold-0.mp3',
        artworkUrl: null,
        mediaCategory: 'spoken_word',
        currentTime: 420,
        duration: 1200,
        rate: 1,
        savedAtMs: originalSavedAt,
      }),
    );

    const audio = createMockAudio(1200, 0);
    audio.currentTime = 0; // Unloaded <audio> starts at 0!
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    player.restore();

    // pagehide fires before loadedmetadata -> must NOT overwrite 420 with 0 or bump savedAtMs
    player.persistCurrentTrack();
    const afterColdPagehide = JSON.parse(localMap.get(STORAGE_KEY)!);
    expect(afterColdPagehide.currentTime).toBe(420);
    expect(afterColdPagehide.savedAtMs).toBe(originalSavedAt);

    // loadedmetadata fires while still paused -> applies pending seek to 420 without inflating savedAtMs
    audio.readyState = 1;
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(420);
    const afterMetadata = JSON.parse(localMap.get(STORAGE_KEY)!);
    expect(afterMetadata.currentTime).toBe(420);
    expect(afterMetadata.savedAtMs).toBe(originalSavedAt);

    // pagehide while still paused and unmoved -> preserves savedAtMs
    player.persistCurrentTrack();
    const afterPausedPagehide = JSON.parse(localMap.get(STORAGE_KEY)!);
    expect(afterPausedPagehide.currentTime).toBe(420);
    expect(afterPausedPagehide.savedAtMs).toBe(originalSavedAt);
  });

  it('does not let in-flight reconcileRestoredTrack clobber a paused user seek or play->pause cycle', async () => {
    const localMap = new Map<string, string>();
    const stubStorage = {
      getItem: (k: string) => localMap.get(k) ?? null,
      setItem: (k: string, v: string) => localMap.set(k, v),
      removeItem: (k: string) => localMap.delete(k),
    };
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: stubStorage,
    });
    vi.stubGlobal('localStorage', stubStorage);

    const savedAtMs = 1_750_000_000_000;
    const flushMicrotasks = async () => {
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
    };

    const audio = createMockAudio(1000, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // 1. Paused user seekTo/seekBy while reconcileRestoredTrack is in flight
    localMap.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-seek-race',
        feedId: null,
        title: 'Seek Race',
        feed: 'Show',
        src: '/api/v1/items/ep-seek-race/audio',
        audioUrl: 'https://cdn.example/ep-seek-race.mp3',
        artworkUrl: null,
        mediaCategory: 'spoken_word',
        currentTime: 200,
        duration: 1000,
        rate: 1,
        savedAtMs,
      }),
    );

    let resolveReader1!: (value: unknown) => void;
    const getSpy = vi.spyOn(api, 'get').mockReturnValueOnce(
      new Promise((resolve) => {
        resolveReader1 = resolve;
      }),
    );
    player.restore();
    player.seekTo(610);
    player.seekBy(30);
    expect(player.track?.currentTime).toBe(640);

    // Server returns newer progress (0.35 -> 350s) after user sought -> must be ignored!
    resolveReader1({
      detail: {
        ...makeQueuedEpisode('ep-seek-race', 'Seek Race', 1000),
        read_progress: 0.35,
        interaction_updated_at: new Date(savedAtMs + 60_000).toISOString(),
      },
    });
    await flushMicrotasks();
    expect(player.track?.currentTime).toBe(640);
    expect(audio.currentTime).toBe(640);
    player.close({ flush: false });

    // 2. Play -> pause cycle while reconcileRestoredTrack is in flight (returns 404) -> ignored!
    localMap.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-play-pause-race',
        feedId: null,
        title: 'Play Pause Race',
        feed: 'Show',
        src: '/api/v1/items/ep-play-pause-race/audio',
        audioUrl: 'https://cdn.example/ep-play-pause-race.mp3',
        artworkUrl: null,
        mediaCategory: 'spoken_word',
        currentTime: 180,
        duration: 1000,
        rate: 1,
        savedAtMs,
      }),
    );
    let rejectReader2!: (err: unknown) => void;
    getSpy.mockReturnValueOnce(
      new Promise((_, reject) => {
        rejectReader2 = reject;
      }),
    );
    player.restore();
    player.handlePlay();
    player.handlePause();
    expect(player.isPlaying).toBe(false);

    rejectReader2(new ApiError({ status: 404, message: 'Not found' }));
    await flushMicrotasks();
    expect(player.track?.itemId).toBe('ep-play-pause-race');
    expect(localMap.has(STORAGE_KEY)).toBe(true);
    player.close({ flush: false });

    // 3. After reconcileRestoredTrack() updates a readyState >= 1 track, pending seek is cleared
    //    so subsequent playback + persistCurrentTrack() syncs live audio.currentTime.
    localMap.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-reconcile-live',
        feedId: null,
        title: 'Reconcile Live',
        feed: 'Show',
        src: '/api/v1/items/ep-reconcile-live/audio',
        audioUrl: 'https://cdn.example/ep-reconcile-live.mp3',
        artworkUrl: null,
        mediaCategory: 'spoken_word',
        currentTime: 100,
        duration: 1000,
        rate: 1,
        savedAtMs,
      }),
    );
    getSpy.mockResolvedValueOnce({
      detail: {
        ...makeQueuedEpisode('ep-reconcile-live', 'Reconcile Live', 1000),
        read_progress: 0.4,
        interaction_updated_at: new Date(savedAtMs + 60_000).toISOString(),
      },
    });
    audio.readyState = 1;
    player.restore();
    await flushMicrotasks();
    expect(player.track?.currentTime).toBe(400);
    expect(audio.currentTime).toBe(400);

    // Resume playback, advance <audio> currentTime, and flush on pagehide
    player.handlePlay();
    audio.currentTime = 437;
    player.persistCurrentTrack();
    expect(player.track?.currentTime).toBe(437);
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).currentTime).toBe(437);
    player.close({ flush: false });

    // 4. After seekTo at readyState >= 1 on a restored track, a subsequent handleLoadedMetadata()
    //    does NOT snap back to the superseded pending seek time.
    localMap.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-seek-clears-pending',
        feedId: null,
        title: 'Seek Clears Pending',
        feed: 'Show',
        src: '/api/v1/items/ep-seek-clears-pending/audio',
        audioUrl: 'https://cdn.example/ep-seek-clears-pending.mp3',
        artworkUrl: null,
        mediaCategory: 'spoken_word',
        currentTime: 250,
        duration: 1000,
        rate: 1,
        savedAtMs,
      }),
    );
    getSpy.mockReturnValueOnce(new Promise(() => {}));
    audio.readyState = 1;
    player.restore();
    player.seekTo(615);
    expect(audio.currentTime).toBe(615);

    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(615);
    expect(player.track?.currentTime).toBe(615);

    player.handlePlay();
    audio.currentTime = 628;
    player.persistCurrentTrack();
    expect(player.track?.currentTime).toBe(628);
    expect(JSON.parse(localMap.get(STORAGE_KEY)!).currentTime).toBe(628);
  });

  it('stopIfMatches stops active track without flushing progress and ignores non-matching IDs', () => {
    const audio = createMockAudio(1200, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);
    const flushSpy = vi.spyOn(player, 'flushProgress');

    player.playOrToggle({
      itemId: 'ep-dismiss-1',
      title: 'Episode to Dismiss',
      durationSeconds: 1200,
      skipAutoEnqueue: true,
    });
    player.handlePlay();
    audio.currentTime = 300;
    expect(player.isPlaying).toBe(true);

    // Non-matching IDs leave playback running
    expect(player.stopIfMatches('ep-other')).toBe(false);
    expect(player.stopIfMatches(['ep-a', 'ep-b'])).toBe(false);
    expect(player.track?.itemId).toBe('ep-dismiss-1');
    expect(player.isPlaying).toBe(true);

    // Matching single ID or iterable closes without flushing progress
    expect(player.stopIfMatches(['ep-x', 'ep-dismiss-1'])).toBe(true);
    expect(player.track).toBeNull();
    expect(player.isPlaying).toBe(false);
    expect(audio.pause).toHaveBeenCalled();
    expect(flushSpy).not.toHaveBeenCalled();
  });

  it('re-seeks resumed track on loadedmetadata when real DAI audio duration differs from RSS estimate', () => {
    const audio = createMockAudio(2520, 1); // Real duration 42:00
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // RSS says 30:00 (1800s), saved progress is 50% -> initial preview is 900s
    player.playOrToggle({
      itemId: 'ep-dai-1',
      title: 'DAI Podcast Episode',
      durationSeconds: 1800,
      progress: 0.5,
      skipAutoEnqueue: true,
    });
    expect(player.track?.currentTime).toBe(900);

    // Real metadata reports 42:00 (2520s) -> must seek to 21:00 (1260s)
    player.handleLoadedMetadata();
    expect(audio.currentTime).toBe(1260);
    expect(player.track?.currentTime).toBe(1260);
    expect(player.track?.duration).toBe(2520);
  });
});
