import { api, ApiError } from '../api/client';
import type { AudioQueuePlacement, AudioQueueResponse, Item } from '../api/types';
import { computeRemainingSeconds } from '../utils/format';
import { toast } from './toast.svelte';

function computeDurations(list: readonly Item[]): { total: number; remaining: number } {
  let total = 0;
  let remaining = 0;
  for (const item of list) {
    const dur =
      typeof item.duration === 'number' && Number.isFinite(item.duration) && item.duration > 0
        ? Math.round(item.duration)
        : 0;
    total += dur;
    remaining += computeRemainingSeconds(dur, item.read_progress, item.is_finished);
  }
  return { total, remaining };
}

function addToastMessage(placement: AudioQueuePlacement): string {
  switch (placement) {
    case 'next':
      return 'Playing next';
    case 'top':
      return 'Moved to top of Up Next';
    case 'end':
      return 'Added to Up Next';
  }
}

class AudioQueueStore {
  items = $state<Item[]>([]);
  loading = $state(false);
  loaded = $state(false);
  error = $state<string | null>(null);
  totalDurationSecs = $state(0);
  remainingDurationSecs = $state(0);

  count = $derived(this.items.length);
  queuedIds = $derived(new Set(this.items.map((item) => item.id)));

  #inFlightLoad: Promise<void> | null = null;
  #loadGen = 0;
  #mutationGen = 0;

  has(entryId: string): boolean {
    return this.queuedIds.has(entryId);
  }

  indexOf(entryId: string): number {
    return this.items.findIndex((item) => item.id === entryId);
  }

  nextAfter(activeEntryId?: string | null): Item | null {
    if (this.items.length === 0) return null;
    if (!activeEntryId) return this.items[0] ?? null;
    const idx = this.items.findIndex((item) => item.id === activeEntryId);
    if (idx === -1) return this.items[0] ?? null;
    return this.items[idx + 1] ?? (this.items.length > 1 ? (this.items[0] ?? null) : null);
  }

  pruneLocal(entryId: string): void {
    if (!entryId || !this.has(entryId)) return;
    this.#mutationGen += 1;
    const nextItems = this.items.filter((item) => item.id !== entryId);
    const nextDur = computeDurations(nextItems);
    this.items = nextItems;
    this.totalDurationSecs = nextDur.total;
    this.remainingDurationSecs = nextDur.remaining;
  }

  private applyResponse(res: AudioQueueResponse): void {
    this.items = Array.isArray(res.items) ? res.items : [];
    const fallback = computeDurations(this.items);
    this.totalDurationSecs =
      typeof res.total_duration_secs === 'number' && Number.isFinite(res.total_duration_secs)
        ? res.total_duration_secs
        : fallback.total;
    this.remainingDurationSecs =
      typeof res.remaining_duration_secs === 'number' &&
      Number.isFinite(res.remaining_duration_secs)
        ? res.remaining_duration_secs
        : fallback.remaining;
    this.loaded = true;
    this.error = null;
  }

  async load(force = false): Promise<void> {
    if (this.loaded && !force) return;
    if (this.#inFlightLoad && !force) {
      return this.#inFlightLoad;
    }

    const myLoadGen = ++this.#loadGen;
    const snapMutationGen = this.#mutationGen;
    this.loading = true;
    this.error = null;

    const run = (async () => {
      try {
        const res = await api.get<AudioQueueResponse>('/api/v1/audio-queue');
        if (myLoadGen !== this.#loadGen || snapMutationGen !== this.#mutationGen) {
          return;
        }
        this.applyResponse(res);
      } catch (err) {
        if (myLoadGen !== this.#loadGen || snapMutationGen !== this.#mutationGen) {
          return;
        }
        this.error = err instanceof ApiError ? err.message : 'Unable to load Up Next queue.';
      } finally {
        if (myLoadGen === this.#loadGen) {
          this.loading = false;
          this.#inFlightLoad = null;
        }
      }
    })();

    this.#inFlightLoad = run;
    return run;
  }

  async add(
    entryId: string,
    placement: AudioQueuePlacement = 'end',
    activeEntryId: string | null = null,
    opts?: { silent?: boolean },
  ): Promise<boolean> {
    if (!entryId) return false;
    const myGen = ++this.#mutationGen;
    try {
      const res = await api.post<AudioQueueResponse>('/api/v1/audio-queue/items', {
        entry_id: entryId,
        placement,
        active_entry_id: activeEntryId,
      });
      if (myGen === this.#mutationGen) {
        this.applyResponse(res);
      }
      if (!opts?.silent) {
        toast.show(addToastMessage(placement));
      }
      return true;
    } catch (err) {
      if (myGen !== this.#mutationGen) {
        void this.load(true);
      }
      if (!opts?.silent) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update Up Next.', {
          isError: true,
        });
      }
      return false;
    }
  }

  async remove(entryId: string, opts?: { silent?: boolean }): Promise<boolean> {
    if (!entryId) return false;
    const prevItems = [...this.items];
    const prevTotal = this.totalDurationSecs;
    const prevRemaining = this.remainingDurationSecs;
    const prevIdx = prevItems.findIndex((item) => item.id === entryId);

    const myGen = ++this.#mutationGen;
    const nextItems = prevItems.filter((item) => item.id !== entryId);
    const nextDur = computeDurations(nextItems);
    this.items = nextItems;
    this.totalDurationSecs = nextDur.total;
    this.remainingDurationSecs = nextDur.remaining;

    try {
      const res = await api.delete<AudioQueueResponse>(
        `/api/v1/audio-queue/items/${encodeURIComponent(entryId)}`,
      );
      if (myGen === this.#mutationGen) {
        this.applyResponse(res);
      }
      if (!opts?.silent) {
        toast.show('Removed from Up Next', {
          onUndo: async () => {
            await this.restoreItemAtPosition(entryId, prevIdx);
          },
        });
      }
      return true;
    } catch (err) {
      if (myGen === this.#mutationGen) {
        this.items = prevItems;
        this.totalDurationSecs = prevTotal;
        this.remainingDurationSecs = prevRemaining;
      } else {
        void this.load(true);
      }
      if (!opts?.silent) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to remove from Up Next.', {
          isError: true,
        });
      }
      return false;
    }
  }

  private async restoreItemAtPosition(entryId: string, targetIndex: number): Promise<void> {
    const myGen = ++this.#mutationGen;
    try {
      const placement: AudioQueuePlacement = targetIndex === 0 ? 'top' : 'end';
      const added = await api.post<AudioQueueResponse>('/api/v1/audio-queue/items', {
        entry_id: entryId,
        placement,
        active_entry_id: null,
      });
      if (myGen !== this.#mutationGen) return;
      this.applyResponse(added);

      if (targetIndex > 0 && targetIndex < this.items.length - 1) {
        const without = this.items.map((i) => i.id).filter((id) => id !== entryId);
        const clampedIdx = Math.max(0, Math.min(targetIndex, without.length));
        without.splice(clampedIdx, 0, entryId);
        const reordered = await api.put<AudioQueueResponse>('/api/v1/audio-queue/order', {
          entry_ids: without,
        });
        if (myGen === this.#mutationGen) {
          this.applyResponse(reordered);
        }
      }
    } catch (err) {
      toast.show(
        err instanceof ApiError ? err.message : 'Could not restore episode to Up Next.',
        { isError: true },
      );
      void this.load(true);
    }
  }

  async reorder(entryIds: string[], opts?: { silent?: boolean }): Promise<boolean> {
    const prevItems = [...this.items];
    const prevTotal = this.totalDurationSecs;
    const prevRemaining = this.remainingDurationSecs;

    const byId = new Map(prevItems.map((item) => [item.id, item]));
    const nextItems: Item[] = [];
    const seen = new Set<string>();
    for (const id of entryIds) {
      if (seen.has(id)) continue;
      const item = byId.get(id);
      if (item) {
        seen.add(id);
        nextItems.push(item);
      }
    }
    for (const item of prevItems) {
      if (!seen.has(item.id)) {
        nextItems.push(item);
      }
    }

    const nextDur = computeDurations(nextItems);
    const myGen = ++this.#mutationGen;
    this.items = nextItems;
    this.totalDurationSecs = nextDur.total;
    this.remainingDurationSecs = nextDur.remaining;

    try {
      const res = await api.put<AudioQueueResponse>('/api/v1/audio-queue/order', {
        entry_ids: entryIds,
      });
      if (myGen === this.#mutationGen) {
        this.applyResponse(res);
      }
      return true;
    } catch (err) {
      if (myGen === this.#mutationGen) {
        this.items = prevItems;
        this.totalDurationSecs = prevTotal;
        this.remainingDurationSecs = prevRemaining;
      } else {
        void this.load(true);
      }
      if (!opts?.silent) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to reorder Up Next.', {
          isError: true,
        });
      }
      return false;
    }
  }

  async move(fromIndex: number, toIndex: number): Promise<boolean> {
    if (
      fromIndex < 0 ||
      toIndex < 0 ||
      fromIndex >= this.items.length ||
      toIndex >= this.items.length ||
      fromIndex === toIndex
    ) {
      return false;
    }
    const ids = this.items.map((item) => item.id);
    const [moved] = ids.splice(fromIndex, 1);
    if (!moved) return false;
    ids.splice(toIndex, 0, moved);
    return this.reorder(ids);
  }

  async moveToTop(entryId: string): Promise<boolean> {
    const idx = this.indexOf(entryId);
    if (idx === -1) return false;
    if (idx === 0) return true;
    return this.move(idx, 0);
  }

  async moveToEnd(entryId: string, opts?: { silent?: boolean }): Promise<boolean> {
    const idx = this.indexOf(entryId);
    if (idx === -1) return false;
    if (idx === this.items.length - 1) return true;
    const ids = this.items.map((item) => item.id);
    const [moved] = ids.splice(idx, 1);
    if (!moved) return false;
    ids.push(moved);
    return this.reorder(ids, opts);
  }

  async clear(): Promise<boolean> {
    const prevItems = [...this.items];
    const prevTotal = this.totalDurationSecs;
    const prevRemaining = this.remainingDurationSecs;
    if (prevItems.length === 0) return true;

    const prevIds = prevItems.map((item) => item.id);
    const myGen = ++this.#mutationGen;
    this.items = [];
    this.totalDurationSecs = 0;
    this.remainingDurationSecs = 0;

    try {
      const res = await api.delete<AudioQueueResponse>('/api/v1/audio-queue');
      if (myGen === this.#mutationGen) {
        this.applyResponse(res);
      }
      toast.show('Cleared Up Next', {
        onUndo: async () => {
          await this.restoreClearedSnapshot(prevIds);
        },
      });
      return true;
    } catch (err) {
      if (myGen === this.#mutationGen) {
        this.items = prevItems;
        this.totalDurationSecs = prevTotal;
        this.remainingDurationSecs = prevRemaining;
      } else {
        void this.load(true);
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to clear Up Next.', {
        isError: true,
      });
      return false;
    }
  }

  private async restoreClearedSnapshot(prevIds: string[]): Promise<void> {
    const myGen = ++this.#mutationGen;
    const restoredIds: string[] = [];
    let failedCount = 0;
    let lastRes: AudioQueueResponse | null = null;

    try {
      for (const id of prevIds) {
        try {
          lastRes = await api.post<AudioQueueResponse>('/api/v1/audio-queue/items', {
            entry_id: id,
            placement: 'end',
            active_entry_id: null,
          });
          restoredIds.push(id);
        } catch {
          failedCount += 1;
        }
      }

      if (restoredIds.length > 0) {
        try {
          const reordered = await api.put<AudioQueueResponse>('/api/v1/audio-queue/order', {
            entry_ids: restoredIds,
          });
          if (myGen === this.#mutationGen) {
            this.applyResponse(reordered);
          }
        } catch {
          if (lastRes && myGen === this.#mutationGen) {
            this.applyResponse(lastRes);
          } else {
            await this.load(true);
          }
        }
      } else {
        await this.load(true);
      }

      if (failedCount > 0) {
        if (restoredIds.length > 0) {
          toast.show(
            `Restored ${restoredIds.length} of ${prevIds.length} episodes to Up Next`,
          );
        } else {
          toast.show('Could not restore episodes to Up Next.', { isError: true });
        }
      }
    } catch {
      toast.show('Could not restore Up Next queue.', { isError: true });
      await this.load(true);
    }
  }

  reset(): void {
    this.#loadGen += 1;
    this.#mutationGen += 1;
    this.#inFlightLoad = null;
    this.items = [];
    this.loading = false;
    this.loaded = false;
    this.error = null;
    this.totalDurationSecs = 0;
    this.remainingDurationSecs = 0;
  }
}

export const audioQueue = new AudioQueueStore();
