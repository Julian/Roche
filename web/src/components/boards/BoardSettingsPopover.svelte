<script lang="ts">
  import { Popover } from 'bits-ui';
  import { untrack } from 'svelte';
  import { apiErrorMessage } from '../../lib/api/client';
  import { endpoints } from '../../lib/api/endpoints';
  import type { Board, BoardOrderMode } from '../../lib/api/types';
  import { confirmDialog } from '../../lib/stores/confirm.svelte';
  import { toast } from '../../lib/stores/toast.svelte';
  import { hasOpenModalDialog } from '../../lib/utils/popover';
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
  let triggerEl = $state<HTMLElement | null>(null);
  let open = $state(false);
  let busy = $state(false);

  let editTitle = $state('');
  let editOrderMode = $state<BoardOrderMode>('ranked');
  let editPollInterval = $state<string | number | null>('30');

  let lastFocusedInsideEl: HTMLElement | null = null;
  let pendingRestoreFocus = false;

  let dirty = $derived(
    isBoardSettingsDraftDirty(board, {
      title: editTitle,
      orderMode: editOrderMode,
      pollInterval: editPollInterval,
    }),
  );

  function syncDraftFromBoard(): void {
    editTitle = board.title;
    editOrderMode = board.order_mode;
    editPollInterval = String(board.poll_interval);
  }

  function closePopover(restoreFocus = false): void {
    pendingRestoreFocus = restoreFocus;
    open = false;
    lastFocusedInsideEl = null;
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

  function handleOpenChange(next: boolean): void {
    if (next) {
      syncDraftFromBoard();
      lastFocusedInsideEl = null;
      open = true;
    } else if (dirty || busy) {
      void requestClose(true);
    } else {
      closePopover(false);
    }
  }

  function hasOpenNativeAutoPopover(): boolean {
    if (typeof document === 'undefined') return false;
    try {
      return document.querySelector('[popover="auto"]:popover-open') !== null;
    } catch {
      return false;
    }
  }

  function isOwnOrAuxiliaryTarget(target: EventTarget | null): boolean {
    if (target instanceof Node && (popoverEl?.contains(target) || triggerEl?.contains(target))) {
      return true;
    }
    if (!(target instanceof Element)) return false;
    try {
      return Boolean(
        target.closest('#roche-toast-region') ||
          target.closest('dialog') ||
          target.closest('[popover="auto"]:popover-open'),
      );
    } catch {
      return Boolean(target.closest('#roche-toast-region') || target.closest('dialog'));
    }
  }

  function handleEscapeKeydown(e: KeyboardEvent): void {
    if (
      shouldIgnoreEscapeKey(e) ||
      confirmDialog.open ||
      hasOpenModalDialog() ||
      hasOpenNativeAutoPopover()
    ) {
      e.preventDefault();
      return;
    }
    e.preventDefault();
    void requestClose(true);
  }

  function handleInteractOutside(e: PointerEvent): void {
    if (
      e.button !== 0 ||
      confirmDialog.open ||
      hasOpenModalDialog() ||
      isOwnOrAuxiliaryTarget(e.target)
    ) {
      e.preventDefault();
      return;
    }
    if (dirty || busy) {
      e.preventDefault();
      void requestClose(false);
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

  // Intercept outside pointerdown/click in capture phase while dirty or busy so outside
  // buttons/links never execute before the unsaved-changes confirmation prompt appears.
  $effect(() => {
    if (!open || (!dirty && !busy) || typeof window === 'undefined') return;
    let suppressNextClick = false;
    let clearTimer: ReturnType<typeof setTimeout> | null = null;

    const clearSuppress = () => {
      suppressNextClick = false;
      if (clearTimer !== null) {
        clearTimeout(clearTimer);
        clearTimer = null;
      }
    };

    const onPointerDown = (e: PointerEvent) => {
      if (e.button !== 0 || confirmDialog.open || hasOpenModalDialog()) return;
      if (isOwnOrAuxiliaryTarget(e.target)) {
        clearSuppress();
        return;
      }
      e.preventDefault();
      e.stopPropagation();
      suppressNextClick = true;
      void requestClose(false);
    };

    const onPointerUp = () => {
      if (!suppressNextClick) return;
      if (clearTimer !== null) clearTimeout(clearTimer);
      clearTimer = setTimeout(() => {
        suppressNextClick = false;
        clearTimer = null;
      }, 0);
    };

    const onClick = (e: MouseEvent) => {
      if (!suppressNextClick) return;
      clearSuppress();
      if (isOwnOrAuxiliaryTarget(e.target)) return;
      e.preventDefault();
      e.stopPropagation();
    };

    window.addEventListener('pointerdown', onPointerDown, true);
    window.addEventListener('pointerup', onPointerUp, true);
    window.addEventListener('pointercancel', clearSuppress, true);
    window.addEventListener('click', onClick, true);
    return () => {
      clearSuppress();
      window.removeEventListener('pointerdown', onPointerDown, true);
      window.removeEventListener('pointerup', onPointerUp, true);
      window.removeEventListener('pointercancel', clearSuppress, true);
      window.removeEventListener('click', onClick, true);
    };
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
      toast.show(apiErrorMessage(err, 'Unable to update board.'), {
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
      toast.show(apiErrorMessage(err, 'Unable to update board.'), {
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
      toast.show(apiErrorMessage(err, 'Unable to delete board.'), {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }
</script>

<div class="popover-menu">
  <Popover.Root bind:open={() => open, handleOpenChange}>
    <Popover.Trigger
      bind:ref={triggerEl}
      type="button"
      class={`btn btn-small btn-ghost popover-trigger board-settings-trigger${open ? ' is-open' : ''}`}
    >
      Settings
    </Popover.Trigger>
    <Popover.Portal to="#roche-main">
      <Popover.Content
        bind:ref={popoverEl}
        id="roche-board-settings-popover"
        class="popover-panel board-settings-panel"
        side="bottom"
        align="end"
        sideOffset={6}
        collisionPadding={12}
        strategy="fixed"
        trapFocus={false}
        aria-label="Board settings"
        onOpenAutoFocus={(e) => {
          e.preventDefault();
          popoverEl?.focus();
        }}
        onCloseAutoFocus={(e) => {
          if (!pendingRestoreFocus) {
            e.preventDefault();
          }
          pendingRestoreFocus = false;
        }}
        onEscapeKeydown={handleEscapeKeydown}
        onInteractOutside={handleInteractOutside}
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
      </Popover.Content>
    </Popover.Portal>
  </Popover.Root>
</div>
