import { describe, expect, it, vi } from 'vitest';
import { pageSearch, registerGlobalSearch, registerPageSearch } from './pageSearch.svelte';

function makeMockInput(connected = true): {
  el: HTMLInputElement;
  focus: ReturnType<typeof vi.fn>;
  select: ReturnType<typeof vi.fn>;
  setConnected: (val: boolean) => void;
} {
  let isConnected = connected;
  const focus = vi.fn();
  const select = vi.fn();
  const el = {
    focus,
    select,
    get isConnected() {
      return isConnected;
    },
  } as unknown as HTMLInputElement;
  return {
    el,
    focus,
    select,
    setConnected: (val: boolean) => {
      isConnected = val;
    },
  };
}

describe('pageSearch store and registration actions', () => {
  it('registers page search inputs LIFO across route transitions and falls back to global search', () => {
    const globalInput = makeMockInput();
    const pageA = makeMockInput();
    const pageB = makeMockInput();

    const globalAction = registerGlobalSearch(globalInput.el);
    expect(pageSearch.hasActivePageSearch).toBe(false);
    expect(pageSearch.focusSearch()).toBe(true);
    expect(globalInput.focus).toHaveBeenCalledTimes(1);
    expect(globalInput.select).toHaveBeenCalledTimes(1);

    const actionA = registerPageSearch(pageA.el);
    expect(pageSearch.hasActivePageSearch).toBe(true);
    expect(pageSearch.activePageSearchEl).toBe(pageA.el);

    // Route B mounts before Route A destroys
    const actionB = registerPageSearch(pageB.el);
    expect(pageSearch.activePageSearchEl).toBe(pageB.el);
    expect(pageSearch.focusSearch()).toBe(true);
    expect(pageB.focus).toHaveBeenCalledTimes(1);
    expect(pageA.focus).not.toHaveBeenCalled();

    // Route A destroys — Route B stays active
    actionA?.destroy?.();
    expect(pageSearch.hasActivePageSearch).toBe(true);
    expect(pageSearch.activePageSearchEl).toBe(pageB.el);

    // Disconnected page input skips cleanly to fallback
    pageB.setConnected(false);
    expect(pageSearch.focusSearch()).toBe(true);
    expect(globalInput.focus).toHaveBeenCalledTimes(2);

    actionB?.destroy?.();
    expect(pageSearch.hasActivePageSearch).toBe(false);
    expect(pageSearch.activePageSearchEl).toBeNull();

    globalAction?.destroy?.();
    expect(pageSearch.focusSearch()).toBe(false);
  });
});
