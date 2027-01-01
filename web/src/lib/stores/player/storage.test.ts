import { afterEach, describe, expect, it, vi } from 'vitest';
import { PLAYBACK_SPEED_MAX } from '../../utils/playbackTrim';
import {
  audioMediaCategoryForEntryKind,
  clearPersistedTrack,
  GLOBAL_RATE_KEY,
  loadSavedGlobalRate,
  loadSavedTrack,
  persistTrack,
  saveGlobalRate,
  STORAGE_KEY,
  type AudioTrack,
} from './storage';

describe('player storage helpers', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('persists and clamps global playback rate in localStorage', () => {
    const store = new Map<string, string>();
    vi.stubGlobal('window', {
      localStorage: {
        getItem: (k: string) => store.get(k) ?? null,
        setItem: (k: string, v: string) => {
          store.set(k, v);
        },
      },
    });

    expect(loadSavedGlobalRate()).toBe(1);
    expect(saveGlobalRate(1.75)).toBe(1.75);
    expect(store.get(GLOBAL_RATE_KEY)).toBe('1.75');
    expect(loadSavedGlobalRate()).toBe(1.75);

    // Clamps out-of-range stored values cleanly
    store.set(GLOBAL_RATE_KEY, '9.9');
    expect(loadSavedGlobalRate()).toBe(PLAYBACK_SPEED_MAX);
    store.set(GLOBAL_RATE_KEY, 'not-a-number');
    expect(loadSavedGlobalRate()).toBe(1);
  });

  it('restores valid persisted tracks from localStorage, stamps savedAtMs, sanitizes URLs, and rejects invalid/unsafe entries', () => {
    const local = new Map<string, string>();
    const sess = new Map<string, string>();
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: {
        getItem: (k: string) => local.get(k) ?? null,
        setItem: (k: string, v: string) => {
          local.set(k, v);
        },
        removeItem: (k: string) => {
          local.delete(k);
        },
      },
      sessionStorage: {
        getItem: (k: string) => sess.get(k) ?? null,
        setItem: (k: string, v: string) => {
          sess.set(k, v);
        },
        removeItem: (k: string) => {
          sess.delete(k);
        },
      },
    });

    const track: AudioTrack = {
      itemId: 'ep-1',
      feedId: 'feed-1',
      title: 'Episode 1',
      titleHtml: 'Episode <i>1</i>',
      feed: 'Show',
      src: '/api/v1/items/ep-1/audio',
      audioUrl: 'https://cdn.example/ep1.mp3',
      artworkUrl: 'javascript:alert(1)',
      artworkFallbackUrl: 'https://cdn.example/show.jpg',
      mediaCategory: 'music',
      currentTime: 42,
      duration: 1200,
      rate: 1.5,
    };

    const stampedAt = 1_750_000_000_000;
    persistTrack(track, stampedAt);
    expect(local.get(STORAGE_KEY)).not.toContain('titleHtml');
    expect(sess.has(STORAGE_KEY)).toBe(false);
    const restored = loadSavedTrack(1);
    const { titleHtml: _omit, ...expectedTrack } = track;
    expect(restored).toEqual({
      ...expectedTrack,
      artworkUrl: null,
      artworkFallbackUrl: 'https://cdn.example/show.jpg',
      savedAtMs: stampedAt,
    });

    // Legacy persisted payloads without mediaCategory default to 'spoken_word' and use fallbackRate
    local.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-legacy',
        src: '/api/v1/items/ep-legacy/audio',
        title: 'Legacy Episode',
      }),
    );
    const legacyRestored = loadSavedTrack(1.75);
    expect(legacyRestored?.mediaCategory).toBe('spoken_word');
    expect(legacyRestored?.rate).toBe(1.75);

    // Persisted music track with missing/invalid rate falls back to 1x rather than podcast globalRate
    local.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'song-missing-rate',
        src: '/api/v1/items/song-missing-rate/audio',
        title: 'Song Without Rate',
        mediaCategory: 'music',
      }),
    );
    const musicRestored = loadSavedTrack(1.75);
    expect(musicRestored?.mediaCategory).toBe('music');
    expect(musicRestored?.rate).toBe(1);

    expect(audioMediaCategoryForEntryKind('song')).toBe('music');
    expect(audioMediaCategoryForEntryKind('podcast_episode')).toBe('spoken_word');
    expect(audioMediaCategoryForEntryKind('article')).toBe('spoken_word');
    expect(audioMediaCategoryForEntryKind(null)).toBe('spoken_word');
    expect(audioMediaCategoryForEntryKind(undefined)).toBe('spoken_word');

    // Rejects tampered non-API src paths
    local.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-2',
        src: 'https://evil.example/evil.mp3',
      }),
    );
    expect(loadSavedTrack(1)).toBeNull();

    // Rejects corrupt JSON cleanly
    local.set(STORAGE_KEY, '{bad json');
    expect(loadSavedTrack(1)).toBeNull();

    // clearPersistedTrack removes from both localStorage and sessionStorage
    local.set(STORAGE_KEY, 'a');
    sess.set(STORAGE_KEY, 'b');
    clearPersistedTrack();
    expect(local.has(STORAGE_KEY)).toBe(false);
    expect(sess.has(STORAGE_KEY)).toBe(false);
  });

  it('migrates legacy sessionStorage track into localStorage and clears sessionStorage', () => {
    const local = new Map<string, string>();
    const sess = new Map<string, string>();
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: {
        getItem: (k: string) => local.get(k) ?? null,
        setItem: (k: string, v: string) => {
          local.set(k, v);
        },
        removeItem: (k: string) => {
          local.delete(k);
        },
      },
      sessionStorage: {
        getItem: (k: string) => sess.get(k) ?? null,
        setItem: (k: string, v: string) => {
          sess.set(k, v);
        },
        removeItem: (k: string) => {
          sess.delete(k);
        },
      },
    });

    sess.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-migrated',
        src: '/api/v1/items/ep-migrated/audio',
        title: 'Legacy Session Episode',
        mediaCategory: 'spoken_word',
        currentTime: 321,
        duration: 900,
        rate: 1.25,
      }),
    );

    const restored = loadSavedTrack(1);
    expect(restored?.itemId).toBe('ep-migrated');
    expect(restored?.currentTime).toBe(321);
    expect(sess.has(STORAGE_KEY)).toBe(false);
    expect(local.has(STORAGE_KEY)).toBe(true);
    expect(JSON.parse(local.get(STORAGE_KEY)!).itemId).toBe('ep-migrated');
  });

  it('clamps negative, NaN, and Infinity restored currentTime and duration values to 0', () => {
    const local = new Map<string, string>();
    vi.stubGlobal('window', {
      location: { origin: 'https://roche.example' },
      localStorage: {
        getItem: (k: string) => local.get(k) ?? null,
        setItem: (k: string, v: string) => {
          local.set(k, v);
        },
        removeItem: (k: string) => {
          local.delete(k);
        },
      },
    });

    local.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-neg',
        src: '/api/v1/items/ep-neg/audio',
        title: 'Negative Timings',
        currentTime: -45,
        duration: -1200,
      }),
    );
    const neg = loadSavedTrack(1);
    expect(neg?.currentTime).toBe(0);
    expect(neg?.duration).toBe(0);

    local.set(
      STORAGE_KEY,
      JSON.stringify({
        itemId: 'ep-inf',
        src: '/api/v1/items/ep-inf/audio',
        title: 'Non-finite Timings',
        currentTime: 'Infinity',
        duration: 'NaN',
      }),
    );
    const inf = loadSavedTrack(1);
    expect(inf?.currentTime).toBe(0);
    expect(inf?.duration).toBe(0);
  });
});
