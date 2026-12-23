<script lang="ts">
  import { untrack, type Snippet } from 'svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import {
    createDiscardGuard,
    DISCARD_CHANGES_MESSAGE,
    DISCARD_CHANGES_TITLE,
    isBackdropPointerHit,
    registerUnsavedSurface,
    shouldIgnoreEscapeKey,
  } from '../lib/utils/unsavedChanges';

  interface Props {
    open: boolean;
    id: string;
    titleId: string;
    title: string;
    describedBy?: string;
    closeLabel?: string;
    bodyClass?: string;
    dialogClass?: string;
    dirty?: boolean;
    busy?: boolean;
    discardTitle?: string;
    discardMessage?: string;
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
    dirty = false,
    busy = false,
    discardTitle = DISCARD_CHANGES_TITLE,
    discardMessage = DISCARD_CHANGES_MESSAGE,
    returnFocusEl = null,
    fallbackFocusEl = null,
    onOpen,
    onClose,
    headerExtra,
    children,
  }: Props = $props();

  let dialogEl = $state<HTMLDialogElement | null>(null);
  let closeBtnEl = $state<HTMLButtonElement | null>(null);
  let previousFocus: HTMLElement | null = null;
  let lastFocusedInsideEl: HTMLElement | null = null;
  let wasOpen = false;
  let pointerDownOnBackdrop = false;

  const discardGuard = createDiscardGuard({
    isOpen: () => open,
    isDirty: () => dirty,
    isBusy: () => busy,
    getTitle: () => discardTitle,
    getMessage: () => discardMessage,
    getRestoreFocusEl: () => {
      const activeEl =
        typeof document !== 'undefined' && document.activeElement instanceof HTMLElement
          ? document.activeElement
          : null;
      return activeEl && dialogEl && activeEl !== dialogEl && dialogEl.contains(activeEl)
        ? activeEl
        : lastFocusedInsideEl;
    },
    getFallbackFocusEl: () => closeBtnEl,
    onConfirmDiscard: () => onClose(),
    onKeepEditing: () => {
      if (open && dialogEl && dialogEl.isConnected && !dialogEl.open) {
        dialogEl.showModal();
      }
    },
  });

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
    if (!open || !dirty) return;
    return registerUnsavedSurface(
      () => open && dirty,
      () => onClose(),
    );
  });

  $effect(() => {
    if (!dialogEl) return;
    if (open) {
      if (!wasOpen) {
        previousFocus =
          typeof document !== 'undefined' && document.activeElement instanceof HTMLElement
            ? document.activeElement
            : null;
        lastFocusedInsideEl = null;
        pointerDownOnBackdrop = false;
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
        lastFocusedInsideEl = null;
        pointerDownOnBackdrop = false;
        restoreTriggerFocus();
      }
    }
  });

  export async function requestClose(): Promise<void> {
    await discardGuard.requestClose();
  }

  function handleDialogKeyDown(e: KeyboardEvent): void {
    if (shouldIgnoreEscapeKey(e) || !open || discardGuard.isConfirming()) return;
    if (dialogEl && dialogEl.id !== 'roche-confirm-dialog' && confirmDialog.open) return;
    // Allow native <input type="search"> Escape-to-clear before dismissing the modal.
    if (
      e.target instanceof HTMLInputElement &&
      e.target.type === 'search' &&
      e.target.value.length > 0
    ) {
      return;
    }
    e.preventDefault();
    e.stopPropagation();
    void requestClose();
  }

  function handleDialogCancel(e: Event): void {
    e.preventDefault();
    if (!open || discardGuard.isConfirming()) return;
    void requestClose();
  }

  function handleDialogClose(): void {
    // Ignore stale queued `close` events from a prior programmatic `dialogEl.close()`
    // after the dialog has already been re-opened with `showModal()`.
    if (dialogEl?.open) return;
    if (open) {
      if (dirty || busy || discardGuard.isConfirming()) {
        if (
          dialogEl &&
          dialogEl.isConnected &&
          !dialogEl.open &&
          (dialogEl.id === 'roche-confirm-dialog' || !confirmDialog.open)
        ) {
          dialogEl.showModal();
        }
        void requestClose();
        return;
      }
      onClose();
    } else if (wasOpen) {
      wasOpen = false;
      lastFocusedInsideEl = null;
      pointerDownOnBackdrop = false;
      restoreTriggerFocus();
    }
  }

  function handleFocusIn(e: FocusEvent): void {
    if (
      e.target instanceof HTMLElement &&
      dialogEl &&
      e.target !== dialogEl &&
      dialogEl.contains(e.target)
    ) {
      lastFocusedInsideEl = e.target;
    }
  }

  function handlePointerDown(e: PointerEvent): void {
    pointerDownOnBackdrop = e.button === 0 && isBackdropPointerHit(dialogEl, e);
  }

  function handlePointerCancel(): void {
    pointerDownOnBackdrop = false;
  }

  function handleBackdropClick(e: MouseEvent): void {
    const startedOnBackdrop = pointerDownOnBackdrop;
    pointerDownOnBackdrop = false;
    if (startedOnBackdrop && isBackdropPointerHit(dialogEl, e)) {
      void requestClose();
    }
  }
</script>

<dialog
  {id}
  bind:this={dialogEl}
  class={dialogClass ? `roche-modal ${dialogClass}` : 'roche-modal'}
  aria-labelledby={titleId}
  aria-describedby={describedBy}
  onkeydown={handleDialogKeyDown}
  oncancel={handleDialogCancel}
  onclose={handleDialogClose}
  onfocusin={handleFocusIn}
  onpointerdown={handlePointerDown}
  onpointercancel={handlePointerCancel}
  onclick={handleBackdropClick}
>
  <div class="roche-modal-head">
    <h2 id={titleId}>{title}</h2>
    <button
      bind:this={closeBtnEl}
      type="button"
      class="btn btn-small btn-ghost js-modal-close"
      aria-label={closeLabel}
      onclick={() => void requestClose()}
    >
      ×
    </button>
  </div>
  {@render headerExtra?.()}
  <div class={bodyClass ? `roche-modal-body ${bodyClass}` : 'roche-modal-body'}>
    {@render children()}
  </div>
</dialog>
