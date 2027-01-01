import type { EntryKind } from '../../api/types';
import { clampPlaybackSpeed } from '../../utils/playbackTrim';
import { safeHttpHref, safeImageSrc } from '../../utils/urlSecurity';

export const STORAGE_KEY = 'roche_active_audio_v1';
export const GLOBAL_RATE_KEY = 'roche_audio_default_rate_v1';

export type AudioMediaCategory = 'spoken_word' | 'music';

export function audioMediaCategoryForEntryKind(kind?: EntryKind | null): AudioMediaCategory {
  return kind === 'song' ? 'music' : 'spoken_word';
}

export function normalizeAudioMediaCategory(raw: unknown): AudioMediaCategory {
  return raw === 'music' ? 'music' : 'spoken_word';
}

export interface AudioTrack {
  itemId: string;
  feedId: string | null;
  title: string;
  /** Live server-sanitized title HTML (in-memory only; never hydrated from browser storage). */
  titleHtml?: string | null;
  feed: string;
  src: string;
  audioUrl: string | null;
  artworkUrl: string | null;
  artworkFallbackUrl?: string | null;
  mediaCategory: AudioMediaCategory;
  currentTime: number;
  duration: number;
  rate: number;
  savedAtMs?: number;
}

function resolveStorage(kind: 'localStorage' | 'sessionStorage'): Storage | null {
  try {
    const fromWindow = typeof window !== 'undefined' ? window[kind] : undefined;
    if (fromWindow && typeof fromWindow.getItem === 'function') return fromWindow;
    const fromGlobal = typeof globalThis !== 'undefined' ? globalThis[kind] : undefined;
    if (fromGlobal && typeof fromGlobal.getItem === 'function') return fromGlobal;
  } catch {
    // Ignore storage access errors (e.g., disabled storage / SecurityError)
  }
  return null;
}

export function loadSavedGlobalRate(): number {
  if (typeof window === 'undefined') return 1;
  try {
    const raw = window.localStorage?.getItem(GLOBAL_RATE_KEY);
    if (!raw) return 1;
    const parsed = Number(raw);
    return Number.isFinite(parsed) ? clampPlaybackSpeed(parsed) : 1;
  } catch {
    return 1;
  }
}

export function saveGlobalRate(next: number): number {
  const clamped = clampPlaybackSpeed(next);
  if (typeof window !== 'undefined') {
    try {
      window.localStorage?.setItem(GLOBAL_RATE_KEY, String(clamped));
    } catch {
      // Ignore storage quota errors
    }
  }
  return clamped;
}

function parseSavedTrackJson(raw: string, fallbackRate: number): AudioTrack | null {
  try {
    const parsed = JSON.parse(raw) as Partial<AudioTrack>;
    if (
      typeof parsed.itemId !== 'string' ||
      parsed.itemId.length === 0 ||
      typeof parsed.src !== 'string' ||
      !parsed.src.startsWith('/api/v1/items/')
    ) {
      return null;
    }
    const mediaCategory = normalizeAudioMediaCategory(parsed.mediaCategory);
    const restoredRate =
      typeof parsed.rate === 'number' && Number.isFinite(parsed.rate)
        ? clampPlaybackSpeed(parsed.rate)
        : mediaCategory === 'music'
          ? 1
          : fallbackRate;
    const savedAtMs =
      typeof parsed.savedAtMs === 'number' &&
      Number.isFinite(parsed.savedAtMs) &&
      parsed.savedAtMs > 0
        ? parsed.savedAtMs
        : undefined;
    const rawCurrentTime = Number(parsed.currentTime ?? 0);
    const currentTime = Number.isFinite(rawCurrentTime) && rawCurrentTime > 0 ? rawCurrentTime : 0;
    const rawDuration = Number(parsed.duration ?? 0);
    const duration = Number.isFinite(rawDuration) && rawDuration > 0 ? rawDuration : 0;
    return {
      itemId: parsed.itemId,
      feedId: typeof parsed.feedId === 'string' && parsed.feedId ? parsed.feedId : null,
      title: parsed.title ?? 'Audio',
      feed: parsed.feed ?? '',
      src: parsed.src,
      audioUrl: safeHttpHref(parsed.audioUrl),
      artworkUrl: safeImageSrc(parsed.artworkUrl),
      artworkFallbackUrl: safeImageSrc(parsed.artworkFallbackUrl),
      mediaCategory,
      currentTime,
      duration,
      rate: restoredRate,
      ...(savedAtMs !== undefined ? { savedAtMs } : {}),
    };
  } catch {
    return null;
  }
}

export function loadSavedTrack(fallbackRate: number): AudioTrack | null {
  if (typeof window === 'undefined') return null;
  const local = resolveStorage('localStorage');
  const session = resolveStorage('sessionStorage');
  let raw: string | null = null;
  let migratedFromSession = false;
  try {
    raw = local?.getItem(STORAGE_KEY) ?? null;
  } catch {
    raw = null;
  }
  if (!raw && session) {
    try {
      raw = session.getItem(STORAGE_KEY);
      if (raw) migratedFromSession = true;
    } catch {
      raw = null;
    }
  }
  if (!raw) return null;

  const restored = parseSavedTrackJson(raw, fallbackRate);
  if (migratedFromSession) {
    if (restored && local) {
      try {
        local.setItem(STORAGE_KEY, JSON.stringify(restored));
      } catch {
        // Ignore storage quota errors
      }
    }
    try {
      session?.removeItem(STORAGE_KEY);
    } catch {
      // Ignore storage access errors
    }
  }
  return restored;
}

export function persistTrack(track: AudioTrack | null, nowMs?: number | null): void {
  if (!track) return;
  const local = resolveStorage('localStorage');
  if (!local) return;
  try {
    const { titleHtml: _omitHtml, savedAtMs: _existingSavedAt, ...serializable } = track;
    if (nowMs === null) {
      local.setItem(STORAGE_KEY, JSON.stringify(serializable));
      return;
    }
    const stampedAt =
      typeof nowMs === 'number' && Number.isFinite(nowMs) && nowMs > 0 ? nowMs : Date.now();
    local.setItem(STORAGE_KEY, JSON.stringify({ ...serializable, savedAtMs: stampedAt }));
  } catch {
    // Ignore storage quota errors
  }
}

export function clearPersistedTrack(): void {
  const local = resolveStorage('localStorage');
  const session = resolveStorage('sessionStorage');
  if (local) {
    try {
      local.removeItem(STORAGE_KEY);
    } catch {
      // Ignore storage access errors
    }
  }
  if (session) {
    try {
      session.removeItem(STORAGE_KEY);
    } catch {
      // Ignore storage access errors
    }
  }
}

export function syncAudioElementSource(
  audioEl: HTMLAudioElement,
  track: AudioTrack,
  rate: number,
): boolean {
  audioEl.playbackRate = rate;
  const targetHref = new URL(track.src, window.location.origin).href;
  if (audioEl.src !== targetHref) {
    audioEl.src = track.src;
    return true;
  }
  return false;
}
