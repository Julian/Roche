<script lang="ts">
  import { endpoints } from '../../lib/api/endpoints';
  import type { PdfMode } from '../../lib/api/types';

  interface Props {
    pdfMediaId: string;
    pdfMode: PdfMode | null;
    onSwitchMode: (mode: PdfMode) => void | Promise<void>;
  }

  let { pdfMediaId, pdfMode, onSwitchMode }: Props = $props();

  const PDF_VIEW_MODES: ReadonlyArray<{ mode: PdfMode; label: string }> = [
    { mode: 'extracted', label: 'Extracted' },
    { mode: 'split', label: 'Split' },
    { mode: 'pdf', label: 'PDF' },
  ];
</script>

<div class="reader-pdf-toolbar">
  <div class="view-mode-switch" role="group" aria-label="PDF view mode">
    {#each PDF_VIEW_MODES as opt (opt.mode)}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        class:is-active={pdfMode === opt.mode}
        aria-pressed={pdfMode === opt.mode}
        onclick={() => void onSwitchMode(opt.mode)}
      >
        {opt.label}
      </button>
    {/each}
  </div>
  <a
    href={endpoints.media.url(pdfMediaId)}
    target="_blank"
    rel="noopener noreferrer"
    data-native-nav="1"
  >
    Open PDF ↗
  </a>
</div>

<style>
  .reader-pdf-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.55rem 1rem;
    margin: 0 0 1.25rem;
    padding-bottom: 0.7rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .view-mode-switch {
    display: inline-flex;
    gap: 0.3rem;
  }

  .view-mode-switch button.is-active {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }
</style>
