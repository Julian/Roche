import { onDestroy } from 'svelte';
import { endpoints } from '../api/endpoints';
import type { ItemDetail } from '../api/types';
import { confirmDialog } from '../stores/confirm.svelte';
import { toast } from '../stores/toast.svelte';

export const UNDO_FINISHED_DIALOG = {
  title: 'Undo Finished',
  message: 'Undo Finished and remove this item from your Diary?',
  confirmLabel: 'Undo Finished',
  destructive: true,
} as const;

export const AUTO_FINISH_UNDO_ERROR = 'Could not undo Finished — please try again.';

export interface TriggerAutoFinishOptions {
  /** Guard evaluated before triggering; returns `false` if already finished/dismissed/busy/destroyed. */
  canTrigger: () => boolean;
  /** Whether the auto-finished item originated from a Want/Queue list (for full-fetch requeue). */
  fromQueue?: boolean;
  /**
   * Performs the finish mutation (sync or async) and returns the entry ID needed for `unfinish`.
   * `isCurrent()` returns `false` once invalidated by reload/navigation/destroy/staleness; async
   * implementations should check `isCurrent()` before mutating local state.
   * Returning `null` aborts toast creation without suppressing future auto-finish attempts.
   */
  commitFinish: (isCurrent: () => boolean) => string | null | Promise<string | null>;
  /** Whether clicking Undo on the toast should pass `requeue: true` to `endpoints.items.unfinish`. */
  requeueOnUndo: boolean;
  /** Checked before/after async work to drop stale commits or stale Undo callbacks. */
  isStale?: () => boolean;
  /** Checked before/after async work and before surfacing errors (defaults to `false`). */
  isDestroyed?: () => boolean;
  /** Optional async barrier awaited right before `endpoints.items.unfinish` during Undo. */
  onBeforeUndo?: () => void | Promise<void>;
  /** Called after `endpoints.items.unfinish` succeeds and the attempt is still current. */
  onUndoApplied: (updated: ItemDetail, entryId: string) => void;
}

function isPromiseLike<T>(value: T | PromiseLike<T>): value is PromiseLike<T> {
  return (
    value !== null &&
    (typeof value === 'object' || typeof value === 'function') &&
    'then' in value &&
    typeof value.then === 'function'
  );
}

/**
 * Shared state machine for reader scroll/dwell auto-finish and "Undo Finished" suppression
 * across `ReaderController` and `BoardReaderPage`.
 */
export class ReaderAutoFinishController {
  #suppressed = false;
  #triggered = false;
  #triggeredFromQueue = false;
  #toastId: number | null = null;
  #epoch = 0;

  get suppressed(): boolean {
    return this.#suppressed;
  }

  get triggered(): boolean {
    return this.#triggered;
  }

  get triggeredFromQueue(): boolean {
    return this.#triggeredFromQueue;
  }

  dismissToast = (): void => {
    if (this.#toastId !== null) {
      toast.dismiss(this.#toastId);
      this.#toastId = null;
    }
  };

  /** Clears auto-finish suppression and per-load state when navigating to a new item/story. */
  resetForNavigation(): void {
    this.#suppressed = false;
    this.resetForReload();
  }

  /** Resets per-load trigger state and invalidates pending callbacks while preserving suppression. */
  resetForReload(): void {
    this.#epoch += 1;
    this.#triggered = false;
    this.#triggeredFromQueue = false;
    this.dismissToast();
  }

  /**
   * Records an explicit user action returning the item to an unfinished/new state,
   * suppressing subsequent auto-finishes until navigation or `allowAutoFinish()`.
   */
  markExplicitlyUnfinished(): void {
    this.#epoch += 1;
    this.#triggered = false;
    this.#triggeredFromQueue = false;
    this.#suppressed = true;
    this.dismissToast();
  }

  /** Clears trigger/toast state after a manual finish or dismiss action. */
  clearTriggered(): void {
    this.#epoch += 1;
    this.#triggered = false;
    this.#triggeredFromQueue = false;
    this.dismissToast();
  }

  /** Re-enables auto-finish (e.g. after full-article fetch produces a scrollable article). */
  allowAutoFinish(): void {
    this.#suppressed = false;
  }

  /** Invalidates pending auto-finish/undo callbacks and dismisses any active toast on unmount. */
  destroy(): void {
    this.#epoch += 1;
    this.dismissToast();
  }

  /** Prompts the shared "Undo Finished" confirmation dialog. */
  confirmUndoFinished(): Promise<boolean> {
    return confirmDialog.ask(UNDO_FINISHED_DIALOG);
  }

  /**
   * Triggers auto-finish if eligible, commits via `opts.commitFinish(isCurrent)`, and shows the
   * standard "Marked finished" toast with Undo wired to `endpoints.items.unfinish`.
   * Runs synchronously when `commitFinish` returns a non-Promise value.
   */
  trigger(opts: TriggerAutoFinishOptions): void | Promise<void> {
    if (this.#triggered || this.#suppressed || !opts.canTrigger()) {
      return;
    }
    this.#triggered = true;
    this.#triggeredFromQueue = Boolean(opts.fromQueue);
    const snapEpoch = this.#epoch;

    const isCurrent = (): boolean =>
      this.#epoch === snapEpoch && !opts.isStale?.() && !opts.isDestroyed?.();

    const resetTriggerIfCurrent = (): void => {
      if (this.#epoch === snapEpoch) {
        this.#triggered = false;
        this.#triggeredFromQueue = false;
      }
    };

    const finalize = (entryId: string | null): void => {
      if (!isCurrent()) {
        return;
      }
      if (!entryId) {
        resetTriggerIfCurrent();
        return;
      }
      this.dismissToast();
      const toastId = toast.show('Marked finished', {
        onUndo: async () => {
          if (this.#toastId === toastId) {
            this.#toastId = null;
          }
          if (!isCurrent()) {
            return;
          }
          try {
            const beforeUndo = opts.onBeforeUndo?.();
            if (isPromiseLike(beforeUndo)) {
              await beforeUndo;
              if (!isCurrent()) {
                return;
              }
            }
            const updated = await endpoints.items.unfinish(entryId, {
              requeue: opts.requeueOnUndo,
            });
            if (!isCurrent()) {
              return;
            }
            this.#triggered = false;
            this.#triggeredFromQueue = false;
            this.#suppressed = true;
            opts.onUndoApplied(updated, entryId);
            toast.show('Marked unfinished');
          } catch {
            if (isCurrent()) {
              toast.show(AUTO_FINISH_UNDO_ERROR, { isError: true });
            }
          }
        },
      });
      this.#toastId = toastId;
    };

    try {
      const outcome = opts.commitFinish(isCurrent);
      if (isPromiseLike(outcome)) {
        return Promise.resolve(outcome).then(finalize, resetTriggerIfCurrent);
      }
      finalize(outcome);
    } catch {
      resetTriggerIfCurrent();
    }
  }
}

/**
 * Creates a component-scoped `ReaderAutoFinishController` that dismisses active toasts
 * and invalidates pending undo callbacks on unmount.
 */
export function createReaderAutoFinish(): ReaderAutoFinishController {
  const controller = new ReaderAutoFinishController();
  onDestroy(() => controller.destroy());
  return controller;
}
