<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { api, ApiError } from '../lib/api/client';
  import type { CreateFeedRequest, Feed, FeedType, UpdateFeedRequest } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    extractDisplayHost,
    feedLabel,
    feedTypeLabel,
    formatRelativeAge,
    normalizeUrlInput,
  } from '../lib/utils/format';
  import {
    backfillYouTubeFeed,
    formatBackfillToast,
    isYouTubeChannelInput,
    type FeedBackfillCursor,
  } from '../lib/utils/video';
  import {
    buildPodcastCreatePayload,
    buildPodcastUpdatePayload,
    createDefaultPodcastSettingsDraft,
    getPodcastFeedBadges,
    podcastSettingsDraftFromFeed,
    type PodcastSettingsDraft,
  } from '../lib/utils/podcastSettings';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import PodcastFeedSettingsFields from '../components/PodcastFeedSettingsFields.svelte';

  let feeds = $state<Feed[]>([]);
  let loading = $state(true);
  let errorMsg = $state<string | null>(null);

  // Filters synced with URL
  let statusFilter = $state<'all' | 'active' | 'errors' | 'paused'>('all');
  let kindFilter = $state<'all' | FeedType>('all');
  let searchQuery = $state('');

  // Subscribe form
  let subUrl = $state('');
  let subType = $state<FeedType>('rss');
  let subTypeTouched = $state(false);
  let subTitle = $state('');
  let subIncludeShorts = $state(false);
  let subFetchFullContent = $state(false);
  let subPodcast = $state<PodcastSettingsDraft>(createDefaultPodcastSettingsDraft());
  let subBusy = $state(false);

  // OPML import
  let opmlText = $state('');
  let opmlBusy = $state(false);

  // Per-feed inline edit drafts
  let editDrafts = $state<
    Record<
      string,
      {
        url: string;
        title: string;
        poll_interval: string | number | null;
        feed_type: FeedType;
        include_shorts: boolean;
        fetch_full_content: boolean;
        podcast: PodcastSettingsDraft;
      }
    >
  >({});
  let openEditIds = $state<Set<string>>(new Set());
  let busyIds = $state<Set<string>>(new Set());
  let backfillByFeed = $state<Record<string, FeedBackfillCursor>>({});
  let backfillBusyIds = $state<Set<string>>(new Set());
  let loadController: AbortController | null = null;

  let activeCount = $derived(feeds.filter((f) => f.is_active).length);
  let pausedCount = $derived(feeds.filter((f) => !f.is_active).length);
  let errorCount = $derived(feeds.filter((f) => f.is_active && Boolean(f.last_error)).length);
  let hasActiveFilters = $derived(
    statusFilter !== 'all' || kindFilter !== 'all' || searchQuery.trim().length > 0,
  );

  function clearFilters(): void {
    statusFilter = 'all';
    kindFilter = 'all';
    searchQuery = '';
    syncUrl();
  }

  let filteredFeeds = $derived.by(() => {
    const q = searchQuery.trim().toLowerCase();
    return [...feeds]
      .sort((a, b) => {
        const rank = (f: Feed) => (f.is_active && f.last_error ? 0 : f.is_active ? 1 : 2);
        return rank(a) - rank(b) || feedLabel(a).localeCompare(feedLabel(b));
      })
      .filter((f) => {
        if (statusFilter === 'active' && !f.is_active) return false;
        if (statusFilter === 'paused' && f.is_active) return false;
        if (statusFilter === 'errors' && (!f.is_active || !f.last_error)) return false;
        if (kindFilter !== 'all' && f.feed_type !== kindFilter) return false;
        if (q && !`${feedLabel(f)} ${f.url}`.toLowerCase().includes(q)) return false;
        return true;
      });
  });

  function syncUrl(): void {
    const sp = new URLSearchParams();
    if (statusFilter !== 'all') sp.set('status', statusFilter);
    if (kindFilter !== 'all') sp.set('kind', kindFilter);
    if (searchQuery.trim()) sp.set('q', searchQuery.trim());
    router.replaceSearch(sp);
  }

  function handleEditDetailsToggle(feedId: string, isOpen: boolean): void {
    const next = new Set(openEditIds);
    if (isOpen) {
      next.add(feedId);
    } else {
      next.delete(feedId);
    }
    openEditIds = next;
  }

  async function loadFeeds(opts?: {
    preserveOpenDrafts?: boolean;
    forceRefreshDraftId?: string;
  }): Promise<void> {
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    loading = true;
    errorMsg = null;
    try {
      const res = await api.get<{ feeds: Feed[] }>('/api/v1/feeds', controller.signal);
      if (controller.signal.aborted) return;
      feeds = res.feeds;
      feedPrefs.syncFromFeeds(res.feeds);
      const drafts: typeof editDrafts = {};
      for (const f of res.feeds) {
        const existing = editDrafts[f.id];
        if (
          opts?.preserveOpenDrafts &&
          openEditIds.has(f.id) &&
          f.id !== opts.forceRefreshDraftId &&
          existing
        ) {
          drafts[f.id] = existing;
        } else {
          drafts[f.id] = {
            url: f.url,
            title: f.title ?? '',
            poll_interval: String(f.poll_interval),
            feed_type: f.feed_type,
            include_shorts: Boolean(f.include_shorts),
            fetch_full_content: Boolean(f.fetch_full_content),
            podcast: podcastSettingsDraftFromFeed(f),
          };
        }
      }
      editDrafts = drafts;
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      errorMsg = err instanceof ApiError ? err.message : 'Unable to load feeds.';
    } finally {
      if (!controller.signal.aborted) {
        loading = false;
      }
    }
  }

  $effect(() => {
    const q = router.route.query;
    const st = q.get('status');
    statusFilter =
      st === 'active' || st === 'errors' || st === 'paused' ? st : 'all';
    const kd = q.get('kind');
    kindFilter =
      kd === 'rss' || kd === 'podcast' || kd === 'youtube' || kd === 'arxiv' ? kd : 'all';
    const nextQ = q.get('q') ?? '';
    if (untrack(() => searchQuery).trim() !== nextQ) {
      searchQuery = nextQ;
    }
  });

  onMount(() => {
    router.setTitle('Feeds');
    void loadFeeds();
    const unsub = refresh.onRefreshComplete(() => void loadFeeds({ preserveOpenDrafts: true }));
    return () => {
      unsub();
      loadController?.abort();
    };
  });

  function handleSubUrlInput(): void {
    if (subTypeTouched) return;
    if (isYouTubeChannelInput(subUrl)) {
      subType = 'youtube';
      subFetchFullContent = false;
    } else if (subType === 'youtube') {
      subType = 'rss';
    }
  }

  async function handleSubscribe(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const url = normalizeUrlInput(subUrl);
    if (!url || subBusy) return;
    const effectiveType: FeedType =
      !subTypeTouched && isYouTubeChannelInput(url) ? 'youtube' : subType;
    const payload: CreateFeedRequest = {
      url,
      feed_type: effectiveType,
      title: subTitle.trim() || null,
    };
    if (effectiveType === 'youtube') {
      payload.include_shorts = subIncludeShorts;
    } else if (effectiveType === 'rss') {
      payload.fetch_full_content = subFetchFullContent;
    } else if (effectiveType === 'podcast') {
      Object.assign(payload, buildPodcastCreatePayload(subPodcast));
    }
    subBusy = true;
    try {
      const created = await api.post<Feed>('/api/v1/feeds?background=true', payload);
      subUrl = '';
      subTitle = '';
      subIncludeShorts = false;
      subFetchFullContent = false;
      subPodcast = createDefaultPodcastSettingsDraft();
      subType = 'rss';
      subTypeTouched = false;
      toast.show(`Subscribed to '${feedLabel(created)}' (refreshing in background)`);
      refresh.startPolling();
      await loadFeeds();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to subscribe to feed.', {
        isError: true,
      });
    } finally {
      subBusy = false;
    }
  }

  async function handleSaveFeed(e: SubmitEvent, feed: Feed): Promise<void> {
    e.preventDefault();
    if (busyIds.has(feed.id)) return;
    const draft = editDrafts[feed.id];
    if (!draft) return;
    busyIds = new Set([...busyIds, feed.id]);
    try {
      const pollInt = Number.parseInt(String(draft.poll_interval ?? ''), 10);
      const normalizedUrl = normalizeUrlInput(draft.url);
      const urlChanged = normalizedUrl !== feed.url;
      const isYouTube = feed.feed_type === 'youtube' || draft.feed_type === 'youtube';
      const isRss = draft.feed_type === 'rss';
      const isPodcast = draft.feed_type === 'podcast';
      const payload: UpdateFeedRequest = {
        url: urlChanged ? normalizedUrl : undefined,
        title: draft.title.trim() || undefined,
        poll_interval: Number.isFinite(pollInt) ? Math.max(5, Math.min(10080, pollInt)) : undefined,
        feed_type: draft.feed_type,
        include_shorts: isYouTube ? draft.include_shorts : undefined,
        fetch_full_content: isRss
          ? draft.fetch_full_content
          : feed.fetch_full_content
            ? false
            : undefined,
        ...(isPodcast ? buildPodcastUpdatePayload(draft.podcast) : {}),
      };
      const updated = await api.patch<Feed>(
        `/api/v1/feeds/${encodeURIComponent(feed.id)}?background=true`,
        payload,
      );
      feedPrefs.syncSingleFeed(updated);
      player.syncSkipEndingSetting(updated.id, updated.skip_ending_secs ?? 0);
      if (
        feed.url !== updated.url ||
        Boolean(feed.include_shorts) !== Boolean(updated.include_shorts)
      ) {
        const nextBackfill = { ...backfillByFeed };
        delete nextBackfill[feed.id];
        backfillByFeed = nextBackfill;
      }
      const enabledFullContent = !feed.fetch_full_content && Boolean(updated.fetch_full_content);
      const shouldRefresh =
        updated.is_active &&
        (feed.url !== updated.url ||
          (!feed.include_shorts && Boolean(updated.include_shorts)) ||
          enabledFullContent);
      toast.show(
        shouldRefresh
          ? feed.url !== updated.url
            ? 'Updated feed URL (refreshing in background)'
            : enabledFullContent
              ? 'Updated feed settings (fetching full articles in background)'
              : 'Updated feed settings (refreshing in background)'
          : 'Updated feed',
      );
      if (shouldRefresh) refresh.startPolling();
      await loadFeeds({ preserveOpenDrafts: true, forceRefreshDraftId: feed.id });
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update feed.', {
        isError: true,
      });
    } finally {
      const next = new Set(busyIds);
      next.delete(feed.id);
      busyIds = next;
    }
  }

  async function handleBackfillFeed(feed: Feed): Promise<void> {
    if (backfillBusyIds.has(feed.id) || busyIds.has(feed.id)) return;
    backfillBusyIds = new Set([...backfillBusyIds, feed.id]);
    try {
      const { response, nextCursor } = await backfillYouTubeFeed(
        feed.id,
        backfillByFeed[feed.id] ?? null,
      );
      backfillByFeed = {
        ...backfillByFeed,
        [feed.id]: nextCursor,
      };
      toast.show(formatBackfillToast(response));
      const addedToFeed = response.inserted + (response.linked ?? 0);
      if (response.inserted > 0) {
        refresh.adjustUnread(response.inserted);
      }
      if (addedToFeed > 0) {
        await loadFeeds();
      }
    } catch (err) {
      const prev = backfillByFeed[feed.id];
      backfillByFeed = {
        ...backfillByFeed,
        [feed.id]: {
          continuation: prev?.continuation ?? null,
          apiKey: prev?.apiKey ?? null,
          clientVersion: prev?.clientVersion ?? null,
          hasMore: prev?.hasMore ?? true,
          loadedOnce: prev?.loadedOnce ?? false,
          failed: true,
          consecutiveZeroInserts: prev?.consecutiveZeroInserts ?? 0,
        },
      };
      toast.show(err instanceof ApiError ? err.message : 'Unable to load older videos.', {
        isError: true,
      });
    } finally {
      const next = new Set(backfillBusyIds);
      next.delete(feed.id);
      backfillBusyIds = next;
    }
  }

  async function handleRefreshFeed(feed: Feed): Promise<void> {
    busyIds = new Set([...busyIds, feed.id]);
    try {
      await api.post(`/api/v1/feeds/${encodeURIComponent(feed.id)}/refresh?background=true`);
      refresh.startPolling();
      toast.show(`Refreshing '${feedLabel(feed)}'…`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to refresh feed.', {
        isError: true,
      });
    } finally {
      const next = new Set(busyIds);
      next.delete(feed.id);
      busyIds = next;
    }
  }

  async function handleToggleActive(feed: Feed): Promise<void> {
    busyIds = new Set([...busyIds, feed.id]);
    try {
      const ep = feed.is_active ? 'archive' : 'unarchive';
      await api.post(`/api/v1/feeds/${encodeURIComponent(feed.id)}/${ep}`);
      toast.show(feed.is_active ? `Paused '${feedLabel(feed)}'` : `Resumed '${feedLabel(feed)}'`);
      await loadFeeds();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update feed.', {
        isError: true,
      });
    } finally {
      const next = new Set(busyIds);
      next.delete(feed.id);
      busyIds = next;
    }
  }

  async function handleDeleteFeed(feed: Feed): Promise<void> {
    const label = feedLabel(feed);
    if (!window.confirm(`Delete feed '${label}' and stop polling it?`)) return;
    busyIds = new Set([...busyIds, feed.id]);
    try {
      await api.delete(`/api/v1/feeds/${encodeURIComponent(feed.id)}`);
      feeds = feeds.filter((f) => f.id !== feed.id);
      if (feed.id in backfillByFeed) {
        const nextBackfill = { ...backfillByFeed };
        delete nextBackfill[feed.id];
        backfillByFeed = nextBackfill;
      }
      toast.show(`Deleted '${label}'`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to delete feed.', {
        isError: true,
      });
    } finally {
      const next = new Set(busyIds);
      next.delete(feed.id);
      busyIds = next;
    }
  }

  function handleOpmlFileChange(e: Event): void {
    const input = e.currentTarget as HTMLInputElement;
    const file = input.files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      opmlText = typeof reader.result === 'string' ? reader.result : '';
    };
    reader.readAsText(file);
  }

  async function handleImportOpml(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!opmlText.trim() || opmlBusy) return;
    opmlBusy = true;
    try {
      const res = await api.post<{ imported_count: number }>(
        '/api/v1/import/opml?background=true',
        { opml: opmlText },
      );
      opmlText = '';
      toast.show(`Imported ${res.imported_count} feed${res.imported_count === 1 ? '' : 's'}`);
      if (res.imported_count > 0) refresh.startPolling();
      await loadFeeds();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'OPML import failed.', { isError: true });
    } finally {
      opmlBusy = false;
    }
  }

  async function copyText(text: string): Promise<void> {
    try {
      await navigator.clipboard.writeText(text);
      toast.show('Copied URL to clipboard');
    } catch {
      toast.show('Could not copy to clipboard', { isError: true });
    }
  }
</script>

<div class="layout-rail">
  <section class="feeds-main" aria-label="Subscribed feeds">
    <div class="list-detail-head">
      <div class="list-detail-title-group">
        <h2>Feeds</h2>
        <span class="list-count-badge">{filteredFeeds.length}</span>
      </div>
    </div>

    <div class="feeds-toolbar">
      <div class="pill-bar mt-0 mb-0" role="group" aria-label="Feed status filter">
        {#each [
          { key: 'all', label: `All (${feeds.length})` },
          { key: 'active', label: `Active (${activeCount})` },
          { key: 'errors', label: `Errors (${errorCount})` },
          { key: 'paused', label: `Paused (${pausedCount})` },
        ] as opt (opt.key)}
          <button
            type="button"
            class="pill"
            class:is-active={statusFilter === opt.key}
            aria-pressed={statusFilter === opt.key}
            onclick={() => {
              statusFilter = opt.key as typeof statusFilter;
              syncUrl();
            }}
          >
            {opt.label}
          </button>
        {/each}
      </div>

      <div class="feeds-toolbar-right">
        <label for="roche-feeds-kind" class="sr-only">Filter by feed type</label>
        <select
          id="roche-feeds-kind"
          bind:value={kindFilter}
          onchange={syncUrl}
        >
          <option value="all">All types</option>
          <option value="rss">RSS</option>
          <option value="podcast">Podcast</option>
          <option value="youtube">YouTube</option>
          <option value="arxiv">arXiv</option>
        </select>

        <label for="roche-feeds-search" class="sr-only">Search feeds</label>
        <input
          id="roche-feeds-search"
          type="search"
          placeholder="Filter feeds…"
          bind:value={searchQuery}
          oninput={syncUrl}
        />
      </div>
    </div>

    {#if errorMsg}
      <div class="notice notice-error" role="alert">{errorMsg}</div>
    {/if}

    {#if loading && feeds.length === 0}
      <p class="empty">Loading feeds…</p>
    {:else if feeds.length === 0}
      <p class="empty">
        No feeds subscribed yet. Add an RSS feed, podcast, or YouTube channel on the right.
      </p>
    {:else if filteredFeeds.length === 0}
      <div class="feeds-empty-filter">
        <p class="empty mt-0 mb-sm">No feeds match the current filters.</p>
        {#if hasActiveFilters}
          <button type="button" class="btn btn-small btn-ghost" onclick={clearFilters}>
            Clear filters
          </button>
        {/if}
      </div>
    {:else}
      <ul class="feeds-list">
        {#each filteredFeeds as feed (feed.id)}
          {@const draft = editDrafts[feed.id]}
          {@const busy = busyIds.has(feed.id)}
          {@const backfilling = backfillBusyIds.has(feed.id)}
          {@const backfillCursor = backfillByFeed[feed.id]}
          {@const title = feedLabel(feed)}
          <li class="feed-card" class:is-paused={!feed.is_active}>
            <div class="feed-card-top">
              <FeedFavicon {title} url={feed.url} imageUrl={feed.thumbnail_url} size="lg" />
              <div class="feed-card-body">
                <div class="feed-title-line">
                  <a
                    class="feed-title"
                    href={`/?status=${feed.unread_count > 0 ? 'new' : 'all'}&feed=${encodeURIComponent(feed.id)}`}
                  >
                    {title}
                  </a>
                  {#if feed.feed_type !== 'rss'}
                    <span class="badge">{feedTypeLabel(feed.feed_type)}</span>
                  {:else if feed.fetch_full_content}
                    <span class="badge">Full articles</span>
                  {/if}
                  {#if feed.feed_type === 'podcast'}
                    {#each getPodcastFeedBadges(feed) as pBadge (pBadge)}
                      <span class="badge">{pBadge}</span>
                    {/each}
                  {/if}
                  {#if !feed.is_active}
                    <span class="badge badge-dismissed">Paused</span>
                  {/if}
                  {#if feed.unread_count > 0}
                    <span class="list-count-badge">{feed.unread_count} new</span>
                  {/if}
                </div>
                <div class="feed-meta">
                  <span>{extractDisplayHost(feed.url) ?? feed.url}</span>
                  {#if feed.last_polled}
                    <span>· Polled {formatRelativeAge(feed.last_polled)}</span>
                  {/if}
                </div>
                {#if feed.is_active && feed.last_error}
                  <div class="feed-error" role="status">Error: {feed.last_error}</div>
                {/if}
              </div>

              <div class="feed-card-actions">
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  disabled={busy || !feed.is_active}
                  onclick={() => void handleRefreshFeed(feed)}
                >
                  Refresh
                </button>
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  disabled={busy}
                  onclick={() => void handleToggleActive(feed)}
                >
                  {feed.is_active ? 'Pause' : 'Resume'}
                </button>
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-danger-quiet"
                  aria-label={`Delete ${title}`}
                  disabled={busy}
                  onclick={() => void handleDeleteFeed(feed)}
                >
                  Delete
                </button>
              </div>
            </div>

            {#if draft}
              <details
                class="feed-edit-details"
                open={openEditIds.has(feed.id)}
                ontoggle={(e) =>
                  handleEditDetailsToggle(feed.id, (e.currentTarget as HTMLDetailsElement).open)
                }
              >
                <summary>Details &amp; Edit</summary>
                <form class="rail-form mt-sm" onsubmit={(e) => void handleSaveFeed(e, feed)}>
                  <div class="field">
                    <label for={`feed-url-${feed.id}`}>Feed URL</label>
                    <div class="flex-row">
                      <input
                        id={`feed-url-${feed.id}`}
                        class="flex-1"
                        type="text"
                        inputmode="url"
                        required
                        bind:value={draft.url}
                      />
                      <button
                        type="button"
                        class="btn btn-small btn-ghost"
                        onclick={() => void copyText(draft.url)}
                      >
                        Copy URL
                      </button>
                    </div>
                  </div>
                  <div class="form-grid">
                    <div class="field">
                      <label for={`feed-title-${feed.id}`}>Title</label>
                      <input id={`feed-title-${feed.id}`} type="text" required bind:value={draft.title} />
                    </div>
                    <div class="field">
                      <label for={`feed-poll-${feed.id}`}>Poll Interval (min)</label>
                      <input
                        id={`feed-poll-${feed.id}`}
                        type="number"
                        min="5"
                        max="10080"
                        bind:value={draft.poll_interval}
                      />
                    </div>
                    {#if feed.feed_type === 'rss' || feed.feed_type === 'podcast'}
                      <div class="field">
                        <label for={`feed-type-${feed.id}`}>Feed Type</label>
                        <select
                          id={`feed-type-${feed.id}`}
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
                        id={`feed-shorts-${feed.id}`}
                        type="checkbox"
                        bind:checked={draft.include_shorts}
                      />
                      <label for={`feed-shorts-${feed.id}`}>Include YouTube Shorts</label>
                    </div>
                  {:else if draft.feed_type === 'rss'}
                    <div class="field field-check mb-sm">
                      <input
                        id={`feed-full-content-${feed.id}`}
                        type="checkbox"
                        bind:checked={draft.fetch_full_content}
                      />
                      <label for={`feed-full-content-${feed.id}`}>
                        Fetch full articles from original web pages
                      </label>
                    </div>
                  {:else if draft.feed_type === 'podcast'}
                    <PodcastFeedSettingsFields
                      idPrefix={`feed-${feed.id}`}
                      bind:draft={draft.podcast}
                    />
                  {/if}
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
                          onclick={() => void handleBackfillFeed(feed)}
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
              </details>
            {/if}
          </li>
        {/each}
      </ul>
    {/if}
  </section>

  <aside class="feeds-rail" aria-label="Feed management tools">
    <section class="rail-block rail-card">
      <h3 class="mt-0">Subscribe to Feed</h3>
      <form class="rail-form" onsubmit={handleSubscribe}>
        <div class="field">
          <label for="sub-url">Feed, Site, or YouTube Channel / Playlist</label>
          <input
            id="sub-url"
            type="text"
            required
            placeholder="https://blog.example/rss.xml, @handle, or playlist URL"
            aria-describedby="sub-url-hint"
            bind:value={subUrl}
            oninput={handleSubUrlInput}
          />
          <p id="sub-url-hint" class="field-hint">
            RSS/Atom URL, podcast feed, or YouTube @handle, channel URL, playlist URL, video link, or UC… ID.
          </p>
        </div>
        <div class="field">
          <label for="sub-type">Feed Type</label>
          <select
            id="sub-type"
            bind:value={subType}
            onchange={() => {
              subTypeTouched = true;
              if (subType !== 'rss') subFetchFullContent = false;
            }}
          >
            <option value="rss">RSS / Atom</option>
            <option value="podcast">Podcast</option>
            <option value="youtube">YouTube</option>
            <option value="arxiv">arXiv</option>
          </select>
        </div>
        {#if subType === 'youtube'}
          <div class="field field-check">
            <input
              id="sub-include-shorts"
              type="checkbox"
              bind:checked={subIncludeShorts}
            />
            <label for="sub-include-shorts">Include YouTube Shorts</label>
          </div>
        {:else if subType === 'rss'}
          <div class="field field-check">
            <input
              id="sub-fetch-full-content"
              type="checkbox"
              bind:checked={subFetchFullContent}
            />
            <label for="sub-fetch-full-content">Fetch full articles from original web pages</label>
          </div>
        {:else if subType === 'podcast'}
          <details class="editorial-panel rail-editorial-panel">
            <summary>Podcast Settings (optional)</summary>
            <div class="mt-sm">
              <PodcastFeedSettingsFields
                idPrefix="sub-podcast"
                bind:draft={subPodcast}
                compact
              />
            </div>
          </details>
        {/if}
        <div class="field">
          <label for="sub-title">Title (optional)</label>
          <input id="sub-title" type="text" placeholder="Auto-detected if blank" bind:value={subTitle} />
        </div>
        <button type="submit" class="btn btn-primary btn-small" disabled={subBusy} aria-busy={subBusy}>
          {subBusy ? 'Subscribing…' : 'Subscribe'}
        </button>
      </form>
    </section>

    <section class="rail-block rail-card">
      <h3 class="mt-0">Feed Health</h3>
      <div class="health-stats">
        <button
          type="button"
          class="health-stat"
          onclick={() => {
            statusFilter = 'active';
            syncUrl();
          }}
        >
          <span class="health-num">{activeCount}</span>
          <span class="health-label">Active</span>
        </button>
        <button
          type="button"
          class="health-stat"
          onclick={() => {
            statusFilter = 'paused';
            syncUrl();
          }}
        >
          <span class="health-num">{pausedCount}</span>
          <span class="health-label">Paused</span>
        </button>
        <button
          type="button"
          class="health-stat"
          onclick={() => {
            statusFilter = 'errors';
            syncUrl();
          }}
        >
          <span class="health-num" class:is-err={errorCount > 0}>{errorCount}</span>
          <span class="health-label">Failing</span>
        </button>
      </div>
    </section>

    <section class="rail-block rail-card">
      <h3 class="mt-0">OPML Backup</h3>
      <div class="flex-row mb-sm">
        <a
          class="btn btn-small btn-ghost"
          href="/api/v1/export/feeds"
          download="roche-feeds.opml"
          data-native-nav="1"
        >
          Export OPML
        </a>
      </div>
      <details class="editorial-panel rail-editorial-panel">
        <summary>Import OPML</summary>
        <form class="rail-form mt-sm" onsubmit={handleImportOpml}>
          <div class="field">
            <label for="opml-file">Choose .opml file</label>
            <input id="opml-file" type="file" accept=".opml,.xml,text/xml" onchange={handleOpmlFileChange} />
          </div>
          <div class="field">
            <label for="opml-xml">Or paste OPML XML</label>
            <textarea id="opml-xml" bind:value={opmlText} placeholder="<opml version='2.0'>…"></textarea>
          </div>
          <button type="submit" class="btn btn-primary btn-small" disabled={opmlBusy || !opmlText.trim()}>
            {opmlBusy ? 'Importing…' : 'Import OPML'}
          </button>
        </form>
      </details>
    </section>
  </aside>
</div>

<style>
  .feeds-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem;
    margin-bottom: 1rem;
  }

  .feeds-toolbar-right {
    display: flex;
    gap: 0.45rem;
    flex-wrap: wrap;
  }

  .feeds-toolbar-right input,
  .feeds-toolbar-right select {
    padding: 0.28rem 0.55rem;
    font-size: 0.84rem;
  }

  .feeds-empty-filter {
    padding: 1.25rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    margin: 0.5rem 0 1.25rem;
  }

  ul.feeds-list {
    list-style: none;
    padding: 0;
    margin: 0;
    display: flex;
    flex-direction: column;
    gap: 0.7rem;
  }

  .feed-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.8rem 0.95rem;
  }

  .feed-card.is-paused {
    opacity: 0.72;
  }

  .feed-card-top {
    display: flex;
    align-items: flex-start;
    gap: 0.75rem;
    flex-wrap: wrap;
  }

  .feed-card-body {
    flex: 1;
    min-width: 12rem;
  }

  .feed-title-line {
    display: flex;
    align-items: baseline;
    flex-wrap: wrap;
    gap: 0.4rem;
  }

  .feed-title {
    font-family: var(--display);
    font-size: 1.06rem;
    color: var(--ink);
    text-decoration: none;
  }

  .feed-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .feed-meta {
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-top: 0.15rem;
  }

  .feed-error {
    margin-top: 0.35rem;
    font-size: 0.8rem;
    color: var(--accent);
  }

  .feed-card-actions {
    display: flex;
    align-items: center;
    gap: 0.35rem;
    flex-wrap: wrap;
  }

  .feed-edit-details {
    margin-top: 0.6rem;
    padding-top: 0.5rem;
    border-top: 1px solid var(--rule-soft);
  }

  .feed-edit-details summary {
    cursor: pointer;
    font-size: 0.78rem;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--ink-soft);
  }

  @media (pointer: coarse) {
    .feed-edit-details summary,
    :global(details.editorial-panel > summary) {
      padding-block: 0.65rem;
      line-height: 1.5;
    }
  }

  .health-stats {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 0.5rem;
  }

  .health-stat {
    display: flex;
    flex-direction: column;
    align-items: center;
    padding: 0.55rem 0.4rem;
    background: var(--paper);
    border: 1px solid var(--rule);
    border-radius: 2px;
    cursor: pointer;
    font-family: var(--serif);
    color: var(--ink);
  }

  .health-stat:hover {
    border-color: var(--control-border);
  }

  .health-num {
    font-family: var(--display);
    font-size: 1.35rem;
    line-height: 1.1;
  }

  .health-num.is-err {
    color: var(--accent);
  }

  .health-label {
    font-size: 0.7rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    margin-top: 0.2rem;
  }

  .feed-backfill-note {
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .field-hint {
    margin: 0.15rem 0 0;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ink-soft);
    overflow-wrap: break-word;
  }
</style>
