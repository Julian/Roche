<script lang="ts">
  import type { Feed, Tag } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { feedLabel } from '../lib/utils/format';
  import {
    FORMAT_OPTIONS,
    STATUS_TABS,
    type HomeHrefOverrides,
  } from './HomeSidebar.svelte';

  interface Props {
    statusParam: string;
    kindParam: string;
    feedParam: string;
    tagParam: string;
    totalUnread: number;
    sortedActiveFeeds: Feed[];
    activeFeed?: Feed | null;
    feedTitlePlain?: Record<string, string>;
    sortedTags: Tag[];
    hasWidgets: boolean;
    buildHref: (overrides: HomeHrefOverrides) => string;
  }

  let {
    statusParam,
    kindParam,
    feedParam,
    tagParam,
    totalUnread,
    sortedActiveFeeds,
    activeFeed = null,
    feedTitlePlain = {},
    sortedTags,
    hasWidgets,
    buildHref,
  }: Props = $props();

  let activeMobileFilterCount = $derived(
    (kindParam ? 1 : 0) + (feedParam ? 1 : 0) + (tagParam ? 1 : 0),
  );
  let selectableFeeds = $derived(
    activeFeed && !activeFeed.is_active
      ? [activeFeed, ...sortedActiveFeeds]
      : sortedActiveFeeds,
  );
</script>

<div class="inbox-mobile-filters">
  <div class="mobile-status-strip">
    <div class="pill-bar mobile-status-pills mt-0 mb-0">
      {#each STATUS_TABS as tab (tab.key)}
        <a
          class="pill"
          class:is-active={statusParam === tab.key}
          aria-current={statusParam === tab.key ? 'page' : undefined}
          href={buildHref({ status: tab.key })}
        >
          {tab.key === 'new' ? `New (${totalUnread})` : tab.label}
        </a>
      {/each}
    </div>
    {#if hasWidgets}
      <a class="pill mobile-rail-jump" href="#home-rail">Widgets ↓</a>
    {/if}
  </div>

  <details
    class="mobile-disclosure mobile-filter-disclosure"
    data-default-open="1"
    open={activeMobileFilterCount > 0 || undefined}
  >
    <summary>
      Filters{#if activeMobileFilterCount > 0} ({activeMobileFilterCount}){/if}
    </summary>
    <div class="mobile-filter-grid">
      <div>
        <label for="mobile-kind-select" class="sr-only">Select format</label>
        <select
          id="mobile-kind-select"
          class="w-full"
          value={kindParam}
          onchange={(e) => {
            const val = (e.currentTarget as HTMLSelectElement).value;
            router.navigate(buildHref({ kind: val || null }));
          }}
        >
          <option value="">All formats</option>
          {#each FORMAT_OPTIONS as fmt (fmt.key)}
            <option value={fmt.key}>{fmt.label}</option>
          {/each}
        </select>
      </div>

      {#if selectableFeeds.length > 0}
        <div>
          <label for="mobile-feed-select" class="sr-only">Select feed</label>
          <select
            id="mobile-feed-select"
            class="w-full"
            value={feedParam}
            onchange={(e) => {
              const val = (e.currentTarget as HTMLSelectElement).value;
              router.navigate(buildHref({ feed: val || null }));
            }}
          >
            <option value="">All active feeds</option>
            {#each selectableFeeds as feed (feed.id)}
              <option value={feed.id} selected={feed.id === feedParam}>
                {feedLabel(feed, feedTitlePlain[feed.id])}{!feed.is_active ? ' · paused' : ''}{!feed.show_in_inbox ? ' · hidden' : ''}{feed.unread_count > 0 ? ` (${feed.unread_count})` : ''}
              </option>
            {/each}
          </select>
        </div>
      {/if}

      {#if sortedTags.length > 0}
        <div>
          <label for="mobile-tag-select" class="sr-only">Select tag</label>
          <select
            id="mobile-tag-select"
            class="w-full"
            value={tagParam}
            onchange={(e) => {
              const val = (e.currentTarget as HTMLSelectElement).value;
              router.navigate(buildHref({ tag: val || null }));
            }}
          >
            <option value="">All tags</option>
            {#each sortedTags as tag (tag.id)}
              <option value={tag.id}>#{tag.name}</option>
            {/each}
          </select>
        </div>
      {/if}
    </div>
  </details>
</div>

<style>
  .inbox-mobile-filters {
    display: none;
    margin-bottom: 0.9rem;
  }

  .mobile-status-strip {
    display: flex;
    align-items: center;
    gap: 0.4rem;
    margin-bottom: 0.5rem;
  }

  .mobile-status-pills {
    flex: 1 1 auto;
    min-width: 0;
    flex-wrap: nowrap;
    overflow-x: auto;
    scrollbar-width: none;
    -webkit-overflow-scrolling: touch;
  }

  .mobile-status-pills::-webkit-scrollbar {
    display: none;
  }

  .mobile-status-pills .pill,
  .mobile-rail-jump {
    flex-shrink: 0;
    white-space: nowrap;
  }

  .mobile-filter-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(11rem, 1fr));
    gap: 0.45rem;
  }

  @media (max-width: 880px) {
    .inbox-mobile-filters {
      display: block;
    }
  }
</style>
