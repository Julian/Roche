import { describe, expect, it } from 'vitest';
import { refresh } from './refresh.svelte';

describe('refresh data invalidation signal', () => {
  it('increments dataRevision monotonically on each invalidateData call', () => {
    const startRev = refresh.dataRevision;

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 1);

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 2);

    refresh.invalidateData();
    expect(refresh.dataRevision).toBe(startRev + 3);
  });

  it('exposes dataRevision as the single invalidation API without imperative listener hooks', () => {
    expect('onDataInvalidated' in refresh).toBe(false);
  });
});
