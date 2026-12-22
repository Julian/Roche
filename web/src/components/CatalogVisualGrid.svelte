<script lang="ts">
  import type { RankedEntryRow, TierLetter } from '../lib/api/types';
  import { isSubscribedPodcast, podcastEpisodesHref } from '../lib/utils/entryDetail';
  import { entryKindLabel } from '../lib/utils/format';
  import {
    aspectForEntryKind,
    groupRowsByTier,
    isPortraitFocalKind,
    type ArtworkAspect,
  } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import CreatorLinks from './CreatorLinks.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    rows: RankedEntryRow[];
    mode: 'grid' | 'gallery';
    rankedMode: boolean;
    groupByTier: boolean;
    tierCounts?: Partial<Record<TierLetter, number>>;
    aspect: ArtworkAspect;
    circularPortrait?: boolean;
    artistLinks?: Record<string, string>;
    readerItemIds?: ReadonlySet<string>;
    subscribedFeedIds?: ReadonlySet<string>;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    showRemove?: boolean;
    onRemove?: (entryId: string, title: string) => void;
  }

  let {
    rows,
    mode,
    rankedMode,
    groupByTier,
    tierCounts,
    aspect,
    circularPortrait = false,
    artistLinks = {},
    readerItemIds = new Set(),
    subscribedFeedIds = new Set(),
    titleHtml = {},
    titlePlain = {},
    showRemove = false,
    onRemove,
  }: Props = $props();

  let tierGroups = $derived(groupByTier ? groupRowsByTier(rows) : null);

  function buildGalleryAriaLabel(row: RankedEntryRow, plainTitle: string): string {
    const parts: string[] = [plainTitle];
    if (row.entry.creators.length > 0) {
      parts.push(row.entry.creators.join(', '));
    }
    if (row.entry.release_year) {
      parts.push(String(row.entry.release_year));
    }
    if (rankedMode && !row.is_unranked) {
      parts.push(row.tier ? `#${row.rank} Tier ${row.tier}` : `#${row.rank}`);
    }
    return parts.join(' — ');
  }
</script>

{#snippet tileList(listRows: RankedEntryRow[], withViewAttr: boolean)}
  <ul
    class={`catalog-visual-grid is-${mode} is-aspect-${aspect}`}
    data-catalog-view={withViewAttr ? mode : undefined}
  >
    {#each listRows as row (row.entry.id)}
      {@const isPodcastFeed = isSubscribedPodcast(row.entry, subscribedFeedIds)}
      {@const hasReader = !isPodcastFeed && readerItemIds.has(row.entry.id)}
      {@const entryHref = `/entries/${encodeURIComponent(row.entry.id)}`}
      {@const primaryHref = isPodcastFeed ? podcastEpisodesHref(row.entry.id) : entryHref}
      {@const plainTitle = titlePlain[row.entry.id] ?? row.entry.title}
      {@const creatorText = row.entry.creators.join(', ')}
      {@const isCircularTile = circularPortrait && mode === 'grid' && row.entry.kind === 'artist'}
      {@const itemAspect = aspectForEntryKind(row.entry.kind)}
      {@const useContain = mode === 'grid' && !isCircularTile && itemAspect !== aspect}
      {@const focalTop = isPortraitFocalKind(row.entry.kind)}
      {@const sleeveKicker = row.entry.release_year
        ? `${entryKindLabel(row.entry.kind)} · ${row.entry.release_year}`
        : entryKindLabel(row.entry.kind)}

      {#if mode === 'grid'}
        <li
          class="catalog-tile visual-grid-tile is-grid"
          class:is-circular-artist={isCircularTile}
          data-entry-id={row.entry.id}
        >
          <a
            class="visual-grid-art-link"
            href={primaryHref}
            tabindex="-1"
            aria-hidden="true"
          >
            <ArtworkTileFrame
              src={row.entry.thumbnail_url}
              mode="grid"
              aspect={isCircularTile ? 'square' : aspect}
              fit={useContain ? 'contain' : 'cover'}
              {focalTop}
              circular={isCircularTile}
              title={plainTitle}
            />
          </a>

          <div class="catalog-caption">
            <div class="catalog-title-row">
              <a class="visual-grid-title catalog-title-link" href={primaryHref}>
                <MathTitle html={titleHtml[row.entry.id]} text={plainTitle} />
              </a>
              {#if showRemove}
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-danger-quiet catalog-remove-btn"
                  aria-label={`Remove ${plainTitle} from list`}
                  title="Remove from list"
                  onclick={() => onRemove?.(row.entry.id, plainTitle)}
                >
                  ×
                </button>
              {/if}
            </div>

            <div class="catalog-meta-row">
              <span class="catalog-meta-text">
                {#if row.entry.creators.length > 0}<CreatorLinks
                    creators={row.entry.creators}
                    {artistLinks}
                  />{/if}{#if row.entry.creators.length > 0 && row.entry.release_year}{' · '}{/if}{#if row.entry.release_year}{row.entry.release_year}{/if}{#if row.entry.creators.length === 0 && !row.entry.release_year}{entryKindLabel(row.entry.kind)}{/if}
              </span>

              {#if rankedMode && !row.is_unranked}
                <span class="catalog-rank-pill">
                  <span class="catalog-rank-num">#{row.rank}</span>
                  {#if row.tier}
                    <span class={`tier-pill tier-pill-compact tier-${row.tier}`}>{row.tier}</span>
                  {/if}
                </span>
              {/if}

              {#if isPodcastFeed}
                <a
                  class="badge catalog-aux-link"
                  href={entryHref}
                  aria-label={`Details for ${plainTitle}`}
                >
                  Details
                </a>
              {:else if hasReader}
                <a
                  class="badge catalog-aux-link"
                  href={`/reader/${encodeURIComponent(row.entry.id)}`}
                >
                  Read →
                </a>
              {/if}
            </div>
          </div>
        </li>
      {:else}
        <li class="catalog-tile is-gallery" data-entry-id={row.entry.id}>
          <div class="visual-gallery-surface catalog-gallery-surface">
            <ArtworkTileFrame
              src={row.entry.thumbnail_url}
              mode="gallery"
              {aspect}
              fit="cover"
              {focalTop}
              title={plainTitle}
              titleHtml={titleHtml[row.entry.id]}
              kicker={sleeveKicker}
              subtitle={creatorText}
            />

            <a
              class="visual-gallery-cover-link catalog-gallery-cover-link"
              href={primaryHref}
              aria-label={buildGalleryAriaLabel(row, plainTitle)}
            >
              <span class="sr-only">{plainTitle}</span>
            </a>

            <div class="visual-gallery-scrim" aria-hidden="true">
              <span class="visual-scrim-title">
                <MathTitle html={titleHtml[row.entry.id]} text={plainTitle} />
              </span>
              <span class="visual-scrim-meta">
                {#if rankedMode && !row.is_unranked}
                  <span class="visual-scrim-rank">#{row.rank}</span>
                  {#if row.tier}
                    <span class={`tier-pill tier-pill-compact on-dark-tier-${row.tier}`}>
                      {row.tier}
                    </span>
                  {/if}
                {/if}
                {#if creatorText || row.entry.release_year}
                  <span class="scrim-meta-sub">
                    {#if creatorText}{creatorText}{/if}{#if creatorText && row.entry.release_year}{' · '}{/if}{#if row.entry.release_year}{row.entry.release_year}{/if}
                  </span>
                {:else}
                  <span class="scrim-meta-sub">{entryKindLabel(row.entry.kind)}</span>
                {/if}
              </span>
            </div>

            {#if isPodcastFeed || hasReader || showRemove}
              <div class="catalog-gallery-actions">
                {#if isPodcastFeed}
                  <a
                    class="art-overlay-btn"
                    href={entryHref}
                    aria-label={`Details for ${plainTitle}`}
                  >
                    Details
                  </a>
                {:else if hasReader}
                  <a
                    class="art-overlay-btn"
                    href={`/reader/${encodeURIComponent(row.entry.id)}`}
                    aria-label={`Read ${plainTitle}`}
                  >
                    Read →
                  </a>
                {/if}
                {#if showRemove}
                  <button
                    type="button"
                    class="art-overlay-btn"
                    aria-label={`Remove ${plainTitle} from list`}
                    title="Remove from list"
                    onclick={() => onRemove?.(row.entry.id, plainTitle)}
                  >
                    ×
                  </button>
                {/if}
              </div>
            {/if}
          </div>
        </li>
      {/if}
    {/each}
  </ul>
{/snippet}

{#if tierGroups}
  <div class="catalog-tier-sections" data-catalog-view={mode}>
    {#each tierGroups as group (group.key)}
      {@const headingId = `catalog-tier-heading-${group.key}`}
      {@const displayCount =
        group.tier && tierCounts?.[group.tier] !== undefined
          ? tierCounts[group.tier]
          : group.rows.length}
      <section class="catalog-tier-section" aria-labelledby={headingId}>
        <h3 id={headingId} class="tier-divider-head">
          {#if group.tier}
            <span class={`tier-pill tier-${group.tier}`} aria-hidden="true">{group.tier}</span>
            <span class="sr-only">{group.label}</span>
          {:else}
            <span class="tier-divider-label">{group.label}</span>
          {/if}
          <span class="tier-divider-count">{displayCount}</span>
          <span class="tier-divider-rule" aria-hidden="true"></span>
        </h3>
        {@render tileList(group.rows, false)}
      </section>
    {/each}
  </div>
{:else}
  {@render tileList(rows, true)}
{/if}

<style>
  ul.catalog-visual-grid {
    list-style: none;
    padding: 0;
    margin: 0;
    display: grid;
  }

  /* Grid mode: generous archival bookplate spacing */
  ul.catalog-visual-grid.is-grid {
    gap: 1.05rem 0.95rem;
  }

  ul.catalog-visual-grid.is-grid.is-aspect-square {
    grid-template-columns: repeat(auto-fill, minmax(9.5rem, 1fr));
  }

  ul.catalog-visual-grid.is-grid.is-aspect-portrait {
    grid-template-columns: repeat(auto-fill, minmax(8.75rem, 1fr));
  }

  ul.catalog-visual-grid.is-grid.is-aspect-landscape {
    grid-template-columns: repeat(auto-fill, minmax(14rem, 1fr));
  }

  /* Gallery mode: borderless tight hairline artwork mosaic */
  ul.catalog-visual-grid.is-gallery {
    gap: 3px;
  }

  ul.catalog-visual-grid.is-gallery.is-aspect-square {
    grid-template-columns: repeat(auto-fill, minmax(9.25rem, 1fr));
  }

  ul.catalog-visual-grid.is-gallery.is-aspect-portrait {
    grid-template-columns: repeat(auto-fill, minmax(8.25rem, 1fr));
  }

  ul.catalog-visual-grid.is-gallery.is-aspect-landscape {
    grid-template-columns: repeat(auto-fill, minmax(13.5rem, 1fr));
  }

  .catalog-tile {
    min-width: 0;
  }

  .catalog-caption {
    display: flex;
    flex-direction: column;
    gap: 0.14rem;
    min-width: 0;
  }

  .catalog-tile.is-circular-artist .catalog-caption {
    text-align: center;
    align-items: center;
  }

  .catalog-title-row {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 0.25rem;
    min-width: 0;
    max-width: 100%;
  }

  .catalog-tile.is-circular-artist .catalog-title-row {
    justify-content: center;
  }

  .catalog-remove-btn {
    padding: 0 0.3rem;
    min-width: 24px;
    min-height: 24px;
    line-height: 1;
    flex-shrink: 0;
    margin-top: -0.05rem;
  }

  .catalog-meta-row {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.16rem 0.32rem;
    min-width: 0;
    max-width: 100%;
    overflow: hidden;
    font-size: 0.76rem;
    line-height: 1.3;
    color: var(--ink-faint);
  }

  .catalog-tile.is-circular-artist .catalog-meta-row {
    justify-content: center;
  }

  .catalog-meta-text {
    flex: 1 1 auto;
    min-width: 0;
    max-width: 100%;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .catalog-meta-text :global(a) {
    display: inline-block;
    min-height: 24px;
    min-width: 24px;
    line-height: 24px;
    vertical-align: middle;
    color: inherit;
    text-decoration: none;
  }

  .catalog-meta-text :global(a:hover) {
    color: var(--accent);
    text-decoration: underline;
  }

  .catalog-rank-pill {
    display: inline-flex;
    align-items: center;
    gap: 0.22rem;
    flex-shrink: 0;
  }

  .catalog-rank-num {
    font-family: var(--mono);
    font-size: 0.72rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
  }

  .catalog-aux-link {
    min-height: 24px;
    text-decoration: none;
    flex-shrink: 0;
  }

  .catalog-aux-link:hover {
    border-color: var(--ink-soft);
    color: var(--ink);
    text-decoration: none;
  }

  .scrim-meta-sub {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .catalog-gallery-actions {
    position: absolute;
    top: 0.35rem;
    right: 0.35rem;
    z-index: 3;
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    justify-content: flex-end;
    max-width: calc(100% - 0.7rem);
    gap: 0.25rem;
    opacity: 0;
    pointer-events: none;
    transition: opacity 140ms ease;
  }

  .catalog-gallery-surface:focus-within .catalog-gallery-actions {
    opacity: 1;
    pointer-events: auto;
  }

  @media (hover: hover) {
    .catalog-gallery-surface:hover .catalog-gallery-actions {
      opacity: 1;
      pointer-events: auto;
    }
  }

  @media (pointer: coarse) {
    .catalog-remove-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    ul.catalog-visual-grid.is-grid {
      gap: 0.85rem 0.72rem;
    }

    ul.catalog-visual-grid.is-grid.is-aspect-square,
    ul.catalog-visual-grid.is-grid.is-aspect-portrait {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    ul.catalog-visual-grid.is-grid.is-aspect-landscape {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }

    ul.catalog-visual-grid.is-gallery.is-aspect-square,
    ul.catalog-visual-grid.is-gallery.is-aspect-portrait {
      grid-template-columns: repeat(3, minmax(0, 1fr));
    }

    ul.catalog-visual-grid.is-gallery.is-aspect-landscape {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }

  @media (max-width: 360px) {
    ul.catalog-visual-grid.is-gallery.is-aspect-square,
    ul.catalog-visual-grid.is-gallery.is-aspect-portrait {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    ul.catalog-visual-grid.is-gallery.is-aspect-landscape {
      grid-template-columns: repeat(1, minmax(0, 1fr));
    }
  }
</style>
