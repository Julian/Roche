<script lang="ts">
  import { untrack } from 'svelte';
  import type { ReaderLinkedSource } from '../../lib/api/types';
  import { smartTube } from '../../lib/cast/smarttube.svelte';
  import { dearrow } from '../../lib/stores/dearrow.svelte';
  import { safeHttpHref } from '../../lib/utils/format';
  import { anchorPopoverFallback, createPopoverHandlers } from '../../lib/utils/popover';
  import {
    formatLinkedSourceAccessibleLabel,
    formatLinkedSourceDuration,
    formatLinkedSourceLabel,
    hasDuplicateLinkedSourceLabel,
    linkedSourceFormatTag,
    linkedSourceOriginLabel,
  } from '../../lib/utils/simulcast';
  import {
    resolvePreferredItemThumbnail,
    resolveSecondaryItemThumbnailFallback,
  } from '../../lib/utils/thumbnails';
  import { safeUsableArtworkUrl } from '../../lib/utils/urlSecurity';
  import CollapsibleThumb from '../CollapsibleThumb.svelte';
  import FeedFavicon from '../FeedFavicon.svelte';
  import Icons from '../Icons.svelte';

  interface Props {
    sources: ReaderLinkedSource[];
    currentFeedId: string | null;
    currentFaviconCandidates: readonly string[];
    groupProgress?: number | null;
    canLinkMore: boolean;
    busy: boolean;
    onUnlinkSource: (entryId: string, sourceLabel: string) => void | Promise<void>;
    onSplitEntry: () => void | Promise<void>;
    onOpenLinkModal: (triggerEl: HTMLElement | null) => void;
    onBeforeCast?: () => void;
  }

  let {
    sources,
    currentFeedId,
    currentFaviconCandidates,
    groupProgress = null,
    canLinkMore,
    busy,
    onUnlinkSource,
    onSplitEntry,
    onOpenLinkModal,
    onBeforeCast,
  }: Props = $props();

  let popoverEl = $state<HTMLElement | null>(null);
  let triggerEl = $state<HTMLButtonElement | null>(null);
  let open = $state(false);

  let currentEntryId = $derived(sources.find((s) => s.is_current)?.entry_id ?? null);

  const popover = createPopoverHandlers({
    getPopoverEl: () => popoverEl,
    getTriggerEl: () => triggerEl,
    isOpen: () => open,
    setOpen: (next) => {
      open = next;
    },
  });

  $effect(() => {
    void currentEntryId;
    untrack(() => {
      popover.close(false);
    });
  });

  async function handleUnlink(entryId: string, label: string): Promise<void> {
    if (busy) return;
    const keepTriggerFocus = sources.length > 2;
    popover.close(keepTriggerFocus);
    await onUnlinkSource(entryId, label);
    if (keepTriggerFocus && triggerEl?.isConnected) {
      triggerEl.focus();
    }
  }

  async function handleSplit(): Promise<void> {
    if (busy) return;
    popover.close(false);
    await onSplitEntry();
  }

  function handleOpenLink(): void {
    popover.close(false);
    onOpenLinkModal(triggerEl);
  }
</script>

<div class="linked-sources-inline" role="group" aria-label="Linked sources">
  {#each sources as src (src.entry_id)}
    {@const label = formatLinkedSourceLabel(src)}
    {@const accessibleLabel = formatLinkedSourceAccessibleLabel(src, sources)}
    {@const formatTag = linkedSourceFormatTag(src)}
    {@const showFormatHint = hasDuplicateLinkedSourceLabel(sources, src)}
    {@const extHref = safeHttpHref(src.url)}
    {@const tvLink = smartTube.resolveLink({
      url: src.url,
      kind: src.entry_kind,
      itemId: src.entry_id,
      title: src.title,
      channel: label,
      readProgress: groupProgress,
      duration: src.duration,
    })}
    {@const tvLabel = tvLink.deviceName?.trim() || 'TV'}
    {@const pillFavicons =
      src.favicon_candidates.length > 0
        ? src.favicon_candidates
        : src.is_current && currentFeedId === src.feed_id
          ? currentFaviconCandidates
          : []}
    <span class="linked-source-pill" class:is-current={src.is_current}>
      {#if src.feed_id}
        <a
          class="linked-source-feed"
          href={`/?status=all&feed=${encodeURIComponent(src.feed_id)}`}
        >
          {#if pillFavicons.length > 0}
            <FeedFavicon
              title={label}
              candidates={pillFavicons}
              size="sm"
            />
          {/if}
          <span>{label}</span>
          {#if showFormatHint}
            <span class="linked-source-kind">({formatTag})</span>
          {/if}
        </a>
      {:else}
        <span class="linked-source-feed">
          {#if pillFavicons.length > 0}
            <FeedFavicon
              title={label}
              candidates={pillFavicons}
              size="sm"
            />
          {/if}
          <span>{label}</span>
          {#if showFormatHint}
            <span class="linked-source-kind">({formatTag})</span>
          {/if}
        </span>
      {/if}
      {#if extHref}
        <a
          class="linked-source-ext"
          href={extHref}
          target={tvLink.canCast ? undefined : '_blank'}
          rel="noopener noreferrer"
          title={tvLink.canCast ? `Cast ${accessibleLabel} to ${tvLabel}` : `Open ${accessibleLabel}`}
          aria-label={tvLink.canCast
            ? `Cast ${accessibleLabel} to ${tvLabel}`
            : `Open ${accessibleLabel} source (opens in new tab)`}
          onclick={tvLink.onclick
            ? (e) => {
                tvLink.onclick?.(e);
                if (e.defaultPrevented) onBeforeCast?.();
              }
            : undefined}
        >
          {#if tvLink.canCast}
            <Icons name="tv" size={12} />
          {:else}
            <span aria-hidden="true">↗</span>
          {/if}
        </a>
      {/if}
    </span>
  {/each}

  <div class="linked-sources-menu">
    <button
      bind:this={triggerEl}
      type="button"
      class="btn btn-small btn-ghost linked-sources-trigger"
      class:is-open={open}
      aria-expanded={open}
      aria-controls="roche-linked-sources-popover"
      popovertarget="roche-linked-sources-popover"
      disabled={busy}
    >
      Linked ({sources.length}) · Split
    </button>

    <section
      bind:this={popoverEl}
      id="roche-linked-sources-popover"
      popover="auto"
      class="linked-sources-panel"
      tabindex="-1"
      aria-label="Manage linked sources"
      use:anchorPopoverFallback={{ trigger: triggerEl, open, gap: 6, margin: 12, align: 'left' }}
      onbeforetoggle={popover.onbeforetoggle}
      ontoggle={popover.ontoggle}
    >
      <div class="linked-sources-panel-head">
        <span>Linked Sources ({sources.length})</span>
      </div>

      <ul class="linked-sources-list">
        {#each sources as src (src.entry_id)}
          {@const srcThumbInput = {
            thumbnail_url: safeUsableArtworkUrl(src.thumbnail_url),
            feed_thumbnail_url: safeUsableArtworkUrl(src.feed_thumbnail_url),
            url: src.url,
            entry_kind: src.entry_kind,
          }}
          {@const baseThumb = resolvePreferredItemThumbnail(srcThumbInput, {
            feedType: src.feed_type,
            includePodcastFeedFallback: true,
          })}
          {@const srcDearrow = dearrow.resolve({
            url: src.url,
            originalTitle: src.title,
            originalThumbnailUrl: baseThumb,
          })}
          {@const srcThumbFallback =
            srcDearrow.fallbackThumbnailUrl ??
            resolveSecondaryItemThumbnailFallback(srcThumbInput, srcDearrow.thumbnailUrl, {
              feedType: src.feed_type,
              includePodcastFeedFallback: true,
            })}
          {@const label = formatLinkedSourceLabel(src)}
          {@const accessibleLabel = formatLinkedSourceAccessibleLabel(src, sources)}
          {@const formatTag = linkedSourceFormatTag(src)}
          {@const dur = formatLinkedSourceDuration(src)}
          {@const originLabel = linkedSourceOriginLabel(src.link_origin)}
          {@const extHref = safeHttpHref(src.url)}
          {@const tvLink = smartTube.resolveLink({
            url: src.url,
            kind: src.entry_kind,
            itemId: src.entry_id,
            title: src.title,
            channel: label,
            readProgress: groupProgress,
            duration: src.duration,
          })}
          {@const tvLabel = tvLink.deviceName?.trim() || 'TV'}
          {@const rowFavicons =
            src.favicon_candidates.length > 0
              ? src.favicon_candidates
              : src.is_current && currentFeedId === src.feed_id
                ? currentFaviconCandidates
                : []}
          <li class="linked-source-row" class:is-current={src.is_current}>
            <CollapsibleThumb
              src={srcDearrow.thumbnailUrl}
              fallbackSrc={srcThumbFallback}
              class="linked-source-thumb"
            />
            <div class="linked-source-row-main">
              <div class="linked-source-row-top">
                {#if src.feed_id}
                  <a
                    class="linked-source-row-feed"
                    href={`/?status=all&feed=${encodeURIComponent(src.feed_id)}`}
                    onclick={() => popover.close(false)}
                  >
                    {#if rowFavicons.length > 0}
                      <FeedFavicon title={label} candidates={rowFavicons} size="sm" />
                    {/if}
                    <span>{label}</span>
                  </a>
                {:else}
                  <span class="linked-source-row-feed">
                    {#if rowFavicons.length > 0}
                      <FeedFavicon title={label} candidates={rowFavicons} size="sm" />
                    {/if}
                    <span>{label}</span>
                  </span>
                {/if}
                <span class="badge badge-kind">{formatTag}</span>
                {#if src.is_current}
                  <span class="badge">Current</span>
                {/if}
              </div>
              <div class="linked-source-row-sub">
                <span class="linked-source-row-title">{srcDearrow.title}</span>
                {#if dur || originLabel}
                  <span class="linked-source-row-meta">
                    {#if dur}{dur}{/if}
                    {#if dur && originLabel} · {/if}
                    {#if originLabel}{originLabel}{/if}
                  </span>
                {/if}
              </div>
            </div>

            <div class="linked-source-row-actions">
              {#if extHref}
                <a
                  class="btn btn-small btn-quiet"
                  href={extHref}
                  target={tvLink.canCast ? undefined : '_blank'}
                  rel="noopener noreferrer"
                  title={tvLink.canCast ? `Cast ${accessibleLabel} to ${tvLabel}` : `Open ${accessibleLabel}`}
                  aria-label={tvLink.canCast
                    ? `Cast ${accessibleLabel} to ${tvLabel}`
                    : `Open ${accessibleLabel} source (opens in new tab)`}
                  onclick={tvLink.onclick
                    ? (e) => {
                        tvLink.onclick?.(e);
                        if (e.defaultPrevented) {
                          popover.close(false);
                          onBeforeCast?.();
                        }
                      }
                    : undefined}
                >
                  {#if tvLink.canCast}
                    <Icons name="tv" size={13} />
                    <span>Cast</span>
                  {:else}
                    ↗
                  {/if}
                </a>
              {/if}
              {#if !src.is_current}
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-danger-quiet"
                  disabled={busy}
                  aria-label={`Unlink ${accessibleLabel}`}
                  onclick={() => void handleUnlink(src.entry_id, accessibleLabel)}
                >
                  Unlink
                </button>
              {/if}
            </div>
          </li>
        {/each}
      </ul>

      <div class="linked-sources-panel-foot">
        {#if canLinkMore}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            disabled={busy}
            onclick={handleOpenLink}
          >
            Link another…
          </button>
        {/if}
        <button
          type="button"
          class="btn btn-small btn-ghost btn-danger-quiet"
          disabled={busy}
          onclick={() => void handleSplit()}
        >
          Split this entry
        </button>
      </div>
    </section>
  </div>
</div>

<style>
  .linked-sources-inline {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem 0.45rem;
    max-width: 100%;
  }

  .linked-source-pill {
    display: inline-flex;
    align-items: center;
    gap: 0.2rem;
    max-width: 100%;
    padding: 0.1rem 0.42rem;
    background: var(--badge-bg);
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-size: 0.8rem;
    color: var(--ink-soft);
    line-height: 1.3;
    overflow-wrap: anywhere;
  }

  .linked-source-pill.is-current {
    border-color: var(--control-border);
    color: var(--ink);
  }

  .linked-source-feed {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    min-width: 0;
    max-width: 100%;
    min-height: 24px;
    color: inherit;
    text-decoration: none;
    overflow-wrap: anywhere;
  }

  a.linked-source-feed:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .linked-source-kind {
    color: var(--ink-faint);
    font-size: 0.75rem;
  }

  .linked-source-ext {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    min-width: 24px;
    min-height: 24px;
    flex-shrink: 0;
    color: var(--ink-faint);
    text-decoration: none;
    border-radius: 2px;
  }

  .linked-source-ext:hover {
    color: var(--accent);
    background: var(--paper-deep);
  }

  .linked-sources-menu {
    position: relative;
    display: inline-flex;
  }

  .linked-sources-trigger {
    anchor-name: --linked-sources-trigger;
    transition: none;
  }

  .btn-ghost.linked-sources-trigger.is-open,
  .btn-ghost.linked-sources-trigger.is-open:hover,
  .btn-ghost.linked-sources-trigger.is-open:focus-visible {
    background: var(--ink);
    border-color: var(--ink);
    color: var(--paper);
  }

  .linked-sources-panel {
    position: fixed;
    inset: 6rem auto auto var(--page-gutter);
    margin: 0;
    width: min(24rem, calc(100vw - 1.5rem));
    max-height: min(70dvh, calc(100dvh - 3rem));
    overflow-y: auto;
    color: var(--ink);
    background: var(--paper-deep);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    padding: 0.8rem 0.9rem;
    box-shadow: 0 12px 32px var(--shadow-art);
  }

  @supports (anchor-name: --linked-sources-trigger) and (top: anchor(bottom)) {
    .linked-sources-panel {
      position-anchor: --linked-sources-trigger;
      inset: auto;
      top: calc(anchor(bottom) + 0.35rem);
      left: anchor(left);
      position-try-fallbacks: flip-inline, flip-block;
    }
  }

  .linked-sources-panel:focus {
    outline: none;
  }

  .linked-sources-panel:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }

  .linked-sources-panel-head {
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-soft);
    padding-bottom: 0.45rem;
    margin-bottom: 0.5rem;
    border-bottom: 1px solid var(--rule);
  }

  .linked-sources-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 0.55rem;
  }

  .linked-source-row {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 0.5rem;
    padding-bottom: 0.55rem;
    border-bottom: 1px solid var(--rule-soft);
  }

  .linked-source-row:last-child {
    padding-bottom: 0;
    border-bottom: none;
  }

  .linked-source-row-main {
    min-width: 0;
    flex: 1;
    display: flex;
    flex-direction: column;
    gap: 0.2rem;
  }

  .linked-source-row-top {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
  }

  .linked-source-row-feed {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
    min-height: 24px;
    max-width: 100%;
    font-weight: 600;
    font-size: 0.85rem;
    color: var(--ink);
    text-decoration: none;
    overflow-wrap: anywhere;
  }

  .linked-source-row :global(.linked-source-thumb) {
    --collapsible-thumb-width: 3rem;
    --collapsible-thumb-height: 2.15rem;
    margin-top: 0.1rem;
  }

  a.linked-source-row-feed:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .linked-source-row-sub {
    display: flex;
    flex-direction: column;
    gap: 0.1rem;
    font-size: 0.78rem;
    color: var(--ink-soft);
  }

  .linked-source-row-title {
    overflow-wrap: break-word;
  }

  .linked-source-row-meta {
    font-family: var(--mono);
    font-size: 0.72rem;
    color: var(--ink-faint);
  }

  .linked-source-row-actions {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    flex-shrink: 0;
  }

  .linked-sources-panel-foot {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.45rem;
    margin-top: 0.7rem;
    padding-top: 0.6rem;
    border-top: 1px solid var(--rule);
  }

  @media (pointer: coarse) {
    .linked-source-feed,
    .linked-source-ext,
    .linked-source-row-feed {
      min-height: 44px;
    }
    .linked-source-ext {
      min-width: 44px;
    }
  }

  @media (max-width: 880px) {
    .linked-sources-menu {
      position: static;
    }
    .linked-sources-panel {
      left: 0.75rem;
      right: 0.75rem;
      width: auto;
      max-width: none;
      position-try-fallbacks: flip-block;
    }
  }
</style>
