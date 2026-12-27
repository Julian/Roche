<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { ApiError, buildQuery } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { CatalogEntry, RankSessionPayload } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { safeHttpHref } from '../lib/utils/format';
  import { isInteractiveEnterTarget, shouldIgnoreGlobalShortcut } from '../lib/utils/keyboard';
  import {
    hitTestRankDrop,
    startPointerReorder,
    type RankDropZone,
  } from '../lib/utils/pointerReorder';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import {
    MAX_FOCUSED_CUSTOM_ROUNDS,
    MAX_K_DEFAULT,
    MIN_K,
    activeCardCount,
    buildKeepComparingOverrides,
    buildKeepRefiningOverrides,
    canMoveDown,
    canMoveUp,
    createRankState,
    dropCardOnTarget,
    excludeCard,
    flattenBuckets,
    focusedSafetyRoundCap,
    formatProvisionalFocusRank,
    formatRankRoundBadge,
    isAllTied,
    isCardTied,
    isTiedWithAbove,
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
  } from '../lib/utils/rankModel';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import RowThumbnail from '../components/RowThumbnail.svelte';
  import TvCastMark from '../components/TvCastMark.svelte';

  const UNDO_EMPTY_SENTINEL = '__empty__';
  const UNDO_STORAGE_PREFIX = 'roche_rank_undo:';

  interface Props {
    slug: string;
  }

  let { slug }: Props = $props();

  const sessionFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load ranking session.',
  });

  let data = $state<RankSessionPayload | null>(null);
  let board = $state<RankBucketState>(createRankState([], [], null));
  let preferredK = $state<number>(MAX_K_DEFAULT);
  let loading = $derived(sessionFetch.loading);
  let submitting = $state(false);
  let undoing = $state(false);
  let busy = $derived(submitting || undoing || loading);
  let errorMsg = $derived(sessionFetch.error);
  let pendingTransition: {
    addCovered?: string;
    roundExcluded?: string;
    activeIds?: string;
  } | null = null;

  // Drag state
  let draggedId = $state<string | null>(null);
  let dropTargetId = $state<string | null>(null);
  let dropZone = $state<RankDropZone | null>(null);
  let rankAnnouncement = $state('');
  let boardEl = $state<HTMLDivElement | null>(null);
  let abortActiveDrag: (() => void) | null = null;

  function cardTitle(cardId: string): string {
    const entry = entriesById.get(cardId);
    if (!entry) return 'item';
    return dearrow.peekTitle(entry.url, data?.title_plain[entry.id] ?? entry.title);
  }

  function announceCardPosition(cardId: string, buckets = board.buckets): void {
    const nums = rankNumbersForBuckets(buckets);
    const rank = nums.get(cardId);
    if (rank === undefined) return;
    const tied = isCardTied(buckets, cardId);
    rankAnnouncement = tied
      ? `${cardTitle(cardId)} tied at rank ${rank}.`
      : `${cardTitle(cardId)} moved to rank ${rank}.`;
  }

  function parseNonNegativeIntParam(raw: string | null): number {
    if (!raw) return 0;
    const trimmed = raw.trim();
    if (!/^\d+$/.test(trimmed)) return 0;
    const parsed = Number.parseInt(trimmed, 10);
    return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : 0;
  }

  let wantParam = $derived(router.route.query.get('want') === 'true');
  let focusParam = $derived(router.route.query.get('focus') ?? '');
  let roundParam = $derived(parseNonNegativeIntParam(router.route.query.get('round')));
  let skipParam = $derived(parseNonNegativeIntParam(router.route.query.get('skip')));
  let maxRoundsParam = $derived(router.route.query.get('max_rounds') ?? '');
  let minRoundsParam = $derived(router.route.query.get('min_rounds') ?? '');
  let doneParam = $derived(router.route.query.get('done') === 'true');
  let randomParam = $derived(router.route.query.get('random') ?? '');
  let coveredParam = $derived(router.route.query.get('covered') ?? '');
  let excludedParam = $derived(router.route.query.get('excluded') ?? '');
  let kParam = $derived(router.route.query.get('k') ?? '');
  let undoCompParam = $derived(router.route.query.get('undo_comp') ?? '');
  let undoExcludedParam = $derived(router.route.query.get('undo_excluded'));

  let entriesById = $derived.by(() => {
    const map = new Map<string, CatalogEntry>();
    for (const e of data?.cluster ?? []) {
      map.set(e.id, e);
    }
    return map;
  });

  let loadedMaxK = $derived(data?.cluster.length ?? 0);
  let activeCount = $derived(activeCardCount(board));
  let rankNums = $derived(rankNumbersForBuckets(board.buckets));
  let allTied = $derived(isAllTied(board.buckets));
  let excludedList = $derived(Array.from(board.excluded.entries()));
  let manualExcludedCount = $derived(manualExcludedIds(board).length);
  let hasManualExcluded = $derived(manualExcludedCount > 0);
  let maxSelectableK = $derived(Math.min(data?.total_rows ?? MAX_K_DEFAULT, MAX_K_DEFAULT));
  let effectivePreferredK = $derived(Math.max(MIN_K, Math.min(maxSelectableK, preferredK)));
  let sizeCountNote = $derived.by(() => {
    if (manualExcludedCount > 0) {
      const denom = Math.max(activeCount + manualExcludedCount, Math.min(effectivePreferredK, loadedMaxK));
      return `${activeCount} of ${denom} (${manualExcludedCount} excluded)`;
    }
    return null;
  });
  let sizeOptions = $derived.by(() => {
    const opts: number[] = [];
    for (let k = MIN_K; k <= maxSelectableK; k++) opts.push(k);
    return opts;
  });

  let activeCovered = $derived(data?.covered ?? coveredParam);
  let activeExcluded = $derived(data?.excluded ?? excludedParam);

  let syncedCanonical: {
    navVersion: number;
    dataRevision: number;
    slug: string;
    search: string;
  } | null = null;

  function readRankKCookie(): number | null {
    const match = document.cookie.match(/(?:^|;\s*)roche_rank_k=(\d+)/);
    if (!match) return null;
    const parsed = Number.parseInt(match[1]!, 10);
    return parsed >= MIN_K && parsed <= MAX_K_DEFAULT ? parsed : null;
  }

  function writeRankKCookie(k: number): void {
    const clamped = Math.max(MIN_K, Math.min(MAX_K_DEFAULT, k));
    const secure = window.location.protocol === 'https:' ? '; Secure' : '';
    document.cookie = `roche_rank_k=${clamped}; Path=/; Max-Age=31536000; SameSite=Lax${secure}`;
  }

  function buildRankUrl(overrides: Record<string, string | number | boolean | null | undefined>): string {
    const base: Record<string, string | number | boolean | null | undefined> = {
      want: wantParam ? true : undefined,
      focus: focusParam || undefined,
      round: roundParam > 0 ? roundParam : undefined,
      skip: skipParam > 0 ? skipParam : undefined,
      max_rounds: maxRoundsParam || undefined,
      min_rounds: minRoundsParam || undefined,
      done: doneParam ? true : undefined,
      random: randomParam || undefined,
      covered: activeCovered || undefined,
      excluded: activeExcluded || undefined,
      k: kParam || undefined,
      undo_comp: undefined,
      undo_excluded: undefined,
    };
    const merged = { ...base, ...overrides };
    const qs = buildQuery(merged);
    return `/rank/${encodeURIComponent(slug)}${qs}`;
  }

  function syncCanonicalSessionUrl(covered: string, excluded: string): void {
    const params = new URLSearchParams(router.search);
    if (covered) {
      params.set('covered', covered);
    } else {
      params.delete('covered');
    }
    if (excluded) {
      params.set('excluded', excluded);
    } else {
      params.delete('excluded');
    }
    const q = params.toString();
    const nextSearch = q ? `?${q}` : '';
    if (nextSearch !== router.search) {
      syncedCanonical = {
        navVersion: router.navVersion,
        dataRevision: refresh.dataRevision,
        slug,
        search: nextSearch,
      };
      router.replaceSearch(params);
    }
  }

  function parseOptionalIntParam(raw: string): number | undefined {
    const trimmed = raw.trim();
    if (!/^\d+$/.test(trimmed)) return undefined;
    const parsed = Number.parseInt(trimmed, 10);
    return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : undefined;
  }

  async function loadSession(): Promise<void> {
    const transition = pendingTransition;
    pendingTransition = null;
    await sessionFetch.run(
      (signal) =>
        endpoints.catalog.rankSession(
          slug,
          {
            want: wantParam ? true : undefined,
            focus: focusParam || undefined,
            round: roundParam || undefined,
            skip: skipParam || undefined,
            max_rounds: parseOptionalIntParam(maxRoundsParam),
            min_rounds: parseOptionalIntParam(minRoundsParam),
            done: doneParam ? true : undefined,
            random: parseOptionalIntParam(randomParam),
            covered: coveredParam || undefined,
            excluded: excludedParam || undefined,
            add_covered: transition?.addCovered,
            round_excluded: transition?.roundExcluded,
            active_ids: transition?.activeIds,
            k: parseOptionalIntParam(kParam),
          },
          signal,
        ),
      {
        onSuccess: (payload) => {
          data = payload;
          const urlK = parseOptionalIntParam(kParam);
          const cookieK = readRankKCookie();
          const requestedK = urlK ?? cookieK ?? MAX_K_DEFAULT;
          preferredK = Math.max(MIN_K, Math.min(MAX_K_DEFAULT, requestedK));
          if (transition) {
            syncCanonicalSessionUrl(payload.covered, payload.excluded);
          }
          board = createRankState(
            payload.cluster.map((c) => c.id),
            payload.priority_ids,
            payload.focus_id,
          );
          if (payload.skip_notice) {
            toast.show(payload.skip_notice);
            rankAnnouncement = payload.skip_notice;
          }
          abortActiveDrag?.();
          clearPointerDrag();
          router.setTitle(`${payload.want ? 'Prioritize' : 'Rank'}: ${payload.collection.title}`);
        },
      },
    );
  }

  $effect(() => {
    const navVer = router.navVersion;
    const dataRev = refresh.dataRevision;
    const curSlug = slug;
    const curSearch = router.search;
    void wantParam;
    void focusParam;
    void roundParam;
    void skipParam;
    void maxRoundsParam;
    void minRoundsParam;
    void doneParam;
    void randomParam;
    void coveredParam;
    void excludedParam;
    void kParam;
    if (
      syncedCanonical &&
      !pendingTransition &&
      syncedCanonical.navVersion === navVer &&
      syncedCanonical.dataRevision === dataRev &&
      syncedCanonical.slug === curSlug &&
      syncedCanonical.search === curSearch
    ) {
      syncedCanonical = null;
      untrack(() => sessionFetch.reset());
      return;
    }
    syncedCanonical = null;
    untrack(() => {
      void loadSession();
    });
    return () => sessionFetch.abort();
  });

  function navigateAndLoad(url: string): void {
    const beforeNav = router.navVersion;
    sessionFetch.loading = true;
    try {
      router.navigate(url);
    } catch (err) {
      sessionFetch.loading = false;
      throw err;
    }
    if (router.navVersion === beforeNav) {
      sessionFetch.loading = false;
    }
  }

  async function preserveMoveFocus(cardId: string, preferred: 'up' | 'down'): Promise<void> {
    await tick();
    const cardEl = document.querySelector<HTMLElement>(
      `.js-rank-card[data-entry-id="${CSS.escape(cardId)}"]`,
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

  async function handleMoveUp(cardId: string): Promise<void> {
    if (busy) return;
    const nextBuckets = moveCardUp(board.buckets, cardId);
    board = { ...board, buckets: nextBuckets, selectedId: cardId };
    announceCardPosition(cardId, nextBuckets);
    await preserveMoveFocus(cardId, 'up');
  }

  async function handleMoveDown(cardId: string): Promise<void> {
    if (busy) return;
    const nextBuckets = moveCardDown(board.buckets, cardId);
    board = { ...board, buckets: nextBuckets, selectedId: cardId };
    announceCardPosition(cardId, nextBuckets);
    await preserveMoveFocus(cardId, 'down');
  }

  async function handleToggleTie(cardId: string): Promise<void> {
    if (busy) return;
    const nextBuckets = toggleTieWithAbove(board.buckets, cardId);
    board = { ...board, buckets: nextBuckets, selectedId: cardId };
    announceCardPosition(cardId, nextBuckets);
    await tick();
    const tieBtn = document.querySelector<HTMLButtonElement>(
      `.js-rank-card[data-entry-id="${CSS.escape(cardId)}"] .js-card-tie`,
    );
    if (tieBtn && !tieBtn.disabled) {
      tieBtn.focus();
    }
  }

  function focusCardControl(cardId: string, preferredSelectors: string[]): void {
    const cardEl = document.querySelector<HTMLElement>(
      `.js-rank-card[data-entry-id="${CSS.escape(cardId)}"]`,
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

  function handleToggleTieAll(): void {
    if (busy) return;
    const nextBuckets = toggleTieAll(board.buckets);
    board = { ...board, buckets: nextBuckets };
    rankAnnouncement = isAllTied(nextBuckets) ? 'All items tied.' : 'All items untied.';
  }

  async function handleExclude(cardId: string): Promise<void> {
    if (busy) return;
    const prevFlat = flattenBuckets(board.buckets);
    const idx = prevFlat.indexOf(cardId);
    const title = cardTitle(cardId);
    const nextBoard = excludeCard(board, cardId, 'manual');
    if (nextBoard === board) return;
    board = nextBoard;
    rankAnnouncement = `Left ${title} out of this comparison.`;
    const nextFlat = flattenBuckets(nextBoard.buckets);
    const targetId = nextFlat[Math.min(Math.max(0, idx), nextFlat.length - 1)];
    await tick();
    if (targetId) {
      focusCardControl(targetId, ['.js-card-exclude', '.js-card-up', '.js-card-down']);
    }
  }

  async function handleRestore(cardId: string): Promise<void> {
    if (busy) return;
    const prevExcluded = Array.from(board.excluded.keys());
    const exIdx = prevExcluded.indexOf(cardId);
    const title = cardTitle(cardId);
    const nextBoard = restoreCard(board, cardId);
    if (nextBoard === board) return;
    board = nextBoard;
    const nextActive = activeCardCount(nextBoard);
    if (nextActive > preferredK) {
      preferredK = Math.min(MAX_K_DEFAULT, nextActive);
      writeRankKCookie(preferredK);
    }
    rankAnnouncement = `Restored ${title} to the comparison.`;
    await tick();
    const remExcluded = Array.from(nextBoard.excluded.keys());
    if (remExcluded.length > 0) {
      const nextChipId = remExcluded[Math.min(Math.max(0, exIdx), remExcluded.length - 1)]!;
      const chip = document.querySelector<HTMLButtonElement>(
        `.js-rank-restore-chip[data-restore-id="${CSS.escape(nextChipId)}"]`,
      );
      chip?.focus();
    } else {
      focusCardControl(cardId, ['.js-card-up', '.js-card-down', '.js-card-exclude']);
    }
  }

  async function handleRestoreAll(): Promise<void> {
    if (busy || board.excluded.size === 0) return;
    const count = board.excluded.size;
    const firstRestoredId = Array.from(board.excluded.keys())[0] ?? null;
    const nextBoard = restoreAllCards(board);
    board = nextBoard;
    const nextActive = activeCardCount(nextBoard);
    if (nextActive > preferredK) {
      preferredK = Math.min(MAX_K_DEFAULT, nextActive);
      writeRankKCookie(preferredK);
    }
    rankAnnouncement = `Restored ${count === 1 ? '1 item' : `all ${count} items`} to the comparison.`;
    await tick();
    const targetId = firstRestoredId ?? flattenBuckets(nextBoard.buckets)[0];
    if (targetId) {
      focusCardControl(targetId, ['.js-card-up', '.js-card-down', '.js-card-exclude']);
    }
  }

  function handleSelectSize(targetK: number): void {
    if (busy || errorMsg) return;
    const clamped = Math.max(MIN_K, Math.min(maxSelectableK, targetK));
    preferredK = clamped;
    writeRankKCookie(clamped);
    if (clamped <= loadedMaxK) {
      board = resizeClusterInMemory(board, clamped);
    } else {
      const manualExcluded = manualExcludedIds(board);
      const activeIds = flattenBuckets(board.buckets);
      if (manualExcluded.length > 0 || activeIds.length > 0) {
        pendingTransition = {
          roundExcluded: manualExcluded.length > 0 ? manualExcluded.join(',') : undefined,
          activeIds: activeIds.length > 0 ? activeIds.join(',') : undefined,
        };
      }
      const defaultCapForK = focusedSafetyRoundCap(clamped);
      const existingMaxRounds = parseOptionalIntParam(maxRoundsParam);
      let nextMaxRounds: number | undefined = existingMaxRounds;
      if (data?.focus_id && data.round >= (existingMaxRounds ?? defaultCapForK)) {
        nextMaxRounds = Math.min(
          MAX_FOCUSED_CUSTOM_ROUNDS,
          Math.max(data.round + 1, defaultCapForK),
        );
      }
      navigateAndLoad(
        buildRankUrl({
          k: clamped,
          max_rounds: nextMaxRounds,
        }),
      );
    }
  }

  async function handleSubmitComparison(e?: Event): Promise<void> {
    e?.preventDefault();
    if (!data || errorMsg || busy || activeCount < MIN_K) return;
    const startNavVersion = router.navVersion;
    submitting = true;
    try {
      const kToPersist = preferredK;
      const prevCovered = activeCovered;
      const prevExcluded = activeExcluded;
      writeRankKCookie(kToPersist);
      const res = await endpoints.catalog.submitRank(slug, {
        ordering: board.buckets,
        want: data.want,
        covered: prevCovered || null,
        excluded: prevExcluded || null,
        round_excluded: manualExcludedIds(board),
        k: kToPersist,
      });
      try {
        sessionStorage.setItem(
          `${UNDO_STORAGE_PREFIX}${res.comparison.id}`,
          JSON.stringify({ prevExcluded, prevCovered }),
        );
      } catch {
        // Ignore storage errors
      }
      if (sessionFetch.destroyed || router.navVersion !== startNavVersion) return;
      const undoExcludedToken =
        res.undo_excluded !== null ? res.undo_excluded || UNDO_EMPTY_SENTINEL : undefined;
      navigateAndLoad(
        buildRankUrl({
          round: data.round + 1,
          skip: undefined,
          random: undefined,
          want: res.want ? true : undefined,
          covered: res.next_covered || undefined,
          excluded: res.next_excluded || undefined,
          k: kToPersist !== MAX_K_DEFAULT ? kToPersist : undefined,
          undo_comp: res.comparison.id,
          undo_excluded: undoExcludedToken,
        }),
      );
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to save comparison.', {
        isError: true,
      });
    } finally {
      submitting = false;
    }
  }

  function handleSkip(e?: Event): void {
    e?.preventDefault();
    if (!data || errorMsg || busy) return;
    const manualExcluded = manualExcludedIds(board);
    const hasSizeExcluded = excludedList.some(([, reason]) => reason === 'size');
    if (activeCount + manualExcluded.length >= data.total_rows && !hasSizeExcluded) {
      const notice =
        activeCount > MIN_K && manualExcluded.length === 0
          ? 'All items are shown — lower Compare size to swap items'
          : activeCount > MIN_K
            ? 'No other items available — lower Compare size or restore excluded items'
            : manualExcluded.length > 0
              ? 'No other items available — restore excluded items to swap'
              : 'No other combinations to compare right now';
      toast.show(notice);
      rankAnnouncement = notice;
      return;
    }
    const kToPersist = preferredK;
    writeRankKCookie(kToPersist);
    const kOverride = kToPersist !== MAX_K_DEFAULT ? kToPersist : undefined;
    const activeIds = flattenBuckets(board.buckets);
    if (board.excluded.size > 0 || activeExcluded) {
      pendingTransition = {
        addCovered: activeIds.join(','),
        roundExcluded: manualExcluded.length > 0 ? manualExcluded.join(',') : undefined,
        activeIds: activeIds.join(','),
      };
      navigateAndLoad(
        buildRankUrl({
          skip: data.skip + 1,
          k: kOverride,
        }),
      );
      return;
    }
    navigateAndLoad(
      buildRankUrl({
        skip: data.skip + 1,
        k: kOverride,
        covered: data.skip_covered || undefined,
        excluded: data.excluded || undefined,
      }),
    );
  }

  async function handleUndoComparison(): Promise<void> {
    if (!undoCompParam || !data || errorMsg || busy) return;
    const startNavVersion = router.navVersion;
    undoing = true;
    try {
      await endpoints.catalog.undoComparison(undoCompParam);
      toast.show('Undid last comparison');

      let savedPrev: { prevExcluded?: string; prevCovered?: string } | null = null;
      try {
        const raw = sessionStorage.getItem(`${UNDO_STORAGE_PREFIX}${undoCompParam}`);
        if (raw) {
          savedPrev = JSON.parse(raw) as { prevExcluded?: string; prevCovered?: string };
          sessionStorage.removeItem(`${UNDO_STORAGE_PREFIX}${undoCompParam}`);
        }
      } catch {
        // Ignore
      }

      if (sessionFetch.destroyed || router.navVersion !== startNavVersion) return;
      const restoredExcluded = savedPrev
        ? savedPrev.prevExcluded || undefined
        : undoExcludedParam === UNDO_EMPTY_SENTINEL
          ? undefined
          : undoExcludedParam !== null
            ? undoExcludedParam || undefined
            : activeExcluded || undefined;
      const restoredCovered = savedPrev
        ? savedPrev.prevCovered || undefined
        : activeCovered || undefined;

      navigateAndLoad(
        buildRankUrl({
          round: Math.max(0, data.round - 1),
          covered: restoredCovered,
          excluded: restoredExcluded,
          done: undefined,
          undo_comp: undefined,
          undo_excluded: undefined,
        }),
      );
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to undo comparison.', {
        isError: true,
      });
    } finally {
      undoing = false;
    }
  }

  function clearPointerDrag(): void {
    draggedId = null;
    dropTargetId = null;
    dropZone = null;
    abortActiveDrag = null;
  }

  function handleCardPointerDown(e: PointerEvent, cardId: string): void {
    if (busy) return;
    board = { ...board, selectedId: cardId };
    abortActiveDrag?.();
    abortActiveDrag = startPointerReorder(e, {
      handleSelector: '.rank-grip',
      onStart: () => {
        draggedId = cardId;
        dropTargetId = null;
        dropZone = null;
      },
      onMove: (clientX, clientY) => {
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
        dropTargetId = hit?.targetId ?? null;
        dropZone = hit?.zone ?? null;
      },
      onCommit: () => {
        const targetId = dropTargetId;
        const zone = dropZone;
        clearPointerDrag();
        if (!busy && targetId && targetId !== cardId && zone) {
          const nextBuckets = dropCardOnTarget(board.buckets, cardId, targetId, zone);
          board = {
            ...board,
            buckets: nextBuckets,
            selectedId: cardId,
          };
          announceCardPosition(cardId, nextBuckets);
        }
      },
      onCancel: () => {
        clearPointerDrag();
        rankAnnouncement = 'Reordering cancelled.';
      },
    });
  }

  onMount(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (errorMsg || !data || data.settled || busy) return;
      if (shouldIgnoreGlobalShortcut(e, modals.anyOpen)) return;

      const flat = flattenBuckets(board.buckets);
      const selId = board.selectedId && flat.includes(board.selectedId) ? board.selectedId : (flat[0] ?? null);
      const selIdx = selId ? flat.indexOf(selId) : -1;

      if ((e.key === 'j' || e.key === 'ArrowDown') && !e.shiftKey) {
        e.preventDefault();
        if (flat.length > 0) {
          const next = flat[Math.min(flat.length - 1, selIdx + 1)]!;
          board = { ...board, selectedId: next };
        }
      } else if ((e.key === 'k' || e.key === 'ArrowUp') && !e.shiftKey) {
        e.preventDefault();
        if (flat.length > 0) {
          const prev = flat[Math.max(0, selIdx - 1)]!;
          board = { ...board, selectedId: prev };
        }
      } else if ((e.key === 'J' || (e.key === 'ArrowDown' && e.shiftKey)) && selId) {
        e.preventDefault();
        const nextBuckets = moveCardDown(board.buckets, selId);
        board = { ...board, buckets: nextBuckets, selectedId: selId };
        announceCardPosition(selId, nextBuckets);
      } else if ((e.key === 'K' || (e.key === 'ArrowUp' && e.shiftKey)) && selId) {
        e.preventDefault();
        const nextBuckets = moveCardUp(board.buckets, selId);
        board = { ...board, buckets: nextBuckets, selectedId: selId };
        announceCardPosition(selId, nextBuckets);
      } else if (/^[1-9]$/.test(e.key) && selId) {
        e.preventDefault();
        const slot = Number.parseInt(e.key, 10);
        const nextBuckets = jumpCardToSlot(board.buckets, selId, slot);
        const nextFlat = flattenBuckets(nextBuckets);
        const nextSel = nextFlat[(nextFlat.indexOf(selId) + 1) % nextFlat.length] ?? selId;
        board = { ...board, buckets: nextBuckets, selectedId: nextSel };
        announceCardPosition(selId, nextBuckets);
      } else if (e.key === '=' && selId) {
        e.preventDefault();
        const nextBuckets = toggleTieWithAbove(board.buckets, selId);
        board = { ...board, buckets: nextBuckets, selectedId: selId };
        announceCardPosition(selId, nextBuckets);
      } else if (e.key === 't') {
        e.preventDefault();
        handleToggleTieAll();
      } else if ((e.key === 'x' || e.key === 'Backspace' || e.key === 'Delete') && selId) {
        e.preventDefault();
        void handleExclude(selId);
      } else if (e.key === '-' || e.key === '_') {
        e.preventDefault();
        if (effectivePreferredK > MIN_K) handleSelectSize(effectivePreferredK - 1);
      } else if (e.key === '+') {
        e.preventDefault();
        if (effectivePreferredK < maxSelectableK) handleSelectSize(effectivePreferredK + 1);
      } else if (e.key === 's') {
        e.preventDefault();
        handleSkip();
      } else if (e.key === 'o' && selId) {
        const u = safeHttpHref(data.open_urls[selId]);
        if (u) {
          e.preventDefault();
          const entry = entriesById.get(selId);
          if (
            !smartTube.tryPlayUrl({
              url: u,
              kind: entry?.kind,
              itemId: null,
              title: entry ? (data.title_plain[entry.id] ?? entry.title) : 'Video',
              channel: entry?.creators[0] ?? null,
            })
          ) {
            window.open(u, '_blank', 'noopener,noreferrer');
          }
        }
      } else if (e.key === 'Enter' && !isInteractiveEnterTarget(e.target)) {
        e.preventDefault();
        void handleSubmitComparison();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      abortActiveDrag?.();
      window.removeEventListener('keydown', onKeyDown);
    };
  });
</script>

{#if errorMsg}
  <div class="notice notice-error" role="alert">{errorMsg}</div>
{:else if loading && !data}
  <p class="empty">Loading ranking session…</p>
{:else if data}
  {@const listSlug = data.collection.slug ?? slug}
  {@const collectionTitle = data.collection.title}
  <nav class="rank-crumb" aria-label="Breadcrumb">
    {#if data.want}
      <a href="/queue">Queue</a> <span aria-hidden="true">/</span> <span>{collectionTitle}</span>
    {:else}
      <a href="/lists">Lists</a> <span aria-hidden="true">/</span>
      <a href={`/lists/${encodeURIComponent(listSlug)}`}>{collectionTitle}</a>
    {/if}
  </nav>

  <div class="list-detail-head">
    <div class="list-detail-title-group">
      <h2>{data.want ? 'Prioritize' : 'Rank'}: {collectionTitle}</h2>
      <span class="list-count-badge rank-round-badge">
        {formatRankRoundBadge({
          focusId: data.focus_id,
          want: data.want,
          round: data.round,
          settled: data.settled,
        })}
      </span>
    </div>
  </div>

  {#if undoCompParam}
    <div class="undo-banner" role="status">
      <span>Comparison saved.</span>
      <button
        type="button"
        class="btn btn-small"
        disabled={busy}
        onclick={() => void handleUndoComparison()}
      >
        {undoing ? 'Undoing…' : 'Undo'}
      </button>
    </div>
  {/if}

  {#if data.settled}
    <section class="settled-card" aria-label="Ranking settled">
      {#if data.focus_row}
        {@const focusDearrow = dearrow.resolveEntry(data.focus_row.entry, data.title_plain, data.title_html)}
        <div class="settled-focus-head">
          <RowThumbnail
            src={focusDearrow.thumbnailUrl}
            fallbackSrc={focusDearrow.fallbackThumbnailUrl}
            title={focusDearrow.title}
            href={`/entries/${encodeURIComponent(data.focus_row.entry.id)}`}
            surface="paper"
            class="settled-focus-thumb"
          />
          <div class="settled-focus-copy">
            <div class="album-kicker">Placement Settled</div>
            <h3 class="settled-title">
              <MathTitle html={focusDearrow.titleHtml} text={focusDearrow.title} />
            </h3>
            <p class="lede mb-0">
              {#if data.focus_is_compared && data.compared_rows < data.total_rows && data.focus_compared_rank !== null}
                Settled at <strong>#{data.focus_compared_rank}</strong> of {data.compared_rows} ranked
                {#if data.focus_compared_tier}
                  · <strong class="tier-{data.focus_compared_tier}">Tier {data.focus_compared_tier}</strong>
                {/if}
                {data.round > 0
                  ? ` after ${data.round} comparison ${data.round === 1 ? 'round' : 'rounds'}.`
                  : '.'}
              {:else if data.focus_is_compared}
                Settled at <strong>#{data.focus_row.rank}</strong> of {data.total_rows}
                {#if data.focus_row.tier}
                  · <strong class="tier-{data.focus_row.tier}">Tier {data.focus_row.tier}</strong>
                {/if}
                {data.round > 0
                  ? ` after ${data.round} comparison ${data.round === 1 ? 'round' : 'rounds'}.`
                  : '.'}
              {:else}
                Placed in <strong>{collectionTitle}</strong>.
              {/if}
            </p>
          </div>
        </div>
      {:else if data.focus_missing && focusParam}
        <p class="lede mb-md">
          This work is not in <strong>{collectionTitle}</strong> yet. Mark it Finished on its
          <a href={`/entries/${encodeURIComponent(focusParam)}`}>entry page</a> before ranking it.
        </p>
      {:else if data.total_rows < 2}
        <p class="lede mb-md">Need at least 2 works in this collection before running comparisons.</p>
      {:else if data.round > 0}
        <p class="lede mb-md">
          Rankings are well-calibrated after {data.round} {data.round === 1 ? 'round' : 'rounds'}.
        </p>
      {:else}
        <p class="lede mb-md">Rankings are well-calibrated.</p>
      {/if}

      <div class="flex-row">
        {#if data.want}
          <a class="btn btn-primary" href="/queue">Back to Queue</a>
        {:else}
          <a class="btn btn-primary" href={`/lists/${encodeURIComponent(listSlug)}`}>
            View Ranked List
          </a>
        {/if}

        {#if data.focus_row && data.total_rows >= 2 && data.round < MAX_FOCUSED_CUSTOM_ROUNDS}
          <a
            class="btn"
            href={buildRankUrl(buildKeepRefiningOverrides(data.round, data.focus_row.entry.id))}
          >
            Keep Refining
          </a>
        {/if}

        {#if data.total_rows >= 2}
          <a
            class="btn"
            href={buildRankUrl(buildKeepComparingOverrides())}
          >
            Keep Comparing
          </a>
        {/if}

        <a class="btn btn-ghost" href="/">Home</a>
      </div>
    </section>
  {:else}
    <div class="layout-rail">
      <section class="rank-main" aria-label="Comparison board">
        {#if sizeOptions.length > 1}
          <div class="rank-size-bar" role="group" aria-label="Comparison cluster size">
            <span class="rank-size-label">Compare</span>
            {#each sizeOptions as kOpt (kOpt)}
              <button
                type="button"
                class="pill js-rank-size-opt"
                class:is-active={effectivePreferredK === kOpt}
                data-rank-k={kOpt}
                aria-current={effectivePreferredK === kOpt ? 'true' : undefined}
                disabled={busy}
                onclick={() => handleSelectSize(kOpt)}
              >
                {kOpt}
              </button>
            {/each}
            {#if sizeCountNote}
              <span class="rank-size-note js-rank-size-note">{sizeCountNote}</span>
            {/if}
          </div>
        {/if}

        <div
          bind:this={boardEl}
          id="roche-rank-board"
          class="rank-board"
          class:is-loading={busy}
          aria-busy={busy ? 'true' : undefined}
        >
          {#each board.buckets as bucket, bIdx (bucket.join('|'))}
            <div class="rank-bucket" class:is-tied={bucket.length > 1} data-bucket-idx={bIdx}>
              {#each bucket as cardId (cardId)}
                {@const entry = entriesById.get(cardId)}
                {#if entry}
                  {@const cardDearrow = dearrow.resolveEntry(entry, data.title_plain, data.title_html)}
                  {@const plainTitle = cardDearrow.title}
                  {@const rankNum = rankNums.get(cardId) ?? bIdx + 1}
                  {@const tied = isCardTied(board.buckets, cardId)}
                  {@const tiedWithAbove = isTiedWithAbove(board.buckets, cardId)}
                  {@const upEnabled = canMoveUp(board.buckets, cardId)}
                  {@const downEnabled = canMoveDown(board.buckets, cardId)}
                  {@const excludeDisabled = cardId === board.focusId || activeCount <= MIN_K}
                  {@const openUrl = safeHttpHref(data.open_urls[cardId])}
                  {@const openTvLink = smartTube.resolveLink({
                    url: openUrl,
                    kind: entry.kind,
                    itemId: null,
                    title: data.title_plain[entry.id] ?? entry.title,
                    channel: entry.creators[0] ?? null,
                  })}
                  <div
                    class="rank-card js-rank-card"
                    class:is-selected={board.selectedId === cardId}
                    class:is-focus={cardId === board.focusId}
                    class:is-dragging={draggedId === cardId}
                    class:drop-before={dropTargetId === cardId && dropZone === 'before'}
                    class:drop-tie={dropTargetId === cardId && dropZone === 'tie'}
                    class:drop-after={dropTargetId === cardId && dropZone === 'after'}
                    role="group"
                    aria-label={plainTitle}
                    data-entry-id={cardId}
                    onpointerdown={(e) => handleCardPointerDown(e, cardId)}
                    onfocusin={() => {
                      if (!busy) board = { ...board, selectedId: cardId };
                    }}
                  >
                    <span class="rank-grip" aria-hidden="true" title="Drag to reorder">
                      <Icons name="grip" class="rank-grip-icon" />
                    </span>

                    <span class="rank-pos">{tied ? `=${rankNum}` : rankNum}</span>

                    <RowThumbnail
                      src={cardDearrow.thumbnailUrl}
                      fallbackSrc={cardDearrow.fallbackThumbnailUrl}
                      title={plainTitle}
                      surface="paper"
                    />

                    <div class="rank-card-content">
                      <div class="rank-card-body">
                        <div class="rank-card-title">
                          <a href={`/entries/${encodeURIComponent(entry.id)}`} target="_blank" rel="noopener">
                            <MathTitle html={cardDearrow.titleHtml} text={plainTitle} />
                          </a>
                          {#if cardId === board.focusId}
                            <span class="badge">Placing</span>
                          {/if}
                        </div>
                        <div class="rank-card-meta">
                          {#if entry.creators.length > 0}
                            <CreatorLinks
                              creators={entry.creators}
                              artistLinks={data.artist_links}
                              openNewTab
                            />
                          {/if}
                          {#if entry.release_year}
                            {#if entry.creators.length > 0} · {/if}{entry.release_year}
                          {/if}
                          {#if openUrl}
                            · <a
                              class="meta-details-link"
                              href={openUrl}
                              target={openTvLink.canCast ? undefined : '_blank'}
                              rel="noopener noreferrer"
                              onclick={openTvLink.onclick}
                            >
                              {#if openTvLink.canCast}Cast to {openTvLink.deviceName?.trim() || 'TV'}<TvCastMark
                                  deviceName={openTvLink.deviceName}
                                  decorative
                                />{:else}Open ↗{/if}
                            </a>
                          {/if}
                        </div>
                      </div>

                      <div class="rank-controls">
                        <button
                          type="button"
                          class="btn btn-small btn-ghost js-card-up"
                          aria-label={`Move ${plainTitle} up`}
                          title="Move up (K)"
                          disabled={busy || !upEnabled}
                          onclick={(e) => {
                            e.stopPropagation();
                            void handleMoveUp(cardId);
                          }}
                        >
                          ↑
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost js-card-down"
                          aria-label={`Move ${plainTitle} down`}
                          title="Move down (J)"
                          disabled={busy || !downEnabled}
                          onclick={(e) => {
                            e.stopPropagation();
                            void handleMoveDown(cardId);
                          }}
                        >
                          ↓
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost js-card-tie"
                          aria-label={tiedWithAbove ? `Untie ${plainTitle}` : `Tie ${plainTitle} with above`}
                          aria-pressed={tiedWithAbove}
                          disabled={busy || (!tiedWithAbove && bIdx === 0)}
                          title={tiedWithAbove ? 'Untie (=)' : 'Tie with above (=)'}
                          onclick={(e) => {
                            e.stopPropagation();
                            void handleToggleTie(cardId);
                          }}
                        >
                          {tiedWithAbove ? 'Untie' : 'Tie'}
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost btn-danger-quiet js-card-exclude"
                          aria-label={`Leave ${plainTitle} out of this comparison`}
                          title="Leave out (x)"
                          disabled={busy || excludeDisabled}
                          onclick={(e) => {
                            e.stopPropagation();
                            void handleExclude(cardId);
                          }}
                        >
                          ×
                        </button>
                      </div>
                    </div>
                  </div>
                {/if}
              {/each}
            </div>
          {/each}
        </div>

        <div class="rank-excluded-tray js-rank-excluded-tray" hidden={excludedList.length === 0}>
          <div class="rank-excluded-head">
            <span class="js-rank-excluded-label">
              {hasManualExcluded
                ? `Left out of this comparison (${excludedList.length})`
                : `Set aside at this size (${excludedList.length})`}
            </span>
            <button
              type="button"
              class="link-btn js-rank-restore-all"
              disabled={busy}
              onclick={() => void handleRestoreAll()}
            >
              Restore all
            </button>
          </div>
          <div class="rank-excluded-chips">
            {#each excludedList as [exId] (exId)}
              {@const exEntry = entriesById.get(exId)}
              {#if exEntry}
                {@const exDearrow = dearrow.resolveEntry(exEntry, data.title_plain, data.title_html)}
                <button
                  type="button"
                  class="pill js-rank-restore-chip"
                  data-restore-id={exId}
                  disabled={busy}
                  onclick={() => void handleRestore(exId)}
                >
                  <span aria-hidden="true">+ </span><span class="sr-only">Restore </span>{exDearrow.title}
                </button>
              {/if}
            {/each}
          </div>
        </div>

        <p class="sr-only" role="status" aria-live="polite">{rankAnnouncement}</p>

        <div class="rank-actions">
          <button
            type="button"
            class="btn btn-primary"
            disabled={busy || activeCount < MIN_K}
            onclick={() => void handleSubmitComparison()}
          >
            {submitting ? 'Saving…' : loading ? 'Loading next…' : 'Submit Comparison'}
          </button>

          <button
            type="button"
            class="btn btn-ghost"
            aria-pressed={allTied}
            disabled={busy}
            onclick={handleToggleTieAll}
          >
            {allTied ? 'Untie All' : '= Tie All'}
          </button>

          <form id="rank-skip-form" class="inline-form" onsubmit={handleSkip}>
            <button type="submit" class="btn btn-ghost" disabled={busy}>Skip (s)</button>
          </form>
        </div>
      </section>

      <aside class="rank-rail" aria-label="Session info">
        {#if data.focus_row}
          {@const provisional = formatProvisionalFocusRank({
            focusIsCompared: data.focus_is_compared,
            rank: data.focus_row.rank,
            totalRows: data.total_rows,
            comparedRows: data.compared_rows,
            comparedRank: data.focus_compared_rank,
            tier: data.focus_row.tier,
            comparedTier: data.focus_compared_tier,
          })}
          <section class="rail-block rail-card">
            <h3 class="mt-0">Focus Placement</h3>
            {#if provisional}
              <p class="meta rank-provisional mb-sm">
                {provisional.label}
                {#if provisional.tier}
                  · <span class="tier-{provisional.tier}">Tier {provisional.tier}</span>
                {/if}
              </p>
            {:else if data.round === 0}
              <p class="meta mb-0">Compare against peers to establish a provisional position.</p>
            {/if}
            {#if data.round >= 1}
              <a
                class="btn btn-small btn-ghost"
                href={buildRankUrl({
                  done: true,
                  skip: undefined,
                  k: effectivePreferredK !== MAX_K_DEFAULT ? effectivePreferredK : undefined,
                  undo_comp: undoCompParam || undefined,
                  undo_excluded: undoExcludedParam !== null ? undoExcludedParam : undefined,
                })}
              >
                Stop Placing
              </a>
            {/if}
          </section>
        {/if}

        <section class="rail-block rail-card">
          <h3 class="mt-0">Session</h3>
          <p class="meta mb-sm">
            {data.total_rows} works · {data.comparison_count} comparison{data.comparison_count === 1 ? '' : 's'}
          </p>
          <p class="meta mb-0">
            Drag cards or use <kbd>j</kbd>/<kbd>k</kbd> to select, <kbd>J</kbd>/<kbd>K</kbd> to reorder,
            <kbd>=</kbd> to tie, <kbd>x</kbd> to leave out, and <kbd>Enter</kbd> to submit.
          </p>
        </section>
      </aside>
    </div>
  {/if}
{/if}

<style>
  .rank-crumb {
    font-size: 0.84rem;
    color: var(--ink-faint);
    margin-bottom: 0.45rem;
  }

  .rank-round-badge {
    color: var(--ink-faint);
    background: transparent;
    border-color: var(--rule-soft);
  }

  .rank-provisional {
    font-size: 0.84rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
  }

  .rank-size-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
    margin-bottom: 0.9rem;
  }

  .rank-size-label {
    font-size: 0.78rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    margin-right: 0.25rem;
  }

  .rank-size-note {
    font-size: 0.8rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
    margin-left: 0.2rem;
  }

  .rank-board {
    display: flex;
    flex-direction: column;
    gap: 0.55rem;
    transition: opacity 120ms ease;
  }

  .rank-board.is-loading {
    opacity: 0.55;
    pointer-events: none;
  }

  .rank-bucket {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  .rank-bucket.is-tied {
    padding: 0.4rem;
    background: var(--paper-deep);
    border: 1px dashed var(--control-border);
    border-radius: 3px;
  }

  .rank-card {
    --row-thumb-width: 6.5rem;
    --row-thumb-placeholder-size: 1.55rem;
    flex: 1 1 25rem;
    min-width: 0;
    display: flex;
    align-items: stretch;
    gap: 0.65rem;
    padding: 0 0.85rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    cursor: grab;
    transition: border-color 120ms ease, box-shadow 120ms ease;
  }

  .rank-bucket.is-tied .rank-card {
    --row-thumb-width: 4.5rem;
    --row-thumb-placeholder-size: 1.35rem;
  }

  .rank-card.is-selected {
    border-color: var(--accent);
    box-shadow: 0 0 0 1px var(--accent);
  }

  .rank-card.is-focus {
    border-left: 3px solid var(--accent);
  }

  .rank-card.is-dragging {
    opacity: 0.5;
  }

  .rank-card.drop-before {
    box-shadow: 0 -3px 0 0 var(--accent);
  }

  .rank-card.drop-after {
    box-shadow: 0 3px 0 0 var(--accent);
  }

  .rank-card.drop-tie {
    outline: 2px dashed var(--accent);
  }

  .rank-grip {
    color: var(--ink-faint);
    display: inline-flex;
    align-items: center;
    justify-content: center;
    align-self: center;
    cursor: grab;
    touch-action: none;
  }

  .rank-grip:active {
    cursor: grabbing;
  }

  .rank-grip :global(.rank-grip-icon) {
    width: 12px;
    height: 18px;
  }

  .rank-pos {
    align-self: center;
    flex-shrink: 0;
    width: 1.75rem;
    text-align: right;
    font-family: var(--mono);
    font-weight: 600;
    font-size: 0.88rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
  }

  .rank-card-content {
    flex: 1 1 0;
    min-width: 0;
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem 0.65rem;
    padding-block: 0.7rem;
  }

  .rank-card-body {
    flex: 1 1 11rem;
    min-width: 0;
  }

  .rank-card-title {
    display: flex;
    align-items: baseline;
    gap: 0.4rem;
    flex-wrap: wrap;
    font-family: var(--display);
    font-size: 1.04rem;
    overflow-wrap: break-word;
  }

  .rank-card-title a {
    color: var(--ink);
    text-decoration: none;
  }

  .rank-card-title a:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .rank-card-meta {
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-top: 0.12rem;
  }

  .rank-controls {
    display: flex;
    align-items: center;
    gap: 0.28rem;
    flex-shrink: 0;
    margin-left: auto;
  }

  @media (pointer: coarse) {
    .rank-controls .btn-small {
      min-width: 44px;
      min-height: 44px;
    }
    .rank-grip {
      min-width: 32px;
      min-height: 44px;
    }
  }

  .rank-excluded-tray {
    margin-top: 1rem;
    padding: 0.7rem 0.9rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .rank-excluded-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-size: 0.82rem;
    color: var(--ink-soft);
    margin-bottom: 0.45rem;
  }

  .rank-excluded-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .rank-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.55rem;
    margin-top: 1.25rem;
  }

  .inline-form {
    display: inline;
    margin: 0;
  }

  .settled-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 1.35rem 1.5rem;
    max-width: 44rem;
  }

  .settled-focus-head {
    --row-thumb-width: 5.5rem;
    --row-thumb-placeholder-size: 1.6rem;
    display: flex;
    align-items: stretch;
    gap: 1rem;
    margin-bottom: 1rem;
  }

  .settled-focus-head :global(.settled-focus-thumb) {
    min-height: 5.5rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
  }

  .settled-focus-copy {
    flex: 1 1 0;
    min-width: 0;
  }

  .settled-title {
    border: none;
    margin: 0.2rem 0 0.5rem;
    font-size: 1.3rem;
    text-transform: none;
    letter-spacing: 0;
    color: var(--ink);
  }

  @media (max-width: 600px) {
    .settled-focus-head {
      --row-thumb-width: 4.25rem;
      --row-thumb-placeholder-size: 1.35rem;
      gap: 0.75rem;
    }

    .settled-focus-head :global(.settled-focus-thumb) {
      min-height: 4.25rem;
    }

    .rank-card {
      --row-thumb-width: 4.5rem;
      --row-thumb-placeholder-size: 1.3rem;
      display: grid;
      grid-template-columns: auto auto var(--row-thumb-width) minmax(0, 1fr);
      gap: 0 0.55rem;
      padding: 0 0.6rem;
    }
    .rank-card-content {
      display: contents;
    }
    .rank-card-body {
      padding-block: 0.6rem;
    }
    .rank-controls {
      grid-column: 1 / -1;
      margin-left: 0;
      justify-content: flex-end;
      padding: 0.42rem 0.6rem;
      margin-inline: -0.6rem;
      border-top: 1px solid var(--rule-soft);
    }
  }
</style>
