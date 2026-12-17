import { describe, expect, it } from 'vitest';
import { activeNavForRoute, canonicalizePath, matchRoute, router } from './router.svelte';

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

describe('matchRoute & activeNavForRoute', () => {
  it('routes / and /inbox (with query params) to home', () => {
    const home = matchRoute('/', '?feed=abc&status=all');
    expect(home.name).toBe('home');
    expect(home.query.get('feed')).toBe('abc');
    expect(activeNavForRoute(home)).toBe('home');

    const legacy = matchRoute('/inbox/', '?kind=article&q=rust');
    expect(legacy.name).toBe('home');
    expect(legacy.query.get('kind')).toBe('article');
    expect(legacy.query.get('q')).toBe('rust');
    expect(activeNavForRoute(legacy)).toBe('home');
  });

  it('highlights the matching nav section when returning from reader', () => {
    expect(activeNavForRoute(matchRoute('/reader/item-1', ''))).toBe('home');
    expect(activeNavForRoute(matchRoute('/reader/item-1', '?return_to=%2F%3Ffeed%3D123'))).toBe(
      'home',
    );
    expect(activeNavForRoute(matchRoute('/reader/item-1', '?return_to=%2Finbox'))).toBe('home');
    expect(activeNavForRoute(matchRoute('/reader/item-1', '?return_to=%2Fqueue'))).toBe('queue');
    expect(activeNavForRoute(matchRoute('/reader/item-1', '?return_to=%2Fboards%2F1'))).toBe(
      'boards',
    );
    expect(activeNavForRoute(matchRoute('/reader/item-1', '?return_to=%2Flists%2Fstarred'))).toBe(
      'starred',
    );
    expect(activeNavForRoute(matchRoute('/reader/item-1', '?return_to=%2Flists%2Fbooks'))).toBe(
      'lists',
    );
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
      const params = new URLSearchParams(router.search);
      params.set('covered', 'aaaa1111.bbbb2222');
      params.set('excluded', 'cccc3333');
      router.replaceSearch(params);

      expect(router.navVersion).toBe(prevNav);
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
