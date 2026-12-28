<script lang="ts">
  import { tick, untrack } from 'svelte';
  import { apiErrorMessage } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    BoardItemView,
    BoardPromoteViewResponse,
    BoardReaderRichPayload,
  } from '../lib/api/types';
  import { safeLocalReturnTo } from '../lib/returnTo';
  import { router } from '../lib/router.svelte';
  import { boardPreviews } from '../lib/stores/boardPreviews.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { toggleBoardStoryQueue, toggleBoardStoryStar } from '../lib/utils/boardActions';
  import { feedAllItemsHref } from '../lib/utils/entryDetail';
  import {
    formatCommentsLabel,
    formatRelativeAge,
    safeHttpHref,
    safeUsableArtworkUrl,
  } from '../lib/utils/format';
  import { createReaderAutoFinish } from '../lib/utils/readerAutoFinish';
  import { createReaderDwell } from '../lib/utils/readerDwell.svelte';
  import { createReaderLinks } from '../lib/utils/readerLinks.svelte';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import { createVideoHeroController } from '../lib/utils/videoHero.svelte';
  import DeArrowOriginalToggle from '../components/DeArrowOriginalToggle.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';
  import ReaderFallbackCard from '../components/reader/ReaderFallbackCard.svelte';
  import ReaderFooterActions from '../components/reader/ReaderFooterActions.svelte';
  import ReaderLinkOverlay from '../components/reader/ReaderLinkOverlay.svelte';
  import ReaderSideRail from '../components/reader/ReaderSideRail.svelte';
  import ReaderTopBar from '../components/reader/ReaderTopBar.svelte';
  import ReaderVideoHero from '../components/reader/ReaderVideoHero.svelte';

  interface Props {
    boardId: string;
    externalId: string;
  }

  let { boardId, externalId }: Props = $props();

  const readerFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load board story.',
  });

  let data = $state<BoardReaderRichPayload | null>(null);
  let loading = $derived(readerFetch.loading);
  let errorMsg = $derived(readerFetch.error);

  const autoFinish = createReaderAutoFinish();
  let busy = $state(false);

  let proseEl = $state<HTMLElement | null>(null);
  let fallbackSummaryEl = $state<HTMLElement | null>(null);
  let readerHeadingEl = $state<HTMLElement | null>(null);

  let defaultBack = $derived(`/boards/${encodeURIComponent(boardId)}`);
  let returnTo = $derived(safeLocalReturnTo(router.route.query.get('return_to'), defaultBack));

  let item = $derived(data?.view.item ?? null);
  let hasProse = $derived(Boolean(data?.content_html));
  let linkedEntryId = $derived(item?.linked_entry_id ?? data?.view.linked_entry?.id ?? null);
  let linkedDurationSeconds = $derived(data?.view.linked_entry?.duration ?? null);
  let linkedReadProgress = $derived(
    item?.linked_read_progress || data?.view.linked_entry?.read_progress || 0,
  );
  let basePreviewThumbnailUrl = $derived.by(() => {
    if (!data || !item) return null;
    const rawViewThumb = data.view.thumbnail_url ?? item.thumbnail_url;
    const directThumb = safeUsableArtworkUrl(rawViewThumb);
    if (directThumb) return directThumb;
    if (!hasProse) {
      const previewThumb = boardPreviews.resolve(item.url, rawViewThumb);
      if (previewThumb) return previewThumb;
    }
    return null;
  });
  const videoHero = createVideoHeroController({
    getSource: () => {
      if (!data || !item) return null;
      return {
        url: item.url,
        originalTitle: data.title_plain,
        titleHtml: data.title_html,
        originalThumbnailUrl: basePreviewThumbnailUrl,
        heroChannelName: item.author?.trim() || item.domain || null,
        castChannelName: item.linked_feed_title?.trim() || item.author?.trim() || item.domain || null,
        itemId: linkedEntryId,
        readProgress: linkedReadProgress,
        durationSeconds: linkedDurationSeconds,
      };
    },
    isThumbnailVisible: (embedActive) =>
      (showVideoHero && !embedActive) || hasFallbackPreviewCandidate,
    onPauseOtherMedia: () => reader.pauseProseVideos(),
  });
  let showVideoHero = $derived(
    Boolean(data && item && (data.view.fallback_reason === 'video' || videoHero.isYouTubeVideo)),
  );
  let fallbackPreviewThumbUrl = $derived(!hasProse && !showVideoHero ? videoHero.thumbnailUrl : null);
  let fallbackPreviewFallbackThumbUrl = $derived(
    !hasProse && !showVideoHero ? (videoHero.dearrowState?.fallbackThumbnailUrl ?? null) : null,
  );
  let hasFallbackPreviewCandidate = $derived(
    Boolean(
      safeUsableArtworkUrl(fallbackPreviewThumbUrl) ||
        safeUsableArtworkUrl(fallbackPreviewFallbackThumbUrl),
    ),
  );
  $effect(() => {
    if (data && videoHero.displayTitlePlain) {
      router.setTitle(videoHero.displayTitlePlain);
    }
  });
  let itemHref = $derived(safeHttpHref(item?.url));
  let discHref = $derived(safeHttpHref(item?.discussion_url));
  let isFinished = $derived(Boolean(item?.is_finished));
  let isDismissed = $derived(Boolean(item?.is_dismissed));
  let isStarred = $derived(Boolean(item?.is_favorite));
  let isInQueue = $derived(Boolean(item?.in_want_to_read));
  let compareHref = $derived(
    data?.rank_slug && linkedEntryId
      ? `/rank/${encodeURIComponent(data.rank_slug)}?focus=${encodeURIComponent(linkedEntryId)}`
      : null,
  );

  let hnLabel = $derived.by(() => {
    if (!item) return 'Hacker News';
    const c = item.comment_count;
    if (c === 1) return 'Hacker News (1 comment)';
    if (typeof c === 'number' && c >= 0) return `Hacker News (${c} comments)`;
    return 'Hacker News';
  });

  let fallbackCopy = $derived.by(() => {
    const reason = data?.view.fallback_reason;
    switch (reason) {
      case 'pdf':
        return {
          kicker: 'PDF document',
          message:
            'This story points to a PDF document. Open it directly or save it to your Queue for full PDF reading.',
          primaryLabel: 'Open PDF',
        };
      case 'video':
        return {
          kicker: 'Video story',
          message: 'This story links to a video hosted externally.',
          primaryLabel: 'Watch Video',
        };
      case 'paper':
        return {
          kicker: 'Research paper',
          message: data?.fallback_summary_html?.trim()
            ? 'Official HTML is not available for this paper — showing abstract. Open the original paper or save to Queue to read the PDF.'
            : 'Official HTML is not available for this paper. Open the original paper or save to Queue to read the PDF.',
          primaryLabel: 'Open Paper',
        };
      case 'self_post_empty':
        return {
          kicker: 'Discussion post',
          message: 'This post has no body text — the conversation lives in the comments.',
          primaryLabel: 'Open Post',
        };
      case 'bot_challenge':
        return {
          kicker: 'Blocked by anti-bot challenge',
          message:
            'This site blocked automated fetching with an anti-bot challenge. Open the original link in your browser to read, or subscribe via RSS if the site offers a feed.',
          primaryLabel: 'Open Original',
        };
      case 'fetch_failed':
        return {
          kicker: 'Could not fetch page',
          message: 'The source page did not return readable content.',
          primaryLabel: 'Open Original',
        };
      default:
        return {
          kicker: 'External page',
          message: 'Reader view could not extract article prose for this link.',
          primaryLabel: 'Open Original',
        };
    }
  });

  const reader = createReaderDwell({
    showProseTools: () => hasProse,
    canAutoTrackScroll: () => hasProse && !showVideoHero && !videoHero.playing,
    hasDwellContent: () => hasProse && !showVideoHero,
    onAutoFinish: triggerAutoFinish,
    onStar: toggleStar,
    onQueue: toggleQueue,
    onDismiss: toggleDismiss,
    getDiscussionHref: () => discHref,
    onBack: () => router.navigate(returnTo),
    onProseVideoPlay: () => videoHero.pause(),
  });

  let contentHtml = $derived(data?.content_html ?? null);
  let fallbackSummaryHtml = $derived(
    !contentHtml && data?.fallback_summary_html?.trim() ? data.fallback_summary_html : null,
  );
  let linksProseEl = $derived(contentHtml ? proseEl : fallbackSummaryEl);
  let linksProseHtml = $derived(contentHtml ?? fallbackSummaryHtml);
  let proseLinksKey = $derived(
    data && linksProseHtml ? `${boardId}:${externalId}:${linksProseHtml}` : null,
  );
  let hasVisibleToc = $derived(reader.tocItems.length > 0);

  const revisionWatcher = watchDataRevision(() => {
    readerLinks.clearCache();
    void loadBoardReader();
  });

  const readerLinks = createReaderLinks({
    getOrigin: () => ({
      source: data
        ? {
            entry_id: data.view.linked_entry?.id ?? data.view.item.linked_entry_id ?? null,
            title: data.title_plain,
            url: safeHttpHref(data.view.item.url) ?? null,
            source_name: data.board_title_plain || data.view.board.title || null,
          }
        : null,
      selfEntryIds: linkedEntryId ? [linkedEntryId] : [],
      selfUrls: data ? [data.view.item.url] : [],
    }),
    getReturnTo: () => router.fullPath,
    onBeforeCast: () => {
      videoHero.pause();
      reader.pauseProseVideos();
    },
    onMutated: () => {
      refresh.invalidateData();
      revisionWatcher.sync();
    },
  });

  $effect(() =>
    reader.bindProse(proseEl, contentHtml, {
      idPrefix: 'bsec',
      getFallbackTitle: () => data?.title_plain ?? null,
    }),
  );

  $effect(() => {
    const el = linksProseEl;
    const key = proseLinksKey;
    return untrack(() => readerLinks.bindProse(el, key));
  });

  async function loadBoardReader(): Promise<void> {
    autoFinish.resetForReload();
    reader.clearShortDwell();
    await readerFetch.run(
      (signal) => endpoints.boards.readerView(boardId, externalId, signal),
      {
        onSuccess: async (payload, signal) => {
          data = payload;
          videoHero.resetForNavigation();
          router.setTitle(payload.title_plain);
          await tick();
          if (signal.aborted || readerFetch.destroyed) return;
          reader.recomputeReadPct();
          reader.scheduleShortDwell();
        },
      },
    );
  }

  $effect(() => {
    void boardId;
    void externalId;
    untrack(() => {
      readerLinks.close();
      readerLinks.clearCache();
      autoFinish.resetForNavigation();
      videoHero.setFailedPrimaryThumb(null);
      void loadBoardReader();
    });
    return () => readerFetch.abort();
  });

  function applyPromoteResponse(
    current: BoardReaderRichPayload,
    res: BoardPromoteViewResponse,
    fallbackItem: BoardItemView,
  ): BoardReaderRichPayload {
    return {
      ...current,
      title_plain: res.board_item_title_plain ?? current.title_plain,
      favicon_candidates: res.board_item_favicon_candidates ?? current.favicon_candidates,
      rank_slug: res.rank_slug ?? current.rank_slug,
      view: {
        ...current.view,
        linked_entry: res.result.item,
        item: res.result.board_item ?? fallbackItem,
      },
    };
  }

  async function triggerAutoFinish(): Promise<void> {
    const snapBoardId = boardId;
    const snapExternalId = externalId;
    await autoFinish.trigger({
      canTrigger: () =>
        !readerFetch.destroyed && Boolean(data) && hasProse && !isFinished && !isDismissed,
      commitFinish: async (isCurrent) => {
        const res = await endpoints.boards.promoteView(snapBoardId, snapExternalId, {
          action: 'finish',
        });
        if (!isCurrent() || !data) {
          return null;
        }
        const entryId = res.result.entry_id;
        data = applyPromoteResponse(data, res, {
          ...data.view.item,
          linked_entry_id: entryId,
          is_finished: true,
          in_want_to_read: false,
          dismissed_at: null,
        });
        return entryId;
      },
      requeueOnUndo: false,
      isStale: () => boardId !== snapBoardId || externalId !== snapExternalId,
      isDestroyed: () => readerFetch.destroyed,
      onUndoApplied: () => {
        if (data && data.view.item.external_id === snapExternalId) {
          data = {
            ...data,
            view: {
              ...data.view,
              item: { ...data.view.item, is_finished: false },
            },
          };
        }
      },
    });
  }

  function patchStoryItem(snapExternalId: string, patch: Partial<BoardItemView>): void {
    if (data && data.view.item.external_id === snapExternalId) {
      data = { ...data, view: { ...data.view, item: { ...data.view.item, ...patch } } };
    }
  }

  async function toggleStar(): Promise<void> {
    if (!data || !item || busy) return;
    const snapBoardId = boardId;
    const snapExternalId = externalId;
    busy = true;
    try {
      await toggleBoardStoryStar(snapBoardId, item, {
        linkedEntryId,
        onUpdated: (next) => patchStoryItem(snapExternalId, { is_favorite: next }),
        onPromoted: (res) => {
          if (data && data.view.item.external_id === snapExternalId) {
            data = applyPromoteResponse(data, res, {
              ...data.view.item,
              linked_entry_id: res.result.entry_id,
              is_favorite: true,
            });
          }
        },
      });
    } finally {
      busy = false;
    }
  }

  async function toggleQueue(): Promise<void> {
    if (!data || !item || busy) return;
    const snapBoardId = boardId;
    const snapExternalId = externalId;
    busy = true;
    try {
      await toggleBoardStoryQueue(snapBoardId, item, {
        linkedEntryId,
        linkedEntry: data.view.linked_entry,
        onRemoved: () => patchStoryItem(snapExternalId, { in_want_to_read: false }),
        onPromoted: (res) => {
          if (data && data.view.item.external_id === snapExternalId) {
            data = applyPromoteResponse(data, res, {
              ...data.view.item,
              linked_entry_id: res.result.entry_id,
              in_want_to_read: true,
            });
          }
        },
        onUndo: (inQueue) => patchStoryItem(snapExternalId, { in_want_to_read: inQueue }),
      });
    } finally {
      busy = false;
    }
  }

  async function handleFinishToggle(rankAfter = false): Promise<void> {
    if (!data || !item || busy) return;
    const targetBoardId = boardId;
    const targetExternalId = externalId;
    if (isFinished && linkedEntryId) {
      const targetEntryId = linkedEntryId;
      const confirmed = await autoFinish.confirmUndoFinished();
      if (
        !confirmed ||
        !data ||
        !item ||
        busy ||
        boardId !== targetBoardId ||
        externalId !== targetExternalId ||
        linkedEntryId !== targetEntryId ||
        !isFinished
      ) {
        return;
      }
    }
    busy = true;
    autoFinish.dismissToast();
    try {
      if (isFinished && linkedEntryId) {
        await endpoints.items.unfinish(linkedEntryId, { requeue: false });
        if (
          readerFetch.destroyed ||
          !data ||
          !item ||
          boardId !== targetBoardId ||
          externalId !== targetExternalId
        ) {
          return;
        }
        autoFinish.markExplicitlyUnfinished();
        data = { ...data, view: { ...data.view, item: { ...item, is_finished: false } } };
        toast.show('Marked unfinished');
      } else {
        const res = await endpoints.boards.promoteView(targetBoardId, targetExternalId, {
          action: 'finish',
        });
        if (
          readerFetch.destroyed ||
          !data ||
          !item ||
          boardId !== targetBoardId ||
          externalId !== targetExternalId
        ) {
          return;
        }
        autoFinish.clearTriggered();
        data = applyPromoteResponse(data, res, {
          ...item,
          linked_entry_id: res.result.entry_id,
          is_finished: true,
          in_want_to_read: false,
          is_dismissed: false,
          dismissed_at: null,
          dismissed_in_feed: false,
        });
        if (rankAfter && res.rank_slug) {
          toast.show('Marked finished & logged to Diary');
          router.navigate(
            `/rank/${encodeURIComponent(res.rank_slug)}?focus=${encodeURIComponent(res.result.entry_id)}`,
          );
        } else {
          toast.show('Marked finished & logged to Diary');
        }
      }
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to update finished state.'), {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }

  async function toggleDismiss(): Promise<void> {
    if (!data || !item || busy) return;
    const snapBoardId = boardId;
    const snapExternalId = externalId;
    const snapUrl = item.url;
    const snapReturnTo = returnTo;
    const wasDismissed = isDismissed;
    busy = true;
    autoFinish.dismissToast();
    try {
      if (wasDismissed) {
        await endpoints.boards.undismissView(snapBoardId, snapExternalId, { url: snapUrl });
        if (
          readerFetch.destroyed ||
          !data ||
          !item ||
          boardId !== snapBoardId ||
          externalId !== snapExternalId
        ) {
          return;
        }
        autoFinish.markExplicitlyUnfinished();
        data = {
          ...data,
          view: {
            ...data.view,
            item: {
              ...item,
              is_dismissed: false,
              dismissed_at: null,
              dismissed_in_feed: false,
              linked_inbox_state:
                item.linked_inbox_state === 'dismissed' ? 'unread' : item.linked_inbox_state,
            },
          },
        };
        toast.show('Restored to board');
      } else {
        autoFinish.clearTriggered();
        await endpoints.boards.dismissView(snapBoardId, snapExternalId, { url: snapUrl });
        if (!readerFetch.destroyed && boardId === snapBoardId && externalId === snapExternalId) {
          router.navigate(snapReturnTo);
        }
        toast.show('Dismissed story', {
          onUndo: async () => {
            await endpoints.boards.undismissView(snapBoardId, snapExternalId, { url: snapUrl });
            router.navigate(
              `/boards/${encodeURIComponent(snapBoardId)}/read/${encodeURIComponent(snapExternalId)}?return_to=${encodeURIComponent(snapReturnTo)}`,
            );
          },
        });
      }
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to update story.'), { isError: true });
    } finally {
      busy = false;
    }
  }
</script>

<ReaderShell
  {loading}
  ready={Boolean(data && item)}
  loadingLabel="Loading story…"
  {errorMsg}
  showProgressBar={hasProse && !showVideoHero}
  readPct={reader.readPct}
  fontSizeIdx={reader.fontSizeIdx}
  {hasVisibleToc}
  isBoardReader
  articleItemId={linkedEntryId ?? ''}
>
  <ReaderTopBar
    bind:headingEl={readerHeadingEl}
    backHref={returnTo}
    backLabel={`Back to ${data?.board_title_plain || data?.view.board.title || 'Boards'}`}
    {isStarred}
    starLabel="Star story"
    starDisabled={busy}
    onToggleStar={toggleStar}
    {isInQueue}
    queueDisabled={busy}
    onToggleQueue={toggleQueue}
    {isFinished}
    {isDismissed}
    showProseTools={hasProse}
    {hasVisibleToc}
    fontSizeIdx={reader.fontSizeIdx}
    onAdjustFont={reader.adjustFont}
    tocItems={reader.tocItems}
    activeTocId={reader.activeTocId}
  >
    {#snippet crumbMeta()}
      {#if data}
        {#if data.reading_minutes}
          <span>{data.reading_minutes} min read</span>
        {/if}
        {#if itemHref && itemHref !== discHref}
          <a href={itemHref} target="_blank" rel="noopener noreferrer">Original ↗</a>
        {/if}
        {#if discHref}
          <a
            class="reader-discussion-link"
            href={discHref}
            target="_blank"
            rel="noopener noreferrer"
          >
            {hnLabel} ↗
          </a>
        {/if}
      {/if}
    {/snippet}

    {#snippet title()}
      {#if data && item}
        {#if itemHref}
          <a
            class="reader-title-link"
            href={itemHref}
            target={videoHero.isYouTubeVideo && videoHero.canCastYouTube ? undefined : '_blank'}
            rel="noopener noreferrer"
            onclick={videoHero.isYouTubeVideo ? videoHero.handleVideoLinkClick : undefined}
          >
            <MathTitle html={videoHero.displayTitleHtml} text={videoHero.displayTitlePlain} />{#if videoHero.isYouTubeVideo && videoHero.canCastYouTube}<span class="title-ext-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {videoHero.activeTvDeviceName?.trim() || 'TV'})</span>{:else}<span class="title-ext-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>{/if}
          </a>
        {:else}
          <MathTitle html={videoHero.displayTitleHtml} text={videoHero.displayTitlePlain} />
        {/if}
      {/if}
    {/snippet}

    {#snippet quickToolsBefore()}
      {#if !showVideoHero && videoHero.dearrowToggle.canToggle && videoHero.dearrowState?.videoId}
        <DeArrowOriginalToggle
          showingOriginal={videoHero.dearrowState.isShowingOriginal}
          size="small"
          scope={videoHero.dearrowToggle.scope}
          overrideSummary={videoHero.dearrowToggle.summary}
          onclick={videoHero.toggleDeArrowOriginal}
        />
      {/if}
    {/snippet}

    {#snippet metaItems()}
      {#if data && item}
        {@const linkedFeedLabel = item.linked_feed_title?.trim() ?? ''}
        {@const boardTitle = data.board_title_plain || data.view.board.title}
        {@const hasFaviconSource = data.favicon_candidates.length > 0}
        {#if item.linked_feed_id}
          <span>{boardTitle}</span>
          <span class="board-reader-sep-group">
            <span aria-hidden="true">·</span>
            <a
              class="board-reader-feed-link"
              href={feedAllItemsHref(item.linked_feed_id)}
              title={`In your subscribed feed: ${linkedFeedLabel || 'Subscribed feed'}`}
            >
              <FeedFavicon
                title={linkedFeedLabel || item.domain || 'Feed'}
                candidates={data.favicon_candidates}
                size="sm"
              />
              <span>{linkedFeedLabel || item.domain || 'In Feed'}</span>
            </a>
          </span>
          {#if item.domain && item.domain.toLowerCase() !== linkedFeedLabel.toLowerCase()}
            <span>· {item.domain}</span>
          {/if}
        {:else if item.domain && hasFaviconSource}
          <span>{boardTitle}</span>
          <span class="board-reader-source">
            <span aria-hidden="true">·</span>
            <FeedFavicon
              title={item.domain}
              candidates={data.favicon_candidates}
              size="sm"
            />
            <span>{item.domain}</span>
          </span>
        {:else if hasFaviconSource}
          <span class="board-reader-source">
            <FeedFavicon
              title={boardTitle}
              candidates={data.favicon_candidates}
              size="sm"
            />
            <span>{boardTitle}</span>
          </span>
        {:else}
          <span>{boardTitle}</span>
        {/if}
        {#if item.score !== null}
          <span>· {item.score} pts</span>
        {/if}
        {#if item.author}
          <span>· by {item.author}</span>
        {/if}
        {#if item.published_at}
          <span>· {formatRelativeAge(item.published_at)}</span>
        {/if}
      {/if}
    {/snippet}
  </ReaderTopBar>

  {#if data && item}
    {#if showVideoHero}
      <ReaderVideoHero hero={videoHero} />
    {/if}

    {#if data.content_html}
      <div bind:this={proseEl} class="reader-prose">
        {@html data.content_html}
      </div>
    {:else if showVideoHero}
      {#if data.fallback_summary_html || (discHref && discHref !== itemHref)}
        {#snippet videoNotesActions()}
          {#if discHref && discHref !== itemHref}
            <a
              class="btn btn-ghost"
              href={discHref}
              target="_blank"
              rel="noopener noreferrer"
            >
              Open Hacker News Discussion ({formatCommentsLabel(item.comment_count)}) ↗
            </a>
          {/if}
        {/snippet}
        <ReaderFallbackCard
          class="board-reader-fallback board-video-notes"
          ariaLabel="Video story context"
          subtle
          summaryHtml={data.fallback_summary_html}
          bind:summaryEl={fallbackSummaryEl}
          actions={discHref && discHref !== itemHref ? videoNotesActions : undefined}
        />
      {/if}
    {:else}
      {#snippet externalFallbackActions()}
        {#if itemHref}
          <a
            class="btn btn-primary"
            href={itemHref}
            target="_blank"
            rel="noopener noreferrer"
          >
            {fallbackCopy.primaryLabel} ↗
          </a>
        {/if}
        {#if discHref && discHref !== itemHref}
          <a
            class="btn btn-ghost"
            href={discHref}
            target="_blank"
            rel="noopener noreferrer"
          >
            Open Hacker News Discussion ({formatCommentsLabel(item.comment_count)}) ↗
          </a>
        {/if}
        {#if data?.view.fallback_reason === 'fetch_failed'}
          <button type="button" class="btn btn-ghost" onclick={() => void loadBoardReader()}>
            Retry Extraction
          </button>
        {/if}
      {/snippet}
      <ReaderFallbackCard
        class="board-reader-fallback"
        ariaLabel="External story summary"
        thumbnailUrl={fallbackPreviewThumbUrl}
        fallbackThumbnailUrl={fallbackPreviewFallbackThumbUrl}
        previewHref={itemHref}
        onPrimaryThumbnailFailed={(failedSrc) => {
          if (!showVideoHero) {
            videoHero.setFailedPrimaryThumb(failedSrc);
          }
        }}
        kicker={fallbackCopy.kicker}
        message={fallbackCopy.message}
        summaryHtml={data.fallback_summary_html}
        bind:summaryEl={fallbackSummaryEl}
        actions={itemHref || (discHref && discHref !== itemHref) || data.view.fallback_reason === 'fetch_failed'
          ? externalFallbackActions
          : undefined}
      />
    {/if}
  {/if}

  <ReaderLinkOverlay links={readerLinks} fallbackFocusEl={readerHeadingEl} />

  <ReaderFooterActions
    {isFinished}
    {isDismissed}
    restoreLabel="Restore"
    triageDisabled={busy}
    canRank={Boolean(data?.can_rank)}
    {compareHref}
    onFinishToggle={handleFinishToggle}
    onToggleDismiss={toggleDismiss}
    tags={data?.tags ?? []}
    tagItemId={linkedEntryId}
    tagInputId="board-reader-add-tag"
    onTagsUpdated={(tags) => {
      if (data) data = { ...data, tags };
    }}
  />

  {#snippet rail()}
    <ReaderSideRail
      {hasVisibleToc}
      tocItems={reader.tocItems}
      activeTocId={reader.activeTocId}
      showProseTools={hasProse}
      fontSizeIdx={reader.fontSizeIdx}
      onAdjustFont={reader.adjustFont}
      {isStarred}
      onToggleStar={toggleStar}
      {isInQueue}
      onToggleQueue={toggleQueue}
      historyHref={linkedEntryId ? `/entries/${encodeURIComponent(linkedEntryId)}` : null}
      {isFinished}
      {compareHref}
    />
  {/snippet}
</ReaderShell>

<style>
  .board-reader-sep-group,
  .board-reader-feed-link,
  .board-reader-source {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }

  .board-reader-feed-link {
    min-height: 24px;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .board-reader-feed-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }
</style>
