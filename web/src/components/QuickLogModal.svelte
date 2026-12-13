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
</script>

<ModalDialog
  open={modals.quickLogOpen}
  id="roche-quick-log-dialog"
  titleId="roche-ql-title"
  title="Quick Log & Capture"
  closeLabel="Close modal"
  onOpen={() => {
    errorMsg = null;
  }}
  onClose={() => modals.closeQuickLog()}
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
        Log / Queue Media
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
        Save URL
      </button>
    </div>
  {/snippet}

  {#if errorMsg}
    <div class="notice notice-error" role="alert">{errorMsg}</div>
  {/if}

  {#if modals.quickLogTab === 'media'}
    <div id="roche-ql-panel-media" role="tabpanel" aria-labelledby="roche-ql-tab-media">
      <QuickLogForm
        idPrefix="qlm"
        layout="modal"
        rankCheckboxIdSuffix="rank-after"
        rankLabel="Rank immediately after saving"
        showIdentifier
        showNotes
        notesLabel="Notes (optional)"
        notesPlaceholder="Thoughts or context…"
        errorMode="callback"
        onError={(msg) => {
          errorMsg = msg;
        }}
        onCancel={() => modals.closeQuickLog()}
        onCompleted={() => modals.closeQuickLog()}
        onSaved={() => onSaved?.()}
      />
    </div>
  {:else}
    <div id="roche-ql-panel-url" role="tabpanel" aria-labelledby="roche-ql-tab-url">
      <QuickSaveUrlForm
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
        onCancel={() => modals.closeQuickLog()}
        onSaved={() => {
          modals.closeQuickLog();
          onSaved?.();
        }}
      />
    </div>
  {/if}
</ModalDialog>
