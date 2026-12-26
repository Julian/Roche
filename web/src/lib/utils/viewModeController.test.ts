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

  it('emittedQueryParams preserves view, labels, and cols within the same scope and drops them on scope change or list override', () => {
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

    expect(ctrl.emittedQueryParams({ view: 'grid' })).toEqual({
      view: 'grid',
      labels: '0',
      cols: '4',
    });

    expect(ctrl.emittedQueryParams({ view: 'list' })).toEqual({
      view: 'list',
      labels: undefined,
      cols: undefined,
    });

    expect(ctrl.emittedQueryParams({ view: null })).toEqual({
      view: undefined,
      labels: undefined,
      cols: undefined,
    });

    expect(ctrl.emittedQueryParams({ scopeChanged: true })).toEqual({
      view: undefined,
      labels: undefined,
      cols: undefined,
    });

    // Explicit view override still takes effect even when scope changes, without carrying old grid params.
    expect(ctrl.emittedQueryParams({ scopeChanged: true, view: 'grid' })).toEqual({
      view: 'grid',
      labels: undefined,
      cols: undefined,
    });
  });

  it('emittedQueryParams pins default view when a saved override differs from URL mode', () => {
    const ctrl = createScopedViewMode({
      getScopeKey: () => 'diary:default',
      getDefaultConfig: () => ({ mode: 'list', showLabels: true, columns: null }),
    });

    ctrl.saveModeFor('diary:default', { mode: 'list', showLabels: true, columns: null }, 'grid');
    router.search = '?view=list';

    expect(ctrl.mode).toBe('list');
    expect(ctrl.emittedQueryParams()).toEqual({
      view: 'list',
      labels: undefined,
      cols: undefined,
    });
  });

  it('applyQueryParamsFor handles multi-scope serialization, resets, param drops, and strips stale params', () => {
    router.search = '?queue=q1&view=grid&labels=0&cols=5';
    const ctrl = createScopedViewMode();
    const listDefault = { mode: 'list' as const, showLabels: true, columns: null };
    const gridDefault = { mode: 'grid' as const, showLabels: false, columns: null };

    // Preserves grid params when staying in grid mode
    const spKeep = new URLSearchParams({ queue: 'q1' });
    ctrl.applyQueryParamsFor(spKeep, {
      scopeKey: 'queue:q1',
      defaultConfig: listDefault,
      fallbackMode: 'grid',
    });
    expect(spKeep.toString()).toBe('queue=q1&view=grid&labels=0&cols=5');

    // Drops labels/cols selectively when requested (and deletes stale values already on sp)
    const spDropLabels = new URLSearchParams('queue=q1&view=grid&labels=0&cols=5');
    ctrl.applyQueryParamsFor(spDropLabels, {
      scopeKey: 'queue:q1',
      defaultConfig: listDefault,
      fallbackMode: 'grid',
      dropLabelsParam: true,
    });
    expect(spDropLabels.toString()).toBe('queue=q1&view=grid&cols=5');

    const spDropCols = new URLSearchParams('queue=q1&view=grid&labels=0&cols=5');
    ctrl.applyQueryParamsFor(spDropCols, {
      scopeKey: 'queue:q1',
      defaultConfig: listDefault,
      fallbackMode: 'grid',
      dropColsParam: true,
    });
    expect(spDropCols.toString()).toBe('queue=q1&view=grid&labels=0');

    // Drops grid params when switching explicitly to list (deleting stale labels/cols on sp)
    const spList = new URLSearchParams('queue=q1&view=grid&labels=0&cols=5');
    ctrl.applyQueryParamsFor(spList, {
      scopeKey: 'queue:q1',
      defaultConfig: gridDefault,
      explicitView: 'list',
    });
    expect(spList.toString()).toBe('queue=q1&view=list');

    // Deletes stale view/labels/cols when resolved mode matches default with no saved override
    const spDefault = new URLSearchParams('queue=q1&view=grid&labels=0&cols=5');
    ctrl.applyQueryParamsFor(spDefault, {
      scopeKey: 'queue:q1',
      defaultConfig: listDefault,
      explicitView: 'list',
    });
    expect(spDefault.toString()).toBe('queue=q1');

    // Resets to saved/default mode without carrying stale labels/cols
    ctrl.saveModeFor('queue:q2', listDefault, 'grid');
    const spReset = new URLSearchParams('queue=q2&labels=0&cols=5');
    ctrl.applyQueryParamsFor(spReset, {
      scopeKey: 'queue:q2',
      defaultConfig: listDefault,
      reset: true,
    });
    expect(spReset.toString()).toBe('queue=q2&view=grid');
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
