<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { Board, BoardItemView } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    clampExcerpt,
    formatRelativeAge,
    safeHttpHref,
  } from '../lib/utils/format';
  import {
    advancePaginationState,
    computeNextInboxPage,
    mergeAppendItems,
    observeIntersection,
    shouldAutoLoadMore,
  } from '../lib/utils/infiniteScroll';
  import { handleListKeyDown } from '../lib/utils/listNav';
  import { createRouteFetch } from '../lib/utils/routeFetch.svelte';
  import { isVideoItem, removeItemFromQueue } from '../lib/utils/video';
  import Icons from '../components/Icons.svelte';
  import BoardAddForm, { QUICK_HN_BOARDS } from '../components/boards/BoardAddForm.svelte';
  import BoardSettingsPopover from '../components/boards/BoardSettingsPopover.svelte';
  import BoardStoryRow from '../components/boards/BoardStoryRow.svelte';
  import BoardsSidebar from '../components/boards/BoardsSidebar.svelte';

  interface Props {
    boardId: string | null;
  }

  let { boardId }: Props = $props();

  const boardsFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load boards.',
  });
  const loadMoreFetch = createRouteFetch({
    fallbackError: 'Unable to load more stories.',
  });

  let boards = $state<Board[]>([]);
  let boardTitlePlain = $state<Record<string, string>>({});
  let selectedBoard = $state<Board | null>(null);
  let items = $state<BoardItemView[]>([]);
  let storyTitlePlain = $state<Record<string, string>>({});
  let storyFavicons = $state<Record<string, string[]>>({});

  function displayBoardTitle(b: Board): string {
    return boardTitlePlain[b.id] ?? b.title;
  }
  let hiddenIds = $state<Set<string>>(new Set());
  let liveIds = $state<Set<string>>(new Set());
  let busyStoryIds = $state<Set<string>>(new Set());
  let minNextBufferedPage = $state(1);
  let hasMoreBuffered = $state(false);
  let hasMoreLive = $state(false);
  let nextLiveOffset = $state<number | null>(null);
  let loading = $derived(boardsFetch.loading);
  let loadingMore = $derived(loadMoreFetch.loading);
  let loadMoreFailed = $state(false);
  let consecutiveZeroFresh = $state(0);
  let boardStatusAnnouncement = $state('');
  let errorMsg = $derived(boardsFetch.error);

  let searchQuery = $state('');
  let selectedIdx = $state(-1);
  let addBusy = $state(false);

  let pendingBackfills = 0;
  let loadMoreEpoch = 0;
  let boardEpoch = 0;
  let dismissQueue: Promise<void> = Promise.resolve();
  let locallyRestoredIds = new Set<string>();

  let viewMode = $derived<'active' | 'dismissed'>(
    router.route.query.get('view') === 'dismissed' ? 'dismissed' : 'active',
  );
  let queryBoardId = $derived(router.route.query.get('board'));
  let urlQParam = $derived(router.route.query.get('q') ?? '');
  let effectiveBoardId = $derived(boardId ?? queryBoardId ?? boards[0]?.id ?? null);

  let visibleItems = $derived.by(() => {
    const q = searchQuery.trim().toLowerCase();
    return items.filter((item) => {
      if (hiddenIds.has(item.external_id)) return false;
      if (!q) return true;
      return `${item.title} ${storyTitlePlain[item.external_id] ?? ''} ${item.domain ?? ''} ${item.author ?? ''} ${item.linked_feed_title ?? ''}`
        .toLowerCase()
        .includes(q);
    });
  });

  let activeCount = $derived(selectedBoard ? Math.max(0, selectedBoard.visible_count) : 0);
  let dismissedCount = $derived(
    selectedBoard ? Math.max(0, selectedBoard.item_count - selectedBoard.visible_count) : 0,
  );
  let hasMoreStories = $derived(hasMoreBuffered || (viewMode === 'active' && hasMoreLive));
  let canAutoLoadMore = $derived(
    shouldAutoLoadMore({
      hasMore: hasMoreStories,
      loading,
      loadingMore,
      failed: loadMoreFailed,
      consecutiveZeroFresh,
      disabled: !selectedBoard || Boolean(searchQuery.trim()),
    }),
  );

  function storyReaderHref(story: BoardItemView, bId: string): string {
    const returnTo = encodeURIComponent(router.fullPath);
    if (story.linked_entry_id && story.linked_feed_id) {
      return `/reader/${encodeURIComponent(story.linked_entry_id)}?return_to=${returnTo}`;
    }
    return `/boards/${encodeURIComponent(bId)}/read/${encodeURIComponent(story.external_id)}?return_to=${returnTo}`;
  }

  function markFeedBackedStorySeen(story: BoardItemView, bId: string): void {
    if (!story.linked_entry_id || !story.linked_feed_id || story.is_seen) return;
    const nowIso = new Date().toISOString();
    items = items.map((i) =>
      i.external_id === story.external_id ? { ...i, is_seen: true, seen_at: nowIso } : i,
    );
    void endpoints.boards.markSeen(bId, story.external_id).catch(() => {});
  }

  function sourceBadgeLabel(b: Board): string {
    switch (b.source_key) {
      case 'top':
        return 'Hacker News · Front Page';
      case 'best':
        return 'Hacker News · Best';
      case 'ask':
        return 'Hacker News · Ask HN';
      case 'show':
        return 'Hacker News · Show HN';
      case 'new':
        return 'Hacker News · Newest';
      default:
        return `Hacker News · ${b.source_key}`;
    }
  }

  function updateBoardCounts(bId: string, visible: number, dismissed: number): void {
    const itemCount = visible + dismissed;
    boards = boards.map((b) =>
      b.id === bId ? { ...b, visible_count: visible, item_count: itemCount } : b,
    );
    if (selectedBoard && selectedBoard.id === bId) {
      selectedBoard = { ...selectedBoard, visible_count: visible, item_count: itemCount };
    }
  }

  function syncSearchToUrl(): void {
    const sp = new URLSearchParams(router.route.query);
    const trimmed = searchQuery.trim();
    if (trimmed) {
      sp.set('q', trimmed);
    } else {
      sp.delete('q');
    }
    router.replaceSearch(sp);
  }

  async function loadBoardsAndItems(): Promise<void> {
    loadMoreFetch.reset();
    loadMoreFailed = false;
    minNextBufferedPage = 1;
    consecutiveZeroFresh = 0;
    boardStatusAnnouncement = '';
    locallyRestoredIds.clear();
    hiddenIds = new Set();
    liveIds = new Set();
    busyStoryIds = new Set();
    pendingBackfills = 0;
    dismissQueue = Promise.resolve();
    loadMoreEpoch += 1;
    boardEpoch += 1;

    await boardsFetch.run(
      async (signal) => {
        const listRes = await endpoints.boards.list(signal);
        if (signal.aborted) return null;
        boards = listRes.boards;
        boardTitlePlain = listRes.title_plain ?? {};
        if (boards.length === 0) {
          selectedBoard = null;
          items = [];
          router.setTitle('Boards');
          return null;
        }
        const targetId = boardId ?? queryBoardId ?? boards[0]!.id;
        const found = boards.find((b) => b.id === targetId) ?? boards[0]!;
        selectedBoard = found;
        router.setTitle(displayBoardTitle(found));

        const urlQ = urlQParam;
        searchQuery = urlQ;

        return endpoints.boards.items(
          found.id,
          viewMode === 'dismissed'
            ? {
                page: 1,
                per_page: urlQ ? 90 : 30,
                dismissed_only: true,
              }
            : {
                page: 1,
                per_page: urlQ ? 90 : 30,
                include_dismissed: false,
              },
          signal,
        );
      },
      {
        onSuccess: (pageRes) => {
          if (!pageRes) return;
          selectedBoard = pageRes.board;
          boards = boards.map((b) => (b.id === pageRes.board.id ? pageRes.board : b));
          boardTitlePlain = { ...boardTitlePlain, [pageRes.board.id]: pageRes.board_title_plain };
          router.setTitle(pageRes.board_title_plain);
          items =
            viewMode === 'dismissed'
              ? pageRes.items.filter((i) => i.is_dismissed)
              : pageRes.items.filter((i) => !i.is_dismissed);
          storyTitlePlain = pageRes.title_plain ?? {};
          storyFavicons = pageRes.favicon_candidates ?? {};
          liveIds = pageRes.is_live_page
            ? new Set(items.map((i) => i.external_id))
            : new Set();
          hasMoreBuffered = pageRes.has_more_buffered;
          hasMoreLive = pageRes.has_more_live;
          nextLiveOffset = pageRes.next_live_offset;
          selectedIdx = -1;
        },
      },
    );
  }

  $effect(() => {
    const nextQ = urlQParam;
    if (untrack(() => searchQuery).trim() !== nextQ) {
      searchQuery = nextQ;
    }
  });

  $effect(() => {
    if (selectedIdx >= visibleItems.length) {
      selectedIdx = visibleItems.length - 1;
    }
  });

  $effect(() => {
    void boardId;
    void queryBoardId;
    void viewMode;
    void refresh.dataRevision;
    untrack(() => {
      void loadBoardsAndItems();
    });
    return () => boardsFetch.abort();
  });

  onMount(() => {
    const unsub = refresh.onRefreshComplete(() => {
      void loadBoardsAndItems();
    });
    const onKeyDown = (e: KeyboardEvent) => {
      handleListKeyDown(e, {
        items: visibleItems,
        selectedIdx,
        modalOpen: modals.anyOpen,
        setSelectedIdx: (idx) => {
          selectedIdx = idx;
        },
        scrollIntoView: (story) => {
          document
            .querySelector(`li.board-row[data-external-id="${CSS.escape(story.external_id)}"]`)
            ?.scrollIntoView({ block: 'nearest' });
        },
        onOpen: (story) => {
          if (!selectedBoard) return;
          markFeedBackedStorySeen(story, selectedBoard.id);
          router.navigate(storyReaderHref(story, selectedBoard.id));
        },
        onDiscussion: (story) => {
          const discHref = safeHttpHref(story.discussion_url);
          if (!discHref) return false;
          window.open(discHref, '_blank', 'noopener,noreferrer');
          return true;
        },
        onDismissOrRestore: (story) => {
          if (viewMode === 'dismissed') {
            void handleRestore(story);
          } else {
            void handleDismiss(story);
          }
        },
        onStar: (story) => {
          void handleStar(story);
        },
        onQueue: (story) => {
          void handleQueue(story);
        },
      });
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      unsub();
      window.removeEventListener('keydown', onKeyDown);
    };
  });

  async function handleQuickAdd(section: string, title?: string): Promise<boolean> {
    if (addBusy) return false;
    addBusy = true;
    try {
      const created = await endpoints.boards.create({
        adapter_type: 'hacker_news',
        section,
        title: title?.trim() || undefined,
      });
      toast.show(`Added board '${created.title}'`);
      router.navigate(`/boards/${encodeURIComponent(created.id)}`);
      return true;
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to add board.', { isError: true });
      return false;
    } finally {
      addBusy = false;
    }
  }

  async function handleRefreshBoard(): Promise<void> {
    if (!selectedBoard) return;
    try {
      await endpoints.boards.refresh(selectedBoard.id, { background: true });
      refresh.startPolling();
      toast.show(`Refreshing '${displayBoardTitle(selectedBoard)}'…`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to refresh board.', {
        isError: true,
      });
    }
  }

  async function handleBoardUpdated(
    updated: Board,
    opts?: { reload?: boolean },
  ): Promise<void> {
    selectedBoard = updated;
    boards = boards.map((b) => (b.id === updated.id ? updated : b));
    if (opts?.reload) {
      await loadBoardsAndItems();
    }
  }

  async function handleBoardDeleted(deletedId: string): Promise<void> {
    const remaining = boards.filter((b) => b.id !== deletedId);
    if (remaining[0]) {
      router.navigate(`/boards/${encodeURIComponent(remaining[0].id)}`);
    } else {
      router.navigate('/boards');
      await loadBoardsAndItems();
    }
  }

  async function handleDismiss(story: BoardItemView): Promise<void> {
    if (!selectedBoard) return;
    const bId = selectedBoard.id;
    const extId = story.external_id;
    const expectedEpoch = boardEpoch;
    if (hiddenIds.has(extId)) return;

    const isLiveStory = liveIds.has(extId);

    // Optimistically hide immediately and serialize dismiss requests per board so backfills,
    // sidebar counts, and undo toasts always settle in click order.
    const nextHidden = new Set(hiddenIds);
    nextHidden.add(extId);
    hiddenIds = nextHidden;

    const epochAtDismiss = loadMoreEpoch;
    if (!isLiveStory) {
      pendingBackfills += 1;
    }

    const runDismiss = async (): Promise<void> => {
      let backfilledExtId: string | null = null;
      try {
        if (boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
          return;
        }
        const remainingBuffered = items.filter(
          (i) => !liveIds.has(i.external_id) && !hiddenIds.has(i.external_id),
        ).length;
        const backfillOffset = isLiveStory
          ? null
          : remainingBuffered + Math.max(0, pendingBackfills - 1);
        const res = await endpoints.boards.dismissView(
          bId,
          extId,
          backfillOffset !== null
            ? { backfill_offset: backfillOffset, url: story.url }
            : { url: story.url },
        );
        updateBoardCounts(bId, res.visible_count, res.dismissed_count);
        if (boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
          return;
        }
        const rep = res.outcome.replacement_item;
        if (rep && !items.some((i) => i.external_id === rep.external_id)) {
          backfilledExtId = rep.external_id;
          if (res.replacement_title_plain) {
            storyTitlePlain = { ...storyTitlePlain, [rep.external_id]: res.replacement_title_plain };
          }
          if (res.replacement_favicon_candidates) {
            storyFavicons = {
              ...storyFavicons,
              [rep.external_id]: res.replacement_favicon_candidates,
            };
          }
          // Insert replacement before any live rows.
          const firstLiveIdx = items.findIndex((i) => liveIds.has(i.external_id));
          if (firstLiveIdx === -1) {
            items = [...items, rep];
          } else {
            items = [...items.slice(0, firstLiveIdx), rep, ...items.slice(firstLiveIdx)];
          }
        }
      } catch (err) {
        if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
          const revert = new Set(hiddenIds);
          revert.delete(extId);
          hiddenIds = revert;
        }
        toast.show(err instanceof ApiError ? err.message : 'Unable to dismiss story.', {
          isError: true,
        });
        return;
      } finally {
        if (!isLiveStory && boardEpoch === expectedEpoch) {
          pendingBackfills = Math.max(0, pendingBackfills - 1);
        }
      }

      const shortTitle = clampExcerpt(storyTitlePlain[extId] ?? story.title, 48);
      toast.show(`Dismissed '${shortTitle}'`, {
        onUndo: async () => {
          const runUndo = async (): Promise<void> => {
            try {
              const res = await endpoints.boards.undismissView(bId, extId, { url: story.url });
              updateBoardCounts(bId, res.visible_count, res.dismissed_count);
              if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
                const restored = new Set(hiddenIds);
                restored.delete(extId);
                hiddenIds = restored;
                if (backfilledExtId && loadMoreEpoch === epochAtDismiss) {
                  items = items.filter((i) => i.external_id !== backfilledExtId);
                }
              }
            } catch {
              toast.show('Could not restore story.', { isError: true });
            }
          };
          const nextUndo = dismissQueue.then(runUndo, runUndo);
          dismissQueue = nextUndo;
          await nextUndo;
        },
      });
    };

    const next = dismissQueue.then(runDismiss, runDismiss);
    dismissQueue = next;
    await next;
  }

  async function handleRestore(story: BoardItemView): Promise<void> {
    if (!selectedBoard) return;
    const bId = selectedBoard.id;
    const expectedEpoch = boardEpoch;
    try {
      const res = await endpoints.boards.undismissView(bId, story.external_id, { url: story.url });
      updateBoardCounts(bId, res.visible_count, res.dismissed_count);
      if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
        locallyRestoredIds.add(story.external_id);
        minNextBufferedPage = 1;
        items = items.filter((i) => i.external_id !== story.external_id);
      }
      toast.show('Restored to board');
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to restore story.', {
        isError: true,
      });
    }
  }

  async function handleStar(story: BoardItemView): Promise<void> {
    if (!selectedBoard) return;
    const bId = selectedBoard.id;
    const extId = story.external_id;
    if (busyStoryIds.has(extId)) return;
    const expectedEpoch = boardEpoch;
    const prev = story.is_favorite;
    const next = !prev;
    busyStoryIds = new Set([...busyStoryIds, extId]);
    items = items.map((i) => (i.external_id === extId ? { ...i, is_favorite: next } : i));
    try {
      if (story.linked_entry_id) {
        await endpoints.items.update(story.linked_entry_id, { is_favorite: next });
      } else {
        const res = await endpoints.boards.promoteView(bId, extId, { action: 'star' });
        if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
          if (res.board_item_title_plain) {
            storyTitlePlain = { ...storyTitlePlain, [extId]: res.board_item_title_plain };
          }
          if (res.board_item_favicon_candidates) {
            storyFavicons = { ...storyFavicons, [extId]: res.board_item_favicon_candidates };
          }
          items = items.map((i) =>
            i.external_id === extId
              ? {
                  ...(res.result.board_item ?? i),
                  linked_entry_id: res.result.entry_id,
                  is_favorite: true,
                }
              : i,
          );
        }
      }
    } catch (err) {
      if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
        items = items.map((i) => (i.external_id === extId ? { ...i, is_favorite: prev } : i));
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', { isError: true });
    } finally {
      if (boardEpoch === expectedEpoch) {
        const nextBusy = new Set(busyStoryIds);
        nextBusy.delete(extId);
        busyStoryIds = nextBusy;
      }
    }
  }

  async function handleQueue(story: BoardItemView): Promise<void> {
    if (!selectedBoard) return;
    const bId = selectedBoard.id;
    const extId = story.external_id;
    if (busyStoryIds.has(extId)) return;
    const expectedEpoch = boardEpoch;
    const prev = story.in_want_to_read;
    const next = !prev;
    busyStoryIds = new Set([...busyStoryIds, extId]);
    items = items.map((i) => (i.external_id === extId ? { ...i, in_want_to_read: next } : i));
    try {
      const shortTitle = clampExcerpt(storyTitlePlain[extId] ?? story.title, 48);
      if (!next && story.linked_entry_id) {
        await removeItemFromQueue(story.linked_entry_id, { url: story.url });
        toast.show(`Removed '${shortTitle}' from Queue`, {
          onUndo: async () => {
            await endpoints.boards.promoteView(bId, extId, { action: 'queue' });
            if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
              items = items.map((i) =>
                i.external_id === extId ? { ...i, in_want_to_read: true } : i,
              );
            }
          },
        });
      } else {
        const res = await endpoints.boards.promoteView(bId, extId, { action: 'queue' });
        const entryId = res.result.entry_id;
        const promotedItem = res.result.item;
        if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
          if (res.board_item_title_plain) {
            storyTitlePlain = { ...storyTitlePlain, [extId]: res.board_item_title_plain };
          }
          if (res.board_item_favicon_candidates) {
            storyFavicons = { ...storyFavicons, [extId]: res.board_item_favicon_candidates };
          }
          items = items.map((i) =>
            i.external_id === extId
              ? {
                  ...(res.result.board_item ?? i),
                  linked_entry_id: entryId,
                  in_want_to_read: true,
                }
              : i,
          );
        }
        const isVideo = isVideoItem(promotedItem) || isVideoItem({ url: story.url });
        toast.show(
          isVideo ? `Added '${shortTitle}' to Video Queue` : `Added '${shortTitle}' to Queue`,
          {
          onUndo: async () => {
            await removeItemFromQueue(entryId, promotedItem ?? { url: story.url });
            if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
              items = items.map((i) =>
                i.external_id === extId ? { ...i, in_want_to_read: false } : i,
              );
            }
          },
        });
      }
    } catch (err) {
      if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
        items = items.map((i) => (i.external_id === extId ? { ...i, in_want_to_read: prev } : i));
      }
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', {
        isError: true,
      });
    } finally {
      if (boardEpoch === expectedEpoch) {
        const nextBusy = new Set(busyStoryIds);
        nextBusy.delete(extId);
        busyStoryIds = nextBusy;
      }
    }
  }

  async function handleLoadMore(options: { manual?: boolean } = {}): Promise<void> {
    if (!selectedBoard || loading || loadingMore) return;
    const isDismissedView = viewMode === 'dismissed';
    if (isDismissedView && !hasMoreBuffered) return;
    if (!isDismissedView && !hasMoreBuffered && !hasMoreLive) return;
    if (options.manual) {
      loadMoreFailed = false;
      consecutiveZeroFresh = 0;
    }
    const bId = selectedBoard.id;
    const expectedEpoch = boardEpoch;
    loadMoreEpoch += 1;

    let requestedBufferedPage = 1;
    let useBuffered = false;
    let fellThroughToLive = false;

    await loadMoreFetch.run(
      async (signal) => {
        // Wait for queued buffered dismiss/backfill operations to settle so pagination offsets match the DB.
        if (!isDismissedView && hasMoreBuffered) {
          await dismissQueue;
          if (signal.aborted || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
            return null;
          }
          if (!hasMoreBuffered && !hasMoreLive) {
            return null;
          }
        }

        useBuffered = hasMoreBuffered;
        const bufferedCount = items.filter(
          (i) => !liveIds.has(i.external_id) && !hiddenIds.has(i.external_id),
        ).length;
        requestedBufferedPage = useBuffered
          ? computeNextInboxPage({
              loadedCount: bufferedCount,
              perPage: 30,
              minNextPage: minNextBufferedPage,
            })
          : 1;

        let pageRes = await endpoints.boards.items(
          bId,
          useBuffered
            ? isDismissedView
              ? { page: requestedBufferedPage, per_page: 30, dismissed_only: true }
              : { page: requestedBufferedPage, per_page: 30, include_dismissed: false }
            : {
                live_more: true,
                live_offset: nextLiveOffset ?? items.length,
                per_page: 30,
              },
          signal,
        );
        if (signal.aborted || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
          return null;
        }
        // Fall through buffered -> live if buffered page was empty
        if (!isDismissedView && useBuffered && pageRes.items.length === 0 && pageRes.has_more_live) {
          fellThroughToLive = true;
          pageRes = await endpoints.boards.items(
            bId,
            {
              live_more: true,
              live_offset: pageRes.next_live_offset ?? items.length,
              per_page: 30,
            },
            signal,
          );
          if (signal.aborted || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
            return null;
          }
        }
        return pageRes;
      },
      {
        onSuccess: (pageRes) => {
          if (!pageRes || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) return;
          const excluded = isDismissedView ? locallyRestoredIds : hiddenIds;
          const merged = mergeAppendItems(items, pageRes.items, (i) => i.external_id, excluded);
          items = merged.items;
          if (pageRes.title_plain) {
            storyTitlePlain = { ...storyTitlePlain, ...pageRes.title_plain };
          }
          if (pageRes.favicon_candidates) {
            storyFavicons = { ...storyFavicons, ...pageRes.favicon_candidates };
          }
          if (pageRes.is_live_page) {
            const nextLive = new Set(liveIds);
            for (const item of merged.fresh) nextLive.add(item.external_id);
            liveIds = nextLive;
          }
          hasMoreBuffered = pageRes.has_more_buffered;
          hasMoreLive = pageRes.has_more_live;
          nextLiveOffset = pageRes.next_live_offset;
          loadMoreFailed = false;
          const stillHasMore =
            pageRes.has_more_buffered || (!isDismissedView && pageRes.has_more_live);
          const nextPageState = advancePaginationState({
            freshCount: merged.fresh.length,
            hasMore: stillHasMore,
            requestedPage: requestedBufferedPage,
            minNextPage: minNextBufferedPage,
            consecutiveZeroFresh,
            advanceMinNextPage:
              useBuffered &&
              !fellThroughToLive &&
              (merged.fresh.length > 0 || pageRes.has_more_buffered),
          });
          minNextBufferedPage = nextPageState.minNextPage;
          consecutiveZeroFresh = nextPageState.consecutiveZeroFresh;
          if (merged.fresh.length > 0) {
            boardStatusAnnouncement = stillHasMore
              ? `Loaded ${merged.fresh.length} more stor${merged.fresh.length === 1 ? 'y' : 'ies'}.`
              : `Loaded ${merged.fresh.length} more stor${merged.fresh.length === 1 ? 'y' : 'ies'}. End of board.`;
          } else if (!stillHasMore) {
            boardStatusAnnouncement = 'End of board.';
          }
        },
        onError: (_err, msg) => {
          if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
            loadMoreFailed = true;
            toast.show(msg, { isError: true });
          }
          return false;
        },
      },
    );
  }
</script>

{#if errorMsg}
  <div class="notice notice-error" role="alert">{errorMsg}</div>
{/if}

{#if loading && boards.length === 0}
  <p class="empty">Loading boards…</p>
{:else if boards.length === 0}
  <section class="board-empty-onboarding" aria-label="Boards onboarding">
    <div class="album-kicker">Ephemeral Front Pages</div>
    <h2>Boards</h2>
    <p class="lede">
      Browse ranked link aggregators without polluting your permanent Feed Inbox or search index.
      Stories stay ephemeral until you Star, Queue, or Finish them.
    </p>

    <h3>Quick Add Hacker News</h3>
    <div class="board-quick-add-grid">
      {#each QUICK_HN_BOARDS as preset (preset.section)}
        <button
          type="button"
          class="board-quick-add-btn"
          disabled={addBusy}
          onclick={() => void handleQuickAdd(preset.section, preset.title)}
        >
          <span class="board-quick-add-title">+ {preset.title}</span>
          <span class="board-quick-add-desc">{preset.desc}</span>
        </button>
      {/each}
    </div>

    <details class="editorial-panel board-onboarding-custom">
      <summary>Custom Board</summary>
      <BoardAddForm
        idPrefix="onboard-hn"
        gridClass="form-grid"
        sectionLabel="Hacker News Section"
        titlePlaceholder="Hacker News"
        submitLabel="Add Board"
        busy={addBusy}
        onAdd={handleQuickAdd}
      />
    </details>
  </section>
{:else if selectedBoard}
  <div class="layout-sidebar">
    <BoardsSidebar
      {boards}
      {selectedBoard}
      {boardTitlePlain}
      {viewMode}
      {activeCount}
      {dismissedCount}
      {addBusy}
      onAddBoard={handleQuickAdd}
    />

    <section class="boards-main" aria-label={`${displayBoardTitle(selectedBoard)} stories`}>
      <div class="boards-mobile-controls">
        <div class="boards-mobile-bar">
          {#if boards.length > 1}
            <label for="mobile-board-select" class="sr-only">Switch board</label>
            <select
              id="mobile-board-select"
              value={effectiveBoardId ?? ''}
              onchange={(e) => {
                const nextId = (e.currentTarget as HTMLSelectElement).value;
                if (nextId) router.navigate(`/boards/${encodeURIComponent(nextId)}`);
              }}
            >
              {#each boards as b (b.id)}
                <option value={b.id}>{displayBoardTitle(b)} ({Math.max(0, b.visible_count)})</option>
              {/each}
            </select>
          {/if}
          <div class="pill-bar boards-mobile-views">
            <a
              class="pill"
              class:is-active={viewMode === 'active'}
              href={`/boards/${encodeURIComponent(selectedBoard.id)}`}
            >
              Active ({activeCount})
            </a>
            <a
              class="pill"
              class:is-active={viewMode === 'dismissed'}
              href={`/boards/${encodeURIComponent(selectedBoard.id)}?view=dismissed`}
            >
              Dismissed ({dismissedCount})
            </a>
          </div>
        </div>

        <details class="mobile-add-board">
          <summary>+ Add Board</summary>
          <BoardAddForm
            idPrefix="mobile-hn"
            formClass="mt-sm"
            gridClass="form-grid mb-0"
            sectionLabel="Section"
            titlePlaceholder="Custom label"
            submitLabel="Add Board"
            compactLabels
            busy={addBusy}
            onAdd={handleQuickAdd}
          />
        </details>
      </div>

      <div class="board-toolbar">
        <div class="board-toolbar-title">
          <h2>{displayBoardTitle(selectedBoard)}</h2>
          <span class="badge">{sourceBadgeLabel(selectedBoard)}</span>
          {#if selectedBoard.snapshot_fetched_at}
            <time class="text-faint board-freshness" datetime={selectedBoard.snapshot_fetched_at}>
              {formatRelativeAge(selectedBoard.snapshot_fetched_at)}
            </time>
          {/if}
        </div>

        <div class="board-toolbar-actions">
          <div class="board-toolbar-search search-kbd-wrap">
            <label for="roche-board-search" class="sr-only">Filter board stories</label>
            <input
              id="roche-board-search"
              type="search"
              placeholder="Filter stories…"
              bind:value={searchQuery}
              oninput={syncSearchToUrl}
              use:registerPageSearch
            />
            {#if !searchQuery}
              <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
            {/if}
          </div>

          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => void handleRefreshBoard()}
          >
            <Icons name="refresh" />
            <span>Refresh</span>
          </button>

          <BoardSettingsPopover
            board={selectedBoard}
            boardTitle={displayBoardTitle(selectedBoard)}
            onBoardUpdated={handleBoardUpdated}
            onBoardDeleted={handleBoardDeleted}
          />
        </div>
      </div>

      <div class:is-reloading={loading && boards.length > 0} aria-busy={loading}>
      {#if visibleItems.length === 0}
        {#if !loading && !searchQuery.trim() && hasMoreStories}
          <div
            class="board-empty-load-more"
            use:observeIntersection={{
              enabled: canAutoLoadMore,
              rootMargin: '320px 0px',
              reobserveKey: consecutiveZeroFresh,
              onIntersect: () => void handleLoadMore(),
            }}
          >
            {#if loadingMore}
              <p class="empty" role="status">Loading more stories…</p>
            {:else if loadMoreFailed}
              <p class="empty">
                Unable to load more stories.
                <button
                  type="button"
                  class="btn btn-small btn-ghost ml-xs"
                  onclick={() => void handleLoadMore({ manual: true })}
                >
                  Retry
                </button>
              </p>
            {:else}
              <p class="empty">
                All shown stories are cleared.
                <button
                  type="button"
                  class="btn btn-small btn-ghost ml-xs"
                  onclick={() => void handleLoadMore({ manual: true })}
                >
                  {hasMoreBuffered ? 'Load More Stories' : 'Load More Live'}
                </button>
              </p>
            {/if}
          </div>
        {:else if viewMode === 'dismissed'}
          <p id="roche-board-dismissed-empty" class="empty">
            No dismissed stories on this board.
          </p>
        {:else}
          <p class="empty">
            {searchQuery.trim()
              ? 'No stories match that filter.'
              : 'No stories yet. Try Refresh above.'}
          </p>
        {/if}
      {:else}
        <ol id="roche-board-list" class="board-list">
          {#each visibleItems as story, idx (story.external_id)}
            <BoardStoryRow
              {story}
              plainTitle={storyTitlePlain[story.external_id] ?? story.title}
              faviconCandidates={storyFavicons[story.external_id] ?? []}
              readerHref={storyReaderHref(story, selectedBoard.id)}
              {viewMode}
              isLive={liveIds.has(story.external_id)}
              isSelected={idx === selectedIdx}
              busy={busyStoryIds.has(story.external_id)}
              onOpenStory={(s) => markFeedBackedStorySeen(s, s.board_id)}
              onStar={handleStar}
              onQueue={handleQueue}
              onDismiss={handleDismiss}
              onRestore={handleRestore}
            />
          {/each}
        </ol>

        {#if !loading && (viewMode === 'active' || hasMoreBuffered)}
          <div
            class="board-load-more"
            use:observeIntersection={{
              enabled: canAutoLoadMore,
              rootMargin: '320px 0px',
              reobserveKey: consecutiveZeroFresh,
              onIntersect: () => void handleLoadMore(),
            }}
          >
            {#if hasMoreStories}
              <button
                type="button"
                class="btn btn-ghost js-board-load-more"
                aria-disabled={loading || loadingMore}
                aria-busy={loadingMore}
                onclick={() => {
                  if (loading || loadingMore) return;
                  void handleLoadMore({ manual: true });
                }}
              >
                {#if loadingMore}
                  Loading…
                {:else if loadMoreFailed}
                  Retry Loading More
                {:else if hasMoreBuffered}
                  Load More Stories
                {:else}
                  Load More Live
                {/if}
              </button>
            {:else if viewMode === 'active'}
              <p class="board-end-note" role="status">End of board</p>
            {/if}
          </div>
        {/if}
      {/if}
      <p class="sr-only" role="status" aria-live="polite">{boardStatusAnnouncement}</p>
      </div>
    </section>
  </div>
{/if}

<style>
  .boards-mobile-controls {
    display: none;
  }

  .board-toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.6rem 1rem;
    padding-bottom: 0.7rem;
    margin-bottom: 0.4rem;
    border-bottom: 1px solid var(--rule);
    position: relative;
  }

  .board-toolbar-title {
    display: flex;
    align-items: baseline;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  .board-toolbar-title h2 {
    margin: 0;
  }

  .board-freshness {
    font-size: 0.8rem;
  }

  .board-toolbar-actions {
    display: flex;
    align-items: center;
    gap: 0.45rem;
    flex-wrap: wrap;
  }

  .board-toolbar-search input {
    width: 11.5rem;
    padding: 0.26rem 1.75rem 0.26rem 0.52rem;
    font-size: 0.84rem;
  }

  ol.board-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .board-load-more {
    display: flex;
    justify-content: center;
    margin: 1.35rem 0 0.5rem;
  }

  @media (pointer: coarse) {
    .js-board-load-more {
      min-height: 44px;
    }
  }

  .board-end-note {
    margin: 0;
    font-size: 0.84rem;
    color: var(--ink-faint);
  }

  .board-empty-onboarding {
    max-width: 48rem;
    margin: 0.5rem auto 1.5rem;
    padding: 1.5rem 1.75rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .board-empty-onboarding h2 {
    margin: 0.15rem 0 0.45rem;
  }

  .board-quick-add-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(13.5rem, 1fr));
    gap: 0.65rem;
    margin-top: 0.6rem;
  }

  .board-quick-add-btn {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 0.18rem;
    width: 100%;
    min-height: 44px;
    padding: 0.72rem 0.9rem;
    text-align: left;
    font-family: var(--serif);
    background: var(--paper);
    border: 1px solid var(--control-border);
    border-radius: 2px;
    color: var(--ink);
    cursor: pointer;
  }

  .board-quick-add-btn:hover {
    border-color: var(--accent);
    background: var(--paper-input);
  }

  .board-quick-add-title {
    font-weight: 600;
    font-size: 0.94rem;
  }

  .board-quick-add-desc {
    font-size: 0.8rem;
    color: var(--ink-soft);
  }

  .board-onboarding-custom {
    margin-top: 1.25rem;
  }

  @media (max-width: 880px) {
    .boards-mobile-controls {
      display: flex;
      flex-direction: column;
      gap: 0.55rem;
      margin-bottom: 0.9rem;
    }
    .boards-mobile-bar {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 0.5rem;
    }
    .boards-mobile-views {
      margin: 0;
    }
    .mobile-add-board {
      border: 1px solid var(--rule);
      border-radius: 2px;
      background: var(--paper-deep);
      padding: 0.35rem 0.65rem;
    }
    .mobile-add-board > summary {
      cursor: pointer;
      font-size: 0.78rem;
      font-weight: 600;
      letter-spacing: 0.08em;
      text-transform: uppercase;
      color: var(--ink-soft);
      user-select: none;
    }
    .mobile-add-board[open] > summary {
      margin-bottom: 0.55rem;
      padding-bottom: 0.35rem;
      border-bottom: 1px solid var(--rule);
      color: var(--ink);
    }
  }

  @media (max-width: 600px) {
    .board-toolbar-search {
      width: 100%;
    }
    .board-toolbar-search input {
      width: 100%;
    }
  }
</style>
