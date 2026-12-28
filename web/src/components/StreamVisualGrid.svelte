<script lang="ts">
  import type { FeedType, Item } from '../lib/api/types';
  import type { FeedAffinity } from '../lib/utils/feedAffinity';
  import type { StreamTriageAction } from '../lib/utils/streamItem.svelte';
  import type {
    ArtworkAspect,
    ObservedGridLayout,
    WebTileDensity,
  } from '../lib/utils/viewMode';
  import StreamCard from './StreamCard.svelte';
  import VisualGridList from './VisualGridList.svelte';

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
    onTriageRemoved?: (id: string, action?: StreamTriageAction) => void;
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
</script>

<VisualGridList
  class="home-stream-list stream-visual-grid"
  {showLabels}
  {aspect}
  {columns}
  {tileDensity}
  {scopeKey}
  {onGridLayout}
  data-stream-view="grid"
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
</VisualGridList>

<style>
  :global(ul.visual-grid-list.stream-visual-grid) {
    margin-top: 0.75rem;
  }

  @media (min-width: 601px) {
    :global(
      ul.visual-grid-list.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-landscape
    ) {
      grid-template-columns: repeat(auto-fill, minmax(14.5rem, 1fr));
    }

    :global(
      ul.visual-grid-list.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-square
    ) {
      grid-template-columns: repeat(auto-fill, minmax(10.5rem, 1fr));
    }

    :global(
      ul.visual-grid-list.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-portrait
    ) {
      grid-template-columns: repeat(auto-fill, minmax(9rem, 1fr));
    }
  }

  @media (max-width: 380px) {
    :global(
      ul.visual-grid-list.stream-visual-grid.is-grid:not(.has-custom-columns).is-aspect-square
    ) {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }
  }
</style>
