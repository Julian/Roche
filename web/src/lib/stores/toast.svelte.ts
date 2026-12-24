export interface ToastItem {
  id: number;
  message: string;
  isError: boolean;
  undoLabel: string;
  onUndo?: () => void | Promise<void>;
  durationMs: number;
}

const DEFAULT_DURATION_MS = 7_000;
const MAX_TOASTS = 3;

class ToastStore {
  items = $state<ToastItem[]>([]);
  #nextId = 1;
  #timers = new Map<number, ReturnType<typeof setTimeout>>();

  show(
    message: string,
    opts: {
      isError?: boolean;
      undoLabel?: string;
      onUndo?: () => void | Promise<void>;
      durationMs?: number;
    } = {},
  ): number {
    const id = this.#nextId++;
    const durationMs = opts.durationMs ?? DEFAULT_DURATION_MS;
    const item: ToastItem = {
      id,
      message,
      isError: Boolean(opts.isError),
      undoLabel: opts.undoLabel ?? 'Undo',
      onUndo: opts.onUndo,
      durationMs,
    };

    // Keep a small stack of up to MAX_TOASTS active toasts. Only deduplicate identical
    // non-undo messages so consecutive undoable actions never wipe out a prior Undo button.
    const retained: ToastItem[] = [];
    for (const existing of this.items) {
      if (!existing.onUndo && !item.onUndo && existing.message === item.message) {
        this.pause(existing.id);
      } else {
        retained.push(existing);
      }
    }

    let next = [...retained, item];
    if (next.length > MAX_TOASTS) {
      const evicted = next.slice(0, next.length - MAX_TOASTS);
      for (const old of evicted) {
        this.pause(old.id);
      }
      next = next.slice(-MAX_TOASTS);
    }

    this.items = next;
    this.scheduleDismiss(id, durationMs);
    return id;
  }

  clear(): void {
    for (const existing of this.items) {
      this.pause(existing.id);
    }
    this.items = [];
  }

  scheduleDismiss(id: number, delayMs?: number): void {
    this.pause(id);
    const found = this.items.find((t) => t.id === id);
    if (!found) return;
    const t = setTimeout(() => {
      this.dismiss(id);
    }, delayMs ?? found.durationMs);
    this.#timers.set(id, t);
  }

  pause(id: number): void {
    const existing = this.#timers.get(id);
    if (existing !== undefined) {
      clearTimeout(existing);
      this.#timers.delete(id);
    }
  }

  dismiss(id: number): void {
    this.pause(id);
    this.items = this.items.filter((t) => t.id !== id);
  }

  async triggerUndo(id: number): Promise<void> {
    const found = this.items.find((t) => t.id === id);
    this.dismiss(id);
    if (found?.onUndo) {
      try {
        await found.onUndo();
      } catch (err) {
        const msg = err instanceof Error && err.message ? err.message : 'Unable to undo action.';
        this.show(msg, { isError: true });
      }
    }
  }
}

export const toast = new ToastStore();
