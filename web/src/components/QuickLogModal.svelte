<script lang="ts">
  import { tick } from 'svelte';
  import type { SaveItemResponse } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { modals, type QuickLogTab } from '../lib/stores/modals.svelte';
  import DocumentUploadForm from './DocumentUploadForm.svelte';
  import ModalDialog from './ModalDialog.svelte';
  import QuickLogForm from './QuickLogForm.svelte';
  import QuickSaveUrlForm from './QuickSaveUrlForm.svelte';

  interface Props {
    onSaved?: () => void;
  }

  const TAB_ORDER: readonly QuickLogTab[] = ['media', 'url', 'upload'];

  let { onSaved }: Props = $props();
  let errorMsg = $state<string | null>(null);
  let modalRef = $state<ModalDialog | null>(null);
  let mediaFormRef = $state<QuickLogForm | null>(null);
  let urlFormRef = $state<QuickSaveUrlForm | null>(null);
  let uploadFormRef = $state<DocumentUploadForm | null>(null);
  let mediaDirty = $state(false);
  let urlDirty = $state(false);
  let uploadDirty = $state(false);
  let mediaBusy = $state(false);
  let urlBusy = $state(false);
  let uploadBusy = $state(false);
  let dirty = $derived(mediaDirty || urlDirty || uploadDirty);
  let busy = $derived(mediaBusy || urlBusy || uploadBusy);

  function selectTab(tab: QuickLogTab, focus = false): void {
    errorMsg = null;
    modals.quickLogTab = tab;
    if (focus) {
      document.getElementById(`roche-ql-tab-${tab}`)?.focus();
    }
  }

  function handleTabKeyDown(e: KeyboardEvent, current: QuickLogTab): void {
    const idx = TAB_ORDER.indexOf(current);
    if (e.key === 'ArrowRight') {
      e.preventDefault();
      selectTab(TAB_ORDER[(idx + 1) % TAB_ORDER.length]!, true);
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault();
      selectTab(TAB_ORDER[(idx - 1 + TAB_ORDER.length) % TAB_ORDER.length]!, true);
    } else if (e.key === 'Home') {
      e.preventDefault();
      selectTab(TAB_ORDER[0]!, true);
    } else if (e.key === 'End') {
      e.preventDefault();
      selectTab(TAB_ORDER[TAB_ORDER.length - 1]!, true);
    }
  }

  function handleDiscardClose(): void {
    mediaFormRef?.reset();
    urlFormRef?.reset();
    uploadFormRef?.reset();
    errorMsg = null;
    modals.closeQuickLog();
  }

  function handleMediaCompleted(): void {
    if (urlDirty) {
      selectTab('url');
      return;
    }
    if (uploadDirty) {
      selectTab('upload');
      return;
    }
    modals.closeQuickLog();
  }

  function handleUrlSaved(): void {
    onSaved?.();
    if (mediaDirty) {
      selectTab('media');
      return;
    }
    if (uploadDirty) {
      selectTab('upload');
      return;
    }
    modals.closeQuickLog();
  }

  async function handleDocumentUploaded(
    saved: SaveItemResponse,
    openInReader: boolean,
  ): Promise<void> {
    onSaved?.();
    if (openInReader) {
      if (mediaDirty || urlDirty) {
        const confirmed = await confirmDialog.ask({
          title: 'Discard unsaved changes?',
          message:
            'Your document was uploaded. Opening it in the Reader will discard unsaved drafts in the other capture tabs.',
          confirmLabel: 'Discard & Open',
          cancelLabel: 'Keep Editing',
          destructive: true,
        });
        await tick();
        if (!confirmed) {
          selectTab(mediaDirty ? 'media' : 'url', true);
          return;
        }
      }
      const isAlreadyViewingSaved = router.route.name === 'reader' && router.route.id === saved.id;
      const returnTo = isAlreadyViewingSaved
        ? (router.route.query.get('return_to') ?? '/')
        : router.fullPath;
      mediaFormRef?.reset();
      urlFormRef?.reset();
      errorMsg = null;
      modals.closeQuickLog();
      router.navigate(
        `/reader/${encodeURIComponent(saved.id)}?return_to=${encodeURIComponent(returnTo)}`,
      );
      return;
    }
    if (mediaDirty) {
      selectTab('media');
      return;
    }
    if (urlDirty) {
      selectTab('url');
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
        onclick={() => selectTab('media')}
        onkeydown={(e) => handleTabKeyDown(e, 'media')}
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
        onclick={() => selectTab('url')}
        onkeydown={(e) => handleTabKeyDown(e, 'url')}
      >
        Save URL{#if urlDirty}
          <span aria-hidden="true">•</span><span class="sr-only">(unsaved draft)</span>
        {/if}
      </button>
      <button
        type="button"
        id="roche-ql-tab-upload"
        role="tab"
        tabindex={modals.quickLogTab === 'upload' ? 0 : -1}
        class="pill"
        class:is-active={modals.quickLogTab === 'upload'}
        aria-selected={modals.quickLogTab === 'upload'}
        aria-controls="roche-ql-panel-upload"
        onclick={() => selectTab('upload')}
        onkeydown={(e) => handleTabKeyDown(e, 'upload')}
      >
        Upload EPUB / PDF{#if uploadDirty}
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

  <div
    id="roche-ql-panel-upload"
    role="tabpanel"
    aria-labelledby="roche-ql-tab-upload"
    hidden={modals.quickLogTab !== 'upload'}
  >
    <DocumentUploadForm
      bind:this={uploadFormRef}
      idPrefix="qlm-upload"
      errorMode="callback"
      onError={(msg) => {
        errorMsg = msg;
      }}
      onDirtyChange={(next) => {
        uploadDirty = next;
      }}
      onBusyChange={(next) => {
        uploadBusy = next;
      }}
      onCancel={() => void modalRef?.requestClose()}
      onUploaded={handleDocumentUploaded}
    />
  </div>
</ModalDialog>
