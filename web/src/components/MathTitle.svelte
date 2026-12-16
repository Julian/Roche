<script lang="ts">
  import { stripMathDelimiters } from '../lib/utils/format';

  interface Props {
    /** Server-sanitized MathML/HTML from `render_inline_math_html`; never pass untrusted text. */
    html?: string | null;
    /** Plain-text fallback, rendered safely as escaped text whenever `html` is absent. */
    text: string;
  }

  let { html = null, text }: Props = $props();
  let plainFallback = $derived(html ? '' : stripMathDelimiters(text));
</script>

{#if html}
  {@html html}
{:else}
  {plainFallback}
{/if}
