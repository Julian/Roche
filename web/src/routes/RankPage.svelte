<script lang="ts">
  import { WANT_TO_READ_COLLECTION_ID, type CatalogEntry } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { entryKindListTitle, safeHttpHref } from '../lib/utils/format';
  import {
    MAX_K_DEFAULT,
    MIN_K,
    canMoveDown,
    canMoveUp,
    formatEntryKindLabel,
    formatProvisionalFocusRank,
    formatRankRoundBadge,
    isCardTied,
    isTiedWithAbove,
  } from '../lib/utils/rankModel';
  import { createRankSessionController } from '../lib/utils/rankSessionController.svelte';
  import { safeUsableArtworkUrl } from '../lib/utils/urlSecurity';
  import { aspectForEntryKind, isPortraitFocalKind, parseEntryKind } from '../lib/utils/viewMode';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import FallbackImg from '../components/FallbackImg.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';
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

  let isHeroDuel = $derived(ctrl.activeCount === MIN_K);
  let showCardSummary = $derived(ctrl.activeCount <= 3);
  let normalizedSlug = $derived(slug.trim().toLowerCase());
  let isQueueRoute = $derived(
    ctrl.wantParam ||
      normalizedSlug === 'queue' ||
      normalizedSlug.startsWith('want:') ||
      normalizedSlug === WANT_TO_READ_COLLECTION_ID,
  );
  let isStarredRoute = $derived(normalizedSlug === 'starred');
  let parsedRouteKind = $derived(parseEntryKind(ctrl.kindParam));
  let errorBackHref = $derived(
    isQueueRoute
      ? parsedRouteKind
        ? `/queue?kind=${encodeURIComponent(parsedRouteKind)}`
        : '/queue'
      : isStarredRoute
        ? '/lists/starred'
        : `/lists/${encodeURIComponent(slug)}${parsedRouteKind ? `?kind=${encodeURIComponent(parsedRouteKind)}` : ''}`,
  );
  let errorBackLabel = $derived(
    isQueueRoute ? 'Back to Queue' : isStarredRoute ? 'Back to Starred' : 'Back to List',
  );

  function resolveCardCoverUrl(entry: CatalogEntry): string | null {
    const da = dearrow.resolveEntry(
      entry,
      ctrl.data?.title_plain ?? {},
      ctrl.data?.title_html ?? {},
    );
    return safeUsableArtworkUrl(da.thumbnailUrl) ?? safeUsableArtworkUrl(da.fallbackThumbnailUrl);
  }

  function cleanSummary(raw: string | null | undefined): string | null {
    if (!raw) return null;
    const trimmed = raw.replace(/\s+/g, ' ').trim();
    return trimmed.length > 0 ? trimmed : null;
  }
</script>

<svelte:window onkeydown={ctrl.handleKeyDown} />

{#if ctrl.errorMsg}
  <div class="rank-studio">
    <section
      class="rank-error-card"
      aria-label={isQueueRoute ? 'Prioritization error' : 'Ranking error'}
    >
      <h2 class="rank-studio-title mb-sm">{isQueueRoute ? 'Prioritize' : 'Rank'}</h2>
      <div class="notice notice-error" role="alert">{ctrl.errorMsg}</div>
      <div class="flex-row mt-md">
        <a class="btn btn-primary" href={errorBackHref}>{errorBackLabel}</a>
        <a class="btn btn-ghost" href="/">Home</a>
      </div>
    </section>
  </div>
{:else if ctrl.loading && !ctrl.data}
  <p class="empty">Loading ranking session…</p>
{:else if ctrl.data}
  {@const data = ctrl.data}
  {@const listSlug = data.collection.slug ?? slug}
  {@const collectionTitle = data.collection.title}
  {@const activeKind = data.kind_filter ?? parseEntryKind(ctrl.kindParam)}
  {@const activeKindTitle = activeKind ? entryKindListTitle(activeKind) : null}
  {@const queueReturnHref = activeKind ? `/queue?kind=${encodeURIComponent(activeKind)}` : '/queue'}
  {@const listReturnHref = activeKind
    ? `/lists/${encodeURIComponent(listSlug)}?kind=${encodeURIComponent(activeKind)}`
    : `/lists/${encodeURIComponent(listSlug)}`}
  {@const provisional = data.focus_row
    ? formatProvisionalFocusRank({
        focusIsCompared: data.focus_is_compared,
        rank: data.focus_row.rank,
        totalRows: data.total_rows,
        comparedRows: data.compared_rows,
        comparedRank: data.focus_compared_rank,
        tier: data.focus_row.tier,
        comparedTier: data.focus_compared_tier,
      })
    : null}

  <div class="rank-studio">
    <header class="rank-studio-head">
      <div class="rank-studio-head-main">
        <nav class="rank-crumb" aria-label="Breadcrumb">
          {#if data.want}
            <a href="/queue">Queue</a>
            {#if activeKindTitle}
              <span aria-hidden="true">/</span>
              <a href={queueReturnHref}>{activeKindTitle}</a>
            {/if}
            <span aria-hidden="true">/</span>
            <span>Prioritize</span>
          {:else}
            <a href="/lists">Lists</a> <span aria-hidden="true">/</span>
            <a href={`/lists/${encodeURIComponent(listSlug)}`}>{collectionTitle}</a>
            {#if activeKindTitle && activeKindTitle.toLowerCase() !== collectionTitle.toLowerCase()}
              <span aria-hidden="true">/</span>
              <a href={listReturnHref}>{activeKindTitle}</a>
            {/if}
          {/if}
        </nav>

        <div class="rank-title-row">
          <h2 class="rank-studio-title">
            {data.want ? 'Order next up to later' : 'Order best to worst'}
          </h2>
          <span class="list-count-badge rank-round-badge">
            {formatRankRoundBadge({
              focusId: data.focus_id,
              want: data.want,
              round: data.round,
              settled: data.settled,
            })}
          </span>
          {#if ctrl.enrichingIds.size > 0}
            <span class="rank-enrich-pill" role="status">Fetching details…</span>
          {/if}
        </div>

        <div class="rank-studio-meta">
          <span>
            {data.total_rows} works · {data.comparison_count} comparison{data.comparison_count === 1
              ? ''
              : 's'}
          </span>
          {#if provisional}
            <span aria-hidden="true">·</span>
            <span class="rank-provisional">
              {provisional.label}
              {#if provisional.tier}
                · <strong class="tier-{provisional.tier}">Tier {provisional.tier}</strong>
              {/if}
            </span>
          {/if}
        </div>
      </div>

      <div class="rank-rail rank-studio-head-actions">
        {#if data.focus_row && !data.settled && data.round >= 1}
          <a
            class="btn btn-small"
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
        {:else if !data.settled}
          <a class="btn btn-small btn-ghost" href={data.want ? queueReturnHref : listReturnHref}>
            Done
          </a>
        {/if}
      </div>
    </header>

    {#if data.settled}
      <RankSettledView
        {data}
        {listSlug}
        focusParam={ctrl.focusParam}
        kindParam={ctrl.kindParam}
        buildRankUrl={ctrl.buildRankUrl}
      />
      {#if ctrl.undoCompParam}
        <div class="undo-banner rank-settled-undo" role="status">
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
    {:else}
      <section class="rank-stage" aria-label="Comparison board">
        <div class="rank-stage-toolbar">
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

          <p class="rank-hint">
            {#if isHeroDuel}
              Use Make #1, Swap (<kbd>w</kbd>), or drag cards to reorder or tie.
            {:else}
              Drag cards or use <kbd>j</kbd>/<kbd>k</kbd>, <kbd>J</kbd>/<kbd>K</kbd>,
              <kbd>=</kbd> to tie, <kbd>x</kbd> to exclude, and <kbd>Enter</kbd> to submit.
            {/if}
          </p>
        </div>

        <div
          bind:this={boardEl}
          id="roche-rank-board"
          class="rank-board"
          class:is-hero-duel={isHeroDuel}
          class:is-showcase={ctrl.activeCount === 3}
          class:is-loading={ctrl.busy}
          aria-busy={ctrl.busy ? 'true' : undefined}
        >
          {#each ctrl.board.buckets as bucket, bIdx (bucket.join('|'))}
            <div class="rank-bucket" class:is-tied={bucket.length > 1} data-bucket-idx={bIdx}>
              {#each bucket as cardId (cardId)}
                {@const entry = ctrl.entriesById.get(cardId)}
                {#if entry}
                  {@const cardDearrow = dearrow.resolveEntry(
                    entry,
                    data.title_plain,
                    data.title_html,
                  )}
                  {@const plainTitle = cardDearrow.title}
                  {@const coverUrl = resolveCardCoverUrl(entry)}
                  {@const coverAspect = aspectForEntryKind(entry.kind)}
                  {@const isCircularCover = entry.kind === 'artist' || entry.kind === 'channel'}
                  {@const isEnriching = ctrl.enrichingIds.has(cardId)}
                  {@const summaryText = showCardSummary ? cleanSummary(entry.summary) : null}
                  {@const rankNum = ctrl.rankNums.get(cardId) ?? bIdx + 1}
                  {@const tied = isCardTied(ctrl.board.buckets, cardId)}
                  {@const tiedWithAbove = isTiedWithAbove(ctrl.board.buckets, cardId)}
                  {@const upEnabled = canMoveUp(ctrl.board.buckets, cardId)}
                  {@const downEnabled = canMoveDown(ctrl.board.buckets, cardId)}
                  {@const excludeDisabled =
                    cardId === ctrl.board.focusId || ctrl.activeCount <= MIN_K}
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
                    class:is-leader={bIdx === 0 && !tied}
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

                    <span
                      class="rank-pos"
                      class:is-leader={bIdx === 0 && !tied}
                      class:is-tied={tied}
                    >
                      {tied ? `=${rankNum}` : `#${rankNum}`}
                    </span>

                    <div
                      class="rank-cover"
                      class:is-circular={isCircularCover}
                      class:is-portrait={coverAspect === 'portrait'}
                      class:is-landscape={coverAspect === 'landscape'}
                      class:is-enriching={isEnriching && !coverUrl}
                    >
                      <FallbackImg
                        src={cardDearrow.thumbnailUrl}
                        fallbackSrc={cardDearrow.fallbackThumbnailUrl}
                        sanitize={safeUsableArtworkUrl}
                        alt=""
                        draggable={false}
                        class={isPortraitFocalKind(entry.kind) ? 'is-focal-top' : undefined}
                      >
                        {#snippet fallback()}
                          <span class="rank-cover-fallback" aria-hidden="true">
                            {plainTitle.trim().charAt(0).toUpperCase() || '·'}
                          </span>
                        {/snippet}
                      </FallbackImg>
                    </div>

                    <div class="rank-card-content">
                      <div class="rank-card-body">
                        <div class="rank-card-kicker">
                          <span>{formatEntryKindLabel(entry.kind)}</span>
                          {#if cardId === ctrl.board.focusId}
                            <span class="badge">Placing</span>
                          {/if}
                        </div>
                        <div class="rank-card-title">
                          <a
                            href={`/entries/${encodeURIComponent(entry.id)}`}
                            target="_blank"
                            rel="noopener"
                          >
                            <MathTitle html={cardDearrow.titleHtml} text={plainTitle} />
                          </a>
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
                            {#if entry.creators.length > 0}·{/if}{entry.release_year}
                          {/if}
                          {#if openUrl}
                            ·
                            <a
                              class="meta-details-link"
                              href={openUrl}
                              target={openTvLink.canCast ? undefined : '_blank'}
                              rel="noopener noreferrer"
                              onclick={openTvLink.onclick}
                            >
                              {#if openTvLink.canCast}
                                Cast to {openTvLink.deviceName?.trim() || 'TV'}<TvCastMark
                                  deviceName={openTvLink.deviceName}
                                  decorative
                                />
                              {:else}
                                Open ↗
                              {/if}
                            </a>
                          {/if}
                        </div>
                        {#if summaryText}
                          <p class="rank-card-summary">{summaryText}</p>
                        {/if}
                      </div>

                      {#if isHeroDuel}
                        <div class="rank-controls">
                          {#if bIdx === 1 || tied}
                            <button
                              type="button"
                              class="btn btn-small btn-ghost"
                              aria-label={`Make #1: ${plainTitle}`}
                              disabled={ctrl.busy}
                              onclick={(e) => {
                                e.stopPropagation();
                                void ctrl.handlePromoteInPair(cardId);
                              }}
                            >
                              Make #1
                            </button>
                          {/if}
                          <button
                            type="button"
                            class="btn btn-small btn-ghost js-card-tie"
                            aria-label={
                              tiedWithAbove ? `Untie ${plainTitle}` : `Tie ${plainTitle} with above`
                            }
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
                      {:else}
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
                            aria-label={
                              tiedWithAbove ? `Untie ${plainTitle}` : `Tie ${plainTitle} with above`
                            }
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
                      {/if}
                    </div>
                  </div>
                {/if}
              {/each}
            </div>

            {#if isHeroDuel && ctrl.board.buckets.length === 2 && bIdx === 0}
              <div class="rank-duel-divider">
                <span class="rank-duel-rule" aria-hidden="true"></span>
                <button
                  type="button"
                  class="btn btn-small rank-swap-btn"
                  aria-label="Swap pair order"
                  title="Swap pair (w)"
                  disabled={ctrl.busy}
                  onclick={ctrl.handleSwapPair}
                >
                  <span aria-hidden="true">⇅</span>Swap
                </button>
                <span class="rank-duel-rule" aria-hidden="true"></span>
              </div>
            {/if}
          {/each}
        </div>

        <div
          class="rank-excluded-tray js-rank-excluded-tray"
          hidden={ctrl.excludedList.length === 0}
        >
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
                {@const exDearrow = dearrow.resolveEntry(
                  exEntry,
                  data.title_plain,
                  data.title_html,
                )}
                <button
                  type="button"
                  class="pill js-rank-restore-chip"
                  data-restore-id={exId}
                  disabled={ctrl.busy}
                  onclick={() => void ctrl.handleRestore(exId)}
                >
                  <span aria-hidden="true">+</span><span class="sr-only">Restore</span>{
                    exDearrow.title
                  }
                </button>
              {/if}
            {/each}
          </div>
        </div>

        <p class="sr-only" role="status" aria-live="polite">{ctrl.rankAnnouncement}</p>

        <div class="rank-actions rank-actions-dock">
          <div class="rank-actions-secondary">
            <button
              type="button"
              class="btn btn-ghost"
              aria-pressed={ctrl.allTied}
              disabled={ctrl.busy}
              onclick={ctrl.handleToggleTieAll}
            >
              {ctrl.allTied ? 'Untie All' : '= Tie All'}
            </button>

            {#if ctrl.undoCompParam}
              <button
                type="button"
                class="btn rank-dock-undo undo-banner"
                disabled={ctrl.busy}
                onclick={() => void ctrl.handleUndoComparison()}
              >
                {ctrl.undoing ? 'Undoing…' : 'Undo'}
              </button>
            {/if}

            <form id="rank-skip-form" class="inline-form" onsubmit={ctrl.handleSkip}>
              <button type="submit" class="btn btn-ghost" disabled={ctrl.busy}>
                {ctrl.transitionIntent === 'skipping' && ctrl.loading ? 'Skipping…' : 'Skip (s)'}
              </button>
            </form>
          </div>

          <button
            type="button"
            class="btn btn-primary"
            disabled={ctrl.busy || ctrl.activeCount < MIN_K}
            onclick={() => void ctrl.handleSubmitComparison()}
          >
            {#if ctrl.submitting}
              Saving…
            {:else if ctrl.transitionIntent === 'submitting' && ctrl.loading}
              Loading next…
            {:else}
              Submit Comparison
            {/if}
          </button>
        </div>
      </section>
    {/if}
  </div>
{/if}

<style>
  .rank-studio {
    max-width: 48rem;
    margin-inline: auto;
  }

  .rank-error-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 6px;
    padding: 1.4rem 1.6rem;
    max-width: 42rem;
    margin-inline: auto;
  }

  .rank-studio-head {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 1rem;
    padding-bottom: 1rem;
    margin-bottom: 1.1rem;
    border-bottom: 1px solid var(--rule);
  }

  .rank-studio-head-main {
    min-width: 0;
    flex: 1 1 0;
  }

  .rank-crumb {
    font-size: 0.82rem;
    color: var(--ink-faint);
    margin-bottom: 0.3rem;
  }

  .rank-title-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.55rem;
  }

  .rank-studio-title {
    margin: 0;
    font-size: 1.45rem;
    line-height: 1.25;
  }

  .rank-round-badge {
    color: var(--ink-soft);
    background: var(--paper-deep);
    border-color: var(--rule);
  }

  .rank-enrich-pill {
    font-family: var(--mono);
    font-size: 0.72rem;
    color: var(--accent);
    background: color-mix(in srgb, var(--accent) 12%, transparent);
    border: 1px solid color-mix(in srgb, var(--accent) 35%, transparent);
    border-radius: 999px;
    padding: 0.12rem 0.55rem;
  }

  .rank-studio-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    margin-top: 0.35rem;
    font-size: 0.82rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
  }

  .rank-provisional {
    color: var(--ink-soft);
  }

  .rank-stage-toolbar {
    display: flex;
    flex-direction: column;
    gap: 0.4rem;
    margin-bottom: 0.9rem;
  }

  .rank-size-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
  }

  .rank-size-label {
    font-family: var(--mono);
    font-size: 0.72rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    margin-right: 0.25rem;
  }

  .rank-size-note {
    font-size: 0.78rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
    margin-left: 0.3rem;
  }

  .rank-hint {
    margin: 0;
    font-size: 0.82rem;
    color: var(--ink-faint);
  }

  .rank-board {
    display: flex;
    flex-direction: column;
    gap: 0.65rem;
    transition: opacity 140ms ease;
  }

  .rank-board.is-hero-duel {
    gap: 0.45rem;
  }

  .rank-board.is-loading {
    opacity: 0.55;
    pointer-events: none;
  }

  .rank-bucket {
    display: flex;
    flex-wrap: wrap;
    gap: 0.55rem;
  }

  .rank-bucket.is-tied {
    padding: 0.5rem;
    background: color-mix(in srgb, var(--accent) 6%, var(--paper-deep));
    border: 1px dashed var(--control-border);
    border-radius: 6px;
  }

  .rank-card {
    flex: 1 1 24rem;
    min-width: 0;
    display: flex;
    align-items: center;
    gap: 0.8rem;
    padding: 0.75rem 0.95rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 6px;
    box-shadow: 0 2px 8px rgba(0, 0, 0, 0.06);
    cursor: grab;
    transition:
      border-color 140ms ease,
      box-shadow 140ms ease,
      transform 140ms ease;
  }

  .rank-board.is-hero-duel .rank-card {
    padding: 1.05rem 1.1rem;
    gap: 1rem;
    box-shadow: 0 4px 14px rgba(0, 0, 0, 0.09);
  }

  .rank-card.is-leader {
    border-color: color-mix(in srgb, var(--accent) 45%, var(--rule));
  }

  .rank-card.is-selected {
    border-color: var(--accent);
    box-shadow:
      0 0 0 1px var(--accent),
      0 4px 12px rgba(0, 0, 0, 0.08);
  }

  .rank-card.is-focus {
    border-left: 3px solid var(--accent);
  }

  .rank-card.is-dragging {
    opacity: 0.42;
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
    flex-shrink: 0;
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
    flex-shrink: 0;
    min-width: 2.1rem;
    text-align: center;
    font-family: var(--mono);
    font-weight: 600;
    font-size: 0.8rem;
    padding: 0.2rem 0.35rem;
    border-radius: 4px;
    border: 1px solid var(--rule);
    background: var(--paper);
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
  }

  .rank-pos.is-leader {
    border-color: color-mix(in srgb, var(--accent) 55%, var(--rule));
    color: var(--accent);
  }

  .rank-pos.is-tied {
    border-style: dashed;
  }

  .rank-cover {
    width: 3.6rem;
    height: 3.6rem;
    flex-shrink: 0;
    border-radius: 4px;
    border: 1px solid var(--rule);
    overflow: hidden;
    background: var(--paper);
    display: flex;
    align-items: center;
    justify-content: center;
    color: var(--ink-faint);
  }

  .rank-cover.is-portrait {
    width: 3rem;
    height: 4.3rem;
  }

  .rank-cover.is-landscape {
    width: 4.9rem;
    height: 3.1rem;
  }

  .rank-board.is-showcase .rank-cover {
    width: 4.4rem;
    height: 4.4rem;
  }

  .rank-board.is-showcase .rank-cover.is-portrait {
    width: 3.6rem;
    height: 5.1rem;
  }

  .rank-board.is-showcase .rank-cover.is-landscape {
    width: 5.7rem;
    height: 3.6rem;
  }

  .rank-board.is-hero-duel .rank-cover {
    width: 5.75rem;
    height: 5.75rem;
    border-radius: 6px;
  }

  .rank-board.is-hero-duel .rank-cover.is-portrait {
    width: 4.7rem;
    height: 6.75rem;
  }

  .rank-board.is-hero-duel .rank-cover.is-landscape {
    width: 7.4rem;
    height: 4.65rem;
  }

  .rank-cover.is-circular {
    border-radius: 999px;
  }

  .rank-cover.is-enriching {
    background: linear-gradient(
      110deg,
      var(--paper) 20%,
      color-mix(in srgb, var(--accent) 16%, var(--paper)) 50%,
      var(--paper) 80%
    );
    background-size: 200% 100%;
    animation: rank-shimmer 1.2s linear infinite;
  }

  @keyframes rank-shimmer {
    from {
      background-position: 100% 0;
    }
    to {
      background-position: -100% 0;
    }
  }

  .rank-cover :global(img) {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
    -webkit-user-drag: none;
    user-select: none;
  }

  .rank-cover :global(img.is-focal-top) {
    object-position: center 20%;
  }

  .rank-cover-fallback {
    font-family: var(--display);
    font-size: 1.25rem;
  }

  .rank-card-content {
    flex: 1 1 0;
    min-width: 0;
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem 0.7rem;
  }

  .rank-card-body {
    flex: 1 1 12rem;
    min-width: 0;
  }

  .rank-card-kicker {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    font-family: var(--mono);
    font-size: 0.68rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    margin-bottom: 0.15rem;
  }

  .rank-card-title {
    font-family: var(--display);
    font-size: 1.06rem;
    line-height: 1.3;
    overflow-wrap: break-word;
  }

  .rank-board.is-hero-duel .rank-card-title {
    font-size: 1.22rem;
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
    margin-top: 0.16rem;
  }

  .rank-card-summary {
    margin: 0.35rem 0 0;
    font-size: 0.82rem;
    line-height: 1.4;
    color: var(--ink-soft);
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  .rank-controls {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.25rem;
    flex-shrink: 0;
    margin-left: auto;
  }

  .rank-duel-divider {
    display: flex;
    align-items: center;
    gap: 0.75rem;
    padding-inline: 0.5rem;
  }

  .rank-duel-rule {
    flex: 1 1 0;
    height: 1px;
    background: var(--rule-soft);
  }

  .rank-swap-btn {
    border-radius: 999px;
    font-family: var(--mono);
    font-size: 0.75rem;
    letter-spacing: 0.04em;
    padding: 0.28rem 0.85rem;
  }

  @media (pointer: coarse) {
    .rank-controls .btn-small {
      min-width: 44px;
      min-height: 44px;
    }
    .rank-grip {
      min-width: 28px;
      min-height: 44px;
    }
  }

  .rank-excluded-tray {
    margin-top: 1rem;
    padding: 0.7rem 0.9rem;
    background: var(--paper-deep);
    border: 1px dashed var(--rule);
    border-radius: 6px;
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

  .rank-actions-dock {
    position: sticky;
    bottom: 0.75rem;
    z-index: 5;
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem;
    margin-top: 1.35rem;
    padding: 0.75rem 0.95rem;
    background: var(--paper);
    border: 1px solid var(--rule);
    border-radius: 6px;
    box-shadow: 0 6px 20px rgba(0, 0, 0, 0.12);
  }

  .rank-actions-secondary {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
  }

  .rank-dock-undo.undo-banner {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    margin: 0;
    padding: 0.42rem 0.75rem;
    border-radius: 2px;
    font-size: 0.84rem;
    color: var(--ink);
  }

  .rank-settled-undo {
    max-width: 46rem;
    margin: 0.9rem auto 0;
  }

  .inline-form {
    display: inline;
    margin: 0;
  }

  @media (max-width: 600px) {
    .rank-studio-head {
      flex-direction: column;
      gap: 0.65rem;
    }

    .rank-card {
      padding: 0.65rem 0.7rem;
      gap: 0.6rem;
    }

    .rank-board.is-hero-duel .rank-card {
      padding: 0.85rem 0.8rem;
      gap: 0.75rem;
    }

    .rank-board.is-hero-duel .rank-cover {
      width: 4.5rem;
      height: 4.5rem;
    }

    .rank-board.is-hero-duel .rank-cover.is-portrait {
      width: 3.7rem;
      height: 5.2rem;
    }

    .rank-board.is-hero-duel .rank-cover.is-landscape {
      width: 5.5rem;
      height: 3.5rem;
    }

    .rank-controls {
      width: 100%;
      margin-left: 0;
      justify-content: flex-end;
      padding-top: 0.45rem;
      border-top: 1px solid var(--rule-soft);
    }

    .rank-actions-dock {
      bottom: 0.4rem;
      padding: 0.65rem 0.75rem;
    }
  }
</style>
