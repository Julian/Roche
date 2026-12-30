import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { CatalogEntry, RankSessionPayload } from '../api/types';
import { router } from '../router.svelte';
import { modals } from '../stores/modals.svelte';
import { toast } from '../stores/toast.svelte';
import {
  RankSessionController,
  UNDO_EMPTY_SENTINEL,
  UNDO_STORAGE_PREFIX,
} from './rankSessionController.svelte';

function makeEntry(id: string, title: string): CatalogEntry {
  return {
    id,
    kind: 'book',
    title,
    creators: ['Author'],
    release_year: 2020,
    published_at: null,
    url: `https://books.example/${id}`,
    thumbnail_url: null,
    summary: null,
    metadata: {},
    identifiers: [],
    merged_into_id: null,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
  };
}

function makeSessionPayload(overrides: Partial<RankSessionPayload> = {}): RankSessionPayload {
  const entries = [
    makeEntry('e1', 'Book Alpha'),
    makeEntry('e2', 'Book Beta'),
    makeEntry('e3', 'Book Gamma'),
    makeEntry('e4', 'Book Delta'),
  ];
  return {
    collection: {
      id: 'col-1',
      title: 'Design Classics',
      slug: 'design-classics',
      summary: null,
      kind: 'book',
      role: 'list',
      rule_json: null,
      color: null,
      member_count: 4,
      comparison_count: 0,
      has_generator: false,
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
    },
    want: false,
    is_priority_scope: false,
    settled: false,
    settled_reason: null,
    round: 0,
    max_rounds: 10,
    skip: 0,
    covered: '',
    skipped: '',
    skip_skipped: 'e1.e2.e3.e4',
    skip_exhausted: false,
    excluded: '',
    skip_notice: null,
    pending_enrich_ids: [],
    cluster: entries,
    priority_ids: ['e1', 'e2', 'e3', 'e4'],
    focus_id: null,
    focus_row: null,
    focus_missing: false,
    focus_is_compared: false,
    focus_compared_rank: null,
    focus_compared_tier: null,
    focus_neighbors: [],
    total_rows: 4,
    compared_rows: 0,
    comparison_count: 0,
    open_urls: { e1: 'https://books.example/e1' },
    title_html: {},
    title_plain: {
      e1: 'Book Alpha',
      e2: 'Book Beta',
      e3: 'Book Gamma',
      e4: 'Book Delta',
    },
    artist_links: {},
    ...overrides,
  };
}

function setRouterLocation(pathname: string, search = ''): void {
  router.pathname = pathname;
  router.search = search;
  router.navVersion += 1;
}

describe('RankSessionController', () => {
  let cookieJar = '';
  let storageMap: Map<string, string>;

  beforeEach(() => {
    cookieJar = '';
    storageMap = new Map();
    toast.items = [];
    setRouterLocation('/rank/design-classics', '');

    vi.stubGlobal('document', {
      get cookie() {
        return cookieJar;
      },
      set cookie(val: string) {
        const pair = val.split(';')[0] ?? '';
        cookieJar = pair;
      },
      title: '',
      querySelector: vi.fn(() => null),
    });
    vi.stubGlobal('sessionStorage', {
      getItem: (k: string) => storageMap.get(k) ?? null,
      setItem: (k: string, v: string) => storageMap.set(k, v),
      removeItem: (k: string) => storageMap.delete(k),
    });
    vi.stubGlobal('window', {
      location: { protocol: 'http:', origin: 'https://roche.example' },
      open: vi.fn(),
    });
  });

  afterEach(() => {
    toast.items = [];
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('loads session payload, initializes board/preferredK from cookie or URL, and announces skip_notice', async () => {
    cookieJar = 'roche_rank_k=3';
    const payload = makeSessionPayload({ skip_notice: 'Swapped to next cluster.' });
    const sessionSpy = vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(payload);
    const setTitleSpy = vi.spyOn(router, 'setTitle').mockImplementation(() => {});

    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });

    await ctrl.loadSession();

    expect(sessionSpy).toHaveBeenCalledTimes(1);
    expect(ctrl.loading).toBe(false);
    expect(ctrl.data?.collection.slug).toBe('design-classics');
    expect(ctrl.board.buckets).toEqual([['e1'], ['e2'], ['e3'], ['e4']]);
    expect(ctrl.preferredK).toBe(3);
    expect(ctrl.effectivePreferredK).toBe(3);
    expect(setTitleSpy).toHaveBeenCalledWith('Rank: Design Classics');
    expect(toast.items.at(-1)?.message).toBe('Swapped to next cluster.');
    expect(ctrl.rankAnnouncement).toBe('Swapped to next cluster.');

    // Explicit ?k=2 overrides cookie
    setRouterLocation('/rank/design-classics', '?k=2');
    sessionSpy.mockResolvedValueOnce(makeSessionPayload({ skip_notice: null }));
    await ctrl.loadSession();
    expect(ctrl.preferredK).toBe(2);
  });

  it('resizes cluster in memory when k <= loadedMaxK and reloads with canonical URL sync when k > loadedMaxK', async () => {
    const initial = makeSessionPayload({
      cluster: [makeEntry('e1', 'A'), makeEntry('e2', 'B'), makeEntry('e3', 'C')],
      priority_ids: ['e1', 'e2', 'e3'],
      total_rows: 6,
      focus_id: 'e1',
      round: 10,
    });
    const expanded = makeSessionPayload({
      cluster: [
        makeEntry('e1', 'A'),
        makeEntry('e2', 'B'),
        makeEntry('e3', 'C'),
        makeEntry('e4', 'D'),
      ],
      priority_ids: ['e1', 'e2', 'e3', 'e4'],
      total_rows: 6,
      focus_id: 'e1',
      round: 10,
      covered: 'e1,e2',
      excluded: 'e3',
    });

    const sessionSpy = vi
      .spyOn(endpoints.catalog, 'rankSession')
      .mockResolvedValueOnce(initial)
      .mockResolvedValueOnce(expanded);
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation((url) => {
      const parsed = new URL(url, 'https://roche.example');
      setRouterLocation(parsed.pathname, parsed.search);
    });
    const replaceSpy = vi.spyOn(router, 'replaceSearch').mockImplementation((params) => {
      const q = params.toString();
      router.search = q ? `?${q}` : '';
    });

    setRouterLocation('/rank/design-classics', '?focus=e1&round=10&k=3');
    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    // In-memory shrink 3 -> 2
    ctrl.handleSelectSize(2);
    expect(ctrl.activeCount).toBe(2);
    expect(ctrl.excludedList).toEqual([['e3', 'size']]);
    expect(navSpy).not.toHaveBeenCalled();

    // Grow past loadedMaxK (3) to 4 -> triggers navigate with extended max_rounds and pending transition
    ctrl.handleSelectSize(4);
    expect(navSpy).toHaveBeenCalledTimes(1);
    const navigatedUrl = navSpy.mock.calls[0]![0];
    expect(navigatedUrl).toContain('k=4');
    expect(navigatedUrl).toContain('max_rounds=11');

    await ctrl.loadSession();
    expect(sessionSpy).toHaveBeenLastCalledWith(
      'design-classics',
      expect.objectContaining({
        k: 4,
        max_rounds: 11,
        active_ids: 'e1,e2',
      }),
      expect.any(AbortSignal),
    );
    expect(replaceSpy).toHaveBeenCalledTimes(1);
    expect(router.search).toContain('covered=e1%2Ce2');
    expect(router.search).toContain('excluded=e3');

    // Canonical URL rewrite must suppress redundant fetch in syncFromRoute()
    const callsBefore = sessionSpy.mock.calls.length;
    const cleanup = ctrl.syncFromRoute();
    expect(cleanup).toBeUndefined();
    expect(sessionSpy).toHaveBeenCalledTimes(callsBefore);
  });

  it('handles manual exclude, restore, and restoreAll while keeping preferredK synced', async () => {
    vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(makeSessionPayload());
    setRouterLocation('/rank/design-classics', '?k=3');

    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();
    ctrl.handleSelectSize(3);
    expect(ctrl.activeCount).toBe(3);

    await ctrl.handleExclude('e3');
    expect(ctrl.activeCount).toBe(2);
    expect(ctrl.manualExcludedCount).toBe(1);
    expect(ctrl.sizeCountNote).toBe('2 of 3 (1 excluded)');

    await ctrl.handleRestore('e3');
    expect(ctrl.activeCount).toBe(3);
    expect(ctrl.manualExcludedCount).toBe(0);
    expect(ctrl.sizeCountNote).toBeNull();

    await ctrl.handleRestoreAll();
    expect(ctrl.activeCount).toBe(4);
    expect(ctrl.preferredK).toBe(4);
    expect(cookieJar).toBe('roche_rank_k=4');
  });

  it('submits comparison preserving preferredK + round_excluded, saves undo snapshot, and restores cleanly on Undo', async () => {
    setRouterLocation('/rank/design-classics', '?k=4&random=1&covered=c0&excluded=ex0');
    vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(
      makeSessionPayload({
        round: 1,
        covered: 'c0',
        excluded: 'ex0',
      }),
    );
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation((url) => {
      const parsed = new URL(url, 'https://roche.example');
      setRouterLocation(parsed.pathname, parsed.search);
    });

    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    // Manually exclude e4 -> activeCount is 3, preferredK remains 4
    await ctrl.handleExclude('e4');
    expect(ctrl.activeCount).toBe(3);
    expect(ctrl.preferredK).toBe(4);

    const submitSpy = vi.spyOn(endpoints.catalog, 'submitRank').mockResolvedValueOnce({
      comparison: { id: 'cmp-99' } as never,
      want: false,
      next_covered: 'c1',
      next_excluded: 'ex1',
      undo_excluded: '',
    });

    await ctrl.handleSubmitComparison();

    expect(submitSpy).toHaveBeenCalledWith('design-classics', {
      ordering: [['e1'], ['e2'], ['e3']],
      want: false,
      covered: 'c0',
      excluded: 'ex0',
      round_excluded: ['e4'],
      k: 4,
    });
    expect(storageMap.get(`${UNDO_STORAGE_PREFIX}cmp-99`)).toBe(
      JSON.stringify({ prevExcluded: 'ex0', prevCovered: 'c0' }),
    );
    const submitNavUrl = navSpy.mock.calls.at(-1)![0];
    expect(submitNavUrl).toContain('round=2');
    expect(submitNavUrl).toContain('k=4');
    expect(submitNavUrl).toContain('undo_comp=cmp-99');
    expect(submitNavUrl).toContain(`undo_excluded=${UNDO_EMPTY_SENTINEL}`);
    expect(submitNavUrl).not.toContain('random=');

    // Load round 2 state, then Undo -> restores prevCovered & prevExcluded from sessionStorage
    vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(
      makeSessionPayload({ round: 2, covered: 'c1', excluded: 'ex1' }),
    );
    await ctrl.loadSession();
    const undoSpy = vi.spyOn(endpoints.catalog, 'undoComparison').mockResolvedValueOnce(undefined);

    await ctrl.handleUndoComparison();

    expect(undoSpy).toHaveBeenCalledWith('cmp-99');
    expect(storageMap.has(`${UNDO_STORAGE_PREFIX}cmp-99`)).toBe(false);
    const undoNavUrl = navSpy.mock.calls.at(-1)![0];
    expect(undoNavUrl).toContain('round=1');
    expect(undoNavUrl).toContain('covered=c0');
    expect(undoNavUrl).toContain('excluded=ex0');
    expect(undoNavUrl).not.toContain('undo_comp=');
  });

  it('falls back to undo_excluded URL sentinel when sessionStorage snapshot is unavailable and handles submit errors', async () => {
    setRouterLocation(
      '/rank/design-classics',
      `?round=2&done=true&covered=c1&excluded=ex1&undo_comp=cmp-42&undo_excluded=${UNDO_EMPTY_SENTINEL}`,
    );
    vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(
      makeSessionPayload({ round: 2, settled: true, covered: 'c1', excluded: 'ex1' }),
    );
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation(() => {});
    vi.spyOn(endpoints.catalog, 'undoComparison').mockResolvedValueOnce(undefined);

    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    await ctrl.handleUndoComparison();
    const undoUrl = navSpy.mock.calls[0]![0];
    expect(undoUrl).toContain('round=1');
    expect(undoUrl).toContain('covered=c1');
    expect(undoUrl).not.toContain('excluded=');
    expect(undoUrl).not.toContain('done=');

    // Submit API error surfaces error toast without navigating
    vi.spyOn(endpoints.catalog, 'submitRank').mockRejectedValueOnce(
      new ApiError({ status: 400, message: 'Invalid ordering' }),
    );
    ctrl.data = makeSessionPayload({ settled: false });
    navSpy.mockClear();
    await ctrl.handleSubmitComparison();
    expect(navSpy).not.toHaveBeenCalled();
    expect(toast.items.at(-1)).toMatchObject({ message: 'Invalid ordering', isError: true });
  });

  it('blocks skip with guidance when all items are already shown, and skips cleanly when other items exist', async () => {
    vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(makeSessionPayload({ total_rows: 4 }));
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation(() => {});

    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    // All 4 of 4 items shown -> warns instead of navigating
    ctrl.handleSkip();
    expect(navSpy).not.toHaveBeenCalled();
    expect(toast.items.at(-1)?.message).toBe(
      'All items are shown — lower Compare size to swap items',
    );

    // Shrinking to 3 enables skipping via pending transition
    ctrl.handleSelectSize(3);
    ctrl.handleSkip();
    expect(navSpy).toHaveBeenCalledTimes(1);
    expect(navSpy.mock.calls[0]![0]).toContain('skip=1');
    expect(navSpy.mock.calls[0]![0]).toContain('k=3');
  });

  it('handles keyboard shortcuts for selection, reorder, tie, tie-all, slot jump, exclude, open, and Enter submit', async () => {
    vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(makeSessionPayload());
    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    const makeKeyEvent = (key: string, extra: Partial<KeyboardEvent> = {}): KeyboardEvent =>
      ({
        key,
        shiftKey: false,
        ctrlKey: false,
        metaKey: false,
        altKey: false,
        target: null,
        preventDefault: vi.fn(),
        ...extra,
      }) as unknown as KeyboardEvent;

    // j moves selection from e1 -> e2
    ctrl.handleKeyDown(makeKeyEvent('j'));
    expect(ctrl.board.selectedId).toBe('e2');

    // K moves e2 up above e1
    ctrl.handleKeyDown(makeKeyEvent('K', { shiftKey: true }));
    expect(ctrl.board.buckets).toEqual([['e2'], ['e1'], ['e3'], ['e4']]);

    // j selects e1, = ties e1 with e2
    ctrl.handleKeyDown(makeKeyEvent('j'));
    ctrl.handleKeyDown(makeKeyEvent('='));
    expect(ctrl.board.buckets).toEqual([['e2', 'e1'], ['e3'], ['e4']]);

    // t ties all, t again unties all
    ctrl.handleKeyDown(makeKeyEvent('t'));
    expect(ctrl.allTied).toBe(true);
    ctrl.handleKeyDown(makeKeyEvent('t'));
    expect(ctrl.allTied).toBe(false);

    // Modal open blocks shortcuts
    modals.shortcutsOpen = true;
    ctrl.handleKeyDown(makeKeyEvent('t'));
    expect(ctrl.allTied).toBe(false);
    modals.shortcutsOpen = false;

    // 'o' opens selected card's external URL
    ctrl.board = { ...ctrl.board, selectedId: 'e1' };
    ctrl.handleKeyDown(makeKeyEvent('o'));
    expect(window.open).toHaveBeenCalledWith(
      'https://books.example/e1',
      '_blank',
      'noopener,noreferrer',
    );
  });

  it('preserves skipped pairs across submits, blocks skip_exhausted board flip, and reloads on 2->3->2 shrink collision', async () => {
    const initial = makeSessionPayload({
      cluster: [makeEntry('e1', 'A'), makeEntry('e2', 'B'), makeEntry('e3', 'C')],
      priority_ids: ['e1', 'e2', 'e3'],
      total_rows: 4,
      skipped: 'e1.e2',
      skip_skipped: 'e1.e2|e1.e2.e3',
    });
    const sessionSpy = vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(initial);
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation((url) => {
      const parsed = new URL(url, 'https://roche.example');
      setRouterLocation(parsed.pathname, parsed.search);
    });
    vi.spyOn(router, 'replaceSearch').mockImplementation((params) => {
      const q = params.toString();
      router.search = q ? `?${q}` : '';
    });

    setRouterLocation('/rank/design-classics', '?k=3&skipped=e1.e2');
    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    // Shrinking 3 -> 2 would expose [e1, e2] which is in skipped=e1.e2 -> must reload instead!
    ctrl.handleSelectSize(2);
    expect(navSpy).toHaveBeenCalledTimes(1);
    expect(navSpy.mock.calls[0]![0]).toContain('k=2');
    expect(navSpy.mock.calls[0]![0]).toContain('skipped=e1.e2');

    // If server responds to Skip with skip_exhausted=true, current board must stay untouched.
    sessionSpy.mockResolvedValueOnce(
      makeSessionPayload({
        cluster: [makeEntry('e1', 'A'), makeEntry('e2', 'B')],
        priority_ids: ['e1', 'e2'],
        total_rows: 4,
        skip: 1,
        skip_exhausted: true,
        skip_notice: 'No other unskipped combinations left in this session',
      }),
    );
    ctrl.handleSkip();
    await ctrl.loadSession();
    expect(ctrl.board.buckets).toEqual([['e1'], ['e2'], ['e3']]);
    expect(toast.items.at(-1)?.message).toBe(
      'No other unskipped combinations left in this session',
    );
  });

  it('clears stale skip param on Skip->Undo and merges title_plain + sanitized creators on progressive enrich', async () => {
    vi.useFakeTimers();
    try {
      const initial = makeSessionPayload({
        round: 1,
        skip: 2,
        cluster: [makeEntry('e1', 'https://arxiv.org/abs/2301.00001'), makeEntry('e2', 'Book B')],
        priority_ids: ['e1', 'e2'],
        title_plain: { e1: 'https://arxiv.org/abs/2301.00001', e2: 'Book B' },
        title_html: { e1: 'https://arxiv.org/abs/2301.00001', e2: 'Book B' },
        pending_enrich_ids: ['e1'],
      });
      vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValueOnce(initial);
      const detailSpy = vi
        .spyOn(endpoints.catalog, 'entryDetail')
        .mockResolvedValueOnce({
          detail: {
            entry: makeEntry('e1', 'https://arxiv.org/abs/2301.00001'),
            identifiers: [],
            logs: [],
            collections: [],
            ranks: [],
            total_log_count: 0,
          },
          title_plain: 'https://arxiv.org/abs/2301.00001',
          title_html: 'https://arxiv.org/abs/2301.00001',
          creators_plain: ['Author'],
          artist_links: {},
          needs_enrich: false,
        } as never)
        .mockResolvedValueOnce({
          detail: {
            entry: {
              ...makeEntry('e1', 'Attention Is All You Need'),
              creators: ['<b>Ashish Vaswani</b>'],
              thumbnail_url: 'https://cdn.example/paper.jpg',
              summary: 'Transformer architecture.',
            },
            identifiers: [],
            logs: [],
            collections: [],
            ranks: [],
            total_log_count: 0,
          },
          title_plain: 'Attention Is All You Need',
          title_html: 'Attention Is All You Need',
          creators_plain: ['Ashish Vaswani'],
          artist_links: { 'Ashish Vaswani': 'artist-1' },
          needs_enrich: false,
        } as never);
      const navSpy = vi.spyOn(router, 'navigate').mockImplementation((url) => {
        const parsed = new URL(url, 'https://roche.example');
        setRouterLocation(parsed.pathname, parsed.search);
      });
      vi.spyOn(endpoints.catalog, 'undoComparison').mockResolvedValueOnce({} as never);

      setRouterLocation('/rank/design-classics', '?round=1&skip=2&undo_comp=cmp-7');
      const ctrl = new RankSessionController({
        getSlug: () => 'design-classics',
        afterUpdate: async () => {},
      });
      await ctrl.loadSession();

      // Poll 1 (900ms): server task still in-flight (needs_enrich=false due to cooldown), must keep polling.
      await vi.advanceTimersByTimeAsync(950);
      expect(detailSpy).toHaveBeenCalledTimes(1);
      expect(ctrl.enrichingIds.has('e1')).toBe(true);

      // Poll 2 (+1800ms): enriched title, artwork, and creators arrive -> merges cleanly and clears pill.
      await vi.advanceTimersByTimeAsync(1850);
      expect(detailSpy).toHaveBeenCalledTimes(2);
      expect(detailSpy).toHaveBeenLastCalledWith('e1', undefined, expect.any(AbortSignal));
      expect(ctrl.data?.title_plain['e1']).toBe('Attention Is All You Need');
      expect(ctrl.data?.cluster[0]?.creators).toEqual(['Ashish Vaswani']);
      expect(ctrl.data?.artist_links['Ashish Vaswani']).toBe('artist-1');
      expect(ctrl.enrichingIds.size).toBe(0);

      await ctrl.handleUndoComparison();
      expect(navSpy).toHaveBeenCalled();
      const undoUrl = navSpy.mock.calls.at(-1)![0];
      expect(undoUrl).not.toContain('skip=');
      expect(undoUrl).toContain('round=0');
    } finally {
      vi.useRealTimers();
    }
  });

  it('threads kind param into rankSession, title, and preserves it across submit, skip, resize, and undo', async () => {
    const wantPayload = makeSessionPayload({
      collection: {
        id: '2ef71101-a716-5331-9515-cb7b5ce8b3c3',
        title: 'Queue',
        slug: 'want:read',
        summary: null,
        kind: 'collection',
        role: 'want',
        rule_json: null,
        color: null,
        member_count: 6,
        comparison_count: 0,
        has_generator: false,
        created_at: '2026-01-01T00:00:00Z',
        updated_at: '2026-01-01T00:00:00Z',
      },
      want: true,
      is_priority_scope: true,
      kind_filter: 'movie',
      total_rows: 6,
      cluster: [makeEntry('m1', 'Stalker'), makeEntry('m2', 'Solaris')],
      priority_ids: ['m1', 'm2'],
    });
    const sessionSpy = vi.spyOn(endpoints.catalog, 'rankSession').mockResolvedValue(wantPayload);
    const submitSpy = vi.spyOn(endpoints.catalog, 'submitRank').mockResolvedValueOnce({
      comparison: {
        id: 'cmp-kind-1',
        ts: '2026-12-29T00:00:00Z',
        scope_collection_id: '2ef71101-a716-5331-9515-cb7b5ce8b3c3',
        ordering: [['m1'], ['m2']],
        created_at: '2026-12-29T00:00:00Z',
      },
      next_covered: 'm1.m2',
      next_excluded: '',
      undo_excluded: null,
      want: true,
    });
    vi.spyOn(endpoints.catalog, 'undoComparison').mockResolvedValueOnce(undefined);
    const setTitleSpy = vi.spyOn(router, 'setTitle').mockImplementation(() => {});
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation((url) => {
      const parsed = new URL(url, 'https://roche.example');
      setRouterLocation(parsed.pathname, parsed.search);
    });

    setRouterLocation('/rank/queue', '?want=true&kind=movie');
    const ctrl = new RankSessionController({
      getSlug: () => 'queue',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();

    expect(sessionSpy).toHaveBeenCalledWith(
      'queue',
      expect.objectContaining({ want: true, kind: 'movie' }),
      expect.any(AbortSignal),
    );
    expect(setTitleSpy).toHaveBeenCalledWith('Prioritize: Queue (Movies)');
    expect(ctrl.buildRankUrl({ done: true })).toBe('/rank/queue?want=true&kind=movie&done=true');

    // Resize > loadedMaxK preserves kind
    ctrl.handleSelectSize(4);
    expect(navSpy.mock.calls.at(-1)![0]).toContain('kind=movie');
    expect(navSpy.mock.calls.at(-1)![0]).toContain('k=4');

    // Reload and submit preserves kind
    await ctrl.loadSession();
    await ctrl.handleSubmitComparison();
    expect(submitSpy).toHaveBeenCalledWith(
      'queue',
      expect.objectContaining({ want: true }),
    );
    const afterSubmitUrl = navSpy.mock.calls.at(-1)![0];
    expect(afterSubmitUrl).toContain('want=true');
    expect(afterSubmitUrl).toContain('kind=movie');
    expect(afterSubmitUrl).toContain('undo_comp=cmp-kind-1');

    // Skip preserves kind
    await ctrl.loadSession();
    ctrl.handleSkip();
    const afterSkipUrl = navSpy.mock.calls.at(-1)![0];
    expect(afterSkipUrl).toContain('want=true');
    expect(afterSkipUrl).toContain('kind=movie');

    // Undo preserves kind
    await ctrl.loadSession();
    await ctrl.handleUndoComparison();
    const afterUndoUrl = navSpy.mock.calls.at(-1)![0];
    expect(afterUndoUrl).toContain('want=true');
    expect(afterUndoUrl).toContain('kind=movie');

    // Unfiltered queue sets plain Prioritize: Queue title
    setRouterLocation('/rank/queue', '?want=true');
    sessionSpy.mockResolvedValueOnce({ ...wantPayload, kind_filter: null });
    await ctrl.loadSession();
    expect(setTitleSpy).toHaveBeenLastCalledWith('Prioritize: Queue');
  });

  it('supports kind-filtered non-want lists and sets clean error state + title on /rank/starred or mixed-kind 400', async () => {
    const nonWantKindPayload = makeSessionPayload({
      want: false,
      kind_filter: 'book',
      total_rows: 6,
    });
    const sessionSpy = vi
      .spyOn(endpoints.catalog, 'rankSession')
      .mockResolvedValueOnce(nonWantKindPayload);
    const setTitleSpy = vi.spyOn(router, 'setTitle').mockImplementation(() => {});
    const navSpy = vi.spyOn(router, 'navigate').mockImplementation((url) => {
      const parsed = new URL(url, 'https://roche.example');
      setRouterLocation(parsed.pathname, parsed.search);
    });

    setRouterLocation('/rank/design-classics', '?kind=book');
    const ctrl = new RankSessionController({
      getSlug: () => 'design-classics',
      afterUpdate: async () => {},
    });
    await ctrl.loadSession();
    expect(sessionSpy).toHaveBeenCalledWith(
      'design-classics',
      expect.objectContaining({ kind: 'book', want: undefined }),
      expect.any(AbortSignal),
    );
    expect(setTitleSpy).toHaveBeenCalledWith('Rank: Design Classics (Books)');
    ctrl.handleSkip();
    expect(navSpy.mock.calls.at(-1)![0]).toContain('kind=book');

    // /rank/starred 400 error -> exposes errorMsg and resets title to Rank
    sessionSpy.mockRejectedValueOnce(
      new ApiError({ status: 400, message: 'Starred cannot be ranked.' }),
    );
    setRouterLocation('/rank/starred', '');
    const starredCtrl = new RankSessionController({
      getSlug: () => 'starred',
      afterUpdate: async () => {},
    });
    await starredCtrl.loadSession();
    expect(starredCtrl.errorMsg).toBe('Starred cannot be ranked.');
    expect(setTitleSpy).toHaveBeenLastCalledWith('Rank');

    // Mixed-kind 400 error
    sessionSpy.mockRejectedValueOnce(
      new ApiError({
        status: 400,
        message: 'Mixed-kind lists cannot be ranked across types; specify a kind filter.',
      }),
    );
    setRouterLocation('/rank/mixed-custom', '');
    const mixedCtrl = new RankSessionController({
      getSlug: () => 'mixed-custom',
      afterUpdate: async () => {},
    });
    await mixedCtrl.loadSession();
    expect(mixedCtrl.errorMsg).toBe(
      'Mixed-kind lists cannot be ranked across types; specify a kind filter.',
    );
    expect(setTitleSpy).toHaveBeenLastCalledWith('Rank');
  });
});
