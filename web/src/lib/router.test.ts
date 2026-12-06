import { describe, expect, it } from 'vitest';
import { activeNavForRoute, canonicalizePath, matchRoute } from './router.svelte';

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
});
