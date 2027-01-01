<script lang="ts">
  import { observeIntersection } from '../lib/utils/infiniteScroll';

  interface Props {
    variant?: 'footer' | 'empty';
    hasMore?: boolean;
    loading?: boolean;
    loadingMore: boolean;
    failed: boolean;
    canAutoLoad: boolean;
    reobserveKey?: unknown;
    rootMargin?: string;
    footerClass?: string;
    buttonClass?: string;
    idleLabel?: string;
    loadingLabel?: string;
    retryLabel?: string;
    emptyClearedText?: string;
    emptyErrorText?: string;
    endNote?: string | null;
    endNoteClass?: string;
    onAutoLoad: () => void;
    onManualLoad: () => void;
  }

  let {
    variant = 'footer',
    hasMore = false,
    loading = false,
    loadingMore,
    failed,
    canAutoLoad,
    reobserveKey,
    rootMargin = '320px 0px',
    footerClass = '',
    buttonClass = '',
    idleLabel = 'Load more',
    loadingLabel = 'Loading more…',
    retryLabel = 'Retry loading more',
    emptyClearedText = 'All shown items are cleared.',
    emptyErrorText = 'Unable to load more items.',
    endNote = null,
    endNoteClass = '',
    onAutoLoad,
    onManualLoad,
  }: Props = $props();
</script>

{#if variant === 'empty'}
  <div
    class={footerClass}
    {@attach observeIntersection({
      enabled: canAutoLoad,
      rootMargin,
      reobserveKey,
      onIntersect: () => onAutoLoad(),
    })}
  >
    {#if loadingMore}
      <p class="empty" role="status">{loadingLabel}</p>
    {:else if failed}
      <p class="empty">
        {emptyErrorText}
        <button
          type="button"
          class="btn btn-small btn-ghost ml-xs"
          disabled={loading || loadingMore}
          onclick={onManualLoad}
        >
          Retry
        </button>
      </p>
    {:else}
      <p class="empty">
        {emptyClearedText}
        <button
          type="button"
          class="btn btn-small btn-ghost ml-xs"
          disabled={loading || loadingMore}
          onclick={onManualLoad}
        >
          {idleLabel}
        </button>
      </p>
    {/if}
  </div>
{:else}
  <div
    class={`load-more-footer ${footerClass}`.trim()}
    {@attach observeIntersection({
      enabled: canAutoLoad,
      rootMargin,
      reobserveKey,
      onIntersect: () => onAutoLoad(),
    })}
  >
    {#if hasMore}
      <button
        type="button"
        class={`btn btn-ghost load-more-btn ${buttonClass}`.trim()}
        aria-disabled={loadingMore || loading}
        aria-busy={loadingMore}
        onclick={() => {
          if (loadingMore || loading) return;
          onManualLoad();
        }}
      >
        {#if loadingMore}
          {loadingLabel}
        {:else if failed}
          {retryLabel}
        {:else}
          {idleLabel}
        {/if}
      </button>
    {:else if endNote}
      <p class={`load-more-end-note ${endNoteClass}`.trim()} role="status">{endNote}</p>
    {/if}
  </div>
{/if}

<style>
  .load-more-footer {
    display: flex;
    justify-content: center;
    margin: 1.35rem 0 0.5rem;
  }

  .load-more-end-note {
    margin: 0;
    font-size: 0.84rem;
    color: var(--ink-faint);
  }

  @media (pointer: coarse) {
    .load-more-btn {
      min-height: 44px;
    }
  }
</style>
