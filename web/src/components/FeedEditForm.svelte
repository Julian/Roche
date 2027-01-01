<script module lang="ts">
  export { createFeedEditDraft, type FeedEditDraft } from '../lib/utils/unsavedChanges';
</script>

<script lang="ts">
  import type { Feed } from '../lib/api/types';
  import type { FeedEditDraft } from '../lib/utils/unsavedChanges';
  import { isActiveFinishedPodcast } from '../lib/utils/feedSort';
  import { extractDisplayHost, feedTypeLabel, formatRelativeAge } from '../lib/utils/format';
  import { MAX_FEED_POLL_INTERVAL, MIN_FEED_POLL_INTERVAL } from '../lib/utils/feedSubscribe';
  import { feedInboxHref } from '../lib/utils/searchFeeds';
  import { describeFeedExternalLink, type FeedBackfillCursor } from '../lib/utils/video';
  import FeedTypeSettingsFields from './FeedTypeSettingsFields.svelte';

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

  let streamHref = $derived(feedInboxHref(feed));
  let hasExistingTitle = $derived(Boolean(feed.title?.trim()));
  let externalLink = $derived(describeFeedExternalLink(feed));
  let latestAge = $derived(feed.latest_entry_at ? formatRelativeAge(feed.latest_entry_at) : '');
</script>

{#if showQuickActions}
  <div class="feed-modal-quick">
    <div class="feed-modal-summary">
      <span class="badge">{feedTypeLabel(feed.feed_type)}</span>
      {#if !feed.is_active}
        <span class="badge badge-dismissed">Paused</span>
      {:else if isActiveFinishedPodcast(feed)}
        <span class="badge badge-finished">Finished</span>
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
      <div class="notice notice-error feed-modal-error" role="status">Error: {feed.last_error}</div>
    {/if}

    <div class="feed-modal-actions">
      <a class="btn btn-small btn-ghost" href={streamHref}>Open Stream →</a>
      {#if externalLink}
        <a
          class="btn btn-small btn-ghost"
          href={externalLink.href}
          target="_blank"
          rel="noopener noreferrer"
        >
          {externalLink.buttonLabel} <span aria-hidden="true">↗</span><span class="sr-only">
            — {title} (opens in new tab)
          </span>
        </a>
      {/if}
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
        class="flex-1 feed-url-input"
        type="text"
        inputmode="url"
        required
        bind:value={draft.url}
      />
      <button type="button" class="btn btn-small btn-ghost" onclick={() => onCopyUrl(draft.url)}>
        Copy URL
      </button>
      {#if !showQuickActions && externalLink}
        <a
          class="btn btn-small btn-ghost"
          href={externalLink.href}
          target="_blank"
          rel="noopener noreferrer"
        >
          {externalLink.buttonLabel} <span aria-hidden="true">↗</span><span class="sr-only">
            — {title} (opens in new tab)
          </span>
        </a>
      {/if}
    </div>
  </div>

  <div class="form-grid">
    <div class="field">
      <label for={`${idPrefix}-title`}>Title</label>
      <input
        id={`${idPrefix}-title`}
        type="text"
        required={hasExistingTitle}
        placeholder={hasExistingTitle ? undefined : 'Auto-detected from feed'}
        bind:value={draft.title}
      />
    </div>
    <div class="field">
      <label for={`${idPrefix}-poll`}>Poll Interval (min)</label>
      <input
        id={`${idPrefix}-poll`}
        type="number"
        min={MIN_FEED_POLL_INTERVAL}
        max={MAX_FEED_POLL_INTERVAL}
        required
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

  <FeedTypeSettingsFields
    {idPrefix}
    feedType={feed.feed_type === 'youtube' ? 'youtube' : draft.feed_type}
    bind:includeShorts={draft.include_shorts}
    bind:fetchFullContent={draft.fetch_full_content}
    bind:showInInbox={draft.show_in_inbox}
    bind:podcast={draft.podcast}
    spaced
  />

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
    overflow-wrap: anywhere;
  }

  .feed-modal-actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .feed-url-input {
    min-width: min(14rem, 100%);
  }

  .feed-backfill-note {
    font-size: 0.8rem;
    color: var(--ink-faint);
  }
</style>
