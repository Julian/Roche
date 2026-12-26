<script lang="ts">
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import Icons from './Icons.svelte';

  interface Props {
    /** `'inline'` renders alongside link text with screen-reader hint; `'scrim'` renders on dark gallery scrims. */
    variant?: 'inline' | 'scrim';
    /** Optional explicit TV device name override. */
    deviceName?: string | null;
    /** Set true when surrounding link text already announces the TV destination. */
    decorative?: boolean;
  }

  let { variant = 'inline', deviceName = undefined, decorative = false }: Props = $props();
  let tvLabel = $derived((deviceName ?? smartTube.activeDevice?.name)?.trim() || 'TV');
</script>

{#if variant === 'scrim'}<span class="scrim-tv-mark" aria-hidden="true"
    ><Icons name="tv" size={13} /></span
  >{:else}<span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span>{#if !decorative}<span
      class="sr-only"
    >
      (casts to {tvLabel})</span
    >{/if}{/if}
