import { SvelteMap } from 'svelte/reactivity';
import { endpoints } from '../api/endpoints';
import { MAX_BOARD_PREVIEW_BATCH_URLS } from '../api/types';
import { resolveYoutubeThumbnailFallback } from '../utils/thumbnails';
import {
  isNonPublicHost,
  safeHttpHref,
  safeUsableArtworkUrl,
} from '../utils/urlSecurity';
import { extractYouTubeVideoId } from '../utils/video';

const BATCH_DEBOUNCE_MS = 40;
const MAX_CACHED_ENTRIES = 2_000;
const MAX_PREVIEW_URL_LEN = 2_048;
const POSITIVE_TTL_MS = 60 * 60 * 1000;
const NOT_FOUND_TTL_MS = 30 * 60 * 1000;
const FAILED_RETRY_COOLDOWN_MS = 2 * 60 * 1000;

interface CachedPreviewEntry {
  thumbnailUrl: string | null;
  expiresAtMs: number;
  isTransientFailure: boolean;
}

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
  #authenticated = $state(true);
  #entries = new SvelteMap<string, CachedPreviewEntry>();
  #retryTick = new SvelteMap<string, number>();

  // Non-reactive scheduling state so reading `resolve()` inside `$derived` never mutates `$state`.
  #pendingUrls = new Set<string>();
  #inFlightUrls = new Set<string>();
  #retryAtByUrl = new Map<string, number>();
  #flushTimer: ReturnType<typeof setTimeout> | null = null;
  #retryTimer: ReturnType<typeof setTimeout> | null = null;
  #activeAbortControllers = new Set<AbortController>();
  #epoch = 0;

  setAuthenticated(next: boolean): void {
    const prev = this.#authenticated;
    this.#authenticated = next;
    if (!next && prev) {
      this.resetSession();
    } else if (!next) {
      this.#abortAndCancelNetwork();
    }
  }

  resetSession(): void {
    this.#epoch += 1;
    this.#abortAndCancelNetwork();
    this.#entries.clear();
    this.#retryTick.clear();
  }

  /**
   * Side-effect-free reactive read of a cached preview URL (never schedules a fetch).
   */
  peek(url: string | null | undefined): string | null {
    const ytFallback = resolveYoutubeThumbnailFallback(url);
    if (ytFallback) return ytFallback;
    const key = normalizeEligibleBoardPreviewUrl(url);
    if (!key) return null;
    const cached = this.#entries.get(key);
    return cached?.thumbnailUrl ?? null;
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

    const isAuth = this.#authenticated;
    void this.#retryTick.get(key);
    const cached = this.#entries.get(key);
    const now = Date.now();
    const isExpired = cached !== undefined && now >= cached.expiresAtMs;

    if (isAuth && (!cached || isExpired) && !this.#inFlightUrls.has(key)) {
      this.#scheduleFetch(key);
    }

    return cached?.thumbnailUrl ?? null;
  }

  #setCacheEntry(url: string, entry: CachedPreviewEntry): void {
    if (this.#entries.has(url)) {
      this.#entries.delete(url);
    }
    this.#entries.set(url, entry);
    while (this.#entries.size > MAX_CACHED_ENTRIES) {
      const oldest = this.#entries.keys().next().value;
      if (oldest === undefined) break;
      this.#entries.delete(oldest);
      this.#retryAtByUrl.delete(oldest);
      this.#retryTick.delete(oldest);
    }
  }

  #scheduleFetch(url: string): void {
    this.#pendingUrls.add(url);
    if (this.#flushTimer !== null) return;
    const epoch = this.#epoch;
    this.#flushTimer = setTimeout(() => {
      this.#flushTimer = null;
      if (epoch !== this.#epoch || !this.#authenticated) {
        this.#pendingUrls.clear();
        return;
      }
      void this.#flushPending(epoch);
    }, BATCH_DEBOUNCE_MS);
  }

  #armRetryTimer(): void {
    if (this.#retryTimer !== null) {
      clearTimeout(this.#retryTimer);
      this.#retryTimer = null;
    }
    if (!this.#authenticated || this.#retryAtByUrl.size === 0) return;

    let soonest = Infinity;
    for (const ts of this.#retryAtByUrl.values()) {
      if (ts < soonest) soonest = ts;
    }
    if (!Number.isFinite(soonest)) return;

    const delayMs = Math.max(0, soonest - Date.now());
    const epoch = this.#epoch;
    this.#retryTimer = setTimeout(() => {
      this.#retryTimer = null;
      if (epoch !== this.#epoch || !this.#authenticated) return;
      const now = Date.now();
      for (const [url, retryAt] of Array.from(this.#retryAtByUrl.entries())) {
        if (now >= retryAt) {
          this.#retryAtByUrl.delete(url);
          this.#retryTick.set(url, (this.#retryTick.get(url) ?? 0) + 1);
        }
      }
      this.#armRetryTimer();
    }, delayMs);
  }

  #abortAndCancelNetwork(): void {
    if (this.#flushTimer !== null) {
      clearTimeout(this.#flushTimer);
      this.#flushTimer = null;
    }
    if (this.#retryTimer !== null) {
      clearTimeout(this.#retryTimer);
      this.#retryTimer = null;
    }
    for (const ac of this.#activeAbortControllers) {
      ac.abort();
    }
    this.#activeAbortControllers.clear();
    this.#pendingUrls.clear();
    this.#inFlightUrls.clear();
    this.#retryAtByUrl.clear();
  }

  async #flushPending(epoch: number): Promise<void> {
    if (this.#pendingUrls.size === 0 || !this.#authenticated || epoch !== this.#epoch) {
      return;
    }

    const batch = Array.from(this.#pendingUrls);
    this.#pendingUrls.clear();

    for (const url of batch) {
      this.#inFlightUrls.add(url);
    }

    const ac = new AbortController();
    this.#activeAbortControllers.add(ac);

    try {
      for (let offset = 0; offset < batch.length; offset += MAX_BOARD_PREVIEW_BATCH_URLS) {
        if (epoch !== this.#epoch || !this.#authenticated || ac.signal.aborted) {
          break;
        }
        const chunk = batch.slice(offset, offset + MAX_BOARD_PREVIEW_BATCH_URLS);
        try {
          const res = await endpoints.boards.previews(chunk, ac.signal);
          if (epoch !== this.#epoch || !this.#authenticated || ac.signal.aborted) {
            break;
          }
          const failedSet = new Set(res.failed_urls ?? []);
          const now = Date.now();
          for (const url of chunk) {
            const hasExplicitPreview =
              res.previews !== undefined &&
              Object.prototype.hasOwnProperty.call(res.previews, url);
            const rawThumb = hasExplicitPreview ? res.previews[url] : undefined;
            const validThumb = safeUsableArtworkUrl(rawThumb);

            if (validThumb) {
              this.#setCacheEntry(url, {
                thumbnailUrl: validThumb,
                expiresAtMs: now + POSITIVE_TTL_MS,
                isTransientFailure: false,
              });
              this.#retryAtByUrl.delete(url);
            } else if (failedSet.has(url) || !hasExplicitPreview) {
              const prev = this.#entries.get(url);
              const retryAt = now + FAILED_RETRY_COOLDOWN_MS;
              this.#setCacheEntry(url, {
                thumbnailUrl: prev?.thumbnailUrl ?? null,
                expiresAtMs: retryAt,
                isTransientFailure: true,
              });
              this.#retryAtByUrl.set(url, retryAt);
            } else {
              this.#setCacheEntry(url, {
                thumbnailUrl: null,
                expiresAtMs: now + NOT_FOUND_TTL_MS,
                isTransientFailure: false,
              });
              this.#retryAtByUrl.delete(url);
            }
          }
        } catch {
          if (epoch !== this.#epoch || !this.#authenticated || ac.signal.aborted) {
            break;
          }
          const retryAt = Date.now() + FAILED_RETRY_COOLDOWN_MS;
          for (const url of chunk) {
            const prev = this.#entries.get(url);
            this.#setCacheEntry(url, {
              thumbnailUrl: prev?.thumbnailUrl ?? null,
              expiresAtMs: retryAt,
              isTransientFailure: true,
            });
            this.#retryAtByUrl.set(url, retryAt);
          }
        }
      }
    } finally {
      this.#activeAbortControllers.delete(ac);
      if (epoch === this.#epoch) {
        for (const url of batch) {
          this.#inFlightUrls.delete(url);
        }
        if (this.#authenticated) {
          this.#armRetryTimer();
          if (this.#pendingUrls.size > 0 && this.#flushTimer === null) {
            this.#flushTimer = setTimeout(() => {
              this.#flushTimer = null;
              void this.#flushPending(epoch);
            }, BATCH_DEBOUNCE_MS);
          }
        }
      }
    }
  }

  /** Resets store state cleanly between unit tests. */
  resetForTests(): void {
    this.#epoch += 1;
    this.#abortAndCancelNetwork();
    this.#authenticated = true;
    this.#entries.clear();
    this.#retryTick.clear();
  }
}

export const boardPreviews = new BoardPreviewsStore();
