import { onMount, untrack } from 'svelte';
import { modals } from '../stores/modals.svelte';
import { player } from '../stores/player.svelte';
import { smartTube } from '../cast/smarttube.svelte';
import {
  DEFAULT_READER_FONT,
  READER_AUTO_FINISH_FRAC,
  READER_SHORT_DWELL_MS,
  handleReaderKeyDown,
  loadReaderFontSize,
  readViewportScrollSnapshot,
  saveReaderFontSize,
  type ScrollProgressSnapshot,
} from './readerProgress';
import { processReaderProse, type TocHeading } from './readerProse';

export interface ReaderDwellOptions {
  showProseTools: () => boolean;
  canAutoTrackScroll: () => boolean;
  hasDwellContent: () => boolean;
  onAutoFinish: () => void | Promise<void>;
  onScrollSnapshot?: (snap: ScrollProgressSnapshot) => void;
  onScrollFraction?: (frac: number, maxScroll: number) => void;
  onFlushProgress?: (keepalive: boolean) => void;
  onStar: () => void | Promise<void>;
  onQueue: () => void | Promise<void>;
  onDismiss: () => void | Promise<void>;
  getDiscussionHref?: () => string | null;
  onBack: () => void;
  hasChapterNav?: () => boolean;
  onPrevChapter?: () => void;
  onNextChapter?: () => void;
  onOpenSearch?: () => void;
  closeSearchPanel?: () => boolean;
  onProseVideoPlay?: () => void;
  /** Injectable viewport metrics for unit tests; defaults to `window`/`document`. */
  getScrollSnapshot?: () => ScrollProgressSnapshot;
  /** Injectable visibility check for unit tests; defaults to `document.visibilityState === 'visible'`. */
  isDocumentVisible?: () => boolean;
  /** Injectable storage for font-size persistence in unit tests. */
  storage?: Pick<Storage, 'getItem' | 'setItem'> | null;
}

function defaultIsDocumentVisible(): boolean {
  return typeof document !== 'undefined' && document.visibilityState === 'visible';
}

export class ReaderDwellController {
  fontSizeIdx = $state(DEFAULT_READER_FONT);
  readPct = $state(0);
  tocItems = $state<TocHeading[]>([]);
  activeTocId = $state<string | null>(null);

  #options: ReaderDwellOptions;
  #shortDwellTimer: ReturnType<typeof setTimeout> | null = null;
  #pauseProseVideos: (() => void) | null = null;
  #updateVideoPosterLabels: ((tvDeviceName: string | null) => void) | null = null;
  #unmounted = false;

  constructor(options: ReaderDwellOptions) {
    this.#options = options;
  }

  initFontSize(): void {
    this.fontSizeIdx = loadReaderFontSize(this.#options.storage);
  }

  adjustFont = (delta: number): void => {
    this.fontSizeIdx = saveReaderFontSize(this.fontSizeIdx + delta, this.#options.storage);
  };

  clearShortDwell(): void {
    if (this.#shortDwellTimer !== null) {
      clearTimeout(this.#shortDwellTimer);
      this.#shortDwellTimer = null;
    }
  }

  resetReadPct(): void {
    this.readPct = 0;
  }

  recomputeReadPct(): number {
    const snap = this.#getScrollSnapshot();
    this.readPct = snap.pct;
    return snap.maxScroll;
  }

  scheduleShortDwell(): void {
    this.clearShortDwell();
    if (this.#unmounted) return;
    this.#shortDwellTimer = setTimeout(() => {
      this.#shortDwellTimer = null;
      if (this.#unmounted || !this.#isDocumentVisible()) {
        return;
      }
      if (!this.#options.canAutoTrackScroll() || !this.#options.hasDwellContent()) return;
      const snap = this.#getScrollSnapshot();
      if (snap.isShortPage) {
        void this.#options.onAutoFinish();
      }
    }, READER_SHORT_DWELL_MS);
  }

  handleScroll = (): void => {
    const snap = this.#getScrollSnapshot();
    if (!this.#options.hasChapterNav?.()) {
      this.readPct = snap.pct;
    }
    this.#options.onScrollSnapshot?.(snap);
    if (!this.#options.canAutoTrackScroll() || snap.isShortPage) return;
    if (snap.frac >= READER_AUTO_FINISH_FRAC) {
      void this.#options.onAutoFinish();
    } else {
      this.#options.onScrollFraction?.(snap.frac, snap.maxScroll);
    }
  };

  handlePageHide = (): void => {
    this.#options.onFlushProgress?.(true);
  };

  handleKeyDown = (e: KeyboardEvent): void => {
    const chapterNavEnabled = this.#options.hasChapterNav?.() ?? false;
    handleReaderKeyDown(e, {
      modalOpen: modals.anyOpen,
      showProseTools: this.#options.showProseTools(),
      adjustFont: this.adjustFont,
      onStar: () => void this.#options.onStar(),
      onQueue: () => void this.#options.onQueue(),
      onDismiss: () => void this.#options.onDismiss(),
      getDiscussionHref: () => this.#options.getDiscussionHref?.() ?? null,
      onBack: () => this.#options.onBack(),
      onPrevChapter: chapterNavEnabled ? this.#options.onPrevChapter : undefined,
      onNextChapter: chapterNavEnabled ? this.#options.onNextChapter : undefined,
      onOpenSearch: chapterNavEnabled ? this.#options.onOpenSearch : undefined,
      closeSearchPanel: chapterNavEnabled ? this.#options.closeSearchPanel : undefined,
    });
  };

  pauseProseVideos = (): void => {
    this.#pauseProseVideos?.();
  };

  syncVideoPosterLabels = (tvDeviceName: string | null): void => {
    this.#updateVideoPosterLabels?.(tvDeviceName);
  };

  bindProse(
    proseEl: HTMLElement | null,
    contentHtml: string | null | undefined,
    opts: { idPrefix?: string; getFallbackTitle: () => string | null | undefined },
  ): (() => void) | undefined {
    this.activeTocId = null;
    this.#pauseProseVideos = null;
    this.#updateVideoPosterLabels = null;
    if (!proseEl || !contentHtml) {
      this.tocItems = [];
      return undefined;
    }
    const result = processReaderProse(proseEl, {
      idPrefix: opts.idPrefix ?? 'sec',
      getFallbackTitle: opts.getFallbackTitle,
      tvDeviceName: untrack(() => smartTube.activeDevice?.name ?? null),
      onYouTubeClick: (e, target) => {
        if (!smartTube.activeDevice) return;
        smartTube.handleYouTubeLinkClick(e, target);
        if (e.defaultPrevented) {
          this.pauseProseVideos();
          this.#options.onProseVideoPlay?.();
        }
      },
      onEmbedPlay: () => {
        if (player.isPlaying) {
          player.pause();
        }
        this.#options.onProseVideoPlay?.();
      },
      onActiveHeadingChange: (id) => {
        this.activeTocId = id;
      },
    });
    this.tocItems = result.tocItems;
    this.#pauseProseVideos = result.pauseVideoEmbeds;
    this.#updateVideoPosterLabels = result.updateVideoPosterLabels;
    return () => {
      if (this.#pauseProseVideos === result.pauseVideoEmbeds) {
        this.#pauseProseVideos = null;
      }
      if (this.#updateVideoPosterLabels === result.updateVideoPosterLabels) {
        this.#updateVideoPosterLabels = null;
      }
      result.cleanup();
    };
  }

  destroy(): void {
    this.#options.onFlushProgress?.(true);
    this.#unmounted = true;
    this.#pauseProseVideos = null;
    this.#updateVideoPosterLabels = null;
    this.clearShortDwell();
  }

  #getScrollSnapshot(): ScrollProgressSnapshot {
    return (this.#options.getScrollSnapshot ?? readViewportScrollSnapshot)();
  }

  #isDocumentVisible(): boolean {
    return (this.#options.isDocumentVisible ?? defaultIsDocumentVisible)();
  }
}

/**
 * Creates a component-scoped `ReaderDwellController` and wires window `scroll`, `keydown`,
 * `pagehide`, and unmount cleanup automatically.
 */
export function createReaderDwell(options: ReaderDwellOptions): ReaderDwellController {
  const controller = new ReaderDwellController(options);
  let wasAudioPlaying = untrack(() => player.isPlaying);
  $effect(() => {
    const audioPlaying = player.isPlaying;
    if (audioPlaying && !wasAudioPlaying) {
      controller.pauseProseVideos();
    }
    wasAudioPlaying = audioPlaying;
  });
  $effect(() => {
    controller.syncVideoPosterLabels(smartTube.activeDevice?.name ?? null);
  });
  onMount(() => {
    controller.initFontSize();
    window.addEventListener('scroll', controller.handleScroll, { passive: true });
    window.addEventListener('keydown', controller.handleKeyDown);
    window.addEventListener('pagehide', controller.handlePageHide);
    controller.handleScroll();
    return () => {
      controller.destroy();
      window.removeEventListener('scroll', controller.handleScroll);
      window.removeEventListener('keydown', controller.handleKeyDown);
      window.removeEventListener('pagehide', controller.handlePageHide);
    };
  });
  return controller;
}
