<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { ItemReaderPayload } from '../../lib/api/types';
  import { router } from '../../lib/router.svelte';
  import type { DeArrowOverrideScope } from '../../lib/stores/dearrow.svelte';
  import { feedAllItemsHref } from '../../lib/utils/entryDetail';
  import { formatFoundInTooltip, resolveFoundInLinks } from '../../lib/utils/foundIn';
  import { formatShortDate, safeHttpHref } from '../../lib/utils/format';
  import type { ReaderController } from '../../lib/utils/readerController.svelte';
  import type { ReaderDwellController } from '../../lib/utils/readerDwell.svelte';
  import DeArrowOriginalToggle from '../DeArrowOriginalToggle.svelte';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';
  import ReaderFeedPrefsControls from './ReaderFeedPrefsControls.svelte';
  import ReaderLinkedSources from './ReaderLinkedSources.svelte';
  import ReaderTopBar from './ReaderTopBar.svelte';

  interface ReaderHeaderDeArrow {
    titlePlain?: string;
    titleHtml?: string;
    canToggleOriginal?: boolean;
    showingOriginal?: boolean;
    overrideScope?: DeArrowOverrideScope;
    overrideSummary?: string | null;
    onToggleOriginal?: () => void;
  }

  interface ReaderHeaderAudio {
    isPlaying: boolean;
    inQueue: boolean;
    onPlay: (triggerEl: HTMLElement) => void;
  }

  interface ReaderHeaderCast {
    canCastYouTube: boolean;
    activeTvDeviceName: string | null;
    onVideoLinkClick: (e: MouseEvent) => void;
    onBeforeCastLinkedSource?: () => void;
  }

  interface Props {
    data: ItemReaderPayload;
    ctrl: ReaderController;
    reader: ReaderDwellController;
    showProseTools: boolean;
    hasVisibleToc: boolean;
    tocContent?: Snippet;
    tocCount?: number;
    readingTimeLabel?: string | null;
    bookMetaLine?: string | null;
    dearrow?: ReaderHeaderDeArrow;
    audio: ReaderHeaderAudio;
    cast: ReaderHeaderCast;
    onOpenLinkModal: (triggerEl: HTMLElement | null) => void;
    onOpenRebroadcastLinkModal?: (triggerEl: HTMLElement | null) => void;
    headingEl?: HTMLElement | null;
  }

  let {
    data,
    ctrl,
    reader,
    showProseTools,
    hasVisibleToc,
    tocContent,
    tocCount,
    readingTimeLabel = null,
    bookMetaLine = null,
    dearrow,
    audio,
    cast,
    onOpenLinkModal,
    onOpenRebroadcastLinkModal,
    headingEl = $bindable<HTMLElement | null>(null),
  }: Props = $props();

  let meta = $derived(ctrl.meta);
  let canLinkRebroadcast = $derived(Boolean(onOpenRebroadcastLinkModal && meta.canLinkRebroadcast));
  let foundInLinks = $derived(resolveFoundInLinks(data.found_in, router.fullPath));
</script>

{#snippet compactToolsExtra()}
  {#if data.feed}
    <ReaderFeedPrefsControls
      feed={data.feed}
      canToggleFullContent={meta.canToggleFeedFullContent}
      busy={ctrl.feedPrefBusy}
      variant="compact"
      onToggleAutoFetch={ctrl.toggleFeedAutoFetch}
      onToggleShowInInbox={ctrl.toggleFeedShowInInbox}
    />
  {/if}
  {#if meta.canLinkMoreSources}
    <button
      type="button"
      class="btn btn-small btn-ghost"
      disabled={ctrl.linkBusy}
      onclick={(e) => onOpenLinkModal(e.currentTarget)}
    >
      {meta.hasLinkedSources ? 'Link another…' : 'Link counterpart…'}
    </button>
  {/if}
  {#if canLinkRebroadcast && onOpenRebroadcastLinkModal}
    <button
      type="button"
      class="btn btn-small btn-ghost"
      disabled={ctrl.linkBusy}
      onclick={(e) => onOpenRebroadcastLinkModal(e.currentTarget)}
    >
      Link rebroadcast…
    </button>
  {/if}
{/snippet}

<ReaderTopBar
  bind:headingEl
  backHref={ctrl.returnTo}
  backLabel={ctrl.backLabel}
  isStarred={Boolean(data.detail.is_favorite)}
  starLabel="Star item"
  onToggleStar={ctrl.toggleStar}
  isInQueue={Boolean(data.detail.in_want_to_read)}
  queueButtonLabel="+ Queue"
  inQueueButtonLabel="✓ In Queue"
  queueButtonTitle={
    meta.isPlayableAudio
      ? data.detail.in_want_to_read
        ? 'Remove from Queue (saved backlog)'
        : 'Add to Queue (saved backlog)'
      : undefined
  }
  onToggleQueue={ctrl.toggleQueue}
  isFinished={meta.isFinished}
  isDismissed={meta.isDismissed}
  finishedLabel={meta.isVideo ? '✓ Watched' : '✓ Finished'}
  {showProseTools}
  {hasVisibleToc}
  fontSizeIdx={reader.fontSizeIdx}
  onAdjustFont={reader.adjustFont}
  tocItems={reader.tocItems}
  activeTocId={reader.activeTocId}
  {tocContent}
  {tocCount}
  compactToolsExtra={
    data.feed || meta.canLinkMoreSources || canLinkRebroadcast ? compactToolsExtra : undefined
  }
>
  {#snippet crumbMeta()}
    {#if readingTimeLabel}
      <span>{readingTimeLabel}</span>
    {:else if data.reading_minutes && !meta.isVideo}
      <span>{data.reading_minutes} min read</span>
    {/if}
    {#if meta.durationDisplay && !meta.isVideo}
      <span>{meta.durationDisplay}</span>
    {/if}
    {#if meta.canResumeScroll}
      <button type="button" class="link-btn" onclick={ctrl.resumeScroll}>
        Resume at {Math.round(data.detail.read_progress * 100)}%
      </button>
    {/if}
    {#each data.discussions as disc (disc.url)}
      {@const discHref = safeHttpHref(disc.url)}
      {#if discHref}
        <a class="reader-discussion-link" href={discHref} target="_blank" rel="noopener noreferrer">
          {disc.label} ↗
        </a>
      {/if}
    {/each}
  {/snippet}

  {#snippet title()}
    {#if meta.itemHref}
      <a
        class="reader-title-link"
        href={meta.itemHref}
        target={meta.isPrimaryTitleYouTube && cast.canCastYouTube ? undefined : '_blank'}
        rel="noopener noreferrer"
        onclick={meta.isPrimaryTitleYouTube ? cast.onVideoLinkClick : undefined}
      >
        <MathTitle
          html={dearrow?.titlePlain !== undefined ? dearrow.titleHtml : data.title_html}
          text={dearrow?.titlePlain ?? data.title_plain}
        />{#if meta.isPrimaryTitleYouTube && cast.canCastYouTube}
          <span class="title-ext-mark" aria-hidden="true"><Icons name="tv" /></span><span
            class="sr-only"
          >
            (casts to {cast.activeTvDeviceName?.trim() || 'TV'})
          </span>
        {:else}
          <span class="title-ext-mark" aria-hidden="true">↗</span>
        {/if}
      </a>
    {:else}
      <MathTitle
        html={dearrow?.titlePlain !== undefined ? dearrow.titleHtml : data.title_html}
        text={dearrow?.titlePlain ?? data.title_plain}
      />
    {/if}
  {/snippet}

  {#snippet metaItems()}
    {#if meta.hasLinkedSources}
      <ReaderLinkedSources
        sources={meta.linkedSources}
        currentFeedId={data.feed?.id ?? data.detail.feed_id}
        currentFaviconCandidates={data.favicon_candidates}
        groupProgress={meta.effectiveProgress}
        canLinkMore={meta.canLinkMoreSources}
        busy={ctrl.linkBusy}
        onUnlinkSource={ctrl.unlinkSource}
        onSplitEntry={ctrl.splitCurrentEntry}
        {onOpenLinkModal}
        onBeforeCast={cast.onBeforeCastLinkedSource}
      />
    {:else if data.feed && meta.feedLabelText}
      <a class="feed-meta-link" href={feedAllItemsHref(data.feed.id)}>
        <FeedFavicon title={meta.feedLabelText} candidates={data.favicon_candidates} size="sm" />
        <span>{meta.feedLabelText}</span>
      </a>
    {/if}
    {#if meta.showAuthor && meta.authorText}
      <span>{meta.authorText}</span>
    {/if}
    {#if data.detail.published_at}
      <span>{formatShortDate(data.detail.published_at)}</span>
    {:else if data.entry_release_year}
      <span>{data.entry_release_year}</span>
    {/if}
    {#if bookMetaLine}
      <span>{bookMetaLine}</span>
    {/if}
    {#each foundInLinks as src (src.key)}
      {@const chipTitle = formatFoundInTooltip([src])}
      {#if src.kind === 'internal'}
        <a class="reader-found-in-chip" href={src.href} title={chipTitle}>
          <span class="reader-found-in-label">Found in</span>
          <span class="reader-found-in-title">{src.title}</span>
        </a>
      {:else if src.kind === 'external'}
        <a
          class="reader-found-in-chip"
          href={src.href}
          target="_blank"
          rel="noopener noreferrer"
          title={chipTitle}
        >
          <span class="reader-found-in-label">Found in</span>
          <span class="reader-found-in-title">{src.title}</span>
          <span aria-hidden="true">↗</span><span class="sr-only">(opens in new tab)</span>
        </a>
      {:else}
        <span class="reader-found-in-chip" title={chipTitle}>
          <span class="reader-found-in-label">Found in</span>
          <span class="reader-found-in-title">{src.title}</span>
        </span>
      {/if}
    {/each}
  {/snippet}

  {#snippet quickToolsBefore()}
    {#if meta.hasAudio}
      <button
        type="button"
        class="btn btn-small btn-primary"
        aria-pressed={audio.isPlaying}
        onclick={(e) => audio.onPlay(e.currentTarget)}
      >
        <span aria-hidden="true">{audio.isPlaying ? '❚❚' : '▶'}</span>
        {audio.isPlaying ? 'Pause' : 'Listen'}
      </button>
    {/if}
    {#if meta.isPlayableAudio}
      {#if !meta.isFinished && !meta.isDismissed}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title="Play next in Up Next"
          aria-label="Play Next episode"
          disabled={ctrl.audioQueueBusy}
          onclick={() => void ctrl.handlePlayNextInQueue()}
        >
          Play Next
        </button>
      {/if}
      {#if (!meta.isFinished && !meta.isDismissed) || audio.inQueue}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          class:is-in-queue={audio.inQueue}
          title={audio.inQueue ? 'Remove from Up Next' : 'Add to Up Next'}
          aria-label={audio.inQueue ? 'Remove episode from Up Next' : 'Add episode to Up Next'}
          aria-pressed={audio.inQueue}
          disabled={ctrl.audioQueueBusy}
          onclick={() => void ctrl.handleToggleAudioQueue()}
        >
          {audio.inQueue ? '✓ Up Next' : '+ Up Next'}
        </button>
      {/if}
    {/if}
    {#if meta.podcastTranscriptHref}
      <a
        class="btn btn-small btn-ghost reader-transcript-link"
        href={meta.podcastTranscriptHref}
        target="_blank"
        rel="noopener noreferrer"
      >
        Transcript <span aria-hidden="true">↗</span><span class="sr-only">(opens in new tab)</span>
      </a>
    {/if}
    {#if meta.canFetchFullArticle}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        disabled={ctrl.fetchingFull || ctrl.triageBusy}
        aria-busy={ctrl.fetchingFull}
        onclick={() => void ctrl.handleFetchFullArticle()}
      >
        {ctrl.fetchingFull ? 'Fetching…' : meta.isPaper ? 'Fetch Full Paper' : 'Fetch Full Article'}
      </button>
    {/if}
    {#if dearrow?.canToggleOriginal && dearrow.onToggleOriginal}
      <DeArrowOriginalToggle
        showingOriginal={Boolean(dearrow.showingOriginal)}
        size="small"
        scope={dearrow.overrideScope ?? 'both'}
        overrideSummary={dearrow.overrideSummary ?? null}
        onclick={dearrow.onToggleOriginal}
      />
    {/if}
  {/snippet}
</ReaderTopBar>

<style>
  .feed-meta-link {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .reader-found-in-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    max-width: min(26rem, 100%);
    min-height: 24px;
    padding: 0.08rem 0.45rem;
    border: 1px solid var(--rule);
    border-radius: 2px;
    background: var(--badge-bg);
    color: var(--ink-soft);
    font-size: 0.78rem;
    line-height: 1.3;
    text-decoration: none;
  }

  a.reader-found-in-chip {
    color: var(--link);
  }

  a.reader-found-in-chip:hover {
    border-color: var(--control-border);
    color: var(--link-hover);
    text-decoration: underline;
  }

  .reader-found-in-label {
    color: var(--ink-faint);
    flex-shrink: 0;
  }

  .reader-found-in-title {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  @media (pointer: coarse) {
    a.reader-found-in-chip {
      min-height: 44px;
      padding-inline: 0.55rem;
    }
  }
</style>
