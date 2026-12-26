<script lang="ts">
  import { untrack } from 'svelte';
  import type {
    AlbumTrack,
    CatalogEntry,
    DiscographyAlbum,
    EntryDetailRichPayload,
    TierLetter,
  } from '../../lib/api/types';
  import { smartTube } from '../../lib/cast/smarttube.svelte';
  import { formatTrackDuration } from '../../lib/utils/dates';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import {
    buildEntryReturnHref,
    computeDiscogTypeCounts,
    formatReleaseMeta,
    resolveEntryChildHref,
    trackSpotifyUrl,
    type UnifiedDiscogItem,
  } from '../../lib/utils/entryDetail';
  import {
    releaseTypeLabel,
    releaseTypePluralLabel,
  } from '../../lib/utils/format';
  import {
    aspectForEntryKind,
    countRowKinds,
    isPortraitFocalKind,
    resolveCollectionAspect,
    resolveDominantListKind,
    type ArtworkAspect,
  } from '../../lib/utils/viewMode';
  import ArtworkTileFrame from '../ArtworkTileFrame.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';
  import TvCastMark from '../TvCastMark.svelte';

  interface Props {
    data: EntryDetailRichPayload;
    isArtist: boolean;
    albumTracks: AlbumTrack[];
    unifiedDiscography: UnifiedDiscogItem[];
    artistOtherWorks: CatalogEntry[];
    discogSummaryCount: string;
    returnPathname: string;
    addingKeys: Record<string, boolean>;
    onAddExternalAlbum: (album: DiscographyAlbum, cardKey: string) => void;
  }

  let {
    data,
    isArtist,
    albumTracks,
    unifiedDiscography,
    artistOtherWorks,
    discogSummaryCount,
    returnPathname,
    addingKeys,
    onAddExternalAlbum,
  }: Props = $props();

  let discogTypeFilter = $state<string>('all');
  let discogHeadingEl = $state<HTMLHeadingElement | null>(null);

  export function focusAddedRelease(entryId: string): void {
    const addedLink = document.querySelector<HTMLAnchorElement>(
      `a[data-disco-entry-id="${CSS.escape(entryId)}"]`,
    );
    if (addedLink) {
      addedLink.focus();
    } else {
      discogHeadingEl?.focus();
    }
  }

  let childReaderIds = $derived(new Set(data.child_reader_item_ids ?? []));
  let hasMultiDisc = $derived(new Set(albumTracks.map((t) => t.disc)).size > 1);
  let discogTypeCounts = $derived(computeDiscogTypeCounts(unifiedDiscography));
  let visibleDiscography = $derived(
    discogTypeFilter === 'all'
      ? unifiedDiscography
      : unifiedDiscography.filter((item) => item.release_type === discogTypeFilter),
  );

  function computeSectionAspect(children: readonly CatalogEntry[]): ArtworkAspect {
    const kindCounts = countRowKinds(children.map((entry) => ({ entry })));
    const dominantKind = resolveDominantListKind({ kindCounts });
    return resolveCollectionAspect(dominantKind, kindCounts);
  }

  let otherWorksAspect = $derived(computeSectionAspect(artistOtherWorks));
  let visibleContains = $derived(data.detail.children.slice(0, 100));
  let containsAspect = $derived(computeSectionAspect(visibleContains));

  let entryId = $derived(data.detail.entry.id);
  let lastEntryId = untrack(() => data.detail.entry.id);
  $effect(() => {
    if (entryId !== lastEntryId) {
      lastEntryId = entryId;
      discogTypeFilter = 'all';
    }
  });

  $effect(() => {
    if (
      discogTypeFilter !== 'all' &&
      !discogTypeCounts.some(([rt]) => rt === discogTypeFilter)
    ) {
      discogTypeFilter = 'all';
    }
  });
</script>

{#snippet libraryDiscoCard(
  child: CatalogEntry,
  releaseType: string,
  tier: TierLetter | undefined,
  sectionAspect: ArtworkAspect = 'square',
  includeDataAttr = false,
  customHref?: string,
)}
  {@const childDearrow = dearrow.resolveEntry(child, data.child_title_plain, data.child_title_html)}
  {@const plainTitle = childDearrow.title}
  {@const useContain = aspectForEntryKind(child.kind) !== sectionAspect}
  {@const cardHref = customHref ?? buildEntryReturnHref(child.id, returnPathname)}
  {@const hasReader = childReaderIds.has(child.id)}
  {@const tvLink = smartTube.resolveLink({
    url: child.url,
    kind: child.kind,
    itemId: hasReader ? child.id : null,
    title: data.child_title_plain[child.id] ?? child.title,
    channel: child.creators[0] ?? null,
    preferServerResume: hasReader,
  })}
  <li class="disco-tile">
    <a
      class="disco-link"
      href={cardHref}
      data-disco-entry-id={includeDataAttr ? child.id : undefined}
      onclick={tvLink.onclick}
    >
      <ArtworkTileFrame
        src={childDearrow.thumbnailUrl}
        fallbackSrc={childDearrow.fallbackThumbnailUrl}
        showLabels={true}
        aspect={sectionAspect}
        fit={useContain ? 'contain' : 'cover'}
        focalTop={isPortraitFocalKind(child.kind)}
        title={plainTitle}
      />
      <div class="disco-body">
        <div class="disco-title">
          <MathTitle html={childDearrow.titleHtml} text={plainTitle} />{#if tvLink.canCast}<TvCastMark
              deviceName={tvLink.deviceName}
            />{/if}
        </div>
        <div class="disco-sub byline-tabular">
          {formatReleaseMeta(releaseType, child.release_year, child.kind)}
        </div>
        <div class="disco-footer">
          {#if tier}
            <span class="tier-pill tier-pill-compact tier-{tier}">
              <span class="sr-only">Tier </span>{tier}
            </span>
          {:else}
            <span class="disco-status">In library</span>
          {/if}
        </div>
      </div>
    </a>
    {#if tvLink.canCast}
      <div class="disco-card-aux">
        <a
          class="meta-details-link"
          href={cardHref}
          aria-label={`Details for ${plainTitle}`}
        >
          Details
        </a>
      </div>
    {/if}
  </li>
{/snippet}

{#if albumTracks.length > 0}
  <section aria-labelledby="heading-tracklist">
    <div class="section-head">
      <h3 id="heading-tracklist">Tracklist</h3>
    </div>
    <table class="tracklist">
      <thead>
        <tr>
          <th class="track-num" scope="col">#</th>
          <th scope="col">Title</th>
          <th class="track-dur" scope="col">
            <Icons name="clock" size={14} />
            <span class="sr-only">Duration</span>
          </th>
        </tr>
      </thead>
      <tbody>
        {#each albumTracks as track, idx (`${idx}-${track.disc}-${track.number}-${track.title}`)}
          {@const prevDisc = idx > 0 ? albumTracks[idx - 1]?.disc : null}
          {#if hasMultiDisc && track.disc !== prevDisc}
            <tr class="disc-row"><td colspan="3">Disc {track.disc}</td></tr>
          {/if}
          {@const spUrl = trackSpotifyUrl(track.spotify_uri)}
          {@const cleanTrackTitle = track.title}
          <tr>
            <td class="track-num">{track.number}</td>
            <td>
              {#if track.entry_id}
                <a href={buildEntryReturnHref(track.entry_id, returnPathname)}>{cleanTrackTitle}</a>
              {:else if spUrl}
                <a href={spUrl} target="_blank" rel="noopener noreferrer">
                  {cleanTrackTitle}<span class="sr-only"> (opens in new tab)</span>
                </a>
              {:else}
                {cleanTrackTitle}
              {/if}
              {#if track.artists.length > 0}
                <span class="text-faint ml-xs">· {track.artists.join(', ')}</span>
              {/if}
            </td>
            <td class="track-dur">{formatTrackDuration(track.duration_ms)}</td>
          </tr>
        {/each}
      </tbody>
    </table>
  </section>
{/if}

{#if isArtist}
  <section class="discography-section" aria-labelledby="heading-discography">
    <div class="section-head">
      <h3 bind:this={discogHeadingEl} id="heading-discography" tabindex="-1">Discography</h3>
      {#if discogSummaryCount}
        <span class="section-meta byline-tabular">{discogSummaryCount}</span>
      {/if}
    </div>

    {#if unifiedDiscography.length === 0}
      <p class="empty disco-empty">
        No releases found for {data.title_plain} yet.{#if data.can_refresh} Try refreshing metadata to fetch their discography.{/if}
      </p>
    {:else}
      {#if discogTypeCounts.length > 1}
        <div class="pill-bar discog-filter-bar" role="group" aria-label="Filter discography by release type">
          <button
            type="button"
            class="pill"
            class:is-active={discogTypeFilter === 'all'}
            aria-pressed={discogTypeFilter === 'all'}
            onclick={() => {
              discogTypeFilter = 'all';
            }}
          >
            All <span class="pill-count">{unifiedDiscography.length}</span>
          </button>
          {#each discogTypeCounts as [rt, count] (rt)}
            <button
              type="button"
              class="pill"
              class:is-active={discogTypeFilter === rt}
              aria-pressed={discogTypeFilter === rt}
              onclick={() => {
                discogTypeFilter = rt;
              }}
            >
              {releaseTypePluralLabel(rt)} <span class="pill-count">{count}</span>
            </button>
          {/each}
        </div>
      {/if}

      <ul class="visual-grid-list discography-grid is-grid is-aspect-square">
        {#each visibleDiscography as item (item.key)}
          {#if item.source === 'library' && item.child}
            {@render libraryDiscoCard(item.child, item.release_type, item.tier, 'square', true)}
          {:else if item.external}
            {@const album = item.external}
            {@const cleanAlbumTitle = item.displayTitle}
            {@const isAdding = Boolean(addingKeys[item.key])}
            {@const typeLbl = releaseTypeLabel(item.release_type)}
            <li class="disco-tile is-external">
              <button
                type="button"
                class="disco-add-card"
                disabled={isAdding}
                aria-busy={isAdding}
                aria-label={`Add to library: ${cleanAlbumTitle} (${typeLbl}${album.release_year ? `, ${album.release_year}` : ''})`}
                onclick={() => onAddExternalAlbum(album, item.key)}
              >
                <ArtworkTileFrame
                  class="disco-external-frame"
                  src={album.thumbnail_url}
                  showLabels={true}
                  aspect="square"
                  title={cleanAlbumTitle}
                />
                <div class="disco-body">
                  <div class="disco-title">{cleanAlbumTitle}</div>
                  <div class="disco-sub byline-tabular">
                    {formatReleaseMeta(item.release_type, album.release_year)}
                  </div>
                  <div class="disco-footer">
                    <span class="disco-add-cue">
                      {#if isAdding}
                        Adding…
                      {:else}
                        <span aria-hidden="true">+</span> Add to library
                      {/if}
                    </span>
                  </div>
                </div>
              </button>
            </li>
          {/if}
        {/each}
      </ul>
    {/if}
  </section>

  {#if artistOtherWorks.length > 0}
    <section class="discography-section" aria-labelledby="heading-other-works">
      <div class="section-head">
        <h3 id="heading-other-works">Other Works</h3>
        <span class="section-meta byline-tabular">{artistOtherWorks.length}</span>
      </div>
      <ul class={`visual-grid-list discography-grid is-grid is-aspect-${otherWorksAspect}`}>
        {#each artistOtherWorks as child (child.id)}
          {@render libraryDiscoCard(
            child,
            child.kind,
            data.child_tiers[child.id],
            otherWorksAspect,
          )}
        {/each}
      </ul>
    </section>
  {/if}
{:else if data.detail.children.length > 0}
  <section class="discography-section" aria-labelledby="heading-contains">
    <div class="section-head">
      <h3 id="heading-contains">Contains</h3>
      <span class="section-meta byline-tabular">{data.detail.children.length}</span>
    </div>
    <ul class={`visual-grid-list discography-grid is-grid is-aspect-${containsAspect}`}>
      {#each visibleContains as child (child.id)}
        {@render libraryDiscoCard(
          child,
          child.kind,
          data.child_tiers[child.id],
          containsAspect,
          false,
          resolveEntryChildHref(child, {
            childReaderItemIds: childReaderIds,
            returnPathname,
          }),
        )}
      {/each}
    </ul>
    {#if data.detail.children.length > 100}
      <p class="meta mt-sm">Showing first 100 of {data.detail.children.length} items.</p>
    {/if}
  </section>
{/if}

<style>
  .byline-tabular {
    font-variant-numeric: lining-nums tabular-nums;
    font-feature-settings: 'lnum' 1, 'tnum' 1;
  }

  .disco-empty {
    margin: 0.5rem 0 0;
    text-align: left;
  }

  table.tracklist {
    width: 100%;
    border-collapse: collapse;
    font-size: 0.9rem;
    margin-bottom: 1.5rem;
  }

  table.tracklist th,
  table.tracklist td {
    padding: 0.42rem 0.5rem;
    border-bottom: 1px solid var(--rule-soft);
    text-align: left;
  }

  table.tracklist th {
    font-size: 0.72rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    border-bottom-color: var(--rule);
  }

  .track-num {
    width: 2.2rem;
    font-family: var(--mono);
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .track-dur {
    width: 3.5rem;
    text-align: right;
    font-family: var(--mono);
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .disc-row td {
    font-size: 0.74rem;
    text-transform: uppercase;
    letter-spacing: 0.1em;
    color: var(--ink-soft);
    background: var(--paper-deep);
    font-weight: 600;
  }

  .discography-section {
    margin-bottom: 1.75rem;
  }

  .section-meta {
    font-size: 0.78rem;
    color: var(--ink-faint);
  }

  .discog-filter-bar {
    margin-bottom: 0.9rem;
  }

  .pill-count {
    margin-left: 0.28rem;
    font-size: 0.72rem;
    opacity: 0.75;
    font-variant-numeric: lining-nums tabular-nums;
    font-feature-settings: 'lnum' 1, 'tnum' 1;
  }

  ul.discography-grid {
    margin-top: 0.65rem;
    align-items: start;
  }

  .disco-tile {
    min-width: 0;
  }

  .disco-link,
  .disco-add-card {
    text-decoration: none;
    color: inherit;
    display: flex;
    flex-direction: column;
    padding: 0;
    gap: 0.42rem;
    background: transparent;
    border: none;
    text-align: left;
    font: inherit;
    cursor: pointer;
    width: 100%;
    border-radius: 3px;
  }

  .disco-add-card:disabled {
    cursor: wait;
    opacity: 0.72;
  }

  .disco-link:hover .disco-title,
  .disco-link:focus-visible .disco-title {
    color: var(--accent);
    text-decoration: underline;
  }

  .disco-link:hover :global(.art-mode-grid),
  .disco-link:focus-visible :global(.art-mode-grid) {
    border-color: var(--control-border);
    box-shadow: 0 4px 12px var(--shadow-art);
  }

  .disco-add-card:not(:disabled):hover .disco-title,
  .disco-add-card:not(:disabled):focus-visible .disco-title {
    color: var(--accent);
  }

  .disco-tile.is-external :global(.disco-external-frame) {
    border-style: dashed;
    border-color: var(--rule);
    opacity: 0.88;
    transition: opacity 150ms ease, border-color 140ms ease, box-shadow 140ms ease;
  }

  .disco-add-card:not(:disabled):hover :global(.disco-external-frame),
  .disco-add-card:not(:disabled):focus-visible :global(.disco-external-frame) {
    opacity: 1;
    border-color: var(--ink-soft);
    box-shadow: 0 4px 12px var(--shadow-art);
  }

  .disco-body {
    display: flex;
    flex-direction: column;
    gap: 0.14rem;
    min-width: 0;
  }

  .disco-title {
    font-family: var(--display);
    font-size: 0.92rem;
    line-height: 1.28;
    color: var(--ink);
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
    overflow-wrap: break-word;
  }

  .disco-sub {
    font-size: 0.76rem;
    color: var(--ink-faint);
    line-height: 1.3;
  }

  .disco-card-aux {
    margin-top: 0.15rem;
    font-size: 0.76rem;
  }

  .disco-footer {
    padding-top: 0.16rem;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.35rem;
    min-height: 1.3rem;
  }

  .disco-status {
    font-size: 0.72rem;
    font-weight: 500;
    color: var(--ink-soft);
  }

  .disco-add-cue {
    font-size: 0.74rem;
    font-weight: 500;
    color: var(--ink-soft);
    transition: color 140ms ease;
  }

  .disco-add-card:not(:disabled):hover .disco-add-cue,
  .disco-add-card:not(:disabled):focus-visible .disco-add-cue {
    color: var(--accent);
  }
</style>
