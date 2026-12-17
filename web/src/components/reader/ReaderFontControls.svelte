<script lang="ts">
  import { MAX_READER_FONT, MIN_READER_FONT } from '../../lib/utils/readerProgress';

  interface Props {
    fontSizeIdx: number;
    onAdjustFont: (delta: number) => void;
    withRoleGroup?: boolean;
  }

  let { fontSizeIdx, onAdjustFont, withRoleGroup = false }: Props = $props();
</script>

<div
  class="reader-size-controls"
  role={withRoleGroup ? 'group' : undefined}
  aria-label={withRoleGroup ? 'Text size' : undefined}
>
  <button
    type="button"
    class="btn btn-small btn-ghost js-font-dec"
    title="Decrease text size"
    disabled={fontSizeIdx <= MIN_READER_FONT}
    onclick={() => onAdjustFont(-1)}
  >
    A−<span class="sr-only"> decrease text size</span>
  </button>
  <button
    type="button"
    class="btn btn-small btn-ghost js-font-inc"
    title="Increase text size"
    disabled={fontSizeIdx >= MAX_READER_FONT}
    onclick={() => onAdjustFont(1)}
  >
    A+<span class="sr-only"> increase text size</span>
  </button>
</div>

<style>
  .reader-size-controls {
    display: inline-flex;
    gap: 0.25rem;
  }
</style>
