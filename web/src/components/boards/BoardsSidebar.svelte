<script lang="ts">
  import type { Board } from '../../lib/api/types';
  import BoardAddForm from './BoardAddForm.svelte';

  interface Props {
    boards: Board[];
    selectedBoard: Board;
    boardTitlePlain: Record<string, string>;
    viewMode: 'active' | 'dismissed';
    activeCount: number;
    dismissedCount: number;
    addBusy: boolean;
    onAddBoard: (section: string, title: string) => Promise<boolean>;
  }

  let {
    boards,
    selectedBoard,
    boardTitlePlain,
    viewMode,
    activeCount,
    dismissedCount,
    addBusy,
    onAddBoard,
  }: Props = $props();

  function displayBoardTitle(b: Board): string {
    return boardTitlePlain[b.id] ?? b.title;
  }
</script>

<aside class="boards-sidebar" aria-label="Boards navigation">
  <div class="sidebar-group">
    <div class="sidebar-heading">Boards ({boards.length})</div>
    <ul class="sidebar-list">
      {#each boards as b (b.id)}
        <li>
          <a
            href={`/boards/${encodeURIComponent(b.id)}`}
            class:is-active={b.id === selectedBoard.id}
            aria-current={b.id === selectedBoard.id ? 'page' : undefined}
          >
            <span class="sidebar-label">{displayBoardTitle(b)}</span>
            <span class="sidebar-count">
              {!b.is_active ? 'Paused' : Math.max(0, b.visible_count)}
            </span>
          </a>
        </li>
      {/each}
    </ul>
  </div>

  <div class="sidebar-group">
    <div class="sidebar-heading">View</div>
    <ul class="sidebar-list">
      <li>
        <a
          href={`/boards/${encodeURIComponent(selectedBoard.id)}`}
          class:is-active={viewMode === 'active'}
        >
          <span class="sidebar-label">Active</span>
          <span class="sidebar-count">{activeCount}</span>
        </a>
      </li>
      <li>
        <a
          href={`/boards/${encodeURIComponent(selectedBoard.id)}?view=dismissed`}
          class:is-active={viewMode === 'dismissed'}
        >
          <span class="sidebar-label">Dismissed</span>
          <span class="sidebar-count">{dismissedCount}</span>
        </a>
      </li>
    </ul>
  </div>

  <div class="sidebar-group">
    <details class="sidebar-add-board">
      <summary>+ Add Board</summary>
      <BoardAddForm
        idPrefix="sb-hn"
        formClass="mt-sm"
        sectionLabel="Section"
        titlePlaceholder="Custom label"
        submitLabel="Add"
        compactLabels
        busy={addBusy}
        onAdd={onAddBoard}
      />
    </details>
  </div>
</aside>

<style>
  .sidebar-add-board summary {
    cursor: pointer;
    font-size: 0.8rem;
    font-weight: 600;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--ink-soft);
  }
</style>
