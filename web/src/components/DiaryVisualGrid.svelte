<script lang="ts">
  import type {
    ConsumptionLogView,
    ConsumptionStatus,
    EntryKind,
    TierLetter,
  } from '../lib/api/types';
  import { galleryDensity } from '../lib/stores/galleryDensity.svelte';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import {
    consumptionStatusLabel,
    entryKindLabel,
    formatMonthDay,
    statusBadgeClass,
  } from '../lib/utils/format';
  import {
    aspectForEntryKind,
    countRowKinds,
    isPortraitFocalKind,
    parseEntryKind,
    resolveCollectionAspect,
    resolveDominantListKind,
    type ArtworkAspect,
  } from '../lib/utils/viewMode';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import CreatorLinks from './CreatorLinks.svelte';
  import MathTitle from './MathTitle.svelte';

  export interface DiaryMonthGroup {
    label: string;
    entries: ConsumptionLogView[];
  }

  interface Props {
    monthGroups: DiaryMonthGroup[];
    mode: 'grid' | 'gallery';
    kindParam?: string;
    circularArtist?: boolean;
    pageKindCounts?: ReadonlyArray<readonly [EntryKind, number]>;
    diaryTiers?: Record<string, TierLetter>;
    artistLinks?: Record<string, string>;
    subscribedFeedIds?: ReadonlySet<string>;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    returnTo: string;
  }

  let {
    monthGroups,
    mode,
    kindParam = '',
    circularArtist = false,
    pageKindCounts,
    diaryTiers = {},
    artistLinks = {},
    subscribedFeedIds = new Set(),
    titleHtml = {},
    titlePlain = {},
    returnTo,
  }: Props = $props();

  let effectiveDominantKind = $derived.by<EntryKind | null>(() => {
    const explicitKind = parseEntryKind(kindParam);
    if (explicitKind) return explicitKind;
    const kindCounts = pageKindCounts ?? countRowKinds(monthGroups.flatMap((g) => g.entries));
    return resolveDominantListKind({ kindCounts });
  });

  let aspect = $derived.by<ArtworkAspect>(() => {
    if (effectiveDominantKind) return aspectForEntryKind(effectiveDominantKind);
    const kindCounts = pageKindCounts ?? countRowKinds(monthGroups.flatMap((g) => g.entries));
    return resolveCollectionAspect(null, kindCounts);
  });

  let isCircularArtistGrid = $derived(
    mode === 'grid' && (circularArtist || effectiveDominantKind === 'artist'),
  );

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
  ): string {
    const parts: string[] = [plainTitle];
    if (log.entry.creators.length > 0) {
      parts.push(log.entry.creators.join(', '));
    }
    if (dateLabel) {
      parts.push(dateLabel);
    }
    if (log.status !== 'consumed') {
      parts.push(consumptionStatusLabel(log.status));
    } else if (tier) {
      parts.push(`Tier ${tier}`);
    }
    return parts.join(' — ');
  }
</script>

<div
  class="diary-visual-months"
  data-diary-view={mode}
  data-diary-aspect={aspect}
  data-gallery-density={mode === 'gallery' ? galleryDensity.value : undefined}
>
  {#each monthGroups as group, idx (`${idx}-${group.label}`)}
    {@const headingId = `diary-month-heading-${idx}`}
    <section class="diary-month-section" aria-labelledby={headingId}>
      <h3 id={headingId} class="tier-divider-head diary-month-head">
        <span class="tier-divider-label">{group.label}</span>
        <span class="tier-divider-count">{group.entries.length}</span>
        <span class="tier-divider-rule" aria-hidden="true"></span>
      </h3>

      <ul class={`visual-grid-list diary-visual-grid is-${mode} is-aspect-${aspect}`}>
        {#each group.entries as log (log.id)}
          {@const tier = diaryTiers[log.entry.id]}
          {@const plainTitle = titlePlain[log.entry.id] ?? log.entry.title}
          {@const entryHref = resolveCatalogEntryHref(log.entry, {
            subscribedFeedIds,
            returnTo,
          })}
          {@const dateLabel = formatMonthDay(log.ts)}
          {@const creatorText = log.entry.creators.join(', ')}
          {@const itemAspect = aspectForEntryKind(log.entry.kind)}
          {@const isCircularTile = isCircularArtistGrid && log.entry.kind === 'artist'}
          {@const useContain = mode === 'grid' && !isCircularTile && itemAspect !== aspect}
          {@const focalTop = isPortraitFocalKind(log.entry.kind)}
          {@const sleeveKicker = [dateLabel, entryKindLabel(log.entry.kind)]
            .filter(Boolean)
            .join(' · ')}

          {#if mode === 'grid'}
            <li
              class="diary-tile visual-grid-tile is-grid"
              class:is-circular-artist={isCircularTile}
              data-log-id={log.id}
              data-entry-id={log.entry.id}
            >
              <a
                class="visual-grid-art-link"
                href={entryHref}
                tabindex="-1"
                aria-hidden="true"
              >
                <ArtworkTileFrame
                  src={log.entry.thumbnail_url}
                  mode="grid"
                  aspect={isCircularTile ? 'square' : aspect}
                  fit={useContain ? 'contain' : 'cover'}
                  {focalTop}
                  circular={isCircularTile}
                  title={plainTitle}
                />
              </a>

              <div class="diary-grid-caption">
                <a class="visual-grid-title diary-grid-title" href={entryHref}>
                  <MathTitle html={titleHtml[log.entry.id]} text={plainTitle} />
                </a>

                <div class="visual-grid-meta diary-grid-meta">
                  <span class="diary-grid-date">{dateLabel}</span>
                  <span class="visual-grid-meta-text diary-grid-meta-text">
                    {#if log.entry.creators.length > 0}<CreatorLinks
                        creators={log.entry.creators}
                        {artistLinks}
                      />{:else}{entryKindLabel(log.entry.kind)}{/if}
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
                  src={log.entry.thumbnail_url}
                  mode="gallery"
                  {aspect}
                  fit="cover"
                  {focalTop}
                  title={plainTitle}
                  titleHtml={titleHtml[log.entry.id]}
                  kicker={sleeveKicker}
                  subtitle={creatorText}
                />

                <a
                  class="visual-gallery-cover-link diary-gallery-cover-link"
                  href={entryHref}
                  aria-label={buildGalleryAriaLabel(log, plainTitle, dateLabel, tier)}
                >
                  <span class="sr-only">{plainTitle}</span>
                </a>

                <div class="visual-gallery-scrim" aria-hidden="true">
                  <span class="visual-scrim-title">
                    <MathTitle html={titleHtml[log.entry.id]} text={plainTitle} />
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
                    <span class="diary-scrim-sub">
                      {creatorText || entryKindLabel(log.entry.kind)}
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

  .diary-grid-caption {
    display: flex;
    flex-direction: column;
    gap: 0.14rem;
    min-width: 0;
  }

  .diary-tile.is-circular-artist .diary-grid-caption {
    text-align: center;
    align-items: center;
  }

  .diary-tile.is-circular-artist .diary-grid-meta {
    justify-content: center;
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

  .diary-scrim-sub {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
</style>
