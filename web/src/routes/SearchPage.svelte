<script lang="ts">
  import { untrack } from 'svelte';
  import { endpoints } from '../lib/api/endpoints';
  import type { RichSearchPayload } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import {
    clampExcerpt,
    consumptionStatusLabel,
    entryKindLabel,
    feedLabel,
    feedTypeLabel,
    formatShortDate,
    statusBadgeClass,
  } from '../lib/utils/format';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import {
    countWorkspaceSearchHits,
    feedInboxHref,
    formatSearchFeedMeta,
    hasMoreWorkspaceSearchHits,
  } from '../lib/utils/searchFeeds';
  import { distinctFeedTitle } from '../lib/utils/textSearch';
  import {
    resolvePreferredItemThumbnail,
    resolveSecondaryItemThumbnailFallback,
  } from '../lib/utils/thumbnails';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import FeedListAvatar from '../components/FeedListAvatar.svelte';
  import ListPreviewStrip from '../components/ListPreviewStrip.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import RowThumbnail from '../components/RowThumbnail.svelte';
  import TvCastMark from '../components/TvCastMark.svelte';

  const searchFetch = createRouteFetch({ fallbackError: 'Search failed.' });

  let data = $state<RichSearchPayload | null>(null);
  let loadedQuery = $state('');
  let loading = $derived(searchFetch.loading);
  let errorMsg = $derived(searchFetch.error);
  let draft = $state('');

  let qParam = $derived((router.route.query.get('q') ?? '').trim());

  let totalHits = $derived(data ? countWorkspaceSearchHits(data.results) : 0);
  let hasAnyMore = $derived(data ? hasMoreWorkspaceSearchHits(data.results) : false);
  let isCurrentQuery = $derived(Boolean(qParam && data && loadedQuery === qParam));

  let readerIds = $derived(new Set(data?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data?.subscribed_feed_ids ?? []));

  $effect(() => {
    void refresh.dataRevision;
    const query = qParam;
    draft = query;
    if (!query) {
      searchFetch.reset();
      data = null;
      loadedQuery = '';
      router.setTitle('Search');
      return;
    }
    router.setTitle(`Search: ${query}`);
    untrack(() => {
      void searchFetch.run((signal) => endpoints.home.searchRich(query, 24, signal), {
        onSuccess: (payload) => {
          data = payload;
          loadedQuery = query;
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

  function handleJumpToSection(e: MouseEvent, sectionId: string, headingId: string): void {
    if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) return;
    const heading = document.getElementById(headingId);
    const section = document.getElementById(sectionId);
    if (!heading && !section) return;
    e.preventDefault();
    (section ?? heading)?.scrollIntoView();
    heading?.focus({ preventScroll: true });
    if (typeof window !== 'undefined') {
      try {
        window.history.replaceState(
          window.history.state,
          '',
          `${window.location.pathname}${window.location.search}#${sectionId}`,
        );
      } catch {
        // Ignore history restrictions on exotic origins
      }
    }
  }
</script>

<section class="search-page" aria-label="Workspace search">
  <div class="list-detail-head">
    <div class="list-detail-title-group">
      <h2>Search</h2>
      {#if isCurrentQuery}
        <span class="list-count-badge">{totalHits}{hasAnyMore ? '+' : ''}</span>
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
        placeholder="Search feeds, works, lists, queue, inbox, diary…"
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
  {:else if !qParam}
    <p class="empty">Enter a query above to search your feeds, catalog, lists, queue, inbox, and diary.</p>
  {:else if loading && (!data || (loadedQuery !== qParam && totalHits === 0))}
    <p class="empty">Searching…</p>
  {:else if data && loadedQuery === qParam && totalHits === 0}
    <p class="empty">No results found for “{qParam}”.</p>
  {:else if data}
    {@const r = data.results}
    <div class:is-reloading={loading} aria-busy={loading}>
    <nav class="pill-bar" aria-label="Jump to result group">
      {#if r.feeds.length > 0}
        <a
          class="pill"
          href="#search-feeds"
          onclick={(e) => handleJumpToSection(e, 'search-feeds', 'search-feeds-heading')}
        >
          Feeds ({r.feeds.length}{r.feeds_has_more ? '+' : ''})
        </a>
      {/if}
      {#if r.catalog_entries.length > 0}
        <a
          class="pill"
          href="#search-catalog"
          onclick={(e) => handleJumpToSection(e, 'search-catalog', 'search-catalog-heading')}
        >
          Catalog ({r.catalog_entries.length}{r.catalog_entries_has_more ? '+' : ''})
        </a>
      {/if}
      {#if r.collections.length > 0}
        <a
          class="pill"
          href="#search-lists"
          onclick={(e) => handleJumpToSection(e, 'search-lists', 'search-lists-heading')}
        >
          Lists ({r.collections.length}{r.collections_has_more ? '+' : ''})
        </a>
      {/if}
      {#if r.want_entries.length > 0}
        <a
          class="pill"
          href="#search-queue"
          onclick={(e) => handleJumpToSection(e, 'search-queue', 'search-queue-heading')}
        >
          Queue ({r.want_entries.length}{r.want_entries_has_more ? '+' : ''})
        </a>
      {/if}
      {#if r.inbox_items.length > 0}
        <a
          class="pill"
          href="#search-inbox"
          onclick={(e) => handleJumpToSection(e, 'search-inbox', 'search-inbox-heading')}
        >
          Inbox ({r.inbox_items.length}{r.inbox_items_has_more ? '+' : ''})
        </a>
      {/if}
      {#if r.diary_logs.length > 0}
        <a
          class="pill"
          href="#search-diary"
          onclick={(e) => handleJumpToSection(e, 'search-diary', 'search-diary-heading')}
        >
          Diary ({r.diary_logs.length}{r.diary_logs_has_more ? '+' : ''})
        </a>
      {/if}
    </nav>

    {#if r.feeds.length > 0}
      <section id="search-feeds" aria-labelledby="search-feeds-heading">
        <h3 id="search-feeds-heading" tabindex="-1">
          Feeds ({r.feeds.length}{r.feeds_has_more ? '+' : ''})
        </h3>
        <ul class="search-results-list">
          {#each r.feeds as feed (feed.id)}
            {@const label = feedLabel(feed, data.title_plain[feed.id])}
            {@const feedHref = feedInboxHref(feed)}
            {@const metaLine = formatSearchFeedMeta(feed)}
            {@const excerpt = clampExcerpt(feed.description, 160)}
            <li class="search-result-row search-feed-row" class:is-paused={!feed.is_active}>
              <a
                class="search-feed-avatar"
                href={feedHref}
                tabindex="-1"
                aria-hidden="true"
              >
                <FeedListAvatar
                  title={label}
                  feedType={feed.feed_type}
                  thumbnailUrl={feed.thumbnail_url}
                  faviconCandidates={data.favicon_candidates[feed.id] ?? []}
                  size="lg"
                />
              </a>
              <div class="search-result-body">
                <div class="result-title-line">
                  <a class="result-title" href={feedHref}>
                    <MathTitle html={data.title_html[feed.id]} text={label} />
                  </a>
                  <span class="badge">{feedTypeLabel(feed.feed_type)}</span>
                  {#if !feed.is_active}
                    <span class="badge badge-dismissed">Paused</span>
                  {/if}
                </div>
                {#if metaLine}
                  <div class="result-meta">{metaLine}</div>
                {/if}
                {#if excerpt}
                  <p class="result-excerpt">{excerpt}</p>
                {/if}
              </div>
            </li>
          {/each}
        </ul>
        {#if r.feeds_has_more}
          <p class="search-section-more">
            <a href={`/feeds?q=${encodeURIComponent(qParam)}`}>View all matching feeds →</a>
          </p>
        {/if}
      </section>
    {/if}

    {#if r.catalog_entries.length > 0}
      <section id="search-catalog" aria-labelledby="search-catalog-heading">
        <h3 id="search-catalog-heading" tabindex="-1">
          Catalog ({r.catalog_entries.length}{r.catalog_entries_has_more ? '+' : ''})
        </h3>
        <ul class="search-results-list">
          {#each r.catalog_entries as entry (entry.id)}
            {@const entryHref = resolveCatalogEntryHref(entry, {
              subscribedFeedIds,
              readerItemIds: readerIds,
              returnTo: router.fullPath,
            })}
            {@const da = dearrow.resolveEntry(entry, data.title_plain, data.title_html)}
            {@const feedTitle = distinctFeedTitle(data.entry_feed_titles?.[entry.id], entry.creators)}
            {@const hasReader = readerIds.has(entry.id)}
            {@const tvLink = smartTube.resolveLink({
              url: entry.url,
              kind: entry.kind,
              itemId: hasReader ? entry.id : null,
              title: data.title_plain[entry.id] ?? entry.title,
              channel: entry.creators[0] ?? feedTitle ?? null,
              preferServerResume: hasReader,
            })}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={da.fallbackThumbnailUrl}
                title={da.title}
                href={entryHref}
                onclick={tvLink.onclick}
              />
              <div class="search-result-body">
                <a
                  class="result-title"
                  href={entryHref}
                  onclick={tvLink.onclick}
                >
                  <MathTitle html={da.titleHtml} text={da.title} />{#if tvLink.canCast}<TvCastMark
                      deviceName={tvLink.deviceName}
                    />{/if}
                </a>
                <span class="badge">{entryKindLabel(entry.kind)}</span>
                {#if entry.creators.length > 0 || feedTitle || entry.release_year || tvLink.canCast}
                  <div class="result-meta">
                    <CreatorLinks creators={entry.creators} artistLinks={data.artist_links} />
                    {#if feedTitle}
                      {#if entry.creators.length > 0} · {/if}{feedTitle}
                    {/if}
                    {#if entry.release_year}
                      {#if entry.creators.length > 0 || feedTitle} · {/if}{entry.release_year}
                    {/if}
                    {#if tvLink.canCast}
                      {#if entry.creators.length > 0 || feedTitle || entry.release_year} · {/if}<a
                        class="meta-details-link result-details-link"
                        href={entryHref}
                        aria-label={`Details for ${da.title}`}
                      >
                        Details
                      </a>
                    {/if}
                  </div>
                {/if}
              </div>
            </li>
          {/each}
        </ul>
        {#if r.catalog_entries_has_more}
          <p class="search-section-more">
            <a href={`/lists?q=${encodeURIComponent(qParam)}`}>Search full catalog →</a>
          </p>
        {/if}
      </section>
    {/if}

    {#if r.collections.length > 0}
      <section id="search-lists" aria-labelledby="search-lists-heading">
        <h3 id="search-lists-heading" tabindex="-1">
          Lists ({r.collections.length}{r.collections_has_more ? '+' : ''})
        </h3>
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
        {#if r.collections_has_more}
          <p class="search-section-more">
            Showing top {r.collections.length} lists · <a href="/lists">Browse all lists →</a>
          </p>
        {/if}
      </section>
    {/if}

    {#if r.want_entries.length > 0}
      <section id="search-queue" aria-labelledby="search-queue-heading">
        <h3 id="search-queue-heading" tabindex="-1">
          Queue ({r.want_entries.length}{r.want_entries_has_more ? '+' : ''})
        </h3>
        <ul class="search-results-list">
          {#each r.want_entries as item (`${item.queue_id}-${item.entry.id}`)}
            {@const href = resolveCatalogEntryHref(item.entry, {
              subscribedFeedIds,
              readerItemIds: readerIds,
              returnTo: router.fullPath,
            })}
            {@const da = dearrow.resolveEntry(item.entry, data.title_plain, data.title_html)}
            {@const feedTitle = distinctFeedTitle(
              data.entry_feed_titles?.[item.entry.id],
              item.entry.creators,
            )}
            {@const hasReader = readerIds.has(item.entry.id)}
            {@const tvLink = smartTube.resolveLink({
              url: item.entry.url,
              kind: item.entry.kind,
              itemId: hasReader ? item.entry.id : null,
              title: data.title_plain[item.entry.id] ?? item.entry.title,
              channel: item.entry.creators[0] ?? feedTitle ?? null,
              preferServerResume: hasReader,
            })}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={da.fallbackThumbnailUrl}
                title={da.title}
                {href}
                onclick={tvLink.onclick}
              />
              <div class="search-result-body">
                <a
                  class="result-title"
                  {href}
                  onclick={tvLink.onclick}
                >
                  <MathTitle html={da.titleHtml} text={da.title} />{#if tvLink.canCast}<TvCastMark
                      deviceName={tvLink.deviceName}
                    />{/if}
                </a>
                <span class="badge badge-started">{item.queue_title}</span>
                {#if item.entry.creators.length > 0 || feedTitle || tvLink.canCast}
                  <div class="result-meta">
                    <CreatorLinks creators={item.entry.creators} artistLinks={data.artist_links} />
                    {#if feedTitle}
                      {#if item.entry.creators.length > 0} · {/if}{feedTitle}
                    {/if}
                    {#if tvLink.canCast}
                      {#if item.entry.creators.length > 0 || feedTitle} · {/if}<a
                        class="meta-details-link result-details-link"
                        {href}
                        aria-label={`Details for ${da.title}`}
                      >
                        Details
                      </a>
                    {/if}
                  </div>
                {/if}
              </div>
            </li>
          {/each}
        </ul>
        {#if r.want_entries_has_more}
          <p class="search-section-more">
            <a href={`/queue?q=${encodeURIComponent(qParam)}`}>View all queue matches →</a>
          </p>
        {/if}
      </section>
    {/if}

    {#if r.inbox_items.length > 0}
      <section id="search-inbox" aria-labelledby="search-inbox-heading">
        <h3 id="search-inbox-heading" tabindex="-1">
          Inbox ({r.inbox_items.length}{r.inbox_items_has_more ? '+' : ''})
        </h3>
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
            {@const tvLink = smartTube.resolveLink({
              url: item.url,
              kind: item.entry_kind,
              itemId: item.id,
              title: data.title_plain[item.id] ?? item.title,
              channel: feedTitleText || (item.author?.trim() || null),
              readProgress: item.read_progress,
              duration: item.duration,
              preferServerResume: true,
            })}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={fallbackThumb}
                title={da.title}
                href={readerHref}
                onclick={tvLink.onclick}
              />
              <div class="search-result-body">
                <a
                  class="result-title"
                  href={readerHref}
                  onclick={tvLink.onclick}
                >
                  <MathTitle html={da.titleHtml} text={da.title} />{#if tvLink.canCast}<TvCastMark
                      deviceName={tvLink.deviceName}
                    />{/if}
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
                  {#if tvLink.canCast}
                    <span aria-hidden="true">·</span>
                    <a
                      class="meta-details-link result-details-link"
                      href={readerHref}
                      aria-label={`Details for ${da.title}`}
                    >
                      Details
                    </a>
                  {/if}
                </div>
              </div>
            </li>
          {/each}
        </ul>
        {#if r.inbox_items_has_more}
          <p class="search-section-more">
            <a href={`/?status=all&q=${encodeURIComponent(qParam)}`}>View all inbox matches →</a>
          </p>
        {/if}
      </section>
    {/if}

    {#if r.diary_logs.length > 0}
      <section id="search-diary" aria-labelledby="search-diary-heading">
        <h3 id="search-diary-heading" tabindex="-1">
          Diary ({r.diary_logs.length}{r.diary_logs_has_more ? '+' : ''})
        </h3>
        <ul class="search-results-list">
          {#each r.diary_logs as log (log.id)}
            {@const entryHref = resolveCatalogEntryHref(log.entry, {
              subscribedFeedIds,
              readerItemIds: readerIds,
              returnTo: router.fullPath,
            })}
            {@const da = dearrow.resolveEntry(log.entry, data.title_plain, data.title_html)}
            {@const feedTitle = distinctFeedTitle(
              data.entry_feed_titles?.[log.entry.id],
              log.entry.creators,
            )}
            {@const hasReader = readerIds.has(log.entry.id)}
            {@const tvLink = smartTube.resolveLink({
              url: log.entry.url,
              kind: log.entry.kind,
              itemId: hasReader ? log.entry.id : null,
              title: data.title_plain[log.entry.id] ?? log.entry.title,
              channel: log.entry.creators[0] ?? feedTitle ?? null,
              preferServerResume: hasReader,
            })}
            <li class="search-result-row">
              <RowThumbnail
                src={da.thumbnailUrl}
                fallbackSrc={da.fallbackThumbnailUrl}
                title={da.title}
                href={entryHref}
                onclick={tvLink.onclick}
              />
              <div class="search-result-body">
                <a
                  class="result-title"
                  href={entryHref}
                  onclick={tvLink.onclick}
                >
                  <MathTitle html={da.titleHtml} text={da.title} />{#if tvLink.canCast}<TvCastMark
                      deviceName={tvLink.deviceName}
                    />{/if}
                </a>
                <span class="badge {statusBadgeClass(log.status)}">{consumptionStatusLabel(log.status)}</span>
                <div class="result-meta">
                  {formatShortDate(log.ts)}
                  {#if log.entry.creators.length > 0}
                    · <CreatorLinks creators={log.entry.creators} artistLinks={data.artist_links} />
                  {/if}
                  {#if feedTitle}
                    · {feedTitle}
                  {/if}
                  {#if log.notes}
                    — {log.notes}
                  {/if}
                  {#if tvLink.canCast}
                    · <a
                      class="meta-details-link result-details-link"
                      href={entryHref}
                      aria-label={`Details for ${da.title}`}
                    >
                      Details
                    </a>
                  {/if}
                </div>
              </div>
            </li>
          {/each}
        </ul>
        {#if r.diary_logs_has_more}
          <p class="search-section-more">
            Showing top {r.diary_logs.length} diary logs · <a href="/diary?status=all">Open diary →</a>
          </p>
        {/if}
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
    min-width: min(12rem, 100%);
  }

  .search-input-shell .search-input {
    width: 100%;
    min-width: 0;
  }

  h3[tabindex='-1']:focus:not(:focus-visible) {
    outline: none;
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

  ul.search-results-list li.search-feed-row {
    align-items: flex-start;
    padding: 0.6rem 0;
  }

  ul.search-results-list li.search-feed-row .search-result-body {
    padding-block: 0;
  }

  ul.search-results-list li.search-feed-row.is-paused :global(.feed-list-avatar),
  ul.search-results-list li.search-feed-row.is-paused :global(.feed-favicon) {
    opacity: 0.72;
  }

  .search-feed-avatar {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 2.75rem;
    height: 2.75rem;
    flex-shrink: 0;
    border-radius: 3px;
    text-decoration: none;
  }

  .search-feed-avatar:has(:global(.feed-favicon)) {
    background: var(--paper-deep);
    border: 1px solid var(--rule-soft);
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

  .result-title-line {
    display: flex;
    align-items: baseline;
    flex-wrap: wrap;
    gap: 0.25rem 0.45rem;
  }

  .result-title {
    font-family: var(--display);
    font-size: 1.02rem;
    color: var(--ink);
    text-decoration: none;
    margin-right: 0.45rem;
    overflow-wrap: anywhere;
  }

  .result-title-line .result-title {
    margin-right: 0;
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
    overflow-wrap: break-word;
  }

  .result-details-link {
    color: var(--link);
  }

  .result-details-link:hover {
    color: var(--link-hover);
  }

  .result-excerpt {
    margin: 0.25rem 0 0;
    font-size: 0.84rem;
    line-height: 1.45;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
    overflow-wrap: break-word;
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

  .search-section-more {
    margin: 0.55rem 0 0;
    font-size: 0.84rem;
    color: var(--ink-soft);
  }

  .search-section-more a {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    color: var(--link);
    text-decoration: none;
  }

  .search-section-more a:hover {
    color: var(--link-hover);
    text-decoration: underline;
  }
</style>
