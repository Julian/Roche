import { describe, expect, it, vi } from 'vitest';
import {
  DEFAULT_ROUTE_LOAD_ERROR,
  createRouteLoader,
  formatRouteLoadError,
  routeLoader,
  type LazyRouteKey,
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
  it('starts uncached for all 11 lazy secondary routes', () => {
    const lazyRoutes: readonly LazyRouteKey[] = [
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
    ];
    for (const key of lazyRoutes) {
      expect(routeLoader.getCached(key)).toBeNull();
    }
  });
});

describe('createRouteLoader', () => {
  it('caches resolved components for synchronous lookup on revisit without re-importing', async () => {
    const FakeFeeds = { name: 'FeedsPage' };
    const feedsImporter = vi.fn(() => Promise.resolve({ default: FakeFeeds }));
    const loader = createRouteLoader({ feeds: feedsImporter });

    expect(loader.getCached('feeds')).toBeNull();

    const first = await loader.load('feeds');
    expect(first).toBe(FakeFeeds);
    expect(loader.getCached('feeds')).toBe(FakeFeeds);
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

    const feedsComp = await loader.load('feeds');
    expect(feedsComp.name).toBe('FeedsPage');
    expect(loader.getCached('feeds')).toBe(feedsComp);
    expect(loader.getCached('boards')).toBeNull();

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
    expect(loader.getCached('rank')).toBeNull();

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
    expect(loader.getCached('queue')).toBeNull();

    await expect(loader.load('queue')).rejects.toThrow(/did not export a default component/);
    expect(loader.getCached('queue')).toBeNull();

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
