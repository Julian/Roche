<script lang="ts">
  import { untrack } from 'svelte';
  import { ApiError } from '../../lib/api/client';
  import { endpoints } from '../../lib/api/endpoints';
  import type { Board, BoardOrderMode } from '../../lib/api/types';
  import { confirmDialog } from '../../lib/stores/confirm.svelte';
  import { toast } from '../../lib/stores/toast.svelte';
  import { anchorPopoverFallback, createPopoverHandlers } from '../../lib/utils/popover';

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
  let editPollInterval = $state('30');

  function syncDraftFromBoard(): void {
    editTitle = board.title;
    editOrderMode = board.order_mode;
    editPollInterval = String(board.poll_interval);
  }

  const popover = createPopoverHandlers({
    getPopoverEl: () => popoverEl,
    getTriggerEl: () => triggerEl,
    isOpen: () => open,
    setOpen: (next) => {
      open = next;
    },
    onBeforeOpen: syncDraftFromBoard,
  });

  $effect(() => {
    void board.id;
    untrack(() => {
      popover.close(false);
      syncDraftFromBoard();
    });
  });

  async function handleSaveSettings(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (busy) return;
    busy = true;
    try {
      const poll = Number.parseInt(editPollInterval, 10);
      const updated = await endpoints.boards.update(board.id, {
        title: editTitle.trim() || undefined,
        order_mode: editOrderMode,
        poll_interval: Number.isFinite(poll) ? Math.max(5, Math.min(10080, poll)) : undefined,
      });
      popover.close(true);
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
      popover.close(true);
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
      popover.close(false);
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
    popovertarget="roche-board-settings-popover"
  >
    Settings
  </button>
  <section
    bind:this={popoverEl}
    id="roche-board-settings-popover"
    popover="auto"
    class="board-settings-panel"
    tabindex="-1"
    aria-label="Board settings"
    use:anchorPopoverFallback={{ trigger: triggerEl, open, gap: 6, margin: 12, align: 'right' }}
    onbeforetoggle={popover.onbeforetoggle}
    ontoggle={popover.ontoggle}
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
