import { onDestroy, tick, untrack } from 'svelte';
import { apiErrorMessage, buildQuery } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  WANT_TO_READ_COLLECTION_ID,
  type CatalogEntry,
  type RankSessionPayload,
} from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
import { router } from '../router.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import { modals } from '../stores/modals.svelte';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import { entryKindListTitle, safeHttpHref } from './format';
import { isInteractiveEnterTarget, shouldIgnoreGlobalShortcut } from './keyboard';
import {
  hitTestRankDrop,
  startPointerReorder,
  type RankDropZone,
} from './pointerReorder';
import {
  MAX_FOCUSED_CUSTOM_ROUNDS,
  MAX_K_DEFAULT,
  MIN_K,
  activeCardCount,
  createRankState,
  dropCardOnTarget,
  excludeCard,
  flattenBuckets,
  focusedSafetyRoundCap,
  isAllTied,
  isCardTied,
  isClusterInSkippedParam,
  jumpCardToSlot,
  manualExcludedIds,
  moveCardDown,
  moveCardUp,
  rankNumbersForBuckets,
  resizeClusterInMemory,
  restoreAllCards,
  restoreCard,
  toggleTieAll,
  toggleTieWithAbove,
  type RankBucketState,
} from './rankModel';
import { RouteFetch } from './routeFetch.svelte';

export const UNDO_EMPTY_SENTINEL = '__empty__';
export const UNDO_STORAGE_PREFIX = 'roche_rank_undo:';

export interface RankSessionControllerHooks {
  getSlug: () => string;
  getBoardEl?: () => HTMLElement | null;
  /** Injectable async settle hook for unit tests; defaults to Svelte `tick()`. */
  afterUpdate?: () => Promise<void>;
}

function parseNonNegativeIntParam(raw: string | null): number {
  if (!raw) return 0;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return 0;
  const parsed = Number.parseInt(trimmed, 10);
  return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : 0;
}

function parseOptionalIntParam(raw: string): number | undefined {
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return undefined;
  const parsed = Number.parseInt(trimmed, 10);
  return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : undefined;
}

function escapeAttrSelector(value: string): string {
  return typeof CSS !== 'undefined' && typeof CSS.escape === 'function'
    ? CSS.escape(value)
    : value.replace(/["\\]/g, '\\$&');
}

function readRankKCookie(): number | null {
  if (typeof document === 'undefined' || typeof document.cookie !== 'string') return null;
  const match = document.cookie.match(/(?:^|;\s*)roche_rank_k=(\d+)/);
  if (!match) return null;
  const parsed = Number.parseInt(match[1]!, 10);
  return parsed >= MIN_K && parsed <= MAX_K_DEFAULT ? parsed : null;
}

function writeRankKCookie(k: number): void {
  if (typeof document === 'undefined') return;
  const clamped = Math.max(MIN_K, Math.min(MAX_K_DEFAULT, k));
  const secure =
    typeof window !== 'undefined' && window.location?.protocol === 'https:' ? '; Secure' : '';
  document.cookie = `roche_rank_k=${clamped}; Path=/; Max-Age=31536000; SameSite=Lax${secure}`;
}

interface RankUndoSnapshot {
  prevExcluded?: string;
  prevCovered?: string;
}

function saveUndoSnapshot(comparisonId: string, snapshot: RankUndoSnapshot): void {
  if (typeof sessionStorage === 'undefined') return;
  try {
    sessionStorage.setItem(`${UNDO_STORAGE_PREFIX}${comparisonId}`, JSON.stringify(snapshot));
  } catch {
    // Ignore storage errors
  }
}

function consumeUndoSnapshot(comparisonId: string): RankUndoSnapshot | null {
  if (typeof sessionStorage === 'undefined') return null;
  try {
    const key = `${UNDO_STORAGE_PREFIX}${comparisonId}`;
    const raw = sessionStorage.getItem(key);
    if (!raw) return null;
    sessionStorage.removeItem(key);
    return JSON.parse(raw) as RankUndoSnapshot;
  } catch {
    return null;
  }
}

/**
 * Svelte 5 rune state controller for `RankPage`: manages URL-synced ranking sessions,
 * canonical URL convergence, tie-bucket/cluster-size mutations, submit/skip/undo transitions,
 * cookie & sessionStorage persistence, focus preservation, keyboard shortcuts, and pointer drag.
 */
export class RankSessionController {
  data = $state<RankSessionPayload | null>(null);
  board = $state<RankBucketState>(createRankState([], [], null));
  preferredK = $state<number>(MAX_K_DEFAULT);
  submitting = $state(false);
  undoing = $state(false);
  transitionIntent = $state<'idle' | 'submitting' | 'skipping' | 'resizing'>('idle');
  enrichingIds = $state<Set<string>>(new Set());

  draggedId = $state<string | null>(null);
  dropTargetId = $state<string | null>(null);
  dropZone = $state<RankDropZone | null>(null);
  rankAnnouncement = $state('');

  readonly #sessionFetch = new RouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load ranking session.',
  });
  readonly #hooks: RankSessionControllerHooks;

  #pendingTransition: {
    addSkipped?: string;
    roundExcluded?: string;
    activeIds?: string;
    previousSearch?: string;
  } | null = null;
  #syncedCanonical: {
    navVersion: number;
    dataRevision: number;
    slug: string;
    search: string;
  } | null = null;
  #abortActiveDrag: (() => void) | null = null;
  #enrichPollController: AbortController | null = null;

  loading = $derived(this.#sessionFetch.loading);
  errorMsg = $derived(this.#sessionFetch.error);
  busy = $derived(this.submitting || this.undoing || this.loading);

  wantParam = $derived(router.route.query.get('want') === 'true');
  kindParam = $derived(router.route.query.get('kind') ?? '');
  focusParam = $derived(router.route.query.get('focus') ?? '');
  roundParam = $derived(parseNonNegativeIntParam(router.route.query.get('round')));
  skipParam = $derived(parseNonNegativeIntParam(router.route.query.get('skip')));
  maxRoundsParam = $derived(router.route.query.get('max_rounds') ?? '');
  minRoundsParam = $derived(router.route.query.get('min_rounds') ?? '');
  doneParam = $derived(router.route.query.get('done') === 'true');
  randomParam = $derived(router.route.query.get('random') ?? '');
  coveredParam = $derived(router.route.query.get('covered') ?? '');
  skippedParam = $derived(router.route.query.get('skipped') ?? '');
  excludedParam = $derived(router.route.query.get('excluded') ?? '');
  kParam = $derived(router.route.query.get('k') ?? '');
  undoCompParam = $derived(router.route.query.get('undo_comp') ?? '');
  undoExcludedParam = $derived(router.route.query.get('undo_excluded'));

  entriesById = $derived.by(() => {
    const map = new Map<string, CatalogEntry>();
    for (const e of this.data?.cluster ?? []) {
      map.set(e.id, e);
    }
    return map;
  });

  loadedMaxK = $derived(this.data?.cluster.length ?? 0);
  activeCount = $derived(activeCardCount(this.board));
  rankNums = $derived(rankNumbersForBuckets(this.board.buckets));
  allTied = $derived(isAllTied(this.board.buckets));
  excludedList = $derived(Array.from(this.board.excluded.entries()));
  manualExcludedCount = $derived(manualExcludedIds(this.board).length);
  hasManualExcluded = $derived(this.manualExcludedCount > 0);
  maxSelectableK = $derived(Math.min(this.data?.total_rows ?? MAX_K_DEFAULT, MAX_K_DEFAULT));
  effectivePreferredK = $derived(Math.max(MIN_K, Math.min(this.maxSelectableK, this.preferredK)));
  sizeCountNote = $derived.by(() => {
    if (this.manualExcludedCount > 0) {
      const denom = Math.max(
        this.activeCount + this.manualExcludedCount,
        Math.min(this.effectivePreferredK, this.loadedMaxK),
      );
      return `${this.activeCount} of ${denom} (${this.manualExcludedCount} excluded)`;
    }
    return null;
  });
  sizeOptions = $derived.by(() => {
    const opts: number[] = [];
    for (let k = MIN_K; k <= this.maxSelectableK; k++) opts.push(k);
    return opts;
  });

  activeCovered = $derived(this.data?.covered ?? this.coveredParam);
  activeSkipped = $derived(this.data?.skipped ?? this.skippedParam);
  activeExcluded = $derived(this.data?.excluded ?? this.excludedParam);

  constructor(hooks: RankSessionControllerHooks) {
    this.#hooks = hooks;
  }

  get slug(): string {
    return this.#hooks.getSlug();
  }

  destroy(): void {
    this.#abortDrag();
    this.#abortEnrichPoll();
    this.#sessionFetch.destroy();
  }

  #abortEnrichPoll(): void {
    this.#enrichPollController?.abort();
    this.#enrichPollController = null;
    if (this.enrichingIds.size > 0) {
      this.enrichingIds = new Set();
    }
  }

  #abortDrag(): void {
    this.#abortActiveDrag?.();
    this.#clearPointerDrag();
  }

  #clearPointerDrag(): void {
    this.draggedId = null;
    this.dropTargetId = null;
    this.dropZone = null;
    this.#abortActiveDrag = null;
  }

  selectCard = (cardId: string): void => {
    if (!this.busy) {
      this.board = { ...this.board, selectedId: cardId };
    }
  };

  buildRankUrl = (
    overrides: Record<string, string | number | boolean | null | undefined>,
  ): string => {
    const base: Record<string, string | number | boolean | null | undefined> = {
      want: this.wantParam ? true : undefined,
      kind: this.kindParam || undefined,
      focus: this.focusParam || undefined,
      round: this.roundParam > 0 ? this.roundParam : undefined,
      skip: this.skipParam > 0 ? this.skipParam : undefined,
      max_rounds: this.maxRoundsParam || undefined,
      min_rounds: this.minRoundsParam || undefined,
      done: this.doneParam ? true : undefined,
      random: this.randomParam || undefined,
      covered: this.activeCovered || undefined,
      skipped: this.activeSkipped || undefined,
      excluded: this.activeExcluded || undefined,
      k: this.kParam || undefined,
      undo_comp: undefined,
      undo_excluded: undefined,
    };
    const merged = { ...base, ...overrides };
    const qs = buildQuery(merged);
    return `/rank/${encodeURIComponent(this.slug)}${qs}`;
  };

  /**
   * Reactive route synchronization entry point intended to be called inside a `$effect`.
   * Tracks route/query/refresh dependencies, skips self-triggered canonical URL rewrites,
   * and triggers `loadSession()` untracked while returning the abort cleanup callback.
   */
  syncFromRoute(): (() => void) | undefined {
    const navVer = router.navVersion;
    const dataRev = refresh.dataRevision;
    const curSlug = this.slug;
    const curSearch = router.search;
    void this.wantParam;
    void this.kindParam;
    void this.focusParam;
    void this.roundParam;
    void this.skipParam;
    void this.maxRoundsParam;
    void this.minRoundsParam;
    void this.doneParam;
    void this.randomParam;
    void this.coveredParam;
    void this.skippedParam;
    void this.excludedParam;
    void this.kParam;
    if (
      this.#syncedCanonical &&
      !this.#pendingTransition &&
      this.#syncedCanonical.navVersion === navVer &&
      this.#syncedCanonical.dataRevision === dataRev &&
      this.#syncedCanonical.slug === curSlug &&
      this.#syncedCanonical.search === curSearch
    ) {
      this.#syncedCanonical = null;
      untrack(() => this.#sessionFetch.reset());
      return undefined;
    }
    this.#syncedCanonical = null;
    untrack(() => {
      void this.loadSession();
    });
    return () => this.#sessionFetch.abort();
  }

  async loadSession(): Promise<void> {
    const transition = this.#pendingTransition;
    this.#pendingTransition = null;
    const curSlug = this.slug;
    const prevData = this.data;
    this.#abortEnrichPoll();
    try {
      await this.#sessionFetch.run(
        (signal) =>
          endpoints.catalog.rankSession(
            curSlug,
            {
              want: this.wantParam ? true : undefined,
              kind: this.kindParam || undefined,
              focus: this.focusParam || undefined,
              round: this.roundParam || undefined,
              skip: this.skipParam || undefined,
              max_rounds: parseOptionalIntParam(this.maxRoundsParam),
              min_rounds: parseOptionalIntParam(this.minRoundsParam),
              done: this.doneParam ? true : undefined,
              random: parseOptionalIntParam(this.randomParam),
              covered: this.coveredParam || undefined,
              skipped: this.skippedParam || undefined,
              excluded: this.excludedParam || undefined,
              add_skipped: transition?.addSkipped,
              round_excluded: transition?.roundExcluded,
              active_ids: transition?.activeIds,
              k: parseOptionalIntParam(this.kParam),
            },
            signal,
          ),
        {
          onSuccess: (payload) => {
            if (
              payload.skip_exhausted &&
              prevData &&
              !prevData.settled &&
              prevData.collection.id === payload.collection.id &&
              prevData.round === payload.round
            ) {
              const notice =
                payload.skip_notice ?? 'No other unskipped combinations left in this session';
              if (transition?.previousSearch !== undefined) {
                const prevParams = new URLSearchParams(transition.previousSearch);
                this.#syncExactSearchParams(prevParams);
              }
              toast.show(notice);
              this.rankAnnouncement = notice;
              return;
            }
            this.data = payload;
            const urlK = parseOptionalIntParam(this.kParam);
            const cookieK = readRankKCookie();
            const requestedK = urlK ?? cookieK ?? MAX_K_DEFAULT;
            this.preferredK = Math.max(MIN_K, Math.min(MAX_K_DEFAULT, requestedK));
            if (transition) {
              this.#syncCanonicalSessionUrl(payload.covered, payload.skipped, payload.excluded);
            }
            this.board = createRankState(
              payload.cluster.map((c) => c.id),
              payload.priority_ids,
              payload.focus_id,
            );
            if (payload.skip_notice) {
              toast.show(payload.skip_notice);
              this.rankAnnouncement = payload.skip_notice;
            }
            this.#abortDrag();
            const kindTitle = payload.kind_filter
              ? entryKindListTitle(payload.kind_filter)
              : null;
            if (payload.want) {
              router.setTitle(
                kindTitle ? `Prioritize: Queue (${kindTitle})` : 'Prioritize: Queue',
              );
            } else {
              router.setTitle(
                kindTitle
                  ? `Rank: ${payload.collection.title} (${kindTitle})`
                  : `Rank: ${payload.collection.title}`,
              );
            }
            if (payload.pending_enrich_ids && payload.pending_enrich_ids.length > 0) {
              this.#schedulePendingEnrichRefresh(payload.pending_enrich_ids);
            }
          },
          onError: () => {
            const slugLower = curSlug.trim().toLowerCase();
            const isQueue =
              this.wantParam ||
              slugLower === 'queue' ||
              slugLower.startsWith('want:') ||
              slugLower === WANT_TO_READ_COLLECTION_ID;
            router.setTitle(isQueue ? 'Prioritize' : 'Rank');
          },
        },
      );
    } finally {
      this.transitionIntent = 'idle';
    }
  }

  #schedulePendingEnrichRefresh(pendingIds: string[]): void {
    const cleanIds = Array.from(new Set(pendingIds.filter(Boolean)));
    if (cleanIds.length === 0) return;
    const ac = new AbortController();
    this.#enrichPollController = ac;
    this.enrichingIds = new Set(cleanIds);

    const pollDelaysMs = [900, 1800, 3000];
    void (async () => {
      try {
        let remaining = [...cleanIds];
        for (const delayMs of pollDelaysMs) {
          if (remaining.length === 0 || ac.signal.aborted || this.#sessionFetch.destroyed) break;
          await new Promise<void>((resolve) => {
            const timer = setTimeout(resolve, delayMs);
            ac.signal.addEventListener(
              'abort',
              () => {
                clearTimeout(timer);
                resolve();
              },
              { once: true },
            );
          });
          if (ac.signal.aborted || this.#sessionFetch.destroyed || !this.data) break;
          const prevData = this.data;
          const prevById = new Map<string, CatalogEntry>();
          for (const e of prevData.cluster) prevById.set(e.id, e);
          if (prevData.focus_row) prevById.set(prevData.focus_row.entry.id, prevData.focus_row.entry);
          for (const nb of prevData.focus_neighbors ?? []) prevById.set(nb.entry.id, nb.entry);

          const fetched = await Promise.all(
            remaining.map(async (id) => {
              try {
                const rich = await endpoints.catalog.entryDetail(id, undefined, ac.signal);
                return { id, rich };
              } catch {
                return null;
              }
            }),
          );
          if (ac.signal.aborted || this.#sessionFetch.destroyed || !this.data) break;

          const entryUpdates = new Map<string, CatalogEntry>();
          const nextTitlePlain = { ...this.data.title_plain };
          const nextTitleHtml = { ...this.data.title_html };
          const nextArtistLinks = { ...this.data.artist_links };
          const stillPending: string[] = [];

          for (const item of fetched) {
            if (!item) continue;
            const { id, rich } = item;
            const sanitizedEntry: CatalogEntry = {
              ...rich.detail.entry,
              creators: rich.creators_plain,
            };
            entryUpdates.set(id, sanitizedEntry);
            nextTitlePlain[id] = rich.title_plain;
            nextTitleHtml[id] = rich.title_html;
            if (rich.artist_links) {
              Object.assign(nextArtistLinks, rich.artist_links);
            }
            const prev = prevById.get(id);
            const changed =
              !prev ||
              sanitizedEntry.thumbnail_url !== prev.thumbnail_url ||
              sanitizedEntry.summary !== prev.summary ||
              sanitizedEntry.title !== prev.title ||
              sanitizedEntry.creators.join('\0') !== prev.creators.join('\0') ||
              rich.title_plain !== prevData.title_plain[id];
            if (!changed) {
              stillPending.push(id);
            }
          }

          if (entryUpdates.size > 0) {
            this.data = {
              ...this.data,
              cluster: this.data.cluster.map((entry) => entryUpdates.get(entry.id) ?? entry),
              focus_row:
                this.data.focus_row && entryUpdates.has(this.data.focus_row.entry.id)
                  ? {
                      ...this.data.focus_row,
                      entry: entryUpdates.get(this.data.focus_row.entry.id)!,
                    }
                  : this.data.focus_row,
              focus_neighbors: this.data.focus_neighbors?.map((nb) =>
                entryUpdates.has(nb.entry.id)
                  ? { ...nb, entry: entryUpdates.get(nb.entry.id)! }
                  : nb,
              ),
              title_plain: nextTitlePlain,
              title_html: nextTitleHtml,
              artist_links: nextArtistLinks,
            };
          }
          remaining = stillPending;
          this.enrichingIds = new Set(remaining);
        }
      } finally {
        if (this.#enrichPollController === ac) {
          this.#enrichPollController = null;
          this.enrichingIds = new Set();
        }
      }
    })();
  }

  handleSwapPair = (): void => {
    if (this.busy || this.activeCount !== MIN_K) return;
    if (this.board.buckets.length === 2) {
      const secondId = this.board.buckets[1]![0];
      if (secondId) {
        const nextBuckets = moveCardUp(this.board.buckets, secondId);
        this.board = { ...this.board, buckets: nextBuckets, selectedId: secondId };
        this.#announceCardPosition(secondId, nextBuckets);
      }
    }
  };

  handlePromoteInPair = async (cardId: string): Promise<void> => {
    if (this.busy || this.activeCount !== MIN_K) return;
    let moved = false;
    if (this.board.buckets.length === 2 && this.board.buckets[1]?.[0] === cardId) {
      const nextBuckets = moveCardUp(this.board.buckets, cardId);
      this.board = { ...this.board, buckets: nextBuckets, selectedId: cardId };
      this.#announceCardPosition(cardId, nextBuckets);
      moved = true;
    } else if (this.board.buckets.length === 1 && this.board.buckets[0]?.length === 2) {
      const pair = this.board.buckets[0];
      const nextBuckets =
        pair[1] === cardId
          ? moveCardUp(this.board.buckets, cardId)
          : toggleTieWithAbove(this.board.buckets, pair[1]!);
      this.board = { ...this.board, buckets: nextBuckets, selectedId: cardId };
      this.#announceCardPosition(cardId, nextBuckets);
      moved = true;
    }
    if (!moved) return;
    await (this.#hooks.afterUpdate ?? tick)();
    if (typeof document === 'undefined') return;
    const swapBtn = document.querySelector<HTMLButtonElement>('.rank-swap-btn');
    if (swapBtn && !swapBtn.disabled) {
      swapBtn.focus();
      return;
    }
    this.#focusCardControl(cardId, ['.js-card-tie', '.rank-card-title a']);
  };

  handleMoveUp = async (cardId: string): Promise<void> => {
    if (this.busy) return;
    const nextBuckets = moveCardUp(this.board.buckets, cardId);
    this.board = { ...this.board, buckets: nextBuckets, selectedId: cardId };
    this.#announceCardPosition(cardId, nextBuckets);
    await this.#preserveMoveFocus(cardId, 'up');
  };

  handleMoveDown = async (cardId: string): Promise<void> => {
    if (this.busy) return;
    const nextBuckets = moveCardDown(this.board.buckets, cardId);
    this.board = { ...this.board, buckets: nextBuckets, selectedId: cardId };
    this.#announceCardPosition(cardId, nextBuckets);
    await this.#preserveMoveFocus(cardId, 'down');
  };

  handleToggleTie = async (cardId: string): Promise<void> => {
    if (this.busy) return;
    const nextBuckets = toggleTieWithAbove(this.board.buckets, cardId);
    this.board = { ...this.board, buckets: nextBuckets, selectedId: cardId };
    this.#announceCardPosition(cardId, nextBuckets);
    await (this.#hooks.afterUpdate ?? tick)();
    if (typeof document === 'undefined') return;
    const tieBtn = document.querySelector<HTMLButtonElement>(
      `.js-rank-card[data-entry-id="${escapeAttrSelector(cardId)}"] .js-card-tie`,
    );
    if (tieBtn && !tieBtn.disabled) {
      tieBtn.focus();
    }
  };

  handleToggleTieAll = (): void => {
    if (this.busy) return;
    const nextBuckets = toggleTieAll(this.board.buckets);
    this.board = { ...this.board, buckets: nextBuckets };
    this.rankAnnouncement = isAllTied(nextBuckets) ? 'All items tied.' : 'All items untied.';
  };

  handleExclude = async (cardId: string): Promise<void> => {
    if (this.busy) return;
    const prevFlat = flattenBuckets(this.board.buckets);
    const idx = prevFlat.indexOf(cardId);
    const title = this.#cardTitle(cardId);
    const nextBoard = excludeCard(this.board, cardId, 'manual');
    if (nextBoard === this.board) return;
    this.board = nextBoard;
    this.rankAnnouncement = `Left ${title} out of this comparison.`;
    const nextFlat = flattenBuckets(nextBoard.buckets);
    const targetId = nextFlat[Math.min(Math.max(0, idx), nextFlat.length - 1)];
    await (this.#hooks.afterUpdate ?? tick)();
    if (targetId) {
      this.#focusCardControl(targetId, [
        '.js-card-exclude',
        '.js-card-up',
        '.js-card-down',
        '.js-card-tie',
        '.rank-card-title a',
      ]);
    }
  };

  handleRestore = async (cardId: string): Promise<void> => {
    if (this.busy) return;
    const prevExcluded = Array.from(this.board.excluded.keys());
    const exIdx = prevExcluded.indexOf(cardId);
    const title = this.#cardTitle(cardId);
    const nextBoard = restoreCard(this.board, cardId);
    if (nextBoard === this.board) return;
    this.board = nextBoard;
    const nextActive = activeCardCount(nextBoard);
    if (nextActive > this.preferredK) {
      this.preferredK = Math.min(MAX_K_DEFAULT, nextActive);
      writeRankKCookie(this.preferredK);
    }
    this.rankAnnouncement = `Restored ${title} to the comparison.`;
    await (this.#hooks.afterUpdate ?? tick)();
    if (typeof document === 'undefined') return;
    const remExcluded = Array.from(nextBoard.excluded.keys());
    if (remExcluded.length > 0) {
      const nextChipId = remExcluded[Math.min(Math.max(0, exIdx), remExcluded.length - 1)]!;
      const chip = document.querySelector<HTMLButtonElement>(
        `.js-rank-restore-chip[data-restore-id="${escapeAttrSelector(nextChipId)}"]`,
      );
      chip?.focus();
    } else {
      this.#focusCardControl(cardId, ['.js-card-up', '.js-card-down', '.js-card-exclude']);
    }
  };

  handleRestoreAll = async (): Promise<void> => {
    if (this.busy || this.board.excluded.size === 0) return;
    const count = this.board.excluded.size;
    const firstRestoredId = Array.from(this.board.excluded.keys())[0] ?? null;
    const nextBoard = restoreAllCards(this.board);
    this.board = nextBoard;
    const nextActive = activeCardCount(nextBoard);
    if (nextActive > this.preferredK) {
      this.preferredK = Math.min(MAX_K_DEFAULT, nextActive);
      writeRankKCookie(this.preferredK);
    }
    this.rankAnnouncement = `Restored ${count === 1 ? '1 item' : `all ${count} items`} to the comparison.`;
    await (this.#hooks.afterUpdate ?? tick)();
    const targetId = firstRestoredId ?? flattenBuckets(nextBoard.buckets)[0];
    if (targetId) {
      this.#focusCardControl(targetId, ['.js-card-up', '.js-card-down', '.js-card-exclude']);
    }
  };

  handleSelectSize = (targetK: number): void => {
    if (this.busy || this.errorMsg) return;
    const clamped = Math.max(MIN_K, Math.min(this.maxSelectableK, targetK));
    this.preferredK = clamped;
    writeRankKCookie(clamped);
    if (clamped <= this.loadedMaxK) {
      const preview = resizeClusterInMemory(this.board, clamped);
      const resizeExposesSkipped =
        clamped !== this.activeCount &&
        isClusterInSkippedParam(flattenBuckets(preview.buckets), this.activeSkipped);
      if (!resizeExposesSkipped) {
        this.board = preview;
        return;
      }
    }
    const manualExcluded = manualExcludedIds(this.board);
    const activeIds = flattenBuckets(this.board.buckets);
    if (manualExcluded.length > 0 || activeIds.length > 0) {
      this.#pendingTransition = {
        roundExcluded: manualExcluded.length > 0 ? manualExcluded.join(',') : undefined,
        activeIds: activeIds.length > 0 ? activeIds.join(',') : undefined,
      };
    }
    const defaultCapForK = focusedSafetyRoundCap(clamped);
    const existingMaxRounds = parseOptionalIntParam(this.maxRoundsParam);
    let nextMaxRounds: number | undefined = existingMaxRounds;
    if (this.data?.focus_id && this.data.round >= (existingMaxRounds ?? defaultCapForK)) {
      nextMaxRounds = Math.min(
        MAX_FOCUSED_CUSTOM_ROUNDS,
        Math.max(this.data.round + 1, defaultCapForK),
      );
    }
    this.transitionIntent = 'resizing';
    this.#navigateAndLoad(
      this.buildRankUrl({
        k: clamped,
        skip: undefined,
        max_rounds: nextMaxRounds,
        undo_comp: this.undoCompParam || undefined,
        undo_excluded: this.undoExcludedParam !== null ? this.undoExcludedParam : undefined,
      }),
    );
  };

  handleSubmitComparison = async (e?: Event): Promise<void> => {
    e?.preventDefault();
    if (!this.data || this.errorMsg || this.busy || this.activeCount < MIN_K) return;
    const startNavVersion = router.navVersion;
    const dataSnap = this.data;
    this.submitting = true;
    this.transitionIntent = 'submitting';
    try {
      const kToPersist = this.preferredK;
      const prevCovered = this.activeCovered;
      const prevExcluded = this.activeExcluded;
      writeRankKCookie(kToPersist);
      const res = await endpoints.catalog.submitRank(this.slug, {
        ordering: this.board.buckets,
        want: dataSnap.want,
        covered: prevCovered || null,
        excluded: prevExcluded || null,
        round_excluded: manualExcludedIds(this.board),
        k: kToPersist,
      });
      saveUndoSnapshot(res.comparison.id, { prevExcluded, prevCovered });
      if (this.#sessionFetch.destroyed || router.navVersion !== startNavVersion) return;
      const undoExcludedToken =
        res.undo_excluded !== null ? res.undo_excluded || UNDO_EMPTY_SENTINEL : undefined;
      this.#navigateAndLoad(
        this.buildRankUrl({
          round: dataSnap.round + 1,
          skip: undefined,
          random: undefined,
          want: res.want ? true : undefined,
          covered: res.next_covered || undefined,
          skipped: this.activeSkipped || undefined,
          excluded: res.next_excluded || undefined,
          k: kToPersist !== MAX_K_DEFAULT ? kToPersist : undefined,
          undo_comp: res.comparison.id,
          undo_excluded: undoExcludedToken,
        }),
      );
    } catch (err) {
      this.transitionIntent = 'idle';
      toast.show(apiErrorMessage(err, 'Unable to save comparison.'), {
        isError: true,
      });
    } finally {
      this.submitting = false;
    }
  };

  handleSkip = (e?: Event): void => {
    e?.preventDefault();
    if (!this.data || this.errorMsg || this.busy) return;
    const manualExcluded = manualExcludedIds(this.board);
    const hasSizeExcluded = this.excludedList.some(([, reason]) => reason === 'size');
    if (this.activeCount + manualExcluded.length >= this.data.total_rows && !hasSizeExcluded) {
      const notice =
        this.activeCount > MIN_K && manualExcluded.length === 0
          ? 'All items are shown — lower Compare size to swap items'
          : this.activeCount > MIN_K
            ? 'No other items available — lower Compare size or restore excluded items'
            : manualExcluded.length > 0
              ? 'No other items available — restore excluded items to swap'
              : 'No other unskipped combinations left in this session';
      toast.show(notice);
      this.rankAnnouncement = notice;
      return;
    }
    const kToPersist = this.preferredK;
    writeRankKCookie(kToPersist);
    const kOverride = kToPersist !== MAX_K_DEFAULT ? kToPersist : undefined;
    const activeIds = flattenBuckets(this.board.buckets);
    const previousSearch = router.search;
    this.transitionIntent = 'skipping';
    if (this.board.excluded.size > 0 || this.activeExcluded) {
      this.#pendingTransition = {
        addSkipped: activeIds.join(','),
        roundExcluded: manualExcluded.length > 0 ? manualExcluded.join(',') : undefined,
        activeIds: activeIds.join(','),
        previousSearch,
      };
      this.#navigateAndLoad(
        this.buildRankUrl({
          skip: this.data.skip + 1,
          k: kOverride,
          undo_comp: this.undoCompParam || undefined,
          undo_excluded: this.undoExcludedParam !== null ? this.undoExcludedParam : undefined,
        }),
      );
      return;
    }
    this.#pendingTransition = { previousSearch };
    this.#navigateAndLoad(
      this.buildRankUrl({
        skip: this.data.skip + 1,
        k: kOverride,
        covered: this.data.covered || undefined,
        skipped: this.data.skip_skipped || undefined,
        excluded: this.data.excluded || undefined,
        undo_comp: this.undoCompParam || undefined,
        undo_excluded: this.undoExcludedParam !== null ? this.undoExcludedParam : undefined,
      }),
    );
  };

  handleUndoComparison = async (): Promise<void> => {
    if (!this.undoCompParam || !this.data || this.errorMsg || this.busy) return;
    const startNavVersion = router.navVersion;
    const undoCompId = this.undoCompParam;
    const dataSnap = this.data;
    this.undoing = true;
    try {
      await endpoints.catalog.undoComparison(undoCompId);
      toast.show('Undid last comparison');

      const savedPrev = consumeUndoSnapshot(undoCompId);
      if (this.#sessionFetch.destroyed || router.navVersion !== startNavVersion) return;
      const restoredExcluded = savedPrev
        ? savedPrev.prevExcluded || undefined
        : this.undoExcludedParam === UNDO_EMPTY_SENTINEL
          ? undefined
          : this.undoExcludedParam !== null
            ? this.undoExcludedParam || undefined
            : this.activeExcluded || undefined;
      const restoredCovered = savedPrev
        ? savedPrev.prevCovered || undefined
        : this.activeCovered || undefined;

      this.#navigateAndLoad(
        this.buildRankUrl({
          round: Math.max(0, dataSnap.round - 1),
          skip: undefined,
          covered: restoredCovered,
          excluded: restoredExcluded,
          done: undefined,
          undo_comp: undefined,
          undo_excluded: undefined,
        }),
      );
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to undo comparison.'), {
        isError: true,
      });
    } finally {
      this.undoing = false;
    }
  };

  handleCardPointerDown = (e: PointerEvent, cardId: string): void => {
    if (this.busy) return;
    this.board = { ...this.board, selectedId: cardId };
    this.#abortActiveDrag?.();
    this.#abortActiveDrag = startPointerReorder(e, {
      handleSelector: '.rank-grip',
      onStart: () => {
        this.draggedId = cardId;
        this.dropTargetId = null;
        this.dropZone = null;
      },
      onMove: (clientX, clientY) => {
        const boardEl = this.#hooks.getBoardEl?.();
        if (!boardEl) return;
        const cards = Array.from(boardEl.querySelectorAll<HTMLElement>('.js-rank-card')).map(
          (el) => {
            const r = el.getBoundingClientRect();
            return {
              id: el.dataset.entryId ?? '',
              left: r.left,
              width: r.width,
              top: r.top,
              height: r.height,
            };
          },
        );
        const hit = hitTestRankDrop(clientX, clientY, cardId, cards);
        this.dropTargetId = hit?.targetId ?? null;
        this.dropZone = hit?.zone ?? null;
      },
      onCommit: () => {
        const targetId = this.dropTargetId;
        const zone = this.dropZone;
        this.#clearPointerDrag();
        if (!this.busy && targetId && targetId !== cardId && zone) {
          const nextBuckets = dropCardOnTarget(this.board.buckets, cardId, targetId, zone);
          this.board = {
            ...this.board,
            buckets: nextBuckets,
            selectedId: cardId,
          };
          this.#announceCardPosition(cardId, nextBuckets);
        }
      },
      onCancel: () => {
        this.#clearPointerDrag();
        this.rankAnnouncement = 'Reordering cancelled.';
      },
    });
  };

  handleKeyDown = (e: KeyboardEvent): void => {
    if (this.errorMsg || !this.data || this.data.settled || this.busy) return;
    if (shouldIgnoreGlobalShortcut(e, modals.anyOpen)) return;

    const flat = flattenBuckets(this.board.buckets);
    const selId =
      this.board.selectedId && flat.includes(this.board.selectedId)
        ? this.board.selectedId
        : (flat[0] ?? null);
    const selIdx = selId ? flat.indexOf(selId) : -1;

    if ((e.key === 'j' || e.key === 'ArrowDown') && !e.shiftKey) {
      e.preventDefault();
      if (flat.length > 0) {
        const next = flat[Math.min(flat.length - 1, selIdx + 1)]!;
        this.board = { ...this.board, selectedId: next };
      }
    } else if ((e.key === 'k' || e.key === 'ArrowUp') && !e.shiftKey) {
      e.preventDefault();
      if (flat.length > 0) {
        const prev = flat[Math.max(0, selIdx - 1)]!;
        this.board = { ...this.board, selectedId: prev };
      }
    } else if ((e.key === 'J' || (e.key === 'ArrowDown' && e.shiftKey)) && selId) {
      e.preventDefault();
      const nextBuckets = moveCardDown(this.board.buckets, selId);
      this.board = { ...this.board, buckets: nextBuckets, selectedId: selId };
      this.#announceCardPosition(selId, nextBuckets);
    } else if ((e.key === 'K' || (e.key === 'ArrowUp' && e.shiftKey)) && selId) {
      e.preventDefault();
      const nextBuckets = moveCardUp(this.board.buckets, selId);
      this.board = { ...this.board, buckets: nextBuckets, selectedId: selId };
      this.#announceCardPosition(selId, nextBuckets);
    } else if (/^[1-9]$/.test(e.key) && selId) {
      e.preventDefault();
      const slot = Number.parseInt(e.key, 10);
      const nextBuckets = jumpCardToSlot(this.board.buckets, selId, slot);
      const nextFlat = flattenBuckets(nextBuckets);
      const nextSel = nextFlat[(nextFlat.indexOf(selId) + 1) % nextFlat.length] ?? selId;
      this.board = { ...this.board, buckets: nextBuckets, selectedId: nextSel };
      this.#announceCardPosition(selId, nextBuckets);
    } else if (e.key === '=' && selId) {
      e.preventDefault();
      const nextBuckets = toggleTieWithAbove(this.board.buckets, selId);
      this.board = { ...this.board, buckets: nextBuckets, selectedId: selId };
      this.#announceCardPosition(selId, nextBuckets);
    } else if (e.key === 't') {
      e.preventDefault();
      this.handleToggleTieAll();
    } else if ((e.key === 'x' || e.key === 'Backspace' || e.key === 'Delete') && selId) {
      e.preventDefault();
      void this.handleExclude(selId);
    } else if (e.key === '-' || e.key === '_') {
      e.preventDefault();
      if (this.effectivePreferredK > MIN_K) this.handleSelectSize(this.effectivePreferredK - 1);
    } else if (e.key === '+') {
      e.preventDefault();
      if (this.effectivePreferredK < this.maxSelectableK) {
        this.handleSelectSize(this.effectivePreferredK + 1);
      }
    } else if (e.key === 'w' && this.activeCount === MIN_K) {
      e.preventDefault();
      this.handleSwapPair();
    } else if (e.key === 's') {
      e.preventDefault();
      this.handleSkip();
    } else if (e.key === 'o' && selId) {
      const u = safeHttpHref(this.data.open_urls[selId]);
      if (u) {
        e.preventDefault();
        const entry = this.entriesById.get(selId);
        if (
          !smartTube.tryPlayUrl({
            url: u,
            kind: entry?.kind,
            itemId: null,
            title: entry ? (this.data.title_plain[entry.id] ?? entry.title) : 'Video',
            channel: entry?.creators[0] ?? null,
          }) &&
          typeof window !== 'undefined'
        ) {
          window.open(u, '_blank', 'noopener,noreferrer');
        }
      }
    } else if (e.key === 'Enter' && !isInteractiveEnterTarget(e.target)) {
      e.preventDefault();
      void this.handleSubmitComparison();
    }
  };

  #cardTitle(cardId: string): string {
    const entry = this.entriesById.get(cardId);
    if (!entry) return 'item';
    return dearrow.peekTitle(entry.url, this.data?.title_plain[entry.id] ?? entry.title);
  }

  #announceCardPosition(cardId: string, buckets = this.board.buckets): void {
    const nums = rankNumbersForBuckets(buckets);
    const rank = nums.get(cardId);
    if (rank === undefined) return;
    const tied = isCardTied(buckets, cardId);
    this.rankAnnouncement = tied
      ? `${this.#cardTitle(cardId)} tied at rank ${rank}.`
      : `${this.#cardTitle(cardId)} moved to rank ${rank}.`;
  }

  #syncCanonicalSessionUrl(covered: string, skipped: string, excluded: string): void {
    const params = new URLSearchParams(router.search);
    if (covered) {
      params.set('covered', covered);
    } else {
      params.delete('covered');
    }
    if (skipped) {
      params.set('skipped', skipped);
    } else {
      params.delete('skipped');
    }
    if (excluded) {
      params.set('excluded', excluded);
    } else {
      params.delete('excluded');
    }
    this.#syncExactSearchParams(params);
  }

  #syncExactSearchParams(params: URLSearchParams): void {
    const q = params.toString();
    const nextSearch = q ? `?${q}` : '';
    if (nextSearch !== router.search) {
      this.#syncedCanonical = {
        navVersion: router.navVersion,
        dataRevision: refresh.dataRevision,
        slug: this.slug,
        search: nextSearch,
      };
      router.replaceSearch(params);
    }
  }

  #navigateAndLoad(url: string): void {
    const beforeNav = router.navVersion;
    this.#sessionFetch.loading = true;
    try {
      router.navigate(url, { preserveScroll: true });
    } catch (err) {
      this.#sessionFetch.loading = false;
      this.transitionIntent = 'idle';
      throw err;
    }
    if (router.navVersion === beforeNav) {
      this.#sessionFetch.loading = false;
      this.transitionIntent = 'idle';
    }
  }

  async #preserveMoveFocus(cardId: string, preferred: 'up' | 'down'): Promise<void> {
    await (this.#hooks.afterUpdate ?? tick)();
    if (typeof document === 'undefined') return;
    const cardEl = document.querySelector<HTMLElement>(
      `.js-rank-card[data-entry-id="${escapeAttrSelector(cardId)}"]`,
    );
    if (!cardEl) return;
    const primary = cardEl.querySelector<HTMLButtonElement>(
      preferred === 'up' ? '.js-card-up' : '.js-card-down',
    );
    const fallback = cardEl.querySelector<HTMLButtonElement>(
      preferred === 'up' ? '.js-card-down' : '.js-card-up',
    );
    if (primary && !primary.disabled) {
      primary.focus();
    } else if (fallback && !fallback.disabled) {
      fallback.focus();
    }
  }

  #focusCardControl(cardId: string, preferredSelectors: string[]): void {
    if (typeof document === 'undefined') return;
    const cardEl = document.querySelector<HTMLElement>(
      `.js-rank-card[data-entry-id="${escapeAttrSelector(cardId)}"]`,
    );
    if (!cardEl) return;
    for (const selector of preferredSelectors) {
      const btn = cardEl.querySelector<HTMLButtonElement>(`${selector}:not(:disabled)`);
      if (btn) {
        btn.focus();
        return;
      }
    }
  }
}

/**
 * Creates a component-scoped `RankSessionController` that aborts active drags and fetches on unmount.
 */
export function createRankSessionController(
  hooks: RankSessionControllerHooks,
): RankSessionController {
  const controller = new RankSessionController(hooks);
  onDestroy(() => controller.destroy());
  return controller;
}
