<script lang="ts">
  import type { RankedEntryRow, TierLetter } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { resolveCatalogEntryPresentation } from '../lib/utils/catalogEntryPresentation';
  import { entryKindLabel } from '../lib/utils/format';
  import {
    groupRowsByTier,
    resolveEntryTileFraming,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import CreatorLinks from './CreatorLinks.svelte';
  import VisualGridList from './VisualGridList.svelte';
  import VisualGridTile from './VisualGridTile.svelte';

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
  <VisualGridList
    class="catalog-visual-grid"
    {showLabels}
    {aspect}
    {columns}
    {tileDensity}
    {scopeKey}
    onGridLayout={observeCols ? onGridLayout : undefined}
    emitGridDataAttrs={withViewAttr}
    data-catalog-view={withViewAttr ? 'grid' : undefined}
  >
    {#each listRows as row (row.entry.id)}
      {@const p = resolveCatalogEntryPresentation(row.entry, {
        subscribedFeedIds,
        readerItemIds,
        titlePlain,
        titleHtml,
        entryFeedTitles,
        openReaderOnPrimary: false,
      })}
      {@const creatorText = row.entry.creators.join(', ')}
      {@const framing = resolveEntryTileFraming({
        entryKind: row.entry.kind,
        gridAspect: aspect,
        showLabels,
        circularArtist: circularPortrait,
      })}
      {@const sleeveKicker = row.entry.release_year
        ? `${entryKindLabel(row.entry.kind)} · ${row.entry.release_year}`
        : entryKindLabel(row.entry.kind)}
      {@const hasGalleryActions =
        p.isPodcastFeed || p.hasReader || p.tvLink.canCast || showRemove}

      {#snippet catalogGalleryActions()}
        {#if p.isPodcastFeed || p.tvLink.canCast}
          <a
            class="art-overlay-btn"
            href={p.entryHref}
            aria-label={`Details for ${p.title}`}
          >
            Details
          </a>
        {/if}
        {#if p.hasReader}
          <a
            class="art-overlay-btn"
            href={p.readerHref}
            aria-label={`Read ${p.title}`}
          >
            Read →
          </a>
        {/if}
        {#if showRemove}
          <button
            type="button"
            class="art-overlay-btn"
            aria-label={`Remove ${p.title} from list`}
            title="Remove from list"
            onclick={() => onRemove?.(row.entry.id, p.title)}
          >
            ×
          </button>
        {/if}
      {/snippet}

      {#snippet catalogRemoveButton()}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-danger-quiet catalog-remove-btn"
          aria-label={`Remove ${p.title} from list`}
          title="Remove from list"
          onclick={() => onRemove?.(row.entry.id, p.title)}
        >
          ×
        </button>
      {/snippet}

      <VisualGridTile
        {showLabels}
        classPrefix="catalog"
        circular={framing.circular}
        href={p.href}
        onLinkClick={p.tvLink.onclick}
        title={p.title}
        titleHtml={p.titleHtml}
        canCastTv={p.tvLink.canCast}
        tvDeviceName={p.tvLink.deviceName}
        galleryAriaLabel={!showLabels ? buildGalleryAriaLabel(row, p.title, p.tvLink.canCast) : undefined}
        data-entry-id={row.entry.id}
        artwork={{
          src: p.thumbnailUrl,
          fallbackSrc: p.fallbackThumbnailUrl,
          aspect: framing.aspect,
          fit: framing.fit,
          focalTop: framing.focalTop,
          kicker: sleeveKicker,
          subtitle: creatorText,
        }}
        titleTrailing={showRemove ? catalogRemoveButton : undefined}
        galleryActions={hasGalleryActions ? catalogGalleryActions : undefined}
      >
        {#snippet captionMeta()}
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

            {#if p.isPodcastFeed || p.tvLink.canCast}
              <a
                class="badge aux-badge-link"
                href={p.entryHref}
                aria-label={`Details for ${p.title}`}
              >
                Details
              </a>
            {/if}
            {#if p.hasReader}
              <a
                class="badge aux-badge-link"
                href={p.readerHref}
              >
                Read →
              </a>
            {/if}
          </div>
        {/snippet}

        {#snippet scrimMeta()}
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
        {/snippet}
      </VisualGridTile>
    {/each}
  </VisualGridList>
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
