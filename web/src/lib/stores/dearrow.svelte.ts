import { untrack } from 'svelte';
import { SvelteMap, SvelteSet } from 'svelte/reactivity';
import { endpoints } from '../api/endpoints';
import {
  MAX_DEARROW_BATCH_VIDEO_IDS,
  type DeArrowBranding,
  type DeArrowThumbnailSource,
  type DeArrowTitleSource,
} from '../api/types';
import {
  isValidDeArrowVideoId,
  resolveDeArrowPresentation,
} from '../utils/dearrowTitle';
import { safeImageSrc } from '../utils/urlSecurity';
import { resolveYoutubeThumbnailFallback } from '../utils/thumbnails';
import { extractYouTubeVideoId } from '../utils/video';

const DEARROW_STORAGE_KEY = 'roche_dearrow_v1';
const BATCH_DEBOUNCE_MS = 25;
const MAX_CACHED_ENTRIES = 2_000;
const POSITIVE_TTL_MS = 60 * 60 * 1000;
const NOT_FOUND_TTL_MS = 15 * 60 * 1000;
const FAILED_RETRY_COOLDOWN_MS = 2 * 60 * 1000;

interface CachedDeArrowEntry {
  branding: DeArrowBranding | null;
  expiresAtMs: number;
  isTransientFailure: boolean;
}

export interface DeArrowResolveInput {
  url?: string | null;
  videoId?: string | null;
  originalTitle: string;
  originalThumbnailUrl?: string | null;
  titleHtml?: string;
}

export type DeArrowOverrideScope = 'both' | 'title' | 'thumbnail';

export interface DeArrowResolvedItem {
  videoId: string | null;
  title: string;
  titleHtml: string | undefined;
  thumbnailUrl: string | null;
  fallbackThumbnailUrl: string | null;
  titleSource: DeArrowTitleSource;
  thumbnailSource: DeArrowThumbnailSource;
  activeTitleSource: DeArrowTitleSource;
  activeThumbnailSource: DeArrowThumbnailSource;
  hasTitleOverride: boolean;
  hasThumbnailOverride: boolean;
  hasOverride: boolean;
  isShowingOriginal: boolean;
  overrideSummary: string | null;
}

function readStoredEnabled(): boolean {
  if (typeof localStorage === 'undefined') return false;
  try {
    return localStorage.getItem(DEARROW_STORAGE_KEY) === '1';
  } catch {
    return false;
  }
}

function writeStoredEnabled(next: boolean): void {
  if (typeof localStorage === 'undefined') return;
  try {
    localStorage.setItem(DEARROW_STORAGE_KEY, next ? '1' : '0');
  } catch {
    // Ignore storage quota/privacy failures
  }
}

export interface DeArrowToggleState {
  canToggle: boolean;
  scope: DeArrowOverrideScope;
  summary: string | null;
}

export function buildDeArrowOverrideSummary(
  titleSource: DeArrowTitleSource,
  thumbnailSource: DeArrowThumbnailSource,
): string | null {
  const parts: string[] = [];
  if (titleSource === 'crowdsourced') parts.push('crowdsourced title');
  else if (titleSource === 'formatted') parts.push('formatted title');
  if (thumbnailSource === 'crowdsourced') parts.push('crowdsourced thumbnail');
  else if (thumbnailSource === 'fallback_frame') parts.push('video frame thumbnail');
  return parts.length > 0 ? parts.join(' & ') : null;
}

/**
 * Derives scoped "Show original" / "Show DeArrow" toggle visibility, tooltip scope, and summary
 * for surfaces that render a subset of title and/or thumbnail overrides.
 */
export function deriveDeArrowToggleState(
  item: DeArrowResolvedItem | null | undefined,
  opts: {
    showTitle: boolean;
    showThumbnail: boolean;
    failedThumbnailSrc?: string | null;
    ignoreThumbnailFailure?: boolean;
  },
): DeArrowToggleState {
  if (!item?.videoId) {
    return { canToggle: false, scope: 'both', summary: null };
  }
  const hasTitle = Boolean(opts.showTitle && item.hasTitleOverride);
  const activeThumbSafe = safeImageSrc(item.thumbnailUrl);
  const dearrowThumbFailed = Boolean(
    !opts.ignoreThumbnailFailure &&
      !item.isShowingOriginal &&
      activeThumbSafe &&
      opts.failedThumbnailSrc === activeThumbSafe,
  );
  const hasThumb = Boolean(
    opts.showThumbnail && item.hasThumbnailOverride && !dearrowThumbFailed,
  );
  const scope: DeArrowOverrideScope =
    hasTitle && hasThumb ? 'both' : hasTitle ? 'title' : 'thumbnail';
  const summary = buildDeArrowOverrideSummary(
    hasTitle ? item.activeTitleSource : 'original',
    hasThumb ? item.activeThumbnailSource : 'original',
  );
  return { canToggle: hasTitle || hasThumb, scope, summary };
}

function inactiveResult(input: DeArrowResolveInput): DeArrowResolvedItem {
  const originalThumb = input.originalThumbnailUrl?.trim() || null;
  const ytFallback = resolveYoutubeThumbnailFallback(input.url, input.videoId);
  const thumbnailUrl = originalThumb ?? ytFallback;
  const fallbackThumbnailUrl =
    originalThumb && ytFallback && originalThumb !== ytFallback ? ytFallback : null;
  return {
    videoId: null,
    title: input.originalTitle,
    titleHtml: input.titleHtml,
    thumbnailUrl,
    fallbackThumbnailUrl,
    titleSource: 'original',
    thumbnailSource: 'original',
    activeTitleSource: 'original',
    activeThumbnailSource: 'original',
    hasTitleOverride: false,
    hasThumbnailOverride: false,
    hasOverride: false,
    isShowingOriginal: false,
    overrideSummary: null,
  };
}

class DeArrowStore {
  enabled = $state(false);
  #authenticated = $state(true);
  #entries = new SvelteMap<string, CachedDeArrowEntry>();
  #showOriginalIds = new SvelteSet<string>();
  #retryTick = new SvelteMap<string, number>();

  // Non-reactive scheduling state so reading `resolve()` inside `$derived` never mutates `$state`.
  #pendingIds = new Set<string>();
  #inFlightIds = new Set<string>();
  #retryAtById = new Map<string, number>();
  #flushTimer: ReturnType<typeof setTimeout> | null = null;
  #retryTimer: ReturnType<typeof setTimeout> | null = null;
  #activeAbortControllers = new Set<AbortController>();
  #epoch = 0;

  init(): void {
    this.enabled = readStoredEnabled();
  }

  setAuthenticated(next: boolean): void {
    const prev = this.#authenticated;
    this.#authenticated = next;
    if (!next && prev) {
      this.resetSession();
    } else if (!next) {
      this.#abortAndCancelNetwork();
    }
  }

  /**
   * Clears cached branding, in-flight requests, and per-item overrides on logout/401
   * while preserving the user's persisted `enabled` toggle preference.
   */
  resetSession(): void {
    this.#epoch += 1;
    this.#abortAndCancelNetwork();
    this.#entries.clear();
    this.#showOriginalIds.clear();
    this.#retryTick.clear();
  }

  setEnabled(next: boolean): void {
    if (this.enabled === next) return;
    this.enabled = next;
    writeStoredEnabled(next);
    if (!next) {
      this.#epoch += 1;
      this.#abortAndCancelNetwork();
      this.#showOriginalIds.clear();
    } else {
      for (const [id, entry] of this.#entries.entries()) {
        if (entry.isTransientFailure) {
          this.#retryAtById.set(id, entry.expiresAtMs);
        }
      }
      this.#armRetryTimer();
    }
  }

  toggle(): void {
    this.setEnabled(!this.enabled);
  }

  isShowingOriginal(videoId: string | null | undefined): boolean {
    if (!videoId) return false;
    return this.#showOriginalIds.has(videoId);
  }

  toggleShowOriginal(videoId: string | null | undefined): void {
    if (!videoId) return;
    if (this.#showOriginalIds.has(videoId)) {
      this.#showOriginalIds.delete(videoId);
    } else {
      this.#showOriginalIds.add(videoId);
    }
  }

  /**
   * Side-effect-free reactive read of the currently resolved display title (never schedules
   * network requests). Safe to call inside local search filters and event handlers.
   */
  peekTitle(url: string | null | undefined, originalTitle: string): string {
    if (!this.enabled) return originalTitle;
    const videoId = extractYouTubeVideoId(url);
    if (!videoId) return originalTitle;
    const cached = this.#entries.get(videoId);
    if (!cached) return originalTitle;
    const presentation = resolveDeArrowPresentation({
      videoId,
      originalTitle,
      originalThumbnailUrl: null,
      brandingLoaded: true,
      branding: cached.branding,
      showOriginal: this.#showOriginalIds.has(videoId),
    });
    return presentation.display_title;
  }

  /**
   * Proactively queues DeArrow branding fetches for any uncached or expired YouTube URLs
   * without subscribing the caller to cache mutations (e.g., when a client-side filter
   * hides YouTube rows before their row components mount).
   */
  prefetchUrls(urls: Iterable<string | null | undefined>): void {
    if (!this.enabled || !this.#authenticated) return;
    const now = Date.now();
    for (const url of urls) {
      const videoId = extractYouTubeVideoId(url);
      if (!videoId || this.#inFlightIds.has(videoId)) continue;
      const cached = untrack(() => this.#entries.get(videoId));
      if (!cached || now >= cached.expiresAtMs) {
        this.#scheduleFetch(videoId);
      }
    }
  }

  resolve(input: DeArrowResolveInput): DeArrowResolvedItem {
    if (!this.enabled) {
      return inactiveResult(input);
    }

    const explicitId = input.videoId?.trim();
    const videoId =
      explicitId && isValidDeArrowVideoId(explicitId)
        ? explicitId
        : extractYouTubeVideoId(input.url);
    if (!videoId) {
      return inactiveResult(input);
    }

    // Subscribe to per-ID retry tick and auth readiness so mounted items recover after cooldown/login.
    const isAuth = this.#authenticated;
    void this.#retryTick.get(videoId);
    const cached = this.#entries.get(videoId);
    const now = Date.now();
    const isExpired = cached !== undefined && now >= cached.expiresAtMs;

    if (isAuth && (!cached || isExpired) && !this.#inFlightIds.has(videoId)) {
      this.#scheduleFetch(videoId);
    }

    const brandingLoaded = cached !== undefined;
    const showOriginal = this.#showOriginalIds.has(videoId);
    const activePresentation = resolveDeArrowPresentation({
      videoId,
      originalTitle: input.originalTitle,
      originalThumbnailUrl: input.originalThumbnailUrl ?? null,
      brandingLoaded,
      branding: cached?.branding ?? null,
      showOriginal: false,
    });
    const presentation = showOriginal
      ? resolveDeArrowPresentation({
          videoId,
          originalTitle: input.originalTitle,
          originalThumbnailUrl: input.originalThumbnailUrl ?? null,
          brandingLoaded,
          branding: cached?.branding ?? null,
          showOriginal: true,
        })
      : activePresentation;

    const hasTitleOverride =
      activePresentation.title_source !== 'original' &&
      activePresentation.display_title !== input.originalTitle;
    const hasThumbnailOverride =
      activePresentation.thumbnail_source !== 'original' &&
      activePresentation.primary_thumbnail_url !== null;

    return {
      videoId,
      title: presentation.display_title,
      titleHtml: presentation.display_title === input.originalTitle ? input.titleHtml : undefined,
      thumbnailUrl: presentation.primary_thumbnail_url,
      fallbackThumbnailUrl: presentation.fallback_thumbnail_url,
      titleSource: presentation.title_source,
      thumbnailSource: presentation.thumbnail_source,
      activeTitleSource: activePresentation.title_source,
      activeThumbnailSource: activePresentation.thumbnail_source,
      hasTitleOverride,
      hasThumbnailOverride,
      hasOverride: presentation.has_override,
      isShowingOriginal: showOriginal && presentation.has_override,
      overrideSummary: buildDeArrowOverrideSummary(
        activePresentation.title_source,
        activePresentation.thumbnail_source,
      ),
    };
  }

  resolveEntry(
    entry: { id: string; title: string; url?: string | null; thumbnail_url?: string | null },
    titlePlainMap?: Readonly<Record<string, string>>,
    titleHtmlMap?: Readonly<Record<string, string>>,
  ): DeArrowResolvedItem {
    return this.resolve({
      url: entry.url,
      originalTitle: titlePlainMap?.[entry.id] ?? entry.title,
      originalThumbnailUrl: entry.thumbnail_url,
      titleHtml: titleHtmlMap?.[entry.id],
    });
  }

  resolveByVideoId(
    videoId: string | null | undefined,
    originalTitle: string,
    originalThumbnailUrl?: string | null,
    titleHtml?: string,
  ): DeArrowResolvedItem {
    return this.resolve({
      videoId,
      originalTitle,
      originalThumbnailUrl,
      titleHtml,
    });
  }

  #setCacheEntry(videoId: string, entry: CachedDeArrowEntry): void {
    if (this.#entries.has(videoId)) {
      this.#entries.delete(videoId);
    }
    this.#entries.set(videoId, entry);
    while (this.#entries.size > MAX_CACHED_ENTRIES) {
      const oldest = this.#entries.keys().next().value;
      if (oldest === undefined) break;
      this.#entries.delete(oldest);
      this.#retryAtById.delete(oldest);
      this.#retryTick.delete(oldest);
    }
  }

  #scheduleFetch(videoId: string): void {
    this.#pendingIds.add(videoId);
    if (this.#flushTimer !== null) return;
    const epoch = this.#epoch;
    this.#flushTimer = setTimeout(() => {
      this.#flushTimer = null;
      if (epoch !== this.#epoch || !this.enabled || !this.#authenticated) {
        this.#pendingIds.clear();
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
    if (!this.enabled || !this.#authenticated || this.#retryAtById.size === 0) return;

    let soonest = Infinity;
    for (const ts of this.#retryAtById.values()) {
      if (ts < soonest) soonest = ts;
    }
    if (!Number.isFinite(soonest)) return;

    const delayMs = Math.max(0, soonest - Date.now());
    const epoch = this.#epoch;
    this.#retryTimer = setTimeout(() => {
      this.#retryTimer = null;
      if (epoch !== this.#epoch || !this.enabled || !this.#authenticated) return;
      const now = Date.now();
      for (const [id, retryAt] of Array.from(this.#retryAtById.entries())) {
        if (now >= retryAt) {
          this.#retryAtById.delete(id);
          // Wake ONLY mounted consumers subscribed to this specific failed video ID.
          this.#retryTick.set(id, (this.#retryTick.get(id) ?? 0) + 1);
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
    this.#pendingIds.clear();
    this.#inFlightIds.clear();
    this.#retryAtById.clear();
  }

  async #flushPending(epoch: number): Promise<void> {
    if (
      this.#pendingIds.size === 0 ||
      !this.enabled ||
      !this.#authenticated ||
      epoch !== this.#epoch
    ) {
      return;
    }

    const batch = Array.from(this.#pendingIds);
    this.#pendingIds.clear();

    // Mark the entire batch in-flight upfront so resolving chunk 1 never triggers duplicate fetches
    // for remaining chunks (IDs 100..N).
    for (const id of batch) {
      this.#inFlightIds.add(id);
    }

    const ac = new AbortController();
    this.#activeAbortControllers.add(ac);

    try {
      for (let offset = 0; offset < batch.length; offset += MAX_DEARROW_BATCH_VIDEO_IDS) {
        if (epoch !== this.#epoch || !this.enabled || !this.#authenticated || ac.signal.aborted) {
          break;
        }
        const chunk = batch.slice(offset, offset + MAX_DEARROW_BATCH_VIDEO_IDS);
        try {
          const res = await endpoints.dearrow.branding({ video_ids: chunk }, ac.signal);
          if (epoch !== this.#epoch || !this.enabled || !this.#authenticated || ac.signal.aborted) {
            break;
          }
          const failedSet = new Set(res.failed_ids ?? []);
          const now = Date.now();
          for (const id of chunk) {
            const hit = res.entries?.[id] ?? null;
            if (hit) {
              this.#setCacheEntry(id, {
                branding: hit,
                expiresAtMs: now + POSITIVE_TTL_MS,
                isTransientFailure: false,
              });
              this.#retryAtById.delete(id);
            } else if (failedSet.has(id)) {
              const prev = this.#entries.get(id);
              const retryAt = now + FAILED_RETRY_COOLDOWN_MS;
              this.#setCacheEntry(id, {
                branding: prev?.branding ?? null,
                expiresAtMs: retryAt,
                isTransientFailure: true,
              });
              this.#retryAtById.set(id, retryAt);
            } else {
              this.#setCacheEntry(id, {
                branding: null,
                expiresAtMs: now + NOT_FOUND_TTL_MS,
                isTransientFailure: false,
              });
              this.#retryAtById.delete(id);
            }
          }
        } catch {
          if (epoch !== this.#epoch || !this.enabled || !this.#authenticated || ac.signal.aborted) {
            break;
          }
          const retryAt = Date.now() + FAILED_RETRY_COOLDOWN_MS;
          for (const id of chunk) {
            const prev = this.#entries.get(id);
            this.#setCacheEntry(id, {
              branding: prev?.branding ?? null,
              expiresAtMs: retryAt,
              isTransientFailure: true,
            });
            this.#retryAtById.set(id, retryAt);
          }
        }
      }
    } finally {
      this.#activeAbortControllers.delete(ac);
      if (epoch === this.#epoch) {
        for (const id of batch) {
          this.#inFlightIds.delete(id);
        }
        if (this.enabled && this.#authenticated) {
          this.#armRetryTimer();
          if (this.#pendingIds.size > 0 && this.#flushTimer === null) {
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
    this.enabled = false;
    this.#authenticated = true;
    this.#entries.clear();
    this.#showOriginalIds.clear();
    this.#retryTick.clear();
  }
}

export const dearrow = new DeArrowStore();
