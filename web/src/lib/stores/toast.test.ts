import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { toast } from './toast.svelte';

describe('ToastStore', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    toast.clear();
  });

  afterEach(() => {
    toast.clear();
    vi.useRealTimers();
  });

  it('stacks up to 3 active toasts and evicts the oldest on overflow', () => {
    toast.show('First');
    toast.show('Second');
    toast.show('Third');
    expect(toast.items.map((t) => t.message)).toEqual(['First', 'Second', 'Third']);

    toast.show('Fourth');
    expect(toast.items.map((t) => t.message)).toEqual(['Second', 'Third', 'Fourth']);
  });

  it('deduplicates identical non-undo messages while refreshing order', () => {
    toast.show('Copied URL');
    toast.show('Other notice');
    toast.show('Copied URL');
    expect(toast.items.map((t) => t.message)).toEqual(['Other notice', 'Copied URL']);
  });

  it('keeps consecutive undoable toasts stacked even with identical messages', async () => {
    const undoA = vi.fn();
    const undoB = vi.fn();

    const idA = toast.show('Dismissed', { onUndo: undoA });
    const idB = toast.show('Dismissed', { onUndo: undoB });

    expect(toast.items).toHaveLength(2);
    expect(toast.items.map((t) => t.id)).toEqual([idA, idB]);

    await toast.triggerUndo(idA);
    expect(undoA).toHaveBeenCalledTimes(1);
    expect(undoB).not.toHaveBeenCalled();
    expect(toast.items.map((t) => t.id)).toEqual([idB]);

    await toast.triggerUndo(idB);
    expect(undoB).toHaveBeenCalledTimes(1);
    expect(toast.items).toEqual([]);
  });

  it('ignores scheduleDismiss for removed or unknown toast IDs', () => {
    const id = toast.show('Temporary', { durationMs: 5_000 });
    toast.dismiss(id);
    expect(toast.items).toEqual([]);

    const setTimeoutSpy = vi.spyOn(globalThis, 'setTimeout');
    toast.scheduleDismiss(id, 1_000);
    toast.scheduleDismiss(999_999, 1_000);
    expect(setTimeoutSpy).not.toHaveBeenCalled();
  });

  it('auto-dismisses each toast independently after its duration', () => {
    toast.show('Short', { durationMs: 1_000 });
    toast.show('Long', { durationMs: 3_000 });

    vi.advanceTimersByTime(1_000);
    expect(toast.items.map((t) => t.message)).toEqual(['Long']);

    vi.advanceTimersByTime(2_000);
    expect(toast.items).toEqual([]);
  });

  it('preserves custom durationMs when scheduleDismiss is called without an explicit delay', () => {
    const id = toast.show('Dismissed 12 items', {
      durationMs: 15_000,
      onUndo: vi.fn(),
    });
    expect(toast.items[0]?.durationMs).toBe(15_000);

    // Simulates hover/focus pause followed by mouseleave/focusout calling scheduleDismiss(id)
    vi.advanceTimersByTime(5_000);
    toast.pause(id);
    vi.advanceTimersByTime(20_000);
    expect(toast.items.map((t) => t.id)).toEqual([id]);

    toast.scheduleDismiss(id);
    vi.advanceTimersByTime(7_000);
    expect(toast.items.map((t) => t.id)).toEqual([id]);

    vi.advanceTimersByTime(7_999);
    expect(toast.items.map((t) => t.id)).toEqual([id]);

    vi.advanceTimersByTime(1);
    expect(toast.items).toEqual([]);
  });
});
