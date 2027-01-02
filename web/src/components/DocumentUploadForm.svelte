<script lang="ts">
  import { onDestroy, tick } from 'svelte';
  import { apiErrorMessage } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { EntryKind, SaveItemResponse } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    deriveFallbackTitleFromFilename,
    validateUploadDocumentFile,
    type UploadDocFormat,
  } from '../lib/utils/epubReader';
  import { parseCsvList } from '../lib/utils/format';
  import { isUploadDocumentDraftDirty } from '../lib/utils/unsavedChanges';
  import Icons from './Icons.svelte';

  type UploadKindOverride = '' | 'book' | 'paper' | 'article';

  interface Props {
    idPrefix?: string;
    errorMode?: 'toast' | 'callback';
    onError?: (msg: string | null) => void;
    onDirtyChange?: (dirty: boolean) => void;
    onBusyChange?: (busy: boolean) => void;
    onCancel?: () => void;
    onUploaded?: (saved: SaveItemResponse, openInReader: boolean) => void | Promise<void>;
  }

  let {
    idPrefix = 'qlm-upload',
    errorMode = 'callback',
    onError,
    onDirtyChange,
    onBusyChange,
    onCancel,
    onUploaded,
  }: Props = $props();

  let fileInputEl = $state<HTMLInputElement | null>(null);
  let chooseBtnEl = $state<HTMLButtonElement | null>(null);
  let selectedFile = $state<File | null>(null);
  let detectedFormat = $state<UploadDocFormat | null>(null);
  let fileSizeLabel = $state('');
  let dragDepth = 0;
  let dragActive = $state(false);
  let uploadAbort: AbortController | null = null;
  let destroyed = false;

  let title = $state('');
  let tags = $state('');
  let kind = $state<UploadKindOverride>('');
  let addToQueue = $state(true);
  let openAfterUpload = $state(false);
  let submitting = $state(false);

  let titlePlaceholder = $derived(
    selectedFile
      ? deriveFallbackTitleFromFilename(selectedFile.name) || 'Auto-detected from document metadata'
      : 'Auto-detected from EPUB or PDF metadata',
  );
  let autoKindLabel = $derived(
    detectedFormat === 'epub'
      ? 'Auto (Book)'
      : detectedFormat === 'pdf'
        ? 'Auto (Paper)'
        : 'Auto (Book for EPUB, Paper for PDF)',
  );

  $effect(() => {
    onDirtyChange?.(
      isUploadDocumentDraftDirty({
        hasFile: Boolean(selectedFile),
        title,
        tags,
        kind,
      }),
    );
  });

  $effect(() => {
    onBusyChange?.(submitting);
  });

  onDestroy(() => {
    destroyed = true;
    uploadAbort?.abort();
    uploadAbort = null;
  });

  export function reset(): void {
    selectedFile = null;
    detectedFormat = null;
    fileSizeLabel = '';
    dragDepth = 0;
    dragActive = false;
    title = '';
    tags = '';
    kind = '';
    addToQueue = true;
    openAfterUpload = false;
    if (fileInputEl) {
      fileInputEl.value = '';
    }
  }

  function reportError(msg: string | null): void {
    if (errorMode === 'callback') {
      onError?.(msg);
    } else if (msg) {
      toast.show(msg, { isError: true });
    }
  }

  function openFilePicker(): void {
    if (submitting) return;
    fileInputEl?.click();
  }

  function acceptCandidateFile(file: File | null | undefined): void {
    if (!file) return;
    const validation = validateUploadDocumentFile(file);
    if (!validation.ok) {
      const hadSelectedFile = selectedFile !== null;
      selectedFile = null;
      detectedFormat = null;
      fileSizeLabel = '';
      if (fileInputEl) fileInputEl.value = '';
      reportError(validation.error);
      if (hadSelectedFile) {
        void tick().then(() => {
          chooseBtnEl?.focus();
        });
      }
      return;
    }
    reportError(null);
    selectedFile = file;
    detectedFormat = validation.format;
    fileSizeLabel = validation.sizeLabel;
  }

  function clearSelectedFile(): void {
    selectedFile = null;
    detectedFormat = null;
    fileSizeLabel = '';
    if (fileInputEl) fileInputEl.value = '';
    reportError(null);
    void tick().then(() => {
      chooseBtnEl?.focus();
    });
  }

  function handleFileChange(e: Event): void {
    const input = e.currentTarget as HTMLInputElement;
    acceptCandidateFile(input.files?.[0] ?? null);
  }

  function handleDragEnter(e: DragEvent): void {
    e.preventDefault();
    if (submitting) return;
    dragDepth += 1;
    dragActive = true;
  }

  function handleDragOver(e: DragEvent): void {
    e.preventDefault();
    if (e.dataTransfer) {
      e.dataTransfer.dropEffect = submitting ? 'none' : 'copy';
    }
  }

  function handleDragLeave(e: DragEvent): void {
    e.preventDefault();
    dragDepth = Math.max(0, dragDepth - 1);
    if (dragDepth === 0) {
      dragActive = false;
    }
  }

  function handleDrop(e: DragEvent): void {
    e.preventDefault();
    dragDepth = 0;
    dragActive = false;
    if (submitting) return;
    const dropped = e.dataTransfer?.files?.[0] ?? null;
    if (dropped) {
      acceptCandidateFile(dropped);
    }
  }

  async function handleSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!selectedFile) {
      reportError('Please select an EPUB or PDF file to upload.');
      return;
    }
    if (submitting) return;
    submitting = true;
    reportError(null);
    const shouldOpen = openAfterUpload;
    const queueEnabled = addToQueue;
    const abortCtrl = new AbortController();
    uploadAbort = abortCtrl;
    try {
      const parsedTags = parseCsvList(tags);
      const saved = await endpoints.documents.upload(
        selectedFile,
        {
          filename: selectedFile.name,
          title: title.trim() || null,
          kind: (kind || null) as EntryKind | null,
          tags: parsedTags.length > 0 ? parsedTags.join(',') : null,
          want_to_read: queueEnabled,
        },
        { signal: abortCtrl.signal },
      );
      if (destroyed || abortCtrl.signal.aborted) return;
      const cleanTitle = saved.title_plain || saved.title;
      reset();
      const message = saved.was_newly_inserted
        ? `Uploaded “${cleanTitle}”${queueEnabled ? ' to Queue' : ''}`
        : `Already in library — “${cleanTitle}”`;
      toast.show(
        message,
        shouldOpen
          ? {}
          : {
              undoLabel: 'Open in Reader',
              onUndo: () => {
                const isAlreadyViewingSaved =
                  router.route.name === 'reader' && router.route.id === saved.id;
                const returnTo = isAlreadyViewingSaved
                  ? (router.route.query.get('return_to') ?? '/')
                  : router.fullPath;
                router.navigate(
                  `/reader/${encodeURIComponent(saved.id)}?return_to=${encodeURIComponent(returnTo)}`,
                );
              },
            },
      );
      await onUploaded?.(saved, shouldOpen);
    } catch (err) {
      if (destroyed || abortCtrl.signal.aborted) return;
      reportError(apiErrorMessage(err, 'Unable to upload document.'));
    } finally {
      if (uploadAbort === abortCtrl) {
        uploadAbort = null;
      }
      if (!destroyed) {
        submitting = false;
      }
    }
  }
</script>

<form class="rail-form upload-doc-form" onsubmit={handleSubmit}>
  <div class="field">
    <span class="upload-field-label" id={`${idPrefix}-drop-label`}>
      Document file (EPUB or PDF)
    </span>
    <div
      class="upload-dropzone"
      class:is-drag-active={dragActive}
      class:has-file={Boolean(selectedFile)}
      role="group"
      aria-labelledby={`${idPrefix}-drop-label`}
      ondragenter={handleDragEnter}
      ondragover={handleDragOver}
      ondragleave={handleDragLeave}
      ondrop={handleDrop}
    >
      <input
        bind:this={fileInputEl}
        id={`${idPrefix}-file`}
        type="file"
        tabindex="-1"
        aria-hidden="true"
        class="sr-only upload-file-input"
        accept=".epub,.pdf,application/epub+zip,application/pdf"
        disabled={submitting}
        onchange={handleFileChange}
      />

      {#if selectedFile && detectedFormat}
        <div class="upload-selected-file">
          <div class="upload-selected-meta">
            <span class="badge upload-format-badge">{detectedFormat.toUpperCase()}</span>
            <span class="upload-filename" title={selectedFile.name}>{selectedFile.name}</span>
            <span class="upload-filesize">{fileSizeLabel}</span>
          </div>
          <div class="upload-selected-actions">
            <button
              type="button"
              class="btn btn-small btn-ghost"
              disabled={submitting}
              onclick={openFilePicker}
            >
              Change
            </button>
            <button
              type="button"
              class="btn btn-small btn-ghost"
              disabled={submitting}
              onclick={clearSelectedFile}
            >
              Remove
            </button>
          </div>
        </div>
      {:else}
        <button
          bind:this={chooseBtnEl}
          type="button"
          class="upload-dropzone-trigger"
          disabled={submitting}
          onclick={openFilePicker}
        >
          <Icons name="upload" size={18} />
          <span class="upload-dropzone-primary">Choose an EPUB or PDF file, or drag it here</span>
          <span class="upload-dropzone-hint">DRM-free EPUB up to 100 MiB · PDF up to 50 MiB</span>
        </button>
      {/if}
    </div>
  </div>

  <div class="field">
    <label for={`${idPrefix}-title`}>Title (optional)</label>
    <input
      id={`${idPrefix}-title`}
      type="text"
      placeholder={titlePlaceholder}
      disabled={submitting}
      bind:value={title}
    />
  </div>

  <div class="upload-meta-row">
    <div class="field">
      <label for={`${idPrefix}-kind`}>Catalog Type</label>
      <select id={`${idPrefix}-kind`} disabled={submitting} bind:value={kind}>
        <option value="">{autoKindLabel}</option>
        <option value="book">Book</option>
        <option value="paper">Paper</option>
        <option value="article">Article</option>
      </select>
    </div>

    <div class="field">
      <label for={`${idPrefix}-tags`}>Tags (optional)</label>
      <input
        id={`${idPrefix}-tags`}
        type="text"
        placeholder="fiction, classics"
        disabled={submitting}
        bind:value={tags}
      />
    </div>
  </div>

  <div class="upload-checkbox-group">
    <label class="upload-checkbox">
      <input type="checkbox" disabled={submitting} bind:checked={addToQueue} />
      <span>Add to Queue</span>
    </label>
    <label class="upload-checkbox">
      <input type="checkbox" disabled={submitting} bind:checked={openAfterUpload} />
      <span>Open in Reader after upload</span>
    </label>
  </div>

  {#if submitting}
    <p class="upload-busy-status" role="status">Uploading and indexing document…</p>
  {/if}

  {#if onCancel}
    <div class="roche-modal-actions">
      <button
        type="button"
        class="btn btn-ghost js-modal-close"
        disabled={submitting}
        onclick={onCancel}
      >
        Cancel
      </button>
      <button type="submit" class="btn btn-primary" disabled={submitting || !selectedFile}>
        {submitting ? 'Uploading…' : 'Upload Document'}
      </button>
    </div>
  {:else}
    <button type="submit" class="btn btn-primary btn-small" disabled={submitting || !selectedFile}>
      {submitting ? 'Uploading…' : 'Upload Document'}
    </button>
  {/if}
</form>

<style>
  .upload-field-label {
    display: block;
    font-size: 0.8rem;
    font-weight: 600;
    color: var(--ink-soft);
    margin-bottom: 0.35rem;
  }

  .upload-dropzone {
    position: relative;
    border: 1.5px dashed var(--control-border);
    border-radius: 2px;
    background: var(--paper-deep);
    transition:
      border-color 120ms ease,
      background-color 120ms ease;
  }

  .upload-dropzone.is-drag-active {
    border-color: var(--accent);
    background: var(--paper);
  }

  .upload-dropzone-trigger {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 0.35rem;
    width: 100%;
    padding: 1.3rem 1rem;
    border: 0;
    background: transparent;
    text-align: center;
    color: var(--ink);
    font: inherit;
    cursor: pointer;
    margin: 0;
  }

  .upload-dropzone-trigger:disabled {
    opacity: 0.6;
    cursor: not-allowed;
  }

  .upload-dropzone-primary {
    font-size: 0.9rem;
    font-weight: 500;
  }

  .upload-dropzone-hint {
    font-size: 0.78rem;
    color: var(--ink-soft);
  }

  .upload-selected-file {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 0.75rem;
    padding: 0.8rem 0.9rem;
  }

  .upload-selected-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    min-width: 0;
    flex: 1 1 12rem;
  }

  .upload-format-badge {
    font-family: var(--mono);
    font-size: 0.72rem;
    letter-spacing: 0.06em;
  }

  .upload-filename {
    font-size: 0.88rem;
    font-weight: 500;
    color: var(--ink);
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    max-width: min(18rem, 100%);
  }

  .upload-filesize {
    font-family: var(--mono);
    font-size: 0.76rem;
    color: var(--ink-faint);
    white-space: nowrap;
  }

  .upload-selected-actions {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }

  .upload-meta-row {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 0.75rem;
  }

  .upload-checkbox-group {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem 1.25rem;
    margin: 0.25rem 0 0.5rem;
  }

  .upload-checkbox {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    font-size: 0.86rem;
    color: var(--ink);
    cursor: pointer;
    margin: 0;
  }

  .upload-busy-status {
    margin: 0.35rem 0 0.5rem;
    font-size: 0.82rem;
    color: var(--ink-soft);
  }

  @media (max-width: 520px) {
    .upload-meta-row {
      grid-template-columns: 1fr;
    }
  }
</style>
