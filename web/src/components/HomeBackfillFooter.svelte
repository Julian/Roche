<script lang="ts">
  import { observeIntersection } from '../lib/utils/infiniteScroll';
  import type { FeedBackfillCursor } from '../lib/utils/video';

  interface Props {
    feedId: string;
    itemCount: number;
    cursor: FeedBackfillCursor | null;
    busy: boolean;
    disabled: boolean;
    canAutoBackfill: boolean;
    onAutoBackfill: () => void;
    onManualBackfill: () => void;
  }

  let {
    feedId,
    itemCount,
    cursor,
    busy,
    disabled,
    canAutoBackfill,
    onAutoBackfill,
    onManualBackfill,
  }: Props = $props();

  let isAutoPausedScan = $derived(
    (cursor?.consecutiveZeroInserts ?? 0) >= 1 && cursor?.hasMore !== false,
  );
  let reobserveKey = $derived(`${feedId}:${itemCount}:${cursor?.continuation ?? ''}`);
</script>

<div
  class="inbox-backfill-footer"
  {@attach observeIntersection({
    enabled: canAutoBackfill,
    rootMargin: '240px 0px',
    reobserveKey,
    onIntersect: () => onAutoBackfill(),
  })}
>
  {#if cursor?.loadedOnce && !cursor.hasMore}
    <p class="inbox-backfill-note" role="status">All available videos loaded</p>
  {:else}
    <button
      type="button"
      class="btn btn-ghost inbox-backfill-btn"
      aria-disabled={disabled}
      aria-busy={busy}
      onclick={() => {
        if (disabled) return;
        onManualBackfill();
      }}
    >
      {#if busy}
        Loading older videos…
      {:else if cursor?.failed}
        Retry loading older videos
      {:else if isAutoPausedScan}
        Continue scanning older videos
      {:else}
        Load older videos
      {/if}
    </button>
    {#if isAutoPausedScan && !busy}
      <p class="inbox-backfill-note" role="status">Skipped already-loaded pages</p>
    {/if}
  {/if}
</div>

<style>
  .inbox-backfill-footer {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 0.35rem;
    margin: 1.35rem 0 0.5rem;
  }

  .inbox-backfill-note {
    margin: 0;
    font-size: 0.84rem;
    color: var(--ink-faint);
  }

  @media (pointer: coarse) {
    .inbox-backfill-btn {
      min-height: 44px;
    }
  }
</style>
