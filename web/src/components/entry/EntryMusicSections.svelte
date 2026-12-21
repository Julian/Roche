<script lang="ts">
  import { untrack } from 'svelte';
  import type {
    AlbumTrack,
    CatalogEntry,
    DiscographyAlbum,
    EntryDetailRichPayload,
    TierLetter,
  } from '../../lib/api/types';
  import { formatTrackDuration } from '../../lib/utils/dates';
  import {
    buildEntryReturnHref,
    computeDiscogTypeCounts,
    formatReleaseMeta,
    resolveEntryChildHref,
    trackSpotifyUrl,
    type UnifiedDiscogItem,
  } from '../../lib/utils/entryDetail';
  import {
    faviconInitial,
    releaseTypeLabel,
    releaseTypePluralLabel,
  } from '../../lib/utils/format';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';

  interface Props {
    data: EntryDetailRichPayload;
    isArtist: boolean;
    albumTracks: AlbumTrack[];
    unifiedDiscography: UnifiedDiscogItem[];
    artistOtherWorks: CatalogEntry[];
    discogSummaryCount: string;
    returnPathname: string;
    addingKeys: Record<string, boolean>;
    failedImages: Record<string, boolean>;
    onImageFailed: (url: string | null | undefined) => void;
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
    failedImages,
    onImageFailed,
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

  let entry = $derived(data.detail.entry);
  let childReaderIds = $derived(new Set(data.child_reader_item_ids ?? []));
  let hasMultiDisc = $derived(new Set(albumTracks.map((t) => t.disc)).size > 1);
  let discogTypeCounts = $derived(computeDiscogTypeCounts(unifiedDiscography));
  let visibleDiscography = $derived(
    discogTypeFilter === 'all'
      ? unifiedDiscography
      : unifiedDiscography.filter((item) => item.release_type === discogTypeFilter),
  );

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

  function hasValidImage(url: string | null | undefined): url is string {
    return Boolean(url && !failedImages[url]);
  }
</script>

{#snippet discoArt(thumbnailUrl: string | null | undefined, cardTitle: string)}
  {#if hasValidImage(thumbnailUrl)}
    <img
      class="disco-art"
      src={thumbnailUrl}
      alt=""
      loading="lazy"
      referrerpolicy="no-referrer"
      onerror={() => onImageFailed(thumbnailUrl)}
    />
  {:else}
    <div class="disco-art disco-art-placeholder" aria-hidden="true">
      {faviconInitial(cardTitle)}
    </div>
  {/if}
{/snippet}

{#snippet libraryDiscoCard(
  child: CatalogEntry,
  releaseType: string,
  tier: TierLetter | undefined,
  includeDataAttr = false,
  customHref?: string,
)}
  <li class="disco-card">
    <a
      class="disco-link"
      href={customHref ?? buildEntryReturnHref(child.id, returnPathname)}
      data-disco-entry-id={includeDataAttr ? child.id : undefined}
    >
      {@render discoArt(child.thumbnail_url, data.child_title_plain[child.id] ?? child.title)}
      <div class="disco-body">
        <div class="disco-title">
          <MathTitle
            html={data.child_title_html[child.id]}
            text={data.child_title_plain[child.id] ?? child.title}
          />
        </div>
        <div class="disco-sub byline-tabular">
          {formatReleaseMeta(releaseType, child.release_year, child.kind)}
        </div>
        <div class="disco-footer">
          {#if tier}
            <span class="tier-pill tier-{tier}">
              <span class="sr-only">Tier </span>{tier}
            </span>
          {:else}
            <span class="disco-status">In library</span>
          {/if}
        </div>
      </div>
    </a>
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

      <ul class="discography-grid">
        {#each visibleDiscography as item (item.key)}
          {#if item.source === 'library' && item.child}
            {@render libraryDiscoCard(item.child, item.release_type, item.tier, true)}
          {:else if item.external}
            {@const album = item.external}
            {@const cleanAlbumTitle = item.displayTitle}
            {@const isAdding = Boolean(addingKeys[item.key])}
            {@const typeLbl = releaseTypeLabel(item.release_type)}
            <li class="disco-card is-external">
              <button
                type="button"
                class="disco-add-card"
                disabled={isAdding}
                aria-busy={isAdding}
                aria-label={`Add ${cleanAlbumTitle} (${typeLbl}${album.release_year ? `, ${album.release_year}` : ''}) to library`}
                onclick={() => onAddExternalAlbum(album, item.key)}
              >
                {@render discoArt(album.thumbnail_url, cleanAlbumTitle)}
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
      <ul class="discography-grid">
        {#each artistOtherWorks as child (child.id)}
          {@render libraryDiscoCard(child, child.kind, data.child_tiers[child.id])}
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
    <ul class="discography-grid">
      {#each data.detail.children.slice(0, 100) as child (child.id)}
        {@render libraryDiscoCard(
          child,
          child.kind,
          data.child_tiers[child.id],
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
    list-style: none;
    padding: 0;
    margin: 0;
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(10.5rem, 1fr));
    gap: 0.9rem;
  }

  .disco-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 3px;
    display: flex;
    flex-direction: column;
    transition: border-color 0.15s ease, background-color 0.15s ease;
  }

  .disco-card:hover,
  .disco-card:focus-within {
    border-color: var(--ink-soft);
  }

  .disco-card.is-external {
    background: transparent;
    border-style: dashed;
    border-color: var(--rule);
  }

  .disco-card.is-external:hover,
  .disco-card.is-external:focus-within {
    background: var(--paper-deep);
    border-color: var(--ink-soft);
  }

  .disco-link,
  .disco-add-card {
    text-decoration: none;
    color: inherit;
    display: flex;
    flex-direction: column;
    flex: 1;
    padding: 0.55rem;
    gap: 0.45rem;
    background: transparent;
    border: none;
    text-align: left;
    font: inherit;
    cursor: pointer;
    width: 100%;
    border-radius: 2px;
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

  .disco-art {
    width: 100%;
    aspect-ratio: 1;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule-soft);
    display: block;
    transition: opacity 0.15s ease;
  }

  .disco-card.is-external .disco-art {
    opacity: 0.88;
  }

  .disco-card.is-external:hover .disco-art,
  .disco-card.is-external:focus-within .disco-art {
    opacity: 1;
  }

  .disco-art-placeholder {
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper);
    color: var(--ink-faint);
    font-family: var(--display);
    font-style: italic;
    font-size: 2.35rem;
  }

  .disco-body {
    display: flex;
    flex-direction: column;
    flex: 1;
    gap: 0.22rem;
  }

  .disco-title {
    font-family: var(--display);
    font-size: 0.92rem;
    line-height: 1.25;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  .disco-sub {
    font-size: 0.76rem;
    color: var(--ink-faint);
    line-height: 1.3;
  }

  .disco-footer {
    margin-top: auto;
    padding-top: 0.35rem;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.35rem;
    min-height: 1.5rem;
  }

  .disco-status {
    font-size: 0.72rem;
    font-weight: 500;
    color: var(--ink-soft);
  }

  .disco-add-cue {
    font-size: 0.76rem;
    font-weight: 500;
    color: var(--ink-soft);
    transition: color 0.15s ease;
  }

  .disco-card.is-external:hover .disco-add-cue,
  .disco-card.is-external:focus-within .disco-add-cue {
    color: var(--accent);
  }

  @media (max-width: 600px) {
    ul.discography-grid {
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 0.65rem;
    }
  }
</style>
