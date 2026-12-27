<script lang="ts">
  import type { RankSessionPayload } from '../../lib/api/types';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import {
    MAX_FOCUSED_CUSTOM_ROUNDS,
    buildKeepComparingOverrides,
    buildKeepRefiningOverrides,
  } from '../../lib/utils/rankModel';
  import MathTitle from '../MathTitle.svelte';
  import RowThumbnail from '../RowThumbnail.svelte';

  interface Props {
    data: RankSessionPayload;
    listSlug: string;
    focusParam: string;
    buildRankUrl: (
      overrides: Record<string, string | number | boolean | null | undefined>,
    ) => string;
  }

  let { data, listSlug, focusParam, buildRankUrl }: Props = $props();

  let collectionTitle = $derived(data.collection.title);
</script>

<section class="settled-card" aria-label="Ranking settled">
  {#if data.focus_row}
    {@const focusDearrow = dearrow.resolveEntry(data.focus_row.entry, data.title_plain, data.title_html)}
    <div class="settled-focus-head">
      <RowThumbnail
        src={focusDearrow.thumbnailUrl}
        fallbackSrc={focusDearrow.fallbackThumbnailUrl}
        title={focusDearrow.title}
        href={`/entries/${encodeURIComponent(data.focus_row.entry.id)}`}
        surface="paper"
        class="settled-focus-thumb"
      />
      <div class="settled-focus-copy">
        <div class="album-kicker">Placement Settled</div>
        <h3 class="settled-title">
          <MathTitle html={focusDearrow.titleHtml} text={focusDearrow.title} />
        </h3>
        <p class="lede mb-0">
          {#if data.focus_is_compared && data.compared_rows < data.total_rows && data.focus_compared_rank !== null}
            Settled at <strong>#{data.focus_compared_rank}</strong> of {data.compared_rows} ranked
            {#if data.focus_compared_tier}
              · <strong class="tier-{data.focus_compared_tier}">Tier {data.focus_compared_tier}</strong>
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
  {:else if data.focus_missing && focusParam}
    <p class="lede mb-md">
      This work is not in <strong>{collectionTitle}</strong> yet. Mark it Finished on its
      <a href={`/entries/${encodeURIComponent(focusParam)}`}>entry page</a> before ranking it.
    </p>
  {:else if data.total_rows < 2}
    <p class="lede mb-md">Need at least 2 works in this collection before running comparisons.</p>
  {:else if data.round > 0}
    <p class="lede mb-md">
      Rankings are well-calibrated after {data.round} {data.round === 1 ? 'round' : 'rounds'}.
    </p>
  {:else}
    <p class="lede mb-md">Rankings are well-calibrated.</p>
  {/if}

  <div class="flex-row">
    {#if data.want}
      <a class="btn btn-primary" href="/queue">Back to Queue</a>
    {:else}
      <a class="btn btn-primary" href={`/lists/${encodeURIComponent(listSlug)}`}>
        View Ranked List
      </a>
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
      <a
        class="btn"
        href={buildRankUrl(buildKeepComparingOverrides())}
      >
        Keep Comparing
      </a>
    {/if}

    <a class="btn btn-ghost" href="/">Home</a>
  </div>
</section>

<style>
  .settled-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 1.35rem 1.5rem;
    max-width: 44rem;
  }

  .settled-focus-head {
    --row-thumb-width: 5.5rem;
    --row-thumb-placeholder-size: 1.6rem;
    display: flex;
    align-items: stretch;
    gap: 1rem;
    margin-bottom: 1rem;
  }

  .settled-focus-head :global(.settled-focus-thumb) {
    min-height: 5.5rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
  }

  .settled-focus-copy {
    flex: 1 1 0;
    min-width: 0;
  }

  .settled-title {
    border: none;
    margin: 0.2rem 0 0.5rem;
    font-size: 1.3rem;
    text-transform: none;
    letter-spacing: 0;
    color: var(--ink);
  }

  @media (max-width: 600px) {
    .settled-focus-head {
      --row-thumb-width: 4.25rem;
      --row-thumb-placeholder-size: 1.35rem;
      gap: 0.75rem;
    }

    .settled-focus-head :global(.settled-focus-thumb) {
      min-height: 4.25rem;
    }
  }
</style>
