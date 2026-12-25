import { endpoints } from '../api/endpoints';
import { MAX_BOARD_PREVIEW_BATCH_URLS } from '../api/types';
import { resolveYoutubeThumbnailFallback } from '../utils/thumbnails';
import {
  isNonPublicHost,
  safeHttpHref,
  safeUsableArtworkUrl,
} from '../utils/urlSecurity';
import { extractYouTubeVideoId } from '../utils/video';
import { DebouncedBatchCache } from './debouncedBatchCache.svelte';

const BATCH_DEBOUNCE_MS = 40;
const MAX_CACHED_ENTRIES = 2_000;
const MAX_PREVIEW_URL_LEN = 2_048;
const POSITIVE_TTL_MS = 60 * 60 * 1000;
const NOT_FOUND_TTL_MS = 30 * 60 * 1000;
const FAILED_RETRY_COOLDOWN_MS = 2 * 60 * 1000;

/**
 * Returns the normalized HTTP(S) URL eligible for lazy server-side preview fetching, or `null`
 * when the URL should be skipped (invalid/non-HTTP(S), non-public host, HN self-post, or YouTube
 * video URL which already has a deterministic thumbnail fallback).
 */
export function normalizeEligibleBoardPreviewUrl(rawUrl: string | null | undefined): string | null {
  const safe = safeHttpHref(rawUrl);
  if (!safe) return null;
  let parsed: URL;
  try {
    parsed = new URL(safe);
  } catch {
    return null;
  }
  const host = parsed.hostname.toLowerCase().replace(/\.+$/, '');
  if (isNonPublicHost(host)) return null;
  if (host === 'news.ycombinator.com') {
    const cleanPath = parsed.pathname.replace(/\/+$/, '').toLowerCase();
    if (cleanPath === '/item' || cleanPath === '') return null;
  }
  if (extractYouTubeVideoId(safe) !== null) return null;
  parsed.hash = '';
  if (parsed.href.length > MAX_PREVIEW_URL_LEN) return null;
  return parsed.href;
}

class BoardPreviewsStore {
  #cache = new DebouncedBatchCache<string>({
    debounceMs: BATCH_DEBOUNCE_MS,
    maxBatchSize: MAX_BOARD_PREVIEW_BATCH_URLS,
    maxEntries: MAX_CACHED_ENTRIES,
    positiveTtlMs: POSITIVE_TTL_MS,
    notFoundTtlMs: NOT_FOUND_TTL_MS,
    failedRetryCooldownMs: FAILED_RETRY_COOLDOWN_MS,
    fetchChunk: async (chunk, signal) => {
      const res = await endpoints.boards.previews(chunk, signal);
      const hits = new Map<string, string>();
      const failedKeys = new Set<string>(res.failed_urls ?? []);
      for (const url of chunk) {
        const hasExplicitPreview =
          res.previews !== undefined &&
          Object.prototype.hasOwnProperty.call(res.previews, url);
        const validThumb = hasExplicitPreview ? safeUsableArtworkUrl(res.previews[url]) : null;
        if (validThumb) {
          hits.set(url, validThumb);
        } else if (!hasExplicitPreview) {
          failedKeys.add(url);
        }
      }
      return { hits, failedKeys };
    },
  });

  setAuthenticated(next: boolean): void {
    this.#cache.setAuthenticated(next);
  }

  /**
   * Resolves a board story's preview thumbnail URL, scheduling a debounced batch fetch to
   * `POST /api/v1/boards/previews` when eligible and uncached/expired.
   */
  resolve(url: string | null | undefined, initialThumb?: string | null): string | null {
    const usableInitial = safeUsableArtworkUrl(initialThumb);
    if (usableInitial) return usableInitial;

    const ytFallback = resolveYoutubeThumbnailFallback(url);
    if (ytFallback) return ytFallback;

    const key = normalizeEligibleBoardPreviewUrl(url);
    if (!key) return null;

    return this.#cache.getOrSchedule(key)?.value ?? null;
  }

  /** Resets store state cleanly between unit tests. */
  resetForTests(): void {
    this.#cache.resetForTests();
  }
}

export const boardPreviews = new BoardPreviewsStore();
