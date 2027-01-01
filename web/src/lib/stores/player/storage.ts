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
  /** Live server-sanitized title HTML (in-memory only; never hydrated from sessionStorage). */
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

export function loadSavedTrack(fallbackRate: number): AudioTrack | null {
  if (typeof window === 'undefined' || typeof sessionStorage === 'undefined') return null;
  try {
    const raw = sessionStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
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
      currentTime: Number(parsed.currentTime ?? 0) || 0,
      duration: Number(parsed.duration ?? 0) || 0,
      rate: restoredRate,
    };
  } catch {
    return null;
  }
}

export function persistTrack(track: AudioTrack | null): void {
  if (!track || typeof sessionStorage === 'undefined') return;
  try {
    const { titleHtml: _omitHtml, ...serializable } = track;
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify(serializable));
  } catch {
    // Ignore storage quota errors
  }
}

export function clearPersistedTrack(): void {
  if (typeof sessionStorage === 'undefined') return;
  try {
    sessionStorage.removeItem(STORAGE_KEY);
  } catch {
    // Ignore storage access errors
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
