<script lang="ts">
  import type { ItemReaderPayload } from '../../lib/api/types';
  import type { DeArrowOverrideScope } from '../../lib/stores/dearrow.svelte';
  import { formatShortDate, safeHttpHref } from '../../lib/utils/format';
  import type { ReaderItemMeta } from '../../lib/utils/readerItem';
  import type { TocHeading } from '../../lib/utils/readerProse';
  import DeArrowOriginalToggle from '../DeArrowOriginalToggle.svelte';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';
  import MathTitle from '../MathTitle.svelte';
  import ReaderFeedPrefsControls from './ReaderFeedPrefsControls.svelte';
  import ReaderLinkedSources from './ReaderLinkedSources.svelte';
  import ReaderTopBar from './ReaderTopBar.svelte';

  interface Props {
    data: ItemReaderPayload;
    meta: ReaderItemMeta;
    displayTitlePlain?: string;
    displayTitleHtml?: string;
    dearrowCanToggleOriginal?: boolean;
    dearrowShowingOriginal?: boolean;
    dearrowOverrideScope?: DeArrowOverrideScope;
    dearrowOverrideSummary?: string | null;
    onToggleDeArrowOriginal?: () => void;
    backHref: string;
    backLabel: string;
    showProseTools: boolean;
    hasVisibleToc: boolean;
    fontSizeIdx: number;
    tocItems: TocHeading[];
    activeTocId: string | null;
    canCastYouTube: boolean;
    activeTvDeviceName: string | null;
    isPlayingAudio: boolean;
    inAudioQueue: boolean;
    audioQueueBusy: boolean;
    fetchingFull: boolean;
    triageBusy: boolean;
    feedPrefBusy: boolean;
    linkBusy: boolean;
    onAdjustFont: (delta: number) => void;
    onToggleStar: () => void | Promise<void>;
    onToggleQueue: () => void | Promise<void>;
    onResumeScroll: () => void;
    onVideoLinkClick: (e: MouseEvent) => void;
    onPlayAudio: (triggerEl: HTMLElement) => void;
    onPlayNextInQueue: () => void | Promise<void>;
    onToggleAudioQueue: () => void | Promise<void>;
    onFetchFullArticle: () => void | Promise<void>;
    onToggleFeedAutoFetch: () => void | Promise<void>;
    onToggleFeedShowInInbox: () => void | Promise<void>;
    onOpenLinkModal: (triggerEl: HTMLElement | null) => void;
    onUnlinkSource: (entryId: string, sourceLabel: string) => void | Promise<void>;
    onSplitEntry: () => void | Promise<void>;
    onBeforeCastLinkedSource?: () => void;
  }

  let {
    data,
    meta,
    displayTitlePlain,
    displayTitleHtml,
    dearrowCanToggleOriginal = false,
    dearrowShowingOriginal = false,
    dearrowOverrideScope = 'both',
    dearrowOverrideSummary = null,
    onToggleDeArrowOriginal,
    backHref,
    backLabel,
    showProseTools,
    hasVisibleToc,
    fontSizeIdx,
    tocItems,
    activeTocId,
    canCastYouTube,
    activeTvDeviceName,
    isPlayingAudio,
    inAudioQueue,
    audioQueueBusy,
    fetchingFull,
    triageBusy,
    feedPrefBusy,
    linkBusy,
    onAdjustFont,
    onToggleStar,
    onToggleQueue,
    onResumeScroll,
    onVideoLinkClick,
    onPlayAudio,
    onPlayNextInQueue,
    onToggleAudioQueue,
    onFetchFullArticle,
    onToggleFeedAutoFetch,
    onToggleFeedShowInInbox,
    onOpenLinkModal,
    onUnlinkSource,
    onSplitEntry,
    onBeforeCastLinkedSource,
  }: Props = $props();
</script>

{#snippet compactToolsExtra()}
  {#if data.feed}
    <ReaderFeedPrefsControls
      feed={data.feed}
      canToggleFullContent={meta.canToggleFeedFullContent}
      busy={feedPrefBusy}
      variant="compact"
      onToggleAutoFetch={onToggleFeedAutoFetch}
      onToggleShowInInbox={onToggleFeedShowInInbox}
    />
  {/if}
  {#if meta.canLinkMoreSources}
    <button
      type="button"
      class="btn btn-small btn-ghost"
      disabled={linkBusy}
      onclick={(e) => onOpenLinkModal(e.currentTarget as HTMLElement)}
    >
      {meta.hasLinkedSources ? 'Link another…' : 'Link counterpart…'}
    </button>
  {/if}
{/snippet}

<ReaderTopBar
  {backHref}
  {backLabel}
  isStarred={Boolean(data.detail.is_favorite)}
  starLabel="Star item"
  {onToggleStar}
  isInQueue={Boolean(data.detail.in_want_to_read)}
  queueButtonLabel={meta.isPlayableAudio ? '+ Want List' : '+ Queue'}
  inQueueButtonLabel={meta.isPlayableAudio ? '✓ Want List' : '✓ In Queue'}
  queueButtonTitle={meta.isPlayableAudio
    ? data.detail.in_want_to_read
      ? 'Remove from Want queue (reading/media backlog)'
      : 'Add to Want queue (reading/media backlog)'
    : undefined}
  {onToggleQueue}
  isFinished={meta.isFinished}
  isDismissed={meta.isDismissed}
  finishedLabel={meta.isVideo ? '✓ Watched' : '✓ Finished'}
  {showProseTools}
  {hasVisibleToc}
  {fontSizeIdx}
  {onAdjustFont}
  {tocItems}
  {activeTocId}
  compactToolsExtra={data.feed || meta.canLinkMoreSources ? compactToolsExtra : undefined}
>
  {#snippet crumbMeta()}
    {#if data.reading_minutes && !meta.isVideo}
      <span>{data.reading_minutes} min read</span>
    {/if}
    {#if meta.durationDisplay && !meta.isVideo}
      <span>{meta.durationDisplay}</span>
    {/if}
    {#if meta.canResumeScroll}
      <button type="button" class="link-btn" onclick={onResumeScroll}>
        Resume at {Math.round(data.detail.read_progress * 100)}%
      </button>
    {/if}
    {#each data.discussions as disc (disc.url)}
      {@const discHref = safeHttpHref(disc.url)}
      {#if discHref}
        <a
          class="reader-discussion-link"
          href={discHref}
          target="_blank"
          rel="noopener noreferrer"
        >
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
        target={meta.isPrimaryTitleYouTube && canCastYouTube ? undefined : '_blank'}
        rel="noopener noreferrer"
        onclick={meta.isPrimaryTitleYouTube ? onVideoLinkClick : undefined}
      >
        <MathTitle
          html={displayTitlePlain !== undefined ? displayTitleHtml : data.title_html}
          text={displayTitlePlain ?? data.title_plain}
        />{#if meta.isPrimaryTitleYouTube && canCastYouTube}<span class="title-ext-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {activeTvDeviceName?.trim() || 'TV'})</span>{:else}<span class="title-ext-mark" aria-hidden="true">↗</span>{/if}
      </a>
    {:else}
      <MathTitle
        html={displayTitlePlain !== undefined ? displayTitleHtml : data.title_html}
        text={displayTitlePlain ?? data.title_plain}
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
        busy={linkBusy}
        {onUnlinkSource}
        {onSplitEntry}
        {onOpenLinkModal}
        onBeforeCast={onBeforeCastLinkedSource}
      />
    {:else if data.feed && meta.feedLabelText}
      <a
        class="feed-meta-link"
        href={`/?status=all&feed=${encodeURIComponent(data.feed.id)}`}
      >
        <FeedFavicon
          title={meta.feedLabelText}
          candidates={data.favicon_candidates}
          size="sm"
        />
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
  {/snippet}

  {#snippet quickToolsBefore()}
    {#if meta.hasAudio}
      <button
        type="button"
        class="btn btn-small btn-primary"
        aria-pressed={isPlayingAudio}
        onclick={(e) => onPlayAudio(e.currentTarget as HTMLElement)}
      >
        <span aria-hidden="true">{isPlayingAudio ? '❚❚' : '▶'}</span>
        {isPlayingAudio ? 'Pause' : 'Listen'}
      </button>
    {/if}
    {#if meta.isPlayableAudio}
      {#if !meta.isFinished && !meta.isDismissed}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          title="Play next in Up Next"
          aria-label="Play Next episode"
          disabled={audioQueueBusy}
          onclick={() => void onPlayNextInQueue()}
        >
          Play Next
        </button>
      {/if}
      {#if (!meta.isFinished && !meta.isDismissed) || inAudioQueue}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          class:is-in-queue={inAudioQueue}
          title={inAudioQueue ? 'Remove from Up Next' : 'Add to Up Next'}
          aria-label={inAudioQueue ? 'Remove episode from Up Next' : 'Add episode to Up Next'}
          aria-pressed={inAudioQueue}
          disabled={audioQueueBusy}
          onclick={() => void onToggleAudioQueue()}
        >
          {inAudioQueue ? '✓ Up Next' : '+ Up Next'}
        </button>
      {/if}
    {/if}
    {#if meta.canFetchFullArticle}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        disabled={fetchingFull || triageBusy}
        aria-busy={fetchingFull}
        onclick={() => void onFetchFullArticle()}
      >
        {fetchingFull ? 'Fetching…' : 'Fetch Full Article'}
      </button>
    {/if}
    {#if dearrowCanToggleOriginal && onToggleDeArrowOriginal}
      <DeArrowOriginalToggle
        showingOriginal={dearrowShowingOriginal}
        size="small"
        scope={dearrowOverrideScope}
        overrideSummary={dearrowOverrideSummary}
        onclick={onToggleDeArrowOriginal}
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
</style>
