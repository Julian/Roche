<script lang="ts">
  import { onDestroy, tick } from 'svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import ModalDialog from './ModalDialog.svelte';

  let cancelBtnEl = $state<HTMLButtonElement | null>(null);
  let confirmBtnEl = $state<HTMLButtonElement | null>(null);

  $effect(() => {
    const currentOptions = confirmDialog.options;
    if (confirmDialog.open && currentOptions) {
      void tick().then(() => {
        if (!confirmDialog.open || confirmDialog.options !== currentOptions) return;
        if (currentOptions.destructive) {
          cancelBtnEl?.focus();
        } else {
          confirmBtnEl?.focus();
        }
      });
    }
  });

  onDestroy(() => {
    confirmDialog.reset();
  });
</script>

<ModalDialog
  open={confirmDialog.open}
  id="roche-confirm-dialog"
  titleId="roche-confirm-title"
  describedBy="roche-confirm-message"
  title={confirmDialog.options?.title ?? 'Confirm'}
  closeLabel="Cancel confirmation"
  dialogClass="roche-confirm-modal"
  returnFocusEl={confirmDialog.options?.triggerEl ?? null}
  fallbackFocusEl={confirmDialog.options?.fallbackFocusEl ?? null}
  onClose={() => confirmDialog.cancel()}
>
  <p id="roche-confirm-message" class="confirm-message">
    {confirmDialog.options?.message ?? ''}
  </p>

  <div class="roche-modal-actions">
    <button
      bind:this={cancelBtnEl}
      type="button"
      class="btn btn-ghost"
      onclick={() => confirmDialog.cancel()}
    >
      {confirmDialog.options?.cancelLabel ?? 'Cancel'}
    </button>
    <button
      bind:this={confirmBtnEl}
      type="button"
      class={confirmDialog.options?.destructive ? 'btn btn-danger' : 'btn btn-primary'}
      onclick={() => confirmDialog.accept()}
    >
      {confirmDialog.options?.confirmLabel ?? 'Confirm'}
    </button>
  </div>
</ModalDialog>

<style>
  :global(.roche-confirm-modal) {
    width: min(26rem, calc(100vw - 1.5rem));
  }

  .confirm-message {
    margin: 0 0 1rem;
    font-size: 0.94rem;
    line-height: 1.5;
    color: var(--ink-soft);
    overflow-wrap: anywhere;
  }
</style>
