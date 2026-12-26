<script lang="ts">
  import type { RankedEntryRow, TierLetter } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { isSubscribedPodcast, podcastEpisodesHref } from '../lib/utils/entryDetail';
  import { entryKindLabel } from '../lib/utils/format';
  import {
    aspectForEntryKind,
    groupRowsByTier,
    isPortraitFocalKind,
    observeGridColumns,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import CreatorLinks from './CreatorLinks.svelte';
  import MathTitle from './MathTitle.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface Props {
    rows: RankedEntryRow[];
    scopeKey?: string | null;
    showLabels: boolean;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    onGridLayout?: (layout: ObservedGridLayout) => void;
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
    entryFeedTitles?: Record<string, string>;
    showRemove?: boolean;
    onRemove?: (entryId: string, title: string) => void;
  }

  let {
    rows,
    scopeKey = null,
    showLabels,
    columns = null,
    tileDensity = 'regular',
    onGridLayout,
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
    entryFeedTitles = {},
    showRemove = false,
    onRemove,
  }: Props = $props();

  let layoutClass = $derived(showLabels ? 'is-grid' : 'is-gallery');
  let tierGroups = $derived(groupByTier ? groupRowsByTier(rows) : null);

  function buildGalleryAriaLabel(
    row: RankedEntryRow,
    plainTitle: string,
    canCastTv: boolean,
  ): string {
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
    if (canCastTv) {
      parts.push(`casts to ${smartTube.activeDeviceLabel}`);
    }
    return parts.join(' — ');
  }
</script>

{#snippet tileList(listRows: RankedEntryRow[], withViewAttr: boolean, observeCols: boolean)}
  <ul
    class={`visual-grid-list catalog-visual-grid ${layoutClass} is-aspect-${aspect}`}
    class:has-custom-columns={columns !== null}
    style={columns !== null ? `--grid-columns: ${columns}` : undefined}
    data-catalog-view={withViewAttr ? 'grid' : undefined}
    data-grid-labels={withViewAttr ? (showLabels ? 'on' : 'off') : undefined}
    data-grid-columns={withViewAttr && columns !== null ? columns : undefined}
    data-tile-density={tileDensity}
    use:observeGridColumns={{
      onLayout: observeCols ? onGridLayout : undefined,
      key: `${scopeKey ?? ''}:${showLabels}:${aspect}:${columns ?? 'auto'}`,
    }}
  >
    {#each listRows as row (row.entry.id)}
      {@const isPodcastFeed = isSubscribedPodcast(row.entry, subscribedFeedIds)}
      {@const hasReader = !isPodcastFeed && readerItemIds.has(row.entry.id)}
      {@const entryHref = `/entries/${encodeURIComponent(row.entry.id)}`}
      {@const primaryHref = isPodcastFeed ? podcastEpisodesHref(row.entry.id) : entryHref}
      {@const tvLink = smartTube.resolveLink({
        url: row.entry.url,
        kind: row.entry.kind,
        itemId: hasReader ? row.entry.id : null,
        title: titlePlain[row.entry.id] ?? row.entry.title,
        channel: row.entry.creators[0] ?? entryFeedTitles[row.entry.id] ?? null,
        preferServerResume: hasReader,
      })}
      {@const dearrowState = dearrow.resolve({
        url: row.entry.url,
        originalTitle: titlePlain[row.entry.id] ?? row.entry.title,
        originalThumbnailUrl: row.entry.thumbnail_url,
        titleHtml: titleHtml[row.entry.id],
      })}
      {@const plainTitle = dearrowState.title}
      {@const resolvedTitleHtml = dearrowState.titleHtml}
      {@const creatorText = row.entry.creators.join(', ')}
      {@const isCircularTile = circularPortrait && showLabels && row.entry.kind === 'artist'}
      {@const itemAspect = aspectForEntryKind(row.entry.kind)}
      {@const useContain = showLabels && !isCircularTile && itemAspect !== aspect}
      {@const focalTop = isPortraitFocalKind(row.entry.kind)}
      {@const sleeveKicker = row.entry.release_year
        ? `${entryKindLabel(row.entry.kind)} · ${row.entry.release_year}`
        : entryKindLabel(row.entry.kind)}

      {#if showLabels}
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
            onclick={tvLink.onclick}
          >
            <ArtworkTileFrame
              src={dearrowState.thumbnailUrl}
              fallbackSrc={dearrowState.fallbackThumbnailUrl}
              showLabels={true}
              aspect={isCircularTile ? 'square' : aspect}
              fit={useContain ? 'contain' : 'cover'}
              {focalTop}
              circular={isCircularTile}
              title={plainTitle}
            />
          </a>

          <div class="visual-grid-caption catalog-caption">
            <div class="catalog-title-row">
              <a
                class="visual-grid-title catalog-title-link"
                href={primaryHref}
                onclick={tvLink.onclick}
              >
                <MathTitle html={resolvedTitleHtml} text={plainTitle} />{#if tvLink.canCast}<TvCastMark
                    deviceName={tvLink.deviceName}
                  />{/if}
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

            <div class="visual-grid-meta catalog-meta-row">
              <span class="visual-grid-meta-text catalog-meta-text">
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

              {#if isPodcastFeed || tvLink.canCast}
                <a
                  class="badge aux-badge-link"
                  href={entryHref}
                  aria-label={`Details for ${plainTitle}`}
                >
                  Details
                </a>
              {/if}
              {#if hasReader}
                <a
                  class="badge aux-badge-link"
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
              src={dearrowState.thumbnailUrl}
              fallbackSrc={dearrowState.fallbackThumbnailUrl}
              showLabels={false}
              {aspect}
              fit="cover"
              {focalTop}
              title={plainTitle}
              titleHtml={resolvedTitleHtml}
              kicker={sleeveKicker}
              subtitle={creatorText}
            />

            <a
              class="visual-gallery-cover-link catalog-gallery-cover-link"
              href={primaryHref}
              aria-label={buildGalleryAriaLabel(row, plainTitle, tvLink.canCast)}
              onclick={tvLink.onclick}
            >
              <span class="sr-only">{plainTitle}</span>
            </a>

            <div class="visual-gallery-scrim" aria-hidden="true">
              <span class="visual-scrim-title">
                <MathTitle html={resolvedTitleHtml} text={plainTitle} />{#if tvLink.canCast}<TvCastMark
                    variant="scrim"
                  />{/if}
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
                  <span class="visual-scrim-sub">
                    {#if creatorText}{creatorText}{/if}{#if creatorText && row.entry.release_year}{' · '}{/if}{#if row.entry.release_year}{row.entry.release_year}{/if}
                  </span>
                {:else}
                  <span class="visual-scrim-sub">{entryKindLabel(row.entry.kind)}</span>
                {/if}
              </span>
            </div>

            {#if isPodcastFeed || hasReader || tvLink.canCast || showRemove}
              <div class="visual-gallery-actions catalog-gallery-actions">
                {#if isPodcastFeed || tvLink.canCast}
                  <a
                    class="art-overlay-btn"
                    href={entryHref}
                    aria-label={`Details for ${plainTitle}`}
                  >
                    Details
                  </a>
                {/if}
                {#if hasReader}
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
  <div
    class="catalog-tier-sections"
    data-catalog-view="grid"
    data-grid-labels={showLabels ? 'on' : 'off'}
    data-grid-columns={columns ?? undefined}
  >
    {#each tierGroups as group, idx (group.key)}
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
        {@render tileList(group.rows, false, idx === 0)}
      </section>
    {/each}
  </div>
{:else}
  {@render tileList(rows, true, true)}
{/if}

<style>
  .catalog-tile {
    min-width: 0;
  }

  .catalog-title-row {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 0.25rem;
    min-width: 0;
    max-width: 100%;
  }

  ul.catalog-visual-grid[data-tile-density="micro"] .catalog-title-row {
    flex-wrap: wrap;
    gap: 0.15rem;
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

  @media (pointer: coarse) {
    .catalog-remove-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }
</style>
