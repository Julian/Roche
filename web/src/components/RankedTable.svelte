<script lang="ts">
  import type { RankedEntryRow } from '../lib/api/types';
  import { resolveCatalogEntryPresentation } from '../lib/utils/catalogEntryPresentation';
  import { entryKindLabel } from '../lib/utils/format';
  import CreatorLinks from './CreatorLinks.svelte';
  import MathTitle from './MathTitle.svelte';
  import RowThumbnail from './RowThumbnail.svelte';
  import ScoreMark from './ScoreMark.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface Props {
    rows: RankedEntryRow[];
    rankedMode: boolean;
    artistLinks?: Record<string, string>;
    readerItemIds?: Set<string>;
    subscribedFeedIds?: ReadonlySet<string>;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    entryFeedTitles?: Record<string, string>;
    showRemove?: boolean;
    onRemove?: (entryId: string, title: string) => void;
  }

  let {
    rows,
    rankedMode,
    artistLinks = {},
    readerItemIds = new Set(),
    subscribedFeedIds = new Set(),
    titleHtml = {},
    titlePlain = {},
    entryFeedTitles = {},
    showRemove = false,
    onRemove,
  }: Props = $props();
</script>

<table class="ranked">
  <thead>
    <tr>
      <th class="rank-col" scope="col">#</th>
      {#if rankedMode}
        <th class="tier-col" scope="col">Tier</th>
      {/if}
      <th scope="col">Work</th>
      {#if rankedMode}
        <th class="score" scope="col">Score</th>
      {/if}
      {#if showRemove}
        <th class="action-col" scope="col"><span class="sr-only">Remove</span></th>
      {/if}
    </tr>
  </thead>
  <tbody id="roche-ranked-tbody">
    {#each rows as row, idx (row.entry.id)}
      {@const prevTier = idx > 0 ? rows[idx - 1]?.tier : row.tier}
      {@const isTierBreak = rankedMode && idx > 0 && row.tier !== prevTier}
      {@const p = resolveCatalogEntryPresentation(row.entry, {
        subscribedFeedIds,
        readerItemIds,
        titlePlain,
        titleHtml,
        entryFeedTitles,
        openReaderOnPrimary: false,
      })}
      <tr class:tier-break={isTierBreak}>
        <td class="rank-col">
          {#if row.is_unranked}
            <span class="text-faint">—</span>
          {:else}
            {row.rank}
          {/if}
        </td>
        {#if rankedMode}
          <td class="tier-col">
            {#if row.tier}
              <span class="tier-pill tier-{row.tier}">{row.tier}</span>
            {:else}
              <span class="text-faint">—</span>
            {/if}
          </td>
        {/if}
        <td class="work-col">
          <div class="work-cell">
            <RowThumbnail
              src={p.thumbnailUrl}
              fallbackSrc={p.fallbackThumbnailUrl}
              title={p.title}
              href={p.href}
              onclick={p.tvLink.onclick}
            />
            <div class="work-info">
              <div class="work-title-row">
                <a
                  class="work-title"
                  href={p.href}
                  onclick={p.tvLink.onclick}
                >
                  <MathTitle html={p.titleHtml} text={p.title} />{#if p.tvLink.canCast}<TvCastMark
                      deviceName={p.tvLink.deviceName}
                    />{/if}
                </a>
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
              <div class="work-meta">
                {#if row.entry.creators.length > 0}
                  <CreatorLinks creators={row.entry.creators} {artistLinks} />
                {/if}
                {#if p.feedTitle}
                  {#if row.entry.creators.length > 0} · {/if}
                  <span>{p.feedTitle}</span>
                {/if}
                {#if row.entry.release_year}
                  {#if row.entry.creators.length > 0 || p.feedTitle} · {/if}
                  {row.entry.release_year}
                {/if}
                {#if row.entry.creators.length > 0 || p.feedTitle || row.entry.release_year} · {/if}
                <span>{entryKindLabel(row.entry.kind)}</span>
              </div>
            </div>
          </div>
        </td>
        {#if rankedMode}
          <td class="score">
            {#if row.is_unranked}
              <span class="text-faint">—</span>
            {:else}
              <ScoreMark score={row.score} barPct={row.bar_pct} tier={row.tier} />
            {/if}
          </td>
        {/if}
        {#if showRemove}
          <td class="action-col">
            <button
              type="button"
              class="btn btn-small btn-ghost btn-danger-quiet"
              aria-label={`Remove ${p.title} from list`}
              title="Remove from list"
              onclick={() => onRemove?.(row.entry.id, p.title)}
            >
              ×
            </button>
          </td>
        {/if}
      </tr>
    {/each}
  </tbody>
</table>

<style>
  table.ranked {
    width: 100%;
    border-collapse: collapse;
    font-size: 0.92rem;
  }

  table.ranked th {
    font-size: 0.72rem;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-faint);
    font-weight: 600;
    text-align: left;
    padding: 0.4rem 0.5rem;
    border-bottom: 1.5px solid var(--rule);
  }

  table.ranked tbody tr {
    height: 1px;
  }

  table.ranked td {
    padding: 0.58rem 0.5rem;
    border-bottom: 1px solid var(--rule-soft);
    vertical-align: middle;
  }

  table.ranked td.work-col {
    padding-block: 0;
    height: 100%;
  }

  table.ranked tr.tier-break td {
    border-top: 2px solid var(--rule);
  }

  .rank-col {
    width: 2.5rem;
    font-family: var(--mono);
    font-size: 0.8rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
  }

  .tier-col {
    width: 3rem;
  }

  .score {
    width: 7.5rem;
    text-align: right;
  }

  .action-col {
    width: 2.2rem;
    text-align: right;
  }

  .work-cell {
    --row-thumb-width: 6rem;
    --row-thumb-placeholder-size: 1.55rem;
    display: flex;
    align-items: stretch;
    gap: 0.65rem;
    min-width: 0;
    min-height: 100%;
  }

  .work-info {
    flex: 1 1 0;
    min-width: 0;
    padding-block: 0.58rem;
    display: flex;
    flex-direction: column;
    justify-content: center;
  }

  .work-title-row {
    display: flex;
    align-items: baseline;
    gap: 0.45rem;
    flex-wrap: wrap;
  }

  .work-title {
    font-family: var(--display);
    font-size: 0.99rem;
    color: var(--ink);
    text-decoration: none;
    overflow-wrap: break-word;
  }

  .work-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .work-meta {
    font-size: 0.79rem;
    color: var(--ink-faint);
    margin-top: 0.1rem;
    overflow-wrap: break-word;
  }

  @media (max-width: 600px) {
    th.score,
    td.score {
      display: none;
    }

    table.ranked th,
    table.ranked td {
      padding-inline: 0.3rem;
    }

    .rank-col {
      width: 1.7rem;
    }

    .tier-col {
      width: 2.2rem;
    }

    .action-col {
      width: 2rem;
    }

    .work-cell {
      --row-thumb-width: 3rem;
      --row-thumb-placeholder-size: 1.15rem;
      gap: 0.45rem;
    }

    .work-title,
    .work-meta {
      overflow-wrap: anywhere;
    }
  }
</style>
