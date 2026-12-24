<script lang="ts">
  import { onDestroy, tick } from 'svelte';
  import {
    confirmDialog,
    matchesTypedConfirmation,
    normalizeTypedConfirmation,
  } from '../lib/stores/confirm.svelte';
  import ModalDialog from './ModalDialog.svelte';

  let cancelBtnEl = $state<HTMLButtonElement | null>(null);
  let confirmBtnEl = $state<HTMLButtonElement | null>(null);
  let typedInputEl = $state<HTMLInputElement | null>(null);
  let typedValue = $state('');

  let requiredText = $derived(confirmDialog.options?.requireTypedText?.trim() ?? '');
  let hasTypedRequirement = $derived(normalizeTypedConfirmation(requiredText).length > 0);
  let canConfirm = $derived(
    !hasTypedRequirement || matchesTypedConfirmation(typedValue, requiredText),
  );

  $effect(() => {
    void confirmDialog.options;
    void confirmDialog.open;
    typedValue = '';
  });

  $effect(() => {
    const currentOptions = confirmDialog.options;
    if (confirmDialog.open && currentOptions) {
      void tick().then(() => {
        if (!confirmDialog.open || confirmDialog.options !== currentOptions) return;
        if (normalizeTypedConfirmation(currentOptions.requireTypedText ?? '').length > 0) {
          typedInputEl?.focus();
        } else if (currentOptions.destructive) {
          cancelBtnEl?.focus();
        } else {
          confirmBtnEl?.focus();
        }
      });
    }
  });

  function handleSubmit(e: SubmitEvent): void {
    e.preventDefault();
    if (!canConfirm) return;
    confirmDialog.accept();
  }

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
  <form class="confirm-form" onsubmit={handleSubmit}>
    <p id="roche-confirm-message" class="confirm-message">
      {confirmDialog.options?.message ?? ''}
    </p>

    {#if hasTypedRequirement}
      <div class="field confirm-typed-field">
        <label for="roche-confirm-typed-input">
          {confirmDialog.options?.requireTypedLabel ?? `Type ${requiredText} to confirm`}
        </label>
        <input
          bind:this={typedInputEl}
          id="roche-confirm-typed-input"
          type="text"
          inputmode={confirmDialog.options?.requireTypedInputMode ?? 'text'}
          autocomplete="off"
          spellcheck={false}
          placeholder={requiredText}
          bind:value={typedValue}
        />
      </div>
    {/if}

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
        type="submit"
        class={confirmDialog.options?.destructive ? 'btn btn-danger' : 'btn btn-primary'}
        disabled={!canConfirm}
      >
        {confirmDialog.options?.confirmLabel ?? 'Confirm'}
      </button>
    </div>
  </form>
</ModalDialog>

<style>
  :global(.roche-confirm-modal) {
    width: min(26rem, calc(100vw - 1.5rem));
  }

  .confirm-form {
    margin: 0;
  }

  .confirm-message {
    margin: 0 0 1rem;
    font-size: 0.94rem;
    line-height: 1.5;
    color: var(--ink-soft);
    overflow-wrap: anywhere;
  }

  .confirm-typed-field {
    margin-bottom: 1rem;
  }

  .confirm-typed-field label {
    text-transform: none;
    letter-spacing: 0;
    font-size: 0.86rem;
    font-weight: 600;
    color: var(--ink);
  }

  .confirm-typed-field input {
    width: 100%;
    font-family: var(--mono);
    font-variant-numeric: tabular-nums;
  }
</style>
