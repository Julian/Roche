<script lang="ts">
  import type { ViewMode } from '../lib/utils/viewMode';
  import Icons, { type IconName } from './Icons.svelte';

  interface Props {
    mode: ViewMode;
    onChange: (next: ViewMode) => void;
    ariaLabel?: string;
  }

  let { mode, onChange, ariaLabel = 'View mode' }: Props = $props();

  const OPTIONS: ReadonlyArray<{ value: ViewMode; label: string; icon: IconName }> = [
    { value: 'list', label: 'List', icon: 'list_view' },
    { value: 'grid', label: 'Grid', icon: 'grid_view' },
    { value: 'gallery', label: 'Gallery', icon: 'gallery_view' },
  ];
</script>

<div class="view-mode-switch" role="group" aria-label={ariaLabel} data-view-mode={mode}>
  {#each OPTIONS as opt (opt.value)}
    <button
      type="button"
      class="view-mode-btn"
      class:is-active={mode === opt.value}
      aria-pressed={mode === opt.value}
      data-view-option={opt.value}
      onclick={() => {
        if (mode !== opt.value) onChange(opt.value);
      }}
    >
      <Icons name={opt.icon} size={14} />
      <span>{opt.label}</span>
    </button>
  {/each}
</div>

<style>
  .view-mode-switch {
    display: inline-flex;
    align-items: stretch;
    border: 1px solid var(--control-border);
    border-radius: 2px;
    background: var(--paper);
    flex-shrink: 0;
    max-width: 100%;
  }

  .view-mode-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 0.3rem;
    min-height: 26px;
    padding: 0.24rem 0.58rem;
    border: none;
    border-left: 1px solid var(--rule);
    background: transparent;
    color: var(--ink-soft);
    font-family: var(--serif);
    font-size: 0.76rem;
    line-height: 1.2;
    cursor: pointer;
    white-space: nowrap;
  }

  .view-mode-btn:first-child {
    border-left: none;
    border-top-left-radius: 1px;
    border-bottom-left-radius: 1px;
  }

  .view-mode-btn:last-child {
    border-top-right-radius: 1px;
    border-bottom-right-radius: 1px;
  }

  .view-mode-btn:hover:not(.is-active) {
    background: var(--paper-deep);
    color: var(--ink);
  }

  .view-mode-btn.is-active {
    background: var(--ink);
    color: var(--paper);
    border-left-color: var(--ink);
  }

  .view-mode-btn.is-active + .view-mode-btn {
    border-left-color: var(--ink);
  }

  .view-mode-btn:focus-visible {
    position: relative;
    z-index: 2;
  }

  @media (forced-colors: active) {
    .view-mode-btn.is-active {
      outline: 2px solid Highlight;
      outline-offset: -2px;
      position: relative;
      z-index: 1;
    }
  }

  @media (pointer: coarse) {
    .view-mode-btn {
      min-height: 44px;
      padding-inline: 0.65rem;
    }
  }

  @media (max-width: 360px) {
    .view-mode-btn {
      gap: 0.22rem;
      padding-inline: 0.42rem;
      font-size: 0.73rem;
    }
  }
</style>
