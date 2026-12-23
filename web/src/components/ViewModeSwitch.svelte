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

<div class="segmented-switch view-mode-switch" role="group" aria-label={ariaLabel} data-view-mode={mode}>
  {#each OPTIONS as opt (opt.value)}
    <button
      type="button"
      class="segmented-btn view-mode-btn"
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
  @media (max-width: 360px) {
    .view-mode-btn {
      gap: 0.22rem;
      padding-inline: 0.42rem;
      font-size: 0.73rem;
    }
  }
</style>
