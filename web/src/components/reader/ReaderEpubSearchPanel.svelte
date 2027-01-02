<script lang="ts">
  import { registerPageSearch } from '../../lib/stores/pageSearch.svelte';
  import type { EpubReaderController } from '../../lib/utils/epubController.svelte';
  import { splitSearchSnippet } from '../../lib/utils/epubReader';
  import { shouldIgnoreEscapeKey } from '../../lib/utils/unsavedChanges';
  import Icons from '../Icons.svelte';

  interface Props {
    epub: EpubReaderController;
    onClose: () => void;
  }

  let { epub, onClose }: Props = $props();
  let inputEl = $state<HTMLInputElement | null>(null);

  $effect(() => {
    if (!epub.searchOpen || !inputEl) return;
    inputEl.focus();
    inputEl.select();
  });

  function handleSubmit(e: SubmitEvent): void {
    e.preventDefault();
    void epub.runSearch(epub.searchQuery);
  }

  function handleClear(): void {
    epub.clearSearch();
    inputEl?.focus();
  }

  function handleKeyDown(e: KeyboardEvent): void {
    if (shouldIgnoreEscapeKey(e)) return;
    e.preventDefault();
    e.stopPropagation();
    onClose();
  }
</script>

<div id="reader-epub-search" class="epub-search-panel">
  <form
    class="epub-search-form"
    role="search"
    aria-label="Search inside book"
    onsubmit={handleSubmit}
  >
    <label for="epub-search-input" class="sr-only">Search inside this book</label>
    <input
      bind:this={inputEl}
      {@attach registerPageSearch}
      id="epub-search-input"
      type="search"
      class="epub-search-input"
      placeholder="Search words or phrases in this book…"
      bind:value={epub.searchQuery}
      onkeydown={handleKeyDown}
    />
    <button
      type="submit"
      class="btn btn-small btn-primary"
      disabled={epub.searchLoading || !epub.searchQuery.trim()}
    >
      {epub.searchLoading ? 'Searching…' : 'Find'}
    </button>
    {#if epub.searchQuery || epub.searchSubmittedQuery}
      <button type="button" class="btn btn-small btn-ghost" onclick={handleClear}>Clear</button>
    {/if}
    <button
      type="button"
      class="btn btn-small btn-ghost epub-search-close"
      aria-label="Close in-book search"
      onclick={onClose}
    >
      <Icons name="dismiss" size={14} />
    </button>
  </form>

  {#if epub.searchError}
    <div class="notice notice-error epub-search-notice" role="alert">{epub.searchError}</div>
  {:else if epub.searchLoading}
    <p class="epub-search-status" role="status">Searching book…</p>
  {:else if epub.searchSubmittedQuery}
    <p class="epub-search-status" role="status">
      {#if epub.searchResults.length === 0}
        No matches for “{epub.searchSubmittedQuery}”.
      {:else if epub.searchResults.length === 1}
        1 match for “{epub.searchSubmittedQuery}”.
      {:else}
        {epub.searchResults.length} matches for “{epub.searchSubmittedQuery}”.
      {/if}
    </p>

    {#if epub.searchResults.length > 0}
      <ol class="epub-search-results">
        {#each
          epub.searchResults as match, idx (`${match.spine_index}:${match.char_offset}:${idx}`)
        }
          <li>
            <button
              type="button"
              class="epub-search-hit"
              onclick={() => epub.jumpToSearchMatch(match)}
            >
              <span class="epub-search-hit-chapter">
                {match.chapter_title?.trim() || `Section ${match.spine_index + 1}`}
              </span>
              <span class="epub-search-hit-snippet">
                {#each
                  splitSearchSnippet(
                    match.snippet,
                    epub.searchSubmittedQuery,
                  ) as seg, sIdx (`${sIdx}:${seg.match}`)
                }
                  {#if seg.match}<mark>{seg.text}</mark>{:else}{seg.text}{/if}
                {/each}
              </span>
            </button>
          </li>
        {/each}
      </ol>
    {/if}
  {/if}
</div>

<style>
  .epub-search-panel {
    margin: -0.5rem 0 1.4rem;
    padding: 0.85rem 1rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .epub-search-form {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
  }

  .epub-search-input {
    flex: 1 1 12rem;
    min-width: 0;
    padding: 0.34rem 0.6rem;
    font-size: 0.88rem;
  }

  .epub-search-close {
    padding-inline: 0.45rem;
  }

  .epub-search-notice {
    margin: 0.65rem 0 0;
  }

  .epub-search-status {
    margin: 0.6rem 0 0;
    font-size: 0.82rem;
    color: var(--ink-soft);
  }

  .epub-search-results {
    list-style: none;
    margin: 0.65rem 0 0;
    padding: 0;
    max-height: 18rem;
    overflow-y: auto;
    border-top: 1px solid var(--rule-soft);
  }

  .epub-search-results li {
    border-bottom: 1px solid var(--rule-soft);
  }

  .epub-search-results li:last-child {
    border-bottom: none;
  }

  .epub-search-hit {
    display: flex;
    flex-direction: column;
    gap: 0.2rem;
    width: 100%;
    padding: 0.55rem 0.35rem;
    border: 0;
    background: transparent;
    color: var(--ink);
    font: inherit;
    text-align: left;
    cursor: pointer;
  }

  .epub-search-hit:hover,
  .epub-search-hit:focus-visible {
    background: var(--paper);
  }

  .epub-search-hit-chapter {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-faint);
  }

  .epub-search-hit-snippet {
    font-size: 0.86rem;
    line-height: 1.45;
    color: var(--ink-soft);
    overflow-wrap: anywhere;
  }

  .epub-search-hit-snippet mark {
    background: var(--badge-bg);
    color: var(--ink);
    padding: 0.02em 0.18em;
    border-bottom: 1.5px solid var(--accent);
    border-radius: 2px;
  }

  @media (pointer: coarse) {
    .epub-search-input,
    .epub-search-form :global(.btn) {
      min-height: 44px;
    }
  }
</style>
