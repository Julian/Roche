import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { AudioQueuePlacement, AudioQueueResponse, Item } from '../api/types';
import { computeRemainingSeconds } from '../utils/format';
import { toast } from './toast.svelte';

function computeRemainingDuration(list: readonly Item[]): number {
  let remaining = 0;
  for (const item of list) {
    const dur =
      typeof item.duration === 'number' && Number.isFinite(item.duration) && item.duration > 0
        ? Math.round(item.duration)
        : 0;
    remaining += computeRemainingSeconds(dur, item.read_progress, item.is_finished);
  }
  return remaining;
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
  titleHtml = $state<Record<string, string>>({});
  titlePlain = $state<Record<string, string>>({});
  faviconCandidates = $state<Record<string, string[]>>({});
  loading = $state(false);
  loaded = $state(false);
  error = $state<string | null>(null);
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
    this.items = nextItems;
    if (entryId in this.titleHtml) {
      const nextHtml = { ...this.titleHtml };
      delete nextHtml[entryId];
      this.titleHtml = nextHtml;
    }
    if (entryId in this.titlePlain) {
      const nextPlain = { ...this.titlePlain };
      delete nextPlain[entryId];
      this.titlePlain = nextPlain;
    }
    if (entryId in this.faviconCandidates) {
      const nextFav = { ...this.faviconCandidates };
      delete nextFav[entryId];
      this.faviconCandidates = nextFav;
    }
    this.remainingDurationSecs = computeRemainingDuration(nextItems);
  }

  private applyResponse(res: AudioQueueResponse): void {
    this.items = Array.isArray(res.items) ? res.items : [];
    this.titleHtml =
      res.title_html && typeof res.title_html === 'object' ? { ...res.title_html } : {};
    this.titlePlain =
      res.title_plain && typeof res.title_plain === 'object' ? { ...res.title_plain } : {};
    this.faviconCandidates =
      res.favicon_candidates && typeof res.favicon_candidates === 'object'
        ? { ...res.favicon_candidates }
        : {};
    const fallbackRemaining = computeRemainingDuration(this.items);
    this.remainingDurationSecs =
      typeof res.remaining_duration_secs === 'number' &&
      Number.isFinite(res.remaining_duration_secs)
        ? res.remaining_duration_secs
        : fallbackRemaining;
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
        const res = await endpoints.audioQueue.get();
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
      const res = await endpoints.audioQueue.addItem({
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
    const prevTitleHtml = { ...this.titleHtml };
    const prevTitlePlain = { ...this.titlePlain };
    const prevFaviconCandidates = { ...this.faviconCandidates };
    const prevRemaining = this.remainingDurationSecs;
    const prevIdx = prevItems.findIndex((item) => item.id === entryId);

    const myGen = ++this.#mutationGen;
    const nextItems = prevItems.filter((item) => item.id !== entryId);
    this.items = nextItems;
    if (entryId in this.titleHtml) {
      const nextHtml = { ...this.titleHtml };
      delete nextHtml[entryId];
      this.titleHtml = nextHtml;
    }
    if (entryId in this.titlePlain) {
      const nextPlain = { ...this.titlePlain };
      delete nextPlain[entryId];
      this.titlePlain = nextPlain;
    }
    if (entryId in this.faviconCandidates) {
      const nextFav = { ...this.faviconCandidates };
      delete nextFav[entryId];
      this.faviconCandidates = nextFav;
    }
    this.remainingDurationSecs = computeRemainingDuration(nextItems);

    try {
      const res = await endpoints.audioQueue.removeItem(entryId);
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
        this.titleHtml = prevTitleHtml;
        this.titlePlain = prevTitlePlain;
        this.faviconCandidates = prevFaviconCandidates;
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
      const added = await endpoints.audioQueue.addItem({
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
        const reordered = await endpoints.audioQueue.reorder(without);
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

    const myGen = ++this.#mutationGen;
    this.items = nextItems;
    this.remainingDurationSecs = computeRemainingDuration(nextItems);

    try {
      const res = await endpoints.audioQueue.reorder(entryIds);
      if (myGen === this.#mutationGen) {
        this.applyResponse(res);
      }
      return true;
    } catch (err) {
      if (myGen === this.#mutationGen) {
        this.items = prevItems;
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
    const prevTitleHtml = { ...this.titleHtml };
    const prevTitlePlain = { ...this.titlePlain };
    const prevFaviconCandidates = { ...this.faviconCandidates };
    const prevRemaining = this.remainingDurationSecs;
    if (prevItems.length === 0) return true;

    const prevIds = prevItems.map((item) => item.id);
    const myGen = ++this.#mutationGen;
    this.items = [];
    this.titleHtml = {};
    this.titlePlain = {};
    this.faviconCandidates = {};
    this.remainingDurationSecs = 0;

    try {
      const res = await endpoints.audioQueue.clear();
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
        this.titleHtml = prevTitleHtml;
        this.titlePlain = prevTitlePlain;
        this.faviconCandidates = prevFaviconCandidates;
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
          lastRes = await endpoints.audioQueue.addItem({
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
          const reordered = await endpoints.audioQueue.reorder(restoredIds);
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
    this.titleHtml = {};
    this.titlePlain = {};
    this.faviconCandidates = {};
    this.loading = false;
    this.loaded = false;
    this.error = null;
    this.remainingDurationSecs = 0;
  }
}

export const audioQueue = new AudioQueueStore();
