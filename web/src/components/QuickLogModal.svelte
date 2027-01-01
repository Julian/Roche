<script lang="ts">
  import { modals } from '../lib/stores/modals.svelte';
  import ModalDialog from './ModalDialog.svelte';
  import QuickLogForm from './QuickLogForm.svelte';
  import QuickSaveUrlForm from './QuickSaveUrlForm.svelte';

  interface Props {
    onSaved?: () => void;
  }

  let { onSaved }: Props = $props();
  let errorMsg = $state<string | null>(null);
  let modalRef = $state<ModalDialog | null>(null);
  let mediaFormRef = $state<QuickLogForm | null>(null);
  let urlFormRef = $state<QuickSaveUrlForm | null>(null);
  let mediaDirty = $state(false);
  let urlDirty = $state(false);
  let mediaBusy = $state(false);
  let urlBusy = $state(false);
  let dirty = $derived(mediaDirty || urlDirty);
  let busy = $derived(mediaBusy || urlBusy);

  function handleDiscardClose(): void {
    mediaFormRef?.reset();
    urlFormRef?.reset();
    errorMsg = null;
    modals.closeQuickLog();
  }

  function handleMediaCompleted(): void {
    if (urlDirty) {
      modals.quickLogTab = 'url';
      return;
    }
    modals.closeQuickLog();
  }

  function handleUrlSaved(): void {
    onSaved?.();
    if (mediaDirty) {
      modals.quickLogTab = 'media';
      return;
    }
    modals.closeQuickLog();
  }
</script>

<ModalDialog
  bind:this={modalRef}
  open={modals.quickLogOpen}
  id="roche-quick-log-dialog"
  titleId="roche-ql-title"
  title="Quick Log & Capture"
  closeLabel="Close modal"
  {dirty}
  {busy}
  onOpen={() => {
    errorMsg = null;
  }}
  onClose={handleDiscardClose}
>
  {#snippet headerExtra()}
    <div class="roche-modal-tabs" role="tablist" aria-label="Capture mode">
      <button
        type="button"
        id="roche-ql-tab-media"
        role="tab"
        tabindex={modals.quickLogTab === 'media' ? 0 : -1}
        class="pill"
        class:is-active={modals.quickLogTab === 'media'}
        aria-selected={modals.quickLogTab === 'media'}
        aria-controls="roche-ql-panel-media"
        onclick={() => {
          errorMsg = null;
          modals.quickLogTab = 'media';
        }}
        onkeydown={(e) => {
          if (e.key === 'ArrowRight' || e.key === 'ArrowLeft' || e.key === 'End') {
            e.preventDefault();
            errorMsg = null;
            modals.quickLogTab = 'url';
            document.getElementById('roche-ql-tab-url')?.focus();
          }
        }}
      >
        Log / Queue Media{#if mediaDirty}
          <span aria-hidden="true">•</span><span class="sr-only">(unsaved draft)</span>
        {/if}
      </button>
      <button
        type="button"
        id="roche-ql-tab-url"
        role="tab"
        tabindex={modals.quickLogTab === 'url' ? 0 : -1}
        class="pill"
        class:is-active={modals.quickLogTab === 'url'}
        aria-selected={modals.quickLogTab === 'url'}
        aria-controls="roche-ql-panel-url"
        onclick={() => {
          errorMsg = null;
          modals.quickLogTab = 'url';
        }}
        onkeydown={(e) => {
          if (e.key === 'ArrowLeft' || e.key === 'ArrowRight' || e.key === 'Home') {
            e.preventDefault();
            errorMsg = null;
            modals.quickLogTab = 'media';
            document.getElementById('roche-ql-tab-media')?.focus();
          }
        }}
      >
        Save URL{#if urlDirty}
          <span aria-hidden="true">•</span><span class="sr-only">(unsaved draft)</span>
        {/if}
      </button>
    </div>
  {/snippet}

  {#if errorMsg}
    <div class="notice notice-error" role="alert">{errorMsg}</div>
  {/if}

  <div
    id="roche-ql-panel-media"
    role="tabpanel"
    aria-labelledby="roche-ql-tab-media"
    hidden={modals.quickLogTab !== 'media'}
  >
    <QuickLogForm
      bind:this={mediaFormRef}
      idPrefix="qlm"
      layout="modal"
      rankCheckboxIdSuffix="rank-after"
      rankLabel="Rank immediately after saving"
      prioritizeLabel="Prioritize immediately after saving"
      showIdentifier
      showNotes
      notesLabel="Notes (optional)"
      notesPlaceholder="Thoughts or context…"
      errorMode="callback"
      onError={(msg) => {
        errorMsg = msg;
      }}
      onDirtyChange={(next) => {
        mediaDirty = next;
      }}
      onBusyChange={(next) => {
        mediaBusy = next;
      }}
      onCancel={() => void modalRef?.requestClose()}
      onCompleted={handleMediaCompleted}
      onSaved={() => onSaved?.()}
    />
  </div>

  <div
    id="roche-ql-panel-url"
    role="tabpanel"
    aria-labelledby="roche-ql-tab-url"
    hidden={modals.quickLogTab !== 'url'}
  >
    <QuickSaveUrlForm
      bind:this={urlFormRef}
      variant="modal"
      urlId="qlm-url"
      titleId="qlm-url-title"
      tagsId="qlm-url-tags"
      urlLabel="Article, Paper, or Video URL"
      titlePlaceholder="Auto-detected if blank"
      showTitle
      showTags
      errorMode="callback"
      onError={(msg) => {
        errorMsg = msg;
      }}
      onDirtyChange={(next) => {
        urlDirty = next;
      }}
      onBusyChange={(next) => {
        urlBusy = next;
      }}
      onCancel={() => void modalRef?.requestClose()}
      onSaved={handleUrlSaved}
    />
  </div>
</ModalDialog>
