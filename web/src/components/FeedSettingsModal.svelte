<script lang="ts">
  import { onDestroy, untrack } from 'svelte';
  import { apiErrorMessage } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { Feed, FeedBackfillResponse } from '../lib/api/types';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
  import { player } from '../lib/stores/player.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    buildFeedUpdatePayload,
    formatFeedRefreshResultMessage,
    formatFeedUpdateSuccessMessage,
    isFeedUrlDraftDirty,
  } from '../lib/utils/feedEditPayload';
  import { formatFeedStatsLabel, isFinishedPodcast } from '../lib/utils/feedSort';
  import { shouldRefreshAfterFeedUpdate } from '../lib/utils/inboxUnread';
  import {
    createFeedEditDraft,
    isFeedEditDraftDirty,
    type FeedEditDraft,
  } from '../lib/utils/unsavedChanges';
  import {
    computeInitialBackfillMaxPages,
    DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES,
    formatBackfillToast,
  } from '../lib/utils/video';
  import { sharedYouTubeBackfill } from '../lib/utils/youtubeBackfill.svelte';
  import FeedEditForm, { type FeedFormFeedback } from './FeedEditForm.svelte';
  import ModalDialog from './ModalDialog.svelte';

  interface Props {
    feed: Feed | null;
    draft: FeedEditDraft | null;
    title: string;
    showOpenStream?: boolean;
    returnFocusEl?: HTMLElement | null;
    fallbackFocusEl?: HTMLElement | null;
    onDraftChange: (next: FeedEditDraft) => void;
    onClose: (opts?: { resetDraft?: boolean }) => void;
    onSaved: (updated: Feed, prev: Feed) => void | Promise<void>;
    onRefreshed: (refreshed: Feed, prev: Feed) => void | Promise<void>;
    onRefreshFailed?: (feed: Feed) => void | Promise<void>;
    onToggledActive: (updated: Feed, prev: Feed) => void | Promise<void>;
    onDeleted: (deletedFeed: Feed) => void | Promise<void>;
    onBackfillSuccess?: (
      feed: Feed,
      response: FeedBackfillResponse,
      addedToFeed: number,
    ) => void | Promise<void>;
  }

  let {
    feed,
    draft,
    title,
    showOpenStream = true,
    returnFocusEl = null,
    fallbackFocusEl = null,
    onDraftChange,
    onClose,
    onSaved,
    onRefreshed,
    onRefreshFailed,
    onToggledActive,
    onDeleted,
    onBackfillSuccess,
  }: Props = $props();

  const ytBackfill = sharedYouTubeBackfill;

  let destroyed = false;
  let saving = $state(false);
  let mutating = $state(false);
  let refreshingFeedIds = $state<Set<string>>(new Set());
  let saveError = $state<string | null>(null);
  let actionFeedback = $state<FeedFormFeedback | null>(null);
  const feedMutationGen = new Map<string, number>();

  onDestroy(() => {
    destroyed = true;
  });

  function currentFeedGen(feedId: string): number {
    return feedMutationGen.get(feedId) ?? 0;
  }

  function bumpFeedGen(feedId: string): void {
    feedMutationGen.set(feedId, currentFeedGen(feedId) + 1);
  }

  let isOpen = $derived(Boolean(feed && draft));
  let isBusy = $derived(saving || mutating);
  let isRefreshing = $derived(Boolean(feed && refreshingFeedIds.has(feed.id)));
  let isDirty = $derived(feed && draft ? isFeedEditDraftDirty(feed, draft) : false);
  let isBackfilling = $derived(feed ? ytBackfill.isBusy(feed.id) : false);
  let backfillCursor = $derived(
    feed
      ? ytBackfill.cursorFor(feed.id, {
          url: feed.url,
          includeShorts: Boolean(feed.include_shorts),
        })
      : null,
  );

  let lastOpenFeedId: string | null = null;
  $effect(() => {
    const currentId = isOpen && feed ? feed.id : null;
    if (currentId === lastOpenFeedId) return;
    lastOpenFeedId = currentId;
    untrack(() => {
      saveError = null;
      actionFeedback =
        currentId && refreshingFeedIds.has(currentId)
          ? { kind: 'status', message: `Refreshing '${title}'…` }
          : null;
    });
  });

  function isStillShowing(feedId: string): boolean {
    return Boolean(!destroyed && isOpen && feed && feed.id === feedId);
  }

  async function handleSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const currentFeed = feed;
    const currentDraft = draft;
    if (!currentFeed || !currentDraft || isBusy || refreshingFeedIds.has(currentFeed.id)) return;

    bumpFeedGen(currentFeed.id);
    saving = true;
    saveError = null;
    actionFeedback = null;
    try {
      const payload = buildFeedUpdatePayload(currentFeed, currentDraft);
      const updated = await endpoints.feeds.update(currentFeed.id, payload, { background: true });
      feedPrefs.syncSingleFeed(updated);
      player.syncSkipEndingSetting(updated.id, updated.skip_ending_secs ?? 0);
      player.syncVolumeBoostSetting(updated.id, updated.volume_boost ?? null);
      if (
        currentFeed.url !== updated.url ||
        Boolean(currentFeed.include_shorts) !== Boolean(updated.include_shorts)
      ) {
        ytBackfill.clearFeed(currentFeed.id);
      }
      const shouldRefresh = shouldRefreshAfterFeedUpdate(currentFeed, updated);
      const showInInboxUpdated =
        Boolean(currentFeed.show_in_inbox) !== Boolean(updated.show_in_inbox);
      const successMsg = formatFeedUpdateSuccessMessage(currentFeed, updated);

      if (showInInboxUpdated) {
        await refresh.syncUnread();
      }
      if (shouldRefresh) {
        refresh.startPolling();
      }
      await onSaved(updated, currentFeed);
      if (isStillShowing(currentFeed.id)) {
        onClose({ resetDraft: false });
      }
      toast.show(successMsg);
    } catch (err) {
      const msg = apiErrorMessage(err, 'Unable to update feed.');
      if (isStillShowing(currentFeed.id)) {
        saveError = msg;
      } else {
        toast.show(msg, { isError: true });
      }
    } finally {
      saving = false;
    }
  }

  async function handleRefresh(): Promise<void> {
    const currentFeed = feed;
    const currentDraft = draft;
    if (
      !currentFeed ||
      !currentDraft ||
      isBusy ||
      isBackfilling ||
      refreshingFeedIds.has(currentFeed.id) ||
      !currentFeed.is_active
    ) {
      return;
    }

    if (isFeedUrlDraftDirty(currentFeed, currentDraft)) {
      actionFeedback = {
        kind: 'error',
        message: 'Save changes first to refresh the updated URL.',
      };
      return;
    }

    const targetId = currentFeed.id;
    const label = title;
    const wasClean = !isFeedEditDraftDirty(currentFeed, currentDraft);
    const startGen = currentFeedGen(targetId);
    refreshingFeedIds = new Set([...refreshingFeedIds, targetId]);
    saveError = null;
    actionFeedback = { kind: 'status', message: `Refreshing '${label}'…` };

    try {
      const refreshed = await endpoints.feeds.refresh(targetId);
      if (currentFeedGen(targetId) !== startGen) return;
      if (ytBackfill.cursorFor(targetId)?.hasMore === false) {
        ytBackfill.clearFeed(targetId);
      }
      feedPrefs.syncSingleFeed(refreshed);
      if (
        wasClean &&
        isStillShowing(targetId) &&
        draft &&
        !isFeedEditDraftDirty(currentFeed, draft)
      ) {
        onDraftChange(createFeedEditDraft(refreshed));
      }
      await onRefreshed(refreshed, currentFeed);
      void refresh.syncUnread();
      const resultMsg = formatFeedRefreshResultMessage(currentFeed, refreshed);
      const hasError = Boolean(refreshed.last_error?.trim());
      if (isStillShowing(targetId)) {
        actionFeedback = { kind: hasError ? 'error' : 'status', message: resultMsg };
      } else {
        toast.show(resultMsg, hasError ? { isError: true } : undefined);
      }
    } catch (err) {
      if (currentFeedGen(targetId) !== startGen) return;
      const msg = apiErrorMessage(err, 'Unable to refresh feed.');
      await onRefreshFailed?.(currentFeed);
      if (isStillShowing(targetId)) {
        actionFeedback = { kind: 'error', message: msg };
      } else {
        toast.show(msg, { isError: true });
      }
    } finally {
      if (refreshingFeedIds.has(targetId)) {
        const next = new Set(refreshingFeedIds);
        next.delete(targetId);
        refreshingFeedIds = next;
      }
    }
  }

  async function handleToggleActive(): Promise<void> {
    const currentFeed = feed;
    if (!currentFeed || isBusy || refreshingFeedIds.has(currentFeed.id)) return;

    const targetId = currentFeed.id;
    const label = title;
    bumpFeedGen(targetId);
    mutating = true;
    saveError = null;
    actionFeedback = null;
    try {
      const updated = currentFeed.is_active
        ? await endpoints.feeds.archive(targetId)
        : await endpoints.feeds.unarchive(targetId);
      feedPrefs.syncSingleFeed(updated);
      await onToggledActive(updated, currentFeed);
      const msg = currentFeed.is_active
        ? `Paused '${label}'`
        : isFinishedPodcast(updated)
          ? `Resumed '${label}' (moved to Finished)`
          : `Resumed '${label}'`;
      if (isStillShowing(targetId)) {
        actionFeedback = { kind: 'status', message: msg };
      } else {
        toast.show(msg);
      }
    } catch (err) {
      const msg = apiErrorMessage(err, 'Unable to update feed.');
      if (isStillShowing(targetId)) {
        actionFeedback = { kind: 'error', message: msg };
      } else {
        toast.show(msg, { isError: true });
      }
    } finally {
      mutating = false;
    }
  }

  async function handleDelete(): Promise<void> {
    const currentFeed = feed;
    if (!currentFeed || isBusy || refreshingFeedIds.has(currentFeed.id)) return;

    const targetId = currentFeed.id;
    const label = title;
    const confirmed = await confirmDialog.ask({
      title: 'Delete Feed',
      message: `Delete feed '${label}' and stop polling it?`,
      confirmLabel: 'Delete Feed',
      destructive: true,
    });
    if (!confirmed || isBusy || refreshingFeedIds.has(targetId) || !isStillShowing(targetId)) {
      return;
    }

    bumpFeedGen(targetId);
    mutating = true;
    saveError = null;
    actionFeedback = null;
    try {
      await endpoints.feeds.delete(targetId);
      ytBackfill.clearFeed(targetId);
      if (isStillShowing(targetId)) {
        onClose({ resetDraft: false });
      }
      await onDeleted(currentFeed);
      toast.show(`Deleted '${label}'`);
    } catch (err) {
      const msg = apiErrorMessage(err, 'Unable to delete feed.');
      if (isStillShowing(targetId)) {
        actionFeedback = { kind: 'error', message: msg };
      } else {
        toast.show(msg, { isError: true });
      }
    } finally {
      mutating = false;
    }
  }

  async function handleBackfill(): Promise<void> {
    const currentFeed = feed;
    if (!currentFeed || isBusy || refreshingFeedIds.has(currentFeed.id)) return;

    const targetId = currentFeed.id;
    saveError = null;
    actionFeedback = null;
    const existingCursor = ytBackfill.cursorFor(targetId, {
      url: currentFeed.url,
      includeShorts: Boolean(currentFeed.include_shorts),
    });
    const maxPages = existingCursor?.continuation
      ? DEFAULT_YOUTUBE_BACKFILL_MAX_PAGES
      : computeInitialBackfillMaxPages(currentFeed.entry_count ?? 0);

    const response = await ytBackfill.backfill(targetId, {
      silent: true,
      maxPages,
      feedUrl: currentFeed.url,
      includeShorts: Boolean(currentFeed.include_shorts),
      onSuccess: async (res, addedToFeed) => {
        await onBackfillSuccess?.(currentFeed, res, addedToFeed);
      },
      onError: (msg) => {
        if (isStillShowing(targetId)) {
          actionFeedback = { kind: 'error', message: msg };
        } else {
          toast.show(msg, { isError: true });
        }
      },
    });
    if (response) {
      const msg = formatBackfillToast(response);
      if (isStillShowing(targetId)) {
        actionFeedback = { kind: 'status', message: msg };
      } else {
        toast.show(msg);
      }
    }
  }

  async function handleCopyUrl(url: string): Promise<void> {
    try {
      await navigator.clipboard.writeText(url);
      actionFeedback = { kind: 'status', message: 'Copied URL to clipboard.' };
    } catch {
      actionFeedback = { kind: 'error', message: 'Could not copy to clipboard.' };
    }
  }
</script>

<ModalDialog
  open={isOpen}
  id="roche-feed-edit-dialog"
  titleId="roche-feed-edit-title"
  title={feed ? title : 'Edit Feed'}
  closeLabel="Close feed settings"
  dirty={isDirty}
  busy={isBusy}
  {returnFocusEl}
  {fallbackFocusEl}
  onClose={() => onClose()}
>
  {#if feed && draft}
    {@const currentFeed = feed}
    {@const currentDraft = draft}
    <FeedEditForm
      feed={currentFeed}
      bind:draft={() => currentDraft, onDraftChange}
      {title}
      idPrefix={`modal-feed-${currentFeed.id}`}
      busy={isBusy}
      {saving}
      refreshing={isRefreshing}
      backfilling={isBackfilling}
      {backfillCursor}
      showQuickActions={true}
      {showOpenStream}
      statsLabel={formatFeedStatsLabel(currentFeed)}
      {actionFeedback}
      {saveError}
      onSubmit={(e) => void handleSubmit(e)}
      onCopyUrl={(url) => void handleCopyUrl(url)}
      onRefresh={() => void handleRefresh()}
      onToggleActive={() => void handleToggleActive()}
      onDelete={() => void handleDelete()}
      onBackfill={() => void handleBackfill()}
    />
  {/if}
</ModalDialog>
