import { tick } from 'svelte';
import { apiErrorMessage } from '../api/client';
import { endpoints } from '../api/endpoints';
import { audioQueue } from '../stores/audioQueue.svelte';
import { confirmDialog } from '../stores/confirm.svelte';
import { player } from '../stores/player.svelte';
import { refresh } from '../stores/refresh.svelte';
import { toast } from '../stores/toast.svelte';
import {
  BATCH_DISMISS_UNDO_DURATION_MS,
  buildBatchDismissCommitPayload,
  buildBatchDismissConfirmOptions,
  buildBatchDismissPreviewPayload,
  formatBatchDismissedToast,
  formatBatchRestoredToast,
  formatEmptyBatchDismissToast,
  type BatchDismissScope,
} from './batchDismiss';
import { isAbortError } from './routeFetch.svelte';

export interface HomeBatchDismissHost {
  getFilterKey: () => string;
  isDestroyed: () => boolean;
  getFallbackFocusEl: () => HTMLElement | null;
  reloadAfterMutation: () => Promise<void>;
  /** Injectable async settle hook for unit tests; defaults to Svelte `tick()`. */
  afterUpdate?: () => Promise<void>;
}

/**
 * Svelte 5 rune controller for the Inbox safe reversible batch-dismiss flow:
 * dry-run preview -> destructive confirmation -> pinned-ID commit -> cross-route Undo -> focus restoration.
 */
export class HomeBatchDismissController {
  requestBusy = $state(false);
  undoInFlight = $state(0);
  busy = $derived(this.requestBusy || this.undoInFlight > 0);

  readonly #host: HomeBatchDismissHost;
  #inFlight = false;
  #previewController: AbortController | null = null;

  constructor(host: HomeBatchDismissHost) {
    this.#host = host;
  }

  abortPreview(): void {
    if (this.#previewController) {
      this.#previewController.abort();
      this.#previewController = null;
    }
  }

  async #restoreFocus(overflowTriggerEl: HTMLElement | null): Promise<void> {
    await (this.#host.afterUpdate ?? tick)();
    if (typeof document === 'undefined' || this.#host.isDestroyed()) return;
    if (document.activeElement !== document.body) return;
    if (
      overflowTriggerEl &&
      overflowTriggerEl.isConnected &&
      !('disabled' in overflowTriggerEl && (overflowTriggerEl as HTMLButtonElement).disabled)
    ) {
      overflowTriggerEl.focus();
      return;
    }
    const fallbackEl = this.#host.getFallbackFocusEl();
    if (fallbackEl?.isConnected) {
      fallbackEl.focus();
    }
  }

  async run(scope: BatchDismissScope, overflowTriggerEl: HTMLElement | null): Promise<void> {
    if (this.#inFlight || this.undoInFlight > 0) return;
    const filterKeyAtStart = this.#host.getFilterKey();
    const previewController = new AbortController();
    this.#inFlight = true;
    this.requestBusy = true;
    this.#previewController = previewController;
    let shouldRestoreFocus = false;

    try {
      const preview = await endpoints.items.dismissBatch(
        buildBatchDismissPreviewPayload(scope),
        previewController.signal,
      );
      if (this.#previewController === previewController) {
        this.#previewController = null;
      }
      this.requestBusy = false;
      if (this.#host.isDestroyed() || this.#host.getFilterKey() !== filterKeyAtStart) return;

      if (preview.archived_count === 0 || preview.archived_ids.length === 0) {
        toast.show(formatEmptyBatchDismissToast(scope, preview));
        shouldRestoreFocus = true;
        return;
      }

      const confirmOpts = buildBatchDismissConfirmOptions(scope, preview);
      const confirmed = await confirmDialog.ask({
        ...confirmOpts,
        triggerEl: overflowTriggerEl,
        fallbackFocusEl: this.#host.getFallbackFocusEl(),
      });
      if (
        !confirmed ||
        this.#host.isDestroyed() ||
        this.#host.getFilterKey() !== filterKeyAtStart
      ) {
        return;
      }

      this.requestBusy = true;
      const res = await endpoints.items.dismissBatch(
        buildBatchDismissCommitPayload(scope, preview.archived_ids),
      );

      const archivedIds = res.archived_ids;
      let shouldRefreshAudioQueue = false;
      if (archivedIds.length > 0) {
        player.stopIfMatches(archivedIds);
        const hadQueuedItems = audioQueue.loaded && audioQueue.items.length > 0;
        let prunedAnyQueued = false;
        for (const id of archivedIds) {
          if (audioQueue.has(id)) {
            audioQueue.pruneLocal(id);
            prunedAnyQueued = true;
          }
        }
        shouldRefreshAudioQueue = prunedAnyQueued || hadQueuedItems;
        if (shouldRefreshAudioQueue) {
          void audioQueue.load(true);
        }
      }

      if (this.#host.isDestroyed()) {
        void refresh.syncUnread();
        refresh.invalidateData();
      } else {
        await this.#host.reloadAfterMutation();
        shouldRestoreFocus = true;
      }

      if (res.archived_count === 0) {
        if (!this.#host.isDestroyed()) {
          toast.show(formatEmptyBatchDismissToast(scope, res));
        }
        return;
      }

      const remainingCount = preview.remaining_count;
      toast.show(formatBatchDismissedToast(res.archived_count, remainingCount), {
        durationMs: BATCH_DISMISS_UNDO_DURATION_MS,
        onUndo:
          archivedIds.length > 0
            ? async () => {
                const mountedAtStart = !this.#host.isDestroyed();
                if (mountedAtStart) {
                  this.undoInFlight += 1;
                }
                try {
                  const restored = await endpoints.items.restoreBatch({
                    item_ids: archivedIds,
                  });
                  if (shouldRefreshAudioQueue || audioQueue.loaded) {
                    void audioQueue.load(true);
                  }
                  if (!this.#host.isDestroyed()) {
                    await this.#host.reloadAfterMutation();
                  } else {
                    void refresh.syncUnread();
                    refresh.invalidateData();
                  }
                  toast.show(formatBatchRestoredToast(restored.restored_count));
                } finally {
                  if (mountedAtStart) {
                    this.undoInFlight = Math.max(0, this.undoInFlight - 1);
                  }
                }
              }
            : undefined,
      });
    } catch (err) {
      if (isAbortError(err)) return;
      if (!this.#host.isDestroyed()) {
        toast.show(apiErrorMessage(err, 'Unable to dismiss items.'), {
          isError: true,
        });
        if (this.#host.getFilterKey() === filterKeyAtStart) {
          shouldRestoreFocus = true;
        }
      }
    } finally {
      if (this.#previewController === previewController) {
        this.#previewController = null;
      }
      this.requestBusy = false;
      this.#inFlight = false;
      if (
        shouldRestoreFocus &&
        !this.#host.isDestroyed() &&
        this.#host.getFilterKey() === filterKeyAtStart
      ) {
        void this.#restoreFocus(overflowTriggerEl);
      }
    }
  }
}
