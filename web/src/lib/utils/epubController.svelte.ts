import { onDestroy, tick } from 'svelte';
import { apiErrorMessage, sendEpubProgressBeacon } from '../api/client';
import { endpoints } from '../api/endpoints';
import type {
  EpubPackage,
  EpubPackageResponse,
  EpubReadingPosition,
  EpubRenderedChapter,
  EpubSearchMatch,
  EpubSearchResponse,
  EpubSpineItem,
  EpubTocEntry,
} from '../api/types';
import {
  MAX_NON_FINISH_PROGRESS,
  computeWeightedBookProgress,
  estimateRemainingBookMinutes,
  findActiveEpubTocIndex,
  findNextLinearSpineIndex,
  findPrevLinearSpineIndex,
  getLinearPositionInfo,
  isLastLinearSpineIndex,
  normalizeEpubFragmentId,
  parseEpubInternalHref,
  resolveChapterDisplayTitle,
  resolveInitialSpineIndex,
  type EpubLinearPosition,
} from './epubReader';
import {
  READER_AUTO_FINISH_FRAC,
  READER_SHORT_DWELL_MS,
  readViewportScrollSnapshot,
  type ScrollProgressSnapshot,
} from './readerProgress';
import { RouteFetch } from './routeFetch.svelte';

const MAX_CACHED_CHAPTERS = 8;
const MAX_JUMP_HISTORY = 20;
const PROGRESS_DEBOUNCE_MS = 1_200;
const MIN_PERSIST_CHAPTER_DELTA = 0.02;
const DEFAULT_SEARCH_LIMIT = 50;
const IMAGE_RESTORE_WINDOW_MS = 1_500;
const SMOOTH_SCROLL_GUARD_MS = 450;

export interface EpubJumpLocation {
  spineIndex: number;
  chapterProgress: number;
  fragment: string | null;
  label: string;
}

export interface EpubSearchHighlightRequest {
  spineIndex: number;
  query: string;
  charOffset: number;
  seq: number;
  scrollBehavior: ScrollBehavior;
}

export interface EpubReaderApi {
  epubPackage(id: string, signal?: AbortSignal): Promise<EpubPackageResponse>;
  epubChapter(id: string, spineIndex: number, signal?: AbortSignal): Promise<EpubRenderedChapter>;
  epubSearch(
    id: string,
    q: string,
    limit?: number | null,
    signal?: AbortSignal,
  ): Promise<EpubSearchResponse>;
}

export interface EpubReaderControllerHooks {
  /** Returns true when reading progress may be persisted (e.g. item is in `new` triage state and not busy). */
  canPersistProgress?: () => boolean;
  /** Returns true when auto-finish on the last linear chapter is permitted (not suppressed by Undo). */
  canAutoFinish?: () => boolean;
  /** Called when the reader completes the last linear chapter of the book. */
  onAutoFinish?: (position: EpubReadingPosition) => void | Promise<void>;
  /** Called when navigation requests moving focus to the chapter region landmark. */
  onFocusChapter?: () => void;
  /** Injectable API client for unit tests. */
  api?: EpubReaderApi;
  /** Injectable async settle hook for unit tests; defaults to Svelte `tick()`. */
  afterUpdate?: () => Promise<void>;
  /** Injectable viewport scroll reader for unit tests. */
  getScrollSnapshot?: () => ScrollProgressSnapshot;
  /** Injectable vertical scroll setter for unit tests. */
  scrollToY?: (y: number, behavior?: ScrollBehavior) => void;
  /** Injectable fragment scroll helper for unit tests. */
  scrollToFragment?: (fragmentId: string, behavior?: ScrollBehavior) => boolean;
  /** Injectable visibility check for unit tests. */
  isDocumentVisible?: () => boolean;
  /** Injectable atomic EPUB progress beacon sender for unit tests. */
  sendProgress?: typeof sendEpubProgressBeacon;
}

function defaultScrollToY(y: number, behavior: ScrollBehavior = 'auto'): void {
  if (typeof window !== 'undefined') {
    window.scrollTo({ top: Math.max(0, Math.round(y)), behavior });
  }
}

/**
 * Looks up a sanitized fragment target strictly inside `proseEl` so untrusted EPUB anchors
 * can never target or scroll Roche's own host UI chrome.
 */
export function findFragmentElementInProse(
  proseEl: HTMLElement | null,
  fragmentId: string,
): HTMLElement | null {
  if (!proseEl || typeof document === 'undefined') return null;
  const clean = normalizeEpubFragmentId(fragmentId);
  if (!clean) return null;

  const candidates = clean.startsWith('prose-') ? [clean] : [`prose-${clean}`, clean];
  for (const id of candidates) {
    const direct = document.getElementById(id);
    if (direct && proseEl.contains(direct)) {
      return direct;
    }
  }
  return null;
}

function focusFragmentTarget(el: HTMLElement): void {
  if (typeof el.focus !== 'function') return;
  if (!el.hasAttribute('tabindex')) {
    el.setAttribute('tabindex', '-1');
  }
  el.focus({ preventScroll: true });
}

function defaultIsDocumentVisible(): boolean {
  return typeof document !== 'undefined' && document.visibilityState === 'visible';
}

export interface GoToChapterOptions {
  fragment?: string | null;
  restoreProgress?: number;
  pushHistory?: boolean;
  focusChapter?: boolean;
  focusFragment?: boolean;
  scrollBehavior?: ScrollBehavior;
  searchHighlight?: { query: string; charOffset: number } | null;
  skipFlushPrevious?: boolean;
}

/**
 * Svelte 5 rune state controller for the Web EPUB Reader.
 * Owns package/chapter loading, LRU caching, next-chapter prefetch, scoped fragment jumps &
 * jump history, weighted linear whole-book progress persistence (strictly clamped below the
 * auto-finish threshold for non-finish saves), last-chapter auto-finish, and in-book search.
 */
export class EpubReaderController {
  pkgResponse = $state<EpubPackageResponse | null>(null);
  activeSpineIndex = $state(0);
  chapter = $state<EpubRenderedChapter | null>(null);
  chapterLoading = $state(false);
  chapterError = $state<string | null>(null);
  chapterProgress = $state(0);
  bookProgress = $state(0);
  /** Explicit fragment target (e.g. TOC section or footnote) — cleared once user scrolls away. */
  activeFragment = $state<string | null>(null);
  /** Current scroll-observed TOC subsection fragment in the rendered chapter. */
  activeTocFragment = $state<string | null>(null);
  jumpHistory = $state<EpubJumpLocation[]>([]);
  liveAnnouncement = $state('');

  searchOpen = $state(false);
  searchQuery = $state('');
  searchSubmittedQuery = $state('');
  searchResults = $state<EpubSearchMatch[]>([]);
  searchLoading = $state(false);
  searchError = $state<string | null>(null);
  activeSearchHighlight = $state<EpubSearchHighlightRequest | null>(null);

  readonly #packageFetch = new RouteFetch({
    initialLoading: false,
    fallbackError: 'Unable to load EPUB book.',
  });
  readonly #hooks: EpubReaderControllerHooks;
  readonly #api: EpubReaderApi;
  readonly #chapterCache = new Map<number, EpubRenderedChapter>();

  loading = $derived(this.#packageFetch.loading);
  errorMsg = $derived(this.#packageFetch.error);
  pkg = $derived<EpubPackage | null>(this.pkgResponse?.package ?? null);
  spine = $derived<EpubSpineItem[]>(this.pkg?.spine ?? []);
  toc = $derived<EpubTocEntry[]>(this.pkg?.toc ?? []);
  spineWeights = $derived<number[]>(this.pkgResponse?.spine_weights ?? []);
  coverMediaId = $derived<string | null>(this.pkgResponse?.cover_media_id ?? null);
  bookProgressPct = $derived(Math.round(Math.max(0, Math.min(1, this.bookProgress)) * 100));
  prevSpineIndex = $derived(findPrevLinearSpineIndex(this.spine, this.activeSpineIndex));
  nextSpineIndex = $derived(findNextLinearSpineIndex(this.spine, this.activeSpineIndex));
  isLastLinearChapter = $derived(isLastLinearSpineIndex(this.spine, this.activeSpineIndex));
  linearPosition = $derived<EpubLinearPosition | null>(
    getLinearPositionInfo(this.spine, this.activeSpineIndex),
  );
  chapterTitle = $derived(
    this.pkg ? resolveChapterDisplayTitle(this.pkg, this.activeSpineIndex, this.chapter) : '',
  );
  prevChapterTitle = $derived(
    this.pkg && this.prevSpineIndex !== null
      ? resolveChapterDisplayTitle(this.pkg, this.prevSpineIndex, null)
      : null,
  );
  nextChapterTitle = $derived(
    this.pkg && this.nextSpineIndex !== null
      ? resolveChapterDisplayTitle(this.pkg, this.nextSpineIndex, null)
      : null,
  );
  activeTocIndex = $derived(
    findActiveEpubTocIndex(
      this.toc,
      this.activeSpineIndex,
      this.activeTocFragment ?? this.activeFragment,
    ),
  );
  remainingMinutes = $derived(
    estimateRemainingBookMinutes(
      this.spineWeights,
      this.activeSpineIndex,
      this.chapterProgress,
      this.spine,
    ),
  );
  canGoBack = $derived(this.jumpHistory.length > 0);
  lastJumpLabel = $derived(this.jumpHistory.at(-1)?.label ?? null);

  #itemId: string | null = null;
  #lastSavedPosition: EpubReadingPosition | null = null;
  #proseEl: HTMLElement | null = null;
  #sessionGen = 0;
  #chapterGen = 0;
  #highlightSeq = 0;
  #chapterAbort: AbortController | null = null;
  #prefetchAbort: AbortController | null = null;
  #searchAbort: AbortController | null = null;
  #searchGen = 0;
  #restoringScroll = false;
  #restoreReleaseTimer: ReturnType<typeof setTimeout> | null = null;
  #layoutRestoreCleanup: (() => void) | null = null;
  #persistTimer: ReturnType<typeof setTimeout> | null = null;
  #shortDwellTimer: ReturnType<typeof setTimeout> | null = null;
  #pendingPersistBeacon: Promise<void> | null = null;
  #lastPersistedSpine = -1;
  #lastPersistedChapterProgress = -1;
  #lastPersistedFragment: string | null = null;
  #destroyed = false;

  constructor(hooks: EpubReaderControllerHooks = {}) {
    this.#hooks = hooks;
    this.#api = hooks.api ?? endpoints.items;
  }

  get itemId(): string | null {
    return this.#itemId;
  }

  get destroyed(): boolean {
    return this.#destroyed;
  }

  get cachedChapterCount(): number {
    return this.#chapterCache.size;
  }

  setProseElement(el: HTMLElement | null): void {
    this.#proseEl = el;
  }

  setActiveTocFragment(fragment: string | null): void {
    const clean = normalizeEpubFragmentId(fragment);
    this.activeTocFragment = clean;
  }

  /** Cancels any scheduled debounced progress save or short-dwell auto-finish timer. */
  cancelPendingPersist(): void {
    this.#clearPersistTimer();
    this.#clearShortDwellTimer();
  }

  /** Awaits any currently in-flight progress beacon before triage actions (`finish`/`unfinish`/`dismiss`). */
  async waitForPendingPersist(): Promise<void> {
    this.cancelPendingPersist();
    const pending = this.#pendingPersistBeacon;
    if (pending) {
      await pending;
    }
  }

  reset(): void {
    this.flushProgress(true);
    this.#sessionGen += 1;
    this.#chapterGen += 1;
    this.#searchGen += 1;
    this.#abortSubRequests();
    this.#clearTimers();
    this.#stopLayoutRestore();
    this.#packageFetch.reset();
    this.#chapterCache.clear();
    this.#itemId = null;
    this.#lastSavedPosition = null;
    this.pkgResponse = null;
    this.activeSpineIndex = 0;
    this.chapter = null;
    this.chapterLoading = false;
    this.chapterError = null;
    this.chapterProgress = 0;
    this.bookProgress = 0;
    this.activeFragment = null;
    this.activeTocFragment = null;
    this.jumpHistory = [];
    this.liveAnnouncement = '';
    this.searchOpen = false;
    this.searchQuery = '';
    this.searchSubmittedQuery = '';
    this.searchResults = [];
    this.searchLoading = false;
    this.searchError = null;
    this.activeSearchHighlight = null;
    this.#lastPersistedSpine = -1;
    this.#lastPersistedChapterProgress = -1;
    this.#lastPersistedFragment = null;
    this.#restoringScroll = false;
  }

  destroy(): void {
    if (this.#destroyed) return;
    this.flushProgress(true);
    this.#destroyed = true;
    this.#sessionGen += 1;
    this.#chapterGen += 1;
    this.#searchGen += 1;
    this.#abortSubRequests();
    this.#clearTimers();
    this.#stopLayoutRestore();
    this.#packageFetch.destroy();
    this.#chapterCache.clear();
  }

  async loadPackage(itemId: string, savedPosition?: EpubReadingPosition | null): Promise<void> {
    if (this.#destroyed) return;
    this.reset();
    this.#itemId = itemId;
    this.#lastSavedPosition = savedPosition ?? null;
    const sessionSnap = this.#sessionGen;

    await this.#packageFetch.run((signal) => this.#api.epubPackage(itemId, signal), {
      onSuccess: async (resp, signal) => {
        if (signal.aborted || this.#destroyed || this.#sessionGen !== sessionSnap) return;
        this.pkgResponse = resp;
        if (resp.package.spine.length === 0) {
          this.chapterError = 'This EPUB archive contains no readable chapters.';
          return;
        }
        const initialSpine = resolveInitialSpineIndex(resp.package, savedPosition);
        const matchesSaved =
          savedPosition != null &&
          Number.isInteger(savedPosition.spine_index) &&
          savedPosition.spine_index === initialSpine;
        const rawProgress = matchesSaved ? savedPosition.chapter_progress : 0;
        const initialChapterProgress =
          typeof rawProgress === 'number' && Number.isFinite(rawProgress)
            ? Math.max(0, Math.min(1, rawProgress))
            : 0;
        const initialFragment = matchesSaved
          ? normalizeEpubFragmentId(savedPosition.fragment)
          : null;

        // Seed persistence baseline so opening a saved book doesn't immediately re-PATCH the same state.
        this.#lastPersistedSpine = initialSpine;
        this.#lastPersistedChapterProgress = initialChapterProgress;
        this.#lastPersistedFragment = initialFragment;

        this.activeSpineIndex = initialSpine;
        this.chapterProgress = initialChapterProgress;
        this.activeFragment = initialFragment;
        this.activeTocFragment = initialFragment;
        this.bookProgress = computeWeightedBookProgress(
          initialSpine,
          initialChapterProgress,
          resp.spine_weights,
          resp.package.spine.length,
          resp.package.spine,
        );

        // Prefer fractional scroll resume when `chapter_progress > 0.01` so a stale footnote or
        // early section fragment never snaps the reader backwards from e.g. 85% progress.
        const useFragmentRestore = Boolean(initialFragment && initialChapterProgress <= 0.01);
        await this.goToChapter(initialSpine, {
          fragment: useFragmentRestore ? initialFragment : null,
          restoreProgress: useFragmentRestore ? undefined : initialChapterProgress,
          pushHistory: false,
          focusChapter: false,
          skipFlushPrevious: true,
        });
      },
    });
  }

  async retryPackage(): Promise<void> {
    if (!this.#itemId || this.#destroyed) return;
    await this.loadPackage(this.#itemId, this.#lastSavedPosition);
  }

  async retryCurrentChapter(): Promise<void> {
    if (!this.pkg || !this.#itemId || this.pkg.spine.length === 0) return;
    const useFragment = Boolean(this.activeFragment && this.chapterProgress <= 0.01);
    await this.goToChapter(this.activeSpineIndex, {
      fragment: useFragment ? this.activeFragment : null,
      restoreProgress: useFragment ? undefined : this.chapterProgress,
      pushHistory: false,
      focusChapter: false,
      skipFlushPrevious: true,
    });
  }

  async goToChapter(spineIndex: number, opts: GoToChapterOptions = {}): Promise<void> {
    const pkg = this.pkg;
    const itemId = this.#itemId;
    if (!pkg || !itemId || this.#destroyed) return;
    if (!Number.isInteger(spineIndex) || spineIndex < 0 || spineIndex >= pkg.spine.length) return;

    const targetFragment = normalizeEpubFragmentId(opts.fragment);
    const isSameChapter =
      this.chapter !== null &&
      this.chapter.spine_index === spineIndex &&
      !this.chapterLoading &&
      !this.chapterError;

    if (opts.pushHistory && this.chapter !== null && !this.chapterLoading && !this.chapterError) {
      this.#pushJumpHistory();
    }

    if (!opts.skipFlushPrevious && !isSameChapter) {
      this.flushProgress(false);
    }

    this.#clearShortDwellTimer();
    this.#stopLayoutRestore();

    const sessionSnap = this.#sessionGen;
    const chapterGen = ++this.#chapterGen;

    if (isSameChapter) {
      this.activeSpineIndex = spineIndex;
      this.activeFragment = targetFragment;
      if (opts.searchHighlight) {
        this.activeSearchHighlight = {
          spineIndex,
          query: opts.searchHighlight.query,
          charOffset: opts.searchHighlight.charOffset,
          seq: ++this.#highlightSeq,
          scrollBehavior: opts.scrollBehavior ?? 'smooth',
        };
      } else {
        this.activeSearchHighlight = null;
      }
      await this.#restoreChapterPosition(sessionSnap, chapterGen, {
        fragment: targetFragment,
        restoreProgress: opts.searchHighlight
          ? undefined
          : (opts.restoreProgress ?? (targetFragment ? undefined : 0)),
        scrollBehavior: opts.searchHighlight
          ? (opts.scrollBehavior ?? 'smooth')
          : (opts.scrollBehavior ?? 'auto'),
        focusChapter: Boolean(opts.focusChapter),
        focusFragment: Boolean(opts.focusFragment && targetFragment),
        hasSearchHighlight: Boolean(opts.searchHighlight),
        announce: false,
      });
      if (!this.#isChapterTurnCurrent(sessionSnap, chapterGen)) return;
      if (!opts.skipFlushPrevious && !opts.searchHighlight) {
        this.#schedulePersistProgress();
      }
      return;
    }

    this.#chapterAbort?.abort();
    this.#chapterAbort = null;
    this.#prefetchAbort?.abort();
    this.#prefetchAbort = null;

    this.activeSpineIndex = spineIndex;
    this.activeFragment = targetFragment;
    this.activeTocFragment = targetFragment;
    this.chapterError = null;
    // Clear previous chapter's highlight before async load so stale chapter text is never highlighted.
    this.activeSearchHighlight = null;

    const initialRatio =
      typeof opts.restoreProgress === 'number' && Number.isFinite(opts.restoreProgress)
        ? Math.max(0, Math.min(1, opts.restoreProgress))
        : 0;
    this.chapterProgress = initialRatio;
    this.bookProgress = computeWeightedBookProgress(
      spineIndex,
      initialRatio,
      this.spineWeights,
      pkg.spine.length,
      pkg.spine,
    );

    const applyLoadedChapter = async (rendered: EpubRenderedChapter): Promise<void> => {
      if (!this.#isChapterTurnCurrent(sessionSnap, chapterGen)) return;
      this.chapter = rendered;
      this.chapterLoading = false;
      this.chapterError = null;
      if (opts.searchHighlight) {
        this.activeSearchHighlight = {
          spineIndex,
          query: opts.searchHighlight.query,
          charOffset: opts.searchHighlight.charOffset,
          seq: ++this.#highlightSeq,
          scrollBehavior: 'auto',
        };
      }
      await this.#restoreChapterPosition(sessionSnap, chapterGen, {
        fragment: targetFragment,
        restoreProgress: opts.searchHighlight ? undefined : opts.restoreProgress,
        scrollBehavior: opts.scrollBehavior ?? 'auto',
        focusChapter: Boolean(opts.focusChapter),
        focusFragment: Boolean(opts.focusFragment && targetFragment),
        hasSearchHighlight: Boolean(opts.searchHighlight),
        announce: true,
      });
      if (!this.#isChapterTurnCurrent(sessionSnap, chapterGen)) return;
      this.#scheduleNextChapterPrefetch(itemId, sessionSnap, spineIndex);
      if (!opts.skipFlushPrevious) {
        this.#schedulePersistProgress();
      }
    };

    const cached = this.#getCachedChapter(spineIndex);
    if (cached) {
      await applyLoadedChapter(cached);
      return;
    }

    this.chapterLoading = true;
    const abortCtrl = new AbortController();
    this.#chapterAbort = abortCtrl;
    try {
      const rendered = await this.#api.epubChapter(itemId, spineIndex, abortCtrl.signal);
      if (abortCtrl.signal.aborted || !this.#isChapterTurnCurrent(sessionSnap, chapterGen)) {
        return;
      }
      this.#storeCachedChapter(rendered);
      await applyLoadedChapter(rendered);
    } catch (err) {
      if (abortCtrl.signal.aborted || !this.#isChapterTurnCurrent(sessionSnap, chapterGen)) {
        return;
      }
      this.chapterLoading = false;
      this.chapterError = apiErrorMessage(err, 'Unable to load chapter.');
    } finally {
      if (this.#chapterAbort === abortCtrl) {
        this.#chapterAbort = null;
      }
    }
  }

  goToPrevChapter = (): void => {
    if (this.prevSpineIndex === null) return;
    void this.goToChapter(this.prevSpineIndex, {
      pushHistory: false,
      focusChapter: true,
    });
  };

  goToNextChapter = (): void => {
    if (this.nextSpineIndex === null) return;
    void this.goToChapter(this.nextSpineIndex, {
      pushHistory: false,
      focusChapter: true,
    });
  };

  selectTocEntry = (entry: EpubTocEntry): void => {
    if (entry.spine_index === null) return;
    void this.goToChapter(entry.spine_index, {
      fragment: entry.fragment,
      pushHistory: true,
      focusChapter: !entry.fragment,
      focusFragment: Boolean(entry.fragment),
    });
  };

  goBackJump = (): void => {
    if (this.jumpHistory.length === 0) return;
    const prev = this.jumpHistory[this.jumpHistory.length - 1]!;
    const willEmpty = this.jumpHistory.length === 1;
    this.jumpHistory = this.jumpHistory.slice(0, -1);
    const useFragment = Boolean(prev.fragment && prev.chapterProgress <= 0.01);
    void this.goToChapter(prev.spineIndex, {
      fragment: useFragment ? prev.fragment : null,
      restoreProgress: useFragment ? undefined : prev.chapterProgress,
      pushHistory: false,
      focusChapter: willEmpty && !useFragment,
      focusFragment: willEmpty && useFragment,
      scrollBehavior: 'auto',
    });
  };

  /**
   * Called by `ReaderEpubWorkspace` when a search highlight request fails to match any text node
   * in the rendered chapter so the viewport cleanly falls back to the top of the chapter.
   */
  handleSearchHighlightMissing = (): void => {
    if (this.#destroyed) return;
    (this.#hooks.scrollToY ?? defaultScrollToY)(0, 'auto');
  };

  /**
   * Intercepts internal EPUB chapter/footnote links (`#epub-spine-*` and `#prose-*`) inside the
   * rendered chapter prose while leaving external HTTP(S) links untouched for `ReaderLinksController`.
   */
  handleProseClick = (e: MouseEvent): boolean => {
    if (e.defaultPrevented || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return false;
    const target = e.target as Element | null;
    if (!target || typeof target.closest !== 'function') return false;
    const anchor = target.closest('a[href]') as HTMLAnchorElement | null;
    if (!anchor) return false;

    const rawHref = anchor.getAttribute('href');
    const parsed = parseEpubInternalHref(rawHref);
    if (!parsed) return false;

    e.preventDefault();
    if (parsed.kind === 'same_chapter') {
      const scrolled = this.#scrollToScopedFragment(parsed.fragment, 'smooth', true);
      if (scrolled) {
        this.#pushJumpHistory();
        this.activeFragment = parsed.fragment;
        this.#beginScrollRestore(this.#sessionGen, this.#chapterGen, SMOOTH_SCROLL_GUARD_MS);
        this.#schedulePersistProgress();
      }
      return true;
    }

    if (parsed.spineIndex >= 0 && parsed.spineIndex < this.spine.length) {
      void this.goToChapter(parsed.spineIndex, {
        fragment: parsed.fragment,
        pushHistory: true,
        focusChapter: !parsed.fragment,
        focusFragment: Boolean(parsed.fragment),
      });
      return true;
    }
    return false;
  };

  handleScrollSnapshot = (snap: ScrollProgressSnapshot): void => {
    if (
      this.#destroyed ||
      !this.pkg ||
      !this.chapter ||
      this.chapterLoading ||
      this.chapterError ||
      this.chapter.spine_index !== this.activeSpineIndex ||
      this.#restoringScroll
    ) {
      return;
    }

    // Once the user scrolls manually, clear any ephemeral footnote/jump fragment so we don't
    // later snap them back to an old footnote on reopen.
    if (this.activeFragment && this.activeFragment !== this.activeTocFragment) {
      this.activeFragment = null;
    }

    const nextChapterProgress = snap.isShortPage ? 1 : snap.frac;
    this.chapterProgress = nextChapterProgress;
    this.bookProgress = computeWeightedBookProgress(
      this.activeSpineIndex,
      nextChapterProgress,
      this.spineWeights,
      this.spine.length,
      this.spine,
    );

    if (
      this.isLastLinearChapter &&
      !snap.isShortPage &&
      snap.frac >= READER_AUTO_FINISH_FRAC &&
      this.#canAutoFinish()
    ) {
      this.#triggerAutoFinish();
      return;
    }

    if (!this.#canPersistProgress()) return;
    const delta = Math.abs(nextChapterProgress - this.#lastPersistedChapterProgress);
    if (this.activeSpineIndex !== this.#lastPersistedSpine || delta >= MIN_PERSIST_CHAPTER_DELTA) {
      this.#schedulePersistProgress();
    }
  };

  flushProgress = (keepalive: boolean): void => {
    this.#clearPersistTimer();
    if (
      !this.#itemId ||
      !this.pkg ||
      !this.chapter ||
      this.chapterLoading ||
      Boolean(this.chapterError) ||
      this.chapter.spine_index !== this.activeSpineIndex ||
      !this.#canPersistProgress()
    ) {
      return;
    }
    const pos = this.currentPosition();
    const changed =
      pos.spine_index !== this.#lastPersistedSpine ||
      Math.abs(pos.chapter_progress - this.#lastPersistedChapterProgress) >= 0.005 ||
      (pos.fragment ?? null) !== this.#lastPersistedFragment;
    if (!changed) return;
    this.#persistNow(keepalive);
  };

  currentPosition(): EpubReadingPosition {
    return {
      spine_index: this.activeSpineIndex,
      chapter_progress: Number(Math.max(0, Math.min(1, this.chapterProgress)).toFixed(4)),
      fragment: this.activeTocFragment ?? this.activeFragment,
    };
  }

  openSearch = (): void => {
    this.searchOpen = true;
  };

  closeSearch = (): boolean => {
    if (!this.searchOpen) return false;
    this.#searchAbort?.abort();
    this.#searchAbort = null;
    this.searchOpen = false;
    this.searchLoading = false;
    this.activeSearchHighlight = null;
    return true;
  };

  toggleSearch = (): void => {
    if (this.searchOpen) {
      this.closeSearch();
    } else {
      this.openSearch();
    }
  };

  clearSearch = (): void => {
    this.#searchAbort?.abort();
    this.#searchAbort = null;
    this.searchQuery = '';
    this.searchSubmittedQuery = '';
    this.searchResults = [];
    this.searchError = null;
    this.searchLoading = false;
    this.activeSearchHighlight = null;
  };

  async runSearch(rawQuery = this.searchQuery): Promise<void> {
    const itemId = this.#itemId;
    const query = rawQuery.trim();
    this.searchQuery = rawQuery;
    if (!itemId || !query) {
      this.clearSearch();
      return;
    }
    this.#searchAbort?.abort();
    const abortCtrl = new AbortController();
    this.#searchAbort = abortCtrl;
    const sessionSnap = this.#sessionGen;
    const searchGen = ++this.#searchGen;

    this.searchLoading = true;
    this.searchError = null;
    this.searchSubmittedQuery = query;
    try {
      const res = await this.#api.epubSearch(itemId, query, DEFAULT_SEARCH_LIMIT, abortCtrl.signal);
      if (
        abortCtrl.signal.aborted ||
        this.#destroyed ||
        this.#sessionGen !== sessionSnap ||
        this.#searchGen !== searchGen
      ) {
        return;
      }
      this.searchResults = res.matches;
      this.searchLoading = false;
    } catch (err) {
      if (
        abortCtrl.signal.aborted ||
        this.#destroyed ||
        this.#sessionGen !== sessionSnap ||
        this.#searchGen !== searchGen
      ) {
        return;
      }
      this.searchLoading = false;
      this.searchError = apiErrorMessage(err, 'Unable to search book.');
    } finally {
      if (this.#searchAbort === abortCtrl) {
        this.#searchAbort = null;
      }
    }
  }

  jumpToSearchMatch = (match: EpubSearchMatch): void => {
    const query = this.searchSubmittedQuery || this.searchQuery.trim();
    void this.goToChapter(match.spine_index, {
      pushHistory: true,
      focusChapter: false,
      searchHighlight: query ? { query, charOffset: match.char_offset } : null,
    });
  };

  #isChapterTurnCurrent(sessionSnap: number, chapterGen: number): boolean {
    return !this.#destroyed && this.#sessionGen === sessionSnap && this.#chapterGen === chapterGen;
  }

  #canPersistProgress(): boolean {
    return this.#hooks.canPersistProgress ? this.#hooks.canPersistProgress() : true;
  }

  #canAutoFinish(): boolean {
    if (!this.#canPersistProgress()) return false;
    return this.#hooks.canAutoFinish ? this.#hooks.canAutoFinish() : true;
  }

  #scrollToScopedFragment(
    fragmentId: string,
    behavior: ScrollBehavior,
    focusTarget: boolean,
  ): boolean {
    if (this.#hooks.scrollToFragment) {
      return this.#hooks.scrollToFragment(fragmentId, behavior);
    }
    const el = findFragmentElementInProse(this.#proseEl, fragmentId);
    if (!el) return false;
    if (typeof el.scrollIntoView === 'function') {
      el.scrollIntoView({ behavior, block: 'start' });
    }
    if (focusTarget) {
      focusFragmentTarget(el);
    }
    return true;
  }

  #pushJumpHistory(): void {
    const entry: EpubJumpLocation = {
      spineIndex: this.activeSpineIndex,
      chapterProgress: this.chapterProgress,
      fragment: this.activeTocFragment ?? this.activeFragment,
      label: this.chapterTitle || `Section ${this.activeSpineIndex + 1}`,
    };
    const next = [...this.jumpHistory, entry];
    this.jumpHistory =
      next.length > MAX_JUMP_HISTORY ? next.slice(next.length - MAX_JUMP_HISTORY) : next;
  }

  #getCachedChapter(spineIndex: number): EpubRenderedChapter | undefined {
    const found = this.#chapterCache.get(spineIndex);
    if (!found) return undefined;
    this.#chapterCache.delete(spineIndex);
    this.#chapterCache.set(spineIndex, found);
    return found;
  }

  #storeCachedChapter(rendered: EpubRenderedChapter): void {
    if (this.#chapterCache.has(rendered.spine_index)) {
      this.#chapterCache.delete(rendered.spine_index);
    }
    this.#chapterCache.set(rendered.spine_index, rendered);
    while (this.#chapterCache.size > MAX_CACHED_CHAPTERS) {
      const oldestKey = this.#chapterCache.keys().next().value;
      if (oldestKey === undefined) break;
      this.#chapterCache.delete(oldestKey);
    }
  }

  #scheduleNextChapterPrefetch(
    itemId: string,
    sessionSnap: number,
    currentSpineIndex: number,
  ): void {
    const nextIdx = findNextLinearSpineIndex(this.spine, currentSpineIndex);
    if (nextIdx === null || this.#chapterCache.has(nextIdx)) return;
    this.#prefetchAbort?.abort();
    const abortCtrl = new AbortController();
    this.#prefetchAbort = abortCtrl;
    void this.#api
      .epubChapter(itemId, nextIdx, abortCtrl.signal)
      .then((rendered) => {
        if (abortCtrl.signal.aborted || this.#destroyed || this.#sessionGen !== sessionSnap) return;
        this.#storeCachedChapter(rendered);
      })
      .catch(() => {});
  }

  async #restoreChapterPosition(
    sessionSnap: number,
    chapterGen: number,
    opts: {
      fragment: string | null;
      restoreProgress?: number;
      scrollBehavior: ScrollBehavior;
      focusChapter: boolean;
      focusFragment: boolean;
      hasSearchHighlight: boolean;
      announce: boolean;
    },
  ): Promise<void> {
    const guardMs = opts.scrollBehavior === 'smooth' ? SMOOTH_SCROLL_GUARD_MS : 60;
    this.#beginScrollRestore(sessionSnap, chapterGen, 0);
    try {
      await (this.#hooks.afterUpdate ?? tick)();
      if (!this.#isChapterTurnCurrent(sessionSnap, chapterGen)) return;

      const scrollToY = this.#hooks.scrollToY ?? defaultScrollToY;
      const snap = (this.#hooks.getScrollSnapshot ?? readViewportScrollSnapshot)();

      let positioned = false;
      if (opts.hasSearchHighlight) {
        // The highlight $effect in ReaderEpubWorkspace owns scrolling the matched <mark> into view.
        positioned = true;
      } else if (opts.fragment) {
        positioned = this.#scrollToScopedFragment(
          opts.fragment,
          opts.scrollBehavior,
          opts.focusFragment,
        );
      }

      if (!positioned) {
        if (
          typeof opts.restoreProgress === 'number' &&
          Number.isFinite(opts.restoreProgress) &&
          opts.restoreProgress > 0.01
        ) {
          const clampedRatio = Math.min(1, opts.restoreProgress);
          if (snap.maxScroll > 0) {
            scrollToY(snap.maxScroll * clampedRatio, 'auto');
          }
          // Re-apply fractional restore as inline EPUB images decode & expand layout height.
          this.#watchLayoutRestore(sessionSnap, chapterGen, clampedRatio);
        } else {
          scrollToY(0, opts.scrollBehavior);
        }
      }

      const afterSnap = (this.#hooks.getScrollSnapshot ?? readViewportScrollSnapshot)();
      const effectiveChapterProgress = afterSnap.isShortPage
        ? 1
        : typeof opts.restoreProgress === 'number' && !opts.fragment
          ? Math.max(0, Math.min(1, opts.restoreProgress))
          : afterSnap.frac;
      this.chapterProgress = effectiveChapterProgress;
      this.bookProgress = computeWeightedBookProgress(
        this.activeSpineIndex,
        effectiveChapterProgress,
        this.spineWeights,
        this.spine.length,
        this.spine,
      );

      if (opts.focusChapter || (opts.focusFragment && !positioned)) {
        this.#hooks.onFocusChapter?.();
      }
      if (opts.announce && this.chapterTitle) {
        const posText = this.linearPosition
          ? ` (${this.linearPosition.current} of ${this.linearPosition.total})`
          : '';
        this.liveAnnouncement = `${this.chapterTitle}${posText}`;
      }

      if (this.isLastLinearChapter && afterSnap.isShortPage && this.#canAutoFinish()) {
        this.#scheduleShortDwellAutoFinish();
      }
    } finally {
      if (this.#isChapterTurnCurrent(sessionSnap, chapterGen)) {
        this.#releaseScrollRestoreSoon(sessionSnap, chapterGen, guardMs);
      }
    }
  }

  #hasIncompleteImages(): boolean {
    if (!this.#proseEl) return false;
    const imgs = this.#proseEl.querySelectorAll('img');
    for (const img of imgs) {
      if (!img.complete) return true;
    }
    return false;
  }

  #watchLayoutRestore(sessionSnap: number, chapterGen: number, targetRatio: number): void {
    this.#stopLayoutRestore();
    if (!this.#proseEl || typeof window === 'undefined' || typeof ResizeObserver === 'undefined') {
      return;
    }
    const proseEl = this.#proseEl;
    const scrollToY = this.#hooks.scrollToY ?? defaultScrollToY;
    const getSnap = this.#hooks.getScrollSnapshot ?? readViewportScrollSnapshot;

    const cancel = (): void => {
      this.#stopLayoutRestore();
    };

    const observer = new ResizeObserver(() => {
      if (!this.#isChapterTurnCurrent(sessionSnap, chapterGen)) {
        cancel();
        return;
      }
      const nextSnap = getSnap();
      if (nextSnap.maxScroll > 0) {
        this.#beginScrollRestore(sessionSnap, chapterGen, 60);
        scrollToY(nextSnap.maxScroll * targetRatio, 'auto');
      }
    });
    observer.observe(proseEl);

    const userEvents = ['wheel', 'touchstart', 'pointerdown', 'keydown'] as const;
    for (const evName of userEvents) {
      window.addEventListener(evName, cancel, { passive: true, once: true });
    }
    const timer = setTimeout(cancel, IMAGE_RESTORE_WINDOW_MS);

    this.#layoutRestoreCleanup = () => {
      clearTimeout(timer);
      observer.disconnect();
      for (const evName of userEvents) {
        window.removeEventListener(evName, cancel);
      }
    };
  }

  #stopLayoutRestore(): void {
    if (this.#layoutRestoreCleanup) {
      this.#layoutRestoreCleanup();
      this.#layoutRestoreCleanup = null;
    }
  }

  #beginScrollRestore(sessionSnap: number, chapterGen: number, autoReleaseMs: number): void {
    this.#restoringScroll = true;
    if (this.#restoreReleaseTimer !== null) {
      clearTimeout(this.#restoreReleaseTimer);
      this.#restoreReleaseTimer = null;
    }
    if (autoReleaseMs > 0) {
      this.#releaseScrollRestoreSoon(sessionSnap, chapterGen, autoReleaseMs);
    }
  }

  #releaseScrollRestoreSoon(sessionSnap: number, chapterGen: number, delayMs: number): void {
    if (this.#restoreReleaseTimer !== null) {
      clearTimeout(this.#restoreReleaseTimer);
    }
    this.#restoreReleaseTimer = setTimeout(() => {
      this.#restoreReleaseTimer = null;
      if (this.#isChapterTurnCurrent(sessionSnap, chapterGen)) {
        this.#restoringScroll = false;
      }
    }, delayMs);
  }

  #scheduleShortDwellAutoFinish(): void {
    this.#clearShortDwellTimer();
    if (this.#destroyed) return;
    const snapSession = this.#sessionGen;
    const snapSpine = this.activeSpineIndex;
    this.#shortDwellTimer = setTimeout(() => {
      this.#shortDwellTimer = null;
      if (
        this.#destroyed ||
        this.#sessionGen !== snapSession ||
        this.activeSpineIndex !== snapSpine ||
        !this.isLastLinearChapter ||
        !this.#canAutoFinish()
      ) {
        return;
      }
      if (!(this.#hooks.isDocumentVisible ?? defaultIsDocumentVisible)()) return;
      if (this.#hasIncompleteImages()) {
        // Re-check once images settle instead of auto-finishing a tall illustrated page early.
        this.#scheduleShortDwellAutoFinish();
        return;
      }
      const snap = (this.#hooks.getScrollSnapshot ?? readViewportScrollSnapshot)();
      if (snap.isShortPage) {
        this.#triggerAutoFinish();
      }
    }, READER_SHORT_DWELL_MS);
  }

  #triggerAutoFinish(): void {
    this.#clearPersistTimer();
    this.#clearShortDwellTimer();
    if (!this.#itemId || !this.pkg || !this.#canAutoFinish()) return;
    this.chapterProgress = 1;
    this.bookProgress = 1;
    const finalPos: EpubReadingPosition = {
      spine_index: this.activeSpineIndex,
      chapter_progress: 1,
      fragment: this.activeTocFragment ?? this.activeFragment,
    };
    this.#lastPersistedSpine = finalPos.spine_index;
    this.#lastPersistedChapterProgress = 1;
    this.#lastPersistedFragment = finalPos.fragment ?? null;
    void this.#hooks.onAutoFinish?.(finalPos);
  }

  #schedulePersistProgress(): void {
    if (!this.#canPersistProgress()) return;
    this.#clearPersistTimer();
    this.#persistTimer = setTimeout(() => {
      this.#persistTimer = null;
      this.flushProgress(false);
    }, PROGRESS_DEBOUNCE_MS);
  }

  #persistNow(keepalive: boolean): void {
    const itemId = this.#itemId;
    if (!itemId) return;
    const pos = this.currentPosition();
    const rawOverall = computeWeightedBookProgress(
      pos.spine_index,
      pos.chapter_progress,
      this.spineWeights,
      this.spine.length,
      this.spine,
    );
    // Strictly clamp ordinary bookmark saves below `READER_AUTO_READ_THRESHOLD` so scrolling
    // into a short colophon/afterword or scrolling after Undo can never silently finish the book.
    const clampedOverall = Math.min(rawOverall, MAX_NON_FINISH_PROGRESS);
    this.#lastPersistedSpine = pos.spine_index;
    this.#lastPersistedChapterProgress = pos.chapter_progress;
    this.#lastPersistedFragment = pos.fragment ?? null;
    const sender = this.#hooks.sendProgress ?? sendEpubProgressBeacon;
    const promise = Promise.resolve(sender(itemId, clampedOverall, pos, keepalive));
    this.#pendingPersistBeacon = promise;
    void promise.finally(() => {
      if (this.#pendingPersistBeacon === promise) {
        this.#pendingPersistBeacon = null;
      }
    });
  }

  #abortSubRequests(): void {
    this.#chapterAbort?.abort();
    this.#chapterAbort = null;
    this.#prefetchAbort?.abort();
    this.#prefetchAbort = null;
    this.#searchAbort?.abort();
    this.#searchAbort = null;
  }

  #clearPersistTimer(): void {
    if (this.#persistTimer !== null) {
      clearTimeout(this.#persistTimer);
      this.#persistTimer = null;
    }
  }

  #clearShortDwellTimer(): void {
    if (this.#shortDwellTimer !== null) {
      clearTimeout(this.#shortDwellTimer);
      this.#shortDwellTimer = null;
    }
  }

  #clearTimers(): void {
    this.#clearPersistTimer();
    this.#clearShortDwellTimer();
    if (this.#restoreReleaseTimer !== null) {
      clearTimeout(this.#restoreReleaseTimer);
      this.#restoreReleaseTimer = null;
    }
  }
}

/**
 * Creates a component-scoped `EpubReaderController` with automatic cleanup on unmount.
 */
export function createEpubReaderController(
  hooks: EpubReaderControllerHooks = {},
): EpubReaderController {
  const controller = new EpubReaderController(hooks);
  onDestroy(() => controller.destroy());
  return controller;
}
