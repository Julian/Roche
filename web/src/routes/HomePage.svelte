<script lang="ts">
  import { onDestroy, onMount, tick, untrack } from 'svelte';
  import { ApiError, buildQuery } from '../lib/api/client';
  import { endpoints, type InboxQueryParams } from '../lib/api/endpoints';
  import type { ContentType, Feed, FeedType, HomePayload, Item, Tag } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    feedLabel,
    formatDayGroupHeading,
    safeHttpHref,
  } from '../lib/utils/format';
  import { compareTitlesIgnoringArticles } from '../lib/utils/sort';
  import {
    computeReloadWindowPerPage,
    mergeAppendItems,
    observeIntersection,
  } from '../lib/utils/infiniteScroll';
  import { createInfinitePager } from '../lib/utils/infinitePager.svelte';
  import {
    computeBackfillUnreadDelta,
    computeUnreadRemovalEffect,
  } from '../lib/utils/inboxUnread';
  import {
    BATCH_DISMISS_UNDO_DURATION_MS,
    buildBatchDismissCommitPayload,
    buildBatchDismissConfirmOptions,
    buildBatchDismissPreviewPayload,
    canOfferBatchDismiss,
    formatBatchDismissedToast,
    formatBatchRestoredToast,
    formatEmptyBatchDismissToast,
    isBatchDismissEligibleItem,
    type BatchDismissScope,
  } from '../lib/utils/batchDismiss';
  import {
    dismissItem,
    finishItem,
    restoreItem,
    toggleItemQueue,
    toggleItemStar,
  } from '../lib/utils/itemActions';
  import { handleListKeyDown } from '../lib/utils/listNav';
  import { createRouteFetch, isAbortError, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import {
    computeInitialBackfillMaxPages,
    DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES,
    describeFeedExternalLink,
    externalOnlyVideoHref,
    formatBackfillToast,
    isVideoItem,
    shouldAutoBackfillYouTube,
  } from '../lib/utils/video';
  import { sharedYouTubeBackfill } from '../lib/utils/youtubeBackfill.svelte';
  import {
    aspectForInboxStream,
    canSwitchInboxView,
    defaultInboxViewConfig,
    inboxViewScopeKey,
  } from '../lib/utils/viewMode';
  import { createScopedViewMode } from '../lib/utils/viewModeController.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import HomeRail from '../components/HomeRail.svelte';
  import HomeSidebar, {
    FORMAT_OPTIONS,
    STATUS_TABS,
    formatOptionLabel,
    type HomeHrefOverrides,
  } from '../components/HomeSidebar.svelte';
  import InboxOverflowMenu from '../components/InboxOverflowMenu.svelte';
  import InProgressCatalogRow from '../components/InProgressCatalogRow.svelte';
  import ItemRow from '../components/ItemRow.svelte';
  import LoadMoreFooter from '../components/LoadMoreFooter.svelte';
  import StreamVisualGrid from '../components/StreamVisualGrid.svelte';
  import ViewModeControls from '../components/ViewModeControls.svelte';

  const PER_PAGE = 40;

  const widgetsFetch = createRouteFetch({ fallbackError: 'Unable to load dashboard widgets.' });
  const feedsTagsFetch = createRouteFetch({ fallbackError: 'Unable to load feeds and tags.' });
  const streamFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load stream.',
  });
  const pager = createInfinitePager({
    perPage: PER_PAGE,
    fallbackError: 'Unable to load more items.',
    itemLabelSingular: 'item',
    itemLabelPlural: 'items',
    endLabel: 'End of stream.',
  });

  let homeData = $state<HomePayload | null>(null);
  let metaLoaded = $state(false);
  let metaError = $derived(widgetsFetch.error ?? feedsTagsFetch.error);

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
  let streamLoading = $derived(streamFetch.loading);
  let streamError = $derived(streamFetch.error);
  let hasLoadedStreamOnce = $state(false);

  let searchDraft = $state('');
  let selectedIdx = $state(-1);
  let loadedFilterKey = $state('');
  let streamHeadingEl = $state<HTMLHeadingElement | null>(null);
  let batchInFlight = false;
  let batchPreviewController: AbortController | null = null;
  let batchRequestBusy = $state(false);
  let batchUndoInFlight = $state(0);
  let overflowBusy = $derived(batchRequestBusy || batchUndoInFlight > 0);
  let feedInboxBusy = $state(false);
  let backfillAnnouncement = $state('');
  const ytBackfill = sharedYouTubeBackfill;
  const kbdActionBusy = new Set<string>();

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
  let currentFilterKey = $derived(
    `${statusParam}|${kindParam}|${feedParam}|${tagParam}|${qParam}`,
  );

  let activeFeed = $derived(feeds.find((f) => f.id === feedParam) ?? null);
  let activeFeedExternalLink = $derived(describeFeedExternalLink(activeFeed));
  let activeBackfillCursor = $derived(
    activeFeed
      ? ytBackfill.cursorFor(activeFeed.id, {
          url: activeFeed.url,
          includeShorts: Boolean(activeFeed.include_shorts),
        })
      : null,
  );
  let activeBackfillBusy = $derived(activeFeed ? ytBackfill.isBusy(activeFeed.id) : false);
  let activeTag = $derived(tags.find((t) => t.id === tagParam) ?? null);

  let canSwitchView = $derived(canSwitchInboxView({ activeFeed, kindParam, tagId: tagParam || null }));
  let streamAspect = $derived(aspectForInboxStream({ activeFeed, kindParam }));
  const viewMode = createScopedViewMode({
    getScopeKey: () =>
      inboxViewScopeKey({
        feedId: activeFeed?.id ?? (feedParam || null),
        kindParam,
        tagId: activeTag?.id ?? (tagParam || null),
      }),
    getDefaultConfig: () => defaultInboxViewConfig({ activeFeed, kindParam }),
    getAspect: () => streamAspect,
    variant: 'stream',
    isEnabled: () => canSwitchView,
  });

  let feedThumbnailById = $derived.by(() => {
    const map: Record<string, string | null> = {};
    for (const f of feeds) {
      map[f.id] = f.thumbnail_url ?? null;
    }
    return map;
  });

  let feedTypeById = $derived.by(() => {
    const map: Record<string, FeedType> = {};
    for (const f of feeds) {
      map[f.id] = f.feed_type;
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
          b.unread_count - a.unread_count ||
          compareTitlesIgnoringArticles(displayFeedLabel(a), displayFeedLabel(b)),
      ),
  );

  let sortedTags = $derived(
    [...tags].sort((a, b) => compareTitlesIgnoringArticles(a.name, b.name)),
  );

  let hasNarrowingFilters = $derived(Boolean(kindParam || tagParam || qParam));
  let activeMobileFilterCount = $derived(
    (kindParam ? 1 : 0) + (feedParam ? 1 : 0) + (tagParam ? 1 : 0),
  );
  let isDefaultView = $derived(
    statusParam === 'new' && !feedParam && !hasNarrowingFilters,
  );

  let readerIds = $derived(new Set(homeData?.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(homeData?.subscribed_feed_ids ?? []));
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

  let shownNewIds = $derived.by(() => {
    if (loadedFilterKey !== currentFilterKey) return [];
    const queuedIds = audioQueue.queuedIds;
    return visibleStreamItems
      .filter((item) => isBatchDismissEligibleItem(item, queuedIds))
      .map((item) => item.id);
  });

  let canBatchDismiss = $derived(
    canOfferBatchDismiss({
      statusParam,
      hasNarrowingFilters,
      feedParam,
      isDefaultView,
      shownNewCount: shownNewIds.length,
      activeFeedUnreadCount: activeFeed?.unread_count ?? 0,
      totalUnread,
      visibleStreamCount: visibleStreamItems.length,
      hasMore,
    }),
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
    pager.canAutoLoad({ hasMore, loading: streamLoading }),
  );

  let canAutoBackfill = $derived(
    shouldAutoBackfillYouTube({
      isYouTubeFeed: activeFeed?.feed_type === 'youtube',
      hasMoreDbPages: hasMore,
      loading: streamLoading || pager.loadingMore,
      isBackfilling: activeBackfillBusy,
      hasError: Boolean(streamError) || pager.failed,
      itemCount: items.length,
      hasNarrowingFilters,
      status: statusParam,
      cursor: activeBackfillCursor,
    }),
  );

  let waitingInitialPaint = $derived(
    !hasLoadedStreamOnce || (!metaLoaded && (isDefaultView || Boolean(feedParam))),
  );

  function buildHomeHref(overrides: HomeHrefOverrides): string {
    const nextStatus = overrides.status !== undefined ? overrides.status : statusParam;
    const nextKind = overrides.kind !== undefined ? overrides.kind : kindParam;
    const nextFeed = overrides.feed !== undefined ? overrides.feed : feedParam;
    const nextTag = overrides.tag !== undefined ? overrides.tag : tagParam;
    const nextQ = overrides.q !== undefined ? overrides.q : qParam;
    const nextScopeKey = inboxViewScopeKey({
      feedId: nextFeed || null,
      kindParam: nextKind || null,
      tagId: nextTag || null,
    });
    const scopeChanged = nextScopeKey !== viewMode.scopeKey;
    const nextView =
      overrides.view !== undefined
        ? overrides.view
        : !scopeChanged && canSwitchView
          ? viewMode.emittedViewParam
          : undefined;
    const preserveGridParams =
      !scopeChanged && canSwitchView && (overrides.view === undefined || overrides.view === 'grid');
    const qs = buildQuery({
      status: nextStatus && nextStatus !== 'new' ? nextStatus : undefined,
      kind: nextKind || undefined,
      feed: nextFeed || undefined,
      tag: nextTag || undefined,
      q: nextQ || undefined,
      view: nextView || undefined,
      labels: preserveGridParams ? viewMode.emittedLabelsParam : undefined,
      cols: preserveGridParams ? viewMode.emittedColsParam : undefined,
    });
    return `/${qs}`;
  }

  async function loadHomeWidgets(): Promise<void> {
    await widgetsFetch.run(
      (signal) => endpoints.home.get(signal),
      {
        onSuccess: (payload) => {
          homeData = payload;
          totalUnread = payload.unread_total;
          refresh.setUnread(payload.unread_total);
        },
      },
    );
  }

  async function loadFeedsAndTags(): Promise<void> {
    await feedsTagsFetch.run(
      (signal) =>
        Promise.all([endpoints.feeds.list(signal), endpoints.tags.list(signal)]),
      {
        onSuccess: ([feedsData, tagsData]) => {
          feeds = feedsData.feeds;
          feedTitlePlain = feedsData.title_plain ?? {};
          feedFavicons = feedsData.favicon_candidates ?? {};
          tags = tagsData.tags;
        },
      },
    );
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

    let contentType: ContentType | undefined;
    let hasAudio: boolean | undefined;
    let podcastOnly: boolean | undefined;
    if (kindParam === 'podcast') {
      podcastOnly = true;
    } else if (kindParam === 'audio') {
      hasAudio = true;
    } else if (
      kindParam === 'article' ||
      kindParam === 'video' ||
      kindParam === 'paper' ||
      kindParam === 'pdf'
    ) {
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
    preserveSelection?: boolean;
    preserveLoadedWindow?: boolean;
    clearOnError?: boolean;
  } = {}): Promise<void> {
    const {
      preserveSelection = false,
      preserveLoadedWindow = false,
      clearOnError = false,
    } = options;

    const expectedEpoch = pager.reset();
    const requestFilterKey = currentFilterKey;

    const perPage = preserveLoadedWindow
      ? computeReloadWindowPerPage(items.length, PER_PAGE)
      : PER_PAGE;

    await streamFetch.run(
      (signal) => endpoints.items.inbox(buildStreamParams(1, perPage), signal),
      {
        onSuccess: (pageData) => {
          if (pager.isStale(expectedEpoch)) return;
          items =
            pager.excludedIds.size > 0
              ? pageData.items.filter((item) => !pager.excludedIds.has(item.id))
              : pageData.items;
          streamTitleHtml = pageData.title_html ?? {};
          streamTitlePlain = pageData.title_plain ?? {};
          streamFaviconCandidates = pageData.favicon_candidates ?? {};
          hasMore = pageData.has_more;
          loadedFilterKey = requestFilterKey;
          hasLoadedStreamOnce = true;
          if (!preserveSelection) {
            selectedIdx = -1;
          }
        },
        onError: () => {
          if (pager.isStale(expectedEpoch)) return false;
          if (clearOnError) {
            items = [];
            hasMore = false;
            loadedFilterKey = '';
          }
          hasLoadedStreamOnce = true;
        },
      },
    );
  }

  async function loadMoreStream(
    options: { manual?: boolean } = {},
  ): Promise<{ freshCount: number; completed: boolean }> {
    return pager.loadMore({
      manual: options.manual,
      allowWhenNoMore: true,
      hasMore,
      loading: streamLoading,
      loadedCount: items.length,
      run: async ({ requestedPage, signal, isStale }) => {
        const pageData = await endpoints.items.inbox(
          buildStreamParams(requestedPage, PER_PAGE),
          signal,
        );
        if (signal.aborted || isStale()) return null;
        const merged = mergeAppendItems(
          items,
          pageData.items,
          (item) => item.id,
          pager.excludedIds,
        );
        items = merged.items;
        if (pageData.title_html) {
          streamTitleHtml = { ...streamTitleHtml, ...pageData.title_html };
        }
        if (pageData.title_plain) {
          streamTitlePlain = { ...streamTitlePlain, ...pageData.title_plain };
        }
        if (pageData.favicon_candidates) {
          streamFaviconCandidates = {
            ...streamFaviconCandidates,
            ...pageData.favicon_candidates,
          };
        }
        hasMore = pageData.has_more;
        return {
          freshCount: merged.fresh.length,
          hasMore: pageData.has_more,
          requestedPage,
        };
      },
    });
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
    void currentFilterKey;
    untrack(() => {
      backfillAnnouncement = '';
      abortBatchPreview();
      void loadStream({ clearOnError: true });
    });
    return () => streamFetch.abort();
  });

  onDestroy(() => {
    abortBatchPreview();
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
        titlePlain: dearrow.peekTitle(item.url, streamTitlePlain[item.id] ?? item.title),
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
    const displayTitle = dearrow.peekTitle(item.url, streamTitlePlain[item.id] ?? item.title);
    void runGuardedStreamAction(`triage:${item.id}`, async () => {
      if (isDismissed) {
        await restoreItem(item, {
          onRestored: () => handleStreamItemRemoved(item.id, 'restore'),
        });
      } else if (!item.is_finished && !item.feed_id) {
        await finishItem(item, {
          titlePlain: displayTitle,
          onRemoved: () => handleStreamItemRemoved(item.id, 'finish'),
          onRestored: handleStreamItemRestored,
        });
      } else if (!item.is_finished) {
        await dismissItem(item, {
          titlePlain: displayTitle,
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

  watchDataRevision(reloadInPlace);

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
          const extHref = externalOnlyVideoHref(item);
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
    const unsubViewShortcut = viewMode.registerShortcut({
      isModalOpen: () => modals.anyOpen,
    });
    return () => {
      unsub();
      unsubViewShortcut();
      window.removeEventListener('keydown', onKeyDown);
    };
  });

  function handleSearchSubmit(e: SubmitEvent): void {
    e.preventDefault();
    router.navigate(buildHomeHref({ q: searchDraft.trim() || null }));
  }

  function abortBatchPreview(): void {
    if (batchPreviewController) {
      batchPreviewController.abort();
      batchPreviewController = null;
    }
  }

  async function restoreFocusAfterBatch(overflowTriggerEl: HTMLElement | null): Promise<void> {
    await tick();
    if (typeof document === 'undefined' || streamFetch.destroyed) return;
    if (document.activeElement !== document.body) return;
    if (
      overflowTriggerEl &&
      overflowTriggerEl.isConnected &&
      !('disabled' in overflowTriggerEl && (overflowTriggerEl as HTMLButtonElement).disabled)
    ) {
      overflowTriggerEl.focus();
      return;
    }
    if (streamHeadingEl?.isConnected) {
      streamHeadingEl.focus();
    }
  }

  async function handleBatchDismiss(
    scope: BatchDismissScope,
    overflowTriggerEl: HTMLElement | null,
  ): Promise<void> {
    if (batchInFlight || batchUndoInFlight > 0) return;
    const filterKeyAtStart = currentFilterKey;
    const previewController = new AbortController();
    batchInFlight = true;
    batchRequestBusy = true;
    batchPreviewController = previewController;
    let shouldRestoreFocus = false;

    try {
      const preview = await endpoints.items.dismissBatch(
        buildBatchDismissPreviewPayload(scope),
        previewController.signal,
      );
      if (batchPreviewController === previewController) {
        batchPreviewController = null;
      }
      batchRequestBusy = false;
      if (streamFetch.destroyed || currentFilterKey !== filterKeyAtStart) return;

      if (preview.archived_count === 0 || preview.archived_ids.length === 0) {
        toast.show(formatEmptyBatchDismissToast(scope, preview));
        shouldRestoreFocus = true;
        return;
      }

      const confirmOpts = buildBatchDismissConfirmOptions(scope, preview);
      const confirmed = await confirmDialog.ask({
        ...confirmOpts,
        triggerEl: overflowTriggerEl,
        fallbackFocusEl: streamHeadingEl,
      });
      if (!confirmed || streamFetch.destroyed || currentFilterKey !== filterKeyAtStart) return;

      batchRequestBusy = true;
      const res = await endpoints.items.dismissBatch(
        buildBatchDismissCommitPayload(scope, preview.archived_ids),
      );

      if (streamFetch.destroyed) {
        void refresh.syncUnread();
        refresh.invalidateData();
      } else {
        pager.clearExcluded();
        await Promise.all([loadStream(), loadHomeWidgets(), loadFeedsAndTags()]);
        shouldRestoreFocus = true;
      }

      if (res.archived_count === 0) {
        if (!streamFetch.destroyed) {
          toast.show(formatEmptyBatchDismissToast(scope, res));
        }
        return;
      }

      const archivedIds = res.archived_ids;
      const remainingCount = preview.remaining_count;
      toast.show(formatBatchDismissedToast(res.archived_count, remainingCount), {
        durationMs: BATCH_DISMISS_UNDO_DURATION_MS,
        onUndo:
          archivedIds.length > 0
            ? async () => {
                const mountedAtStart = !streamFetch.destroyed;
                if (mountedAtStart) {
                  batchUndoInFlight += 1;
                }
                try {
                  const restored = await endpoints.items.restoreBatch({
                    item_ids: archivedIds,
                  });
                  if (!streamFetch.destroyed) {
                    pager.clearExcluded();
                    await Promise.all([loadStream(), loadHomeWidgets(), loadFeedsAndTags()]);
                  } else {
                    void refresh.syncUnread();
                    refresh.invalidateData();
                  }
                  toast.show(formatBatchRestoredToast(restored.restored_count));
                } finally {
                  if (mountedAtStart) {
                    batchUndoInFlight = Math.max(0, batchUndoInFlight - 1);
                  }
                }
              }
            : undefined,
      });
    } catch (err) {
      if (isAbortError(err)) return;
      if (!streamFetch.destroyed) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to dismiss items.', {
          isError: true,
        });
        if (currentFilterKey === filterKeyAtStart) {
          shouldRestoreFocus = true;
        }
      }
    } finally {
      if (batchPreviewController === previewController) {
        batchPreviewController = null;
      }
      batchRequestBusy = false;
      batchInFlight = false;
      if (shouldRestoreFocus && !streamFetch.destroyed && currentFilterKey === filterKeyAtStart) {
        void restoreFocusAfterBatch(overflowTriggerEl);
      }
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
      if (streamFetch.destroyed) {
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
      if (!streamFetch.destroyed) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to update feed setting.', {
          isError: true,
        });
      }
    } finally {
      if (!streamFetch.destroyed) {
        feedInboxBusy = false;
      }
    }
  }

  function announceBackfill(message: string): void {
    backfillAnnouncement = '';
    queueMicrotask(() => {
      if (!streamFetch.destroyed) {
        backfillAnnouncement = message;
      }
    });
  }

  async function handleBackfillYouTube(
    feed: Feed,
    options: { silent?: boolean } = {},
  ): Promise<void> {
    const existingCursor = ytBackfill.cursorFor(feed.id, {
      url: feed.url,
      includeShorts: Boolean(feed.include_shorts),
    });
    const maxPages = existingCursor?.continuation
      ? DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES
      : computeInitialBackfillMaxPages(Math.max(items.length, feed.entry_count ?? 0));
    await ytBackfill.backfill(feed.id, {
      silent: options.silent,
      maxPages,
      feedUrl: feed.url,
      includeShorts: Boolean(feed.include_shorts),
      onSuccess: async (response, addedToFeed) => {
        if (addedToFeed <= 0) return;
        if (streamFetch.destroyed) {
          const unreadDelta = computeBackfillUnreadDelta(feed, response.inserted);
          if (unreadDelta > 0) {
            refresh.adjustUnread(unreadDelta);
          }
          refresh.invalidateData();
          return;
        }
        const viewingBackfilledStream =
          feedParam === feed.id &&
          !hasNarrowingFilters &&
          (statusParam === 'new' || statusParam === 'all');
        if (viewingBackfilledStream) {
          const filterKeyAtStart = currentFilterKey;
          const visibleBefore = visibleStreamItems.length;
          const batchOldest =
            response.oldest_published_at ??
            (!response.has_more ? (existingCursor?.oldestPublishedAt ?? null) : null);
          const tailItem = items[items.length - 1];
          const tailTimestamp = tailItem?.published_at ?? tailItem?.created_at ?? null;
          const batchOldestMs = batchOldest ? Date.parse(batchOldest) : Number.NaN;
          const tailMs = tailTimestamp ? Date.parse(tailTimestamp) : Number.NaN;
          const canAppendAtTail =
            Number.isFinite(batchOldestMs) && (!Number.isFinite(tailMs) || batchOldestMs <= tailMs);
          let usedTailAppend = false;
          const refreshStreamAfterBackfill = async (): Promise<void> => {
            if (canAppendAtTail && !streamLoading && !pager.loadingMore && items.length >= PER_PAGE) {
              const appendResult = await loadMoreStream({ manual: true });
              if (appendResult.completed && appendResult.freshCount > 0) {
                usedTailAppend = true;
                return;
              }
            }
            // Reload the loaded window for playlists (null oldest_published_at), fewer than
            // one page loaded, or when backfilled entries sort ahead of the current tail.
            await loadStream({ preserveSelection: true, preserveLoadedWindow: true });
          };
          await Promise.all([
            refreshStreamAfterBackfill(),
            loadHomeWidgets(),
            loadFeedsAndTags(),
          ]);
          if (streamFetch.destroyed || currentFilterKey !== filterKeyAtStart) return;
          const visibleAdded = Math.max(0, visibleStreamItems.length - visibleBefore);
          if (options.silent && visibleAdded > 0 && !usedTailAppend) {
            announceBackfill(`Loaded ${visibleAdded} older video${visibleAdded === 1 ? '' : 's'}.`);
          }
          if (visibleAdded === 0 && !hasMore) {
            ytBackfill.markAutoPaused(feed.id);
            if (!options.silent && response.inserted === 0 && (response.linked ?? 0) > 0 && statusParam === 'new') {
              return {
                toastMessage: formatBackfillToast(response, {
                  visibleAdded: 0,
                  status: statusParam,
                }),
              };
            }
          }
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

    pager.markExcluded(id);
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
    if (action === 'restore' || (removed?.linked_count ?? 0) > 0) {
      void loadFeedsAndTags();
      if ((removed?.linked_count ?? 0) > 0) {
        void refresh.syncUnread();
      }
    }
  }

  function handleStreamItemRestored(): void {
    pager.clearExcluded();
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
              variant="in-progress"
              titleHtml={homeData.title_html[row.item.id]}
              titlePlain={homeData.title_plain[row.item.id]}
              faviconCandidates={homeData.favicon_candidates[row.item.id] ?? []}
              feedThumbnailUrl={row.item.feed_id ? (feedThumbnailById[row.item.feed_id] ?? null) : null}
              feedType={row.item.feed_id ? (feedTypeById[row.item.feed_id] ?? null) : null}
              {tagIdByLowerName}
              returnTo={router.fullPath}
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
              isSubscribedFeed={subscribedFeedIds.has(row.entry.id)}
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
        <h2 bind:this={streamHeadingEl} tabindex="-1">
          {#if activeFeed && activeFeedExternalLink}
            <a
              class="stream-heading-link"
              href={activeFeedExternalLink.href}
              target="_blank"
              rel="noopener noreferrer"
            >
              {viewTitle}<span class="stream-heading-ext-mark" aria-hidden="true">↗</span><span class="sr-only"> ({activeFeedExternalLink.srAction} in new tab)</span>
            </a>
          {:else}
            {viewTitle}
          {/if}
        </h2>
        <span class="list-count-badge">{streamCountBadge}</span>
        {#if activeFeed && !activeFeed.show_in_inbox}
          <span class="badge badge-dismissed">Hidden from inbox</span>
        {/if}
      </div>

      <div class="inbox-toolbar-actions">
        {#if canSwitchView}
          <ViewModeControls
            mode={viewMode.mode}
            showLabels={viewMode.showLabels}
            columns={viewMode.effectiveColumns}
            maxColumns={viewMode.maxColumns}
            onModeChange={viewMode.setMode}
            onShowLabelsChange={viewMode.setShowLabels}
            onColumnsChange={viewMode.setColumns}
            ariaLabel="Stream view mode"
          />
        {/if}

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
          <InboxOverflowMenu
            {hasNarrowingFilters}
            shownNewCount={shownNewIds.length}
            feedId={feedParam || null}
            resetKey={currentFilterKey}
            busy={overflowBusy}
            onDismissShown={(triggerEl) =>
              void handleBatchDismiss({ kind: 'shown', itemIds: [...shownNewIds] }, triggerEl)}
            onDismissOlderThan={(days, triggerEl) =>
              void handleBatchDismiss(
                feedParam
                  ? {
                      kind: 'feed',
                      feedId: feedParam,
                      feedLabel: activeFeed ? displayFeedLabel(activeFeed) : 'this feed',
                      olderThanDays: days,
                    }
                  : { kind: 'inbox', olderThanDays: days },
                triggerEl,
              )}
            onDismissAll={(triggerEl) =>
              void handleBatchDismiss(
                feedParam
                  ? {
                      kind: 'feed',
                      feedId: feedParam,
                      feedLabel: activeFeed ? displayFeedLabel(activeFeed) : 'this feed',
                      olderThanDays: null,
                    }
                  : { kind: 'inbox', olderThanDays: null },
                triggerEl,
              )}
          />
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
          <LoadMoreFooter
            variant="empty"
            {hasMore}
            loading={streamLoading}
            loadingMore={pager.loadingMore}
            failed={pager.failed}
            canAutoLoad={canAutoLoadMore}
            reobserveKey={pager.consecutiveZeroFresh}
            rootMargin="360px 0px"
            footerClass="inbox-empty-load-more"
            idleLabel="Load next batch"
            loadingLabel="Loading more…"
            emptyClearedText="All shown items are cleared."
            emptyErrorText="Unable to load more items."
            onAutoLoad={() => void loadMoreStream()}
            onManualLoad={() => void loadMoreStream({ manual: true })}
          />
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
      {:else if viewMode.mode === 'list'}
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
                feedType={activeFeed?.feed_type ?? (item.feed_id ? (feedTypeById[item.feed_id] ?? null) : null)}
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
      {:else}
        <StreamVisualGrid
          items={visibleStreamItems}
          scopeKey={viewMode.scopeKey}
          showLabels={viewMode.showLabels}
          columns={viewMode.effectiveCustomColumns}
          tileDensity={viewMode.tileDensity}
          onGridLayout={viewMode.recordGridLayout}
          aspect={streamAspect}
          singleFeedMode={Boolean(activeFeed)}
          activeFeedType={activeFeed?.feed_type ?? null}
          selectedId={visibleStreamItems[selectedIdx]?.id ?? null}
          titleHtml={streamTitleHtml}
          titlePlain={streamTitlePlain}
          faviconCandidates={streamFaviconCandidates}
          {feedThumbnailById}
          {feedTypeById}
          returnTo={router.fullPath}
          onStarChanged={handleStreamStarChanged}
          onQueueChanged={handleStreamQueueChanged}
          onTriageRemoved={handleStreamItemRemoved}
          onTriageRestored={handleStreamItemRestored}
        />
      {/if}

      {#if !waitingInitialPaint && !streamLoading && hasMore && visibleStreamItems.length > 0}
        <LoadMoreFooter
          {hasMore}
          loading={streamLoading}
          loadingMore={pager.loadingMore}
          failed={pager.failed}
          canAutoLoad={canAutoLoadMore}
          reobserveKey={pager.consecutiveZeroFresh}
          rootMargin="360px 0px"
          footerClass="inbox-load-more-footer"
          buttonClass="inbox-load-more-btn"
          idleLabel="Load more"
          loadingLabel="Loading more…"
          retryLabel="Retry loading more"
          onAutoLoad={() => void loadMoreStream()}
          onManualLoad={() => void loadMoreStream({ manual: true })}
        />
      {/if}

      <p class="sr-only" role="status" aria-live="polite">{pager.statusAnnouncement}</p>
      <p class="sr-only" role="status" aria-live="polite">{backfillAnnouncement}</p>
    </div>

    {#if activeFeed?.feed_type === 'youtube' && !waitingInitialPaint && !hasMore && !hasNarrowingFilters && (statusParam === 'new' || statusParam === 'all') && (!streamLoading || activeBackfillBusy)}
      {@const youtubeFeed = activeFeed}
      {@const isAutoPausedScan = (activeBackfillCursor?.consecutiveZeroInserts ?? 0) >= 1 && activeBackfillCursor?.hasMore !== false}
      <div
        class="inbox-backfill-footer"
        use:observeIntersection={{
          enabled: canAutoBackfill,
          rootMargin: '240px 0px',
          reobserveKey: `${youtubeFeed.id}:${items.length}:${activeBackfillCursor?.continuation ?? ''}`,
          onIntersect: () => void handleBackfillYouTube(youtubeFeed, { silent: true }),
        }}
      >
        {#if activeBackfillCursor?.loadedOnce && !activeBackfillCursor.hasMore}
          <p class="inbox-backfill-note" role="status">All available videos loaded</p>
        {:else}
          <button
            type="button"
            class="btn btn-ghost inbox-backfill-btn"
            aria-disabled={activeBackfillBusy || streamLoading || pager.loadingMore}
            aria-busy={activeBackfillBusy}
            onclick={() => {
              if (activeBackfillBusy || streamLoading || pager.loadingMore) return;
              void handleBackfillYouTube(youtubeFeed);
            }}
          >
            {#if activeBackfillBusy}
              Loading older videos…
            {:else if activeBackfillCursor?.failed}
              Retry loading older videos
            {:else if isAutoPausedScan}
              Continue scanning older videos
            {:else}
              Load older videos
            {/if}
          </button>
          {#if isAutoPausedScan && !activeBackfillBusy}
            <p class="inbox-backfill-note" role="status">Skipped already-loaded pages</p>
          {/if}
        {/if}
      </div>
    {/if}
  </section>

  {#if homeData}
    <HomeRail
      data={homeData}
      {feedThumbnailById}
      {feedTypeById}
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

  .inbox-backfill-footer {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 0.35rem;
    margin: 1.35rem 0 0.5rem;
  }

  .inbox-backfill-note {
    margin: 0;
    font-size: 0.84rem;
    color: var(--ink-faint);
  }

  @media (pointer: coarse) {
    .inbox-backfill-btn {
      min-height: 44px;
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
