<script lang="ts">
  import {
    MAX_GRID_COLUMNS,
    MIN_GRID_COLUMNS,
    type ViewMode,
  } from '../lib/utils/viewMode';
  import Icons, { type IconName } from './Icons.svelte';

  const MODE_OPTIONS: ReadonlyArray<{ value: ViewMode; label: string; icon: IconName }> = [
    { value: 'list', label: 'List', icon: 'list_view' },
    { value: 'grid', label: 'Grid', icon: 'grid_view' },
  ];

  interface Props {
    mode: ViewMode;
    showLabels: boolean;
    columns: number;
    maxColumns?: number;
    onModeChange: (next: ViewMode) => void;
    onShowLabelsChange: (next: boolean) => void;
    onColumnsChange: (next: number) => void;
    ariaLabel?: string;
  }

  let {
    mode,
    showLabels,
    columns,
    maxColumns = MAX_GRID_COLUMNS,
    onModeChange,
    onShowLabelsChange,
    onColumnsChange,
    ariaLabel,
  }: Props = $props();

  let effectiveMax = $derived(
    Math.max(MIN_GRID_COLUMNS, Math.min(MAX_GRID_COLUMNS, Math.round(maxColumns))),
  );
  let displayColumns = $derived(Math.max(MIN_GRID_COLUMNS, Math.min(effectiveMax, columns)));
  let columnUnit = $derived(displayColumns === 1 ? 'column' : 'columns');
  let scopePrefix = $derived(
    ariaLabel ? ariaLabel.replace(/\s*view mode\s*$/i, '').trim() : '',
  );
  let stepperGroupLabel = $derived(
    scopePrefix ? `${scopePrefix} grid columns` : 'Grid columns',
  );
  let labelsButtonAriaLabel = $derived(
    scopePrefix ? `Labels for ${scopePrefix}` : undefined,
  );
  let liveAnnouncement = $state('');

  $effect(() => {
    if (mode !== 'grid') {
      liveAnnouncement = '';
    }
  });

  function stepColumns(delta: number): void {
    const next = Math.max(MIN_GRID_COLUMNS, Math.min(effectiveMax, displayColumns + delta));
    if (next === displayColumns) return;
    liveAnnouncement = `${next} ${next === 1 ? 'column' : 'columns'} per row`;
    onColumnsChange(next);
  }
</script>

<div class="view-mode-controls">
  <div
    class="segmented-switch view-mode-switch"
    role="group"
    aria-label={ariaLabel ?? 'View mode'}
    data-view-mode={mode}
  >
    {#each MODE_OPTIONS as opt (opt.value)}
      <button
        type="button"
        class="segmented-btn view-mode-btn"
        class:is-active={mode === opt.value}
        aria-pressed={mode === opt.value}
        data-view-option={opt.value}
        onclick={() => {
          if (mode !== opt.value) onModeChange(opt.value);
        }}
      >
        <Icons name={opt.icon} size={14} />
        <span>{opt.label}</span>
      </button>
    {/each}
  </div>
  {#if mode === 'grid'}
    <div
      class="segmented-switch grid-columns-stepper"
      role="group"
      aria-label={stepperGroupLabel}
      data-grid-columns-control={displayColumns}
    >
      <button
        type="button"
        class="segmented-btn grid-stepper-btn"
        aria-label="Fewer columns"
        title="Fewer columns"
        data-grid-cols-dec
        disabled={displayColumns <= MIN_GRID_COLUMNS}
        onclick={() => stepColumns(-1)}
      >
        −
      </button>
      <span
        class="grid-stepper-value"
        title={`${displayColumns} ${columnUnit} per row`}
        data-grid-cols-value
      >
        {displayColumns}
      </span>
      <button
        type="button"
        class="segmented-btn grid-stepper-btn"
        aria-label="More columns"
        title="More columns"
        data-grid-cols-inc
        disabled={displayColumns >= effectiveMax}
        onclick={() => stepColumns(1)}
      >
        +
      </button>
      <span class="sr-only" role="status" aria-live="polite" aria-atomic="true">
        {liveAnnouncement}
      </span>
    </div>

    <div class="segmented-switch grid-labels-wrap">
      <button
        type="button"
        class="segmented-btn grid-labels-btn"
        class:is-active={showLabels}
        aria-pressed={showLabels}
        aria-label={labelsButtonAriaLabel}
        title={showLabels ? 'Hide cover labels' : 'Show cover labels'}
        data-grid-labels-toggle={showLabels ? 'on' : 'off'}
        onclick={() => onShowLabelsChange(!showLabels)}
      >
        Labels
      </button>
    </div>
  {/if}
</div>

<style>
  .grid-stepper-btn {
    min-width: 26px;
    padding: 0.24rem 0.42rem;
    font-family: var(--mono);
    font-size: 0.82rem;
    font-weight: 600;
    line-height: 1;
  }

  .grid-stepper-btn:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }

  .grid-stepper-btn:disabled:hover {
    background: transparent;
    color: var(--ink-soft);
  }

  .grid-stepper-value {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    min-width: 1.75rem;
    padding: 0.24rem 0.32rem;
    border-left: 1px solid var(--rule);
    font-family: var(--mono);
    font-size: 0.74rem;
    font-variant-numeric: tabular-nums;
    color: var(--ink);
    line-height: 1;
    user-select: none;
  }

  .grid-labels-btn {
    padding: 0.24rem 0.56rem;
  }

  @media (max-width: 360px) {
    .view-mode-btn {
      gap: 0.22rem;
      padding-inline: 0.42rem;
      font-size: 0.73rem;
    }
  }

  @media (pointer: coarse) {
    .grid-stepper-btn,
    .grid-labels-btn {
      min-width: 44px;
      min-height: 44px;
    }

    .grid-stepper-value {
      min-height: 44px;
    }
  }
</style>
