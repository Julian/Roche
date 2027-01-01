<script lang="ts">
  import { DropdownMenu } from 'bits-ui';
  import { untrack } from 'svelte';
  import { normalizeRowMenuActions, type RowMenuAction } from '../lib/utils/rowActionMenu';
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

  const isSsr = typeof window === 'undefined';

  let triggerEl = $state<HTMLElement | null>(null);
  let contentEl = $state<HTMLElement | null>(null);
  let open = $state(false);
  let focusLastOnOpen = false;
  let suppressNextCloseAutoFocus = false;

  let normalizedItems = $derived(normalizeRowMenuActions(items));
  let hasItems = $derived(normalizedItems.length > 0);
  let triggerClass = $derived(
    variant === 'gallery'
      ? 'art-overlay-btn popover-trigger row-action-trigger row-action-trigger-gallery'
      : variant === 'grid'
        ? 'btn btn-small btn-ghost btn-icon popover-trigger row-action-trigger row-action-trigger-grid'
        : 'btn btn-small btn-ghost btn-icon btn-quiet popover-trigger row-action-trigger',
  );

  $effect(() => {
    void resetKey;
    untrack(() => {
      open = false;
    });
  });

  $effect(() => {
    if (!hasItems || disabled) {
      untrack(() => {
        open = false;
      });
    }
  });

  function invokeButton(item: Extract<RowMenuAction, { kind: 'button' }>): void {
    if (disabled || item.disabled) return;
    if (item.restoreFocus === false) {
      suppressNextCloseAutoFocus = true;
    }
    void item.onSelect(triggerEl);
  }

  function handleTriggerKeyDown(e: KeyboardEvent): void {
    if (disabled || open || e.key !== 'ArrowUp') return;
    e.preventDefault();
    focusLastOnOpen = true;
    open = true;
  }

  function handleOpenAutoFocus(e: Event): void {
    e.preventDefault();
    const focusables = contentEl
      ? Array.from(
          contentEl.querySelectorAll<HTMLElement>(
            '[role="menuitem"]:not(:disabled):not([data-disabled])',
          ),
        )
      : [];
    const target = focusLastOnOpen ? focusables[focusables.length - 1] : focusables[0];
    focusLastOnOpen = false;
    (target ?? contentEl)?.focus();
  }

  function handleCloseAutoFocus(e: Event): void {
    if (suppressNextCloseAutoFocus) {
      suppressNextCloseAutoFocus = false;
      e.preventDefault();
    }
  }
</script>

{#if normalizedItems.length > 0}
  <div class="popover-menu row-action-menu">
    <DropdownMenu.Root
      bind:open
      onOpenChange={(next) => {
        if (!next) focusLastOnOpen = false;
      }}
    >
      <DropdownMenu.Trigger
        bind:ref={triggerEl}
        type="button"
        class={open ? `${triggerClass} is-open` : triggerClass}
        aria-label={ariaLabel}
        data-item-action={dataAttr === 'data-item-action' ? triggerAction : undefined}
        data-board-action={dataAttr === 'data-board-action' ? triggerAction : undefined}
        {disabled}
        onkeydown={handleTriggerKeyDown}
      >
        <Icons name="more_dots" size={14} />
      </DropdownMenu.Trigger>

      <DropdownMenu.Portal to="#roche-main" disabled={isSsr}>
        <DropdownMenu.Content
          bind:ref={contentEl}
          forceMount={isSsr}
          class="popover-panel row-action-menu-panel"
          side="bottom"
          align="end"
          sideOffset={6}
          collisionPadding={12}
          strategy="fixed"
          preventScroll={false}
          aria-label={ariaLabel}
          onOpenAutoFocus={handleOpenAutoFocus}
          onCloseAutoFocus={handleCloseAutoFocus}
        >
          {#each normalizedItems as item (item.id)}
            {#if item.kind === 'divider'}
              <DropdownMenu.Separator class="row-action-divider" />
            {:else if item.kind === 'link'}
              <DropdownMenu.Item
                onSelect={() => {
                  suppressNextCloseAutoFocus = true;
                }}
              >
                {#snippet child({ props })}
                  <a
                    {...props}
                    class="row-action-item"
                    href={item.href}
                    target={item.external ? '_blank' : undefined}
                    rel={item.external ? 'noopener noreferrer' : undefined}
                    data-item-action={dataAttr === 'data-item-action' ? item.dataAction : undefined}
                    data-board-action={
                      dataAttr === 'data-board-action' ? item.dataAction : undefined
                    }
                    onclick={(e) => {
                      item.onClick?.(e);
                      (props.onclick as ((ev: MouseEvent) => void) | undefined)?.(e);
                    }}
                  >
                    <span>{item.label}</span>
                    {#if item.external}
                      <span class="row-action-ext" aria-hidden="true">↗</span>
                      <span class="sr-only">(opens in new tab)</span>
                    {/if}
                  </a>
                {/snippet}
              </DropdownMenu.Item>
            {:else}
              <DropdownMenu.Item
                disabled={disabled || item.disabled}
                onSelect={() => invokeButton(item)}
              >
                {#snippet child({ props })}
                  <button
                    {...props}
                    type="button"
                    class="row-action-item"
                    class:is-accent={item.tone === 'accent'}
                    class:is-danger={item.tone === 'danger'}
                    data-item-action={dataAttr === 'data-item-action' ? item.dataAction : undefined}
                    data-board-action={
                      dataAttr === 'data-board-action' ? item.dataAction : undefined
                    }
                    disabled={disabled || item.disabled}
                  >
                    <span>{item.label}</span>
                  </button>
                {/snippet}
              </DropdownMenu.Item>
            {/if}
          {/each}
        </DropdownMenu.Content>
      </DropdownMenu.Portal>
    </DropdownMenu.Root>
  </div>
{/if}

<style>
  :global(.row-action-trigger-grid) {
    padding: 0.14rem 0.3rem;
    min-width: 24px;
    min-height: 24px;
    color: var(--ink-soft);
  }

  :global(.row-action-menu-panel) {
    --popover-width: 13.75rem;
    --popover-padding: 0.3rem;
    display: flex;
    flex-direction: column;
    gap: 0.1rem;
    pointer-events: auto;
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
    transition:
      background 120ms ease,
      border-color 120ms ease,
      color 120ms ease;
  }

  .row-action-item:hover:not(:disabled),
  .row-action-item:focus-visible,
  .row-action-item[data-highlighted]:not([data-disabled]) {
    background: var(--paper);
    border-color: var(--rule);
    color: var(--ink);
    text-decoration: none;
    outline: none;
  }

  .row-action-item.is-accent {
    color: var(--status-success);
    font-weight: 500;
  }

  .row-action-item.is-accent:hover:not(:disabled),
  .row-action-item.is-accent:focus-visible,
  .row-action-item.is-accent[data-highlighted]:not([data-disabled]) {
    border-color: var(--status-success);
    color: var(--status-success);
  }

  .row-action-item.is-danger {
    color: var(--status-danger);
    font-weight: 500;
  }

  .row-action-item.is-danger:hover:not(:disabled),
  .row-action-item.is-danger:focus-visible,
  .row-action-item.is-danger[data-highlighted]:not([data-disabled]) {
    border-color: var(--status-danger);
    color: var(--status-danger);
  }

  .row-action-ext {
    font-size: 0.78em;
    color: var(--ink-faint);
    flex-shrink: 0;
  }

  :global(.row-action-divider) {
    height: 0;
    margin: 0.2rem 0.35rem;
    border-top: 1px solid var(--rule);
  }

  @media (forced-colors: active) {
    .row-action-item:hover:not(:disabled),
    .row-action-item:focus-visible,
    .row-action-item[data-highlighted]:not([data-disabled]) {
      outline: 1px solid Highlight;
    }
  }

  @media (pointer: coarse) {
    :global(.row-action-trigger),
    :global(.row-action-trigger-grid) {
      min-width: 44px;
      min-height: 44px;
    }

    .row-action-item {
      min-height: 44px;
    }
  }
</style>
