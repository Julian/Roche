import { describe, expect, it, vi } from 'vitest';
import {
  DEFAULT_ROUTE_LOAD_ERROR,
  LAZY_ROUTE_KEYS,
  createRouteLoadController,
  createRouteLoader,
  formatRouteLoadError,
  routeLoader,
  type RouteLoadState,
} from './routeLoader';

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
}

function createDeferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe('routeLoader registry', () => {
  it('registers all 11 secondary routes and excludes eager login/home routes', () => {
    expect(LAZY_ROUTE_KEYS).toEqual([
      'search',
      'feeds',
      'reader',
      'boards',
      'board_reader',
      'lists',
      'list_detail',
      'entry_detail',
      'diary',
      'queue',
      'rank',
    ]);
    expect(LAZY_ROUTE_KEYS).not.toContain('login');
    expect(LAZY_ROUTE_KEYS).not.toContain('home');
    expect(LAZY_ROUTE_KEYS).not.toContain('not_found');

    for (const key of LAZY_ROUTE_KEYS) {
      expect(routeLoader.getCached(key)).toBeNull();
      expect(routeLoader.isCached(key)).toBe(false);
    }
  });
});

describe('createRouteLoader', () => {
  it('caches resolved components for synchronous lookup on revisit without re-importing', async () => {
    const FakeFeeds = { name: 'FeedsPage' };
    const feedsImporter = vi.fn(() => Promise.resolve({ default: FakeFeeds }));
    const loader = createRouteLoader({ feeds: feedsImporter });

    expect(loader.getCached('feeds')).toBeNull();
    expect(loader.isCached('feeds')).toBe(false);

    const first = await loader.load('feeds');
    expect(first).toBe(FakeFeeds);
    expect(loader.getCached('feeds')).toBe(FakeFeeds);
    expect(loader.isCached('feeds')).toBe(true);
    expect(feedsImporter).toHaveBeenCalledTimes(1);

    const second = await loader.load('feeds');
    expect(second).toBe(FakeFeeds);
    expect(feedsImporter).toHaveBeenCalledTimes(1);
  });

  it('deduplicates concurrent in-flight loads for the same route key', async () => {
    const deferred = createDeferred<{ default: { name: string } }>();
    const boardsImporter = vi.fn(() => deferred.promise);
    const feedsImporter = vi.fn(() => Promise.resolve({ default: { name: 'FeedsPage' } }));
    const loader = createRouteLoader({
      boards: boardsImporter,
      feeds: feedsImporter,
    });

    const p1 = loader.load('boards');
    const p2 = loader.load('boards');
    expect(p1).toBe(p2);
    expect(boardsImporter).toHaveBeenCalledTimes(1);

    // Independent route keys load concurrently without waiting on boards.
    const feedsComp = await loader.load('feeds');
    expect(feedsComp.name).toBe('FeedsPage');
    expect(loader.isCached('feeds')).toBe(true);
    expect(loader.isCached('boards')).toBe(false);

    const FakeBoards = { name: 'BoardsPage' };
    deferred.resolve({ default: FakeBoards });

    const [r1, r2] = await Promise.all([p1, p2]);
    expect(r1).toBe(FakeBoards);
    expect(r2).toBe(FakeBoards);
    expect(loader.getCached('boards')).toBe(FakeBoards);
    expect(boardsImporter).toHaveBeenCalledTimes(1);
  });

  it('clears failed in-flight promises so retrying re-invokes the dynamic importer', async () => {
    const FakeRank = { name: 'RankPage' };
    const firstAttempt = createDeferred<{ default: typeof FakeRank }>();
    let calls = 0;
    const rankImporter = vi.fn(() => {
      calls += 1;
      if (calls === 1) {
        return firstAttempt.promise;
      }
      return Promise.resolve({ default: FakeRank });
    });

    const loader = createRouteLoader({ rank: rankImporter });

    const p1 = loader.load('rank');
    const p2 = loader.load('rank');
    expect(p1).toBe(p2);

    firstAttempt.reject(new TypeError('Failed to fetch dynamically imported module: /assets/RankPage.js'));

    await expect(p1).rejects.toThrow(/Failed to fetch/);
    await expect(p2).rejects.toThrow(/Failed to fetch/);
    expect(loader.isCached('rank')).toBe(false);
    expect(loader.getCached('rank')).toBeNull();

    // Retry must actually re-run the importer.
    const recovered = await loader.load('rank');
    expect(recovered).toBe(FakeRank);
    expect(rankImporter).toHaveBeenCalledTimes(2);
    expect(loader.getCached('rank')).toBe(FakeRank);
  });

  it('handles synchronous throws and missing default exports without poisoning cache', async () => {
    const FakeQueue = { name: 'QueuePage' };
    let attempt = 0;
    const queueImporter = vi.fn(() => {
      attempt += 1;
      if (attempt === 1) {
        throw new Error('sync import error');
      }
      if (attempt === 2) {
        return Promise.resolve({ default: undefined as unknown as typeof FakeQueue });
      }
      return Promise.resolve({ default: FakeQueue });
    });

    const loader = createRouteLoader({ queue: queueImporter });

    await expect(loader.load('queue')).rejects.toThrow('sync import error');
    expect(loader.isCached('queue')).toBe(false);

    await expect(loader.load('queue')).rejects.toThrow(/did not export a default component/);
    expect(loader.isCached('queue')).toBe(false);

    const recovered = await loader.load('queue');
    expect(recovered).toBe(FakeQueue);
    expect(queueImporter).toHaveBeenCalledTimes(3);
  });

  it('does not populate cache with stale results when clear() runs mid-flight', async () => {
    const d1 = createDeferred<{ default: { version: number } }>();
    const d2 = createDeferred<{ default: { version: number } }>();
    let call = 0;
    const importer = vi.fn(() => {
      call += 1;
      return call === 1 ? d1.promise : d2.promise;
    });

    const loader = createRouteLoader({ diary: importer });
    const first = loader.load('diary');
    loader.clear();

    const second = loader.load('diary');
    d1.resolve({ default: { version: 1 } });
    await first;
    expect(loader.getCached('diary')).toBeNull();

    d2.resolve({ default: { version: 2 } });
    await second;
    expect(loader.getCached('diary')).toEqual({ version: 2 });
  });
});

describe('createRouteLoadController', () => {
  it('guards against stale navigation resolutions and stale rejections', async () => {
    const slowA = createDeferred<{ default: { name: string } }>();
    const fastB = createDeferred<{ default: { name: string } }>();
    const loader = createRouteLoader({
      boards: () => slowA.promise,
      lists: () => fastB.promise,
    });

    const transitions: Array<RouteLoadState<{ name: string }, 'boards' | 'lists'>> = [];
    const controller = createRouteLoadController(loader, (state) => {
      transitions.push(state);
    });

    const pA = controller.activate('boards');
    const pB = controller.activate('lists');

    const CompB = { name: 'ListsPage' };
    fastB.resolve({ default: CompB });
    expect(await pB).toBe(CompB);
    expect(controller.getState()).toEqual({
      status: 'ready',
      key: 'lists',
      component: CompB,
      error: null,
    });

    // Now the slower chunk for boards finishes after user already moved to lists.
    const CompA = { name: 'BoardsPage' };
    slowA.resolve({ default: CompA });
    expect(await pA).toBeNull();

    // Active UI state must stay on ListsPage, while BoardsPage is still cached in the loader.
    expect(controller.getState()).toEqual({
      status: 'ready',
      key: 'lists',
      component: CompB,
      error: null,
    });
    expect(loader.getCached('boards')).toBe(CompA);

    // Navigating back to boards now resolves synchronously with zero loading flash!
    transitions.length = 0;
    const revisit = await controller.activate('boards');
    expect(revisit).toBe(CompA);
    expect(transitions).toEqual([
      { status: 'ready', key: 'boards', component: CompA, error: null },
    ]);
  });

  it('ignores stale chunk failures after navigating away', async () => {
    const failingA = createDeferred<{ default: { name: string } }>();
    const CompB = { name: 'DiaryPage' };
    const loader = createRouteLoader({
      feeds: () => failingA.promise,
      diary: () => Promise.resolve({ default: CompB }),
    });

    // Pre-cache diary so navigation to diary is synchronous while feeds is still in flight.
    await loader.load('diary');

    const transitions: Array<RouteLoadState<{ name: string }, 'feeds' | 'diary'>> = [];
    const controller = createRouteLoadController(loader, (state) => {
      transitions.push(state);
    });

    const pFeeds = controller.activate('feeds');
    const pDiary = controller.activate('diary');
    expect(await pDiary).toBe(CompB);

    failingA.reject(new TypeError('Failed to fetch dynamically imported module: /assets/FeedsPage.js'));
    expect(await pFeeds).toBeNull();

    expect(controller.getState()).toEqual({
      status: 'ready',
      key: 'diary',
      component: CompB,
      error: null,
    });
    expect(transitions).toEqual([
      { status: 'loading', key: 'feeds', component: null, error: null },
      { status: 'ready', key: 'diary', component: CompB, error: null },
    ]);
    // Failed feeds import was evicted so a later visit will retry cleanly.
    expect(loader.isCached('feeds')).toBe(false);
  });

  it('handles A -> B -> A rapid navigation while A is still in flight', async () => {
    const deferredA = createDeferred<{ default: { name: string } }>();
    const deferredB = createDeferred<{ default: { name: string } }>();
    const importA = vi.fn(() => deferredA.promise);
    const importB = vi.fn(() => deferredB.promise);

    const loader = createRouteLoader({
      reader: importA,
      boards: importB,
    });

    const transitions: Array<RouteLoadState<{ name: string }, 'reader' | 'boards'>> = [];
    const controller = createRouteLoadController(loader, (s) => transitions.push(s));

    const p1 = controller.activate('reader');
    const p2 = controller.activate('boards');
    const p3 = controller.activate('reader');

    expect(importA).toHaveBeenCalledTimes(1);

    deferredB.resolve({ default: { name: 'BoardsPage' } });
    expect(await p2).toBeNull();

    const CompReader = { name: 'ReaderPage' };
    deferredA.resolve({ default: CompReader });
    expect(await p1).toBeNull();
    expect(await p3).toBe(CompReader);

    expect(controller.getState()).toEqual({
      status: 'ready',
      key: 'reader',
      component: CompReader,
      error: null,
    });
    expect(transitions.filter((t) => t.status === 'ready')).toHaveLength(1);
  });

  it('transitions error -> loading -> ready when retry() succeeds after a failed load', async () => {
    const CompEntry = { name: 'EntryDetailPage' };
    let attempts = 0;
    const entryImporter = vi.fn(() => {
      attempts += 1;
      if (attempts === 1) {
        return Promise.reject(
          new TypeError('Failed to fetch dynamically imported module: https://roche.local/assets/EntryDetailPage.js'),
        );
      }
      return Promise.resolve({ default: CompEntry });
    });

    const loader = createRouteLoader({ entry_detail: entryImporter });
    const transitions: Array<RouteLoadState<{ name: string }, 'entry_detail'>> = [];
    const controller = createRouteLoadController(loader, (s) => transitions.push(s));

    expect(await controller.activate('entry_detail')).toBeNull();
    expect(controller.getState()).toEqual({
      status: 'error',
      key: 'entry_detail',
      component: null,
      error: DEFAULT_ROUTE_LOAD_ERROR,
    });

    expect(await controller.retry()).toBe(CompEntry);
    expect(entryImporter).toHaveBeenCalledTimes(2);
    expect(transitions).toEqual([
      { status: 'loading', key: 'entry_detail', component: null, error: null },
      { status: 'error', key: 'entry_detail', component: null, error: DEFAULT_ROUTE_LOAD_ERROR },
      { status: 'loading', key: 'entry_detail', component: null, error: null },
      { status: 'ready', key: 'entry_detail', component: CompEntry, error: null },
    ]);
  });

  it('ignores resolutions and rejections after dispose()', async () => {
    const deferred = createDeferred<{ default: { name: string } }>();
    const loader = createRouteLoader({ search: () => deferred.promise });
    const onChange = vi.fn();
    const controller = createRouteLoadController(loader, onChange);

    const pending = controller.activate('search');
    expect(onChange).toHaveBeenCalledTimes(1);

    controller.dispose();
    deferred.resolve({ default: { name: 'SearchPage' } });
    expect(await pending).toBeNull();
    expect(onChange).toHaveBeenCalledTimes(1);

    // Subsequent activate/retry calls after dispose are no-ops.
    expect(await controller.activate('search')).toBeNull();
    expect(await controller.retry()).toBeNull();
    expect(onChange).toHaveBeenCalledTimes(1);

    // Post-dispose rejections are also ignored cleanly.
    const rejected = createDeferred<{ default: { name: string } }>();
    const rejectLoader = createRouteLoader({ feeds: () => rejected.promise });
    const onRejectChange = vi.fn();
    const rejectController = createRouteLoadController(rejectLoader, onRejectChange);
    const pendingReject = rejectController.activate('feeds');
    rejectController.dispose();
    rejected.reject(new Error('Network down'));
    expect(await pendingReject).toBeNull();
    expect(onRejectChange).toHaveBeenCalledTimes(1);
  });
});

describe('formatRouteLoadError', () => {
  it('normalizes browser dynamic-import network errors into user-friendly copy', () => {
    expect(
      formatRouteLoadError(
        new TypeError('Failed to fetch dynamically imported module: https://example.com/assets/x.js'),
      ),
    ).toBe(DEFAULT_ROUTE_LOAD_ERROR);
    expect(formatRouteLoadError(new TypeError('Importing a module script failed.'))).toBe(
      DEFAULT_ROUTE_LOAD_ERROR,
    );
    expect(
      formatRouteLoadError(new TypeError('error loading dynamically imported module: /assets/x.js')),
    ).toBe(DEFAULT_ROUTE_LOAD_ERROR);
  });

  it('preserves concise explicit error messages and falls back on non-Error values', () => {
    expect(formatRouteLoadError(new Error('Chunk checksum mismatch'))).toBe('Chunk checksum mismatch');
    expect(formatRouteLoadError(new Error(''))).toBe(DEFAULT_ROUTE_LOAD_ERROR);
    expect(formatRouteLoadError(new Error('x'.repeat(200)))).toBe(DEFAULT_ROUTE_LOAD_ERROR);
    expect(formatRouteLoadError(null)).toBe(DEFAULT_ROUTE_LOAD_ERROR);
    expect(formatRouteLoadError('network error')).toBe(DEFAULT_ROUTE_LOAD_ERROR);
  });
});
