<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { Board, BoardItemView, BoardOrderMode } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { registerPageSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    clampExcerpt,
    formatCommentsLabel,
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
  import { hidePopoverSafely } from '../lib/utils/popover';
  import { isVideoItem, removeItemFromQueue } from '../lib/utils/video';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';

  interface Props {
    boardId: string | null;
  }

  let { boardId }: Props = $props();

  const QUICK_HN_BOARDS = [
    { section: 'top', title: 'Hacker News', desc: 'Front page ranked stories' },
    { section: 'best', title: 'HN Best', desc: 'Highest-voted recent stories' },
    { section: 'ask', title: 'Ask HN', desc: 'Community questions & discussions' },
    { section: 'show', title: 'Show HN', desc: 'Projects shared by builders' },
  ] as const;

  const HN_SECTION_OPTIONS = [
    { value: 'top', label: 'Top (Front Page)', shortLabel: 'Top' },
    { value: 'best', label: 'Best', shortLabel: 'Best' },
    { value: 'ask', label: 'Ask HN', shortLabel: 'Ask HN' },
    { value: 'show', label: 'Show HN', shortLabel: 'Show HN' },
    { value: 'new', label: 'Newest', shortLabel: 'Newest' },
  ] as const;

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
  let loading = $state(true);
  let loadingMore = $state(false);
  let loadMoreFailed = $state(false);
  let consecutiveZeroFresh = $state(0);
  let boardStatusAnnouncement = $state('');
  let errorMsg = $state<string | null>(null);

  let searchQuery = $state('');
  let selectedIdx = $state(-1);
  let settingsPopoverEl = $state<HTMLElement | null>(null);
  let settingsTriggerEl = $state<HTMLButtonElement | null>(null);
  let settingsOpen = $state(false);

  // Add board form
  let addSection = $state('top');
  let addTitle = $state('');
  let addBusy = $state(false);

  // Settings form
  let editTitle = $state('');
  let editOrderMode = $state<BoardOrderMode>('ranked');
  let editPollInterval = $state('30');
  let settingsBusy = $state(false);

  let pendingBackfills = 0;
  let loadMoreEpoch = 0;
  let boardEpoch = 0;
  let dismissQueue: Promise<void> = Promise.resolve();
  let loadController: AbortController | null = null;
  let loadMoreController: AbortController | null = null;
  let locallyRestoredIds = new Set<string>();

  let viewMode = $derived(router.route.query.get('view') === 'dismissed' ? 'dismissed' : 'active');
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

  async function loadBoardsAndItems(signal?: AbortSignal): Promise<void> {
    let localController: AbortController | null = null;
    if (!signal) {
      loadController?.abort();
      localController = new AbortController();
      loadController = localController;
    }
    const activeSignal = signal ?? localController!.signal;

    loadMoreController?.abort();
    loadMoreController = null;
    loading = true;
    loadingMore = false;
    loadMoreFailed = false;
    minNextBufferedPage = 1;
    consecutiveZeroFresh = 0;
    boardStatusAnnouncement = '';
    locallyRestoredIds.clear();
    errorMsg = null;
    hiddenIds = new Set();
    liveIds = new Set();
    busyStoryIds = new Set();
    pendingBackfills = 0;
    dismissQueue = Promise.resolve();
    loadMoreEpoch += 1;
    boardEpoch += 1;
    try {
      const listRes = await endpoints.boards.list(activeSignal);
      if (activeSignal.aborted) return;
      boards = listRes.boards;
      boardTitlePlain = listRes.title_plain ?? {};
      if (boards.length === 0) {
        selectedBoard = null;
        items = [];
        router.setTitle('Boards');
        return;
      }
      const targetId = boardId ?? queryBoardId ?? boards[0]!.id;
      const found = boards.find((b) => b.id === targetId) ?? boards[0]!;
      selectedBoard = found;
      editTitle = found.title;
      editOrderMode = found.order_mode;
      editPollInterval = String(found.poll_interval);
      router.setTitle(displayBoardTitle(found));

      const urlQ = urlQParam;
      searchQuery = urlQ;

      const pageRes = await endpoints.boards.items(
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
        activeSignal,
      );
      if (activeSignal.aborted) return;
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
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      errorMsg = err instanceof ApiError ? err.message : 'Unable to load boards.';
    } finally {
      if (!activeSignal.aborted) {
        loading = false;
      }
    }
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
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    void loadBoardsAndItems(controller.signal);
    return () => controller.abort();
  });

  $effect(() => {
    void selectedBoard?.id;
    untrack(() => closeSettings(false));
  });

  function handleSettingsBeforeToggle(e: ToggleEvent): void {
    const isOpen = e.newState === 'open';
    settingsOpen = isOpen;
    if (isOpen && selectedBoard) {
      editTitle = selectedBoard.title;
      editOrderMode = selectedBoard.order_mode;
      editPollInterval = String(selectedBoard.poll_interval);
    }
  }

  function handleSettingsToggle(e: ToggleEvent): void {
    if (e.newState === 'open' && settingsOpen) {
      settingsPopoverEl?.focus();
    } else if (e.newState === 'closed') {
      settingsOpen = false;
    }
  }

  function closeSettings(restoreFocus = false): void {
    hidePopoverSafely(settingsPopoverEl);
    settingsOpen = false;
    if (restoreFocus) {
      settingsTriggerEl?.focus();
    }
  }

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
      loadController?.abort();
      loadMoreController?.abort();
      window.removeEventListener('keydown', onKeyDown);
    };
  });

  async function handleQuickAdd(section: string, title?: string): Promise<void> {
    if (addBusy) return;
    addBusy = true;
    try {
      const created = await endpoints.boards.create({
        adapter_type: 'hacker_news',
        section,
        title: title?.trim() || undefined,
      });
      addTitle = '';
      toast.show(`Added board '${created.title}'`);
      router.navigate(`/boards/${encodeURIComponent(created.id)}`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to add board.', { isError: true });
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

  async function handleSaveSettings(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!selectedBoard || settingsBusy) return;
    settingsBusy = true;
    try {
      const poll = Number.parseInt(editPollInterval, 10);
      const updated = await endpoints.boards.update(selectedBoard.id, {
        title: editTitle.trim() || undefined,
        order_mode: editOrderMode,
        poll_interval: Number.isFinite(poll) ? Math.max(5, Math.min(10080, poll)) : undefined,
      });
      selectedBoard = updated;
      boards = boards.map((b) => (b.id === updated.id ? updated : b));
      closeSettings(true);
      toast.show('Updated board settings');
      await loadBoardsAndItems();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update board.', {
        isError: true,
      });
    } finally {
      settingsBusy = false;
    }
  }

  async function handleTogglePause(): Promise<void> {
    if (!selectedBoard || settingsBusy) return;
    settingsBusy = true;
    try {
      const updated = selectedBoard.is_active
        ? await endpoints.boards.archive(selectedBoard.id)
        : await endpoints.boards.unarchive(selectedBoard.id);
      selectedBoard = updated;
      boards = boards.map((b) => (b.id === updated.id ? updated : b));
      closeSettings(true);
      const cleanBoardTitle = displayBoardTitle(updated);
      toast.show(updated.is_active ? `Resumed '${cleanBoardTitle}'` : `Paused '${cleanBoardTitle}'`);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update board.', {
        isError: true,
      });
    } finally {
      settingsBusy = false;
    }
  }

  async function handleDeleteBoard(): Promise<void> {
    if (!selectedBoard || settingsBusy) return;
    const cleanBoardTitle = displayBoardTitle(selectedBoard);
    if (!window.confirm(`Delete board '${cleanBoardTitle}'?`)) return;
    settingsBusy = true;
    try {
      const id = selectedBoard.id;
      await endpoints.boards.delete(id);
      closeSettings(false);
      toast.show(`Deleted '${cleanBoardTitle}'`);
      const remaining = boards.filter((b) => b.id !== id);
      if (remaining[0]) {
        router.navigate(`/boards/${encodeURIComponent(remaining[0].id)}`);
      } else {
        router.navigate('/boards');
        await loadBoardsAndItems();
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to delete board.', {
        isError: true,
      });
    } finally {
      settingsBusy = false;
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
    loadMoreController?.abort();
    const controller = new AbortController();
    loadMoreController = controller;
    loadingMore = true;
    loadMoreEpoch += 1;
    try {
      // Wait for queued buffered dismiss/backfill operations to settle so pagination offsets match the DB.
      if (!isDismissedView && hasMoreBuffered) {
        await dismissQueue;
        if (controller.signal.aborted || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
          return;
        }
        if (!hasMoreBuffered && !hasMoreLive) {
          return;
        }
      }

      const useBuffered = hasMoreBuffered;
      const bufferedCount = items.filter(
        (i) => !liveIds.has(i.external_id) && !hiddenIds.has(i.external_id),
      ).length;
      const requestedBufferedPage = useBuffered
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
        controller.signal,
      );
      if (controller.signal.aborted || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
        return;
      }
      let fellThroughToLive = false;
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
          controller.signal,
        );
        if (controller.signal.aborted || boardEpoch !== expectedEpoch || selectedBoard?.id !== bId) {
          return;
        }
      }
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
      const stillHasMore = pageRes.has_more_buffered || (!isDismissedView && pageRes.has_more_live);
      const nextPageState = advancePaginationState({
        freshCount: merged.fresh.length,
        hasMore: stillHasMore,
        requestedPage: requestedBufferedPage,
        minNextPage: minNextBufferedPage,
        consecutiveZeroFresh,
        advanceMinNextPage:
          useBuffered && !fellThroughToLive && (merged.fresh.length > 0 || pageRes.has_more_buffered),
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
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      if (boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
        loadMoreFailed = true;
        toast.show(err instanceof ApiError ? err.message : 'Unable to load more stories.', {
          isError: true,
        });
      }
    } finally {
      if (loadMoreController === controller) {
        loadMoreController = null;
      }
      if (!controller.signal.aborted && boardEpoch === expectedEpoch && selectedBoard?.id === bId) {
        loadingMore = false;
      }
    }
  }
</script>

{#snippet addBoardFields(idPrefix: string, sectionLabel: string, titlePlaceholder: string, compactLabels: boolean)}
  <div class="field">
    <label for={`${idPrefix}-section`}>{sectionLabel}</label>
    <select id={`${idPrefix}-section`} bind:value={addSection}>
      {#each HN_SECTION_OPTIONS as opt (opt.value)}
        <option value={opt.value}>{compactLabels ? opt.shortLabel : opt.label}</option>
      {/each}
    </select>
  </div>
  <div class="field">
    <label for={`${idPrefix}-title`}>Title (optional)</label>
    <input
      id={`${idPrefix}-title`}
      type="text"
      placeholder={titlePlaceholder}
      bind:value={addTitle}
    />
  </div>
{/snippet}

{#snippet addBoardForm(opts: {
  idPrefix: string;
  formClass?: string;
  gridClass?: string;
  sectionLabel: string;
  titlePlaceholder: string;
  submitLabel: string;
  compactLabels?: boolean;
})}
  <form
    class={opts.formClass ? `rail-form ${opts.formClass}` : 'rail-form'}
    onsubmit={(e) => {
      e.preventDefault();
      void handleQuickAdd(addSection, addTitle);
    }}
  >
    {#if opts.gridClass}
      <div class={opts.gridClass}>
        {@render addBoardFields(
          opts.idPrefix,
          opts.sectionLabel,
          opts.titlePlaceholder,
          Boolean(opts.compactLabels),
        )}
      </div>
    {:else}
      {@render addBoardFields(
        opts.idPrefix,
        opts.sectionLabel,
        opts.titlePlaceholder,
        Boolean(opts.compactLabels),
      )}
    {/if}
    <button type="submit" class="btn btn-primary btn-small" disabled={addBusy}>
      {opts.submitLabel}
    </button>
  </form>
{/snippet}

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
      {@render addBoardForm({
        idPrefix: 'onboard-hn',
        gridClass: 'form-grid',
        sectionLabel: 'Hacker News Section',
        titlePlaceholder: 'Hacker News',
        submitLabel: 'Add Board',
      })}
    </details>
  </section>
{:else if selectedBoard}
  <div class="layout-sidebar">
    <aside class="boards-sidebar" aria-label="Boards navigation">
      <div class="sidebar-group">
        <div class="sidebar-heading">Boards ({boards.length})</div>
        <ul class="sidebar-list">
          {#each boards as b (b.id)}
            <li>
              <a
                href={`/boards/${encodeURIComponent(b.id)}`}
                class:is-active={b.id === selectedBoard.id}
                aria-current={b.id === selectedBoard.id ? 'page' : undefined}
              >
                <span class="sidebar-label">{displayBoardTitle(b)}</span>
                <span class="sidebar-count">
                  {!b.is_active ? 'Paused' : Math.max(0, b.visible_count)}
                </span>
              </a>
            </li>
          {/each}
        </ul>
      </div>

      <div class="sidebar-group">
        <div class="sidebar-heading">View</div>
        <ul class="sidebar-list">
          <li>
            <a
              href={`/boards/${encodeURIComponent(selectedBoard.id)}`}
              class:is-active={viewMode === 'active'}
            >
              <span class="sidebar-label">Active</span>
              <span class="sidebar-count">{activeCount}</span>
            </a>
          </li>
          <li>
            <a
              href={`/boards/${encodeURIComponent(selectedBoard.id)}?view=dismissed`}
              class:is-active={viewMode === 'dismissed'}
            >
              <span class="sidebar-label">Dismissed</span>
              <span class="sidebar-count">{dismissedCount}</span>
            </a>
          </li>
        </ul>
      </div>

      <div class="sidebar-group">
        <details class="sidebar-add-board">
          <summary>+ Add Board</summary>
          {@render addBoardForm({
            idPrefix: 'sb-hn',
            formClass: 'mt-sm',
            sectionLabel: 'Section',
            titlePlaceholder: 'Custom label',
            submitLabel: 'Add',
            compactLabels: true,
          })}
        </details>
      </div>
    </aside>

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
          {@render addBoardForm({
            idPrefix: 'mobile-hn',
            formClass: 'mt-sm',
            gridClass: 'form-grid mb-0',
            sectionLabel: 'Section',
            titlePlaceholder: 'Custom label',
            submitLabel: 'Add Board',
            compactLabels: true,
          })}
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

          <div class="board-settings-details">
            <button
              bind:this={settingsTriggerEl}
              type="button"
              class="btn btn-small btn-ghost board-settings-trigger"
              class:is-open={settingsOpen}
              aria-expanded={settingsOpen}
              aria-controls="roche-board-settings-popover"
              popovertarget="roche-board-settings-popover"
            >
              Settings
            </button>
            <section
              bind:this={settingsPopoverEl}
              id="roche-board-settings-popover"
              popover="auto"
              class="board-settings-panel"
              tabindex="-1"
              aria-label="Board settings"
              onbeforetoggle={handleSettingsBeforeToggle}
              ontoggle={handleSettingsToggle}
            >
              <form class="rail-form" onsubmit={handleSaveSettings}>
                <div class="field">
                  <label for="board-edit-title">Title</label>
                  <input id="board-edit-title" type="text" required bind:value={editTitle} />
                </div>
                <div class="field">
                  <label for="board-edit-order">Order</label>
                  <select id="board-edit-order" bind:value={editOrderMode}>
                    <option value="ranked">Ranked</option>
                    <option value="chronological">Chronological</option>
                  </select>
                </div>
                <div class="field">
                  <label for="board-edit-poll">Poll Interval (min)</label>
                  <input
                    id="board-edit-poll"
                    type="number"
                    min="5"
                    max="10080"
                    bind:value={editPollInterval}
                  />
                </div>
                <div class="flex-row">
                  <button type="submit" class="btn btn-small btn-primary" disabled={settingsBusy}>
                    Save
                  </button>
                  <button
                    type="button"
                    class="btn btn-small btn-ghost"
                    disabled={settingsBusy}
                    onclick={() => void handleTogglePause()}
                  >
                    {selectedBoard.is_active ? 'Pause' : 'Resume'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-small btn-ghost btn-danger-quiet"
                    disabled={settingsBusy}
                    onclick={() => void handleDeleteBoard()}
                  >
                    Delete
                  </button>
                </div>
              </form>
            </section>
          </div>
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
            {@const plainTitle = storyTitlePlain[story.external_id] ?? story.title}
            {@const linkedFeedLabel = story.linked_feed_title?.trim() ?? ''}
            {@const cleanAuthor = story.author?.trim() ?? ''}
            {@const readerHref = storyReaderHref(story, selectedBoard.id)}
            {@const discHref = safeHttpHref(story.discussion_url)}
            {@const isLive = liveIds.has(story.external_id)}
            {@const isInFeed = Boolean(story.linked_feed_id)}
            {@const storyProgress = story.linked_read_progress ?? 0}
            {@const showProgress = !story.is_finished && storyProgress >= 0.03 && storyProgress < 0.98}
            {@const storyBusy = busyStoryIds.has(story.external_id)}
            <li
              class="board-row"
              class:board-seen={Boolean(story.seen_at)}
              class:board-in-feed={isInFeed}
              class:is-kbd-selected={idx === selectedIdx}
              data-external-id={story.external_id}
              data-live-row={isLive ? '1' : undefined}
              data-in-feed={isInFeed ? '1' : undefined}
            >
              <span class="board-rank-col">{story.rank}</span>

              <button
                type="button"
                class="btn btn-small btn-ghost btn-icon inbox-star-btn"
                class:is-starred={story.is_favorite}
                aria-label={story.is_favorite ? `Unstar ${plainTitle}` : `Star ${plainTitle}`}
                aria-pressed={story.is_favorite}
                disabled={storyBusy}
                onclick={() => void handleStar(story)}
              >
                {story.is_favorite ? '★' : '☆'}
              </button>

              <div class="board-body">
                <div class="board-title-line">
                  <a
                    class="board-title"
                    href={readerHref}
                    onclick={() => markFeedBackedStorySeen(story, story.board_id)}
                  >
                    <MathTitle html={story.title_html} text={plainTitle} />
                  </a>
                  <button
                    type="button"
                    class="btn btn-small btn-ghost title-queue-btn"
                    class:is-in-queue={story.in_want_to_read}
                    data-board-action={story.in_want_to_read ? 'unqueue' : 'board-queue'}
                    title={story.in_want_to_read ? 'In Queue (click to remove)' : 'Add to Queue'}
                    aria-label={story.in_want_to_read
                      ? `Remove ${plainTitle} from Queue`
                      : `Add ${plainTitle} to Queue`}
                    aria-pressed={story.in_want_to_read}
                    disabled={storyBusy}
                    onclick={() => void handleQueue(story)}
                  >
                    <span aria-hidden="true">{story.in_want_to_read ? '✓' : '+'}</span>
                  </button>
                  {#if story.linked_feed_id}
                    <a
                      class="board-feed-pill"
                      href={`/?status=all&feed=${encodeURIComponent(story.linked_feed_id)}`}
                      title={`In your subscribed feed: ${linkedFeedLabel || 'Subscribed feed'}`}
                    >
                      <FeedFavicon
                        title={linkedFeedLabel || story.domain || 'Feed'}
                        candidates={storyFavicons[story.external_id] ?? []}
                        size="sm"
                      />
                      <span class="board-feed-pill-label">{linkedFeedLabel || 'In Feed'}</span>
                    </a>
                  {/if}
                  {#if story.is_finished}
                    <span class="badge badge-finished">✓ Finished</span>
                  {/if}
                </div>

                <div class="item-byline board-byline">
                  {#if story.domain}
                    <span class="board-meta-domain">{story.domain}</span>
                  {/if}
                  {#if story.score !== null}
                    <span class="board-meta-points">{story.score} pts</span>
                  {/if}
                  {#if discHref}
                    <a
                      class="board-comments-link"
                      href={discHref}
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      {formatCommentsLabel(story.comment_count)}
                    </a>
                  {/if}
                  {#if showProgress}
                    <span class="board-meta-progress">{Math.round(storyProgress * 100)}% read</span>
                  {/if}
                  {#if cleanAuthor}
                    <span>by {cleanAuthor}</span>
                  {/if}
                  {#if story.published_at}
                    <span>{formatRelativeAge(story.published_at)}</span>
                  {/if}
                </div>

                {#if story.summary}
                  <p class="board-excerpt">{clampExcerpt(story.summary, 200)}</p>
                {/if}
              </div>

              <div class="inbox-controls inbox-controls-subtle">
                {#if viewMode === 'dismissed'}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost"
                    data-board-action="board-restore"
                    aria-label={`Restore ${plainTitle}`}
                    onclick={() => void handleRestore(story)}
                  >
                    <Icons name="restore" />
                    <span>Restore</span>
                  </button>
                {:else}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost btn-quiet"
                    data-board-action="board-dismiss"
                    title="Dismiss story"
                    aria-label={`Dismiss ${plainTitle}`}
                    onclick={() => void handleDismiss(story)}
                  >
                    <Icons name="dismiss" />
                  </button>
                {/if}
              </div>
            </li>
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
  .boards-sidebar {
    position: sticky;
    top: 1.25rem;
    max-height: calc(100vh - 2.5rem);
    overflow-y: auto;
    padding-right: 0.75rem;
    border-right: 1px solid var(--rule-soft);
  }

  .sidebar-group + .sidebar-group {
    margin-top: 1.25rem;
  }

  .sidebar-heading {
    font-size: 0.7rem;
    font-weight: 700;
    letter-spacing: 0.11em;
    text-transform: uppercase;
    color: var(--ink-faint);
    margin-bottom: 0.35rem;
  }

  .sidebar-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .sidebar-list li a {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.45rem;
    padding: 0.28rem 0.45rem;
    border-radius: 2px;
    color: var(--ink-soft);
    text-decoration: none;
    font-size: 0.86rem;
  }

  .sidebar-list li a:hover,
  .sidebar-list li a.is-active {
    background: var(--paper-deep);
    color: var(--accent);
  }

  .sidebar-list li a.is-active {
    font-weight: 600;
  }

  .sidebar-count {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-faint);
  }

  .sidebar-add-board summary {
    cursor: pointer;
    font-size: 0.8rem;
    font-weight: 600;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--ink-soft);
  }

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

  .board-settings-details {
    position: relative;
  }

  .board-settings-trigger {
    anchor-name: --board-settings-trigger;
    transition: none;
  }

  .btn-ghost.board-settings-trigger.is-open,
  .btn-ghost.board-settings-trigger.is-open:hover,
  .btn-ghost.board-settings-trigger.is-open:focus-visible {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

  .board-settings-panel {
    position: fixed;
    inset: 5.5rem var(--page-gutter) auto auto;
    margin: 0;
    width: min(19rem, calc(100vw - 1.5rem));
    max-height: min(70dvh, calc(100dvh - 3rem));
    overflow-y: auto;
    color: var(--ink);
    background: var(--paper-deep);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    padding: 0.85rem 0.95rem;
    box-shadow: 0 12px 32px var(--shadow-art);
  }

  @supports (anchor-name: --board-settings-trigger) and (top: anchor(bottom)) {
    .board-settings-panel {
      position-anchor: --board-settings-trigger;
      inset: auto;
      top: calc(anchor(bottom) + 0.35rem);
      right: anchor(right);
      position-try-fallbacks: flip-inline, flip-block;
    }
  }

  .board-settings-panel:focus {
    outline: none;
  }

  .board-settings-panel:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  ol.board-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  li.board-row {
    display: flex;
    align-items: flex-start;
    gap: 0.55rem;
    padding: 0.68rem 0.4rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  li.board-row.board-seen .board-title {
    color: var(--ink-soft);
  }

  li.board-row.board-in-feed {
    background: color-mix(in srgb, var(--accent) 4.5%, var(--paper));
    box-shadow: inset 2px 0 0 color-mix(in srgb, var(--accent) 45%, transparent);
  }

  li.board-row.is-kbd-selected,
  li.board-row.board-in-feed.is-kbd-selected {
    background: var(--paper-deep);
    box-shadow: inset 3px 0 0 var(--accent);
  }

  .board-rank-col {
    width: 1.85rem;
    flex-shrink: 0;
    text-align: right;
    font-family: var(--mono);
    font-size: 0.82rem;
    color: var(--ink-faint);
    padding-top: 0.16rem;
    font-variant-numeric: tabular-nums;
  }

  .inbox-star-btn {
    flex-shrink: 0;
    font-size: 1rem;
    color: var(--ink-faint);
  }

  .board-body {
    flex: 1;
    min-width: 0;
  }

  .board-title-line {
    display: block;
    line-height: 1.5;
  }

  .board-title-line .badge,
  .board-title-line .board-feed-pill {
    margin-left: 0.35rem;
    vertical-align: middle;
  }

  .board-title {
    font-family: var(--display);
    font-size: 1.03rem;
    color: var(--ink);
    text-decoration: none;
    line-height: 1.5;
    padding-block: 0.25rem;
  }

  .board-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .board-byline {
    gap: 0.28rem 0.5rem;
  }

  .board-meta-domain {
    color: var(--ink-soft);
  }

  .board-meta-points {
    color: var(--ink-soft);
    font-weight: 600;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .item-byline a.board-comments-link {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    padding: 0.04rem 0.46rem;
    border: 1px solid var(--rule);
    border-radius: 2px;
    background-color: var(--paper-deep);
    color: var(--link);
    font-size: 0.78rem;
    font-weight: 600;
    line-height: 1.25;
    text-decoration: none;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .item-byline a.board-comments-link:hover {
    border-color: var(--link);
    background-color: var(--paper);
    color: var(--link-hover);
  }

  @media (pointer: coarse) {
    .item-byline a.board-comments-link {
      min-height: 44px;
      padding: 0.25rem 0.65rem;
    }
  }

  .board-feed-pill {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    min-height: 24px;
    max-width: 14rem;
    padding: 0.08rem 0.42rem 0.08rem 0.24rem;
    border: 1px solid color-mix(in srgb, var(--accent) 32%, var(--rule));
    border-radius: 999px;
    background: var(--paper-deep);
    color: var(--ink);
    font-family: var(--serif);
    font-size: 0.74rem;
    font-weight: 600;
    line-height: 1.25;
    text-decoration: none;
    vertical-align: middle;
  }

  @media (pointer: coarse) {
    .board-feed-pill {
      min-height: 44px;
      padding: 0.25rem 0.65rem 0.25rem 0.45rem;
    }
  }

  .board-feed-pill:hover {
    border-color: var(--accent);
    color: var(--accent);
    background: var(--paper);
  }

  .board-feed-pill-label {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .board-meta-progress {
    color: var(--accent);
    font-weight: 600;
    font-variant-numeric: lining-nums tabular-nums;
  }

  .board-excerpt {
    margin: 0.3rem 0 0;
    font-size: 0.86rem;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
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
    .boards-sidebar {
      display: none;
    }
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
    .board-settings-details {
      position: static;
    }
    .board-settings-panel {
      left: 0.75rem;
      right: 0.75rem;
      width: auto;
      max-width: none;
      position-try-fallbacks: flip-block;
    }
  }

  @media (max-width: 600px) {
    li.board-row {
      flex-wrap: wrap;
      gap: 0.35rem 0.55rem;
    }
    li.board-row .inbox-controls {
      flex-basis: 100%;
      padding-left: 2.1rem;
    }
    .board-toolbar-search {
      width: 100%;
    }
    .board-toolbar-search input {
      width: 100%;
    }
    .board-rank-col {
      width: 1.55rem;
      font-size: 0.8rem;
    }
  }
</style>
