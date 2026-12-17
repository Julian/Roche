<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError, buildQuery } from '../lib/api/client';
  import { endpoints, type InboxQueryParams } from '../lib/api/endpoints';
  import type { Feed, HomePayload, Item, Tag } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    feedLabel,
    formatDayGroupHeading,
    safeHttpHref,
  } from '../lib/utils/format';
  import {
    advancePaginationState,
    computeNextInboxPage,
    computeReloadWindowPerPage,
    mergeAppendItems,
    observeIntersection,
    shouldAutoLoadMore,
  } from '../lib/utils/infiniteScroll';
  import {
    computeBackfillUnreadDelta,
    computeUnreadRemovalEffect,
  } from '../lib/utils/inboxUnread';
  import {
    dismissItem,
    finishItem,
    restoreItem,
    toggleItemQueue,
    toggleItemStar,
  } from '../lib/utils/itemActions';
  import { handleListKeyDown } from '../lib/utils/listNav';
  import {
    isVideoItem,
    shouldAutoBackfillYouTube,
    videoExternalHref,
  } from '../lib/utils/video';
  import { YouTubeBackfillController } from '../lib/utils/youtubeBackfill.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import HomeRail from '../components/HomeRail.svelte';
  import HomeSidebar, {
    FORMAT_OPTIONS,
    STATUS_TABS,
    formatOptionLabel,
    type HomeHrefOverrides,
  } from '../components/HomeSidebar.svelte';
  import InProgressCatalogRow from '../components/InProgressCatalogRow.svelte';
  import ItemRow from '../components/ItemRow.svelte';

  const PER_PAGE = 40;

  let homeData = $state<HomePayload | null>(null);
  let metaLoaded = $state(false);
  let metaError = $state<string | null>(null);

  let items = $state<Item[]>([]);
  let streamTitleHtml = $state<Record<string, string>>({});
  let streamTitlePlain = $state<Record<string, string>>({});
  let streamFaviconCandidates = $state<Record<string, string[]>>({});
  let hasMore = $state(false);
  let feeds = $state<Feed[]>([]);
  let feedTitlePlain = $state<Record<string, string>>({});
  let feedFavicons = $state<Record<string, string[]>>({});
  let tags = $state<Tag[]>([]);
  let totalUnread = $state(refresh.unreadCount);
  let streamLoading = $state(true);
  let loadingMore = $state(false);
  let loadMoreFailed = $state(false);
  let minNextPage = $state(1);
  let consecutiveZeroFresh = $state(0);
  let streamStatusAnnouncement = $state('');
  let streamError = $state<string | null>(null);
  let hasLoadedStreamOnce = $state(false);

  let searchDraft = $state('');
  let selectedIdx = $state(-1);
  let batchBusy = $state(false);
  let feedInboxBusy = $state(false);
  const ytBackfill = new YouTubeBackfillController();
  const kbdActionBusy = new Set<string>();

  let widgetsController: AbortController | null = null;
  let feedsTagsController: AbortController | null = null;
  let streamController: AbortController | null = null;
  let loadMoreController: AbortController | null = null;
  let streamEpoch = 0;
  let removalVersion = 0;
  let destroyed = false;
  let locallyRemovedIds = new Set<string>();

  let statusParam = $derived.by(() => {
    const raw = (router.route.query.get('status') ?? 'new').toLowerCase();
    if (raw === 'finished' || raw === 'dismissed' || raw === 'all') return raw;
    if (raw === 'archived') return 'dismissed';
    return 'new';
  });
  let kindParam = $derived(router.route.query.get('kind') ?? '');
  let feedParam = $derived(router.route.query.get('feed') ?? '');
  let tagParam = $derived(router.route.query.get('tag') ?? '');
  let qParam = $derived(router.route.query.get('q') ?? '');

  let activeFeed = $derived(feeds.find((f) => f.id === feedParam) ?? null);
  let activeBackfillCursor = $derived(activeFeed ? ytBackfill.cursorFor(activeFeed.id) : null);
  let activeBackfillBusy = $derived(activeFeed ? ytBackfill.isBusy(activeFeed.id) : false);
  let activeTag = $derived(tags.find((t) => t.id === tagParam) ?? null);

  let feedThumbnailById = $derived.by(() => {
    const map: Record<string, string | null> = {};
    for (const f of feeds) {
      map[f.id] = f.thumbnail_url ?? null;
    }
    return map;
  });

  let tagIdByLowerName = $derived.by(() => {
    const map: Record<string, string> = {};
    for (const t of tags) {
      map[t.name.toLowerCase()] = t.id;
    }
    return map;
  });

  function displayFeedLabel(f: Feed): string {
    return feedLabel(f, feedTitlePlain[f.id]);
  }

  let sortedActiveFeeds = $derived.by(() =>
    [...feeds]
      .filter((f) => f.is_active)
      .sort(
        (a, b) =>
          b.unread_count - a.unread_count || displayFeedLabel(a).localeCompare(displayFeedLabel(b)),
      ),
  );

  let sortedTags = $derived([...tags].sort((a, b) => a.name.localeCompare(b.name)));

  let hasNarrowingFilters = $derived(Boolean(kindParam || tagParam || qParam));
  let activeMobileFilterCount = $derived(
    (kindParam ? 1 : 0) + (feedParam ? 1 : 0) + (tagParam ? 1 : 0),
  );
  let isDefaultView = $derived(
    statusParam === 'new' && !feedParam && !hasNarrowingFilters,
  );

  let readerIds = $derived(new Set(homeData?.reader_item_ids ?? []));
  let inProgressRows = $derived(homeData?.in_progress ?? []);
  let showInProgress = $derived(isDefaultView && inProgressRows.length > 0);
  let hasInProgressVideo = $derived(
    inProgressRows.some((row) => isVideoItem(row.source === 'item' ? row.item : row.entry)),
  );

  let inProgressIds = $derived.by(() => {
    const set = new Set<string>();
    if (!showInProgress) return set;
    for (const row of inProgressRows) {
      set.add(row.source === 'item' ? row.item.id : row.entry.id);
    }
    return set;
  });

  let visibleStreamItems = $derived(
    showInProgress ? items.filter((item) => !inProgressIds.has(item.id)) : items,
  );

  let shownNewIds = $derived(
    visibleStreamItems
      .filter((i) => Boolean(i.feed_id) && i.status === 'unread' && !i.is_finished)
      .map((i) => i.id),
  );

  let canBatchDismiss = $derived(
    statusParam === 'new' &&
      (hasNarrowingFilters
        ? shownNewIds.length > 0
        : feedParam
          ? shownNewIds.length > 0 || (activeFeed?.unread_count ?? 0) > 0
          : totalUnread > 0),
  );

  let dayGroups = $derived.by(() => {
    const groups: Array<{ key: string; label: string; items: Item[] }> = [];
    const seen = new Map<string, number>();
    for (const item of visibleStreamItems) {
      const label = formatDayGroupHeading(item.published_at ?? item.created_at);
      const last = groups[groups.length - 1];
      if (last && last.label === label) {
        last.items.push(item);
      } else {
        const count = (seen.get(label) ?? 0) + 1;
        seen.set(label, count);
        groups.push({ key: count === 1 ? label : `${label}#${count}`, label, items: [item] });
      }
    }
    return groups;
  });

  let viewTitle = $derived.by(() => {
    if (activeFeed) return displayFeedLabel(activeFeed);
    if (statusParam === 'finished') return 'Finished';
    if (statusParam === 'dismissed') return 'Dismissed';
    if (statusParam === 'all') return 'All Items';
    return 'Inbox';
  });

  let streamCountBadge = $derived(
    isDefaultView && totalUnread > 0
      ? String(totalUnread)
      : `${visibleStreamItems.length}${hasMore ? '+' : ''}`,
  );

  let canAutoLoadMore = $derived(
    shouldAutoLoadMore({
      hasMore,
      loading: streamLoading,
      loadingMore,
      failed: loadMoreFailed,
      consecutiveZeroFresh,
    }),
  );

  let canAutoBackfill = $derived(
    shouldAutoBackfillYouTube({
      isYouTubeFeed: activeFeed?.feed_type === 'youtube',
      hasMoreDbPages: hasMore,
      loading: streamLoading || loadingMore,
      isBackfilling: activeBackfillBusy,
      itemCount: items.length,
      hasNarrowingFilters,
      status: statusParam,
      cursor: activeBackfillCursor,
    }),
  );

  let waitingInitialPaint = $derived(!hasLoadedStreamOnce || (!metaLoaded && isDefaultView));

  function buildHomeHref(overrides: HomeHrefOverrides): string {
    const nextStatus = overrides.status !== undefined ? overrides.status : statusParam;
    const nextKind = overrides.kind !== undefined ? overrides.kind : kindParam;
    const nextFeed = overrides.feed !== undefined ? overrides.feed : feedParam;
    const nextTag = overrides.tag !== undefined ? overrides.tag : tagParam;
    const nextQ = overrides.q !== undefined ? overrides.q : qParam;
    const qs = buildQuery({
      status: nextStatus && nextStatus !== 'new' ? nextStatus : undefined,
      kind: nextKind || undefined,
      feed: nextFeed || undefined,
      tag: nextTag || undefined,
      q: nextQ || undefined,
    });
    return `/${qs}`;
  }

  async function loadHomeWidgets(): Promise<void> {
    widgetsController?.abort();
    const controller = new AbortController();
    widgetsController = controller;
    metaError = null;
    try {
      const payload = await endpoints.home.get({ include_unread: false }, controller.signal);
      if (controller.signal.aborted) return;
      homeData = payload;
      totalUnread = payload.unread_total;
      refresh.setUnread(payload.unread_total);
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      metaError = err instanceof ApiError ? err.message : 'Unable to load dashboard widgets.';
    }
  }

  async function loadFeedsAndTags(): Promise<void> {
    feedsTagsController?.abort();
    const controller = new AbortController();
    feedsTagsController = controller;
    try {
      const [feedsData, tagsData] = await Promise.all([
        endpoints.feeds.list(controller.signal),
        endpoints.tags.list(controller.signal),
      ]);
      if (controller.signal.aborted) return;
      feeds = feedsData.feeds;
      feedTitlePlain = feedsData.title_plain ?? {};
      feedFavicons = feedsData.favicon_candidates ?? {};
      tags = tagsData.tags;
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      metaError = err instanceof ApiError ? err.message : 'Unable to load feeds and tags.';
    }
  }

  function buildStreamParams(page: number, perPage: number): InboxQueryParams {
    const apiStatus =
      statusParam === 'new'
        ? 'unread'
        : statusParam === 'finished'
          ? 'finished'
          : statusParam === 'dismissed'
            ? 'dismissed'
            : 'all';

    let contentType: string | undefined;
    let hasAudio: boolean | undefined;
    let podcastOnly: boolean | undefined;
    if (kindParam === 'podcast') {
      podcastOnly = true;
    } else if (kindParam === 'audio') {
      hasAudio = true;
    } else if (kindParam) {
      contentType = kindParam;
    }

    return {
      status: apiStatus,
      inbox_only: feedParam || tagParam ? undefined : true,
      feed_id: feedParam || undefined,
      tag_id: tagParam || undefined,
      content_type: contentType,
      has_audio: hasAudio,
      podcast_only: podcastOnly,
      search: qParam || undefined,
      include_content: false,
      page,
      per_page: perPage,
    };
  }

  async function loadStream(options: {
    signal?: AbortSignal;
    preserveSelection?: boolean;
    preserveLoadedWindow?: boolean;
    clearOnError?: boolean;
  } = {}): Promise<void> {
    const {
      signal,
      preserveSelection = false,
      preserveLoadedWindow = false,
      clearOnError = false,
    } = options;
    let localController: AbortController | null = null;
    if (!signal) {
      streamController?.abort();
      localController = new AbortController();
      streamController = localController;
    }
    const activeSignal = signal ?? localController!.signal;

    loadMoreController?.abort();
    loadMoreController = null;
    loadingMore = false;
    loadMoreFailed = false;
    minNextPage = 1;
    consecutiveZeroFresh = 0;
    streamStatusAnnouncement = '';
    locallyRemovedIds.clear();
    streamEpoch += 1;
    const expectedEpoch = streamEpoch;

    const perPage = preserveLoadedWindow
      ? computeReloadWindowPerPage(items.length, PER_PAGE)
      : PER_PAGE;

    streamLoading = true;
    streamError = null;
    try {
      const pageData = await endpoints.items.inbox(buildStreamParams(1, perPage), activeSignal);
      if (activeSignal.aborted || streamEpoch !== expectedEpoch) return;
      items =
        locallyRemovedIds.size > 0
          ? pageData.items.filter((item) => !locallyRemovedIds.has(item.id))
          : pageData.items;
      streamTitleHtml = pageData.title_html ?? {};
      streamTitlePlain = pageData.title_plain ?? {};
      streamFaviconCandidates = pageData.favicon_candidates ?? {};
      hasMore = pageData.has_more;
      hasLoadedStreamOnce = true;
      if (!preserveSelection) {
        selectedIdx = -1;
      }
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      if (streamEpoch !== expectedEpoch) return;
      if (clearOnError) {
        items = [];
        hasMore = false;
      }
      hasLoadedStreamOnce = true;
      streamError = err instanceof ApiError ? err.message : 'Unable to load stream.';
    } finally {
      if (!activeSignal.aborted && streamEpoch === expectedEpoch) {
        streamLoading = false;
      }
    }
  }

  async function loadMoreStream(
    options: { manual?: boolean } = {},
  ): Promise<{ freshCount: number; completed: boolean }> {
    const manual = Boolean(options.manual);
    if (streamLoading || loadingMore) return { freshCount: 0, completed: false };
    if (!hasMore && !manual) return { freshCount: 0, completed: false };
    if (manual) {
      loadMoreFailed = false;
      consecutiveZeroFresh = 0;
    }
    const expectedEpoch = streamEpoch;
    const removalsAtStart = removalVersion;
    const requestedPage = computeNextInboxPage({
      loadedCount: items.length,
      perPage: PER_PAGE,
      minNextPage,
    });
    loadMoreController?.abort();
    const controller = new AbortController();
    loadMoreController = controller;
    loadingMore = true;
    try {
      const pageData = await endpoints.items.inbox(
        buildStreamParams(requestedPage, PER_PAGE),
        controller.signal,
      );
      if (controller.signal.aborted || streamEpoch !== expectedEpoch) {
        return { freshCount: 0, completed: false };
      }
      const merged = mergeAppendItems(
        items,
        pageData.items,
        (item) => item.id,
        locallyRemovedIds,
      );
      items = merged.items;
      if (pageData.title_html) {
        streamTitleHtml = { ...streamTitleHtml, ...pageData.title_html };
      }
      if (pageData.title_plain) {
        streamTitlePlain = { ...streamTitlePlain, ...pageData.title_plain };
      }
      if (pageData.favicon_candidates) {
        streamFaviconCandidates = { ...streamFaviconCandidates, ...pageData.favicon_candidates };
      }
      hasMore = pageData.has_more;
      loadMoreFailed = false;
      const hadConcurrentRemoval = removalVersion > removalsAtStart;
      const nextPageState = advancePaginationState({
        freshCount: merged.fresh.length,
        hasMore: pageData.has_more,
        requestedPage,
        minNextPage,
        consecutiveZeroFresh,
        hadConcurrentRemoval,
      });
      minNextPage = nextPageState.minNextPage;
      consecutiveZeroFresh = nextPageState.consecutiveZeroFresh;
      if (merged.fresh.length > 0) {
        streamStatusAnnouncement = pageData.has_more
          ? `Loaded ${merged.fresh.length} more item${merged.fresh.length === 1 ? '' : 's'}.`
          : `Loaded ${merged.fresh.length} more item${merged.fresh.length === 1 ? '' : 's'}. End of stream.`;
      } else if (!pageData.has_more) {
        streamStatusAnnouncement = 'End of stream.';
      }
      return { freshCount: merged.fresh.length, completed: true };
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') {
        return { freshCount: 0, completed: false };
      }
      if (streamEpoch !== expectedEpoch) return { freshCount: 0, completed: false };
      loadMoreFailed = true;
      toast.show(err instanceof ApiError ? err.message : 'Unable to load more items.', {
        isError: true,
      });
      return { freshCount: 0, completed: false };
    } finally {
      if (loadMoreController === controller) {
        loadMoreController = null;
      }
      if (!controller.signal.aborted && streamEpoch === expectedEpoch) {
        loadingMore = false;
      }
    }
  }

  $effect(() => {
    searchDraft = qParam;
  });

  $effect(() => {
    if (router.route.query.has('page')) {
      const sp = new URLSearchParams(router.route.query);
      sp.delete('page');
      router.replaceSearch(sp);
    }
  });

  $effect(() => {
    void statusParam;
    void kindParam;
    void feedParam;
    void tagParam;
    void qParam;
    streamController?.abort();
    const controller = new AbortController();
    streamController = controller;
    void loadStream({ signal: controller.signal, clearOnError: true });
    return () => controller.abort();
  });

  $effect(() => {
    if (visibleStreamItems.length === 0) {
      selectedIdx = -1;
    } else if (selectedIdx >= visibleStreamItems.length) {
      selectedIdx = visibleStreamItems.length - 1;
    }
  });

  $effect(() => {
    if (activeFeed) {
      router.setTitle(displayFeedLabel(activeFeed));
    } else if (activeTag) {
      router.setTitle(`#${activeTag.name}`);
    } else if (statusParam !== 'new') {
      router.setTitle(viewTitle);
    } else {
      router.setTitle('Roche');
    }
  });

  async function runGuardedStreamAction(key: string, fn: () => Promise<void>): Promise<void> {
    if (kbdActionBusy.has(key)) return;
    kbdActionBusy.add(key);
    try {
      await fn();
    } finally {
      kbdActionBusy.delete(key);
    }
  }

  function handleStreamStarAction(item: Item): void {
    void runGuardedStreamAction(`star:${item.id}`, async () => {
      await toggleItemStar(item, {
        onOptimistic: (next) => handleStreamStarChanged(item.id, next),
        onRevert: (prev) => handleStreamStarChanged(item.id, prev),
      });
    });
  }

  function handleStreamQueueAction(item: Item): void {
    if (!item.feed_id) return;
    void runGuardedStreamAction(`queue:${item.id}`, async () => {
      await toggleItemQueue(item, {
        titlePlain: streamTitlePlain[item.id],
        onOptimistic: (next) => {
          items = items.map((i) => (i.id === item.id ? { ...i, in_want_to_read: next } : i));
        },
        onChanged: (next) => handleStreamQueueChanged(item.id, next),
        onRevert: (prev) => {
          items = items.map((i) => (i.id === item.id ? { ...i, in_want_to_read: prev } : i));
        },
      });
    });
  }

  function handleStreamPrimaryAction(item: Item): void {
    const isDismissed = item.status === 'archived' && !item.is_finished;
    void runGuardedStreamAction(`triage:${item.id}`, async () => {
      if (isDismissed) {
        await restoreItem(item, {
          onRestored: () => handleStreamItemRemoved(item.id, 'restore'),
        });
      } else if (!item.is_finished && !item.feed_id) {
        await finishItem(item, {
          titlePlain: streamTitlePlain[item.id],
          onRemoved: () => handleStreamItemRemoved(item.id, 'finish'),
          onRestored: handleStreamItemRestored,
        });
      } else if (!item.is_finished) {
        await dismissItem(item, {
          titlePlain: streamTitlePlain[item.id],
          onRemoved: () => handleStreamItemRemoved(item.id, 'dismiss'),
          onRestored: handleStreamItemRestored,
        });
      }
    });
  }

  function reloadInPlace(): void {
    void loadHomeWidgets();
    void loadFeedsAndTags();
    void loadStream({ preserveSelection: true, preserveLoadedWindow: true });
  }

  let lastDataRevision = untrack(() => refresh.dataRevision);
  $effect(() => {
    const rev = refresh.dataRevision;
    if (rev !== lastDataRevision) {
      lastDataRevision = rev;
      untrack(reloadInPlace);
    }
  });

  onMount(() => {
    void Promise.all([loadHomeWidgets(), loadFeedsAndTags()]).finally(() => {
      metaLoaded = true;
    });
    const unsub = refresh.onRefreshComplete(reloadInPlace);
    const onKeyDown = (e: KeyboardEvent) => {
      handleListKeyDown(e, {
        items: visibleStreamItems,
        selectedIdx,
        modalOpen: modals.anyOpen,
        setSelectedIdx: (idx) => {
          selectedIdx = idx;
        },
        scrollIntoView: (item) => {
          document
            .querySelector(`.home-stream-list li[data-item-id="${CSS.escape(item.id)}"]`)
            ?.scrollIntoView({ block: 'nearest' });
        },
        onOpen: (item) => {
          if (
            smartTube.tryPlayUrl({
              url: item.url,
              itemId: item.id,
              title: streamTitlePlain[item.id] ?? item.title,
              channel: item.feed_title ?? item.author ?? null,
              readProgress: item.read_progress,
              duration: item.duration,
            })
          ) {
            return;
          }
          const extHref = videoExternalHref(item);
          if (extHref) {
            window.open(extHref, '_blank', 'noopener,noreferrer');
          } else {
            router.navigate(
              `/reader/${encodeURIComponent(item.id)}?return_to=${encodeURIComponent(router.fullPath)}`,
            );
          }
        },
        onDismissOrRestore: handleStreamPrimaryAction,
        onQueue: handleStreamQueueAction,
        onStar: handleStreamStarAction,
        onDiscussion: (item) => {
          const discHref = item.discussions.map((d) => safeHttpHref(d.url)).find(Boolean);
          if (!discHref) return false;
          window.open(discHref, '_blank', 'noopener,noreferrer');
          return true;
        },
      });
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      destroyed = true;
      unsub();
      widgetsController?.abort();
      feedsTagsController?.abort();
      streamController?.abort();
      loadMoreController?.abort();
      window.removeEventListener('keydown', onKeyDown);
    };
  });

  function handleSearchSubmit(e: SubmitEvent): void {
    e.preventDefault();
    router.navigate(buildHomeHref({ q: searchDraft.trim() || null }));
  }

  async function handleBatchDismiss(): Promise<void> {
    if (batchBusy) return;
    const dismissCount = hasNarrowingFilters
      ? shownNewIds.length
      : feedParam
        ? (activeFeed?.unread_count ?? shownNewIds.length)
        : totalUnread;
    if (dismissCount > 1) {
      const confirmMsg = hasNarrowingFilters
        ? `Dismiss ${dismissCount} shown new items?`
        : feedParam && activeFeed
          ? `Dismiss ${dismissCount} new items in ${displayFeedLabel(activeFeed)}?`
          : `Dismiss all ${dismissCount} new items in Inbox?`;
      if (!window.confirm(confirmMsg)) {
        return;
      }
    }
    batchBusy = true;
    try {
      const payload = hasNarrowingFilters
        ? { item_ids: shownNewIds, feed_id: null, all_unread: false }
        : feedParam
          ? { item_ids: [], feed_id: feedParam, all_unread: false }
          : { item_ids: [], feed_id: null, all_unread: true };
      const res = await endpoints.items.dismissBatch(payload);
      toast.show(`Dismissed ${res.archived_count} item${res.archived_count === 1 ? '' : 's'}`);
      await Promise.all([loadStream(), loadHomeWidgets(), loadFeedsAndTags()]);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to dismiss items.', {
        isError: true,
      });
    } finally {
      batchBusy = false;
    }
  }

  async function handleToggleActiveFeedShowInInbox(feed: Feed): Promise<void> {
    if (feedInboxBusy) return;
    feedInboxBusy = true;
    const feedId = feed.id;
    const nextValue = !feed.show_in_inbox;
    try {
      const updated = await endpoints.feeds.update(feedId, { show_in_inbox: nextValue });
      feedPrefs.syncSingleFeed(updated);
      if (destroyed) {
        void refresh.syncUnread();
        return;
      }
      feeds = feeds.map((f) => (f.id === updated.id ? updated : f));
      toast.show(
        updated.show_in_inbox
          ? `Showing '${displayFeedLabel(updated)}' in Inbox`
          : `Hid '${displayFeedLabel(updated)}' from Inbox`,
      );
      await Promise.all([
        loadHomeWidgets(),
        loadStream({ preserveSelection: true, preserveLoadedWindow: true }),
      ]);
    } catch (err) {
      if (!destroyed) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update feed setting.', {
          isError: true,
        });
      }
    } finally {
      if (!destroyed) {
        feedInboxBusy = false;
      }
    }
  }

  async function handleBackfillYouTube(
    feed: Feed,
    options: { silent?: boolean } = {},
  ): Promise<void> {
    await ytBackfill.backfill(feed.id, {
      silent: options.silent,
      onSuccess: async (response, addedToFeed) => {
        if (addedToFeed <= 0) return;
        const viewingBackfilledStream =
          feedParam === feed.id &&
          !hasNarrowingFilters &&
          (statusParam === 'new' || statusParam === 'all');
        if (viewingBackfilledStream) {
          const refreshStreamAfterBackfill = async (): Promise<void> => {
            if (!streamLoading && !loadingMore && items.length >= PER_PAGE) {
              const appendResult = await loadMoreStream({ manual: true });
              if (appendResult.completed && appendResult.freshCount > 0) {
                return;
              }
            }
            // Fall back to a window reload when fewer than one page is loaded, another fetch
            // was in flight, or backfilled items (e.g. playlists without published_at) sorted onto page 1.
            await loadStream({ preserveSelection: true, preserveLoadedWindow: true });
          };
          await Promise.all([
            refreshStreamAfterBackfill(),
            loadHomeWidgets(),
            loadFeedsAndTags(),
          ]);
        } else {
          const currentFeed = feeds.find((f) => f.id === feed.id) ?? feed;
          const unreadDelta = computeBackfillUnreadDelta(currentFeed, response.inserted);
          if (unreadDelta > 0) {
            totalUnread += unreadDelta;
            refresh.adjustUnread(unreadDelta);
          }
          void loadFeedsAndTags();
        }
      },
    });
  }

  function handleInProgressTriageRemoved(id: string): void {
    const removed = homeData?.in_progress.find(
      (r) => (r.source === 'item' ? r.item.id : r.entry.id) === id,
    );
    if (homeData) {
      homeData = {
        ...homeData,
        in_progress: homeData.in_progress.filter(
          (r) => (r.source === 'item' ? r.item.id : r.entry.id) !== id,
        ),
      };
    }
    // Also remove from stream immediately so the item doesn't ghost-flash below while reloading.
    items = items.filter((i) => i.id !== id);
    const removalEffect = computeUnreadRemovalEffect(
      removed?.source === 'item' ? removed.item : null,
    );
    if (removalEffect.decrementGlobal) {
      totalUnread = Math.max(0, totalUnread - 1);
      refresh.adjustUnread(-1);
    }
    if (removalEffect.decrementFeedId) {
      const removedFeedId = removalEffect.decrementFeedId;
      feeds = feeds.map((f) =>
        f.id === removedFeedId ? { ...f, unread_count: Math.max(0, f.unread_count - 1) } : f,
      );
    }
    void Promise.all([
      loadHomeWidgets(),
      loadFeedsAndTags(),
      loadStream({ preserveSelection: true, preserveLoadedWindow: true }),
    ]);
  }

  function handleStreamStarChanged(id: string, isFavorite: boolean): void {
    items = items.map((item) => (item.id === id ? { ...item, is_favorite: isFavorite } : item));
  }

  function handleStreamQueueChanged(id: string, inQueue: boolean): void {
    items = items.map((item) =>
      item.id === id ? { ...item, in_want_to_read: inQueue } : item,
    );
    void loadHomeWidgets();
  }

  function handleStreamItemRemoved(
    id: string,
    action?: 'dismiss' | 'restore' | 'finish',
  ): void {
    const removed = items.find((i) => i.id === id);
    const wasInProgress = Boolean(
      homeData?.in_progress.some((r) => r.source === 'item' && r.item.id === id),
    );
    if (wasInProgress && homeData) {
      homeData = {
        ...homeData,
        in_progress: homeData.in_progress.filter(
          (r) => (r.source === 'item' ? r.item.id : r.entry.id) !== id,
        ),
      };
    }
    if (statusParam === 'all') {
      void loadStream({ preserveSelection: true, preserveLoadedWindow: true });
      void loadHomeWidgets();
      if (removed?.feed_id) {
        void loadFeedsAndTags();
      }
      return;
    }

    locallyRemovedIds.add(id);
    removalVersion += 1;
    minNextPage = 1;
    items = items.filter((i) => i.id !== id);
    if (statusParam === 'new') {
      const removalEffect = computeUnreadRemovalEffect(removed);
      if (removalEffect.decrementGlobal) {
        totalUnread = Math.max(0, totalUnread - 1);
        refresh.adjustUnread(-1);
      }
      if (removalEffect.decrementFeedId) {
        const removedFeedId = removalEffect.decrementFeedId;
        feeds = feeds.map((f) =>
          f.id === removedFeedId ? { ...f, unread_count: Math.max(0, f.unread_count - 1) } : f,
        );
      }
    }
    if (action === 'finish' || action === 'restore' || removed?.in_want_to_read || wasInProgress) {
      void loadHomeWidgets();
    }
    if (action === 'restore') {
      void loadFeedsAndTags();
    }
  }

  function handleStreamItemRestored(): void {
    locallyRemovedIds.clear();
    void Promise.all([
      loadStream({ preserveSelection: true, preserveLoadedWindow: true }),
      loadHomeWidgets(),
      loadFeedsAndTags(),
    ]);
  }

  function handleWtrItemCompleted(id: string): void {
    const completed = homeData?.want_to_read_items.find((i) => i.id === id);
    if (homeData) {
      homeData = {
        ...homeData,
        want_to_read_items: homeData.want_to_read_items.filter((i) => i.id !== id),
        want_to_read_total: Math.max(0, homeData.want_to_read_total - 1),
      };
    }
    if (statusParam === 'new') {
      items = items.filter((i) => i.id !== id);
    }
    void Promise.all([
      loadHomeWidgets(),
      loadStream({ preserveSelection: true, preserveLoadedWindow: true }),
      completed?.feed_id ? loadFeedsAndTags() : Promise.resolve(),
    ]);
  }
</script>

<div class="layout-home">
  <HomeSidebar
    {statusParam}
    {kindParam}
    {feedParam}
    {tagParam}
    {totalUnread}
    {sortedActiveFeeds}
    {feedTitlePlain}
    {feedFavicons}
    {sortedTags}
    buildHref={buildHomeHref}
  />

  <section class="home-main" aria-label="Feed stream">
    <div class="inbox-mobile-filters">
      <div class="mobile-status-strip">
        <div class="pill-bar mobile-status-pills mt-0 mb-0">
          {#each STATUS_TABS as tab (tab.key)}
            <a
              class="pill"
              class:is-active={statusParam === tab.key}
              aria-current={statusParam === tab.key ? 'page' : undefined}
              href={buildHomeHref({ status: tab.key })}
            >
              {tab.key === 'new' ? `New (${totalUnread})` : tab.label}
            </a>
          {/each}
        </div>
        {#if homeData}
          <a class="pill mobile-rail-jump" href="#home-rail">Widgets ↓</a>
        {/if}
      </div>

      <details
        class="mobile-filter-disclosure"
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
                router.navigate(buildHomeHref({ kind: val || null }));
              }}
            >
              <option value="">All formats</option>
              {#each FORMAT_OPTIONS as fmt (fmt.key)}
                <option value={fmt.key}>{fmt.label}</option>
              {/each}
            </select>
          </div>

          {#if sortedActiveFeeds.length > 0}
            <div>
              <label for="mobile-feed-select" class="sr-only">Select feed</label>
              <select
                id="mobile-feed-select"
                class="w-full"
                value={feedParam}
                onchange={(e) => {
                  const val = (e.currentTarget as HTMLSelectElement).value;
                  router.navigate(buildHomeHref({ feed: val || null }));
                }}
              >
                <option value="">All active feeds</option>
                {#each sortedActiveFeeds as feed (feed.id)}
                  <option value={feed.id}>
                    {displayFeedLabel(feed)}{!feed.show_in_inbox ? ' · hidden' : ''}{feed.unread_count > 0 ? ` (${feed.unread_count})` : ''}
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
                  router.navigate(buildHomeHref({ tag: val || null }));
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

    {#if showInProgress && homeData}
      <div class="section-head section-head-link mt-0">
        <h2>
          <a class="section-head-anchor" href="/queue">
            {hasInProgressVideo
              ? 'Continue Reading, Watching & Listening'
              : 'Continue Reading & Listening'}
          </a>
        </h2>
        <span class="section-action">Queue →</span>
      </div>
      <ul class="inbox-list mb-xl">
        {#each inProgressRows as row (row.source === 'item' ? row.item.id : row.entry.id)}
          {#if row.source === 'item'}
            <ItemRow
              item={row.item}
              titleHtml={homeData.title_html[row.item.id]}
              titlePlain={homeData.title_plain[row.item.id]}
              faviconCandidates={homeData.favicon_candidates[row.item.id] ?? []}
              feedThumbnailUrl={row.item.feed_id ? (feedThumbnailById[row.item.feed_id] ?? null) : null}
              {tagIdByLowerName}
              returnTo={router.fullPath}
              showProgress
              showExcerpt={false}
              onTriageRemoved={handleInProgressTriageRemoved}
              onTriageRestored={handleStreamItemRestored}
              onQueueChanged={() => void loadHomeWidgets()}
            />
          {:else}
            <InProgressCatalogRow
              entry={row.entry}
              ts={row.ts}
              notes={row.notes}
              titleHtml={homeData.title_html[row.entry.id]}
              titlePlain={homeData.title_plain[row.entry.id]}
              artistLinks={homeData.artist_links}
              isReader={readerIds.has(row.entry.id)}
              returnTo={router.fullPath}
              onResolved={loadHomeWidgets}
            />
          {/if}
        {/each}
      </ul>
    {/if}

    <div class="list-detail-head">
      <div class="list-detail-title-group home-stream-title-group">
        {#if activeFeed}
          <FeedFavicon
            title={displayFeedLabel(activeFeed)}
            candidates={feedFavicons[activeFeed.id] ?? []}
            size="md"
          />
        {/if}
        <h2>{viewTitle}</h2>
        <span class="list-count-badge">{streamCountBadge}</span>
        {#if activeFeed && !activeFeed.show_in_inbox}
          <span class="badge badge-dismissed">Hidden from inbox</span>
        {/if}
      </div>

      <div class="inbox-toolbar-actions">
        <form class="inbox-search-form search-kbd-wrap" onsubmit={handleSearchSubmit}>
          <label for="roche-inbox-search" class="sr-only">Search stream</label>
          <input
            id="roche-inbox-search"
            type="search"
            placeholder="Search stream…"
            bind:value={searchDraft}
            use:registerPageSearch
          />
          {#if !searchDraft}
            <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
          {/if}
        </form>

        {#if homeData}
          <a class="btn btn-small btn-ghost tablet-rail-jump" href="#home-rail">Widgets ↓</a>
        {/if}

        {#if activeFeed}
          {@const feedToToggle = activeFeed}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            aria-busy={feedInboxBusy}
            disabled={feedInboxBusy}
            onclick={() => void handleToggleActiveFeedShowInInbox(feedToToggle)}
          >
            {feedToToggle.show_in_inbox ? 'Hide from Inbox' : 'Show in Inbox'}
          </button>
        {/if}

        {#if canBatchDismiss}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            disabled={batchBusy}
            onclick={handleBatchDismiss}
          >
            {#if hasNarrowingFilters}
              Dismiss Shown New ({shownNewIds.length})
            {:else if feedParam}
              Dismiss Feed New ({activeFeed?.unread_count ?? shownNewIds.length})
            {:else}
              Dismiss All New
            {/if}
          </button>
        {/if}
      </div>
    </div>

    {#if kindParam || feedParam || tagParam || qParam}
      <div class="pill-bar active-filters" aria-label="Active filters">
        {#if activeFeed}
          <a class="pill is-active" href={buildHomeHref({ feed: null })}>
            Feed: {displayFeedLabel(activeFeed)} <span aria-hidden="true">×</span><span class="sr-only"> (remove filter)</span>
          </a>
        {/if}
        {#if kindParam}
          {@const kindLabel = formatOptionLabel(kindParam)}
          <a class="pill is-active" href={buildHomeHref({ kind: null })}>
            Format: {kindLabel} <span aria-hidden="true">×</span><span class="sr-only"> (remove filter)</span>
          </a>
        {/if}
        {#if activeTag}
          <a class="pill is-active" href={buildHomeHref({ tag: null })}>
            Tag: #{activeTag.name} <span aria-hidden="true">×</span><span class="sr-only"> (remove filter)</span>
          </a>
        {/if}
        {#if qParam}
          <a class="pill is-active" href={buildHomeHref({ q: null })}>
            Query: “{qParam}” <span aria-hidden="true">×</span><span class="sr-only"> (remove filter)</span>
          </a>
        {/if}
        <a
          class="link-btn"
          href={buildHomeHref({ kind: null, feed: null, tag: null, q: null })}
        >
          Clear filters
        </a>
      </div>
    {/if}

    {#if streamError}
      <div class="notice notice-error" role="alert">{streamError}</div>
    {/if}
    {#if metaError}
      <div class="notice notice-error" role="alert">{metaError}</div>
    {/if}

    <div
      class="home-stream-region"
      class:is-reloading={streamLoading && !waitingInitialPaint}
      aria-busy={streamLoading}
    >
      {#if waitingInitialPaint || (streamLoading && visibleStreamItems.length === 0)}
        <p class="empty">Loading stream…</p>
      {:else if visibleStreamItems.length === 0}
        {#if showInProgress && !hasMore && items.length > 0 && totalUnread > 0}
          <p class="empty">All unread items are currently in progress above.</p>
        {:else if hasMore}
          <div
            class="inbox-empty-load-more"
            use:observeIntersection={{
              enabled: canAutoLoadMore,
              rootMargin: '360px 0px',
              reobserveKey: consecutiveZeroFresh,
              onIntersect: () => void loadMoreStream(),
            }}
          >
            {#if loadingMore}
              <p class="empty" role="status">Loading more…</p>
            {:else if loadMoreFailed}
              <p class="empty">
                Unable to load more items.
                <button
                  type="button"
                  class="btn btn-small btn-ghost ml-xs"
                  onclick={() => void loadMoreStream({ manual: true })}
                >
                  Retry
                </button>
              </p>
            {:else}
              <p class="empty">
                All shown items are cleared.
                <button
                  type="button"
                  class="btn btn-small btn-ghost ml-xs"
                  onclick={() => void loadMoreStream({ manual: true })}
                >
                  Load next batch
                </button>
              </p>
            {/if}
          </div>
        {:else if statusParam === 'new' && activeFeed && !hasMore}
          <p class="empty">
            No unread items in {displayFeedLabel(activeFeed)}.
            <a href={buildHomeHref({ status: 'all' })}>
              Show all items in {displayFeedLabel(activeFeed)}
            </a>
          </p>
        {:else if statusParam === 'new' && !feedParam && !hasNarrowingFilters && !hasMore}
          <p class="empty">
            All caught up! <a href="/feeds">Manage feeds</a> or browse <a href="/boards">Boards</a>.
          </p>
        {:else}
          <p class="empty">
            No items match the current filters.
            {#if kindParam || feedParam || tagParam || qParam}
              <a href={buildHomeHref({ kind: null, feed: null, tag: null, q: null })}>
                Clear filters
              </a>
            {/if}
          </p>
        {/if}
      {:else}
        {#each dayGroups as group (group.key)}
          <h3 class="day-heading">{group.label}</h3>
          <ul class="inbox-list home-stream-list">
            {#each group.items as item (item.id)}
              <ItemRow
                {item}
                titleHtml={streamTitleHtml[item.id]}
                titlePlain={streamTitlePlain[item.id]}
                faviconCandidates={streamFaviconCandidates[item.id] ?? []}
                feedThumbnailUrl={item.feed_id ? (feedThumbnailById[item.feed_id] ?? null) : null}
                returnTo={router.fullPath}
                selected={visibleStreamItems[selectedIdx]?.id === item.id}
                {tagIdByLowerName}
                onStarChanged={handleStreamStarChanged}
                onQueueChanged={handleStreamQueueChanged}
                onTriageRemoved={handleStreamItemRemoved}
                onTriageRestored={handleStreamItemRestored}
              />
            {/each}
          </ul>
        {/each}
      {/if}

      {#if !waitingInitialPaint && !streamLoading && hasMore && visibleStreamItems.length > 0}
        <div
          class="inbox-load-more-footer"
          use:observeIntersection={{
            enabled: canAutoLoadMore,
            rootMargin: '360px 0px',
            reobserveKey: consecutiveZeroFresh,
            onIntersect: () => void loadMoreStream(),
          }}
        >
          <button
            type="button"
            class="btn btn-ghost inbox-load-more-btn"
            aria-disabled={loadingMore || streamLoading}
            aria-busy={loadingMore}
            onclick={() => {
              if (loadingMore || streamLoading) return;
              void loadMoreStream({ manual: true });
            }}
          >
            {#if loadingMore}
              Loading more…
            {:else if loadMoreFailed}
              Retry loading more
            {:else}
              Load more
            {/if}
          </button>
        </div>
      {/if}

      <p class="sr-only" role="status" aria-live="polite">{streamStatusAnnouncement}</p>
    </div>

    {#if activeFeed?.feed_type === 'youtube' && !hasMore && !hasNarrowingFilters && (statusParam === 'new' || statusParam === 'all') && (!streamLoading || activeBackfillBusy)}
      {@const youtubeFeed = activeFeed}
      <div
        class="inbox-backfill-footer"
        use:observeIntersection={{
          enabled: canAutoBackfill,
          rootMargin: '240px 0px',
          reobserveKey: youtubeFeed.id,
          onIntersect: () => void handleBackfillYouTube(youtubeFeed, { silent: true }),
        }}
      >
        {#if activeBackfillCursor?.loadedOnce && !activeBackfillCursor.hasMore}
          <p class="inbox-backfill-note" role="status">All available videos loaded</p>
        {:else}
          <button
            type="button"
            class="btn btn-ghost inbox-backfill-btn"
            aria-disabled={activeBackfillBusy || streamLoading || loadingMore}
            aria-busy={activeBackfillBusy}
            onclick={() => {
              if (activeBackfillBusy || streamLoading || loadingMore) return;
              void handleBackfillYouTube(youtubeFeed);
            }}
          >
            {#if activeBackfillBusy}
              Loading older videos…
            {:else if activeBackfillCursor?.failed}
              Retry loading older videos
            {:else}
              Load older videos
            {/if}
          </button>
        {/if}
      </div>
    {/if}
  </section>

  {#if homeData}
    <HomeRail
      data={homeData}
      {feedThumbnailById}
      {tagIdByLowerName}
      returnTo={router.fullPath}
      onWidgetsChanged={loadHomeWidgets}
      onWtrItemCompleted={handleWtrItemCompleted}
      onWtrItemRestored={handleStreamItemRestored}
    />
  {/if}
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

  .mobile-filter-disclosure {
    border: 1px solid var(--rule);
    border-radius: 2px;
    background: var(--paper-deep);
    padding: 0.35rem 0.65rem;
  }

  .mobile-filter-disclosure > summary {
    cursor: pointer;
    font-size: 0.78rem;
    font-weight: 600;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--ink-soft);
    user-select: none;
  }

  .mobile-filter-disclosure[open] > summary {
    margin-bottom: 0.55rem;
    padding-bottom: 0.35rem;
    border-bottom: 1px solid var(--rule);
    color: var(--ink);
  }

  .mobile-filter-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(11rem, 1fr));
    gap: 0.45rem;
  }

  .home-stream-title-group {
    align-items: center;
  }

  .inbox-toolbar-actions {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    flex-wrap: wrap;
    max-width: 100%;
  }

  .inbox-search-form {
    margin: 0;
  }

  .inbox-search-form input {
    width: 11.5rem;
    max-width: 100%;
    padding: 0.28rem 1.75rem 0.28rem 0.55rem;
    font-size: 0.84rem;
  }

  .tablet-rail-jump {
    display: none;
  }

  .home-stream-region {
    transition: opacity 120ms ease;
  }

  .day-heading {
    margin-top: 1.35rem;
    margin-bottom: 0.2rem;
  }

  .day-heading:first-of-type {
    margin-top: 0.85rem;
  }

  .inbox-load-more-footer,
  .inbox-backfill-footer {
    display: flex;
    justify-content: center;
    margin: 1.35rem 0 0.5rem;
  }

  .inbox-backfill-note {
    margin: 0;
    font-size: 0.84rem;
    color: var(--ink-faint);
  }

  @media (pointer: coarse) {
    .inbox-load-more-btn,
    .inbox-backfill-btn {
      min-height: 44px;
    }
    .mobile-filter-disclosure > summary {
      min-height: 36px;
      display: flex;
      align-items: center;
    }
  }

  @media (max-width: 1220px) and (min-width: 881px) {
    .tablet-rail-jump {
      display: inline-flex;
    }
  }

  @media (max-width: 880px) {
    .inbox-mobile-filters {
      display: block;
    }
  }

  @media (max-width: 600px) {
    .inbox-toolbar-actions {
      width: 100%;
    }
    .inbox-search-form {
      flex: 1 1 100%;
    }
    .inbox-search-form input {
      width: 100%;
      padding-right: 0.6rem;
    }
  }
</style>
