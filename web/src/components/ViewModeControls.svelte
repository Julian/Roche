<script lang="ts">
  import type { ViewMode } from '../lib/utils/viewMode';
  import GalleryDensitySwitch from './GalleryDensitySwitch.svelte';
  import ViewModeSwitch from './ViewModeSwitch.svelte';

  interface Props {
    mode: ViewMode;
    onChange: (next: ViewMode) => void;
    ariaLabel?: string;
  }

  let { mode, onChange, ariaLabel }: Props = $props();
</script>

<div class="view-mode-controls">
  {#if mode === 'gallery'}
    <GalleryDensitySwitch />
  {/if}
  <ViewModeSwitch {mode} {onChange} {ariaLabel} />
</div>
