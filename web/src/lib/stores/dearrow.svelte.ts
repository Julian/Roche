import { SvelteSet } from 'svelte/reactivity';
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
import { DebouncedBatchCache } from './debouncedBatchCache.svelte';

const DEARROW_STORAGE_KEY = 'roche_dearrow_v1';
const BATCH_DEBOUNCE_MS = 25;
const MAX_CACHED_ENTRIES = 2_000;
const POSITIVE_TTL_MS = 60 * 60 * 1000;
const NOT_FOUND_TTL_MS = 15 * 60 * 1000;
const FAILED_RETRY_COOLDOWN_MS = 2 * 60 * 1000;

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
  #showOriginalIds = new SvelteSet<string>();
  #cache = new DebouncedBatchCache<DeArrowBranding>({
    debounceMs: BATCH_DEBOUNCE_MS,
    maxBatchSize: MAX_DEARROW_BATCH_VIDEO_IDS,
    maxEntries: MAX_CACHED_ENTRIES,
    positiveTtlMs: POSITIVE_TTL_MS,
    notFoundTtlMs: NOT_FOUND_TTL_MS,
    failedRetryCooldownMs: FAILED_RETRY_COOLDOWN_MS,
    isEnabled: () => this.enabled,
    onSessionReset: () => this.#showOriginalIds.clear(),
    fetchChunk: async (chunk, signal) => {
      const res = await endpoints.dearrow.branding({ video_ids: chunk }, signal);
      const hits = new Map<string, DeArrowBranding>();
      for (const id of chunk) {
        const hit =
          res.entries && Object.hasOwn(res.entries, id) ? (res.entries[id] ?? null) : null;
        if (hit) hits.set(id, hit);
      }
      return {
        hits,
        failedKeys: new Set(res.failed_ids ?? []),
      };
    },
  });

  init(): void {
    this.enabled = readStoredEnabled();
  }

  setAuthenticated(next: boolean): void {
    this.#cache.setAuthenticated(next);
  }

  setEnabled(next: boolean): void {
    if (this.enabled === next) return;
    this.enabled = next;
    writeStoredEnabled(next);
    if (!next) {
      this.#cache.pauseAndAbort();
      this.#showOriginalIds.clear();
    } else {
      this.#cache.rearmTransientFailures();
    }
  }

  toggle(): void {
    this.setEnabled(!this.enabled);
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
    const cached = this.#cache.peek(videoId);
    if (!cached || this.#showOriginalIds.has(videoId)) return originalTitle;
    const presentation = resolveDeArrowPresentation({
      videoId,
      originalTitle,
      originalThumbnailUrl: null,
      brandingLoaded: true,
      branding: cached.value,
      showOriginal: false,
    });
    return presentation.display_title;
  }

  /**
   * Proactively queues DeArrow branding fetches for any uncached or expired YouTube URLs
   * without subscribing the caller to cache mutations (e.g., when a client-side filter
   * hides YouTube rows before their row components mount).
   */
  prefetchUrls(urls: Iterable<string | null | undefined>): void {
    if (!this.enabled || !this.#cache.authenticated) return;
    const ids: string[] = [];
    for (const url of urls) {
      const videoId = extractYouTubeVideoId(url);
      if (videoId) ids.push(videoId);
    }
    this.#cache.prefetch(ids);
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

    const cached = this.#cache.getOrSchedule(videoId);
    const brandingLoaded = cached !== undefined;
    const showOriginal = this.#showOriginalIds.has(videoId);
    const activePresentation = resolveDeArrowPresentation({
      videoId,
      originalTitle: input.originalTitle,
      originalThumbnailUrl: input.originalThumbnailUrl ?? null,
      brandingLoaded,
      branding: cached?.value ?? null,
      showOriginal: false,
    });

    const hasTitleOverride =
      activePresentation.title_source !== 'original' &&
      activePresentation.display_title !== input.originalTitle;
    const hasThumbnailOverride =
      activePresentation.thumbnail_source !== 'original' &&
      activePresentation.primary_thumbnail_url !== null;

    const originalThumbnailUrl =
      activePresentation.thumbnail_source === 'original'
        ? activePresentation.primary_thumbnail_url
        : activePresentation.fallback_thumbnail_url;
    const title = showOriginal ? input.originalTitle : activePresentation.display_title;
    const thumbnailUrl = showOriginal
      ? originalThumbnailUrl
      : activePresentation.primary_thumbnail_url;
    const fallbackThumbnailUrl = showOriginal ? null : activePresentation.fallback_thumbnail_url;
    const titleSource = showOriginal ? 'original' : activePresentation.title_source;
    const thumbnailSource = showOriginal ? 'original' : activePresentation.thumbnail_source;

    return {
      videoId,
      title,
      titleHtml: title === input.originalTitle ? input.titleHtml : undefined,
      thumbnailUrl,
      fallbackThumbnailUrl,
      titleSource,
      thumbnailSource,
      activeTitleSource: activePresentation.title_source,
      activeThumbnailSource: activePresentation.thumbnail_source,
      hasTitleOverride,
      hasThumbnailOverride,
      hasOverride: activePresentation.has_override,
      isShowingOriginal: showOriginal && activePresentation.has_override,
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

  /** Resets store state cleanly between unit tests. */
  resetForTests(): void {
    this.#cache.resetForTests();
    this.enabled = false;
    this.#showOriginalIds.clear();
  }
}

export const dearrow = new DeArrowStore();
