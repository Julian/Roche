<script lang="ts">
  import type {
    ConsumptionLogView,
    ConsumptionStatus,
    TierLetter,
  } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { resolveCatalogEntryPresentation } from '../lib/utils/catalogEntryPresentation';
  import {
    consumptionStatusLabel,
    entryKindLabel,
    formatMonthDay,
    statusBadgeClass,
  } from '../lib/utils/format';
  import {
    observeGridColumns,
    resolveEntryTileFraming,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import CreatorLinks from './CreatorLinks.svelte';
  import MathTitle from './MathTitle.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface DiaryMonthGroup {
    label: string;
    entries: ConsumptionLogView[];
  }

  interface Props {
    monthGroups: DiaryMonthGroup[];
    scopeKey?: string | null;
    showLabels: boolean;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    onGridLayout?: (layout: ObservedGridLayout) => void;
    aspect: ArtworkAspect;
    circularArtist?: boolean;
    diaryTiers?: Record<string, TierLetter>;
    artistLinks?: Record<string, string>;
    readerItemIds?: ReadonlySet<string>;
    subscribedFeedIds?: ReadonlySet<string>;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    entryFeedTitles?: Record<string, string>;
    returnTo: string;
  }

  let {
    monthGroups,
    scopeKey = null,
    showLabels,
    columns = null,
    tileDensity = 'regular',
    onGridLayout,
    aspect,
    circularArtist = false,
    diaryTiers = {},
    artistLinks = {},
    readerItemIds = new Set(),
    subscribedFeedIds = new Set(),
    titleHtml = {},
    titlePlain = {},
    entryFeedTitles = {},
    returnTo,
  }: Props = $props();

  let layoutClass = $derived(showLabels ? 'is-grid' : 'is-gallery');

  function onDarkStatusClass(status: ConsumptionStatus): string {
    switch (status) {
      case 'started':
        return 'on-dark-status-started';
      case 'abandoned':
        return 'on-dark-status-abandoned';
      case 'consumed':
        return 'on-dark-status-finished';
    }
  }

  function buildGalleryAriaLabel(
    log: ConsumptionLogView,
    plainTitle: string,
    dateLabel: string,
    tier: TierLetter | undefined,
    canCastTv: boolean,
    feedTitle: string | null,
  ): string {
    const parts: string[] = [plainTitle];
    if (log.entry.creators.length > 0) {
      parts.push(log.entry.creators.join(', '));
    }
    if (feedTitle) {
      parts.push(feedTitle);
    }
    if (dateLabel) {
      parts.push(dateLabel);
    }
    if (log.status !== 'consumed') {
      parts.push(consumptionStatusLabel(log.status));
    } else if (tier) {
      parts.push(`Tier ${tier}`);
    }
    if (canCastTv) {
      parts.push(`casts to ${smartTube.activeDeviceLabel}`);
    }
    return parts.join(' — ');
  }
</script>

<div
  class="diary-visual-months"
  data-diary-view="grid"
  data-diary-aspect={aspect}
  data-grid-labels={showLabels ? 'on' : 'off'}
  data-grid-columns={columns ?? undefined}
>
  {#each monthGroups as group, idx (`${idx}-${group.label}`)}
    {@const headingId = `diary-month-heading-${idx}`}
    <section class="diary-month-section" aria-labelledby={headingId}>
      <h3 id={headingId} class="tier-divider-head diary-month-head">
        <span class="tier-divider-label">{group.label}</span>
        <span class="tier-divider-count">{group.entries.length}</span>
        <span class="tier-divider-rule" aria-hidden="true"></span>
      </h3>

      <ul
        class={`visual-grid-list diary-visual-grid ${layoutClass} is-aspect-${aspect}`}
        class:has-custom-columns={columns !== null}
        style={columns !== null ? `--grid-columns: ${columns}` : undefined}
        data-tile-density={tileDensity}
        use:observeGridColumns={{
          onLayout: idx === 0 ? onGridLayout : undefined,
          key: `${scopeKey ?? ''}:${showLabels}:${aspect}:${columns ?? 'auto'}`,
        }}
      >
        {#each group.entries as log (log.id)}
          {@const tier = diaryTiers[log.entry.id]}
          {@const p = resolveCatalogEntryPresentation(log.entry, {
            subscribedFeedIds,
            readerItemIds,
            returnTo,
            titlePlain,
            titleHtml,
            entryFeedTitles,
          })}
          {@const dateLabel = formatMonthDay(log.ts)}
          {@const creatorText = log.entry.creators.join(', ')}
          {@const gallerySubtitle = [creatorText, p.feedTitle].filter(Boolean).join(' · ')}
          {@const framing = resolveEntryTileFraming({
            entryKind: log.entry.kind,
            gridAspect: aspect,
            showLabels,
            circularArtist,
          })}
          {@const sleeveKicker = [dateLabel, entryKindLabel(log.entry.kind)]
            .filter(Boolean)
            .join(' · ')}

          {#if showLabels}
            <li
              class="diary-tile visual-grid-tile is-grid"
              class:is-circular-artist={framing.circular}
              data-log-id={log.id}
              data-entry-id={log.entry.id}
            >
              <a
                class="visual-grid-art-link"
                href={p.href}
                tabindex="-1"
                aria-hidden="true"
                onclick={p.tvLink.onclick}
              >
                <ArtworkTileFrame
                  src={p.thumbnailUrl}
                  fallbackSrc={p.fallbackThumbnailUrl}
                  showLabels={true}
                  aspect={framing.aspect}
                  fit={framing.fit}
                  focalTop={framing.focalTop}
                  circular={framing.circular}
                  title={p.title}
                />
              </a>

              <div class="visual-grid-caption diary-grid-caption">
                <a
                  class="visual-grid-title diary-grid-title"
                  href={p.href}
                  onclick={p.tvLink.onclick}
                >
                  <MathTitle html={p.titleHtml} text={p.title} />{#if p.tvLink.canCast}<TvCastMark
                      deviceName={p.tvLink.deviceName}
                    />{/if}
                </a>

                <div class="visual-grid-meta diary-grid-meta">
                  <span class="diary-grid-date">{dateLabel}</span>
                  <span class="visual-grid-meta-text diary-grid-meta-text">
                    {#if log.entry.creators.length > 0}<CreatorLinks
                        creators={log.entry.creators}
                        {artistLinks}
                      />{#if p.feedTitle} · {p.feedTitle}{/if}{:else if p.feedTitle}{p.feedTitle}{:else}{entryKindLabel(log.entry.kind)}{/if}
                  </span>
                  {#if log.status !== 'consumed'}
                    <span class={`badge ${statusBadgeClass(log.status)}`}>
                      {consumptionStatusLabel(log.status)}
                    </span>
                  {:else if tier}
                    <span class={`tier-pill tier-pill-compact tier-${tier}`}>
                      <span class="sr-only">Tier </span>{tier}
                    </span>
                  {/if}
                  {#if p.tvLink.canCast}
                    <a
                      class="badge aux-badge-link"
                      href={p.href}
                      aria-label={`Details for ${p.title}`}
                    >
                      Details
                    </a>
                  {/if}
                </div>
              </div>
            </li>
          {:else}
            <li
              class="diary-tile is-gallery"
              data-log-id={log.id}
              data-entry-id={log.entry.id}
            >
              <div class="visual-gallery-surface diary-gallery-surface">
                <ArtworkTileFrame
                  src={p.thumbnailUrl}
                  fallbackSrc={p.fallbackThumbnailUrl}
                  showLabels={false}
                  aspect={framing.aspect}
                  fit={framing.fit}
                  focalTop={framing.focalTop}
                  title={p.title}
                  titleHtml={p.titleHtml}
                  kicker={sleeveKicker}
                  subtitle={gallerySubtitle}
                />

                <a
                  class="visual-gallery-cover-link diary-gallery-cover-link"
                  href={p.href}
                  aria-label={buildGalleryAriaLabel(log, p.title, dateLabel, tier, p.tvLink.canCast, p.feedTitle)}
                  onclick={p.tvLink.onclick}
                >
                  <span class="sr-only">{p.title}</span>
                </a>

                {#if p.tvLink.canCast}
                  <div class="visual-gallery-actions diary-gallery-actions">
                    <a
                      class="art-overlay-btn"
                      href={p.href}
                      aria-label={`Details for ${p.title}`}
                    >
                      Details
                    </a>
                  </div>
                {/if}

                <div class="visual-gallery-scrim" aria-hidden="true">
                  <span class="visual-scrim-title">
                    <MathTitle html={p.titleHtml} text={p.title} />{#if p.tvLink.canCast}<TvCastMark
                        variant="scrim"
                      />{/if}
                  </span>
                  <span class="visual-scrim-meta">
                    {#if dateLabel}
                      <span class="diary-scrim-date">{dateLabel}</span>
                    {/if}
                    {#if log.status !== 'consumed'}
                      <span class={`badge ${onDarkStatusClass(log.status)}`}>
                        {consumptionStatusLabel(log.status)}
                      </span>
                    {:else if tier}
                      <span class={`tier-pill tier-pill-compact on-dark-tier-${tier}`}>
                        {tier}
                      </span>
                    {/if}
                    <span class="visual-scrim-sub">
                      {gallerySubtitle || entryKindLabel(log.entry.kind)}
                    </span>
                  </span>
                </div>
              </div>
            </li>
          {/if}
        {/each}
      </ul>
    </section>
  {/each}
</div>

<style>
  .diary-month-section:first-child > .diary-month-head {
    margin-top: 0.35rem;
  }

  .diary-tile {
    min-width: 0;
  }

  .diary-grid-date {
    font-family: var(--mono);
    font-size: 0.72rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
    flex-shrink: 0;
  }

  .diary-scrim-date {
    font-family: var(--mono);
    font-size: 0.71rem;
    color: #ede5d6;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
    flex-shrink: 0;
  }
</style>
