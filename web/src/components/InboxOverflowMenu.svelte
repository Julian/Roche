<script lang="ts">
  import { Popover } from 'bits-ui';
  import { untrack } from 'svelte';
  import Icons from './Icons.svelte';

  interface Props {
    hasNarrowingFilters: boolean;
    shownNewCount: number;
    feedId: string | null;
    resetKey: string;
    busy: boolean;
    onDismissShown: (triggerEl: HTMLElement | null) => void | Promise<void>;
    onDismissOlderThan: (days: number, triggerEl: HTMLElement | null) => void | Promise<void>;
    onDismissAll: (triggerEl: HTMLElement | null) => void | Promise<void>;
  }

  let {
    hasNarrowingFilters,
    shownNewCount,
    feedId,
    resetKey,
    busy,
    onDismissShown,
    onDismissOlderThan,
    onDismissAll,
  }: Props = $props();

  let popoverEl = $state<HTMLElement | null>(null);
  let triggerEl = $state<HTMLElement | null>(null);
  let open = $state(false);
  let pendingRestoreFocus = false;

  $effect(() => {
    void resetKey;
    untrack(() => {
      pendingRestoreFocus = false;
      open = false;
    });
  });

  function invokeAction(fn: (trigger: HTMLElement | null) => void | Promise<void>): void {
    if (busy) return;
    pendingRestoreFocus = false;
    open = false;
    void fn(triggerEl);
  }
</script>

<div class="popover-menu">
  <Popover.Root bind:open>
    <Popover.Trigger
      bind:ref={triggerEl}
      type="button"
      class={`btn btn-small btn-ghost btn-icon popover-trigger inbox-overflow-trigger${open ? ' is-open' : ''}`}
      aria-label="More inbox actions"
      title="More inbox actions"
      aria-busy={busy || undefined}
      disabled={busy}
    >
      <Icons name="more_dots" size={14} />
    </Popover.Trigger>

    <Popover.Portal to="#roche-main">
      <Popover.Content
        bind:ref={popoverEl}
        id="roche-inbox-actions-popover"
        class="popover-panel inbox-overflow-panel"
        side="bottom"
        align="end"
        sideOffset={6}
        collisionPadding={12}
        strategy="fixed"
        trapFocus={false}
        preventScroll={false}
        aria-label="More inbox actions"
        aria-describedby="roche-inbox-actions-note"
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
        onEscapeKeydown={() => {
          pendingRestoreFocus = true;
        }}
      >
        <div class="inbox-overflow-list">
          {#if hasNarrowingFilters}
            <button
              type="button"
              class="inbox-overflow-item inbox-overflow-item-danger"
              disabled={busy}
              onclick={() => invokeAction(onDismissShown)}
            >
              Dismiss shown new ({shownNewCount.toLocaleString('en-US')})…
            </button>
          {:else}
            <button
              type="button"
              class="inbox-overflow-item"
              disabled={busy}
              onclick={() => invokeAction((el) => onDismissOlderThan(7, el))}
            >
              Dismiss older than 7 days…
            </button>
            <button
              type="button"
              class="inbox-overflow-item"
              disabled={busy}
              onclick={() => invokeAction((el) => onDismissOlderThan(30, el))}
            >
              Dismiss older than 30 days…
            </button>
            <div class="inbox-overflow-divider" aria-hidden="true"></div>
            <button
              type="button"
              class="inbox-overflow-item inbox-overflow-item-danger"
              disabled={busy}
              onclick={() => invokeAction(onDismissAll)}
            >
              {feedId ? 'Dismiss all new in feed…' : 'Dismiss all new in Inbox…'}
            </button>
          {/if}
        </div>

        <p id="roche-inbox-actions-note" class="inbox-overflow-note">
          In-progress &amp; Up Next items are kept.
        </p>
      </Popover.Content>
    </Popover.Portal>
  </Popover.Root>
</div>

<style>
  :global(.inbox-overflow-panel) {
    --popover-width: 17.5rem;
    --popover-padding: 0.35rem;
  }

  .inbox-overflow-list {
    display: flex;
    flex-direction: column;
    gap: 0.12rem;
  }

  .inbox-overflow-item {
    display: flex;
    align-items: center;
    width: 100%;
    min-height: 32px;
    padding: 0.4rem 0.6rem;
    border: 1px solid transparent;
    border-radius: 2px;
    background: transparent;
    color: var(--ink);
    font-family: var(--serif);
    font-size: 0.85rem;
    line-height: 1.3;
    text-align: left;
    cursor: pointer;
    transition:
      background 120ms ease,
      border-color 120ms ease,
      color 120ms ease;
  }

  .inbox-overflow-item:hover:not(:disabled),
  .inbox-overflow-item:focus-visible {
    background: var(--paper);
    border-color: var(--rule);
  }

  .inbox-overflow-item-danger {
    color: var(--status-danger);
    font-weight: 500;
  }

  .inbox-overflow-item-danger:hover:not(:disabled),
  .inbox-overflow-item-danger:focus-visible {
    background: var(--paper);
    border-color: var(--status-danger);
    color: var(--status-danger);
  }

  .inbox-overflow-divider {
    height: 1px;
    margin: 0.25rem 0.35rem;
    background: var(--rule);
  }

  .inbox-overflow-note {
    margin: 0.3rem 0 0;
    padding: 0.42rem 0.6rem 0.22rem;
    border-top: 1px solid var(--rule-soft);
    font-size: 0.76rem;
    line-height: 1.35;
    color: var(--ink-faint);
  }

  @media (pointer: coarse) {
    :global(.inbox-overflow-trigger) {
      min-width: 44px;
      min-height: 44px;
    }
    .inbox-overflow-item {
      min-height: 44px;
    }
  }
</style>
