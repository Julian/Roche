<script module lang="ts">
  export interface HomeHrefOverrides {
    status?: string | null;
    kind?: string | null;
    feed?: string | null;
    tag?: string | null;
    q?: string | null;
  }

  export const STATUS_TABS = [
    { key: 'new', label: 'New' },
    { key: 'finished', label: 'Finished' },
    { key: 'dismissed', label: 'Dismissed' },
    { key: 'all', label: 'All' },
  ] as const;

  export const FORMAT_OPTIONS = [
    { key: 'article', label: 'Articles' },
    { key: 'podcast', label: 'Podcasts' },
    { key: 'audio', label: 'Audio' },
    { key: 'paper', label: 'Papers' },
    { key: 'pdf', label: 'PDFs' },
    { key: 'video', label: 'Videos' },
  ] as const;

  export function formatOptionLabel(key: string): string {
    return FORMAT_OPTIONS.find((opt) => opt.key === key)?.label ?? key;
  }
</script>

<script lang="ts">
  import type { Feed, Tag } from '../lib/api/types';
  import { feedLabel } from '../lib/utils/format';
  import FeedFavicon from './FeedFavicon.svelte';
  import Icons from './Icons.svelte';

  const MAX_COLLAPSED_TAGS = 12;

  interface Props {
    statusParam: string;
    kindParam: string;
    feedParam: string;
    tagParam: string;
    totalUnread: number;
    sortedActiveFeeds: Feed[];
    feedTitlePlain?: Record<string, string>;
    feedFavicons?: Record<string, string[]>;
    sortedTags: Tag[];
    buildHref: (overrides: HomeHrefOverrides) => string;
  }

  let {
    statusParam,
    kindParam,
    feedParam,
    tagParam,
    totalUnread,
    sortedActiveFeeds,
    feedTitlePlain = {},
    feedFavicons = {},
    sortedTags,
    buildHref,
  }: Props = $props();

  let sidebarFeedFilter = $state('');
  let showAllTags = $state(false);

  let filteredFeeds = $derived.by(() => {
    const q = sidebarFeedFilter.trim().toLowerCase();
    if (!q) return sortedActiveFeeds;
    return sortedActiveFeeds.filter((f) =>
      feedLabel(f, feedTitlePlain[f.id]).toLowerCase().includes(q),
    );
  });

  let visibleTags = $derived.by(() => {
    if (showAllTags || sortedTags.length <= MAX_COLLAPSED_TAGS) {
      return sortedTags;
    }
    const sliced = sortedTags.slice(0, MAX_COLLAPSED_TAGS);
    if (tagParam && !sliced.some((t) => t.id === tagParam)) {
      const active = sortedTags.find((t) => t.id === tagParam);
      if (active) return [...sliced, active];
    }
    return sliced;
  });

  let hiddenTagCount = $derived(Math.max(0, sortedTags.length - visibleTags.length));
</script>

<aside class="inbox-sidebar" aria-label="Stream filters">
  <div class="sidebar-group">
    <div class="sidebar-heading">Views</div>
    <ul class="sidebar-list">
      {#each STATUS_TABS as tab (tab.key)}
        <li>
          <a
            href={buildHref({ status: tab.key })}
            class:is-active={statusParam === tab.key}
            aria-current={statusParam === tab.key ? 'page' : undefined}
          >
            <span class="sidebar-label">{tab.label}</span>
            {#if tab.key === 'new'}
              <span class="sidebar-count" class:has-unread={totalUnread > 0}>{totalUnread}</span>
            {/if}
          </a>
        </li>
      {/each}
    </ul>
  </div>

  <div class="sidebar-group">
    <div class="sidebar-heading">Format</div>
    <ul class="sidebar-list sidebar-format-grid">
      {#each FORMAT_OPTIONS as fmt (fmt.key)}
        <li>
          <a
            href={buildHref({ kind: kindParam === fmt.key ? null : fmt.key })}
            class:is-active={kindParam === fmt.key}
            aria-current={kindParam === fmt.key ? 'true' : undefined}
          >
            <span class="sidebar-label">{fmt.label}</span>
          </a>
        </li>
      {/each}
    </ul>
  </div>

  {#if sortedActiveFeeds.length > 0}
    <div class="sidebar-group">
      <div class="sidebar-heading-row">
        <div class="sidebar-heading">Feeds</div>
        <a class="sidebar-manage-link" href="/feeds">Manage</a>
      </div>
      <label for="inbox-sidebar-feed-filter" class="sr-only">Filter feeds</label>
      <input
        id="inbox-sidebar-feed-filter"
        type="search"
        class="sidebar-feed-filter"
        placeholder="Filter feeds…"
        bind:value={sidebarFeedFilter}
      />
      {#if filteredFeeds.length === 0}
        <p class="sidebar-empty">No matching feeds</p>
      {:else}
        <ul class="sidebar-list">
          {#each filteredFeeds as feed (feed.id)}
            {@const label = feedLabel(feed, feedTitlePlain[feed.id])}
            {@const hiddenFromInbox = !feed.show_in_inbox}
            <li>
              <a
                href={buildHref({ feed: feedParam === feed.id ? null : feed.id })}
                class:is-active={feedParam === feed.id}
                class:is-hidden-from-inbox={hiddenFromInbox}
                aria-current={feedParam === feed.id ? 'true' : undefined}
                title={hiddenFromInbox ? `${label} — Hidden from inbox` : label}
              >
                <span class="sidebar-label sidebar-feed-label">
                  <FeedFavicon
                    title={label}
                    candidates={feedFavicons[feed.id] ?? []}
                    size="sm"
                  />
                  <span class="sidebar-feed-title">{label}</span>
                </span>
                {#if hiddenFromInbox || feed.unread_count > 0}
                  <span class="sidebar-feed-trailing">
                    {#if hiddenFromInbox}
                      <span
                        class="sidebar-inbox-muted-icon"
                        title="Hidden from inbox"
                        aria-hidden="true"
                      >
                        <Icons name="eye_off" size={12} />
                      </span>
                      <span class="sr-only"> (hidden from inbox)</span>
                    {/if}
                    {#if feed.unread_count > 0}
                      <span class="sidebar-count has-unread">{feed.unread_count}</span>
                    {/if}
                  </span>
                {/if}
              </a>
            </li>
          {/each}
        </ul>
      {/if}
    </div>
  {/if}

  {#if sortedTags.length > 0}
    <div class="sidebar-group">
      <div class="sidebar-heading">Tags</div>
      <div class="sidebar-tag-list">
        {#each visibleTags as tag (tag.id)}
          <a
            href={buildHref({ tag: tagParam === tag.id ? null : tag.id })}
            class="sidebar-tag-chip"
            class:is-active={tagParam === tag.id}
            aria-current={tagParam === tag.id ? 'true' : undefined}
          >
            #{tag.name}
          </a>
        {/each}
        {#if hiddenTagCount > 0}
          <button
            type="button"
            class="sidebar-tag-more"
            onclick={() => {
              showAllTags = true;
            }}
          >
            +{hiddenTagCount} more
          </button>
        {:else if showAllTags && sortedTags.length > MAX_COLLAPSED_TAGS}
          <button
            type="button"
            class="sidebar-tag-more"
            onclick={() => {
              showAllTags = false;
            }}
          >
            Less
          </button>
        {/if}
      </div>
    </div>
  {/if}
</aside>

<style>
  .inbox-sidebar {
    position: sticky;
    top: 1.25rem;
    max-height: calc(100vh - 2.5rem);
    overflow-y: auto;
    padding-right: 0.75rem;
    border-right: 1px solid var(--rule-soft);
  }

  .sidebar-group + .sidebar-group {
    margin-top: 1.15rem;
  }

  .sidebar-heading-row {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 0.5rem;
    margin-bottom: 0.35rem;
  }

  .sidebar-heading-row .sidebar-heading {
    margin-bottom: 0;
  }

  .sidebar-heading {
    font-size: 0.7rem;
    font-weight: 700;
    letter-spacing: 0.11em;
    text-transform: uppercase;
    color: var(--ink-faint);
    margin-bottom: 0.35rem;
  }

  .sidebar-manage-link {
    font-size: 0.72rem;
    color: var(--ink-faint);
    text-decoration: none;
  }

  .sidebar-manage-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .sidebar-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .sidebar-format-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 0.1rem 0.25rem;
  }

  .sidebar-list li a {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.45rem;
    padding: 0.26rem 0.45rem;
    border-radius: 2px;
    color: var(--ink-soft);
    text-decoration: none;
    font-size: 0.85rem;
  }

  .sidebar-list li a.is-hidden-from-inbox {
    color: var(--ink-faint);
  }

  .sidebar-list li a:hover {
    background: var(--paper-deep);
    color: var(--ink);
  }

  .sidebar-list li a.is-active {
    background: var(--paper-deep);
    color: var(--accent);
    font-weight: 600;
  }

  .sidebar-feed-label {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    min-width: 0;
  }

  .sidebar-feed-title {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .sidebar-feed-trailing {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    flex-shrink: 0;
  }

  .sidebar-inbox-muted-icon {
    display: inline-flex;
    align-items: center;
    color: var(--ink-faint);
    flex-shrink: 0;
  }

  .sidebar-list li a.is-active .sidebar-inbox-muted-icon {
    color: var(--accent);
  }

  .sidebar-count {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-faint);
    flex-shrink: 0;
    font-variant-numeric: tabular-nums;
  }

  .sidebar-count.has-unread {
    color: var(--ink-soft);
    font-weight: 600;
  }

  .sidebar-list li a.is-active .sidebar-count {
    color: var(--accent);
  }

  .sidebar-feed-filter {
    width: 100%;
    padding: 0.26rem 0.48rem;
    font-size: 0.8rem;
    margin-bottom: 0.4rem;
  }

  .sidebar-empty {
    margin: 0.25rem 0 0;
    padding: 0.2rem 0.45rem;
    font-size: 0.8rem;
    font-style: italic;
    color: var(--ink-faint);
  }

  .sidebar-tag-list {
    display: flex;
    flex-wrap: wrap;
    gap: 0.3rem;
  }

  .sidebar-tag-chip {
    display: inline-flex;
    align-items: center;
    padding: 0.14rem 0.42rem;
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-size: 0.76rem;
    color: var(--ink-soft);
    text-decoration: none;
    background: transparent;
  }

  .sidebar-tag-chip:hover {
    background: var(--paper-deep);
    color: var(--ink);
    border-color: var(--control-border);
  }

  .sidebar-tag-chip.is-active {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

  .sidebar-tag-more {
    display: inline-flex;
    align-items: center;
    padding: 0.14rem 0.42rem;
    border: 1px dashed var(--control-border);
    border-radius: 2px;
    font-family: var(--serif);
    font-size: 0.74rem;
    color: var(--ink-faint);
    background: transparent;
    cursor: pointer;
  }

  .sidebar-tag-more:hover {
    color: var(--ink);
    border-color: var(--ink-soft);
  }

  @media (max-width: 880px) {
    .inbox-sidebar {
      display: none;
    }
  }
</style>
