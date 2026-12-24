<script lang="ts">
  import type { DeArrowOverrideScope } from '../lib/stores/dearrow.svelte';
  import Icons from './Icons.svelte';

  interface Props {
    showingOriginal: boolean;
    size?: 'small' | 'default';
    scope?: DeArrowOverrideScope;
    overrideSummary?: string | null;
    onclick: () => void;
  }

  let {
    showingOriginal,
    size = 'small',
    scope = 'both',
    overrideSummary = null,
    onclick,
  }: Props = $props();

  let targetNoun = $derived(
    scope === 'title' ? 'title' : scope === 'thumbnail' ? 'thumbnail' : 'title and thumbnail',
  );

  let tooltip = $derived.by(() => {
    if (showingOriginal) {
      return `Restore DeArrow ${targetNoun}`;
    }
    return overrideSummary
      ? `DeArrow active (${overrideSummary}) — click to view original YouTube ${targetNoun}`
      : `View original YouTube ${targetNoun}`;
  });
</script>

<button
  type="button"
  class="btn btn-ghost"
  class:btn-small={size === 'small'}
  title={tooltip}
  {onclick}
>
  <Icons name="dearrow" size={size === 'small' ? 13 : 15} />
  <span>{showingOriginal ? 'Show DeArrow' : 'Show original'}</span>
</button>
