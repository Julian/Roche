<script lang="ts">
  import type { FeedType, Item } from '../lib/api/types';
  import { galleryDensity } from '../lib/stores/galleryDensity.svelte';
  import type { ArtworkAspect } from '../lib/utils/viewMode';
  import StreamCard from './StreamCard.svelte';

  interface Props {
    items: Item[];
    mode: 'grid' | 'gallery';
    aspect: ArtworkAspect;
    singleFeedMode?: boolean;
    activeFeedType?: FeedType | null;
    selectedId?: string | null;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    faviconCandidates?: Record<string, string[]>;
    feedThumbnailById?: Record<string, string | null>;
    feedTypeById?: Record<string, FeedType>;
    returnTo?: string;
    onStarChanged?: (id: string, isFavorite: boolean) => void;
    onQueueChanged?: (id: string, inQueue: boolean) => void;
    onTriageRemoved?: (id: string, action?: 'dismiss' | 'restore' | 'finish') => void;
    onTriageRestored?: () => void;
  }

  let {
    items,
    mode,
    aspect,
    singleFeedMode = false,
    activeFeedType = null,
    selectedId = null,
    titleHtml = {},
    titlePlain = {},
    faviconCandidates = {},
    feedThumbnailById = {},
    feedTypeById = {},
    returnTo = '/',
    onStarChanged,
    onQueueChanged,
    onTriageRemoved,
    onTriageRestored,
  }: Props = $props();
</script>

<ul
  class={`home-stream-list stream-visual-grid is-${mode} is-aspect-${aspect}`}
  data-stream-view={mode}
  data-gallery-density={mode === 'gallery' ? galleryDensity.value : undefined}
>
  {#each items as item (item.id)}
    <StreamCard
      {item}
      {mode}
      {aspect}
      {singleFeedMode}
      titleHtml={titleHtml[item.id]}
      titlePlain={titlePlain[item.id]}
      faviconCandidates={faviconCandidates[item.id] ?? []}
      feedThumbnailUrl={item.feed_id ? (feedThumbnailById[item.feed_id] ?? null) : null}
      feedType={activeFeedType ?? (item.feed_id ? (feedTypeById[item.feed_id] ?? null) : null)}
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
    list-style: none;
    padding: 0;
    margin: 0.75rem 0 0;
    display: grid;
  }

  ul.stream-visual-grid.is-grid {
    gap: 1.05rem 0.95rem;
  }

  ul.stream-visual-grid.is-grid.is-aspect-landscape {
    grid-template-columns: repeat(auto-fill, minmax(14.5rem, 1fr));
  }

  ul.stream-visual-grid.is-grid.is-aspect-square {
    grid-template-columns: repeat(auto-fill, minmax(10.5rem, 1fr));
  }

  ul.stream-visual-grid.is-grid.is-aspect-portrait {
    grid-template-columns: repeat(auto-fill, minmax(9rem, 1fr));
  }

  ul.stream-visual-grid.is-gallery {
    gap: 3px;
  }

  ul.stream-visual-grid.is-gallery.is-aspect-landscape {
    grid-template-columns: repeat(auto-fill, minmax(min(var(--gallery-min-landscape, 14.5rem), 100%), 1fr));
  }

  ul.stream-visual-grid.is-gallery.is-aspect-square {
    grid-template-columns: repeat(auto-fill, minmax(min(var(--gallery-min-square, 10.5rem), 100%), 1fr));
  }

  ul.stream-visual-grid.is-gallery.is-aspect-portrait {
    grid-template-columns: repeat(auto-fill, minmax(min(var(--gallery-min-portrait, 10rem), 100%), 1fr));
  }

  @media (max-width: 600px) {
    ul.stream-visual-grid.is-grid {
      gap: 0.9rem 0.72rem;
    }

    ul.stream-visual-grid.is-grid.is-aspect-landscape {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }

    ul.stream-visual-grid.is-grid.is-aspect-square,
    ul.stream-visual-grid.is-grid.is-aspect-portrait {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    ul.stream-visual-grid.is-gallery.is-aspect-landscape {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    ul.stream-visual-grid.is-gallery.is-aspect-square,
    ul.stream-visual-grid.is-gallery.is-aspect-portrait {
      grid-template-columns: repeat(3, minmax(0, 1fr));
    }
  }

  @media (max-width: 380px) {
    ul.stream-visual-grid.is-grid.is-aspect-square {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }
  }

  @media (max-width: 360px) {
    ul.stream-visual-grid.is-gallery.is-aspect-landscape {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }

    ul.stream-visual-grid.is-gallery.is-aspect-square,
    ul.stream-visual-grid.is-gallery.is-aspect-portrait {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
