<script lang="ts">
  import { onMount } from 'svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { safeHttpHref } from '../lib/utils/format';
  import {
    MAX_K_DEFAULT,
    MIN_K,
    canMoveDown,
    canMoveUp,
    formatProvisionalFocusRank,
    formatRankRoundBadge,
    isCardTied,
    isTiedWithAbove,
  } from '../lib/utils/rankModel';
  import { createRankSessionController } from '../lib/utils/rankSessionController.svelte';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import RowThumbnail from '../components/RowThumbnail.svelte';
  import TvCastMark from '../components/TvCastMark.svelte';
  import RankSettledView from '../components/rank/RankSettledView.svelte';

  interface Props {
    slug: string;
  }

  let { slug }: Props = $props();

  let boardEl = $state<HTMLDivElement | null>(null);
  const ctrl = createRankSessionController({
    getSlug: () => slug,
    getBoardEl: () => boardEl,
  });

  $effect(() => ctrl.syncFromRoute());

  onMount(() => {
    window.addEventListener('keydown', ctrl.handleKeyDown);
    return () => {
      window.removeEventListener('keydown', ctrl.handleKeyDown);
    };
  });
</script>

{#if ctrl.errorMsg}
  <div class="notice notice-error" role="alert">{ctrl.errorMsg}</div>
{:else if ctrl.loading && !ctrl.data}
  <p class="empty">Loading ranking session…</p>
{:else if ctrl.data}
  {@const data = ctrl.data}
  {@const listSlug = data.collection.slug ?? slug}
  {@const collectionTitle = data.collection.title}
  <nav class="rank-crumb" aria-label="Breadcrumb">
    {#if data.want}
      <a href="/queue">Queue</a> <span aria-hidden="true">/</span> <span>{collectionTitle}</span>
    {:else}
      <a href="/lists">Lists</a> <span aria-hidden="true">/</span>
      <a href={`/lists/${encodeURIComponent(listSlug)}`}>{collectionTitle}</a>
    {/if}
  </nav>

  <div class="list-detail-head">
    <div class="list-detail-title-group">
      <h2>{data.want ? 'Prioritize' : 'Rank'}: {collectionTitle}</h2>
      <span class="list-count-badge rank-round-badge">
        {formatRankRoundBadge({
          focusId: data.focus_id,
          want: data.want,
          round: data.round,
          settled: data.settled,
        })}
      </span>
    </div>
  </div>

  {#if ctrl.undoCompParam}
    <div class="undo-banner" role="status">
      <span>Comparison saved.</span>
      <button
        type="button"
        class="btn btn-small"
        disabled={ctrl.busy}
        onclick={() => void ctrl.handleUndoComparison()}
      >
        {ctrl.undoing ? 'Undoing…' : 'Undo'}
      </button>
    </div>
  {/if}

  {#if data.settled}
    <RankSettledView
      {data}
      {listSlug}
      focusParam={ctrl.focusParam}
      buildRankUrl={ctrl.buildRankUrl}
    />
  {:else}
    <div class="layout-rail">
      <section class="rank-main" aria-label="Comparison board">
        {#if ctrl.sizeOptions.length > 1}
          <div class="rank-size-bar" role="group" aria-label="Comparison cluster size">
            <span class="rank-size-label">Compare</span>
            {#each ctrl.sizeOptions as kOpt (kOpt)}
              <button
                type="button"
                class="pill js-rank-size-opt"
                class:is-active={ctrl.effectivePreferredK === kOpt}
                data-rank-k={kOpt}
                aria-current={ctrl.effectivePreferredK === kOpt ? 'true' : undefined}
                disabled={ctrl.busy}
                onclick={() => ctrl.handleSelectSize(kOpt)}
              >
                {kOpt}
              </button>
            {/each}
            {#if ctrl.sizeCountNote}
              <span class="rank-size-note js-rank-size-note">{ctrl.sizeCountNote}</span>
            {/if}
          </div>
        {/if}

        <div
          bind:this={boardEl}
          id="roche-rank-board"
          class="rank-board"
          class:is-loading={ctrl.busy}
          aria-busy={ctrl.busy ? 'true' : undefined}
        >
          {#each ctrl.board.buckets as bucket, bIdx (bucket.join('|'))}
            <div class="rank-bucket" class:is-tied={bucket.length > 1} data-bucket-idx={bIdx}>
              {#each bucket as cardId (cardId)}
                {@const entry = ctrl.entriesById.get(cardId)}
                {#if entry}
                  {@const cardDearrow = dearrow.resolveEntry(entry, data.title_plain, data.title_html)}
                  {@const plainTitle = cardDearrow.title}
                  {@const rankNum = ctrl.rankNums.get(cardId) ?? bIdx + 1}
                  {@const tied = isCardTied(ctrl.board.buckets, cardId)}
                  {@const tiedWithAbove = isTiedWithAbove(ctrl.board.buckets, cardId)}
                  {@const upEnabled = canMoveUp(ctrl.board.buckets, cardId)}
                  {@const downEnabled = canMoveDown(ctrl.board.buckets, cardId)}
                  {@const excludeDisabled = cardId === ctrl.board.focusId || ctrl.activeCount <= MIN_K}
                  {@const openUrl = safeHttpHref(data.open_urls[cardId])}
                  {@const openTvLink = smartTube.resolveLink({
                    url: openUrl,
                    kind: entry.kind,
                    itemId: null,
                    title: data.title_plain[entry.id] ?? entry.title,
                    channel: entry.creators[0] ?? null,
                  })}
                  <div
                    class="rank-card js-rank-card"
                    class:is-selected={ctrl.board.selectedId === cardId}
                    class:is-focus={cardId === ctrl.board.focusId}
                    class:is-dragging={ctrl.draggedId === cardId}
                    class:drop-before={ctrl.dropTargetId === cardId && ctrl.dropZone === 'before'}
                    class:drop-tie={ctrl.dropTargetId === cardId && ctrl.dropZone === 'tie'}
                    class:drop-after={ctrl.dropTargetId === cardId && ctrl.dropZone === 'after'}
                    role="group"
                    aria-label={plainTitle}
                    data-entry-id={cardId}
                    onpointerdown={(e) => ctrl.handleCardPointerDown(e, cardId)}
                    onfocusin={() => ctrl.selectCard(cardId)}
                  >
                    <span class="rank-grip" aria-hidden="true" title="Drag to reorder">
                      <Icons name="grip" class="rank-grip-icon" />
                    </span>

                    <span class="rank-pos">{tied ? `=${rankNum}` : rankNum}</span>

                    <RowThumbnail
                      src={cardDearrow.thumbnailUrl}
                      fallbackSrc={cardDearrow.fallbackThumbnailUrl}
                      title={plainTitle}
                      surface="paper"
                    />

                    <div class="rank-card-content">
                      <div class="rank-card-body">
                        <div class="rank-card-title">
                          <a href={`/entries/${encodeURIComponent(entry.id)}`} target="_blank" rel="noopener">
                            <MathTitle html={cardDearrow.titleHtml} text={plainTitle} />
                          </a>
                          {#if cardId === ctrl.board.focusId}
                            <span class="badge">Placing</span>
                          {/if}
                        </div>
                        <div class="rank-card-meta">
                          {#if entry.creators.length > 0}
                            <CreatorLinks
                              creators={entry.creators}
                              artistLinks={data.artist_links}
                              openNewTab
                            />
                          {/if}
                          {#if entry.release_year}
                            {#if entry.creators.length > 0} · {/if}{entry.release_year}
                          {/if}
                          {#if openUrl}
                            · <a
                              class="meta-details-link"
                              href={openUrl}
                              target={openTvLink.canCast ? undefined : '_blank'}
                              rel="noopener noreferrer"
                              onclick={openTvLink.onclick}
                            >
                              {#if openTvLink.canCast}Cast to {openTvLink.deviceName?.trim() || 'TV'}<TvCastMark
                                  deviceName={openTvLink.deviceName}
                                  decorative
                                />{:else}Open ↗{/if}
                            </a>
                          {/if}
                        </div>
                      </div>

                      <div class="rank-controls">
                        <button
                          type="button"
                          class="btn btn-small btn-ghost js-card-up"
                          aria-label={`Move ${plainTitle} up`}
                          title="Move up (K)"
                          disabled={ctrl.busy || !upEnabled}
                          onclick={(e) => {
                            e.stopPropagation();
                            void ctrl.handleMoveUp(cardId);
                          }}
                        >
                          ↑
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost js-card-down"
                          aria-label={`Move ${plainTitle} down`}
                          title="Move down (J)"
                          disabled={ctrl.busy || !downEnabled}
                          onclick={(e) => {
                            e.stopPropagation();
                            void ctrl.handleMoveDown(cardId);
                          }}
                        >
                          ↓
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost js-card-tie"
                          aria-label={tiedWithAbove ? `Untie ${plainTitle}` : `Tie ${plainTitle} with above`}
                          aria-pressed={tiedWithAbove}
                          disabled={ctrl.busy || (!tiedWithAbove && bIdx === 0)}
                          title={tiedWithAbove ? 'Untie (=)' : 'Tie with above (=)'}
                          onclick={(e) => {
                            e.stopPropagation();
                            void ctrl.handleToggleTie(cardId);
                          }}
                        >
                          {tiedWithAbove ? 'Untie' : 'Tie'}
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost btn-danger-quiet js-card-exclude"
                          aria-label={`Leave ${plainTitle} out of this comparison`}
                          title="Leave out (x)"
                          disabled={ctrl.busy || excludeDisabled}
                          onclick={(e) => {
                            e.stopPropagation();
                            void ctrl.handleExclude(cardId);
                          }}
                        >
                          ×
                        </button>
                      </div>
                    </div>
                  </div>
                {/if}
              {/each}
            </div>
          {/each}
        </div>

        <div class="rank-excluded-tray js-rank-excluded-tray" hidden={ctrl.excludedList.length === 0}>
          <div class="rank-excluded-head">
            <span class="js-rank-excluded-label">
              {ctrl.hasManualExcluded
                ? `Left out of this comparison (${ctrl.excludedList.length})`
                : `Set aside at this size (${ctrl.excludedList.length})`}
            </span>
            <button
              type="button"
              class="link-btn js-rank-restore-all"
              disabled={ctrl.busy}
              onclick={() => void ctrl.handleRestoreAll()}
            >
              Restore all
            </button>
          </div>
          <div class="rank-excluded-chips">
            {#each ctrl.excludedList as [exId] (exId)}
              {@const exEntry = ctrl.entriesById.get(exId)}
              {#if exEntry}
                {@const exDearrow = dearrow.resolveEntry(exEntry, data.title_plain, data.title_html)}
                <button
                  type="button"
                  class="pill js-rank-restore-chip"
                  data-restore-id={exId}
                  disabled={ctrl.busy}
                  onclick={() => void ctrl.handleRestore(exId)}
                >
                  <span aria-hidden="true">+ </span><span class="sr-only">Restore </span>{exDearrow.title}
                </button>
              {/if}
            {/each}
          </div>
        </div>

        <p class="sr-only" role="status" aria-live="polite">{ctrl.rankAnnouncement}</p>

        <div class="rank-actions">
          <button
            type="button"
            class="btn btn-primary"
            disabled={ctrl.busy || ctrl.activeCount < MIN_K}
            onclick={() => void ctrl.handleSubmitComparison()}
          >
            {ctrl.submitting ? 'Saving…' : ctrl.loading ? 'Loading next…' : 'Submit Comparison'}
          </button>

          <button
            type="button"
            class="btn btn-ghost"
            aria-pressed={ctrl.allTied}
            disabled={ctrl.busy}
            onclick={ctrl.handleToggleTieAll}
          >
            {ctrl.allTied ? 'Untie All' : '= Tie All'}
          </button>

          <form id="rank-skip-form" class="inline-form" onsubmit={ctrl.handleSkip}>
            <button type="submit" class="btn btn-ghost" disabled={ctrl.busy}>Skip (s)</button>
          </form>
        </div>
      </section>

      <aside class="rank-rail" aria-label="Session info">
        {#if data.focus_row}
          {@const provisional = formatProvisionalFocusRank({
            focusIsCompared: data.focus_is_compared,
            rank: data.focus_row.rank,
            totalRows: data.total_rows,
            comparedRows: data.compared_rows,
            comparedRank: data.focus_compared_rank,
            tier: data.focus_row.tier,
            comparedTier: data.focus_compared_tier,
          })}
          <section class="rail-block rail-card">
            <h3 class="mt-0">Focus Placement</h3>
            {#if provisional}
              <p class="meta rank-provisional mb-sm">
                {provisional.label}
                {#if provisional.tier}
                  · <span class="tier-{provisional.tier}">Tier {provisional.tier}</span>
                {/if}
              </p>
            {:else if data.round === 0}
              <p class="meta mb-0">Compare against peers to establish a provisional position.</p>
            {/if}
            {#if data.round >= 1}
              <a
                class="btn btn-small btn-ghost"
                href={ctrl.buildRankUrl({
                  done: true,
                  skip: undefined,
                  k: ctrl.effectivePreferredK !== MAX_K_DEFAULT ? ctrl.effectivePreferredK : undefined,
                  undo_comp: ctrl.undoCompParam || undefined,
                  undo_excluded: ctrl.undoExcludedParam !== null ? ctrl.undoExcludedParam : undefined,
                })}
              >
                Stop Placing
              </a>
            {/if}
          </section>
        {/if}

        <section class="rail-block rail-card">
          <h3 class="mt-0">Session</h3>
          <p class="meta mb-sm">
            {data.total_rows} works · {data.comparison_count} comparison{data.comparison_count === 1 ? '' : 's'}
          </p>
          <p class="meta mb-0">
            Drag cards or use <kbd>j</kbd>/<kbd>k</kbd> to select, <kbd>J</kbd>/<kbd>K</kbd> to reorder,
            <kbd>=</kbd> to tie, <kbd>x</kbd> to leave out, and <kbd>Enter</kbd> to submit.
          </p>
        </section>
      </aside>
    </div>
  {/if}
{/if}

<style>
  .rank-crumb {
    font-size: 0.84rem;
    color: var(--ink-faint);
    margin-bottom: 0.45rem;
  }

  .rank-round-badge {
    color: var(--ink-faint);
    background: transparent;
    border-color: var(--rule-soft);
  }

  .rank-provisional {
    font-size: 0.84rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
  }

  .rank-size-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
    margin-bottom: 0.9rem;
  }

  .rank-size-label {
    font-size: 0.78rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    margin-right: 0.25rem;
  }

  .rank-size-note {
    font-size: 0.8rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
    margin-left: 0.2rem;
  }

  .rank-board {
    display: flex;
    flex-direction: column;
    gap: 0.55rem;
    transition: opacity 120ms ease;
  }

  .rank-board.is-loading {
    opacity: 0.55;
    pointer-events: none;
  }

  .rank-bucket {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  .rank-bucket.is-tied {
    padding: 0.4rem;
    background: var(--paper-deep);
    border: 1px dashed var(--control-border);
    border-radius: 3px;
  }

  .rank-card {
    --row-thumb-width: 6.5rem;
    --row-thumb-placeholder-size: 1.55rem;
    flex: 1 1 25rem;
    min-width: 0;
    display: flex;
    align-items: stretch;
    gap: 0.65rem;
    padding: 0 0.85rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    cursor: grab;
    transition: border-color 120ms ease, box-shadow 120ms ease;
  }

  .rank-bucket.is-tied .rank-card {
    --row-thumb-width: 4.5rem;
    --row-thumb-placeholder-size: 1.35rem;
  }

  .rank-card.is-selected {
    border-color: var(--accent);
    box-shadow: 0 0 0 1px var(--accent);
  }

  .rank-card.is-focus {
    border-left: 3px solid var(--accent);
  }

  .rank-card.is-dragging {
    opacity: 0.5;
  }

  .rank-card.drop-before {
    box-shadow: 0 -3px 0 0 var(--accent);
  }

  .rank-card.drop-after {
    box-shadow: 0 3px 0 0 var(--accent);
  }

  .rank-card.drop-tie {
    outline: 2px dashed var(--accent);
  }

  .rank-grip {
    color: var(--ink-faint);
    display: inline-flex;
    align-items: center;
    justify-content: center;
    align-self: center;
    cursor: grab;
    touch-action: none;
  }

  .rank-grip:active {
    cursor: grabbing;
  }

  .rank-grip :global(.rank-grip-icon) {
    width: 12px;
    height: 18px;
  }

  .rank-pos {
    align-self: center;
    flex-shrink: 0;
    width: 1.75rem;
    text-align: right;
    font-family: var(--mono);
    font-weight: 600;
    font-size: 0.88rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
  }

  .rank-card-content {
    flex: 1 1 0;
    min-width: 0;
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem 0.65rem;
    padding-block: 0.7rem;
  }

  .rank-card-body {
    flex: 1 1 11rem;
    min-width: 0;
  }

  .rank-card-title {
    display: flex;
    align-items: baseline;
    gap: 0.4rem;
    flex-wrap: wrap;
    font-family: var(--display);
    font-size: 1.04rem;
    overflow-wrap: break-word;
  }

  .rank-card-title a {
    color: var(--ink);
    text-decoration: none;
  }

  .rank-card-title a:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .rank-card-meta {
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-top: 0.12rem;
  }

  .rank-controls {
    display: flex;
    align-items: center;
    gap: 0.28rem;
    flex-shrink: 0;
    margin-left: auto;
  }

  @media (pointer: coarse) {
    .rank-controls .btn-small {
      min-width: 44px;
      min-height: 44px;
    }
    .rank-grip {
      min-width: 32px;
      min-height: 44px;
    }
  }

  .rank-excluded-tray {
    margin-top: 1rem;
    padding: 0.7rem 0.9rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .rank-excluded-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-size: 0.82rem;
    color: var(--ink-soft);
    margin-bottom: 0.45rem;
  }

  .rank-excluded-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .rank-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.55rem;
    margin-top: 1.25rem;
  }

  .inline-form {
    display: inline;
    margin: 0;
  }

  @media (max-width: 600px) {
    .rank-card {
      --row-thumb-width: 4.5rem;
      --row-thumb-placeholder-size: 1.3rem;
      display: grid;
      grid-template-columns: auto auto var(--row-thumb-width) minmax(0, 1fr);
      gap: 0 0.55rem;
      padding: 0 0.6rem;
    }
    .rank-card-content {
      display: contents;
    }
    .rank-card-body {
      padding-block: 0.6rem;
    }
    .rank-controls {
      grid-column: 1 / -1;
      margin-left: 0;
      justify-content: flex-end;
      padding: 0.42rem 0.6rem;
      margin-inline: -0.6rem;
      border-top: 1px solid var(--rule-soft);
    }
  }
</style>
