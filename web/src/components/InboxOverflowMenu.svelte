<script lang="ts">
  import { onDestroy, untrack } from 'svelte';
  import { anchorPopoverFallback, createPopoverHandlers } from '../lib/utils/popover';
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
  let triggerEl = $state<HTMLButtonElement | null>(null);
  let open = $state(false);

  const popover = createPopoverHandlers({
    getPopoverEl: () => popoverEl,
    getTriggerEl: () => triggerEl,
    isOpen: () => open,
    setOpen: (next) => {
      open = next;
    },
  });

  $effect(() => {
    void resetKey;
    untrack(() => {
      popover.close(false);
    });
  });

  onDestroy(() => {
    popover.close(false);
  });

  function invokeAction(fn: (trigger: HTMLElement | null) => void | Promise<void>): void {
    if (busy) return;
    popover.close(false);
    void fn(triggerEl);
  }
</script>

<div class="inbox-overflow-menu">
  <button
    bind:this={triggerEl}
    type="button"
    class="btn btn-small btn-ghost btn-icon inbox-overflow-trigger"
    class:is-open={open}
    aria-label="More inbox actions"
    title="More inbox actions"
    aria-expanded={open}
    aria-controls="roche-inbox-actions-popover"
    popovertarget="roche-inbox-actions-popover"
    aria-busy={busy || undefined}
    disabled={busy}
  >
    <Icons name="more_dots" size={14} />
  </button>

  <section
    bind:this={popoverEl}
    id="roche-inbox-actions-popover"
    popover="auto"
    class="inbox-overflow-panel"
    tabindex="-1"
    aria-label="More inbox actions"
    use:anchorPopoverFallback={{ trigger: triggerEl, open, gap: 6, margin: 12, align: 'right' }}
    onbeforetoggle={popover.onbeforetoggle}
    ontoggle={popover.ontoggle}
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

    <p class="inbox-overflow-note">In-progress &amp; Up Next items are kept.</p>
  </section>
</div>

<style>
  .inbox-overflow-menu {
    position: relative;
    display: inline-flex;
  }

  .inbox-overflow-trigger {
    anchor-name: --inbox-overflow-trigger;
    transition: none;
  }

  .btn-ghost.inbox-overflow-trigger.is-open,
  .btn-ghost.inbox-overflow-trigger.is-open:hover,
  .btn-ghost.inbox-overflow-trigger.is-open:focus-visible {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

  .btn-ghost.inbox-overflow-trigger.is-open :global(.icon) {
    color: currentColor;
  }

  .inbox-overflow-panel {
    position: fixed;
    inset: 5.5rem var(--page-gutter) auto auto;
    margin: 0;
    width: min(17.5rem, calc(100vw - 1.5rem));
    max-height: min(70dvh, calc(100dvh - 3rem));
    overflow-y: auto;
    color: var(--ink);
    background: var(--paper-deep);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    padding: 0.35rem;
    box-shadow: 0 12px 32px var(--shadow-art);
  }

  @supports (anchor-name: --inbox-overflow-trigger) and (top: anchor(bottom)) {
    .inbox-overflow-panel {
      position-anchor: --inbox-overflow-trigger;
      inset: auto;
      top: calc(anchor(bottom) + 0.35rem);
      right: anchor(right);
      position-try-fallbacks: flip-inline, flip-block;
    }
  }

  .inbox-overflow-panel:focus {
    outline: none;
  }

  .inbox-overflow-panel:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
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
    transition: background 120ms ease, border-color 120ms ease, color 120ms ease;
  }

  .inbox-overflow-item:hover:not(:disabled) {
    background: var(--paper);
    border-color: var(--rule);
  }

  .inbox-overflow-item-danger {
    color: var(--status-danger);
    font-weight: 500;
  }

  .inbox-overflow-item-danger:hover:not(:disabled) {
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
    .inbox-overflow-trigger {
      min-width: 44px;
      min-height: 44px;
    }
    .inbox-overflow-item {
      min-height: 44px;
    }
  }

  @media (max-width: 880px) {
    .inbox-overflow-menu {
      position: static;
    }
    .inbox-overflow-panel {
      left: 0.75rem;
      right: 0.75rem;
      width: auto;
      max-width: none;
      position-try-fallbacks: flip-block;
    }
  }
</style>
