<script lang="ts">
  import { untrack } from 'svelte';
  import type { EntryDetailRichPayload, WebExternalLink } from '../../lib/api/types';
  import type { DeArrowOverrideScope } from '../../lib/stores/dearrow.svelte';
  import { formatAlbumTotalDuration, formatShortDate } from '../../lib/utils/dates';
  import { podcastEpisodesHref } from '../../lib/utils/entryDetail';
  import {
    entryKindLabel,
    faviconInitial,
    isIconAssetUrl,
  } from '../../lib/utils/format';
  import { createFallbackImageState } from '../../lib/utils/fallbackImage.svelte';
  import { aspectForEntryKind } from '../../lib/utils/viewMode';
  import CreatorLinks from '../CreatorLinks.svelte';
  import DeArrowOriginalToggle from '../DeArrowOriginalToggle.svelte';
  import ExternalLinks from '../ExternalLinks.svelte';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';

  interface Props {
    data: EntryDetailRichPayload;
    displayTitlePlain?: string;
    displayTitleHtml?: string;
    primaryThumbnailUrl?: string | null;
    fallbackThumbnailUrl?: string | null;
    dearrowCanToggleOriginal?: boolean;
    dearrowShowingOriginal?: boolean;
    dearrowOverrideScope?: DeArrowOverrideScope;
    dearrowOverrideSummary?: string | null;
    onPrimaryThumbnailFailed?: (failedSrc: string | null) => void;
    onToggleDeArrowOriginal?: () => void;
    backHref: string;
    backLabel: string;
    isArtist: boolean;
    hideHeroArt?: boolean;
    isStarred: boolean;
    showKindEyebrow: boolean;
    entryHref: string | null;
    canCastYouTube?: boolean;
    activeTvDeviceName?: string | null;
    onTitleLinkClick?: (e: MouseEvent) => void;
    albumTrackCount: number;
    totalAlbumMs: number;
    discogSummaryCount: string;
    actionExternalLinks: WebExternalLink[];
    returnPathname: string;
    enriching: boolean;
    refreshing: boolean;
    editOpen: boolean;
    busy: boolean;
    onRefreshMetadata: () => void;
    onToggleEdit: () => void;
    onStarToggle: () => void;
    onQueueToggle: () => void;
  }

  let {
    data,
    displayTitlePlain,
    displayTitleHtml,
    primaryThumbnailUrl,
    fallbackThumbnailUrl = null,
    dearrowCanToggleOriginal = false,
    dearrowShowingOriginal = false,
    dearrowOverrideScope = 'both',
    dearrowOverrideSummary = null,
    onPrimaryThumbnailFailed,
    onToggleDeArrowOriginal,
    backHref,
    backLabel,
    isArtist,
    hideHeroArt = false,
    isStarred,
    showKindEyebrow,
    entryHref,
    canCastYouTube = false,
    activeTvDeviceName = null,
    onTitleLinkClick,
    albumTrackCount,
    totalAlbumMs,
    discogSummaryCount,
    actionExternalLinks,
    returnPathname,
    enriching,
    refreshing,
    editOpen,
    busy,
    onRefreshMetadata,
    onToggleEdit,
    onStarToggle,
    onQueueToggle,
  }: Props = $props();

  let editTriggerBtn = $state<HTMLButtonElement | null>(null);
  let bioEl = $state<HTMLDivElement | null>(null);
  let bioExpanded = $state(false);
  let bioOverflows = $state(false);

  export function focusEditButton(): void {
    editTriggerBtn?.focus();
  }

  let entry = $derived(data.detail.entry);
  let effectivePrimaryThumb = $derived(
    primaryThumbnailUrl !== undefined ? primaryThumbnailUrl : entry.thumbnail_url,
  );
  const heroImg = createFallbackImageState({
    getSrc: () => effectivePrimaryThumb,
    getFallbackSrc: () => fallbackThumbnailUrl,
    onPrimaryFailed: (failedSrc) => onPrimaryThumbnailFailed?.(failedSrc),
  });

  export function resetFailedImage(): void {
    heroImg.reset();
  }

  let resolvedTitlePlain = $derived(displayTitlePlain ?? data.title_plain);
  let resolvedTitleHtml = $derived(
    displayTitlePlain !== undefined ? displayTitleHtml : data.title_html,
  );
  let episodesHref = $derived(data.is_subscribed_feed ? podcastEpisodesHref(entry.id) : null);
  let doiVal = $derived(entry.identifiers.find((i) => i.scheme === 'doi')?.value);
  let arxivVal = $derived(entry.identifiers.find((i) => i.scheme === 'arxiv')?.value);
  let isbnVal = $derived(entry.identifiers.find((i) => i.scheme === 'isbn')?.value);

  let hasHeroImage = $derived(heroImg.hasImage);

  let isPublicationIconArt = $derived(
    entry.kind === 'publication' && isIconAssetUrl(entry.thumbnail_url),
  );
  let isPosterHero = $derived(aspectForEntryKind(entry.kind) === 'portrait');
  let showHeroArt = $derived(
    !hideHeroArt && (isArtist || (hasHeroImage && !isPublicationIconArt)),
  );
  let hasByline = $derived(
    isArtist
      ? Boolean(data.artist_subtitle || discogSummaryCount)
      : Boolean(entry.creators.length > 0 || entry.release_year || entry.published_at || albumTrackCount > 0),
  );

  let entryId = $derived(data.detail.entry.id);
  let lastEntryId = untrack(() => data.detail.entry.id);
  $effect(() => {
    if (entryId !== lastEntryId) {
      lastEntryId = entryId;
      bioExpanded = false;
      bioOverflows = false;
      heroImg.reset();
    }
  });

  $effect(() => {
    const el = bioEl;
    const summaryHtml = data.summary_html;
    if (!isArtist || !el || !summaryHtml) {
      bioOverflows = false;
      return;
    }
    const measure = () => {
      if (bioExpanded) return;
      bioOverflows = el.scrollHeight > el.clientHeight + 2;
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  });
</script>

<div class="list-detail-crumb entry-topbar">
  <nav aria-label="Breadcrumb">
    <a class="reader-back-link" href={backHref}>← {backLabel}</a>
  </nav>
  <div class="entry-topbar-utils">
    {#if data.can_refresh}
      <button
        type="button"
        class="btn btn-small btn-ghost btn-quiet"
        disabled={refreshing || enriching}
        aria-busy={refreshing || enriching}
        onclick={onRefreshMetadata}
      >
        <span class="refresh-icon-wrap" class:is-spinning={refreshing}>
          <Icons name="refresh" size={14} />
        </span>
        <span>{refreshing ? 'Refreshing…' : 'Refresh'}</span>
      </button>
    {/if}
    <button
      bind:this={editTriggerBtn}
      type="button"
      class="btn btn-small btn-ghost btn-quiet"
      aria-expanded={editOpen}
      aria-controls={editOpen ? 'entry-edit-drawer' : undefined}
      aria-label="Edit entry metadata"
      onclick={onToggleEdit}
    >
      <Icons name="pencil" size={14} />
      <span>Edit</span>
    </button>
  </div>
</div>

{#if enriching || refreshing}
  <div class="notice" role="status">
    {#if refreshing}
      Refreshing {entry.kind === 'artist' ? 'artist metadata & discography' : 'metadata'}…
    {:else if entry.kind === 'artist'}
      Fetching artist bio & discography…
    {:else if entry.kind === 'album'}
      Fetching album artwork & tracklist…
    {:else if entry.kind === 'paper'}
      Discovering paper metadata…
    {:else if entry.kind === 'book'}
      Fetching book cover & metadata…
    {:else if entry.kind === 'movie' || entry.kind === 'tv'}
      Fetching poster & metadata…
    {:else if entry.kind === 'game'}
      Fetching cover art & metadata…
    {:else}
      Refreshing metadata…
    {/if}
  </div>
{/if}

<header
  class="entry-hero"
  class:has-art={showHeroArt}
  class:is-artist-hero={isArtist}
>
  {#if isArtist && !hideHeroArt}
    {#if heroImg.hasImage && heroImg.activeSrc}
      {#key heroImg.activeSrc}
        {@const expectedSrc = heroImg.activeSrc}
        <img
          class="entry-art is-portrait"
          src={expectedSrc}
          alt=""
          referrerpolicy="no-referrer"
          onerror={() => heroImg.handleError(expectedSrc)}
        />
      {/key}
    {:else}
      <div class="entry-art is-portrait entry-art-monogram" aria-hidden="true">
        {faviconInitial(resolvedTitlePlain)}
      </div>
    {/if}
  {:else if !hideHeroArt && heroImg.hasImage && heroImg.activeSrc && !isPublicationIconArt}
    {#key heroImg.activeSrc}
      {@const expectedSrc = heroImg.activeSrc}
      <img
        class="entry-art"
        class:is-poster={isPosterHero}
        src={expectedSrc}
        alt=""
        referrerpolicy="no-referrer"
        onerror={() => heroImg.handleError(expectedSrc)}
      />
    {/key}
  {/if}

  <div class="entry-hero-main">
    {#if showKindEyebrow}
      <div class="entry-eyebrow">{entryKindLabel(entry.kind)}</div>
    {/if}

    <h2 class:entry-title-with-icon={isPublicationIconArt}>
      {#if isPublicationIconArt}
        <FeedFavicon
          title={resolvedTitlePlain}
          candidates={data.favicon_candidates}
          size="lg"
        />
      {/if}
      <span class="entry-title-text">
        {#if episodesHref}
          <a class="entry-title-link" href={episodesHref}>
            <MathTitle html={resolvedTitleHtml} text={resolvedTitlePlain} />
          </a>
        {:else if entryHref}
          <a
            class="entry-title-link"
            href={entryHref}
            target={canCastYouTube ? undefined : '_blank'}
            rel="noopener noreferrer"
            onclick={onTitleLinkClick}
          >
            <MathTitle html={resolvedTitleHtml} text={resolvedTitlePlain} />{#if canCastYouTube}<span class="title-ext-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {activeTvDeviceName?.trim() || 'TV'})</span>{:else}<span class="title-ext-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>{/if}
          </a>
        {:else}
          <MathTitle html={resolvedTitleHtml} text={resolvedTitlePlain} />
        {/if}
      </span>
    </h2>

    {#if hasByline}
      <div class="entry-byline">
        {#if isArtist}
          {#if data.artist_subtitle}
            <span class="byline-part">{data.artist_subtitle}</span>
          {/if}
          {#if discogSummaryCount}
            <span class="byline-part byline-tabular">{discogSummaryCount}</span>
          {/if}
        {:else}
          {#if data.creators_plain.length > 0}
            <span class="byline-part">
              <CreatorLinks
                creators={data.creators_plain}
                artistLinks={data.artist_links}
                returnTo={returnPathname}
              />
            </span>
          {/if}
          {#if entry.release_year}
            <span class="byline-part byline-tabular">{entry.release_year}</span>
          {:else if entry.published_at}
            <span class="byline-part">{formatShortDate(entry.published_at)}</span>
          {/if}
          {#if albumTrackCount > 0}
            <span class="byline-part byline-tabular">
              {albumTrackCount} {albumTrackCount === 1 ? 'track' : 'tracks'}
            </span>
            {#if formatAlbumTotalDuration(totalAlbumMs)}
              <span class="byline-part byline-tabular">{formatAlbumTotalDuration(totalAlbumMs)}</span>
            {/if}
          {/if}
        {/if}
      </div>
    {/if}

    {#if !isArtist && data.summary_html}
      <div class="entry-summary reader-prose">{@html data.summary_html}</div>
    {/if}

    <div class="entry-hero-sub" class:is-artist-sub={isArtist}>
      {#if doiVal || arxivVal || isbnVal || data.tags.length > 0}
        <div class="entry-facts" class:is-artist-tags={isArtist}>
          {#if doiVal}
            <a class="badge" href={`https://doi.org/${encodeURIComponent(doiVal)}`} target="_blank" rel="noopener noreferrer">
              DOI: {doiVal}<span class="sr-only"> (opens in new tab)</span>
            </a>
          {/if}
          {#if arxivVal}
            <a class="badge" href={`https://arxiv.org/abs/${encodeURIComponent(arxivVal)}`} target="_blank" rel="noopener noreferrer">
              arXiv: {arxivVal}<span class="sr-only"> (opens in new tab)</span>
            </a>
          {/if}
          {#if isbnVal}
            <span class="badge">ISBN: {isbnVal}</span>
          {/if}
          {#each data.tags as tag (tag)}
            <span class="genre-chip">{tag}</span>
          {/each}
        </div>
      {/if}

      <div class="entry-actions">
        {#if episodesHref}
          <a class="btn btn-primary btn-small" href={episodesHref}>
            {entry.kind === 'podcast' ? 'View episodes →' : 'View feed →'}
          </a>
        {/if}
        {#if data.has_reader_item}
          <a class="btn btn-primary btn-small" href={`/reader/${encodeURIComponent(entry.id)}`}>
            Open in Reader →
          </a>
        {/if}
        {#if dearrowCanToggleOriginal && onToggleDeArrowOriginal}
          <DeArrowOriginalToggle
            showingOriginal={dearrowShowingOriginal}
            size="small"
            scope={dearrowOverrideScope}
            overrideSummary={dearrowOverrideSummary}
            onclick={onToggleDeArrowOriginal}
          />
        {/if}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          class:is-starred={isStarred}
          aria-pressed={isStarred}
          disabled={busy}
          onclick={onStarToggle}
        >
          <span aria-hidden="true">{isStarred ? '★' : '☆'}</span>
          <span>{isStarred ? 'Starred' : 'Star'}</span>
        </button>
        {#if !isArtist}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            class:is-in-queue={Boolean(data.want_queue_slug)}
            aria-pressed={Boolean(data.want_queue_slug)}
            disabled={busy}
            onclick={onQueueToggle}
          >
            <Icons name={data.want_queue_slug ? 'queue_check' : 'queue_add'} size={14} />
            <span>{data.want_queue_slug ? 'In Queue' : 'Queue'}</span>
          </button>
        {/if}
        {#if actionExternalLinks.length > 0}
          <span class="controls-sep" aria-hidden="true"></span>
          <ExternalLinks links={actionExternalLinks} />
        {/if}
      </div>
    </div>
  </div>
</header>

{#if isArtist && data.summary_html}
  <section class="artist-bio-block" aria-label="Biography">
    <div
      bind:this={bioEl}
      id="artist-bio-text"
      class="entry-summary reader-prose"
      class:is-clamped={!bioExpanded}
    >
      {@html data.summary_html}
    </div>
    {#if bioOverflows || bioExpanded}
      <button
        type="button"
        class="bio-toggle-btn"
        aria-expanded={bioExpanded}
        aria-controls="artist-bio-text"
        onclick={() => {
          bioExpanded = !bioExpanded;
        }}
      >
        {bioExpanded ? 'Show less' : 'Read more'}
      </button>
    {/if}
  </section>
{/if}

<style>
  .entry-topbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.75rem;
    flex-wrap: wrap;
  }

  .entry-topbar-utils {
    display: flex;
    align-items: center;
    gap: 0.25rem;
  }

  .refresh-icon-wrap {
    display: inline-flex;
    align-items: center;
  }

  .refresh-icon-wrap.is-spinning {
    animation: spin-refresh 0.85s linear infinite;
  }

  @keyframes spin-refresh {
    from {
      transform: rotate(0deg);
    }
    to {
      transform: rotate(360deg);
    }
  }

  .entry-hero {
    display: grid;
    grid-template-columns: 1fr;
    gap: 1.35rem;
    margin-bottom: 1.5rem;
    align-items: start;
  }

  .entry-hero.has-art {
    grid-template-columns: 10.5rem minmax(0, 1fr);
  }

  .entry-hero.is-artist-hero {
    grid-template-columns: 8.75rem minmax(0, 1fr);
    align-items: center;
    gap: 1.4rem;
    margin-bottom: 1.25rem;
  }

  .entry-art {
    width: 10.5rem;
    height: auto;
    max-height: 15rem;
    object-fit: cover;
    border-radius: 3px;
    border: 1px solid var(--rule);
    box-shadow: 0 6px 18px var(--shadow-art);
  }

  .entry-art.is-poster {
    aspect-ratio: 2 / 3;
    max-height: none;
  }

  .entry-art.is-portrait {
    width: 8.75rem;
    height: 8.75rem;
    aspect-ratio: 1;
    border-radius: 50%;
    object-position: center 20%;
  }

  .entry-art-monogram {
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    color: var(--ink-faint);
    font-family: var(--display);
    font-style: italic;
    font-size: 2.8rem;
    user-select: none;
  }

  .entry-eyebrow {
    font-size: 0.7rem;
    font-weight: 600;
    letter-spacing: 0.09em;
    text-transform: uppercase;
    color: var(--ink-faint);
    margin-bottom: 0.25rem;
  }

  .entry-hero-main h2 {
    font-size: clamp(1.75rem, 2.6vw, 2.25rem);
    line-height: 1.15;
    letter-spacing: -0.015em;
    margin: 0 0 0.35rem;
  }

  .entry-hero-main h2.entry-title-with-icon {
    display: flex;
    align-items: center;
    gap: 0.55rem;
  }

  .entry-title-text {
    min-width: 0;
  }

  .entry-title-link {
    color: inherit;
    text-decoration: none;
  }

  .entry-title-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .title-ext-mark {
    font-size: 0.52em;
    vertical-align: 0.28em;
    margin-left: 0.24em;
    color: var(--ink-faint);
  }

  .entry-byline {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: 0.25rem 0;
    font-size: 0.94rem;
    color: var(--ink-soft);
    margin-bottom: 0.65rem;
  }

  .byline-part + .byline-part::before {
    content: '·';
    margin: 0 0.45rem;
    color: var(--ink-faint);
  }

  .byline-tabular {
    font-variant-numeric: lining-nums tabular-nums;
    font-feature-settings: 'lnum' 1, 'tnum' 1;
  }

  .artist-bio-block {
    margin-bottom: 1.6rem;
    padding-top: 0.2rem;
    max-width: var(--prose-measure);
  }

  .entry-summary {
    font-size: 0.95rem;
    line-height: 1.6;
    margin-bottom: 0.85rem;
    max-width: var(--prose-measure);
  }

  .artist-bio-block .entry-summary {
    margin-bottom: 0.35rem;
  }

  .entry-summary :global(p:last-child) {
    margin-bottom: 0;
  }

  .entry-summary.is-clamped {
    display: -webkit-box;
    -webkit-line-clamp: 4;
    line-clamp: 4;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  .bio-toggle-btn {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    background: none;
    border: none;
    padding: 0.2rem 0;
    font-family: inherit;
    font-size: 0.84rem;
    font-weight: 500;
    color: var(--accent);
    cursor: pointer;
  }

  .bio-toggle-btn:hover {
    text-decoration: underline;
  }

  .entry-facts {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
    margin-bottom: 0.8rem;
  }

  .entry-facts.is-artist-tags {
    margin-bottom: 0.7rem;
  }

  .genre-chip {
    display: inline-flex;
    align-items: center;
    padding: 0.12rem 0.48rem;
    font-size: 0.74rem;
    color: var(--ink-soft);
    background: transparent;
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .entry-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }

  @media (pointer: coarse) {
    .bio-toggle-btn {
      min-height: 44px;
    }
  }

  @media (max-width: 600px) {
    .entry-hero.has-art:not(.is-artist-hero) {
      grid-template-columns: 1fr;
    }

    .entry-hero.is-artist-hero {
      grid-template-columns: 5.25rem minmax(0, 1fr);
      gap: 0.25rem 0.9rem;
      align-items: center;
    }

    .entry-hero.is-artist-hero .entry-hero-main {
      display: contents;
    }

    .entry-hero.is-artist-hero .entry-hero-main > h2,
    .entry-hero.is-artist-hero .entry-hero-main > .entry-byline {
      grid-column: 2;
      margin-bottom: 0;
    }

    .entry-hero.is-artist-hero .entry-art.is-portrait {
      grid-column: 1;
      grid-row: 1 / span 2;
      width: 5.25rem;
      height: 5.25rem;
    }

    .entry-hero.is-artist-hero .entry-hero-sub.is-artist-sub {
      grid-column: 1 / -1;
      margin-top: 0.55rem;
    }

    .entry-art-monogram {
      font-size: 1.8rem;
    }
  }
</style>
