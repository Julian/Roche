import { describe, expect, it, vi } from 'vitest';
import { WANT_TO_READ_COLLECTION_ID } from './api/types';
import {
  activeNavForRoute,
  canonicalizePath,
  restoreScrollPosition,
  router,
  type RouteMatch,
  type ScrollRestoreEnvironment,
} from './router.svelte';

function resolveRoute(pathname: string, search = ''): RouteMatch {
  const prevPath = router.pathname;
  const prevSearch = router.search;
  try {
    router.pathname = pathname;
    router.search = search;
    return router.route;
  } finally {
    router.pathname = prevPath;
    router.search = prevSearch;
  }
}

describe('canonicalizePath', () => {
  it('canonicalizes legacy /inbox, /starred, and /rank paths including trailing slashes', () => {
    expect(canonicalizePath('/inbox')).toBe('/');
    expect(canonicalizePath('/inbox/')).toBe('/');
    expect(canonicalizePath('/inbox///')).toBe('/');
    expect(canonicalizePath('/starred')).toBe('/lists/starred');
    expect(canonicalizePath('/starred/')).toBe('/lists/starred');
    expect(canonicalizePath('/rank')).toBe('/lists');
    expect(canonicalizePath('/rank/')).toBe('/lists');
  });

  it('leaves canonical paths untouched', () => {
    expect(canonicalizePath('/')).toBe('/');
    expect(canonicalizePath('/feeds')).toBe('/feeds');
    expect(canonicalizePath('/lists/starred')).toBe('/lists/starred');
  });
});

describe('router matching & activeNavForRoute', () => {
  it('routes / and /inbox (with query params) to home', () => {
    const home = resolveRoute('/', '?feed=abc&status=all');
    expect(home.name).toBe('home');
    expect(home.query.get('feed')).toBe('abc');
    expect(activeNavForRoute(home)).toBe('home');

    const legacy = resolveRoute('/inbox/', '?kind=article&q=rust');
    expect(legacy.name).toBe('home');
    expect(legacy.query.get('kind')).toBe('article');
    expect(legacy.query.get('q')).toBe('rust');
    expect(activeNavForRoute(legacy)).toBe('home');
  });

  it('highlights the matching nav section when returning from reader', () => {
    expect(activeNavForRoute(resolveRoute('/reader/item-1', ''))).toBe('home');
    expect(activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2F%3Ffeed%3D123'))).toBe(
      'home',
    );
    expect(activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2Finbox'))).toBe('home');
    expect(activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2Fqueue'))).toBe('queue');
    expect(activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2Fboards%2F1'))).toBe(
      'boards',
    );
    expect(
      activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2Fboards%2F1%2Fread%2F42')),
    ).toBe('boards');
    expect(activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2Flists%2Fstarred'))).toBe(
      'starred',
    );
    expect(activeNavForRoute(resolveRoute('/reader/item-1', '?return_to=%2Flists%2Fbooks'))).toBe(
      'lists',
    );
    expect(
      activeNavForRoute(
        resolveRoute('/reader/item-2', '?return_to=%2Freader%2Fitem-1%3Freturn_to%3D%252Fqueue'),
      ),
    ).toBe('queue');
  });

  it('highlights queue nav for /rank/queue with or without ?want=true and lists nav for ranked lists', () => {
    expect(activeNavForRoute(resolveRoute('/rank/queue', ''))).toBe('queue');
    expect(activeNavForRoute(resolveRoute('/rank/QUEUE', ''))).toBe('queue');
    expect(activeNavForRoute(resolveRoute(`/rank/${WANT_TO_READ_COLLECTION_ID}`, ''))).toBe(
      'queue',
    );
    expect(activeNavForRoute(resolveRoute('/rank/queue', '?want=true&kind=movie'))).toBe('queue');
    expect(activeNavForRoute(resolveRoute('/rank/want:read', ''))).toBe('queue');
    expect(activeNavForRoute(resolveRoute('/rank/WANT:READ', ''))).toBe('queue');
    expect(activeNavForRoute(resolveRoute('/rank/books', '?want=true'))).toBe('queue');
    expect(activeNavForRoute(resolveRoute('/rank/books', ''))).toBe('lists');
  });

  it('memoizes router.route via $derived and updates reactively when pathname/search change', () => {
    const prevPath = router.pathname;
    const prevSearch = router.search;
    try {
      router.pathname = '/lists/books';
      router.search = '?q=design';
      const first = router.route;
      expect(first).toEqual({
        name: 'list_detail',
        slug: 'books',
        query: expect.any(URLSearchParams),
      });
      expect(router.activeNav).toBe('lists');
      expect(router.fullPath).toBe('/lists/books?q=design');

      router.pathname = '/boards/hn-top';
      router.search = '';
      expect(router.route.name).toBe('boards');
      expect(router.activeNav).toBe('boards');
      expect(router.fullPath).toBe('/boards/hn-top');
    } finally {
      router.pathname = prevPath;
      router.search = prevSearch;
    }
  });

  it('formats document.title cleanly with Roche suffix', () => {
    const fakeDoc = { title: '' };
    const prevDoc = globalThis.document;
    Object.defineProperty(globalThis, 'document', {
      value: fakeDoc,
      configurable: true,
      writable: true,
    });
    try {
      router.setTitle('  Review in Nature: o(n) & Vec<T>  ');
      expect(fakeDoc.title).toBe('Review in Nature: o(n) & Vec<T> — Roche');
      router.setTitle('Roche');
      expect(fakeDoc.title).toBe('Roche');
    } finally {
      Object.defineProperty(globalThis, 'document', {
        value: prevDoc,
        configurable: true,
        writable: true,
      });
    }
  });

  it('replaceSearch keeps router.search, route.query, and fullPath synced without bumping navVersion', () => {
    const prevPath = router.pathname;
    const prevSearch = router.search;
    const prevNav = router.navVersion;
    try {
      router.pathname = '/rank/math-papers';
      router.search = '?skip=1';
      const pathRouteBefore = router.pathRoute;
      const params = new URLSearchParams(router.search);
      params.set('covered', 'aaaa1111.bbbb2222');
      params.set('excluded', 'cccc3333');
      router.replaceSearch(params);

      expect(router.navVersion).toBe(prevNav);
      expect(router.pathRoute).toBe(pathRouteBefore);
      expect(router.search).toBe('?skip=1&covered=aaaa1111.bbbb2222&excluded=cccc3333');
      expect(router.fullPath).toBe(
        '/rank/math-papers?skip=1&covered=aaaa1111.bbbb2222&excluded=cccc3333',
      );
      expect(router.route.query.get('covered')).toBe('aaaa1111.bbbb2222');
      expect(router.route.query.get('excluded')).toBe('cccc3333');
    } finally {
      router.pathname = prevPath;
      router.search = prevSearch;
    }
  });
});

describe('restoreScrollPosition', () => {
  function createHarness(initialMaxScroll: number) {
    let maxScroll = initialMaxScroll;
    let nextFrame = 1;
    const frames = new Map<number, () => void>();
    const timers = new Map<number, () => void>();
    let nextTimer = 1;
    let layoutCb: (() => void) | null = null;
    let interruptCb: (() => void) | null = null;
    let layoutDisconnected = false;
    let interruptDisconnected = false;
    const scrollTo = vi.fn<(top: number) => void>();

    const env: ScrollRestoreEnvironment = {
      getMaxScroll: () => maxScroll,
      scrollTo,
      scheduleFrame: (cb) => {
        const id = nextFrame++;
        frames.set(id, cb);
        return id;
      },
      cancelFrame: (id) => {
        frames.delete(id);
      },
      setTimeoutFn: (cb) => {
        const id = nextTimer++;
        timers.set(id, cb);
        return id as unknown as ReturnType<typeof setTimeout>;
      },
      clearTimeoutFn: (id) => {
        timers.delete(id as unknown as number);
      },
      observeLayout: (cb) => {
        layoutCb = cb;
        return () => {
          layoutDisconnected = true;
          layoutCb = null;
        };
      },
      observeUserInterrupt: (cb) => {
        interruptCb = cb;
        return () => {
          interruptDisconnected = true;
          interruptCb = null;
        };
      },
      timeoutMs: 1000,
    };

    return {
      env,
      scrollTo,
      setMaxScroll(next: number) {
        maxScroll = next;
      },
      flushFrames() {
        const entries = [...frames.entries()];
        frames.clear();
        for (const [, cb] of entries) cb();
      },
      triggerLayout() {
        layoutCb?.();
      },
      triggerUserInterrupt() {
        interruptCb?.();
      },
      flushTimers() {
        const entries = [...timers.entries()];
        timers.clear();
        for (const [, cb] of entries) cb();
      },
      isCleanedUp: () => layoutDisconnected && interruptDisconnected && timers.size === 0,
    };
  }

  it('restores immediately on the first frame when page height is already sufficient', () => {
    const h = createHarness(2000);
    restoreScrollPosition(850, h.env);
    h.flushFrames();
    expect(h.scrollTo).toHaveBeenCalledTimes(1);
    expect(h.scrollTo).toHaveBeenCalledWith(850);
  });

  it('waits for lazy/async layout expansion before scrolling and cleans up observers', () => {
    const h = createHarness(100);
    restoreScrollPosition(1200, h.env);

    // First frame while lazy chunk / API fetch is still loading: does not clamp to 100
    h.flushFrames();
    expect(h.scrollTo).not.toHaveBeenCalled();

    // Intermediate layout growth still short of target
    h.setMaxScroll(600);
    h.triggerLayout();
    expect(h.scrollTo).not.toHaveBeenCalled();

    // Full content paints -> restores exact savedY and cleans up
    h.setMaxScroll(1800);
    h.triggerLayout();
    expect(h.scrollTo).toHaveBeenCalledTimes(1);
    expect(h.scrollTo).toHaveBeenCalledWith(1200);
    expect(h.isCleanedUp()).toBe(true);
  });

  it('falls back to clamped best-effort scroll on timeout if returned page is now shorter', () => {
    const h = createHarness(0);
    restoreScrollPosition(1500, h.env);
    h.flushFrames();
    h.setMaxScroll(720);
    h.triggerLayout();
    expect(h.scrollTo).not.toHaveBeenCalled();

    h.flushTimers();
    expect(h.scrollTo).toHaveBeenCalledTimes(1);
    expect(h.scrollTo).toHaveBeenCalledWith(720);
    expect(h.isCleanedUp()).toBe(true);
  });

  it('cancels pending restoration on user interaction or explicit cancel (new navigation)', () => {
    const h1 = createHarness(50);
    restoreScrollPosition(1000, h1.env);
    h1.flushFrames();
    h1.triggerUserInterrupt();
    h1.setMaxScroll(2000);
    h1.triggerLayout();
    h1.flushTimers();
    expect(h1.scrollTo).not.toHaveBeenCalled();
    expect(h1.isCleanedUp()).toBe(true);

    const h2 = createHarness(50);
    const cancel = restoreScrollPosition(1000, h2.env);
    h2.flushFrames();
    cancel();
    h2.setMaxScroll(2000);
    h2.triggerLayout();
    h2.flushTimers();
    expect(h2.scrollTo).not.toHaveBeenCalled();
    expect(h2.isCleanedUp()).toBe(true);
  });

  it('cleans up immediately when observeLayout settles synchronously', () => {
    let maxScroll = 100;
    let layoutDisconnected = false;
    const scrollTo = vi.fn<(top: number) => void>();
    const observeUserInterrupt = vi.fn(() => () => {});
    const setTimeoutFn = vi.fn(() => 1 as unknown as ReturnType<typeof setTimeout>);
    const frames: Array<() => void> = [];

    restoreScrollPosition(900, {
      getMaxScroll: () => maxScroll,
      scrollTo,
      scheduleFrame: (cb) => {
        frames.push(cb);
        return frames.length;
      },
      cancelFrame: () => {},
      setTimeoutFn,
      clearTimeoutFn: () => {},
      observeLayout: (cb) => {
        // Layout grows and settles synchronously during registration
        maxScroll = 1400;
        cb();
        return () => {
          layoutDisconnected = true;
        };
      },
      observeUserInterrupt,
      timeoutMs: 1000,
    });

    for (const cb of frames) cb();

    expect(scrollTo).toHaveBeenCalledTimes(1);
    expect(scrollTo).toHaveBeenCalledWith(900);
    expect(layoutDisconnected).toBe(true);
    expect(observeUserInterrupt).not.toHaveBeenCalled();
    expect(setTimeoutFn).not.toHaveBeenCalled();
  });
});
