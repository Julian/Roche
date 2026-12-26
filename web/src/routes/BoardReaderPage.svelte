<script lang="ts">
  import { tick, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    BoardItemView,
    BoardPromoteViewResponse,
    BoardReaderRichPayload,
  } from '../lib/api/types';
  import { safeLocalReturnTo } from '../lib/returnTo';
  import { router } from '../lib/router.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { boardPreviews } from '../lib/stores/boardPreviews.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { dearrow, deriveDeArrowToggleState } from '../lib/stores/dearrow.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import {
    formatClockDuration,
    formatCommentsLabel,
    formatRelativeAge,
    safeHttpHref,
    safeUsableArtworkUrl,
  } from '../lib/utils/format';
  import { createReaderDwell } from '../lib/utils/readerDwell.svelte';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import { resolveYoutubeThumbnailFallback } from '../lib/utils/thumbnails';
  import {
    computeVideoResumeSeconds,
    extractYouTubeVideoId,
    isUnmodifiedPrimaryClick,
    isVideoItem,
    isYouTubeUrl,
    removeItemFromQueue,
  } from '../lib/utils/video';
  import DeArrowOriginalToggle from '../components/DeArrowOriginalToggle.svelte';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';
  import ReaderFooterActions from '../components/reader/ReaderFooterActions.svelte';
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

  let suppressAutoFinish = $state(false);
  let autoFinishTriggered = $state(false);
  let busy = $state(false);
  let failedHeroThumbSrc = $state<string | null>(null);

  let proseEl = $state<HTMLElement | null>(null);
  let videoHeroRef = $state<ReturnType<typeof ReaderVideoHero> | null>(null);
  let videoPlaying = $state(false);
  let videoEmbedActive = $state(false);
  let videoResetKey = $state(0);

  let defaultBack = $derived(`/boards/${encodeURIComponent(boardId)}`);
  let returnTo = $derived(safeLocalReturnTo(router.route.query.get('return_to'), defaultBack));

  let item = $derived(data?.view.item ?? null);
  let youtubeVideoId = $derived(extractYouTubeVideoId(item?.url));
  let isYouTubeVideo = $derived(Boolean(youtubeVideoId || isYouTubeUrl(item?.url)));
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && youtubeVideoId));
  let activeTvDeviceName = $derived(smartTube.activeDevice?.name ?? null);
  let hasProse = $derived(Boolean(data?.content_html));
  let showVideoHero = $derived(
    Boolean(data && item && (data.view.fallback_reason === 'video' || isYouTubeVideo)),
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
    return resolveYoutubeThumbnailFallback(item.url, youtubeVideoId);
  });
  let dearrowState = $derived.by(() => {
    if (!data || !item) return null;
    return dearrow.resolve({
      videoId: youtubeVideoId,
      url: item.url,
      originalTitle: data.title_plain,
      originalThumbnailUrl: basePreviewThumbnailUrl,
      titleHtml: data.title_html,
    });
  });
  let videoHeroFallbackThumbnailUrl = $derived.by(() => {
    const dearrowFb = dearrowState?.fallbackThumbnailUrl ?? null;
    if (dearrowFb) return dearrowFb;
    const ytFb = resolveYoutubeThumbnailFallback(item?.url, youtubeVideoId);
    const primary = dearrowState?.thumbnailUrl ?? basePreviewThumbnailUrl;
    return ytFb && ytFb !== primary ? ytFb : null;
  });
  const fallbackPreviewImg = createFallbackImageState({
    getSrc: () => (!hasProse && !showVideoHero ? (dearrowState?.thumbnailUrl ?? basePreviewThumbnailUrl) : null),
    getFallbackSrc: () => (!hasProse && !showVideoHero ? (dearrowState?.fallbackThumbnailUrl ?? null) : null),
    sanitize: safeUsableArtworkUrl,
    onPrimaryFailed: (failedSrc) => {
      if (!showVideoHero) {
        failedHeroThumbSrc = failedSrc;
      }
    },
  });
  let linkedDurationSeconds = $derived(data?.view.linked_entry?.duration ?? null);
  let linkedDurationDisplay = $derived(formatClockDuration(linkedDurationSeconds));
  let linkedReadProgress = $derived(
    item?.linked_read_progress || data?.view.linked_entry?.read_progress || 0,
  );
  let dearrowToggle = $derived(
    deriveDeArrowToggleState(dearrowState, {
      showTitle: true,
      showThumbnail: (showVideoHero && !videoEmbedActive) || fallbackPreviewImg.hasAnyCandidate,
      failedThumbnailSrc: failedHeroThumbSrc,
    }),
  );
  let displayTitlePlain = $derived(dearrowState?.title ?? data?.title_plain ?? '');
  let displayTitleHtml = $derived(dearrowState ? dearrowState.titleHtml : data?.title_html);
  $effect(() => {
    if (data && displayTitlePlain) {
      router.setTitle(displayTitlePlain);
    }
  });
  let itemHref = $derived(safeHttpHref(item?.url));
  let discHref = $derived(safeHttpHref(item?.discussion_url));
  let isFinished = $derived(Boolean(item?.is_finished));
  let isDismissed = $derived(Boolean(item?.is_dismissed));
  let isStarred = $derived(Boolean(item?.is_favorite));
  let isInQueue = $derived(Boolean(item?.in_want_to_read));
  let linkedEntryId = $derived(item?.linked_entry_id ?? data?.view.linked_entry?.id ?? null);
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
          message:
            'Showing extracted abstract. Open the original paper or save to Queue to archive it.',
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
    canAutoTrackScroll: () => hasProse && !showVideoHero && !videoPlaying,
    hasDwellContent: () => hasProse && !showVideoHero,
    onAutoFinish: triggerAutoFinish,
    onStar: toggleStar,
    onQueue: toggleQueue,
    onDismiss: toggleDismiss,
    getDiscussionHref: () => discHref,
    onBack: () => router.navigate(returnTo),
    onProseVideoPlay: () => videoHeroRef?.pause(),
  });

  let contentHtml = $derived(data?.content_html ?? null);
  let hasVisibleToc = $derived(reader.tocItems.length > 0);

  $effect(() =>
    reader.bindProse(proseEl, contentHtml, {
      idPrefix: 'bsec',
      getFallbackTitle: () => data?.title_plain ?? null,
    }),
  );

  async function loadBoardReader(): Promise<void> {
    autoFinishTriggered = false;
    reader.clearShortDwell();
    await readerFetch.run(
      (signal) => endpoints.boards.readerView(boardId, externalId, signal),
      {
        onSuccess: async (payload, signal) => {
          data = payload;
          videoPlaying = false;
          videoEmbedActive = false;
          videoResetKey += 1;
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
    suppressAutoFinish = false;
    failedHeroThumbSrc = null;
    untrack(() => {
      void loadBoardReader();
    });
    return () => readerFetch.abort();
  });

  function handleVideoLinkClick(e: MouseEvent): void {
    if (!data || !item) return;
    if (isYouTubeVideo && canCastYouTube && isUnmodifiedPrimaryClick(e)) {
      e.preventDefault();
      handleCastVideo(videoHeroRef?.teardownForCast());
      return;
    }
    smartTube.handleYouTubeLinkClick(e, {
      url: item.url,
      itemId: linkedEntryId,
      title: data.title_plain,
      channel: item.linked_feed_title?.trim() || item.author?.trim() || item.domain || null,
      readProgress: linkedReadProgress,
      duration: linkedDurationSeconds,
      preferServerResume: Boolean(linkedEntryId),
    });
    if (e.defaultPrevented) {
      videoHeroRef?.teardownForCast();
      reader.pauseProseVideos();
    }
  }

  function handleCastVideo(startSeconds?: number): void {
    if (!data || !item || !youtubeVideoId) return;
    const handoffSec = startSeconds ?? videoHeroRef?.teardownForCast();
    reader.pauseProseVideos();
    const resolvedStart =
      typeof handoffSec === 'number' && Number.isFinite(handoffSec) && handoffSec >= 0
        ? handoffSec
        : linkedEntryId
          ? undefined
          : computeVideoResumeSeconds(linkedReadProgress, linkedDurationSeconds);
    void smartTube.playVideo({
      videoId: youtubeVideoId,
      itemId: linkedEntryId,
      title: data.title_plain,
      channel: item.linked_feed_title?.trim() || item.author?.trim() || item.domain || null,
      startSeconds: resolvedStart,
      duration: linkedDurationSeconds,
    });
  }

  function handleQueueVideoOnTv(): void {
    if (!data || !item || !youtubeVideoId) return;
    void smartTube.queueVideo({
      videoId: youtubeVideoId,
      itemId: linkedEntryId,
      title: data.title_plain,
      channel: item.linked_feed_title?.trim() || item.author?.trim() || item.domain || null,
    });
  }

  watchDataRevision(() => {
    void loadBoardReader();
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
    if (
      readerFetch.destroyed ||
      !data ||
      !hasProse ||
      autoFinishTriggered ||
      suppressAutoFinish ||
      isFinished ||
      isDismissed
    ) {
      return;
    }
    autoFinishTriggered = true;
    try {
      const res = await endpoints.boards.promoteView(boardId, externalId, { action: 'finish' });
      if (readerFetch.destroyed) return;
      const entryId = res.result.entry_id;
      if (data) {
        data = applyPromoteResponse(data, res, {
          ...data.view.item,
          linked_entry_id: entryId,
          is_finished: true,
          in_want_to_read: false,
          dismissed_at: null,
        });
      }
      toast.show('Marked finished', {
        onUndo: async () => {
          try {
            await endpoints.items.unfinish(entryId, { requeue: false });
            suppressAutoFinish = true;
            if (data) {
              data = {
                ...data,
                view: {
                  ...data.view,
                  item: { ...data.view.item, is_finished: false },
                },
              };
            }
            toast.show('Marked unfinished');
          } catch {
            toast.show('Could not undo Finished — please try again.', { isError: true });
          }
        },
      });
    } catch {
      autoFinishTriggered = false;
    }
  }

  async function toggleStar(): Promise<void> {
    if (!data || !item || busy) return;
    busy = true;
    try {
      if (linkedEntryId) {
        const next = !isStarred;
        await endpoints.items.update(linkedEntryId, { is_favorite: next });
        data = { ...data, view: { ...data.view, item: { ...item, is_favorite: next } } };
      } else {
        const res = await endpoints.boards.promoteView(boardId, externalId, { action: 'star' });
        data = applyPromoteResponse(data, res, {
          ...item,
          linked_entry_id: res.result.entry_id,
          is_favorite: true,
        });
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function toggleQueue(): Promise<void> {
    if (!data || !item || busy) return;
    busy = true;
    try {
      if (isInQueue && linkedEntryId) {
        const snapBoardId = boardId;
        const snapExternalId = externalId;
        await removeItemFromQueue(linkedEntryId, {
          url: item.url,
          content_type: data.view.linked_entry?.content_type,
          entry_kind: data.view.linked_entry?.entry_kind,
        });
        data = { ...data, view: { ...data.view, item: { ...item, in_want_to_read: false } } };
        toast.show('Removed from Queue', {
          onUndo: async () => {
            await endpoints.boards.promoteView(snapBoardId, snapExternalId, { action: 'queue' });
            if (data && data.view.item.external_id === snapExternalId) {
              data = {
                ...data,
                view: { ...data.view, item: { ...data.view.item, in_want_to_read: true } },
              };
            }
          },
        });
      } else {
        const res = await endpoints.boards.promoteView(boardId, externalId, { action: 'queue' });
        data = applyPromoteResponse(data, res, {
          ...item,
          linked_entry_id: res.result.entry_id,
          in_want_to_read: true,
        });
        const isVideo = isVideoItem(res.result.item) || isVideoItem({ url: item.url });
        toast.show(isVideo ? 'Added to Video Queue' : 'Added to Queue');
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleFinishToggle(rankAfter = false): Promise<void> {
    if (!data || !item || busy) return;
    if (isFinished && linkedEntryId) {
      const targetExternalId = externalId;
      const targetEntryId = linkedEntryId;
      const confirmed = await confirmDialog.ask({
        title: 'Undo Finished',
        message: 'Undo Finished and remove this item from your Diary?',
        confirmLabel: 'Undo Finished',
        destructive: true,
      });
      if (
        !confirmed ||
        !data ||
        !item ||
        busy ||
        externalId !== targetExternalId ||
        linkedEntryId !== targetEntryId ||
        !isFinished
      ) {
        return;
      }
    }
    busy = true;
    try {
      if (isFinished && linkedEntryId) {
        await endpoints.items.unfinish(linkedEntryId, { requeue: false });
        suppressAutoFinish = true;
        data = { ...data, view: { ...data.view, item: { ...item, is_finished: false } } };
        toast.show('Marked unfinished');
      } else {
        const res = await endpoints.boards.promoteView(boardId, externalId, { action: 'finish' });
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
      toast.show(err instanceof ApiError ? err.message : 'Unable to update finished state.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }

  async function toggleDismiss(): Promise<void> {
    if (!data || !item || busy) return;
    busy = true;
    try {
      if (isDismissed) {
        await endpoints.boards.undismissView(boardId, externalId, { url: item.url });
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
        const snapBoardId = boardId;
        const snapExternalId = externalId;
        const snapUrl = item.url;
        const snapReturnTo = returnTo;
        await endpoints.boards.dismissView(snapBoardId, snapExternalId, { url: snapUrl });
        router.navigate(snapReturnTo);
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
      toast.show(err instanceof ApiError ? err.message : 'Unable to update story.', { isError: true });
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
            target={isYouTubeVideo && canCastYouTube ? undefined : '_blank'}
            rel="noopener noreferrer"
            onclick={isYouTubeVideo ? handleVideoLinkClick : undefined}
          >
            <MathTitle html={displayTitleHtml} text={displayTitlePlain} />{#if isYouTubeVideo && canCastYouTube}<span class="title-ext-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {activeTvDeviceName?.trim() || 'TV'})</span>{:else}<span class="title-ext-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>{/if}
          </a>
        {:else}
          <MathTitle html={displayTitleHtml} text={displayTitlePlain} />
        {/if}
      {/if}
    {/snippet}

    {#snippet quickToolsBefore()}
      {#if !showVideoHero && dearrowToggle.canToggle && dearrowState?.videoId}
        <DeArrowOriginalToggle
          showingOriginal={dearrowState.isShowingOriginal}
          size="small"
          scope={dearrowToggle.scope}
          overrideSummary={dearrowToggle.summary}
          onclick={() => {
            if (dearrowState?.videoId) {
              dearrow.toggleShowOriginal(dearrowState.videoId);
            }
          }}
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
              href={`/?status=all&feed=${encodeURIComponent(item.linked_feed_id)}`}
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
      <ReaderVideoHero
        bind:this={videoHeroRef}
        bind:playing={videoPlaying}
        bind:embedActive={videoEmbedActive}
        thumbnailUrl={dearrowState?.thumbnailUrl ?? basePreviewThumbnailUrl}
        fallbackThumbnailUrl={videoHeroFallbackThumbnailUrl}
        {itemHref}
        channelName={item.author?.trim() || item.domain || null}
        durationDisplay={linkedDurationDisplay}
        {isYouTubeVideo}
        {youtubeVideoId}
        titlePlain={dearrowState?.title ?? data.title_plain}
        itemId={linkedEntryId}
        readProgress={linkedReadProgress}
        durationSeconds={linkedDurationSeconds}
        resetKey={videoResetKey}
        {canCastYouTube}
        {activeTvDeviceName}
        dearrowCanToggleOriginal={dearrowToggle.canToggle}
        dearrowShowingOriginal={Boolean(dearrowState?.isShowingOriginal)}
        dearrowOverrideScope={dearrowToggle.scope}
        dearrowOverrideSummary={dearrowToggle.summary}
        onPrimaryThumbnailFailed={(failedSrc) => {
          failedHeroThumbSrc = failedSrc;
        }}
        onToggleDeArrowOriginal={() => {
          if (dearrowState?.videoId) {
            dearrow.toggleShowOriginal(dearrowState.videoId);
          }
        }}
        onVideoLinkClick={handleVideoLinkClick}
        onCastVideo={handleCastVideo}
        onQueueVideoOnTv={handleQueueVideoOnTv}
        onPlayStart={() => reader.pauseProseVideos()}
      />
    {/if}

    {#if data.content_html}
      <div bind:this={proseEl} class="reader-prose">
        {@html data.content_html}
      </div>
    {:else if showVideoHero}
      {#if data.fallback_summary_html || (discHref && discHref !== itemHref)}
        <section class="board-reader-fallback board-video-notes" aria-label="Video story context">
          {#if data.fallback_summary_html}
            <div class="fallback-summary reader-prose">
              {@html data.fallback_summary_html}
            </div>
          {/if}
          {#if discHref && discHref !== itemHref}
            <div class="flex-row">
              <a
                class="btn btn-ghost"
                href={discHref}
                target="_blank"
                rel="noopener noreferrer"
              >
                Open Hacker News Discussion ({formatCommentsLabel(item.comment_count)}) ↗
              </a>
            </div>
          {/if}
        </section>
      {/if}
    {:else}
      <section class="board-reader-fallback" aria-label="External story summary">
        {#if fallbackPreviewImg.hasImage && fallbackPreviewImg.activeSrc}
          {#key fallbackPreviewImg.activeSrc}
            {@const expectedSrc = fallbackPreviewImg.activeSrc}
            <figure class="fallback-preview-figure">
              {#if itemHref}
                <a
                  class="fallback-preview-link"
                  href={itemHref}
                  target="_blank"
                  rel="noopener noreferrer"
                  tabindex="-1"
                  aria-hidden="true"
                >
                  <img
                    class="fallback-preview-img"
                    src={expectedSrc}
                    alt=""
                    loading="lazy"
                    decoding="async"
                    referrerpolicy="no-referrer"
                    onerror={() => fallbackPreviewImg.handleError(expectedSrc)}
                  />
                </a>
              {:else}
                <img
                  class="fallback-preview-img"
                  src={expectedSrc}
                  alt=""
                  loading="lazy"
                  decoding="async"
                  referrerpolicy="no-referrer"
                  onerror={() => fallbackPreviewImg.handleError(expectedSrc)}
                />
              {/if}
            </figure>
          {/key}
        {/if}
        <div class="fallback-kicker">{fallbackCopy.kicker}</div>
        <p class="fallback-msg">{fallbackCopy.message}</p>
        {#if data.fallback_summary_html}
          <div class="fallback-summary reader-prose">
            {@html data.fallback_summary_html}
          </div>
        {/if}
        <div class="flex-row">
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
          {#if data.view.fallback_reason === 'fetch_failed'}
            <button type="button" class="btn btn-ghost" onclick={() => void loadBoardReader()}>
              Retry Extraction
            </button>
          {/if}
        </div>
      </section>
    {/if}
  {/if}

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

  .board-reader-fallback {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-left: 3px solid var(--accent);
    border-radius: 2px;
    padding: 1.15rem 1.25rem;
    margin: 0 0 1.5rem;
  }

  .fallback-kicker {
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--accent);
    margin-bottom: 0.4rem;
  }

  .fallback-msg {
    margin: 0 0 0.85rem;
    color: var(--ink-soft);
    font-size: 0.94rem;
  }

  .fallback-summary {
    margin-bottom: 0.9rem;
    font-size: 0.94rem;
  }

  .fallback-preview-figure {
    margin: 0 0 0.95rem;
    max-width: 28rem;
  }

  .fallback-preview-link {
    display: block;
    text-decoration: none;
  }

  .fallback-preview-img {
    display: block;
    width: 100%;
    max-height: 18rem;
    aspect-ratio: 16 / 9;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
  }

  .board-video-notes {
    border-left-color: var(--rule);
  }
</style>
