<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    hasOpenAutoPopover,
    hasOpenModalDialog,
    isInteractivePopoverEl,
  } from '../lib/utils/popover';

  let regionEl = $state<HTMLDivElement | null>(null);
  let politeAnnouncement = $state('');
  let assertiveAnnouncement = $state('');
  let announcedToastId = 0;
  let lastSeenToastId = 0;

  function isFocusInsideRegion(el: HTMLElement): boolean {
    return (
      typeof document !== 'undefined' &&
      document.activeElement !== null &&
      el.contains(document.activeElement)
    );
  }

  function syncToastPopover(
    el: HTMLDivElement,
    count: number,
    shouldPromote: boolean,
  ): void {
    if (typeof el.showPopover !== 'function') return;
    try {
      if (count === 0) {
        if (el.matches(':popover-open')) {
          el.hidePopover();
        }
        return;
      }

      // Never push into top layer over an active modal <dialog> (modal dialogs mark
      // sibling top-layer popovers inert; we show cleanly as soon as the modal closes).
      if (modals.anyOpen || hasOpenModalDialog()) {
        if (el.matches(':popover-open') && !isFocusInsideRegion(el)) {
          el.hidePopover();
        }
        return;
      }

      const isOpen = el.matches(':popover-open');
      if (!isOpen) {
        el.showPopover();
      } else if (shouldPromote && hasOpenAutoPopover() && !isFocusInsideRegion(el)) {
        el.hidePopover();
        el.showPopover();
      }
    } catch {
      // Ignore if popover state changed concurrently
    }
  }

  $effect(() => {
    const latest = toast.items.at(-1);
    if (!latest) {
      politeAnnouncement = '';
      assertiveAnnouncement = '';
      return;
    }
    if (latest.id <= announcedToastId) return;
    announcedToastId = latest.id;
    if (latest.isError) {
      politeAnnouncement = '';
      if (untrack(() => assertiveAnnouncement) === latest.message) {
        assertiveAnnouncement = '';
        queueMicrotask(() => {
          if (announcedToastId === latest.id) {
            assertiveAnnouncement = latest.message;
          }
        });
      } else {
        assertiveAnnouncement = latest.message;
      }
    } else {
      assertiveAnnouncement = '';
      if (untrack(() => politeAnnouncement) === latest.message) {
        politeAnnouncement = '';
        queueMicrotask(() => {
          if (announcedToastId === latest.id) {
            politeAnnouncement = latest.message;
          }
        });
      } else {
        politeAnnouncement = latest.message;
      }
    }
  });

  $effect(() => {
    const el = regionEl;
    const count = toast.items.length;
    const latestId = toast.items.at(-1)?.id ?? 0;
    void modals.anyOpen;
    if (!el) return;
    syncToastPopover(el, count, latestId > lastSeenToastId);
    lastSeenToastId = Math.max(lastSeenToastId, latestId);
  });

  onMount(() => {
    const onDocumentToggle = (e: Event) => {
      const target = e.target;
      if (
        !(target instanceof HTMLElement) ||
        target === regionEl ||
        !isInteractivePopoverEl(target)
      ) {
        return;
      }
      if ((e as ToggleEvent).newState === 'open' && regionEl && toast.items.length > 0) {
        syncToastPopover(regionEl, toast.items.length, true);
      }
    };
    const onDialogClose = (e: Event) => {
      if (e.target instanceof HTMLDialogElement && regionEl && toast.items.length > 0) {
        syncToastPopover(regionEl, toast.items.length, true);
      }
    };
    document.addEventListener('toggle', onDocumentToggle, true);
    document.addEventListener('close', onDialogClose, true);
    return () => {
      document.removeEventListener('toggle', onDocumentToggle, true);
      document.removeEventListener('close', onDialogClose, true);
    };
  });
</script>

<div class="sr-only" role="status" aria-live="polite" aria-atomic="true">
  {politeAnnouncement}
</div>
<div class="sr-only" role="alert" aria-live="assertive" aria-atomic="true">
  {assertiveAnnouncement}
</div>

<div
  bind:this={regionEl}
  id="roche-toast-region"
  popover="manual"
  role="region"
  aria-label="Notifications"
  class="roche-toast-region"
>
  {#each toast.items as item (item.id)}
    <div
      class="roche-toast"
      class:is-error={item.isError}
      role="group"
      onmouseenter={() => toast.pause(item.id)}
      onmouseleave={() => toast.scheduleDismiss(item.id)}
      onfocusin={() => toast.pause(item.id)}
      onfocusout={() => toast.scheduleDismiss(item.id)}
    >
      <span class="roche-toast-msg">{item.message}</span>
      {#if item.onUndo}
        <button
          type="button"
          class="btn btn-small btn-ghost roche-toast-undo"
          onclick={() => void toast.triggerUndo(item.id)}
        >
          {item.undoLabel}
        </button>
      {/if}
      <button
        type="button"
        class="roche-toast-close"
        aria-label="Dismiss notification"
        onclick={() => toast.dismiss(item.id)}
      >
        ×
      </button>
    </div>
  {/each}
</div>

<style>
  .roche-toast-region {
    position: fixed;
    inset: auto 1.25rem 1.25rem auto;
    margin: 0;
    padding: 0;
    border: none;
    background: transparent;
    color: inherit;
    overflow: visible;
    z-index: 95;
    flex-direction: column;
    gap: 0.5rem;
    max-width: min(26rem, calc(100vw - 2rem));
    pointer-events: none;
  }

  .roche-toast-region:popover-open {
    display: flex;
  }

  @supports not selector(:popover-open) {
    .roche-toast-region {
      display: flex;
    }
  }

  :global(body.has-player-bar) .roche-toast-region {
    bottom: calc(var(--bottom-dock-height, 5.5rem) + 1rem);
  }

  .roche-toast {
    pointer-events: auto;
    display: flex;
    align-items: center;
    gap: 0.65rem;
    background: var(--paper-deep);
    color: var(--ink);
    border: 1px solid var(--control-border);
    border-left: 3px solid var(--status-success);
    border-radius: 3px;
    padding: 0.55rem 0.75rem;
    font-size: 0.86rem;
    box-shadow: 0 10px 28px var(--shadow-art);
  }

  .roche-toast.is-error {
    border-left-color: var(--status-danger);
  }

  .roche-toast-msg {
    flex: 1;
    min-width: 0;
  }

  .roche-toast-close {
    background: none;
    border: none;
    color: var(--ink-faint);
    cursor: pointer;
    font-size: 1.1rem;
    line-height: 1;
    padding: 0.1rem 0.25rem;
    min-width: 24px;
    min-height: 24px;
  }

  .roche-toast-close:hover {
    color: var(--ink);
  }
</style>
