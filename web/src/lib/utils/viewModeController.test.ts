import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { router } from '../router.svelte';
import { createScopedViewMode } from './viewModeController.svelte';

describe('ScopedViewModeController query serialization', () => {
  beforeEach(() => {
    router.pathname = '/';
    router.search = '';
  });

  afterEach(() => {
    router.pathname = '/';
    router.search = '';
    vi.restoreAllMocks();
  });

  it('emittedQueryParams preserves view, labels, and cols within the same scope and drops them on scope change', () => {
    router.search = '?view=grid&labels=0&cols=4';
    const ctrl = createScopedViewMode({
      getScopeKey: () => 'inbox:all',
      getDefaultConfig: () => ({ mode: 'list', showLabels: true, columns: null }),
    });

    expect(ctrl.emittedQueryParams()).toEqual({
      view: 'grid',
      labels: '0',
      cols: '4',
    });

    expect(ctrl.emittedQueryParams({ scopeChanged: false })).toEqual({
      view: 'grid',
      labels: '0',
      cols: '4',
    });

    expect(ctrl.emittedQueryParams({ scopeChanged: true })).toEqual({
      view: undefined,
      labels: undefined,
      cols: undefined,
    });
  });

  it('emittedQueryParams pins default view when a saved override differs from URL mode', () => {
    const ctrl = createScopedViewMode({
      getScopeKey: () => 'diary:default',
      getDefaultConfig: () => ({ mode: 'list', showLabels: true, columns: null }),
    });

    ctrl.setMode('grid');
    router.search = '?view=list';

    expect(ctrl.mode).toBe('list');
    expect(ctrl.emittedQueryParams()).toEqual({
      view: 'list',
      labels: undefined,
      cols: undefined,
    });
  });

  it('setMode, setShowLabels, and setColumns clean up legacy and stale URL params', () => {
    router.pathname = '/queue';
    router.search = '?kind=book&view=gallery&labels=0&cols=5';

    const ctrl = createScopedViewMode({
      getScopeKey: () => 'queue:kind:book',
      getDefaultConfig: () => ({ mode: 'list', showLabels: true, columns: null }),
    });

    expect(ctrl.mode).toBe('grid');
    expect(ctrl.showLabels).toBe(false);

    // Toggling labels ON strips ?labels= and normalizes legacy ?view=gallery -> ?view=grid
    ctrl.setShowLabels(true);
    expect(router.search).toBe('?kind=book&view=grid&cols=5');

    // Setting columns strips ?cols= while preserving unrelated params
    ctrl.setColumns(4);
    expect(router.search).toBe('?kind=book&view=grid');

    // Returning to default list clears ?view= cleanly
    ctrl.setMode('list');
    expect(router.search).toBe('?kind=book');
  });

  it('preserveViewParam keeps non-layout ?view= params intact while stripping grid params only when present', () => {
    router.pathname = '/boards/hn';
    router.search = '?view=dismissed&labels=0&cols=3';

    const ctrl = createScopedViewMode({
      getScopeKey: () => 'boards:hn',
      getDefaultConfig: () => ({ mode: 'list', showLabels: true, columns: null }),
      preserveViewParam: (sp) => sp.get('view') === 'dismissed',
    });

    const replaceSpy = vi.spyOn(router, 'replaceSearch');

    // Switching to grid leaves ?view=dismissed untouched without calling replaceSearch
    ctrl.setMode('grid');
    expect(router.search).toBe('?view=dismissed&labels=0&cols=3');
    expect(replaceSpy).not.toHaveBeenCalled();

    // Switching back to list strips labels & cols while preserving ?view=dismissed
    ctrl.setMode('list');
    expect(replaceSpy).toHaveBeenCalledTimes(1);
    expect(router.search).toBe('?view=dismissed');

    // Switching to list again when no labels/cols exist avoids a no-op replaceSearch call
    replaceSpy.mockClear();
    ctrl.setMode('list');
    expect(replaceSpy).not.toHaveBeenCalled();
    expect(router.search).toBe('?view=dismissed');

    // Without ?view=dismissed, setMode updates ?view= normally
    router.search = '';
    ctrl.setMode('grid');
    expect(router.search).toBe('?view=grid');
    ctrl.setMode('list');
    expect(router.search).toBe('');
  });
});
