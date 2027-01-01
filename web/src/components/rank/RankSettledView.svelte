<script lang="ts">
  import type { EntryKind, RankSessionPayload } from '../../lib/api/types';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import { entryKindListTitle } from '../../lib/utils/format';
  import {
    MAX_FOCUSED_CUSTOM_ROUNDS,
    buildKeepComparingOverrides,
    buildKeepRefiningOverrides,
    formatEntryKindLabel,
  } from '../../lib/utils/rankModel';
  import { safeUsableArtworkUrl } from '../../lib/utils/urlSecurity';
  import {
    aspectForEntryKind,
    isPortraitFocalKind,
    parseEntryKind,
  } from '../../lib/utils/viewMode';
  import FallbackImg from '../FallbackImg.svelte';
  import MathTitle from '../MathTitle.svelte';

  interface Props {
    data: RankSessionPayload;
    listSlug: string;
    focusParam: string;
    kindParam?: string;
    buildRankUrl: (
      overrides: Record<string, string | number | boolean | null | undefined>,
    ) => string;
  }

  let { data, listSlug, focusParam, kindParam = '', buildRankUrl }: Props = $props();

  let collectionTitle = $derived(data.collection.title);
  let activeKind = $derived(data.kind_filter ?? parseEntryKind(kindParam));
  let queueReturnHref = $derived(
    activeKind ? `/queue?kind=${encodeURIComponent(activeKind)}` : '/queue',
  );
  let listReturnHref = $derived(
    activeKind
      ? `/lists/${encodeURIComponent(listSlug)}?kind=${encodeURIComponent(activeKind)}`
      : `/lists/${encodeURIComponent(listSlug)}`,
  );

  function kindPluralPhrase(kind: EntryKind): string {
    return kind === 'tv' ? 'TV shows' : entryKindListTitle(kind).toLowerCase();
  }

  function settledUnfocusedMessage(): string {
    if (data.total_rows < 2) {
      if (data.want) {
        return activeKind
          ? `Need at least 2 ${kindPluralPhrase(activeKind)} in your queue before prioritizing.`
          : 'Need at least 2 works in your queue before prioritizing.';
      }
      return activeKind
        ? `Need at least 2 ${kindPluralPhrase(activeKind)} in this collection before running comparisons.`
        : 'Need at least 2 works in this collection before running comparisons.';
    }
    if (data.settled_reason === 'all_pairs_covered') {
      return data.round > 0
        ? `All unskipped combinations have been reviewed after ${data.round} ${data.round === 1 ? 'round' : 'rounds'}.`
        : 'All unskipped combinations have been reviewed in this session.';
    }
    if (data.settled_reason === 'done') {
      return data.want ? 'Prioritization session paused.' : 'Ranking session paused.';
    }
    if (data.round > 0) {
      return data.want
        ? `Queue priorities are well-calibrated after ${data.round} ${data.round === 1 ? 'round' : 'rounds'}.`
        : `Rankings are well-calibrated after ${data.round} ${data.round === 1 ? 'round' : 'rounds'}.`;
    }
    return data.want ? 'Queue priorities are well-calibrated.' : 'Rankings are well-calibrated.';
  }
</script>

<section class="settled-card" aria-label={data.want ? 'Prioritization settled' : 'Ranking settled'}>
  {#if data.focus_row}
    {@const focusEntry = data.focus_row.entry}
    {@const focusDearrow = dearrow.resolveEntry(focusEntry, data.title_plain, data.title_html)}
    {@const focusAspect = aspectForEntryKind(focusEntry.kind)}
    {@const isCircular = focusEntry.kind === 'artist' || focusEntry.kind === 'channel'}
    <div class="settled-focus-head">
      <a
        class="settled-cover"
        class:is-circular={isCircular}
        class:is-portrait={focusAspect === 'portrait'}
        class:is-landscape={focusAspect === 'landscape'}
        href={`/entries/${encodeURIComponent(focusEntry.id)}`}
        aria-label={focusDearrow.title}
      >
        <FallbackImg
          src={focusDearrow.thumbnailUrl}
          fallbackSrc={focusDearrow.fallbackThumbnailUrl}
          sanitize={safeUsableArtworkUrl}
          alt=""
          draggable={false}
          class={isPortraitFocalKind(focusEntry.kind) ? 'is-focal-top' : undefined}
        >
          {#snippet fallback()}
            <span class="settled-cover-fallback" aria-hidden="true">
              {focusDearrow.title.trim().charAt(0).toUpperCase() || '·'}
            </span>
          {/snippet}
        </FallbackImg>
      </a>
      <div class="settled-focus-copy">
        <div class="album-kicker">Placement Settled · {formatEntryKindLabel(focusEntry.kind)}</div>
        <h3 class="settled-title">
          <MathTitle html={focusDearrow.titleHtml} text={focusDearrow.title} />
        </h3>
        {#if focusEntry.creators.length > 0 || focusEntry.release_year}
          <p class="settled-sub meta">
            {focusEntry.creators.join(', ')}{#if
              focusEntry.creators.length > 0 && focusEntry.release_year
            }
              ·
            {/if}{focusEntry.release_year ?? ''}
          </p>
        {/if}
        <p class="lede mb-0">
          {#if
            data.focus_is_compared &&
            data.compared_rows < data.total_rows &&
            data.focus_compared_rank !== null
          }
            Settled at <strong>#{data.focus_compared_rank}</strong> of {data.compared_rows} ranked
            {#if data.focus_compared_tier}
              ·
              <strong class="tier-{data.focus_compared_tier}">
                Tier {data.focus_compared_tier}
              </strong>
            {/if}
            {data.round > 0
              ? ` after ${data.round} comparison ${data.round === 1 ? 'round' : 'rounds'}.`
              : '.'}
          {:else if data.focus_is_compared}
            Settled at <strong>#{data.focus_row.rank}</strong> of {data.total_rows}
            {#if data.focus_row.tier}
              · <strong class="tier-{data.focus_row.tier}">Tier {data.focus_row.tier}</strong>
            {/if}
            {data.round > 0
              ? ` after ${data.round} comparison ${data.round === 1 ? 'round' : 'rounds'}.`
              : '.'}
          {:else}
            Placed in <strong>{collectionTitle}</strong>.
          {/if}
        </p>
      </div>
    </div>

    {#if data.focus_neighbors && data.focus_neighbors.length > 0}
      <div class="settled-neighbors">
        <div id="settled-neighbors-heading" class="settled-neighbors-heading">
          Neighbors in {collectionTitle}
        </div>
        <ol class="settled-neighbors-list" aria-labelledby="settled-neighbors-heading">
          {#each data.focus_neighbors as nb (nb.entry.id)}
            {@const nbDearrow = dearrow.resolveEntry(nb.entry, data.title_plain, data.title_html)}
            {@const isFocusNb = nb.entry.id === focusEntry.id}
            <li class="settled-neighbor-row" class:is-focus={isFocusNb}>
              <span class="settled-nb-rank">#{nb.rank}</span>
              <span
                class="settled-nb-thumb"
                class:is-circular={nb.entry.kind === 'artist' || nb.entry.kind === 'channel'}
              >
                <FallbackImg
                  src={nbDearrow.thumbnailUrl}
                  fallbackSrc={nbDearrow.fallbackThumbnailUrl}
                  sanitize={safeUsableArtworkUrl}
                  alt=""
                  draggable={false}
                  class={isPortraitFocalKind(nb.entry.kind) ? 'is-focal-top' : undefined}
                >
                  {#snippet fallback()}
                    <span aria-hidden="true">
                      {nbDearrow.title.trim().charAt(0).toUpperCase() || '·'}
                    </span>
                  {/snippet}
                </FallbackImg>
              </span>
              <a class="settled-nb-title" href={`/entries/${encodeURIComponent(nb.entry.id)}`}>
                <MathTitle html={nbDearrow.titleHtml} text={nbDearrow.title} />
              </a>
              {#if nb.tier}
                <span class={`tier-badge tier-${nb.tier}`}>{nb.tier}</span>
              {/if}
            </li>
          {/each}
        </ol>
      </div>
    {/if}
  {:else if data.focus_missing && focusParam}
    {#if data.want}
      <p class="lede mb-md">
        This work is not in your <strong>Queue</strong> yet. Add it to your queue from its
        <a href={`/entries/${encodeURIComponent(focusParam)}`}>entry page</a> before prioritizing
        it.
      </p>
    {:else}
      <p class="lede mb-md">
        This work is not in <strong>{collectionTitle}</strong> yet. Mark it Finished on its
        <a href={`/entries/${encodeURIComponent(focusParam)}`}>entry page</a> before ranking it.
      </p>
    {/if}
  {:else}
    <p class="lede mb-md">{settledUnfocusedMessage()}</p>
  {/if}

  <div class="flex-row">
    {#if data.want}
      <a class="btn btn-primary" href={queueReturnHref}>Back to Queue</a>
    {:else}
      <a class="btn btn-primary" href={listReturnHref}>View Ranked List</a>
    {/if}

    {#if data.focus_row && data.total_rows >= 2 && data.round < MAX_FOCUSED_CUSTOM_ROUNDS}
      <a
        class="btn"
        href={buildRankUrl(buildKeepRefiningOverrides(data.round, data.focus_row.entry.id))}
      >
        Keep Refining
      </a>
    {/if}

    {#if data.total_rows >= 2}
      <a class="btn" href={buildRankUrl(buildKeepComparingOverrides())}>Keep Comparing</a>
    {/if}

    <a class="btn btn-ghost" href="/">Home</a>
  </div>
</section>

<style>
  .settled-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 6px;
    padding: 1.5rem 1.65rem;
    max-width: 46rem;
    margin-inline: auto;
    box-shadow: 0 4px 16px rgba(0, 0, 0, 0.08);
  }

  .settled-focus-head {
    display: flex;
    align-items: center;
    gap: 1.15rem;
    margin-bottom: 1.2rem;
  }

  .settled-cover {
    width: 5.5rem;
    height: 5.5rem;
    flex-shrink: 0;
    border-radius: 5px;
    border: 1px solid var(--rule);
    overflow: hidden;
    background: var(--paper);
    display: flex;
    align-items: center;
    justify-content: center;
    text-decoration: none;
    color: var(--ink-faint);
  }

  .settled-cover.is-circular {
    border-radius: 999px;
  }

  .settled-cover.is-portrait {
    width: 4.6rem;
    height: 6.6rem;
  }

  .settled-cover.is-landscape {
    width: 7rem;
    height: 4.5rem;
  }

  .settled-cover :global(img) {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
    -webkit-user-drag: none;
    user-select: none;
  }

  .settled-cover :global(img.is-focal-top) {
    object-position: center 20%;
  }

  .settled-cover-fallback {
    font-family: var(--display);
    font-size: 1.6rem;
  }

  .settled-focus-copy {
    flex: 1 1 0;
    min-width: 0;
  }

  .settled-title {
    border: none;
    margin: 0.2rem 0 0.25rem;
    font-size: 1.35rem;
    text-transform: none;
    letter-spacing: 0;
    color: var(--ink);
  }

  .settled-sub {
    margin: 0 0 0.45rem;
    font-size: 0.85rem;
  }

  .settled-neighbors {
    margin-bottom: 1.25rem;
    border: 1px solid var(--rule);
    border-radius: 5px;
    background: var(--paper);
    overflow: hidden;
  }

  .settled-neighbors-heading {
    font-family: var(--mono);
    font-size: 0.72rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    padding: 0.55rem 0.85rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .settled-neighbors-list {
    list-style: none;
    margin: 0;
    padding: 0;
  }

  .settled-neighbor-row {
    display: flex;
    align-items: center;
    gap: 0.65rem;
    padding: 0.55rem 0.85rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .settled-neighbor-row:last-child {
    border-bottom: none;
  }

  .settled-neighbor-row.is-focus {
    background: color-mix(in srgb, var(--accent) 10%, transparent);
  }

  .settled-nb-rank {
    font-family: var(--mono);
    font-size: 0.82rem;
    color: var(--ink-faint);
    min-width: 2.2rem;
    font-variant-numeric: tabular-nums;
  }

  .settled-neighbor-row.is-focus .settled-nb-rank {
    color: var(--accent);
    font-weight: 600;
  }

  .settled-nb-thumb {
    width: 2rem;
    height: 2rem;
    flex-shrink: 0;
    border-radius: 3px;
    border: 1px solid var(--rule-soft);
    overflow: hidden;
    background: var(--paper-deep);
    display: inline-flex;
    align-items: center;
    justify-content: center;
    font-family: var(--display);
    font-size: 0.85rem;
    color: var(--ink-faint);
  }

  .settled-nb-thumb.is-circular {
    border-radius: 999px;
  }

  .settled-nb-thumb :global(img) {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
    -webkit-user-drag: none;
    user-select: none;
  }

  .settled-nb-thumb :global(img.is-focal-top) {
    object-position: center 20%;
  }

  .settled-nb-title {
    flex: 1 1 0;
    min-width: 0;
    color: var(--ink);
    text-decoration: none;
    font-family: var(--display);
    font-size: 0.95rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .settled-nb-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .tier-badge {
    font-family: var(--mono);
    font-size: 0.72rem;
    font-weight: 600;
    padding: 0.1rem 0.42rem;
    border-radius: 3px;
    border: 1px solid var(--rule);
  }

  @media (max-width: 600px) {
    .settled-card {
      padding: 1.1rem 1rem;
    }

    .settled-focus-head {
      gap: 0.8rem;
    }

    .settled-cover {
      width: 4.25rem;
      height: 4.25rem;
    }

    .settled-cover.is-portrait {
      width: 3.7rem;
      height: 5.2rem;
    }

    .settled-cover.is-landscape {
      width: 5.4rem;
      height: 3.5rem;
    }
  }
</style>
