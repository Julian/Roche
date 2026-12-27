<script lang="ts">
  import type { FeedType, Item } from '../lib/api/types';
  import type { FeedAffinity } from '../lib/utils/feedAffinity';
  import {
    observeGridColumns,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import StreamCard from './StreamCard.svelte';

  interface Props {
    items: Item[];
    scopeKey?: string | null;
    showLabels: boolean;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    onGridLayout?: (layout: ObservedGridLayout) => void;
    aspect: ArtworkAspect;
    singleFeedMode?: boolean;
    activeFeedType?: FeedType | null;
    selectedId?: string | null;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    faviconCandidates?: Record<string, string[]>;
    feedThumbnailById?: Record<string, string | null>;
    feedTypeById?: Record<string, FeedType>;
    feedAffinityById?: Record<string, FeedAffinity>;
    returnTo?: string;
    onStarChanged?: (id: string, isFavorite: boolean) => void;
    onQueueChanged?: (id: string, inQueue: boolean) => void;
    onTriageRemoved?: (id: string, action?: 'dismiss' | 'restore' | 'finish') => void;
    onTriageRestored?: () => void;
  }

  let {
    items,
    scopeKey = null,
    showLabels,
    columns = null,
    tileDensity = 'regular',
    onGridLayout,
    aspect,
    singleFeedMode = false,
    activeFeedType = null,
    selectedId = null,
    titleHtml = {},
    titlePlain = {},
    faviconCandidates = {},
    feedThumbnailById = {},
    feedTypeById = {},
    feedAffinityById = {},
    returnTo = '/',
    onStarChanged,
    onQueueChanged,
    onTriageRemoved,
    onTriageRestored,
  }: Props = $props();

  let layoutClass = $derived(showLabels ? 'is-grid' : 'is-gallery');
</script>

<ul
  class={`home-stream-list visual-grid-list stream-visual-grid ${layoutClass} is-aspect-${aspect}`}
  class:has-custom-columns={columns !== null}
  style={columns !== null ? `--grid-columns: ${columns}` : undefined}
  data-stream-view="grid"
  data-grid-labels={showLabels ? 'on' : 'off'}
  data-grid-columns={columns ?? undefined}
  data-tile-density={tileDensity}
  use:observeGridColumns={{
    onLayout: onGridLayout,
    key: `${scopeKey ?? ''}:${showLabels}:${aspect}:${columns ?? 'auto'}`,
  }}
>
  {#each items as item (item.id)}
    <StreamCard
      {item}
      {showLabels}
      {aspect}
      {singleFeedMode}
      titleHtml={titleHtml[item.id]}
      titlePlain={titlePlain[item.id]}
      faviconCandidates={faviconCandidates[item.id] ?? []}
      feedThumbnailUrl={item.feed_id ? (feedThumbnailById[item.feed_id] ?? null) : null}
      feedType={activeFeedType ?? (item.feed_id ? (feedTypeById[item.feed_id] ?? null) : null)}
      feedAffinity={item.feed_id ? (feedAffinityById[item.feed_id] ?? null) : null}
      {returnTo}
      selected={selectedId === item.id}
      {onStarChanged}
      {onQueueChanged}
      {onTriageRemoved}
      {onTriageRestored}
    />
  {/each}
</ul>

<style>
  ul.stream-visual-grid {
    margin-top: 0.75rem;
  }

  @media (min-width: 601px) {
    ul.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-landscape {
      grid-template-columns: repeat(auto-fill, minmax(14.5rem, 1fr));
    }

    ul.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-square {
      grid-template-columns: repeat(auto-fill, minmax(10.5rem, 1fr));
    }

    ul.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-portrait {
      grid-template-columns: repeat(auto-fill, minmax(9rem, 1fr));
    }
  }

  @media (max-width: 380px) {
    ul.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-square {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }
  }
</style>
