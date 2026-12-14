import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import type { AudioQueueResponse, Feed, Item } from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { audioQueue } from './audioQueue.svelte';
import { feedPrefs } from './feedPrefs.svelte';
import { player } from './player.svelte';
import { toast } from './toast.svelte';

function makePodcastFeed(id: string, overrides: Partial<Feed> = {}): Feed {
  return {
    id,
    feed_type: 'podcast',
    title: `Podcast ${id}`,
    url: `https://podcast.example/${id}.xml`,
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    unread_count: 0,
    created_at: '2026-01-01T00:00:00Z',
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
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
    created_at: '2026-05-01T10:00:00Z',
  };
}

function queueRes(items: Item[]): AudioQueueResponse {
  const total = items.reduce((s, i) => s + (i.duration ?? 0), 0);
  return {
    items,
    total_count: items.length,
    total_duration_secs: total,
    remaining_duration_secs: total,
  };
}

interface MockAudio {
  src: string;
  currentTime: number;
  duration: number;
  paused: boolean;
  playbackRate: number;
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
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-intro', { skip_intro_secs: 45 }),
    ]);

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
    feedPrefs.syncFromFeeds([
      makePodcastFeed('feed-outro', { skip_ending_secs: 30 }),
    ]);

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
      setActionHandler: vi.fn((action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
        handlers.set(action, handler);
      }),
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

    // Media Session nexttrack advances queue and refreshes metadata
    handlers.get('nexttrack')?.({ action: 'nexttrack' });
    expect(player.track?.itemId).toBe('ep-ms-2');
    expect(mockMediaSession.metadata).toEqual({
      title: 'Media Session Ep 2',
      artist: 'Podcast Show',
      artwork: [],
    });

    // Closing player clears metadata, state, and action handlers
    player.close();
    expect(mockMediaSession.metadata).toBeNull();
    expect(mockMediaSession.playbackState).toBe('none');
    expect(handlers.get('play')).toBeNull();
    expect(handlers.get('pause')).toBeNull();
    expect(handlers.get('nexttrack')).toBeNull();
  });

  it('clears Media Session position state on unknown duration, guards NaN positions, clamps Chromecast rate, and wires nexttrack dynamically', async () => {
    const handlers = new Map<MediaSessionAction, MediaSessionActionHandler | null>();
    const setPositionState = vi.fn();
    const mockMediaSession = {
      metadata: null as { title?: string; artist?: string; artwork?: MediaImage[] } | null,
      playbackState: 'none' as MediaSessionPlaybackState,
      setActionHandler: vi.fn((action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
        handlers.set(action, handler);
      }),
      setPositionState,
    };
    vi.stubGlobal('navigator', { mediaSession: mockMediaSession });

    const audio = createMockAudio(1200, 1);
    player.bindAudioElement(audio as unknown as HTMLAudioElement);

    // 1. With an empty queue, nexttrack is cleared (null) rather than a no-op button
    player.playOrToggle({
      itemId: 'ep-solo',
      title: 'Solo Episode',
      durationSeconds: 1200,
    });
    expect(handlers.get('nexttrack')).toBeNull();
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

    // 5. Loading Up Next dynamically enables nexttrack; resetting queue clears it back to null
    const queued = makeQueuedEpisode('ep-next-up', 'Next Up', 900);
    vi.spyOn(api, 'get').mockResolvedValueOnce(queueRes([queued]));
    await audioQueue.load(true);
    player.syncMediaSessionNextTrack();
    expect(typeof handlers.get('nexttrack')).toBe('function');

    audioQueue.reset();
    player.syncMediaSessionNextTrack();
    expect(handlers.get('nexttrack')).toBeNull();
  });
});
