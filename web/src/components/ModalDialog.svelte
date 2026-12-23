<script lang="ts">
  import { untrack, type Snippet } from 'svelte';

  interface Props {
    open: boolean;
    id: string;
    titleId: string;
    title: string;
    describedBy?: string;
    closeLabel?: string;
    bodyClass?: string;
    dialogClass?: string;
    returnFocusEl?: HTMLElement | null;
    fallbackFocusEl?: HTMLElement | null;
    onOpen?: () => void;
    onClose: () => void;
    headerExtra?: Snippet;
    children: Snippet;
  }

  let {
    open,
    id,
    titleId,
    title,
    describedBy,
    closeLabel = 'Close modal',
    bodyClass = '',
    dialogClass = '',
    returnFocusEl = null,
    fallbackFocusEl = null,
    onOpen,
    onClose,
    headerExtra,
    children,
  }: Props = $props();

  let dialogEl = $state<HTMLDialogElement | null>(null);
  let previousFocus: HTMLElement | null = null;
  let wasOpen = false;

  function canReceiveFocus(el: HTMLElement | null | undefined): el is HTMLElement {
    if (!el || !el.isConnected || typeof el.focus !== 'function') return false;
    if ('disabled' in el && Boolean((el as HTMLButtonElement).disabled)) return false;
    if (el.getAttribute('aria-disabled') === 'true') return false;
    if (typeof el.closest === 'function' && el.closest('[inert]') !== null) return false;
    if (typeof el.getClientRects === 'function' && el.getClientRects().length === 0) return false;
    return true;
  }

  function restoreTriggerFocus(): void {
    const primary = untrack(() => returnFocusEl) ?? previousFocus;
    previousFocus = null;
    if (canReceiveFocus(primary)) {
      primary.focus();
      return;
    }
    const fallback = untrack(() => fallbackFocusEl);
    if (canReceiveFocus(fallback)) {
      fallback.focus();
    }
  }

  $effect(() => {
    if (!dialogEl) return;
    if (open) {
      if (!wasOpen) {
        previousFocus =
          typeof document !== 'undefined' && document.activeElement instanceof HTMLElement
            ? document.activeElement
            : null;
      }
      wasOpen = true;
      untrack(() => onOpen?.());
      if (!dialogEl.open) {
        dialogEl.showModal();
      }
    } else {
      if (dialogEl.open) {
        dialogEl.close();
      }
      if (wasOpen) {
        wasOpen = false;
        restoreTriggerFocus();
      }
    }
  });

  function handleDialogClose(): void {
    if (open) {
      onClose();
    } else if (wasOpen) {
      wasOpen = false;
      restoreTriggerFocus();
    }
  }

  function handleBackdropClick(e: MouseEvent): void {
    if (e.target === dialogEl) {
      onClose();
    }
  }
</script>

<dialog
  {id}
  bind:this={dialogEl}
  class={dialogClass ? `roche-modal ${dialogClass}` : 'roche-modal'}
  aria-labelledby={titleId}
  aria-describedby={describedBy}
  onclose={handleDialogClose}
  onclick={handleBackdropClick}
>
  <div class="roche-modal-head">
    <h2 id={titleId}>{title}</h2>
    <button
      type="button"
      class="btn btn-small btn-ghost js-modal-close"
      aria-label={closeLabel}
      onclick={() => onClose()}
    >
      ×
    </button>
  </div>
  {@render headerExtra?.()}
  <div class={bodyClass ? `roche-modal-body ${bodyClass}` : 'roche-modal-body'}>
    {@render children()}
  </div>
</dialog>
