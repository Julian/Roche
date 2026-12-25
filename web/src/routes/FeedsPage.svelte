<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    AntennaPodImportReport,
    CreateFeedRequest,
    Feed,
    FeedType,
    UpdateFeedRequest,
  } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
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
    DEFAULT_FEED_SORT,
    FEED_SORT_OPTIONS,
    formatFeedStatsLabel,
    parseFeedSortKey,
    sortFeeds,
    type FeedSortKey,
  } from '../lib/utils/feedSort';
  import { feedInboxHref } from '../lib/utils/searchFeeds';
  import { matchesFeedFilter } from '../lib/utils/textSearch';
  import {
    computeInitialBackfillMaxPages,
    DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES,
    describeFeedExternalLink,
    isYouTubeChannelInput,
  } from '../lib/utils/video';
  import {
    computeBackfillUnreadDelta,
    shouldRefreshAfterFeedUpdate,
  } from '../lib/utils/inboxUnread';
  import { sharedYouTubeBackfill } from '../lib/utils/youtubeBackfill.svelte';
  import { isFeedEditDraftDirty, registerUnsavedSurface } from '../lib/utils/unsavedChanges';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import {
    buildPodcastCreatePayload,
    buildPodcastUpdatePayload,
    createDefaultPodcastSettingsDraft,
    getPodcastFeedBadges,
    type PodcastSettingsDraft,
  } from '../lib/utils/podcastSettings';
  import {
    defaultFeedsViewConfig,
    feedsViewScopeKey,
    type ViewMode,
  } from '../lib/utils/viewMode';
  import { createScopedViewMode } from '../lib/utils/viewModeController.svelte';
  import AntennaPodImportCard from '../components/AntennaPodImportCard.svelte';
  import FeedEditForm, {
    createFeedEditDraft,
    type FeedEditDraft,
  } from '../components/FeedEditForm.svelte';
  import FeedLinksPanel from '../components/FeedLinksPanel.svelte';
  import FeedListAvatar from '../components/FeedListAvatar.svelte';
  import FeedsVisualGrid from '../components/FeedsVisualGrid.svelte';
  import FeedTypeSettingsFields from '../components/FeedTypeSettingsFields.svelte';
  import ModalDialog from '../components/ModalDialog.svelte';
  import ViewModeControls from '../components/ViewModeControls.svelte';

  const feedsFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load feeds.',
  });

  let feeds = $state<Feed[]>([]);
  let feedTitlePlain = $state<Record<string, string>>({});
  let feedFavicons = $state<Record<string, string[]>>({});
  let loading = $derived(feedsFetch.loading);
  let errorMsg = $derived(feedsFetch.error);

  function readStatusQuery(q: URLSearchParams): 'all' | 'active' | 'errors' | 'paused' {
    const st = q.get('status');
    return st === 'active' || st === 'errors' || st === 'paused' ? st : 'all';
  }

  function readKindQuery(q: URLSearchParams): 'all' | FeedType {
    const kd = q.get('kind');
    return kd === 'rss' || kd === 'podcast' || kd === 'youtube' || kd === 'arxiv' ? kd : 'all';
  }

  // Filters and sort initialized synchronously from URL (avoids initial List flash on ?kind=podcast|youtube)
  let statusFilter = $state<'all' | 'active' | 'errors' | 'paused'>(
    readStatusQuery(router.route.query),
  );
  let kindFilter = $state<'all' | FeedType>(readKindQuery(router.route.query));
  let sortOrder = $state<FeedSortKey>(parseFeedSortKey(router.route.query.get('sort')));
  let searchQuery = $state(router.route.query.get('q') ?? '');

  // Subscribe form
  let subUrl = $state('');
  let subType = $state<FeedType>('rss');
  let subTypeTouched = $state(false);
  let subTitle = $state('');
  let subIncludeShorts = $state(false);
  let subFetchFullContent = $state(false);
  let subShowInInbox = $state(true);
  let subPodcast = $state<PodcastSettingsDraft>(createDefaultPodcastSettingsDraft());
  let subBusy = $state(false);

  // OPML import
  let opmlText = $state('');
  let opmlBusy = $state(false);

  // Per-feed inline/modal edit drafts
  let editDrafts = $state<Record<string, FeedEditDraft>>({});
  let openEditIds = $state<Set<string>>(new Set());
  let editingFeedId = $state<string | null>(null);
  let editModalTriggerEl = $state<HTMLElement | null>(null);
  let feedsHeadingEl = $state<HTMLHeadingElement | null>(null);
  let busyIds = $state<Set<string>>(new Set());
  const ytBackfill = sharedYouTubeBackfill;

  // Per-kind view mode state
  const viewMode = createScopedViewMode({
    getScopeKey: () => feedsViewScopeKey(kindFilter),
    getDefaultConfig: () => defaultFeedsViewConfig(kindFilter),
    getAspect: () => 'square',
    variant: 'feeds',
    onSyncUrl: (nextMode) => syncUrl({ explicitView: nextMode }),
  });

  let editingFeed = $derived(
    editingFeedId ? (feeds.find((f) => f.id === editingFeedId) ?? null) : null,
  );
  let editingDraft = $derived(editingFeed ? (editDrafts[editingFeed.id] ?? null) : null);
  let editingFeedDirty = $derived(
    editingFeed && editingDraft ? isFeedEditDraftDirty(editingFeed, editingDraft) : false,
  );
  let hasAnyDirtyInlineFeedDraft = $derived(
    feeds.some((f) => {
      if (f.id === editingFeedId) return false;
      const draft = editDrafts[f.id];
      return Boolean(draft && isFeedEditDraftDirty(f, draft));
    }),
  );

  $effect(() => {
    if (!hasAnyDirtyInlineFeedDraft) return;
    return registerUnsavedSurface(
      () => hasAnyDirtyInlineFeedDraft,
      () => {
        const nextDrafts = { ...editDrafts };
        for (const f of feeds) {
          if (f.id === editingFeedId) continue;
          const draft = nextDrafts[f.id];
          if (draft && isFeedEditDraftDirty(f, draft)) {
            nextDrafts[f.id] = createFeedEditDraft(f);
          }
        }
        editDrafts = nextDrafts;
        openEditIds = new Set();
      },
    );
  });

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
    syncUrl({ resetViewForKind: true });
  }

  function displayFeedLabel(f: Feed): string {
    return feedLabel(f, feedTitlePlain[f.id]);
  }

  let filteredFeeds = $derived.by(() => {
    return sortFeeds(feeds, sortOrder, displayFeedLabel).filter((f) => {
      if (statusFilter === 'active' && !f.is_active) return false;
      if (statusFilter === 'paused' && f.is_active) return false;
      if (statusFilter === 'errors' && (!f.is_active || !f.last_error)) return false;
      if (kindFilter !== 'all' && f.feed_type !== kindFilter) return false;
      if (!matchesFeedFilter(f, searchQuery, displayFeedLabel(f))) return false;
      return true;
    });
  });

  function syncUrl(opts?: { resetViewForKind?: boolean; explicitView?: ViewMode | null }): void {
    const sp = new URLSearchParams();
    if (statusFilter !== 'all') sp.set('status', statusFilter);
    if (kindFilter !== 'all') sp.set('kind', kindFilter);
    if (sortOrder !== DEFAULT_FEED_SORT) sp.set('sort', sortOrder);
    if (searchQuery.trim()) sp.set('q', searchQuery.trim());

    const emittedView = viewMode.emittedParamFor({
      scopeKey: feedsViewScopeKey(kindFilter),
      defaultConfig: defaultFeedsViewConfig(kindFilter),
      explicitView: opts?.explicitView,
      reset: opts?.resetViewForKind,
      fallbackMode: viewMode.mode,
    });
    if (emittedView) {
      sp.set('view', emittedView);
    }
    if (!opts?.resetViewForKind && opts?.explicitView !== 'list') {
      if (viewMode.emittedLabelsParam) sp.set('labels', viewMode.emittedLabelsParam);
      if (viewMode.emittedColsParam) sp.set('cols', viewMode.emittedColsParam);
    }
    router.replaceSearch(sp);
  }

  function openFeedEditModal(feed: Feed, triggerEl: HTMLElement | null): void {
    editModalTriggerEl = triggerEl;
    if (!editDrafts[feed.id]) {
      editDrafts = { ...editDrafts, [feed.id]: createFeedEditDraft(feed) };
    }
    editingFeedId = feed.id;
  }

  function closeFeedEditModal(opts?: { resetDraft?: boolean }): void {
    const closedId = editingFeedId;
    editingFeedId = null;
    if (opts?.resetDraft !== false && closedId) {
      const current = feeds.find((f) => f.id === closedId);
      if (current) {
        editDrafts = { ...editDrafts, [closedId]: createFeedEditDraft(current) };
      }
      if (openEditIds.has(closedId)) {
        const nextOpen = new Set(openEditIds);
        nextOpen.delete(closedId);
        openEditIds = nextOpen;
      }
    }
    setTimeout(() => {
      if (!editingFeedId) {
        editModalTriggerEl = null;
      }
    }, 0);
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
    await feedsFetch.run((signal) => endpoints.feeds.list(signal), {
      onSuccess: (res) => {
        feeds = res.feeds;
        feedTitlePlain = res.title_plain ?? {};
        feedFavicons = res.favicon_candidates ?? {};
        feedPrefs.syncFromFeeds(res.feeds);
        const drafts: typeof editDrafts = {};
        for (const f of res.feeds) {
          const existing = editDrafts[f.id];
          if (
            opts?.preserveOpenDrafts &&
            (openEditIds.has(f.id) ||
              editingFeedId === f.id ||
              (existing && isFeedEditDraftDirty(f, existing))) &&
            f.id !== opts.forceRefreshDraftId &&
            existing
          ) {
            drafts[f.id] = existing;
          } else {
            drafts[f.id] = createFeedEditDraft(f);
          }
        }
        editDrafts = drafts;
      },
    });
  }

  $effect(() => {
    const q = router.route.query;
    statusFilter = readStatusQuery(q);
    kindFilter = readKindQuery(q);
    sortOrder = parseFeedSortKey(q.get('sort'));
    const nextQ = q.get('q') ?? '';
    if (untrack(() => searchQuery).trim() !== nextQ) {
      searchQuery = nextQ;
    }
  });

  function reloadInPlace(): void {
    void loadFeeds({ preserveOpenDrafts: true });
  }

  const revisionWatcher = watchDataRevision(reloadInPlace);

  onMount(() => {
    router.setTitle('Feeds');
    void loadFeeds();
    const unsubRefresh = refresh.onRefreshComplete(reloadInPlace);
    const unsubViewShortcut = viewMode.registerShortcut({
      isModalOpen: () => modals.anyOpen || editingFeedId !== null,
    });
    return () => {
      unsubRefresh();
      unsubViewShortcut();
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
      show_in_inbox: subShowInInbox,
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
      const created = await endpoints.feeds.create(payload, { background: true });
      subUrl = '';
      subTitle = '';
      subIncludeShorts = false;
      subFetchFullContent = false;
      subShowInInbox = true;
      subPodcast = createDefaultPodcastSettingsDraft();
      subType = 'rss';
      subTypeTouched = false;
      toast.show(`Subscribed to '${feedLabel(created)}' (refreshing in background)`);
      refresh.startPolling();
      await loadFeeds({ preserveOpenDrafts: true });
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to subscribe to feed.', {
        isError: true,
      });
    } finally {
      subBusy = false;
    }
  }

  async function handleSaveFeed(
    e: SubmitEvent,
    feed: Feed,
    opts?: { closeModalOnSuccess?: boolean },
  ): Promise<void> {
    e.preventDefault();
    if (busyIds.has(feed.id)) return;
    const draft = editDrafts[feed.id];
    if (!draft) return;
    busyIds = new Set([...busyIds, feed.id]);
    try {
      const pollInt = Number.parseInt(String(draft.poll_interval ?? ''), 10);
      const normalizedUrl = normalizeUrlInput(draft.url);
      const urlChanged = normalizedUrl !== feed.url;
      const showInInboxChanged = Boolean(draft.show_in_inbox) !== Boolean(feed.show_in_inbox);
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
        show_in_inbox: showInInboxChanged ? draft.show_in_inbox : undefined,
        ...(isPodcast ? buildPodcastUpdatePayload(draft.podcast) : {}),
      };
      const updated = await endpoints.feeds.update(feed.id, payload, { background: true });
      feedPrefs.syncSingleFeed(updated);
      player.syncSkipEndingSetting(updated.id, updated.skip_ending_secs ?? 0);
      player.syncVolumeBoostSetting(updated.id, updated.volume_boost ?? null);
      if (
        feed.url !== updated.url ||
        Boolean(feed.include_shorts) !== Boolean(updated.include_shorts)
      ) {
        ytBackfill.clearFeed(feed.id);
      }
      const enabledFullContent = !feed.fetch_full_content && Boolean(updated.fetch_full_content);
      const shouldRefresh = shouldRefreshAfterFeedUpdate(feed, updated);
      const showInInboxUpdated = Boolean(feed.show_in_inbox) !== Boolean(updated.show_in_inbox);
      toast.show(
        shouldRefresh
          ? feed.url !== updated.url
            ? 'Updated feed URL (refreshing in background)'
            : enabledFullContent
              ? 'Updated feed settings (fetching full articles in background)'
              : 'Updated feed settings (refreshing in background)'
          : 'Updated feed',
      );
      if (showInInboxUpdated) {
        await refresh.syncUnread();
      }
      if (shouldRefresh) refresh.startPolling();
      await loadFeeds({ preserveOpenDrafts: true, forceRefreshDraftId: feed.id });
      if (opts?.closeModalOnSuccess && editingFeedId === feed.id) {
        closeFeedEditModal({ resetDraft: false });
      }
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
    if (busyIds.has(feed.id)) return;
    const existingCursor = ytBackfill.cursorFor(feed.id, {
      url: feed.url,
      includeShorts: Boolean(feed.include_shorts),
    });
    const maxPages = existingCursor?.continuation
      ? DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES
      : computeInitialBackfillMaxPages(feed.entry_count ?? 0);
    await ytBackfill.backfill(feed.id, {
      maxPages,
      feedUrl: feed.url,
      includeShorts: Boolean(feed.include_shorts),
      onSuccess: async (response, addedToFeed) => {
        const currentFeed = feeds.find((f) => f.id === feed.id) ?? feed;
        const unreadDelta = computeBackfillUnreadDelta(currentFeed, response.inserted);
        if (unreadDelta > 0) {
          refresh.adjustUnread(unreadDelta);
        }
        if (addedToFeed > 0) {
          if (feedsFetch.destroyed) {
            refresh.invalidateData();
          } else {
            await loadFeeds({ preserveOpenDrafts: true });
          }
        }
      },
    });
  }

  async function handleRefreshFeed(feed: Feed): Promise<void> {
    busyIds = new Set([...busyIds, feed.id]);
    try {
      await endpoints.feeds.refresh(feed.id, { background: true });
      if (ytBackfill.cursorFor(feed.id)?.hasMore === false) {
        ytBackfill.clearFeed(feed.id);
      }
      refresh.startPolling();
      toast.show(`Refreshing '${displayFeedLabel(feed)}'…`);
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
      if (feed.is_active) {
        await endpoints.feeds.archive(feed.id);
      } else {
        await endpoints.feeds.unarchive(feed.id);
      }
      toast.show(
        feed.is_active
          ? `Paused '${displayFeedLabel(feed)}'`
          : `Resumed '${displayFeedLabel(feed)}'`,
      );
      await loadFeeds({ preserveOpenDrafts: true });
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
    if (busyIds.has(feed.id)) return;
    const label = displayFeedLabel(feed);
    const confirmed = await confirmDialog.ask({
      title: 'Delete Feed',
      message: `Delete feed '${label}' and stop polling it?`,
      confirmLabel: 'Delete Feed',
      destructive: true,
    });
    if (!confirmed || busyIds.has(feed.id)) return;
    busyIds = new Set([...busyIds, feed.id]);
    try {
      await endpoints.feeds.delete(feed.id);
      feeds = feeds.filter((f) => f.id !== feed.id);
      if (editingFeedId === feed.id) {
        closeFeedEditModal({ resetDraft: false });
      }
      if (openEditIds.has(feed.id)) {
        const nextOpen = new Set(openEditIds);
        nextOpen.delete(feed.id);
        openEditIds = nextOpen;
      }
      if (feed.id in editDrafts) {
        const { [feed.id]: _removed, ...restDrafts } = editDrafts;
        editDrafts = restDrafts;
      }
      ytBackfill.clearFeed(feed.id);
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
      const res = await endpoints.feeds.importOpml(opmlText, { background: true });
      opmlText = '';
      toast.show(`Imported ${res.imported_count} feed${res.imported_count === 1 ? '' : 's'}`);
      if (res.imported_count > 0) refresh.startPolling();
      await loadFeeds({ preserveOpenDrafts: true });
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'OPML import failed.', { isError: true });
    } finally {
      opmlBusy = false;
    }
  }

  async function handleAntennaPodImported(
    report: AntennaPodImportReport,
    opts: { background: boolean },
  ): Promise<void> {
    refresh.invalidateData();
    revisionWatcher.sync();
    void refresh.syncUnread();
    if (report.queue_items_restored > 0 || report.finished_logged > 0) {
      void audioQueue.load(true);
    }
    if (opts.background && report.feeds_created > 0) {
      refresh.startPolling();
    }
    await loadFeeds({ preserveOpenDrafts: report.feeds_updated === 0 });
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
        <h2 bind:this={feedsHeadingEl} tabindex="-1">Feeds</h2>
        <span class="list-count-badge">{filteredFeeds.length}</span>
      </div>
      <ViewModeControls
        mode={viewMode.mode}
        showLabels={viewMode.showLabels}
        columns={viewMode.effectiveColumns}
        maxColumns={viewMode.maxColumns}
        onModeChange={viewMode.setMode}
        onShowLabelsChange={viewMode.setShowLabels}
        onColumnsChange={viewMode.setColumns}
        ariaLabel="Feeds view mode"
      />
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
        <label for="roche-feeds-sort" class="sr-only">Sort feeds</label>
        <select
          id="roche-feeds-sort"
          bind:value={sortOrder}
          onchange={() => syncUrl()}
        >
          {#each FEED_SORT_OPTIONS as opt (opt.key)}
            <option value={opt.key}>{opt.label}</option>
          {/each}
        </select>

        <label for="roche-feeds-kind" class="sr-only">Filter by feed type</label>
        <select
          id="roche-feeds-kind"
          bind:value={kindFilter}
          onchange={() => syncUrl({ resetViewForKind: true })}
        >
          <option value="all">All types</option>
          <option value="rss">RSS</option>
          <option value="podcast">Podcast</option>
          <option value="youtube">YouTube</option>
          <option value="arxiv">arXiv</option>
        </select>

        <div class="search-kbd-wrap">
          <label for="roche-feeds-search" class="sr-only">Search feeds</label>
          <input
            id="roche-feeds-search"
            type="search"
            placeholder="Filter feeds…"
            bind:value={searchQuery}
            oninput={() => syncUrl()}
            use:registerPageSearch
          />
          {#if !searchQuery}
            <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
          {/if}
        </div>
      </div>
    </div>

    <FeedLinksPanel {feeds} {feedTitlePlain} />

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
    {:else if viewMode.mode === 'list'}
      <ul class="feeds-list">
        {#each filteredFeeds as feed (feed.id)}
          {@const draft = editDrafts[feed.id]}
          {@const busy = busyIds.has(feed.id)}
          {@const backfilling = ytBackfill.isBusy(feed.id)}
          {@const backfillCursor = ytBackfill.cursorFor(feed.id, {
            url: feed.url,
            includeShorts: Boolean(feed.include_shorts),
          })}
          {@const title = displayFeedLabel(feed)}
          {@const externalLink = describeFeedExternalLink(feed)}
          {@const statsLabel = formatFeedStatsLabel(feed)}
          {@const latestAge = feed.latest_entry_at ? formatRelativeAge(feed.latest_entry_at) : ''}
          <li class="feed-card" class:is-paused={!feed.is_active}>
            <div class="feed-card-top">
              <FeedListAvatar
                {title}
                feedType={feed.feed_type}
                thumbnailUrl={feed.thumbnail_url}
                faviconCandidates={feedFavicons[feed.id] ?? []}
                size="lg"
              />
              <div class="feed-card-body">
                <div class="feed-title-line">
                  <a
                    class="feed-title"
                    href={feedInboxHref(feed)}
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
                  {#if !feed.show_in_inbox}
                    <span class="badge badge-dismissed">Hidden from inbox</span>
                  {/if}
                  {#if !feed.is_active}
                    <span class="badge badge-dismissed">Paused</span>
                  {/if}
                  {#if feed.unread_count > 0}
                    <span class="list-count-badge">{feed.unread_count} new</span>
                  {/if}
                </div>
                <div class="feed-meta">
                  {#if externalLink}
                    <a
                      class="feed-meta-external-link"
                      href={externalLink.href}
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      {externalLink.shortLabel} <span aria-hidden="true">↗</span><span class="sr-only"> — {title} (opens in new tab)</span>
                    </a>
                  {:else}
                    <span>{extractDisplayHost(feed.url) ?? feed.url}</span>
                  {/if}
                  {#if statsLabel}
                    <span>· {statsLabel}</span>
                  {/if}
                  {#if latestAge}
                    <span>· Latest {latestAge}</span>
                  {/if}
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
              {@const isDraftDirty = isFeedEditDraftDirty(feed, draft)}
              <details
                class="feed-edit-details"
                open={openEditIds.has(feed.id)}
                ontoggle={(e) =>
                  handleEditDetailsToggle(feed.id, (e.currentTarget as HTMLDetailsElement).open)
                }
              >
                <summary>
                  Details &amp; Edit{#if isDraftDirty} <span class="feed-draft-unsaved">· unsaved</span>{/if}
                </summary>
                <FeedEditForm
                  {feed}
                  bind:draft={
                    () => draft,
                    (next) => {
                      editDrafts[feed.id] = next;
                    }
                  }
                  {title}
                  idPrefix={`feed-${feed.id}`}
                  {busy}
                  {backfilling}
                  {backfillCursor}
                  onSubmit={(e) => void handleSaveFeed(e, feed)}
                  onCopyUrl={(url) => void copyText(url)}
                  onBackfill={() => void handleBackfillFeed(feed)}
                />
              </details>
            {/if}
          </li>
        {/each}
      </ul>
    {:else}
      <FeedsVisualGrid
        feeds={filteredFeeds}
        scopeKey={viewMode.scopeKey}
        showLabels={viewMode.showLabels}
        columns={viewMode.effectiveCustomColumns}
        tileDensity={viewMode.tileDensity}
        onGridLayout={viewMode.recordGridLayout}
        {feedFavicons}
        displayLabel={displayFeedLabel}
        onOpenEdit={openFeedEditModal}
      />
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
        <FeedTypeSettingsFields
          idPrefix="sub"
          feedType={subType}
          bind:includeShorts={subIncludeShorts}
          bind:fetchFullContent={subFetchFullContent}
          bind:showInInbox={subShowInInbox}
          bind:podcast={subPodcast}
          podcastCollapsible
        />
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
      <p class="rail-card-intro">
        Export or import feed subscriptions only (RSS, podcasts, YouTube, arXiv).
      </p>
      <div class="flex-row mb-sm">
        <a
          class="btn btn-small btn-ghost"
          href={endpoints.feeds.exportUrl}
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

    <AntennaPodImportCard onImported={handleAntennaPodImported} />
  </aside>
</div>

<ModalDialog
  open={Boolean(editingFeed && editingDraft)}
  id="roche-feed-edit-dialog"
  titleId="roche-feed-edit-title"
  title={editingFeed ? displayFeedLabel(editingFeed) : 'Edit Feed'}
  closeLabel="Close feed settings"
  dirty={editingFeedDirty}
  busy={Boolean(editingFeed && busyIds.has(editingFeed.id))}
  returnFocusEl={editModalTriggerEl}
  fallbackFocusEl={feedsHeadingEl}
  onClose={() => closeFeedEditModal()}
>
  {#if editingFeed && editingDraft}
    {@const modalFeed = editingFeed}
    {@const modalDraft = editingDraft}
    {@const modalTitle = displayFeedLabel(modalFeed)}
    <FeedEditForm
      feed={modalFeed}
      bind:draft={
        () => modalDraft,
        (next) => {
          editDrafts[modalFeed.id] = next;
        }
      }
      title={modalTitle}
      idPrefix={`modal-feed-${modalFeed.id}`}
      busy={busyIds.has(modalFeed.id)}
      backfilling={ytBackfill.isBusy(modalFeed.id)}
      backfillCursor={ytBackfill.cursorFor(modalFeed.id, {
        url: modalFeed.url,
        includeShorts: Boolean(modalFeed.include_shorts),
      })}
      showQuickActions={true}
      statsLabel={formatFeedStatsLabel(modalFeed)}
      onSubmit={(e) => void handleSaveFeed(e, modalFeed, { closeModalOnSuccess: true })}
      onCopyUrl={(url) => void copyText(url)}
      onRefresh={() => void handleRefreshFeed(modalFeed)}
      onToggleActive={() => void handleToggleActive(modalFeed)}
      onDelete={() => void handleDeleteFeed(modalFeed)}
      onBackfill={() => void handleBackfillFeed(modalFeed)}
    />
  {/if}
</ModalDialog>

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
    padding-block: 0.28rem;
    padding-left: 0.55rem;
    font-size: 0.84rem;
  }

  .feeds-toolbar-right select {
    padding-right: 0.55rem;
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
    background: var(--paper);
    border-style: dashed;
  }

  .feed-card.is-paused :global(.feed-list-avatar),
  .feed-card.is-paused :global(.feed-favicon) {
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
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.15rem 0.35rem;
    font-size: 0.8rem;
    color: var(--ink-faint);
    margin-top: 0.2rem;
  }

  .feed-meta-external-link {
    display: inline-flex;
    align-items: center;
    gap: 0.18em;
    min-height: 24px;
    max-width: 100%;
    overflow-wrap: anywhere;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .feed-meta-external-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  @media (pointer: coarse) {
    .feed-meta-external-link {
      min-height: 44px;
      min-width: 44px;
    }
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

  .feed-draft-unsaved {
    color: var(--accent);
    font-weight: 600;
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

  .field-hint {
    margin: 0.15rem 0 0;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ink-soft);
    overflow-wrap: break-word;
  }

  .rail-card-intro {
    margin: 0 0 0.65rem;
    font-size: 0.82rem;
    line-height: 1.45;
    color: var(--ink-soft);
  }
</style>
