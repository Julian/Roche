<script lang="ts">
  import { untrack, type Snippet } from 'svelte';

  interface Props {
    open: boolean;
    id: string;
    titleId: string;
    title: string;
    closeLabel?: string;
    bodyClass?: string;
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
    closeLabel = 'Close modal',
    bodyClass = '',
    onOpen,
    onClose,
    headerExtra,
    children,
  }: Props = $props();

  let dialogEl = $state<HTMLDialogElement | null>(null);

  $effect(() => {
    if (!dialogEl) return;
    if (open) {
      untrack(() => onOpen?.());
      if (!dialogEl.open) {
        dialogEl.showModal();
      }
    } else if (dialogEl.open) {
      dialogEl.close();
    }
  });

  function handleDialogClose(): void {
    if (open) {
      onClose();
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
  class="roche-modal"
  aria-labelledby={titleId}
  onclose={handleDialogClose}
  onclick={handleBackdropClick}
>
  <div class="roche-modal-head">
    <h2 id={titleId}>{title}</h2>
    <button
      type="button"
      class="btn btn-small btn-ghost js-modal-close"
      aria-label={closeLabel}
      onclick={onClose}
    >
      ×
    </button>
  </div>
  {@render headerExtra?.()}
  <div class={bodyClass ? `roche-modal-body ${bodyClass}` : 'roche-modal-body'}>
    {@render children()}
  </div>
</dialog>
