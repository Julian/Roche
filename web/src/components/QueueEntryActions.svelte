<script lang="ts">
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import Icons from './Icons.svelte';

  interface Props {
    layout: 'row' | 'grid' | 'gallery';
    entryId: string;
    plainTitle: string;
    castTitle?: string;
    channel?: string | null;
    isReader?: boolean;
    ytVideoId?: string | null;
    canCastTv?: boolean;
    finishAsWatched?: boolean;
    detailsHref?: string | null;
    finishedTarget: FinishedRowTarget | null;
    busy: boolean;
    removeTitle?: string;
    removeAriaLabel?: string;
    onComplete: () => void | Promise<void>;
    onRemove: () => void | Promise<void>;
  }

  let {
    layout,
    entryId,
    plainTitle,
    castTitle,
    channel = null,
    isReader = false,
    ytVideoId = null,
    canCastTv = false,
    finishAsWatched = false,
    detailsHref = null,
    finishedTarget,
    busy,
    removeTitle = 'Remove from queue',
    removeAriaLabel,
    onComplete,
    onRemove,
  }: Props = $props();

  let isGallery = $derived(layout === 'gallery');
  let isGrid = $derived(layout === 'grid');
  let effectiveRemoveAriaLabel = $derived(
    finishedTarget
      ? `Dismiss ${plainTitle}`
      : (removeAriaLabel ?? `Remove ${plainTitle} from queue`),
  );
  let effectiveRemoveTitle = $derived(finishedTarget ? 'Dismiss from list' : removeTitle);
  let finishTitle = $derived(
    finishedTarget ? 'Rank now' : finishAsWatched ? 'Mark watched' : 'Mark finished',
  );

  function handleQueueOnTv(): void {
    if (!ytVideoId) return;
    void smartTube.queueVideo({
      videoId: ytVideoId,
      itemId: isReader ? entryId : null,
      title: castTitle ?? plainTitle,
      channel,
    });
  }

  function handlePrimaryClick(): void {
    if (busy) return;
    if (finishedTarget) {
      router.navigate(
        `/rank/${encodeURIComponent(finishedTarget.rankSlug)}?focus=${encodeURIComponent(finishedTarget.focusId)}`,
      );
    } else {
      void onComplete();
    }
  }
</script>

{#snippet tvButton()}
  {#if canCastTv && ytVideoId && !finishedTarget}
    <button
      type="button"
      class={isGallery ? 'art-overlay-btn' : 'btn btn-small btn-ghost'}
      class:want-tv-btn={isGrid}
      title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
      aria-label={isGallery ? `Queue ${plainTitle} on TV` : undefined}
      onclick={handleQueueOnTv}
    >
      {#if isGallery}
        <Icons name="tv" size={13} />
      {:else}
        + TV Queue
      {/if}
    </button>
  {/if}
{/snippet}

{#snippet detailsLink()}
  {#if detailsHref}
    <a
      class={isGallery ? 'art-overlay-btn' : 'btn btn-small btn-ghost btn-quiet want-details-link'}
      href={detailsHref}
      aria-label={`Details for ${plainTitle}`}
    >
      Details
    </a>
  {/if}
{/snippet}

{#snippet finishRankButton()}
  <button
    type="button"
    class={isGallery ? 'art-overlay-btn' : 'btn btn-small'}
    class:is-rank-ready={isGallery && Boolean(finishedTarget)}
    class:want-finish-btn={isGrid}
    class:btn-primary={!isGallery && Boolean(finishedTarget)}
    class:btn-ghost={!isGallery && !finishedTarget}
    data-queue-action={finishedTarget ? 'rank' : 'finish'}
    title={finishTitle}
    aria-disabled={busy ? 'true' : undefined}
    onclick={handlePrimaryClick}
  >
    {finishedTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {plainTitle}</span>
  </button>
{/snippet}

{#snippet removeButton()}
  <button
    type="button"
    class={isGallery ? 'art-overlay-btn' : 'btn btn-small btn-ghost btn-danger-quiet'}
    class:want-remove-btn={isGrid}
    data-queue-action="dismiss"
    aria-label={effectiveRemoveAriaLabel}
    title={effectiveRemoveTitle}
    disabled={busy}
    onclick={() => void onRemove()}
  >
    <Icons name="dismiss" size={isGallery ? 13 : isGrid ? 14 : undefined} />
  </button>
{/snippet}

{#if isGrid}
  {@render finishRankButton()}
  {@render tvButton()}
  {@render detailsLink()}
  {@render removeButton()}
{:else if isGallery}
  {@render tvButton()}
  {@render detailsLink()}
  {@render finishRankButton()}
  {@render removeButton()}
{:else}
  {@render tvButton()}
  {@render finishRankButton()}
  {@render removeButton()}
{/if}

<style>
  .want-finish-btn,
  .want-tv-btn {
    padding: 0.18rem 0.48rem;
    min-height: 24px;
    font-size: 0.74rem;
  }

  .want-details-link {
    padding: 0.14rem 0.36rem;
    min-height: 24px;
    font-size: 0.72rem;
  }

  .want-remove-btn {
    padding: 0.14rem 0.32rem;
    min-width: 24px;
    min-height: 24px;
    margin-left: auto;
  }

  .art-overlay-btn.is-rank-ready {
    background: var(--accent-fill);
    border-color: rgba(251, 247, 237, 0.5);
    color: var(--accent-on-fill);
  }

  .art-overlay-btn.is-rank-ready:hover {
    background: var(--accent-fill-hover);
  }

  @media (pointer: coarse) {
    .want-finish-btn,
    .want-tv-btn,
    .want-details-link {
      min-height: 44px;
    }

    .want-remove-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }
</style>
