<script lang="ts">
  import { endpoints } from '../lib/api/endpoints';
  import type { AntennaPodImportReport } from '../lib/api/types';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    ANTENNAPOD_HEADER_PROBE_BYTES,
    formatAntennaPodImportSummary,
    formatBackupFileSize,
    hasAntennaPodImportChanges,
    MAX_ANTENNAPOD_DB_BYTES,
    validateAntennaPodFileHeader,
  } from '../lib/utils/antennapodImport';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';

  interface Props {
    onImported: (
      report: AntennaPodImportReport,
      opts: { background: boolean },
    ) => void | Promise<void>;
  }

  let { onImported }: Props = $props();

  const previewFetch = createRouteFetch({
    fallbackError: 'Unable to preview AntennaPod backup.',
  });
  const importFetch = createRouteFetch({
    fallbackError: 'AntennaPod import failed.',
  });

  let fileInputEl = $state<HTMLInputElement | null>(null);
  let selectedFile = $state<File | null>(null);
  let preview = $state<AntennaPodImportReport | null>(null);
  let previewBusy = $derived(previewFetch.loading);
  let importBusy = $derived(importFetch.loading);
  let errorMsg = $state<string | null>(null);
  let lastSuccessMsg = $state<string | null>(null);
  let liveAnnouncement = $state('');
  let backgroundRefresh = $state(true);

  let previewHasChanges = $derived(preview ? hasAntennaPodImportChanges(preview) : false);
  let isAlreadyUpToDate = $derived(
    Boolean(preview && !previewHasChanges && preview.feeds_matched > 0),
  );
  let isEmptyBackup = $derived(
    Boolean(preview && !previewHasChanges && preview.feeds_matched === 0),
  );
  let primaryActionLabel = $derived.by(() => {
    if (importBusy) return 'Importing…';
    if (previewHasChanges) return 'Import Backup';
    if (isAlreadyUpToDate) return 'Already Up to Date';
    return 'Nothing to Import';
  });

  function resetFileInput(): void {
    if (fileInputEl) {
      fileInputEl.value = '';
    }
  }

  function handleCancel(): void {
    if (importBusy) return;
    previewFetch.reset();
    selectedFile = null;
    preview = null;
    errorMsg = null;
    liveAnnouncement = '';
    resetFileInput();
  }

  type PreviewResult =
    | { ok: true; report: AntennaPodImportReport }
    | { ok: false; error: string };

  async function handleFileChange(e: Event & { currentTarget: HTMLInputElement }): Promise<void> {
    const input = e.currentTarget;
    const file = input.files?.[0] ?? null;

    previewFetch.reset();
    errorMsg = null;
    lastSuccessMsg = null;
    liveAnnouncement = '';
    preview = null;

    if (!file) {
      selectedFile = null;
      return;
    }

    // Fast size check before slicing bytes
    if (file.size <= 0 || file.size > MAX_ANTENNAPOD_DB_BYTES) {
      const sizeErr = validateAntennaPodFileHeader(new Uint8Array(0), file.size);
      if (sizeErr) {
        errorMsg = sizeErr;
        selectedFile = null;
        resetFileInput();
        return;
      }
    }

    selectedFile = file;

    await previewFetch.run<PreviewResult | null>(
      async (signal) => {
        let headerBytes: Uint8Array;
        try {
          const headerBuf = await file.slice(0, ANTENNAPOD_HEADER_PROBE_BYTES).arrayBuffer();
          if (signal.aborted) return null;
          headerBytes = new Uint8Array(headerBuf);
        } catch {
          return { ok: false, error: 'Could not read the selected file.' };
        }

        const validationError = validateAntennaPodFileHeader(headerBytes, file.size);
        if (validationError) {
          return { ok: false, error: validationError };
        }

        liveAnnouncement = `Inspecting ${file.name}…`;
        const report = await endpoints.feeds.importAntennaPod(file, {
          dryRun: true,
          background: false,
          signal,
        });
        return { ok: true, report };
      },
      {
        onSuccess: (result) => {
          if (!result) return;
          if (!result.ok) {
            errorMsg = result.error;
            selectedFile = null;
            resetFileInput();
            return;
          }
          preview = result.report;
          backgroundRefresh = result.report.feeds_created > 0;
          liveAnnouncement = formatAntennaPodImportSummary(result.report);
        },
        onError: (_err, msg) => {
          errorMsg = msg;
          liveAnnouncement = '';
          selectedFile = null;
          resetFileInput();
          return false;
        },
      },
    );
  }

  async function handleConfirmImport(): Promise<void> {
    if (!selectedFile || !preview || !previewHasChanges || previewBusy || importBusy) return;
    const file = selectedFile;
    const shouldBackground = preview.feeds_created > 0 && backgroundRefresh;
    errorMsg = null;
    liveAnnouncement = `Importing ${file.name}…`;

    await importFetch.run(
      (signal) =>
        endpoints.feeds.importAntennaPod(file, {
          dryRun: false,
          background: shouldBackground,
          signal,
        }),
      {
        onSuccess: async (report) => {
          const summary = formatAntennaPodImportSummary(report);
          selectedFile = null;
          preview = null;
          resetFileInput();
          lastSuccessMsg = summary;
          liveAnnouncement = summary;
          toast.show(summary);
          await onImported(report, { background: shouldBackground });
        },
        onError: (_err, msg) => {
          errorMsg = msg;
          liveAnnouncement = '';
          toast.show(msg, { isError: true });
          return false;
        },
      },
    );
  }
</script>

<section class="rail-block rail-card" aria-labelledby="ap-import-heading">
  <h3 id="ap-import-heading" class="mt-0">AntennaPod Backup</h3>
  <p id="antennapod-db-hint" class="ap-intro">
    Import subscriptions, per-podcast settings, listening history, chapters, favorites, and Up Next
    queue from an AntennaPod <code>.db</code> backup. Export in AntennaPod via Settings →
    Import/Export → Database Export.
  </p>

  <p class="sr-only" role="status" aria-live="polite">{liveAnnouncement}</p>

  <div class="rail-form">
    <div class="field">
      <label for="antennapod-db-file">Choose .db backup</label>
      <input
        bind:this={fileInputEl}
        id="antennapod-db-file"
        type="file"
        accept=".db,.sqlite,.sqlite3,application/x-sqlite3,application/vnd.sqlite3,application/octet-stream"
        disabled={importBusy}
        aria-invalid={Boolean(errorMsg)}
        aria-describedby={errorMsg ? 'antennapod-db-hint antennapod-db-error' : 'antennapod-db-hint'}
        onchange={(e) => void handleFileChange(e)}
      />
    </div>

    {#if errorMsg}
      <div id="antennapod-db-error" class="notice notice-error ap-notice" role="alert">
        {errorMsg}
      </div>
    {/if}

    {#if lastSuccessMsg && !preview && !previewBusy && !errorMsg}
      <div class="notice ap-notice">{lastSuccessMsg}</div>
    {/if}

    {#if previewBusy && selectedFile}
      <div class="ap-loading">
        <span class="ap-loading-text">
          Inspecting {selectedFile.name} ({formatBackupFileSize(selectedFile.size)})…
        </span>
        <button type="button" class="btn btn-ghost btn-small" onclick={handleCancel}>
          Cancel
        </button>
      </div>
    {/if}

    {#if preview && selectedFile && !previewBusy}
      <div class="ap-preview">
        <div class="ap-preview-head">
          <span class="ap-preview-title">Preview Import</span>
          <span class="ap-file-meta">
            {selectedFile.name} · {formatBackupFileSize(selectedFile.size)}
          </span>
        </div>

        <dl class="ap-preview-stats">
          <div class="ap-stat-row">
            <dt>Feeds</dt>
            <dd>
              <strong>{preview.feeds_created}</strong> new ·
              <strong>{preview.feeds_matched}</strong> matched{#if preview.feeds_updated > 0}
                ({preview.feeds_updated} updated){/if}{#if preview.feeds_skipped > 0}
                · {preview.feeds_skipped} skipped{/if}
            </dd>
          </div>
          <div class="ap-stat-row">
            <dt>Episodes</dt>
            <dd>
              <strong>{preview.episodes_created}</strong> new ·
              <strong>{preview.episodes_updated}</strong> updated{#if preview.episodes_skipped > 0}
                · {preview.episodes_skipped} skipped{/if}
            </dd>
          </div>
          <div class="ap-stat-row">
            <dt>Listening</dt>
            <dd>
              <strong>{preview.finished_logged}</strong> finished ·
              <strong>{preview.favorites_added}</strong> starred ·
              <strong>{preview.chapters_imported}</strong>
              {preview.chapters_imported === 1 ? 'chapter' : 'chapters'}
            </dd>
          </div>
          <div class="ap-stat-row">
            <dt>Up Next</dt>
            <dd>
              <strong>{preview.queue_items_restored}</strong>
              {preview.queue_items_restored === 1 ? 'queued episode' : 'queued episodes'}
            </dd>
          </div>
        </dl>

        {#if isAlreadyUpToDate}
          <p class="ap-hint ap-unchanged">
            Everything in this backup is already up to date in Roche.
          </p>
        {:else if isEmptyBackup}
          <p class="ap-hint ap-unchanged">
            No podcasts or episodes were found in this backup.
          </p>
        {/if}

        {#if preview.warning_count > 0}
          <details class="ap-warnings-details">
            <summary>
              Warnings ({preview.warning_count})
            </summary>
            {#if preview.warnings.length > 0}
              <ul class="ap-warnings-list">
                {#each preview.warnings as warning, idx (idx)}
                  <li>{warning}</li>
                {/each}
              </ul>
            {/if}
            {#if preview.warnings.length < preview.warning_count}
              <p class="ap-hint">
                Showing first {preview.warnings.length} of {preview.warning_count} warnings.
              </p>
            {/if}
          </details>
        {/if}

        {#if previewHasChanges}
          <p class="ap-hint">
            Safe to re-import: Roche feed settings, Up Next order, un-starred/removed items,
            unfinished status, and forward progress are preserved.
          </p>
        {/if}

        {#if previewHasChanges && preview.feeds_created > 0}
          <div class="field field-check">
            <input
              id="ap-bg-refresh"
              type="checkbox"
              bind:checked={backgroundRefresh}
              disabled={importBusy}
            />
            <label for="ap-bg-refresh">Refresh newly imported feeds in background</label>
          </div>
        {/if}

        <div class="ap-actions">
          <button
            type="button"
            class="btn btn-primary btn-small"
            disabled={importBusy || previewBusy || !previewHasChanges}
            aria-busy={importBusy}
            onclick={() => void handleConfirmImport()}
          >
            {primaryActionLabel}
          </button>
          <button
            type="button"
            class="btn btn-ghost btn-small"
            disabled={importBusy}
            onclick={handleCancel}
          >
            {previewHasChanges ? 'Cancel' : 'Close'}
          </button>
        </div>
      </div>
    {/if}
  </div>
</section>

<style>
  .ap-intro {
    margin: 0 0 0.65rem;
    font-size: 0.82rem;
    line-height: 1.45;
    color: var(--ink-soft);
  }

  .ap-intro code {
    font-family: var(--mono);
    font-size: 0.78rem;
  }

  .ap-notice {
    margin: 0.2rem 0 0;
    padding: 0.5rem 0.7rem;
    font-size: 0.82rem;
    line-height: 1.4;
  }

  .ap-loading {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    flex-wrap: wrap;
    padding: 0.55rem 0.7rem;
    background: var(--paper);
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-size: 0.82rem;
    color: var(--ink-soft);
  }

  .ap-loading-text {
    overflow-wrap: anywhere;
  }

  .ap-preview {
    display: flex;
    flex-direction: column;
    gap: 0.6rem;
    padding: 0.75rem 0.8rem;
    background: var(--paper);
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .ap-preview-head {
    display: flex;
    flex-direction: column;
    gap: 0.15rem;
    padding-bottom: 0.45rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .ap-preview-title {
    font-size: 0.75rem;
    font-weight: 600;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--ink);
  }

  .ap-file-meta {
    font-size: 0.78rem;
    color: var(--ink-soft);
    overflow-wrap: anywhere;
  }

  .ap-preview-stats {
    margin: 0;
    display: flex;
    flex-direction: column;
    gap: 0.35rem;
    font-size: 0.82rem;
  }

  .ap-stat-row {
    display: grid;
    grid-template-columns: 4.9rem 1fr;
    gap: 0.45rem;
    align-items: baseline;
  }

  .ap-stat-row dt {
    font-size: 0.72rem;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--ink-soft);
  }

  .ap-stat-row dd {
    margin: 0;
    color: var(--ink);
    line-height: 1.38;
  }

  .ap-hint {
    margin: 0;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ink-soft);
  }

  .ap-unchanged {
    color: var(--ink);
    font-style: italic;
  }

  .ap-warnings-details {
    border-top: 1px solid var(--rule-soft);
    padding-top: 0.45rem;
  }

  .ap-warnings-details > summary {
    cursor: pointer;
    font-size: 0.76rem;
    font-weight: 600;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--accent);
    user-select: none;
  }

  .ap-warnings-list {
    margin: 0.4rem 0 0.25rem;
    padding-left: 1.15rem;
    max-height: 10rem;
    overflow-y: auto;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ink-soft);
  }

  .ap-warnings-list li + li {
    margin-top: 0.2rem;
  }

  .ap-actions {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    flex-wrap: wrap;
    padding-top: 0.15rem;
  }

  @media (pointer: coarse) {
    .ap-warnings-details > summary {
      padding-block: 0.65rem;
      line-height: 1.5;
    }

    .ap-preview .field-check {
      min-height: 44px;
    }

    .ap-actions .btn,
    .ap-loading .btn {
      min-height: 44px;
    }
  }
</style>
