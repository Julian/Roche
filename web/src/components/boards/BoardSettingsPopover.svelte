<script lang="ts">
  import { onDestroy, tick, untrack } from 'svelte';
  import { ApiError } from '../../lib/api/client';
  import { endpoints } from '../../lib/api/endpoints';
  import type { Board, BoardOrderMode } from '../../lib/api/types';
  import { confirmDialog } from '../../lib/stores/confirm.svelte';
  import { toast } from '../../lib/stores/toast.svelte';
  import {
    anchorPopoverFallback,
    hasOpenModalDialog,
    hasOpenNativeAutoPopover,
    hidePopoverSafely,
  } from '../../lib/utils/popover';
  import {
    createDiscardGuard,
    isBoardSettingsDraftDirty,
    registerUnsavedSurface,
    shouldIgnoreEscapeKey,
  } from '../../lib/utils/unsavedChanges';

  interface Props {
    board: Board;
    boardTitle: string;
    onBoardUpdated: (updated: Board, opts?: { reload?: boolean }) => void | Promise<void>;
    onBoardDeleted: (deletedId: string) => void | Promise<void>;
  }

  let { board, boardTitle, onBoardUpdated, onBoardDeleted }: Props = $props();

  let popoverEl = $state<HTMLElement | null>(null);
  let triggerEl = $state<HTMLButtonElement | null>(null);
  let open = $state(false);
  let busy = $state(false);

  let editTitle = $state('');
  let editOrderMode = $state<BoardOrderMode>('ranked');
  let editPollInterval = $state<string | number | null>('30');

  let lastFocusedInsideEl: HTMLElement | null = null;
  let pendingRestoreFocus = false;
  let suppressNextOutsideClick = false;
  let suppressTimer: ReturnType<typeof setTimeout> | null = null;

  let dirty = $derived(
    isBoardSettingsDraftDirty(board, {
      title: editTitle,
      orderMode: editOrderMode,
      pollInterval: editPollInterval,
    }),
  );

  function clearSuppressOutsideClick(): void {
    suppressNextOutsideClick = false;
    if (suppressTimer !== null) {
      clearTimeout(suppressTimer);
      suppressTimer = null;
    }
  }

  function syncDraftFromBoard(): void {
    editTitle = board.title;
    editOrderMode = board.order_mode;
    editPollInterval = String(board.poll_interval);
  }

  function openPopover(): void {
    syncDraftFromBoard();
    lastFocusedInsideEl = null;
    clearSuppressOutsideClick();
    open = true;
    if (popoverEl && typeof popoverEl.showPopover === 'function') {
      try {
        if (!popoverEl.matches(':popover-open')) {
          popoverEl.showPopover();
        }
      } catch {
        // Ignore if popover is already open or unsupported
      }
    }
    void tick().then(() => {
      if (open) {
        popoverEl?.focus();
      }
    });
  }

  function closePopover(restoreFocus = false): void {
    hidePopoverSafely(popoverEl);
    open = false;
    lastFocusedInsideEl = null;
    clearSuppressOutsideClick();
    if (restoreFocus) {
      triggerEl?.focus();
    }
  }

  const discardGuard = createDiscardGuard({
    isOpen: () => open,
    isDirty: () => dirty,
    isBusy: () => busy,
    getRestoreFocusEl: () => {
      const activeEl =
        typeof document !== 'undefined' && document.activeElement instanceof HTMLElement
          ? document.activeElement
          : null;
      return activeEl && popoverEl && activeEl !== popoverEl && popoverEl.contains(activeEl)
        ? activeEl
        : lastFocusedInsideEl ?? popoverEl;
    },
    getFallbackFocusEl: () => popoverEl,
    onConfirmDiscard: () => {
      syncDraftFromBoard();
      closePopover(pendingRestoreFocus);
    },
  });

  async function requestClose(restoreFocus: boolean): Promise<void> {
    pendingRestoreFocus = restoreFocus;
    await discardGuard.requestClose();
  }

  function handleTriggerClick(): void {
    if (open) {
      void requestClose(true);
    } else {
      openPopover();
    }
  }

  function handleFocusIn(e: FocusEvent): void {
    if (
      e.target instanceof HTMLElement &&
      popoverEl &&
      e.target !== popoverEl &&
      popoverEl.contains(e.target)
    ) {
      lastFocusedInsideEl = e.target;
    }
  }

  let lastSyncedBoardId: string | null = null;
  $effect(() => {
    const id = board.id;
    if (id === lastSyncedBoardId) return;
    lastSyncedBoardId = id;
    untrack(() => {
      closePopover(false);
      syncDraftFromBoard();
    });
  });

  $effect(() => {
    if (!open || !dirty) return;
    return registerUnsavedSurface(
      () => open && dirty,
      () => {
        syncDraftFromBoard();
        closePopover(false);
      },
    );
  });

  $effect(() => {
    if (!open || typeof window === 'undefined') return;

    const isInsideOwnControls = (target: EventTarget | null): boolean => {
      if (!(target instanceof Node)) return false;
      return Boolean(popoverEl?.contains(target) || triggerEl?.contains(target));
    };

    const isInsideAuxiliaryOverlay = (target: EventTarget | null): boolean => {
      if (!(target instanceof Element)) return false;
      try {
        return Boolean(
          target.closest('#roche-toast-region') ||
            target.closest('[popover="auto"]:popover-open') ||
            target.closest('dialog:modal'),
        );
      } catch {
        return Boolean(target.closest('#roche-toast-region'));
      }
    };

    const onKeyDown = (e: KeyboardEvent) => {
      if (shouldIgnoreEscapeKey(e)) return;
      if (confirmDialog.open || hasOpenModalDialog() || hasOpenNativeAutoPopover()) return;
      e.preventDefault();
      e.stopPropagation();
      void requestClose(true);
    };

    const onPointerDown = (e: PointerEvent) => {
      if (e.button !== 0) return;
      if (confirmDialog.open || hasOpenModalDialog()) return;
      if (isInsideOwnControls(e.target) || isInsideAuxiliaryOverlay(e.target)) {
        clearSuppressOutsideClick();
        return;
      }
      if (!dirty) {
        closePopover(false);
        return;
      }
      e.preventDefault();
      e.stopPropagation();
      suppressNextOutsideClick = true;
      if (suppressTimer !== null) clearTimeout(suppressTimer);
      suppressTimer = setTimeout(() => {
        suppressNextOutsideClick = false;
        suppressTimer = null;
      }, 250);
      void requestClose(false);
    };

    const onPointerCancel = () => {
      clearSuppressOutsideClick();
    };

    const onClick = (e: MouseEvent) => {
      if (!suppressNextOutsideClick) return;
      clearSuppressOutsideClick();
      if (isInsideOwnControls(e.target) || isInsideAuxiliaryOverlay(e.target)) return;
      e.preventDefault();
      e.stopPropagation();
    };

    window.addEventListener('keydown', onKeyDown, false);
    window.addEventListener('pointerdown', onPointerDown, true);
    window.addEventListener('pointercancel', onPointerCancel, true);
    window.addEventListener('click', onClick, true);
    return () => {
      clearSuppressOutsideClick();
      window.removeEventListener('keydown', onKeyDown, false);
      window.removeEventListener('pointerdown', onPointerDown, true);
      window.removeEventListener('pointercancel', onPointerCancel, true);
      window.removeEventListener('click', onClick, true);
    };
  });

  onDestroy(() => {
    clearSuppressOutsideClick();
    hidePopoverSafely(popoverEl);
  });

  async function handleSaveSettings(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (busy) return;
    busy = true;
    try {
      const poll = Number.parseInt(String(editPollInterval ?? ''), 10);
      const updated = await endpoints.boards.update(board.id, {
        title: editTitle.trim() || undefined,
        order_mode: editOrderMode,
        poll_interval: Number.isFinite(poll) ? Math.max(5, Math.min(10080, poll)) : undefined,
      });
      closePopover(true);
      toast.show('Updated board settings');
      await onBoardUpdated(updated, { reload: true });
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update board.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }

  async function handleTogglePause(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      const updated = board.is_active
        ? await endpoints.boards.archive(board.id)
        : await endpoints.boards.unarchive(board.id);
      if (!dirty) {
        closePopover(true);
      }
      await onBoardUpdated(updated);
      toast.show(updated.is_active ? `Resumed '${boardTitle}'` : `Paused '${boardTitle}'`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update board.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }

  async function handleDeleteBoard(): Promise<void> {
    if (busy) return;
    const targetBoardId = board.id;
    const confirmed = await confirmDialog.ask({
      title: 'Delete Board',
      message: `Delete board '${boardTitle}'?`,
      confirmLabel: 'Delete Board',
      destructive: true,
      fallbackFocusEl: triggerEl,
    });
    if (!confirmed || busy || board.id !== targetBoardId) return;
    busy = true;
    try {
      const id = board.id;
      await endpoints.boards.delete(id);
      closePopover(false);
      toast.show(`Deleted '${boardTitle}'`);
      await onBoardDeleted(id);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to delete board.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }
</script>

<div class="board-settings-details">
  <button
    bind:this={triggerEl}
    type="button"
    class="btn btn-small btn-ghost board-settings-trigger"
    class:is-open={open}
    aria-expanded={open}
    aria-controls="roche-board-settings-popover"
    onclick={handleTriggerClick}
  >
    Settings
  </button>
  <section
    bind:this={popoverEl}
    id="roche-board-settings-popover"
    popover="manual"
    data-popover-interactive="true"
    class="board-settings-panel"
    tabindex="-1"
    aria-label="Board settings"
    use:anchorPopoverFallback={{ trigger: triggerEl, open, gap: 6, margin: 12, align: 'right' }}
    onfocusin={handleFocusIn}
  >
    <form class="rail-form" onsubmit={handleSaveSettings}>
      <div class="field">
        <label for="board-edit-title">Title</label>
        <input id="board-edit-title" type="text" required bind:value={editTitle} />
      </div>
      <div class="field">
        <label for="board-edit-order">Order</label>
        <select id="board-edit-order" bind:value={editOrderMode}>
          <option value="ranked">Ranked</option>
          <option value="chronological">Chronological</option>
        </select>
      </div>
      <div class="field">
        <label for="board-edit-poll">Poll Interval (min)</label>
        <input
          id="board-edit-poll"
          type="number"
          min="5"
          max="10080"
          bind:value={editPollInterval}
        />
      </div>
      <div class="flex-row">
        <button type="submit" class="btn btn-small btn-primary" disabled={busy}>
          Save
        </button>
        <button
          type="button"
          class="btn btn-small btn-ghost"
          disabled={busy}
          onclick={() => void handleTogglePause()}
        >
          {board.is_active ? 'Pause' : 'Resume'}
        </button>
        <button
          type="button"
          class="btn btn-small btn-ghost btn-danger-quiet"
          disabled={busy}
          onclick={() => void handleDeleteBoard()}
        >
          Delete
        </button>
      </div>
    </form>
  </section>
</div>

<style>
  .board-settings-details {
    position: relative;
  }

  .board-settings-trigger {
    anchor-name: --board-settings-trigger;
    transition: none;
  }

  .btn-ghost.board-settings-trigger.is-open,
  .btn-ghost.board-settings-trigger.is-open:hover,
  .btn-ghost.board-settings-trigger.is-open:focus-visible {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

  .board-settings-panel {
    position: fixed;
    inset: 5.5rem var(--page-gutter) auto auto;
    margin: 0;
    width: min(19rem, calc(100vw - 1.5rem));
    max-height: min(70dvh, calc(100dvh - 3rem));
    overflow-y: auto;
    color: var(--ink);
    background: var(--paper-deep);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    padding: 0.85rem 0.95rem;
    box-shadow: 0 12px 32px var(--shadow-art);
  }

  @supports (anchor-name: --board-settings-trigger) and (top: anchor(bottom)) {
    .board-settings-panel {
      position-anchor: --board-settings-trigger;
      inset: auto;
      top: calc(anchor(bottom) + 0.35rem);
      right: anchor(right);
      position-try-fallbacks: flip-inline, flip-block;
    }
  }

  .board-settings-panel:focus {
    outline: none;
  }

  .board-settings-panel:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  @media (max-width: 880px) {
    .board-settings-details {
      position: static;
    }
    .board-settings-panel {
      left: 0.75rem;
      right: 0.75rem;
      width: auto;
      max-width: none;
      position-try-fallbacks: flip-block;
    }
  }
</style>
