<script module lang="ts">
  import type { Feed, FeedType } from '../lib/api/types';
  import {
    podcastSettingsDraftFromFeed,
    type PodcastSettingsDraft,
  } from '../lib/utils/podcastSettings';

  export interface FeedEditDraft {
    url: string;
    title: string;
    poll_interval: string | number | null;
    feed_type: FeedType;
    include_shorts: boolean;
    fetch_full_content: boolean;
    show_in_inbox: boolean;
    podcast: PodcastSettingsDraft;
  }

  export function createFeedEditDraft(feed: Feed): FeedEditDraft {
    return {
      url: feed.url,
      title: feed.title ?? '',
      poll_interval: String(feed.poll_interval),
      feed_type: feed.feed_type,
      include_shorts: Boolean(feed.include_shorts),
      fetch_full_content: Boolean(feed.fetch_full_content),
      show_in_inbox: Boolean(feed.show_in_inbox),
      podcast: podcastSettingsDraftFromFeed(feed),
    };
  }
</script>

<script lang="ts">
  import { extractDisplayHost, feedTypeLabel, formatRelativeAge } from '../lib/utils/format';
  import type { FeedBackfillCursor } from '../lib/utils/video';
  import PodcastFeedSettingsFields from './PodcastFeedSettingsFields.svelte';

  interface Props {
    feed: Feed;
    draft: FeedEditDraft;
    title: string;
    idPrefix: string;
    busy: boolean;
    backfilling: boolean;
    backfillCursor?: FeedBackfillCursor | null;
    showQuickActions?: boolean;
    statsLabel?: string | null;
    onSubmit: (e: SubmitEvent) => void;
    onCopyUrl: (url: string) => void;
    onRefresh?: () => void;
    onToggleActive?: () => void;
    onDelete?: () => void;
    onBackfill?: () => void;
  }

  let {
    feed,
    draft = $bindable(),
    title,
    idPrefix,
    busy,
    backfilling,
    backfillCursor = null,
    showQuickActions = false,
    statsLabel = '',
    onSubmit,
    onCopyUrl,
    onRefresh,
    onToggleActive,
    onDelete,
    onBackfill,
  }: Props = $props();

  let streamHref = $derived(
    `/?status=${feed.unread_count > 0 ? 'new' : 'all'}&feed=${encodeURIComponent(feed.id)}`,
  );
  let latestAge = $derived(feed.latest_entry_at ? formatRelativeAge(feed.latest_entry_at) : '');
</script>

{#if showQuickActions}
  <div class="feed-modal-quick">
    <div class="feed-modal-summary">
      <span class="badge">{feedTypeLabel(feed.feed_type)}</span>
      {#if !feed.is_active}
        <span class="badge badge-dismissed">Paused</span>
      {/if}
      {#if feed.unread_count > 0}
        <span class="list-count-badge">{feed.unread_count} new</span>
      {/if}
      <span class="feed-modal-host">{extractDisplayHost(feed.url) ?? feed.url}</span>
      {#if statsLabel}
        <span class="feed-modal-meta">· {statsLabel}</span>
      {/if}
      {#if latestAge}
        <span class="feed-modal-meta">· Latest {latestAge}</span>
      {/if}
    </div>

    {#if feed.is_active && feed.last_error}
      <div class="notice notice-error feed-modal-error" role="status">
        Error: {feed.last_error}
      </div>
    {/if}

    <div class="feed-modal-actions">
      <a class="btn btn-small btn-ghost" href={streamHref}>Open Stream →</a>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        disabled={busy || !feed.is_active}
        onclick={() => onRefresh?.()}
      >
        Refresh
      </button>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        disabled={busy}
        onclick={() => onToggleActive?.()}
      >
        {feed.is_active ? 'Pause' : 'Resume'}
      </button>
      <button
        type="button"
        class="btn btn-small btn-ghost btn-danger-quiet"
        aria-label={`Delete ${title}`}
        disabled={busy}
        onclick={() => onDelete?.()}
      >
        Delete
      </button>
    </div>
  </div>
{/if}

<form class="rail-form" class:mt-sm={!showQuickActions} onsubmit={onSubmit}>
  <div class="field">
    <label for={`${idPrefix}-url`}>Feed URL</label>
    <div class="flex-row">
      <input
        id={`${idPrefix}-url`}
        class="flex-1"
        type="text"
        inputmode="url"
        required
        bind:value={draft.url}
      />
      <button
        type="button"
        class="btn btn-small btn-ghost"
        onclick={() => onCopyUrl(draft.url)}
      >
        Copy URL
      </button>
    </div>
  </div>

  <div class="form-grid">
    <div class="field">
      <label for={`${idPrefix}-title`}>Title</label>
      <input id={`${idPrefix}-title`} type="text" required bind:value={draft.title} />
    </div>
    <div class="field">
      <label for={`${idPrefix}-poll`}>Poll Interval (min)</label>
      <input
        id={`${idPrefix}-poll`}
        type="number"
        min="5"
        max="10080"
        bind:value={draft.poll_interval}
      />
    </div>
    {#if feed.feed_type === 'rss' || feed.feed_type === 'podcast'}
      <div class="field">
        <label for={`${idPrefix}-type`}>Feed Type</label>
        <select
          id={`${idPrefix}-type`}
          bind:value={draft.feed_type}
          onchange={() => {
            if (draft.feed_type !== 'rss') {
              draft.fetch_full_content = false;
            }
          }}
        >
          <option value="rss">RSS / Atom</option>
          <option value="podcast">Podcast</option>
        </select>
      </div>
    {/if}
  </div>

  {#if feed.feed_type === 'youtube' || draft.feed_type === 'youtube'}
    <div class="field field-check mb-sm">
      <input
        id={`${idPrefix}-shorts`}
        type="checkbox"
        bind:checked={draft.include_shorts}
      />
      <label for={`${idPrefix}-shorts`}>Include YouTube Shorts</label>
    </div>
  {:else if draft.feed_type === 'rss'}
    <div class="field field-check mb-sm">
      <input
        id={`${idPrefix}-full-content`}
        type="checkbox"
        bind:checked={draft.fetch_full_content}
      />
      <label for={`${idPrefix}-full-content`}>
        Fetch full articles from original web pages
      </label>
    </div>
  {:else if draft.feed_type === 'podcast'}
    <PodcastFeedSettingsFields idPrefix={idPrefix} bind:draft={draft.podcast} />
  {/if}

  <div class="field-check-block mb-sm">
    <div class="field field-check">
      <input
        id={`${idPrefix}-show-in-inbox`}
        type="checkbox"
        aria-describedby={`${idPrefix}-show-in-inbox-hint`}
        bind:checked={draft.show_in_inbox}
      />
      <label for={`${idPrefix}-show-in-inbox`}>Show in Inbox</label>
    </div>
    <p id={`${idPrefix}-show-in-inbox-hint`} class="field-hint">
      Show new items in the main Inbox stream. You can still read them directly from this feed.
    </p>
  </div>

  <div class="flex-row flex-center">
    <button
      type="submit"
      class="btn btn-small btn-primary"
      disabled={busy || backfilling}
      aria-busy={busy}
    >
      Save Changes
    </button>
    {#if feed.feed_type === 'youtube'}
      {#if backfillCursor?.loadedOnce && !backfillCursor.hasMore}
        <span class="feed-backfill-note" role="status">All available videos loaded</span>
      {:else}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          disabled={busy || backfilling}
          aria-busy={backfilling}
          onclick={() => onBackfill?.()}
        >
          {#if backfilling}
            Loading older videos…
          {:else if backfillCursor?.failed}
            Retry loading older videos
          {:else}
            Load older videos
          {/if}
        </button>
      {/if}
    {/if}
  </div>
</form>

<style>
  .feed-modal-quick {
    padding-bottom: 0.75rem;
    margin-bottom: 0.85rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .feed-modal-summary {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem 0.45rem;
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-bottom: 0.65rem;
  }

  .feed-modal-host {
    color: var(--ink-soft);
    overflow-wrap: anywhere;
  }

  .feed-modal-meta {
    color: var(--ink-faint);
  }

  .feed-modal-error {
    margin: 0 0 0.65rem;
    padding: 0.45rem 0.7rem;
    font-size: 0.82rem;
  }

  .feed-modal-actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .feed-backfill-note {
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .field-check-block {
    display: flex;
    flex-direction: column;
    gap: 0.15rem;
  }

  .field-hint {
    margin: 0.15rem 0 0;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ink-soft);
    overflow-wrap: break-word;
  }
</style>
