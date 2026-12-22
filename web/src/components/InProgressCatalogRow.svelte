<script lang="ts">
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { CatalogEntry } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { podcastEpisodesHref } from '../lib/utils/entryDetail';
  import { entryKindLabel, formatShortDate } from '../lib/utils/format';
  import type { FinishedRowTarget } from '../lib/utils/queueState';
  import { extractYouTubeVideoId, isVideoItem, videoExternalHref } from '../lib/utils/video';
  import CreatorLinks from './CreatorLinks.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import RowThumbnail from './RowThumbnail.svelte';

  interface Props {
    entry: CatalogEntry;
    ts: string;
    notes?: string | null;
    titleHtml?: string;
    titlePlain?: string;
    artistLinks?: Record<string, string>;
    isReader?: boolean;
    isSubscribedFeed?: boolean;
    returnTo?: string;
    queueMode?: boolean;
    finishedRankTarget?: FinishedRowTarget | null;
    onFinishedRankTarget?: (entryId: string, target: FinishedRowTarget) => void;
    onDismissFinished?: (entryId: string) => void;
    onResolved?: (entryId: string, outcome: 'consumed' | 'abandoned') => void | Promise<void>;
  }

  let {
    entry,
    ts,
    notes = null,
    titleHtml,
    titlePlain,
    artistLinks = {},
    isReader = false,
    isSubscribedFeed = false,
    returnTo = '/queue',
    queueMode = false,
    finishedRankTarget = null,
    onFinishedRankTarget,
    onDismissFinished,
    onResolved,
  }: Props = $props();

  let busy = $state(false);

  let isPodcastFeed = $derived(isSubscribedFeed && entry.kind === 'podcast');
  let detailsHref = $derived(
    isReader && !isPodcastFeed
      ? returnTo
        ? `/reader/${encodeURIComponent(entry.id)}?return_to=${encodeURIComponent(returnTo)}`
        : `/reader/${encodeURIComponent(entry.id)}`
      : returnTo
        ? `/entries/${encodeURIComponent(entry.id)}?return_to=${encodeURIComponent(returnTo)}`
        : `/entries/${encodeURIComponent(entry.id)}`,
  );
  let plainTitle = $derived(titlePlain ?? entry.title);
  let isVideo = $derived(isVideoItem(entry));
  let externalVideoHref = $derived(videoExternalHref(entry));
  let youtubeVideoId = $derived(extractYouTubeVideoId(entry.url));
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && youtubeVideoId));
  let durationSeconds = $derived(
    typeof entry.metadata?.duration === 'number'
      ? entry.metadata.duration
      : typeof entry.metadata?.duration_seconds === 'number'
        ? entry.metadata.duration_seconds
        : null,
  );
  let opensExternally = $derived(Boolean(externalVideoHref));
  let href = $derived(
    isPodcastFeed ? podcastEpisodesHref(entry.id) : (externalVideoHref ?? detailsHref),
  );

  function handleVideoPrimaryClick(e: MouseEvent): void {
    smartTube.handleYouTubeLinkClick(e, {
      url: entry.url,
      itemId: isReader ? entry.id : null,
      title: plainTitle,
      channel: entry.creators[0] ?? null,
      duration: durationSeconds,
    });
  }

  async function handleFinish(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      const res = await endpoints.catalog.logEntry(entry.id, {
        status: 'consumed',
        rank_after: queueMode,
      });
      toast.show(`Finished '${plainTitle}' & logged to Diary`);
      if (queueMode && res.rank_slug) {
        const focusId = res.logged.entry.id || entry.id;
        onFinishedRankTarget?.(entry.id, { rankSlug: res.rank_slug, focusId });
      } else {
        await onResolved?.(entry.id, 'consumed');
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update entry.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }

  async function handleDismiss(): Promise<void> {
    if (busy) return;
    if (finishedRankTarget) {
      onDismissFinished?.(entry.id);
      return;
    }
    busy = true;
    try {
      await endpoints.catalog.logEntry(entry.id, {
        status: 'abandoned',
        rank_after: false,
      });
      toast.show(`Skipped '${plainTitle}'`);
      await onResolved?.(entry.id, 'abandoned');
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update entry.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }
</script>

<li
  class="inbox-row catalog-progress-row"
  class:is-finished={Boolean(finishedRankTarget)}
  data-entry-id={entry.id}
>
  <RowThumbnail
    src={entry.thumbnail_url}
    title={plainTitle}
    {href}
    target={opensExternally && !canCastYouTube ? '_blank' : undefined}
    rel={opensExternally ? 'noopener noreferrer' : undefined}
    onclick={handleVideoPrimaryClick}
  />

  <div class="catalog-content">
    <div class="catalog-body">
      <div class="catalog-title-line">
        <a
          {href}
          class="catalog-title"
          target={opensExternally && !canCastYouTube ? '_blank' : undefined}
          rel={opensExternally ? 'noopener noreferrer' : undefined}
          onclick={handleVideoPrimaryClick}
        >
          <MathTitle html={titleHtml} text={plainTitle} />{#if canCastYouTube}<span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else if opensExternally}<span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>{/if}
        </a>
        {#if finishedRankTarget}
          <span class="badge badge-finished">{isVideo ? '✓ Watched' : '✓ Finished'}</span>
        {:else}
          <span class="badge badge-started">Started</span>
        {/if}
        {#if !isVideo}
          <span class="badge badge-kind">{entryKindLabel(entry.kind)}</span>
        {/if}
      </div>

      <div class="item-byline">
        {#if entry.creators.length > 0}
          <span class="byline-item">
            <CreatorLinks creators={entry.creators} {artistLinks} />
          </span>
        {/if}
        {#if entry.release_year}
          <span class="byline-item">{entry.release_year}</span>
        {/if}
        <span class="byline-item">Started {formatShortDate(ts)}</span>
        {#if opensExternally || isPodcastFeed}
          <a
            class="catalog-meta-link"
            href={detailsHref}
            aria-label={`Details for ${plainTitle}`}
          >
            Details
          </a>
        {/if}
      </div>

      {#if notes}
        <p class="catalog-notes">{notes}</p>
      {/if}
    </div>

    <div class="inbox-controls" class:inbox-controls-subtle={!queueMode && !finishedRankTarget}>
      {#if canCastYouTube && youtubeVideoId && !finishedRankTarget}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title={`Queue on ${smartTube.activeDevice?.name ?? 'TV'}`}
          onclick={() =>
            void smartTube.queueVideo({
              videoId: youtubeVideoId,
              itemId: isReader ? entry.id : null,
              title: plainTitle,
              channel: entry.creators[0] ?? null,
            })}
        >
          + TV Queue
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small"
        class:btn-primary={Boolean(finishedRankTarget)}
        class:btn-ghost={!finishedRankTarget}
        data-queue-action={finishedRankTarget ? 'rank' : 'finish'}
        title={finishedRankTarget ? 'Rank now' : isVideo ? 'Mark watched' : 'Mark finished'}
        aria-disabled={busy ? 'true' : undefined}
        onclick={() => {
          if (busy) return;
          if (finishedRankTarget) {
            router.navigate(
              `/rank/${encodeURIComponent(finishedRankTarget.rankSlug)}?focus=${encodeURIComponent(finishedRankTarget.focusId)}`,
            );
          } else {
            void handleFinish();
          }
        }}
      >
        {finishedRankTarget ? 'Rank' : 'Finish'}<span class="sr-only">: {plainTitle}</span>
      </button>
      <button
        type="button"
        class="btn btn-small btn-ghost btn-danger-quiet"
        data-queue-action="dismiss"
        title={finishedRankTarget ? 'Dismiss from list' : 'Skip and clear from In Progress'}
        aria-label={finishedRankTarget ? `Dismiss ${plainTitle}` : `Skip ${plainTitle}`}
        disabled={busy}
        onclick={() => void handleDismiss()}
      >
        <Icons name="dismiss" />
      </button>
    </div>
  </div>
</li>

<style>
  li.catalog-progress-row {
    --row-thumb-width: 9.5rem;
    display: flex;
    align-items: stretch;
    gap: 0.75rem;
    padding: 0 0.5rem 0 0;
    border-bottom: 1px solid var(--rule-soft);
    border-radius: 2px;
    transition: background 120ms ease;
  }

  li.catalog-progress-row:hover {
    background: color-mix(in srgb, var(--paper-deep) 55%, transparent);
  }

  .catalog-content {
    flex: 1 1 0;
    min-width: 0;
    display: flex;
    align-items: flex-start;
    flex-wrap: wrap;
    gap: 0.45rem 0.65rem;
    padding-block: 0.72rem;
  }

  .catalog-body {
    flex: 1 1 14rem;
    min-width: 0;
  }

  .catalog-title-line {
    display: flex;
    align-items: baseline;
    flex-wrap: wrap;
    gap: 0.35rem 0.45rem;
  }

  .catalog-title {
    font-family: var(--display);
    font-size: 1.03rem;
    color: var(--ink);
    text-decoration: none;
    line-height: 1.3;
  }

  .catalog-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  li.catalog-progress-row.is-finished .catalog-title {
    color: var(--ink-soft);
  }

  .catalog-meta-link {
    font-size: 0.76rem;
    color: var(--link);
    text-decoration: none;
  }

  .catalog-meta-link:hover {
    color: var(--link-hover);
    text-decoration: underline;
  }

  .catalog-notes {
    margin: 0.25rem 0 0;
    font-size: 0.84rem;
    color: var(--ink-soft);
    line-height: 1.4;
    max-width: var(--prose-measure);
  }

  .inbox-controls {
    margin-left: auto;
  }

  @media (max-width: 600px) {
    li.catalog-progress-row {
      --row-thumb-width: 5.5rem;
      --row-thumb-placeholder-size: 1.5rem;
      display: grid;
      grid-template-columns: var(--row-thumb-width) minmax(0, 1fr);
      gap: 0 0.55rem;
      padding: 0 0.25rem 0 0;
    }
    .catalog-content {
      display: contents;
    }
    .catalog-body {
      padding-block: 0.6rem;
      min-width: 0;
    }
    .inbox-controls {
      grid-column: 1 / -1;
      margin-left: 0;
      padding: 0.35rem 0 0.55rem 0.25rem;
      border-top: 1px solid var(--rule-soft);
    }
  }
</style>
