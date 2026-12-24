<script lang="ts">
  import { untrack } from 'svelte';
  import { endpoints } from '../lib/api/endpoints';
  import type { RichSearchPayload } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import {
    consumptionStatusLabel,
    entryKindLabel,
    formatShortDate,
    statusBadgeClass,
  } from '../lib/utils/format';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import {
    resolvePreferredItemThumbnail,
    resolveSecondaryItemThumbnailFallback,
  } from '../lib/utils/thumbnails';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import ListPreviewStrip from '../components/ListPreviewStrip.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import RowThumbnail from '../components/RowThumbnail.svelte';

  const searchFetch = createRouteFetch({ fallbackError: 'Search failed.' });

  let data = $state<RichSearchPayload | null>(null);
  let loading = $derived(searchFetch.loading);
  let errorMsg = $derived(searchFetch.error);
  let draft = $state('');

  let qParam = $derived((router.route.query.get('q') ?? '').trim());

  let totalHits = $derived.by(() => {
    if (!data) return 0;
    const r = data.results;
    return (
      r.catalog_entries.length +
      r.collections.length +
      r.want_entries.length +
      r.inbox_items.length +
      r.diary_logs.length
    );
  });

  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data?.subscribed_feed_ids ?? []));

  $effect(() => {
    void refresh.dataRevision;
    const query = qParam;
    draft = query;
    if (!query) {
      searchFetch.reset();
      data = null;
      router.setTitle('Search');
      return;
    }
    router.setTitle(`Search: ${query}`);
    untrack(() => {
      void searchFetch.run((signal) => endpoints.home.searchRich(query, 24, signal), {
        onSuccess: (payload) => {
          data = payload;
        },
      });
    });
    return () => searchFetch.abort();
  });

  function handleSubmit(e: SubmitEvent): void {
    e.preventDefault();
    const clean = draft.trim();
    router.navigate(clean ? `/search?q=${encodeURIComponent(clean)}` : '/search');
  }
</script>

<section class="search-page" aria-label="Workspace search">
  <div class="list-detail-head">
    <div class="list-detail-title-group">
      <h2>Search</h2>
      {#if qParam && data}
        <span class="list-count-badge">{totalHits}</span>
      {/if}
    </div>
  </div>

  <form class="search-form" onsubmit={handleSubmit}>
    <div class="search-kbd-wrap search-input-shell">
      <label for="page-search-input" class="sr-only">Search across Roche</label>
      <input
        id="page-search-input"
        type="search"
        class="search-input"
        placeholder="Search works, lists, queue, inbox, diary…"
        bind:value={draft}
        use:registerPageSearch
      />
      {#if !draft}
        <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
      {/if}
    </div>
    <button type="submit" class="btn btn-primary">Search</button>
    {#if qParam}
      <a class="btn btn-ghost" href="/search">Clear</a>
    {/if}
  </form>

  {#if errorMsg}
    <div class="notice notice-error" role="alert">{errorMsg}</div>
  {:else if loading && !data}
    <p class="empty">Searching…</p>
  {:else if !qParam}
    <p class="empty">Enter a query above to search your catalog, lists, queue, inbox, and diary.</p>
  {:else if data && totalHits === 0}
    <p class="empty">No results found for “{qParam}”.</p>
  {:else if data}
    {@const r = data.results}
    <div class:is-reloading={loading} aria-busy={loading}>
    <div class="pill-bar" aria-label="Jump to result group">
      {#if r.catalog_entries.length > 0}
        <a class="pill" href="#search-catalog">Catalog ({r.catalog_entries.length})</a>
      {/if}
      {#if r.collections.length > 0}
        <a class="pill" href="#search-lists">Lists ({r.collections.length})</a>
      {/if}
      {#if r.want_entries.length > 0}
        <a class="pill" href="#search-queue">Queue ({r.want_entries.length})</a>
      {/if}
      {#if r.inbox_items.length > 0}
        <a class="pill" href="#search-inbox">Inbox ({r.inbox_items.length})</a>
      {/if}
      {#if r.diary_logs.length > 0}
        <a class="pill" href="#search-diary">Diary ({r.diary_logs.length})</a>
      {/if}
    </div>

    {#if r.catalog_entries.length > 0}
      <section id="search-catalog">
        <h3>Catalog Works ({r.catalog_entries.length})</h3>
        <ul class="search-results-list">
          {#each r.catalog_entries as entry (entry.id)}
            {@const entryHref = resolveCatalogEntryHref(entry, { subscribedFeedIds })}
            {@const da = dearrow.resolveEntry(entry, data.title_plain, data.title_html)}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={da.fallbackThumbnailUrl}
                title={da.title}
                href={entryHref}
              />
              <div class="search-result-body">
                <a class="result-title" href={entryHref}>
                  <MathTitle html={da.titleHtml} text={da.title} />
                </a>
                <span class="badge">{entryKindLabel(entry.kind)}</span>
                {#if entry.creators.length > 0 || entry.release_year}
                  <div class="result-meta">
                    <CreatorLinks creators={entry.creators} artistLinks={data.artist_links} />
                    {#if entry.release_year}
                      {#if entry.creators.length > 0} · {/if}{entry.release_year}
                    {/if}
                  </div>
                {/if}
              </div>
            </li>
          {/each}
        </ul>
      </section>
    {/if}

    {#if r.collections.length > 0}
      <section id="search-lists">
        <h3>Lists ({r.collections.length})</h3>
        <ul class="search-results-list">
          {#each r.collections as col (col.id)}
            {@const colThumbs = data.collection_previews[col.id] ?? []}
            <li class="search-result-list-row">
              <a
                class="result-title"
                href={`/lists/${encodeURIComponent(col.slug ?? col.id)}`}
              >
                {col.title}
              </a>
              <span class="list-count-badge">{col.member_count}</span>
              {#if col.summary}
                <div class="result-meta">{col.summary}</div>
              {/if}
              <ListPreviewStrip thumbs={colThumbs} size="sm" />
            </li>
          {/each}
        </ul>
      </section>
    {/if}

    {#if r.want_entries.length > 0}
      <section id="search-queue">
        <h3>Queue ({r.want_entries.length})</h3>
        <ul class="search-results-list">
          {#each r.want_entries as item (`${item.queue_id}-${item.entry.id}`)}
            {@const href = resolveCatalogEntryHref(item.entry, {
              subscribedFeedIds,
              readerItemIds: readerIds,
              returnTo: router.fullPath,
            })}
            {@const da = dearrow.resolveEntry(item.entry, data.title_plain, data.title_html)}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={da.fallbackThumbnailUrl}
                title={da.title}
                {href}
              />
              <div class="search-result-body">
                <a class="result-title" {href}>
                  <MathTitle html={da.titleHtml} text={da.title} />
                </a>
                <span class="badge badge-started">{item.queue_title}</span>
                {#if item.entry.creators.length > 0}
                  <div class="result-meta">
                    <CreatorLinks creators={item.entry.creators} artistLinks={data.artist_links} />
                  </div>
                {/if}
              </div>
            </li>
          {/each}
        </ul>
      </section>
    {/if}

    {#if r.inbox_items.length > 0}
      <section id="search-inbox">
        <h3>Feed Inbox ({r.inbox_items.length})</h3>
        <ul class="search-results-list">
          {#each r.inbox_items as item (item.id)}
            {@const feedTitleText = item.feed_title?.trim() ?? ''}
            {@const sourceLabel = feedTitleText || 'Saved'}
            {@const readerHref = `/reader/${encodeURIComponent(item.id)}?return_to=${encodeURIComponent(router.fullPath)}`}
            {@const baseThumb = resolvePreferredItemThumbnail(item, {
              includePodcastFeedFallback: true,
            })}
            {@const da = dearrow.resolve({
              url: item.url,
              originalTitle: data.title_plain[item.id] ?? item.title,
              originalThumbnailUrl: baseThumb,
              titleHtml: data.title_html[item.id],
            })}
            {@const fallbackThumb =
              da.fallbackThumbnailUrl ??
              resolveSecondaryItemThumbnailFallback(item, da.thumbnailUrl, {
                includePodcastFeedFallback: true,
              })}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={fallbackThumb}
                title={da.title}
                href={readerHref}
              />
              <div class="search-result-body">
                <a class="result-title" href={readerHref}>
                  <MathTitle html={da.titleHtml} text={da.title} />
                </a>
                {#if item.is_finished}
                  <span class="badge badge-finished">✓ Finished</span>
                {:else if item.status === 'archived'}
                  <span class="badge badge-dismissed">Dismissed</span>
                {/if}
                <div class="result-meta result-meta-feed">
                  <span class="result-feed-source">
                    <FeedFavicon
                      title={sourceLabel}
                      candidates={data.favicon_candidates[item.id] ?? []}
                      size="sm"
                    />
                    <span>{sourceLabel}</span>
                  </span>
                  <span aria-hidden="true">·</span>
                  <span>{formatShortDate(item.published_at ?? item.created_at)}</span>
                </div>
              </div>
            </li>
          {/each}
        </ul>
      </section>
    {/if}

    {#if r.diary_logs.length > 0}
      <section id="search-diary">
        <h3>Diary ({r.diary_logs.length})</h3>
        <ul class="search-results-list">
          {#each r.diary_logs as log (log.id)}
            {@const entryHref = resolveCatalogEntryHref(log.entry, { subscribedFeedIds })}
            {@const da = dearrow.resolveEntry(log.entry, data.title_plain, data.title_html)}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={da.fallbackThumbnailUrl}
                title={da.title}
                href={entryHref}
              />
              <div class="search-result-body">
                <a class="result-title" href={entryHref}>
                  <MathTitle html={da.titleHtml} text={da.title} />
                </a>
                <span class="badge {statusBadgeClass(log.status)}">{consumptionStatusLabel(log.status)}</span>
                <div class="result-meta">
                  {formatShortDate(log.ts)}
                  {#if log.entry.creators.length > 0}
                    · <CreatorLinks creators={log.entry.creators} artistLinks={data.artist_links} />
                  {/if}
                  {#if log.notes}
                    — {log.notes}
                  {/if}
                </div>
              </div>
            </li>
          {/each}
        </ul>
      </section>
    {/if}
    </div>
  {/if}
</section>

<style>
  .search-page {
    width: 100%;
  }

  .search-input-shell {
    flex: 1;
    min-width: 12rem;
  }

  .search-input-shell .search-input {
    width: 100%;
  }

  ul.search-results-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  ul.search-results-list li.search-result-row {
    --row-thumb-width: 4.75rem;
    --row-thumb-placeholder-size: 1.35rem;
    display: flex;
    align-items: stretch;
    gap: 0.7rem;
    padding: 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  ul.search-results-list li.search-result-list-row {
    padding: 0.6rem 0;
    border-bottom: 1px solid var(--rule-soft);
  }

  .search-result-body {
    flex: 1 1 0;
    min-width: 0;
    padding-block: 0.55rem;
  }

  @media (max-width: 600px) {
    ul.search-results-list li.search-result-row {
      --row-thumb-width: 3.75rem;
      --row-thumb-placeholder-size: 1.15rem;
      gap: 0.55rem;
    }
  }

  .result-title {
    font-family: var(--display);
    font-size: 1.02rem;
    color: var(--ink);
    text-decoration: none;
    margin-right: 0.45rem;
  }

  .result-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .result-meta {
    font-size: 0.82rem;
    color: var(--ink-faint);
    margin-top: 0.15rem;
    max-width: var(--prose-measure);
  }

  .result-meta-feed {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.2rem 0.45rem;
  }

  .result-feed-source {
    display: inline-flex;
    align-items: center;
    gap: 0.32rem;
  }
</style>
