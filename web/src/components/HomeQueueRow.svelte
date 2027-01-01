<script lang="ts">
  import { tick } from 'svelte';
  import type { CatalogEntry, ReaderFoundInLink } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { entryKindLabel } from '../lib/utils/format';
  import type { RowMenuAction } from '../lib/utils/rowActionMenu';
  import {
    completeHomeQueueEntry,
    deriveWantEntryMeta,
    removeHomeQueueEntry,
  } from '../lib/utils/wantEntry';
  import CreatorLinks from './CreatorLinks.svelte';
  import FeedFavicon from './FeedFavicon.svelte';
  import FoundInCue from './FoundInCue.svelte';
  import MathTitle from './MathTitle.svelte';
  import RowActionMenu from './RowActionMenu.svelte';
  import RowThumbnail from './RowThumbnail.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface Props {
    entry: CatalogEntry;
    addedAt?: string | null;
    titleHtml?: string;
    titlePlain?: string;
    feedTitle?: string;
    faviconCandidates?: readonly string[];
    foundInLinks?: readonly ReaderFoundInLink[];
    artistLinks?: Record<string, string>;
    isReader?: boolean;
    isSubscribedFeed?: boolean;
    returnTo?: string;
    durationSeconds?: number | null;
    onCompleted?: (id: string) => void | Promise<void>;
    onRemoved?: (id: string) => void | Promise<void>;
    onRestored?: () => void | Promise<void>;
  }

  let {
    entry,
    addedAt = null,
    titleHtml,
    titlePlain,
    feedTitle,
    faviconCandidates = [],
    foundInLinks = [],
    artistLinks = {},
    isReader = false,
    isSubscribedFeed = false,
    returnTo = '/',
    durationSeconds = null,
    onCompleted,
    onRemoved,
    onRestored,
  }: Props = $props();

  let busy = $state(false);
  let rowEl = $state<HTMLLIElement | null>(null);

  let dearrowState = $derived(dearrow.resolveEntry(entry, titlePlain, titleHtml));
  let meta = $derived(
    deriveWantEntryMeta({
      entry,
      titlePlain: dearrowState.title,
      castTitle: titlePlain ?? entry.title,
      feedTitle,
      isReader,
      isSubscribedFeed,
      returnTo,
      durationSeconds,
      addedAt,
      hasActiveTvDevice: Boolean(smartTube.activeDevice),
    }),
  );
  let showKindLabel = $derived(entry.kind !== 'article');
  let showReleaseYear = $derived(!isReader && entry.release_year !== null);
  let hasSubMeta = $derived(
    showKindLabel ||
      entry.creators.length > 0 ||
      showReleaseYear ||
      Boolean(meta.compactSourceLabel) ||
      Boolean(meta.durationLabel) ||
      foundInLinks.length > 0,
  );

  function findPostRemovalFocusTarget(): HTMLElement | null {
    if (!rowEl) return null;
    const nextRow = rowEl.nextElementSibling as HTMLElement | null;
    const prevRow = rowEl.previousElementSibling as HTMLElement | null;
    const siblingLink =
      nextRow?.querySelector<HTMLElement>('.home-queue-title') ??
      prevRow?.querySelector<HTMLElement>('.home-queue-title');
    if (siblingLink) return siblingLink;
    const section = rowEl.closest('section');
    return (
      section?.querySelector<HTMLElement>('.section-head-anchor') ??
      section?.querySelector<HTMLElement>('#home-quick-save-url') ??
      null
    );
  }

  async function applyRemovalWithFocus(
    callback: ((id: string) => void | Promise<void>) | undefined,
    id: string,
  ): Promise<void> {
    const focusTarget = findPostRemovalFocusTarget();
    const pending = callback?.(id);
    await tick();
    if (focusTarget?.isConnected) {
      focusTarget.focus();
    }
    await pending;
  }

  async function handleFinish(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await completeHomeQueueEntry(entry, {
        plainTitle: meta.plainTitle,
        isVideo: meta.isVideo,
        isReader,
        onCompleted: (id) => applyRemovalWithFocus(onCompleted, id),
        onRestored,
      });
    } finally {
      busy = false;
    }
  }

  async function handleRemove(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await removeHomeQueueEntry(entry.id, {
        plainTitle: meta.plainTitle,
        onRemoved: (id) => applyRemovalWithFocus(onRemoved, id),
        onRestored,
      });
    } finally {
      busy = false;
    }
  }

  let menuActions = $derived.by<RowMenuAction[]>(() => {
    const actions: RowMenuAction[] = [];
    if (meta.canCastTv && meta.ytVideoId) {
      const tvName = smartTube.activeDevice?.name?.trim() || 'TV';
      const videoId = meta.ytVideoId;
      actions.push({
        kind: 'button',
        id: 'tv-queue',
        label: `Queue on ${tvName}`,
        dataAction: 'tv-queue',
        onSelect: () => {
          void smartTube.queueVideo({
            videoId,
            itemId: isReader ? entry.id : null,
            title: meta.tvCastTarget.title,
            channel: meta.channel,
          });
        },
      });
    }
    if (meta.showDetailsLink) {
      actions.push({
        kind: 'link',
        id: 'details',
        label: 'Details',
        href: meta.detailsHref,
        dataAction: 'details',
      });
    }
    actions.push(
      { kind: 'divider', id: 'div-remove' },
      {
        kind: 'button',
        id: 'remove-queue',
        label: 'Remove from Queue',
        dataAction: 'queue',
        tone: 'danger',
        disabled: busy,
        restoreFocus: false,
        onSelect: () => handleRemove(),
      },
    );
    return actions;
  });
</script>

<li bind:this={rowEl} class="home-queue-row" data-entry-id={entry.id}>
  <RowThumbnail
    src={dearrowState.thumbnailUrl}
    fallbackSrc={dearrowState.fallbackThumbnailUrl}
    title={meta.plainTitle}
    href={meta.primaryHref}
    target={meta.opensExternally && !meta.canCastTv ? '_blank' : undefined}
    rel={meta.opensExternally ? 'noopener noreferrer' : undefined}
    onclick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
    surface="paper"
  />
  <div class="home-queue-main">
    <a
      class="home-queue-title"
      href={meta.primaryHref}
      target={meta.opensExternally && !meta.canCastTv ? '_blank' : undefined}
      rel={meta.opensExternally ? 'noopener noreferrer' : undefined}
      onclick={(e) => smartTube.handleYouTubeLinkClick(e, meta.tvCastTarget)}
    >
      <MathTitle html={dearrowState.titleHtml} text={meta.plainTitle} />{#if meta.canCastTv}
        <TvCastMark />
      {:else if meta.opensExternally}
        <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only">
          (opens in new tab)
        </span>
      {/if}
    </a>
    {#if hasSubMeta}
      <div class="home-queue-sub">
        {#if showKindLabel}
          <span class="home-queue-kind">{entryKindLabel(entry.kind)}</span>
        {/if}
        {#if entry.creators.length > 0}
          <span class="home-queue-meta-part">
            <CreatorLinks creators={entry.creators} {artistLinks} />
          </span>
        {/if}
        {#if showReleaseYear}
          <span class="home-queue-meta-part">{entry.release_year}</span>
        {/if}
        {#if meta.compactSourceLabel}
          {#if meta.showSourceFavicon}
            <span class="home-queue-source">
              <FeedFavicon
                title={meta.compactSourceLabel}
                candidates={faviconCandidates}
                size="sm"
              />
              <span>{meta.compactSourceLabel}</span>
            </span>
          {:else}
            <span class="home-queue-meta-part">{meta.compactSourceLabel}</span>
          {/if}
        {/if}
        {#if meta.durationLabel}
          <span class="home-queue-meta-part">{meta.durationLabel}</span>
        {/if}
        <FoundInCue links={foundInLinks} {returnTo} compact />
      </div>
    {/if}
  </div>
  <div class="home-queue-actions">
    <button
      type="button"
      class="btn btn-small btn-ghost btn-icon btn-quiet"
      data-queue-action="finish"
      title={meta.isVideo ? 'Mark watched' : 'Mark finished'}
      aria-label={
        meta.isVideo ? `Mark ${meta.plainTitle} watched` : `Mark ${meta.plainTitle} finished`
      }
      disabled={busy}
      onclick={() => void handleFinish()}
    >
      <span aria-hidden="true">✓</span>
    </button>
    <RowActionMenu
      items={menuActions}
      ariaLabel={`More actions for ${meta.plainTitle}`}
      variant="row"
      dataAttr="data-item-action"
      triggerAction="more"
      disabled={busy}
      resetKey={entry.id}
    />
  </div>
</li>

<style>
  .home-queue-row {
    --row-thumb-width: 2.85rem;
    --row-thumb-placeholder-size: 1.05rem;
    display: flex;
    align-items: stretch;
    gap: 0.55rem;
    padding: 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.86rem;
  }

  .home-queue-row:last-child {
    border-bottom: none;
  }

  .home-queue-main {
    flex: 1 1 0;
    min-width: 0;
    padding-block: 0.45rem;
    overflow-wrap: anywhere;
  }

  .home-queue-title {
    display: inline-block;
    color: var(--ink);
    text-decoration: none;
    font-family: var(--display);
    font-size: 0.94rem;
    line-height: 1.35;
    padding: 0.1rem 0;
  }

  .home-queue-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .home-queue-sub {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.12rem 0.38rem;
    font-size: 0.76rem;
    color: var(--ink-faint);
    margin-top: 0.22rem;
    line-height: 1.45;
  }

  .home-queue-sub > :global(* + *)::before {
    content: '·';
    margin-right: 0.38rem;
    color: var(--ink-faint);
    pointer-events: none;
  }

  .home-queue-sub :global(a) {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
  }

  .home-queue-kind {
    font-family: var(--mono);
    font-size: 0.68rem;
    letter-spacing: 0.03em;
    color: var(--ink-soft);
  }

  .home-queue-source {
    display: inline-flex;
    align-items: center;
    gap: 0.28rem;
    min-width: 0;
  }

  .home-queue-meta-part {
    min-width: 0;
  }

  .home-queue-actions {
    align-self: center;
    display: inline-flex;
    align-items: center;
    gap: 0.15rem;
    flex-shrink: 0;
    padding-block: 0.45rem;
  }

  @media (pointer: coarse) {
    .home-queue-sub :global(a) {
      min-height: 44px;
    }

    .home-queue-actions :global(.btn) {
      min-width: 44px;
      min-height: 44px;
    }
  }
</style>
