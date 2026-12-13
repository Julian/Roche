import { describe, expect, it, vi } from 'vitest';
import { refresh } from './refresh.svelte';

describe('refresh data invalidation signal', () => {
  it('increments dataRevision and notifies subscribed listeners without double-firing after unsubscribe', () => {
    const startRev = refresh.dataRevision;
    const listenerA = vi.fn();
    const listenerB = vi.fn();

    const unsubA = refresh.onDataInvalidated(listenerA);
    const unsubB = refresh.onDataInvalidated(listenerB);

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 1);
    expect(listenerA).toHaveBeenCalledTimes(1);
    expect(listenerB).toHaveBeenCalledTimes(1);

    unsubA();
    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 2);
    expect(listenerA).toHaveBeenCalledTimes(1);
    expect(listenerB).toHaveBeenCalledTimes(2);

    unsubB();
  });
});
