import { describe, expect, it, vi } from 'vitest';
import { handleListKeyDown } from './listNav';

function makeKeyEvent(
  key: string,
  opts: {
    metaKey?: boolean;
    ctrlKey?: boolean;
    altKey?: boolean;
    editable?: boolean;
    interactive?: boolean;
  } = {},
) {
  const preventDefault = vi.fn();
  const target = {
    closest: (sel: string) => {
      if (opts.editable && sel.includes('input')) return {};
      if (opts.interactive && sel.includes('button')) return {};
      return null;
    },
  } as unknown as EventTarget;
  return {
    key,
    metaKey: Boolean(opts.metaKey),
    ctrlKey: Boolean(opts.ctrlKey),
    altKey: Boolean(opts.altKey),
    target,
    preventDefault,
  };
}

describe('handleListKeyDown', () => {
  it('navigates j/k within bounds, triggers direct item actions, and respects Enter on interactive controls', () => {
    const items = [{ id: 'a' }, { id: 'b' }];
    let selectedIdx = -1;
    const scrollIntoView = vi.fn();
    const onOpen = vi.fn();
    const onDismissOrRestore = vi.fn();
    const onStar = vi.fn();
    const onQueue = vi.fn();
    const onDiscussion = vi.fn(() => true);
    let popoverOpen = true;

    const ctx = () => ({
      items,
      selectedIdx,
      modalOpen: false,
      setSelectedIdx: (idx: number) => {
        selectedIdx = idx;
      },
      scrollIntoView,
      onOpen,
      onDismissOrRestore,
      onStar,
      onQueue,
      onDiscussion,
      onBeforeEscape: () => {
        if (!popoverOpen) return false;
        popoverOpen = false;
        return true;
      },
    });

    // Escape closes local details popover even if focus is inside an input
    const escPopover = makeKeyEvent('Escape', { editable: true });
    expect(handleListKeyDown(escPopover, ctx())).toBe(true);
    expect(escPopover.preventDefault).toHaveBeenCalledTimes(1);

    // Move down twice, clamping at last item
    handleListKeyDown(makeKeyEvent('j'), ctx());
    expect(selectedIdx).toBe(0);
    handleListKeyDown(makeKeyEvent('j'), ctx());
    expect(selectedIdx).toBe(1);
    handleListKeyDown(makeKeyEvent('j'), ctx());
    expect(selectedIdx).toBe(1);

    // Move up to 0
    handleListKeyDown(makeKeyEvent('k'), ctx());
    expect(selectedIdx).toBe(0);
    expect(scrollIntoView).toHaveBeenLastCalledWith(items[0], 0);

    // Enter on interactive button/link does not hijack click
    expect(handleListKeyDown(makeKeyEvent('Enter', { interactive: true }), ctx())).toBe(false);
    expect(onOpen).not.toHaveBeenCalled();

    // o opens selected item
    expect(handleListKeyDown(makeKeyEvent('o'), ctx())).toBe(true);
    expect(onOpen).toHaveBeenCalledWith(items[0]);

    // Direct e / q / s / d actions
    handleListKeyDown(makeKeyEvent('e'), ctx());
    expect(onDismissOrRestore).toHaveBeenCalledWith(items[0]);
    handleListKeyDown(makeKeyEvent('q'), ctx());
    expect(onQueue).toHaveBeenCalledWith(items[0]);
    handleListKeyDown(makeKeyEvent('s'), ctx());
    expect(onStar).toHaveBeenCalledWith(items[0]);
    handleListKeyDown(makeKeyEvent('d'), ctx());
    expect(onDiscussion).toHaveBeenCalledWith(items[0]);

    // Escape clears selection
    expect(handleListKeyDown(makeKeyEvent('Escape'), ctx())).toBe(true);
    expect(selectedIdx).toBe(-1);

    // Ignored when modal is open or focus is in an input
    expect(handleListKeyDown(makeKeyEvent('j'), { ...ctx(), modalOpen: true })).toBe(false);
    expect(handleListKeyDown(makeKeyEvent('j', { editable: true }), ctx())).toBe(false);
    expect(selectedIdx).toBe(-1);
  });
});
