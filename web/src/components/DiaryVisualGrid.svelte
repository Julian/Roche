<script lang="ts">
  import type { ConsumptionLogView, ConsumptionStatus, TierLetter } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { resolveCatalogEntryPresentation } from '../lib/utils/catalogEntryPresentation';
  import {
    consumptionStatusLabel,
    entryKindLabel,
    formatMonthDay,
    statusBadgeClass,
  } from '../lib/utils/format';
  import {
    resolveEntryTileFraming,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';
  import CreatorLinks from './CreatorLinks.svelte';
  import VisualGridList from './VisualGridList.svelte';
  import VisualGridTile from './VisualGridTile.svelte';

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

      <VisualGridList
        class="diary-visual-grid"
        {showLabels}
        {aspect}
        {columns}
        {tileDensity}
        {scopeKey}
        onGridLayout={idx === 0 ? onGridLayout : undefined}
        emitGridDataAttrs={false}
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
            exactEdition: true,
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

          {#snippet diaryGalleryActions()}
            <a class="art-overlay-btn" href={p.href} aria-label={`Details for ${p.title}`}>
              Details
            </a>
          {/snippet}

          <VisualGridTile
            {showLabels}
            classPrefix="diary"
            circular={framing.circular}
            href={p.href}
            onLinkClick={p.tvLink.onclick}
            title={p.title}
            titleHtml={p.titleHtml}
            canCastTv={p.tvLink.canCast}
            tvDeviceName={p.tvLink.deviceName}
            galleryAriaLabel={
              !showLabels
                ? buildGalleryAriaLabel(
                    log,
                    p.title,
                    dateLabel,
                    tier,
                    p.tvLink.canCast,
                    p.feedTitle,
                  )
                : undefined
            }
            data-log-id={log.id}
            data-entry-id={log.entry.id}
            artwork={{
              src: p.thumbnailUrl,
              fallbackSrc: p.fallbackThumbnailUrl,
              aspect: framing.aspect,
              fit: framing.fit,
              focalTop: framing.focalTop,
              kicker: sleeveKicker,
              subtitle: gallerySubtitle,
            }}
            galleryActions={p.tvLink.canCast ? diaryGalleryActions : undefined}
          >
            {#snippet captionMeta()}
              <div class="visual-grid-meta diary-grid-meta">
                <span class="diary-grid-date">{dateLabel}</span>
                <span class="visual-grid-meta-text diary-grid-meta-text">
                  {#if log.entry.creators.length > 0}
                    <CreatorLinks creators={log.entry.creators} {artistLinks} />{#if p.feedTitle}
                      · {p.feedTitle}
                    {/if}
                  {:else if p.feedTitle}
                    {p.feedTitle}
                  {:else}
                    {entryKindLabel(log.entry.kind)}
                  {/if}
                </span>
                {#if log.status !== 'consumed'}
                  <span class={`badge ${statusBadgeClass(log.status)}`}>
                    {consumptionStatusLabel(log.status)}
                  </span>
                {:else if tier}
                  <span class={`tier-pill tier-pill-compact tier-${tier}`}>
                    <span class="sr-only">Tier</span>{tier}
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
            {/snippet}

            {#snippet scrimMeta()}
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
            {/snippet}
          </VisualGridTile>
        {/each}
      </VisualGridList>
    </section>
  {/each}
</div>

<style>
  .diary-month-section:first-child > .diary-month-head {
    margin-top: 0.35rem;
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
