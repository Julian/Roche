import { untrack } from 'svelte';
import type { EntryKind } from '../api/types';
import { getCastableYouTubeVideoId, smartTube } from '../cast/smarttube.svelte';
import { dearrow, deriveDeArrowToggleState } from '../stores/dearrow.svelte';
import { formatClockDuration } from './format';
import { resolveYoutubeThumbnailFallback } from './thumbnails';
import { safeHttpHref } from './urlSecurity';
import {
  computeVideoResumeSeconds,
  extractYouTubeVideoId,
  isUnmodifiedPrimaryClick,
  isYouTubeUrl,
} from './video';

export interface VideoHeroSource {
  /** Video or entry URL used for DeArrow resolution, fallback thumbs, and SmartTube click fallback. */
  url: string | null | undefined;
  /** External Watch href; defaults to `safeHttpHref(url)`. */
  itemHref?: string | null;
  /** Optional catalog entry kind for castability filtering (`getCastableYouTubeVideoId`). */
  kind?: EntryKind | null;
  /** Pre-resolved YouTube video ID; otherwise extracted from `url` (respecting `kind` if set). */
  youtubeVideoId?: string | null;
  /** Whether the video is a YouTube video; otherwise inferred from `youtubeVideoId` / `url`. */
  isYouTubeVideo?: boolean;
  /** Original plain title before DeArrow substitution. */
  originalTitle: string;
  /** Original HTML title before DeArrow substitution. */
  titleHtml?: string | null;
  /** Whether DeArrow title overrides apply to the displayed primary title (default: `true`). */
  applyDeArrowTitle?: boolean;
  /** Original thumbnail URL before DeArrow substitution. */
  originalThumbnailUrl: string | null;
  /** Explicit fallback thumbnail URL when DeArrow has no fallback; defaults to YouTube fallback. */
  fallbackThumbnailUrl?: string | null;
  /** Channel/author name displayed in the video hero metadata bar. */
  heroChannelName?: string | null;
  /** Channel/author name passed to SmartTube; defaults to `heroChannelName`. */
  castChannelName?: string | null;
  /** Linked reader/entry ID for playback progress tracking and server-side SmartTube resume. */
  itemId?: string | null;
  /** Saved progress fraction `[0, 1]` for resume pills and embed start. */
  readProgress?: number;
  /** Duration in seconds for resume calculations and embed/SmartTube metadata. */
  durationSeconds?: number | null;
  /** Static-image YouTube upload mode (collapsible strip instead of video hero facade). */
  isStaticVideo?: boolean;
  /** Ignore primary thumbnail load failures in DeArrow toggle state (e.g. HTML5 `<video>` poster). */
  ignoreThumbnailFailure?: boolean;
  /** Optional external reset key; when omitted, `resetForNavigation()` bumps an internal key. */
  resetKey?: number;
}

export interface VideoHeroPlayerActions {
  pause: () => void;
  teardownForCast: () => number | undefined;
  seekAndPlay: (startSec: number) => void;
}

export interface VideoHeroControllerOptions {
  getSource: () => VideoHeroSource | null;
  /** Whether a DeArrow thumbnail override is currently visible; defaults to `!embedActive`. */
  isThumbnailVisible?: (embedActive: boolean) => boolean;
  /** Hook called before casting or starting embedded playback (e.g. pause prose/HTML5 media). */
  onPauseOtherMedia?: () => void;
  /** Custom cast implementation (when provided, replaces default `smartTube.playVideo` call). */
  onCast?: (startSeconds?: number) => void;
}

/**
 * Shared Svelte 5 rune controller for YouTube/DeArrow video hero resolution,
 * embedded player lifecycle coordination, and SmartTube cast/queue handoff across
 * `ReaderPage`, `BoardReaderPage`, and `EntryDetailPage`.
 */
export function createVideoHeroController(opts: VideoHeroControllerOptions) {
  class VideoHeroController {
    embedActive = $state(false);
    playing = $state(false);
    failedPrimaryThumbSrc = $state<string | null>(null);
    #internalResetKey = $state(0);
    #actions: VideoHeroPlayerActions | null = null;

    source = $derived(opts.getSource());

    youtubeVideoId = $derived.by(() => {
      const src = this.source;
      if (!src) return null;
      if (src.youtubeVideoId !== undefined) return src.youtubeVideoId ?? null;
      if (src.kind !== undefined) return getCastableYouTubeVideoId(src.url, src.kind);
      return extractYouTubeVideoId(src.url);
    });

    isYouTubeVideo = $derived.by(() => {
      const src = this.source;
      if (!src) return false;
      if (src.isYouTubeVideo !== undefined) return src.isYouTubeVideo;
      if (src.kind !== undefined) return Boolean(this.youtubeVideoId);
      return Boolean(this.youtubeVideoId || isYouTubeUrl(src.url));
    });

    itemHref = $derived.by(() => {
      const src = this.source;
      if (!src) return null;
      return src.itemHref !== undefined ? src.itemHref : safeHttpHref(src.url);
    });

    #ytFallbackThumb = $derived.by(() => {
      const src = this.source;
      return src ? resolveYoutubeThumbnailFallback(src.url, this.youtubeVideoId) : null;
    });

    dearrowState = $derived.by(() => {
      const src = this.source;
      if (!src) return null;
      return dearrow.resolve({
        videoId: this.youtubeVideoId,
        url: src.url,
        originalTitle: src.originalTitle,
        originalThumbnailUrl: src.originalThumbnailUrl ?? this.#ytFallbackThumb,
        titleHtml: src.titleHtml ?? undefined,
      });
    });

    #applyDeArrowTitle = $derived(this.source ? this.source.applyDeArrowTitle !== false : false);

    displayTitlePlain = $derived.by(() => {
      const src = this.source;
      if (!src) return '';
      return this.#applyDeArrowTitle && this.dearrowState
        ? this.dearrowState.title
        : src.originalTitle;
    });

    displayTitleHtml = $derived.by(() => {
      const src = this.source;
      if (!src) return undefined;
      return this.#applyDeArrowTitle && this.dearrowState
        ? this.dearrowState.titleHtml
        : (src.titleHtml ?? undefined);
    });

    heroTitlePlain = $derived(this.displayTitlePlain || this.source?.originalTitle || '');

    thumbnailUrl = $derived(
      this.dearrowState?.thumbnailUrl ?? this.source?.originalThumbnailUrl ?? null,
    );

    fallbackThumbnailUrl = $derived.by(() => {
      if (this.dearrowState?.fallbackThumbnailUrl) {
        return this.dearrowState.fallbackThumbnailUrl;
      }
      if (this.source?.fallbackThumbnailUrl !== undefined) {
        return this.source.fallbackThumbnailUrl;
      }
      const ytFb = this.#ytFallbackThumb;
      return ytFb && ytFb !== this.thumbnailUrl ? ytFb : null;
    });

    dearrowToggle = $derived(
      deriveDeArrowToggleState(this.dearrowState, {
        showTitle: this.#applyDeArrowTitle,
        showThumbnail: opts.isThumbnailVisible
          ? opts.isThumbnailVisible(this.embedActive)
          : !this.embedActive,
        failedThumbnailSrc: this.failedPrimaryThumbSrc,
        ignoreThumbnailFailure: Boolean(this.source?.ignoreThumbnailFailure),
      }),
    );

    canCastYouTube = $derived(Boolean(smartTube.activeDevice && this.youtubeVideoId));
    activeTvDeviceName = $derived(smartTube.activeDevice?.name ?? null);
    heroChannelName = $derived(this.source?.heroChannelName ?? null);
    castChannelName = $derived(
      this.source?.castChannelName !== undefined
        ? this.source.castChannelName
        : (this.source?.heroChannelName ?? null),
    );
    itemId = $derived(this.source?.itemId ?? null);
    readProgress = $derived(this.source?.readProgress ?? 0);
    durationSeconds = $derived(this.source?.durationSeconds ?? null);
    durationDisplay = $derived(formatClockDuration(this.durationSeconds));
    isStaticVideo = $derived(Boolean(this.source?.isStaticVideo));
    resetKey = $derived(this.source?.resetKey ?? this.#internalResetKey);

    bindActions = (actions: VideoHeroPlayerActions): (() => void) => {
      this.#actions = actions;
      return () => {
        if (this.#actions === actions) {
          this.#actions = null;
        }
        untrack(() => {
          this.embedActive = false;
          this.playing = false;
        });
      };
    };

    pause = (): void => {
      this.#actions?.pause();
    };

    teardownForCast = (): number | undefined => this.#actions?.teardownForCast();

    seekAndPlay = (startSec: number): void => {
      this.#actions?.seekAndPlay(startSec);
    };

    notifyPlayStart = (): void => {
      opts.onPauseOtherMedia?.();
    };

    setFailedPrimaryThumb = (failedSrc: string | null): void => {
      this.failedPrimaryThumbSrc = failedSrc;
    };

    toggleDeArrowOriginal = (): void => {
      if (this.dearrowState?.videoId) {
        dearrow.toggleShowOriginal(this.dearrowState.videoId);
      }
    };

    resetForNavigation = (): void => {
      this.failedPrimaryThumbSrc = null;
      this.playing = false;
      this.embedActive = false;
      this.#internalResetKey += 1;
    };

    castVideo = (startSeconds?: number): void => {
      const src = this.source;
      if (!src) return;
      const handoffSec = startSeconds ?? this.teardownForCast();
      opts.onPauseOtherMedia?.();
      if (opts.onCast) {
        opts.onCast(handoffSec);
        return;
      }
      const videoId = this.youtubeVideoId;
      if (!videoId) return;
      const hasExplicitHandoff =
        typeof handoffSec === 'number' && Number.isFinite(handoffSec) && handoffSec >= 0;
      const resolvedStart = hasExplicitHandoff
        ? handoffSec
        : src.itemId
          ? undefined
          : computeVideoResumeSeconds(src.readProgress ?? 0, src.durationSeconds ?? null);
      void smartTube.playVideo({
        videoId,
        itemId: src.itemId ?? null,
        title: src.originalTitle,
        channel: this.castChannelName,
        startSeconds: resolvedStart,
        explicitStart: hasExplicitHandoff,
        duration: src.durationSeconds ?? null,
      });
    };

    queueVideoOnTv = (): void => {
      const src = this.source;
      const videoId = this.youtubeVideoId;
      if (!src || !videoId) return;
      void smartTube.queueVideo({
        videoId,
        itemId: src.itemId ?? null,
        title: src.originalTitle,
        channel: this.castChannelName,
      });
    };

    handleVideoLinkClick = (e: MouseEvent): void => {
      if (!this.source) return;
      if (this.canCastYouTube && isUnmodifiedPrimaryClick(e)) {
        e.preventDefault();
        this.castVideo();
      }
    };
  }

  return new VideoHeroController();
}

export type VideoHeroController = ReturnType<typeof createVideoHeroController>;
