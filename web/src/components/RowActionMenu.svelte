<script module lang="ts">
  let nextRowMenuSeq = 0;
</script>

<script lang="ts">
  import { onDestroy, untrack } from 'svelte';
  import { anchorPopoverFallback, createPopoverHandlers } from '../lib/utils/popover';
  import {
    normalizeRowMenuActions,
    type RowMenuAction,
  } from '../lib/utils/rowActionMenu';
  import Icons from './Icons.svelte';

  interface Props {
    items: readonly RowMenuAction[];
    ariaLabel: string;
    variant?: 'row' | 'grid' | 'gallery';
    dataAttr?: 'data-item-action' | 'data-board-action';
    triggerAction?: string;
    disabled?: boolean;
    resetKey?: string;
  }

  let {
    items,
    ariaLabel,
    variant = 'row',
    dataAttr = 'data-item-action',
    triggerAction = 'more',
    disabled = false,
    resetKey,
  }: Props = $props();

  const menuSeq = ++nextRowMenuSeq;
  const popoverId = `roche-row-menu-${menuSeq}`;
  const anchorName = `--roche-row-menu-${menuSeq}`;

  let menuContainerEl = $state<HTMLElement | null>(null);
  let popoverEl = $state<HTMLElement | null>(null);
  let triggerEl = $state<HTMLButtonElement | null>(null);
  let open = $state(false);
  let pendingInitialFocus: 'first' | 'last' = 'first';

  let normalizedItems = $derived(normalizeRowMenuActions(items));
  let hasItems = $derived(normalizedItems.length > 0);
  let triggerClass = $derived(
    variant === 'gallery'
      ? 'art-overlay-btn popover-trigger row-action-trigger row-action-trigger-gallery'
      : variant === 'grid'
        ? 'btn btn-small btn-ghost btn-icon popover-trigger row-action-trigger row-action-trigger-grid'
        : 'btn btn-small btn-ghost btn-icon btn-quiet popover-trigger row-action-trigger',
  );

  function getEnabledMenuItems(): HTMLElement[] {
    if (!popoverEl) return [];
    return Array.from(
      popoverEl.querySelectorAll<HTMLElement>('[role="menuitem"]:not(:disabled)'),
    );
  }

  const popover = createPopoverHandlers({
    getPopoverEl: () => popoverEl,
    getTriggerEl: () => triggerEl,
    isOpen: () => open,
    setOpen: (next) => {
      open = next;
    },
  });

  function handlePopoverToggle(e: ToggleEvent): void {
    popover.ontoggle(e);
    if (e.newState === 'open' && open) {
      const focusables = getEnabledMenuItems();
      const target =
        pendingInitialFocus === 'last'
          ? focusables[focusables.length - 1]
          : focusables[0];
      pendingInitialFocus = 'first';
      (target ?? popoverEl)?.focus();
    } else if (e.newState === 'closed') {
      pendingInitialFocus = 'first';
    }
  }

  $effect(() => {
    void resetKey;
    untrack(() => {
      popover.close(false);
    });
  });

  $effect(() => {
    if (!hasItems || disabled) {
      untrack(() => {
        popover.close(false);
      });
    }
  });

  onDestroy(() => {
    popover.close(false);
  });

  function invokeButton(item: Extract<RowMenuAction, { kind: 'button' }>): void {
    if (disabled || item.disabled) return;
    const trigger = triggerEl;
    const shouldRestore = item.restoreFocus !== false;
    popover.close(shouldRestore);
    void item.onSelect(trigger);
  }

  function handleTriggerKeyDown(e: KeyboardEvent): void {
    if (disabled || !popoverEl) return;
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
    e.preventDefault();
    pendingInitialFocus = e.key === 'ArrowUp' ? 'last' : 'first';
    if (!open && typeof popoverEl.showPopover === 'function') {
      try {
        popoverEl.showPopover();
      } catch {
        // Ignore if popover is already open or unsupported
      }
    } else if (open) {
      const focusables = getEnabledMenuItems();
      const target =
        pendingInitialFocus === 'last'
          ? focusables[focusables.length - 1]
          : focusables[0];
      pendingInitialFocus = 'first';
      target?.focus();
    }
  }

  function handleMenuFocusOut(e: FocusEvent): void {
    if (!open) return;
    const next = e.relatedTarget;
    if (next instanceof Node && menuContainerEl && !menuContainerEl.contains(next)) {
      popover.close(false);
    }
  }

  function handleMenuKeyDown(e: KeyboardEvent): void {
    if (!popoverEl) return;
    if (e.key === 'Tab') {
      requestAnimationFrame(() => {
        const active = document.activeElement;
        if (open && (!active || !menuContainerEl?.contains(active))) {
          popover.close(false);
        }
      });
      return;
    }
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp' && e.key !== 'Home' && e.key !== 'End') {
      return;
    }
    const focusables = getEnabledMenuItems();
    if (focusables.length === 0) return;
    e.preventDefault();
    const activeIdx = focusables.indexOf(document.activeElement as HTMLElement);
    let targetIdx: number;
    if (e.key === 'Home') {
      targetIdx = 0;
    } else if (e.key === 'End') {
      targetIdx = focusables.length - 1;
    } else if (e.key === 'ArrowDown') {
      targetIdx = activeIdx < 0 ? 0 : (activeIdx + 1) % focusables.length;
    } else {
      targetIdx = activeIdx <= 0 ? focusables.length - 1 : activeIdx - 1;
    }
    focusables[targetIdx]?.focus();
  }

  function handleLinkKeyDown(e: KeyboardEvent): void {
    if (e.key === ' ') {
      e.preventDefault();
      (e.currentTarget as HTMLAnchorElement).click();
    }
  }
</script>

{#if normalizedItems.length > 0}
  <div
    bind:this={menuContainerEl}
    class="popover-menu row-action-menu"
    onfocusout={handleMenuFocusOut}
  >
    <button
      bind:this={triggerEl}
      type="button"
      class={triggerClass}
      class:is-open={open}
      style:anchor-name={anchorName}
      aria-label={ariaLabel}
      aria-expanded={open}
      aria-controls={popoverId}
      aria-haspopup="menu"
      popovertarget={popoverId}
      data-item-action={dataAttr === 'data-item-action' ? triggerAction : undefined}
      data-board-action={dataAttr === 'data-board-action' ? triggerAction : undefined}
      {disabled}
      onkeydown={handleTriggerKeyDown}
    >
      <Icons name="more_dots" size={14} />
    </button>

    <div
      bind:this={popoverEl}
      id={popoverId}
      popover="auto"
      role="menu"
      tabindex="-1"
      aria-label={ariaLabel}
      class="popover-panel row-action-menu-panel"
      style:position-anchor={anchorName}
      use:anchorPopoverFallback={{ trigger: triggerEl, open, gap: 6, margin: 12, align: 'right' }}
      onbeforetoggle={popover.onbeforetoggle}
      ontoggle={handlePopoverToggle}
      onkeydown={handleMenuKeyDown}
    >
      {#each normalizedItems as item (item.id)}
        {#if item.kind === 'divider'}
          <div class="row-action-divider" role="separator"></div>
        {:else if item.kind === 'link'}
          <a
            role="menuitem"
            class="row-action-item"
            href={item.href}
            target={item.external ? '_blank' : undefined}
            rel={item.external ? 'noopener noreferrer' : undefined}
            data-item-action={dataAttr === 'data-item-action' ? item.dataAction : undefined}
            data-board-action={dataAttr === 'data-board-action' ? item.dataAction : undefined}
            onkeydown={handleLinkKeyDown}
            onclick={(e) => {
              item.onClick?.(e);
              popover.close(false);
            }}
          >
            <span>{item.label}</span>
            {#if item.external}
              <span class="row-action-ext" aria-hidden="true">↗</span>
              <span class="sr-only"> (opens in new tab)</span>
            {/if}
          </a>
        {:else}
          <button
            type="button"
            role="menuitem"
            class="row-action-item"
            class:is-accent={item.tone === 'accent'}
            class:is-danger={item.tone === 'danger'}
            data-item-action={dataAttr === 'data-item-action' ? item.dataAction : undefined}
            data-board-action={dataAttr === 'data-board-action' ? item.dataAction : undefined}
            disabled={disabled || item.disabled}
            onclick={() => invokeButton(item)}
          >
            <span>{item.label}</span>
          </button>
        {/if}
      {/each}
    </div>
  </div>
{/if}

<style>
  .row-action-trigger-grid {
    padding: 0.14rem 0.3rem;
    min-width: 24px;
    min-height: 24px;
    color: var(--ink-soft);
  }

  .row-action-menu-panel {
    --popover-width: 13.75rem;
    --popover-padding: 0.3rem;
    pointer-events: auto;
  }

  .row-action-menu-panel:popover-open {
    display: flex;
    flex-direction: column;
    gap: 0.1rem;
  }

  .row-action-item {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    width: 100%;
    min-height: 32px;
    padding: 0.38rem 0.6rem;
    border: 1px solid transparent;
    border-radius: 2px;
    background: transparent;
    color: var(--ink);
    font-family: var(--serif);
    font-size: 0.84rem;
    line-height: 1.3;
    text-align: left;
    text-decoration: none;
    cursor: pointer;
    transition: background 120ms ease, border-color 120ms ease, color 120ms ease;
  }

  .row-action-item:hover:not(:disabled),
  .row-action-item:focus-visible {
    background: var(--paper);
    border-color: var(--rule);
    color: var(--ink);
    text-decoration: none;
  }

  .row-action-item.is-accent {
    color: var(--status-success);
    font-weight: 500;
  }

  .row-action-item.is-accent:hover:not(:disabled),
  .row-action-item.is-accent:focus-visible {
    border-color: var(--status-success);
    color: var(--status-success);
  }

  .row-action-item.is-danger {
    color: var(--status-danger);
    font-weight: 500;
  }

  .row-action-item.is-danger:hover:not(:disabled),
  .row-action-item.is-danger:focus-visible {
    border-color: var(--status-danger);
    color: var(--status-danger);
  }

  .row-action-ext {
    font-size: 0.78em;
    color: var(--ink-faint);
    flex-shrink: 0;
  }

  .row-action-divider {
    height: 0;
    margin: 0.2rem 0.35rem;
    border-top: 1px solid var(--rule);
  }

  @media (min-width: 481px) and (max-width: 880px) {
    .row-action-menu {
      position: relative;
    }

    .row-action-menu-panel {
      left: auto;
      right: var(--page-gutter);
      width: min(var(--popover-width, 13.75rem), calc(100vw - 1.5rem));
      max-width: calc(100vw - 1.5rem);
    }

    @supports (anchor-name: --popover) and (top: anchor(bottom)) {
      .row-action-menu-panel {
        inset: auto;
        top: calc(anchor(bottom) + 0.35rem);
        right: anchor(right);
        position-try-fallbacks: flip-block, flip-inline, flip-block flip-inline;
      }
    }
  }

  @media (forced-colors: active) {
    .row-action-item:hover:not(:disabled),
    .row-action-item:focus-visible {
      outline: 1px solid Highlight;
    }
  }

  @media (pointer: coarse) {
    .row-action-trigger,
    .row-action-trigger-grid {
      min-width: 44px;
      min-height: 44px;
    }

    .row-action-item {
      min-height: 44px;
    }
  }
</style>
