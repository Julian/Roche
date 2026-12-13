import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import type { AudioQueueResponse, Item } from '../api/types';
import { audioQueue } from './audioQueue.svelte';
import { player } from './player.svelte';
import { toast } from './toast.svelte';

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
    is_favorite: false,
    is_finished: false,
    in_want_to_read: false,
    read_progress: 0,
    read_at: null,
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
    player.close();
    player.bindAudioElement(null);
    audioQueue.reset();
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
});
