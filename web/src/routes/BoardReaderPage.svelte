<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { BoardReaderRichPayload } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    formatCommentsLabel,
    formatRelativeAge,
    safeHttpHref,
    safeLocalReturnTo,
    stripMathDelimiters,
  } from '../lib/utils/format';
  import { isVideoItem, removeItemFromQueue } from '../lib/utils/video';
  import FeedFavicon from '../components/FeedFavicon.svelte';
  import MathTitle from '../components/MathTitle.svelte';
  import ReaderShell from '../components/ReaderShell.svelte';

  interface Props {
    boardId: string;
    externalId: string;
  }

  let { boardId, externalId }: Props = $props();

  let data = $state<BoardReaderRichPayload | null>(null);
  let loading = $state(true);
  let errorMsg = $state<string | null>(null);

  let suppressAutoFinish = $state(false);
  let autoFinishTriggered = $state(false);
  let busy = $state(false);
  let loadController: AbortController | null = null;
  let destroyed = false;

  let shellRef = $state<ReturnType<typeof ReaderShell> | null>(null);
  let proseEl = $state<HTMLElement | null>(null);

  let defaultBack = $derived(`/boards/${encodeURIComponent(boardId)}`);
  let returnTo = $derived(safeLocalReturnTo(router.route.query.get('return_to'), defaultBack));

  let item = $derived(data?.view.item ?? null);
  let itemHref = $derived(safeHttpHref(item?.url));
  let discHref = $derived(safeHttpHref(item?.discussion_url));
  let hasProse = $derived(Boolean(data?.content_html));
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

  async function loadBoardReader(signal?: AbortSignal): Promise<void> {
    let localController: AbortController | null = null;
    if (!signal) {
      loadController?.abort();
      localController = new AbortController();
      loadController = localController;
    }
    const activeSignal = signal ?? localController!.signal;

    loading = true;
    errorMsg = null;
    autoFinishTriggered = false;
    shellRef?.clearShortDwell();
    try {
      const payload = await endpoints.boards.readerView(boardId, externalId, activeSignal);
      if (destroyed || activeSignal.aborted) return;
      data = payload;
      router.setTitle(stripMathDelimiters(payload.view.item.title));
      await tick();
      if (destroyed || activeSignal.aborted) return;
      shellRef?.recomputeReadPct();
      shellRef?.scheduleShortDwell();
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return;
      errorMsg = err instanceof ApiError ? err.message : 'Unable to load board story.';
    } finally {
      if (!activeSignal.aborted) {
        loading = false;
      }
    }
  }

  $effect(() => {
    void boardId;
    void externalId;
    suppressAutoFinish = false;
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    void loadBoardReader(controller.signal);
    return () => controller.abort();
  });

  let lastDataRevision = untrack(() => refresh.dataRevision);
  $effect(() => {
    const rev = refresh.dataRevision;
    if (rev !== lastDataRevision) {
      lastDataRevision = rev;
      untrack(() => {
        void loadBoardReader();
      });
    }
  });

  onMount(() => {
    return () => {
      destroyed = true;
      loadController?.abort();
    };
  });

  async function triggerAutoFinish(): Promise<void> {
    if (
      destroyed ||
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
      if (destroyed) return;
      const entryId = res.result.entry_id;
      if (data) {
        data = {
          ...data,
          rank_slug: res.rank_slug ?? data.rank_slug,
          view: {
            ...data.view,
            linked_entry: res.result.item,
            item: res.result.board_item ?? {
              ...data.view.item,
              linked_entry_id: entryId,
              is_finished: true,
              in_want_to_read: false,
              dismissed_at: null,
            },
          },
        };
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
        data = {
          ...data,
          view: {
            ...data.view,
            linked_entry: res.result.item,
            item: res.result.board_item ?? {
              ...item,
              linked_entry_id: res.result.entry_id,
              is_favorite: true,
            },
          },
        };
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
        data = {
          ...data,
          view: {
            ...data.view,
            linked_entry: res.result.item,
            item: res.result.board_item ?? {
              ...item,
              linked_entry_id: res.result.entry_id,
              in_want_to_read: true,
            },
          },
        };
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
    busy = true;
    try {
      if (isFinished && linkedEntryId) {
        if (!window.confirm('Undo Finished and remove this item from your Diary?')) return;
        await endpoints.items.unfinish(linkedEntryId, { requeue: false });
        suppressAutoFinish = true;
        data = { ...data, view: { ...data.view, item: { ...item, is_finished: false } } };
        toast.show('Marked unfinished');
      } else {
        const res = await endpoints.boards.promoteView(boardId, externalId, { action: 'finish' });
        data = {
          ...data,
          rank_slug: res.rank_slug ?? data.rank_slug,
          view: {
            ...data.view,
            linked_entry: res.result.item,
            item: res.result.board_item ?? {
              ...item,
              linked_entry_id: res.result.entry_id,
              is_finished: true,
              in_want_to_read: false,
              is_dismissed: false,
              dismissed_at: null,
              dismissed_in_feed: false,
            },
          },
        };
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
  bind:this={shellRef}
  {loading}
  ready={Boolean(data && item)}
  loadingLabel="Loading story…"
  {errorMsg}
  showProgressBar={hasProse}
  isBoardReader
  articleItemId={linkedEntryId ?? ''}
  showProseTools={hasProse}
  {proseEl}
  contentHtml={data?.content_html}
  headingPrefix="bsec"
  fallbackTitle={item ? stripMathDelimiters(item.title) : null}
  backHref={returnTo}
  backLabel={`Back to ${data?.view.board.title ? stripMathDelimiters(data.view.board.title) : 'Boards'}`}
  {isStarred}
  starLabel="Star story"
  starDisabled={busy}
  onToggleStar={toggleStar}
  {isInQueue}
  queueDisabled={busy}
  onToggleQueue={toggleQueue}
  {isFinished}
  {isDismissed}
  restoreLabel="Restore"
  triageDisabled={busy}
  canRank={Boolean(data?.can_rank)}
  {compareHref}
  historyHref={linkedEntryId ? `/entries/${encodeURIComponent(linkedEntryId)}` : null}
  onFinishToggle={handleFinishToggle}
  onToggleDismiss={toggleDismiss}
  canAutoTrackScroll={() => hasProse}
  hasDwellContent={() => hasProse}
  onAutoFinish={triggerAutoFinish}
  getDiscussionHref={() => discHref}
  tags={data?.tags ?? []}
  tagItemId={linkedEntryId}
  tagInputId="board-reader-add-tag"
  onTagsUpdated={(tags) => {
    if (data) data = { ...data, tags };
  }}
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
          target="_blank"
          rel="noopener noreferrer"
        >
          <MathTitle html={data.title_html} text={item.title} /><span class="title-ext-mark" aria-hidden="true">↗</span>
        </a>
      {:else}
        <MathTitle html={data.title_html} text={item.title} />
      {/if}
    {/if}
  {/snippet}

  {#snippet metaItems()}
    {#if data && item}
      {@const linkedFeedLabel = item.linked_feed_title
        ? stripMathDelimiters(item.linked_feed_title).trim()
        : ''}
      {@const boardTitle = stripMathDelimiters(data.view.board.title)}
      {@const hasFaviconSource = Boolean(
        item.linked_feed_thumbnail_url ||
          item.linked_feed_site_url ||
          item.linked_feed_url ||
          itemHref,
      )}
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
              siteUrl={item.linked_feed_site_url}
              url={item.linked_feed_url ?? item.url}
              itemUrl={item.url}
              imageUrl={item.linked_feed_thumbnail_url}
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
            siteUrl={item.linked_feed_site_url}
            url={item.linked_feed_url ?? item.url}
            itemUrl={item.url}
            imageUrl={item.linked_feed_thumbnail_url}
            size="sm"
          />
          <span>{item.domain}</span>
        </span>
      {:else if hasFaviconSource}
        <span class="board-reader-source">
          <FeedFavicon
            title={boardTitle}
            siteUrl={item.linked_feed_site_url}
            url={item.linked_feed_url ?? item.url}
            itemUrl={item.url}
            imageUrl={item.linked_feed_thumbnail_url}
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
        <span>· by {stripMathDelimiters(item.author)}</span>
      {/if}
      {#if item.published_at}
        <span>· {formatRelativeAge(item.published_at)}</span>
      {/if}
    {/if}
  {/snippet}

  {#if data && item}
    {#if data.content_html}
      <div bind:this={proseEl} class="reader-prose">
        {@html data.content_html}
      </div>
    {:else}
      <section class="board-reader-fallback" aria-label="External story summary">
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
</style>
