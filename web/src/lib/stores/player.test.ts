import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { player } from './player.svelte';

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
});
