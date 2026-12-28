<script lang="ts">
  import { onDestroy, tick } from 'svelte';
  import { ApiError } from '../../lib/api/client';
  import { endpoints } from '../../lib/api/endpoints';
  import type { LinkCandidateItem } from '../../lib/api/types';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import {
    formatLinkCandidateMetaParts,
    resolveLinkModalKeyAction,
  } from '../../lib/utils/simulcast';
  import {
    resolvePreferredItemThumbnail,
    resolveSecondaryItemThumbnailFallback,
  } from '../../lib/utils/thumbnails';
  import { safeUsableArtworkUrl } from '../../lib/utils/urlSecurity';
  import FeedFavicon from '../FeedFavicon.svelte';
  import ModalDialog from '../ModalDialog.svelte';
  import RowThumbnail from '../RowThumbnail.svelte';

  type LinkCounterpartResult = { ok: true } | { ok: false; error: string };

  interface Props {
    open: boolean;
    entryId: string;
    entryTitle: string;
    mode?: 'simulcast' | 'rebroadcast';
    busy?: boolean;
    returnFocusEl?: HTMLElement | null;
    fallbackFocusEl?: HTMLElement | null;
    onLink: (
      targetEntryId: string,
      candidateTitle: string,
      hasUpdates?: boolean,
    ) => Promise<LinkCounterpartResult>;
    onClose: () => void;
  }

  let {
    open,
    entryId,
    entryTitle,
    mode = 'simulcast',
    busy = false,
    returnFocusEl = null,
    fallbackFocusEl = null,
    onLink,
    onClose,
  }: Props = $props();

  let isRebroadcastMode = $derived(mode === 'rebroadcast');
  let searchInputEl = $state<HTMLInputElement | null>(null);
  let listEl = $state<HTMLUListElement | null>(null);
  let query = $state('');
  let hasUpdates = $state(false);
  let lastSearchedQuery = $state('');
  let hasPendingDebounce = $state(false);
  let candidates = $state<LinkCandidateItem[]>([]);
  let loading = $state(false);
  let searchErrorMsg = $state<string | null>(null);
  let linkErrorMsg = $state<string | null>(null);
  let activeIndex = $state(-1);
  let linkingEntryId = $state<string | null>(null);

  let debounceTimer: ReturnType<typeof setTimeout> | null = null;
  let fetchAbort: AbortController | null = null;
  let fetchGen = 0;

  let isResultsStale = $derived(
    hasPendingDebounce || loading || query.trim() !== lastSearchedQuery,
  );
  let hasFreshCandidates = $derived(candidates.length > 0 && !isResultsStale);
  let activeOptionId = $derived(
    hasFreshCandidates && activeIndex >= 0 && activeIndex < candidates.length
      ? `roche-link-candidate-${activeIndex}`
      : undefined,
  );

  function cancelPendingFetch(): void {
    if (debounceTimer !== null) {
      clearTimeout(debounceTimer);
      debounceTimer = null;
    }
    hasPendingDebounce = false;
    if (fetchAbort) {
      fetchAbort.abort();
      fetchAbort = null;
    }
  }

  $effect(() => {
    if (!open) {
      cancelPendingFetch();
      loading = false;
      linkingEntryId = null;
    }
  });

  async function runSearch(searchText: string): Promise<void> {
    if (!entryId) return;
    cancelPendingFetch();
    const myGen = ++fetchGen;
    const ac = new AbortController();
    fetchAbort = ac;
    const trimmed = searchText.trim();
    loading = true;
    searchErrorMsg = null;
    linkErrorMsg = null;

    try {
      const res = isRebroadcastMode
        ? await endpoints.rebroadcast.searchCandidates(
            entryId,
            trimmed || undefined,
            20,
            ac.signal,
          )
        : await endpoints.simulcast.searchLinkCandidates(
            entryId,
            trimmed || undefined,
            20,
            ac.signal,
          );
      if (myGen !== fetchGen || ac.signal.aborted) return;
      lastSearchedQuery = trimmed;
      candidates = res.candidates;
      activeIndex = res.candidates.length > 0 ? 0 : -1;
    } catch (err) {
      if (myGen !== fetchGen || ac.signal.aborted) return;
      lastSearchedQuery = trimmed;
      searchErrorMsg =
        err instanceof ApiError ? err.message : 'Unable to search link candidates.';
      candidates = [];
      activeIndex = -1;
    } finally {
      if (myGen === fetchGen) {
        loading = false;
        fetchAbort = null;
      }
    }
  }

  function scheduleSearch(nextQuery: string): void {
    linkErrorMsg = null;
    if (debounceTimer !== null) {
      clearTimeout(debounceTimer);
    }
    hasPendingDebounce = true;
    debounceTimer = setTimeout(() => {
      debounceTimer = null;
      hasPendingDebounce = false;
      void runSearch(nextQuery);
    }, 180);
  }

  function handleOpen(): void {
    query = '';
    hasUpdates = false;
    lastSearchedQuery = '';
    candidates = [];
    searchErrorMsg = null;
    linkErrorMsg = null;
    activeIndex = -1;
    linkingEntryId = null;
    void runSearch('');
    void tick().then(() => {
      searchInputEl?.focus();
    });
  }

  function handleClose(): void {
    cancelPendingFetch();
    onClose();
  }

  function scrollActiveIntoView(index: number): void {
    if (!listEl || index < 0) return;
    const el = listEl.querySelector<HTMLElement>(`[data-candidate-index="${index}"]`);
    if (el && typeof el.scrollIntoView === 'function') {
      el.scrollIntoView({ block: 'nearest' });
    }
  }

  function handleSearchKeydown(e: KeyboardEvent): void {
    const action = resolveLinkModalKeyAction({
      key: e.key,
      query,
      lastSearchedQuery,
      hasPendingDebounce,
      loading,
      candidateCount: candidates.length,
      activeIndex,
    });
    if (action.kind === 'none') return;
    e.preventDefault();
    if (action.kind === 'search_now') {
      void runSearch(query);
    } else if (action.kind === 'highlight') {
      activeIndex = action.index;
      scrollActiveIntoView(action.index);
    } else if (action.kind === 'select') {
      const picked = candidates[action.index];
      if (picked) {
        void handleSelectCandidate(picked);
      }
    }
  }

  async function handleSelectCandidate(candidate: LinkCandidateItem): Promise<void> {
    if (busy || linkingEntryId !== null) return;
    linkErrorMsg = null;
    linkingEntryId = candidate.entry_id;
    const displayTitle = dearrow.peekTitle(candidate.url, candidate.title);
    try {
      const res = isRebroadcastMode
        ? await onLink(candidate.entry_id, displayTitle, hasUpdates)
        : await onLink(candidate.entry_id, displayTitle);
      if (res.ok) {
        handleClose();
      } else {
        linkErrorMsg = res.error;
      }
    } finally {
      linkingEntryId = null;
    }
  }

  function handleOptionKeydown(e: KeyboardEvent, candidate: LinkCandidateItem): void {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      void handleSelectCandidate(candidate);
    }
  }

  onDestroy(() => {
    cancelPendingFetch();
  });

  let statusText = $derived.by(() => {
    if (loading || hasPendingDebounce) {
      return isRebroadcastMode ? 'Searching feed episodes…' : 'Searching counterparts…';
    }
    if (searchErrorMsg) return '';
    if (candidates.length === 0) {
      if (isRebroadcastMode) {
        return query.trim()
          ? 'No matching episodes found in this feed.'
          : 'No suggested episodes found in this feed. Try searching by title.';
      }
      return query.trim()
        ? 'No matching entries found.'
        : 'No suggested counterparts found. Try searching by title or feed.';
    }
    return `${candidates.length} candidate${candidates.length === 1 ? '' : 's'} — press Enter or click to link.`;
  });
</script>

<ModalDialog
  {open}
  id="roche-link-entry-dialog"
  titleId="roche-link-entry-title"
  title={isRebroadcastMode ? 'Link Rebroadcast Edition' : 'Link Counterpart'}
  describedBy="roche-link-entry-desc"
  closeLabel={isRebroadcastMode ? 'Close link rebroadcast dialog' : 'Close link counterpart dialog'}
  bodyClass="link-entry-modal-body"
  {returnFocusEl}
  {fallbackFocusEl}
  onOpen={handleOpen}
  onClose={handleClose}
>
  <p id="roche-link-entry-desc" class="link-entry-intro">
    {#if isRebroadcastMode}
      Link another episode in the same feed as an earlier or later edition of
      <strong>{entryTitle}</strong>. Both entries stay intact and can be unlinked anytime.
    {:else}
      Combine another format of <strong>{entryTitle}</strong> (such as its podcast episode, YouTube
      upload, or website article) into one unified reader. Both entries stay intact and can be split
      anytime.
    {/if}
  </p>

  <div class="field">
    <label for="roche-link-entry-search">
      {isRebroadcastMode ? 'Search episodes in this feed' : 'Search entries'}
    </label>
    <input
      bind:this={searchInputEl}
      id="roche-link-entry-search"
      type="search"
      role="combobox"
      autocomplete="off"
      aria-autocomplete="list"
      aria-expanded={hasFreshCandidates}
      aria-controls={candidates.length > 0 ? 'roche-link-entry-listbox' : undefined}
      aria-activedescendant={activeOptionId}
      placeholder={isRebroadcastMode
        ? 'Filter episodes by title…'
        : 'Filter by title, feed, or URL…'}
      bind:value={query}
      oninput={() => scheduleSearch(query)}
      onkeydown={handleSearchKeydown}
    />
  </div>

  {#if isRebroadcastMode}
    <label class="link-rebroadcast-updates-toggle">
      <input type="checkbox" bind:checked={hasUpdates} disabled={busy || linkingEntryId !== null} />
      <span>Newer edition includes updates (new intro, update segment, or bonus material)</span>
    </label>
  {/if}

  {#if linkErrorMsg}
    <div class="notice notice-error link-entry-error" role="alert">
      <span>{linkErrorMsg}</span>
    </div>
  {/if}

  {#if searchErrorMsg}
    <div class="notice notice-error link-entry-error" role="alert">
      <span>{searchErrorMsg}</span>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        onclick={() => void runSearch(query)}
      >
        Retry
      </button>
    </div>
  {/if}

  <p class="link-entry-status" role="status" aria-live="polite">
    {statusText}
  </p>

  {#if candidates.length > 0}
    <ul
      bind:this={listEl}
      id="roche-link-entry-listbox"
      role="listbox"
      class="link-candidate-list"
      class:is-stale={isResultsStale}
      aria-label="Candidate entries"
    >
      {#each candidates as cand, idx (cand.entry_id)}
        {@const candThumbInput = {
          thumbnail_url: safeUsableArtworkUrl(cand.thumbnail_url),
          feed_thumbnail_url: safeUsableArtworkUrl(cand.feed_thumbnail_url),
          url: cand.url,
          entry_kind: cand.entry_kind,
        }}
        {@const baseThumb = resolvePreferredItemThumbnail(candThumbInput, {
          feedType: cand.feed_type,
          includePodcastFeedFallback: true,
        })}
        {@const candDearrow = dearrow.resolve({
          url: cand.url,
          originalTitle: cand.title,
          originalThumbnailUrl: baseThumb,
        })}
        {@const candThumbSrc = safeUsableArtworkUrl(candDearrow.thumbnailUrl)}
        {@const candThumbFallback =
          safeUsableArtworkUrl(candDearrow.fallbackThumbnailUrl) ??
          safeUsableArtworkUrl(
            resolveSecondaryItemThumbnailFallback(candThumbInput, candThumbSrc, {
              feedType: cand.feed_type,
              includePodcastFeedFallback: true,
            }),
          )}
        {@const metaParts = formatLinkCandidateMetaParts(cand)}
        {@const isLinkingThis = linkingEntryId === cand.entry_id}
        {@const isDisabled = busy || linkingEntryId !== null}
        {@const isActive = hasFreshCandidates && idx === activeIndex}
        <li
          id={`roche-link-candidate-${idx}`}
          role="option"
          tabindex="-1"
          aria-selected={isActive}
          aria-disabled={isDisabled ? 'true' : undefined}
          class="link-candidate-option"
          class:is-active={isActive}
          class:is-disabled={isDisabled}
          data-candidate-index={idx}
          onmouseenter={() => {
            if (!isResultsStale) {
              activeIndex = idx;
            }
          }}
          onclick={() => {
            if (!isDisabled) {
              void handleSelectCandidate(cand);
            }
          }}
          onkeydown={(e) => {
            if (!isDisabled) {
              handleOptionKeydown(e, cand);
            }
          }}
        >
          <RowThumbnail
            src={candThumbSrc}
            fallbackSrc={candThumbFallback}
            title={candDearrow.title}
            surface="paper"
            class="link-candidate-thumb"
          />
          <span class="link-candidate-main">
            <span class="link-candidate-title">{candDearrow.title}</span>
            {#if metaParts.length > 0 || cand.favicon_candidates.length > 0}
              <span class="link-candidate-meta">
                {#if cand.favicon_candidates.length > 0}
                  <FeedFavicon
                    title={cand.feed_title || candDearrow.title}
                    candidates={cand.favicon_candidates}
                    size="sm"
                  />
                {/if}
                <span>{metaParts.join(' · ')}</span>
              </span>
            {/if}
          </span>
          <span class="link-candidate-cta" aria-hidden="true">
            {isLinkingThis ? 'Linking…' : 'Link'}
          </span>
        </li>
      {/each}
    </ul>
  {/if}
</ModalDialog>

<style>
  :global(.link-entry-modal-body) {
    display: flex;
    flex-direction: column;
    gap: 0.75rem;
  }

  .link-entry-intro {
    margin: 0;
    font-size: 0.86rem;
    color: var(--ink-soft);
    line-height: 1.45;
  }

  .link-rebroadcast-updates-toggle {
    display: flex;
    align-items: flex-start;
    gap: 0.45rem;
    font-size: 0.82rem;
    color: var(--ink-soft);
    line-height: 1.35;
    cursor: pointer;
  }

  .link-rebroadcast-updates-toggle input {
    margin-top: 0.15rem;
    flex-shrink: 0;
  }

  .link-entry-error {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    margin: 0;
  }

  .link-entry-status {
    margin: 0;
    font-size: 0.78rem;
    color: var(--ink-faint);
    min-height: 1.15em;
  }

  .link-candidate-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 0.35rem;
    max-height: 22rem;
    overflow-y: auto;
    transition: opacity 120ms ease;
  }

  .link-candidate-list.is-stale {
    opacity: 0.6;
  }

  .link-candidate-option {
    --row-thumb-width: 3.5rem;
    --row-thumb-placeholder-size: 1.15rem;
    width: 100%;
    display: flex;
    align-items: stretch;
    justify-content: space-between;
    gap: 0.65rem;
    padding: 0 0.7rem 0 0;
    border: 1px solid var(--rule);
    border-radius: 2px;
    background: var(--paper-deep);
    color: var(--ink);
    font-family: var(--serif);
    text-align: left;
    cursor: pointer;
    box-sizing: border-box;
    overflow: hidden;
    transition: border-color 120ms ease, background 120ms ease;
  }

  .link-candidate-option :global(.link-candidate-thumb) {
    min-height: 2.75rem;
  }

  .link-candidate-option:hover:not(.is-disabled),
  .link-candidate-option.is-active {
    border-color: var(--accent);
    background: var(--paper);
  }

  .link-candidate-option.is-disabled {
    opacity: 0.6;
    cursor: not-allowed;
  }

  .link-candidate-option:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  .link-candidate-main {
    min-width: 0;
    flex: 1;
    display: flex;
    flex-direction: column;
    justify-content: center;
    gap: 0.18rem;
    padding-block: 0.5rem;
  }

  .link-candidate-title {
    font-family: var(--display);
    font-size: 0.94rem;
    line-height: 1.3;
    color: var(--ink);
    overflow-wrap: break-word;
  }

  .link-candidate-meta {
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.3rem;
    font-size: 0.76rem;
    color: var(--ink-soft);
    line-height: 1.3;
  }

  .link-candidate-cta {
    align-self: center;
    flex-shrink: 0;
    font-size: 0.74rem;
    font-weight: 600;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--accent);
  }

  @media (pointer: coarse) {
    .link-candidate-option {
      min-height: 44px;
    }

    .link-rebroadcast-updates-toggle {
      min-height: 44px;
      align-items: center;
      gap: 0.6rem;
    }

    .link-rebroadcast-updates-toggle input {
      margin-top: 0;
      width: 1.2rem;
      height: 1.2rem;
    }
  }
</style>
