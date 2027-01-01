<script lang="ts">
  import { Popover } from 'bits-ui';
  import { untrack } from 'svelte';
  import type {
    ReaderRebroadcastEdition,
    ReaderRebroadcastInfo,
    ReaderStandaloneRebroadcast,
  } from '../../lib/api/types';
  import { formatShortDate } from '../../lib/utils/format';
  import {
    buildEditionReaderHref,
    formatRebroadcastEditionMeta,
  } from '../../lib/utils/rebroadcast';

  interface Props {
    rebroadcast?: ReaderRebroadcastInfo | null;
    standalone?: ReaderStandaloneRebroadcast | null;
    returnTo: string;
    busy: boolean;
    canLinkEdition?: boolean;
    onUnlinkEntry: (entryId?: string) => void | Promise<void>;
    onDismissCue: () => void | Promise<void>;
    onOpenLinkModal: (triggerEl: HTMLElement | null) => void;
  }

  let {
    rebroadcast = null,
    standalone = null,
    returnTo,
    busy,
    canLinkEdition = true,
    onUnlinkEntry,
    onDismissCue,
    onOpenLinkModal,
  }: Props = $props();

  let popoverEl = $state<HTMLElement | null>(null);
  let triggerEl = $state<HTMLElement | null>(null);
  let open = $state(false);
  let pendingRestoreFocus = false;

  function closePopover(restoreFocus = false): void {
    pendingRestoreFocus = restoreFocus;
    open = false;
  }

  let editions = $derived(rebroadcast?.editions ?? []);
  let hasChain = $derived(Boolean(rebroadcast && editions.length >= 2));
  let currentEdition = $derived(editions.find((ed) => ed.is_current) ?? null);
  let originalEditionId = $derived(editions[0]?.entry_id ?? null);
  let newestFirstEditions = $derived(editions.toReversed());
  let newerUnconsumed = $derived(rebroadcast?.newer_unconsumed_edition ?? null);

  let currentDateLabel = $derived(
    currentEdition?.published_at ? formatShortDate(currentEdition.published_at) : null,
  );
  let originalDateLabel = $derived(
    rebroadcast?.original_published_at ? formatShortDate(rebroadcast.original_published_at) : null,
  );
  let newerDateLabel = $derived(
    newerUnconsumed?.published_at ? formatShortDate(newerUnconsumed.published_at) : null,
  );
  let notesFallbackDateLabel = $derived(
    rebroadcast?.notes_fallback_published_at
      ? formatShortDate(rebroadcast.notes_fallback_published_at)
      : null,
  );

  $effect(() => {
    void rebroadcast?.resolved_entry_id;
    untrack(() => {
      closePopover(false);
    });
  });

  function editionHref(ed: ReaderRebroadcastEdition): string {
    return buildEditionReaderHref(ed.entry_id, {
      isLatest: ed.is_latest,
      returnTo,
    });
  }

  async function handleUnlinkCurrent(): Promise<void> {
    if (busy) return;
    closePopover(false);
    await onUnlinkEntry();
  }

  function handleOpenLink(): void {
    closePopover(false);
    onOpenLinkModal(triggerEl);
  }
</script>

{#if hasChain && rebroadcast}
  <div
    class="reader-rebroadcast-bar"
    class:is-redirected={rebroadcast.redirected_to_latest}
    class:is-newer-hint={Boolean(!currentEdition?.is_latest && newerUnconsumed)}
    role="group"
    aria-label="Episode editions"
  >
    <div class="reader-rebroadcast-summary">
      {#if rebroadcast.redirected_to_latest}
        <span
          class="badge"
          class:badge-rebroadcast={!currentEdition?.has_updates}
          class:badge-rebroadcast-updated={Boolean(currentEdition?.has_updates)}
        >
          {currentEdition?.has_updates ? 'Updated edition' : 'Latest edition'}
        </span>
        <span class="reader-rebroadcast-copy">
          Showing latest edition{#if currentDateLabel}({currentDateLabel}){/if}{#if
            originalDateLabel
          }
            · Originally aired {originalDateLabel}
          {/if}
        </span>
      {:else if !currentEdition?.is_latest && newerUnconsumed}
        <span
          class="badge"
          class:badge-rebroadcast={!newerUnconsumed.has_updates}
          class:badge-rebroadcast-updated={newerUnconsumed.has_updates}
        >
          {newerUnconsumed.has_updates ? 'Updated edition available' : 'Newer edition available'}
        </span>
        <span class="reader-rebroadcast-copy">
          {#if newerDateLabel}
            Rebroadcasted {newerDateLabel}
          {:else}
            A newer edition of this episode is available
          {/if}
        </span>
      {:else if !currentEdition?.is_latest}
        <span class="reader-rebroadcast-copy">
          Viewing
          {currentEdition?.entry_id === originalEditionId ? 'original' : 'earlier'} edition{#if
            currentDateLabel
          }
            ({currentDateLabel})
          {/if}
        </span>
      {:else}
        <span
          class="badge"
          class:badge-rebroadcast={!currentEdition?.has_updates}
          class:badge-rebroadcast-updated={Boolean(currentEdition?.has_updates)}
        >
          {currentEdition?.has_updates ? 'Updated rebroadcast' : 'Rebroadcast'}
        </span>
        <span class="reader-rebroadcast-copy">
          {#if originalDateLabel}
            Originally aired {originalDateLabel}
          {:else}
            {editions.length} editions in feed
          {/if}
        </span>
      {/if}
      {#if rebroadcast.notes_fallback_entry_id}
        <span class="reader-rebroadcast-notes-fallback">
          · Showing fuller show notes from
          {#if notesFallbackDateLabel}
            the {notesFallbackDateLabel} edition
          {:else}
            another edition
          {/if}
        </span>
      {/if}
    </div>

    <div class="reader-rebroadcast-actions">
      {#if !currentEdition?.is_latest && newerUnconsumed}
        <a
          class="btn btn-small btn-ghost reader-rebroadcast-latest-link"
          href={buildEditionReaderHref(newerUnconsumed.entry_id, {
            isLatest: true,
            returnTo,
          })}
        >
          Open latest →
        </a>
      {/if}

      <div class="popover-menu">
        <Popover.Root bind:open>
          <Popover.Trigger
            bind:ref={triggerEl}
            type="button"
            class={`btn btn-small btn-ghost popover-trigger rebroadcast-editions-trigger${open ? ' is-open' : ''}`}
            disabled={busy}
          >
            Editions ({editions.length})
          </Popover.Trigger>

          <Popover.Portal to="#roche-main">
            <Popover.Content
              bind:ref={popoverEl}
              id="roche-rebroadcast-editions-popover"
              class="popover-panel rebroadcast-editions-panel"
              side="bottom"
              align="end"
              sideOffset={6}
              collisionPadding={12}
              strategy="fixed"
              trapFocus={false}
              aria-label="Manage episode editions"
              onOpenAutoFocus={(e) => {
                e.preventDefault();
                popoverEl?.focus();
              }}
              onCloseAutoFocus={(e) => {
                if (!pendingRestoreFocus) {
                  e.preventDefault();
                }
                pendingRestoreFocus = false;
              }}
              onEscapeKeydown={() => {
                pendingRestoreFocus = true;
              }}
            >
              <div class="rebroadcast-panel-head">
                <span>Editions ({editions.length})</span>
              </div>

              <ul class="rebroadcast-editions-list">
                {#each newestFirstEditions as ed (ed.entry_id)}
                  {@const metaText = formatRebroadcastEditionMeta(ed)}
                  {@const isOriginal = ed.entry_id === originalEditionId}
                  <li class="rebroadcast-edition-row" class:is-current={ed.is_current}>
                    {#if ed.is_current}
                      <div class="rebroadcast-edition-main">
                        <div class="rebroadcast-edition-title">{ed.title}</div>
                        <div class="rebroadcast-edition-meta">
                          {#if metaText}<span>{metaText}</span>{/if}
                          <span class="badge">Viewing</span>
                          {#if ed.is_latest}<span class="badge">Latest</span>{/if}
                          {#if isOriginal}<span class="badge">Original</span>{/if}
                          {#if ed.has_updates}
                            <span class="badge badge-rebroadcast-updated">Updated</span>
                          {/if}
                          {#if ed.is_consumed}<span class="badge">Finished</span>{/if}
                        </div>
                      </div>
                    {:else}
                      <a
                        class="rebroadcast-edition-link"
                        href={editionHref(ed)}
                        onclick={() => closePopover(false)}
                      >
                        <span class="rebroadcast-edition-title">{ed.title}</span>
                        <span class="rebroadcast-edition-meta">
                          {#if metaText}<span>{metaText}</span>{/if}
                          {#if ed.is_latest}<span class="badge">Latest</span>{/if}
                          {#if isOriginal}<span class="badge">Original</span>{/if}
                          {#if ed.has_updates}
                            <span class="badge badge-rebroadcast-updated">Updated</span>
                          {/if}
                          {#if ed.is_consumed}<span class="badge">Finished</span>{/if}
                        </span>
                      </a>
                    {/if}
                  </li>
                {/each}
              </ul>

              <div class="rebroadcast-panel-foot">
                {#if canLinkEdition}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost"
                    disabled={busy}
                    onclick={handleOpenLink}
                  >
                    Link edition…
                  </button>
                {/if}
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-danger-quiet"
                  disabled={busy}
                  onclick={() => void handleUnlinkCurrent()}
                >
                  Not a rebroadcast
                </button>
              </div>
            </Popover.Content>
          </Popover.Portal>
        </Popover.Root>
      </div>

      {#if rebroadcast.redirected_to_latest}
        <button
          type="button"
          class="btn btn-small btn-quiet btn-danger-quiet"
          disabled={busy}
          onclick={() => void handleUnlinkCurrent()}
        >
          Not a rebroadcast
        </button>
      {/if}
    </div>
  </div>
{:else if standalone}
  <div class="reader-rebroadcast-bar is-standalone" role="group" aria-label="Rebroadcast notice">
    <div class="reader-rebroadcast-summary">
      <span
        class="badge"
        class:badge-rebroadcast={!standalone.has_updates}
        class:badge-rebroadcast-updated={standalone.has_updates}
      >
        {standalone.has_updates ? 'Updated rebroadcast' : 'Rebroadcast'}
      </span>
      <span class="reader-rebroadcast-copy">
        {#if standalone.original_air_hint}
          Originally aired {standalone.original_air_hint}
        {:else}
          Original episode not in this feed archive
        {/if}
      </span>
    </div>

    <div class="reader-rebroadcast-actions">
      {#if canLinkEdition}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          disabled={busy}
          onclick={(e) => onOpenLinkModal(e.currentTarget)}
        >
          Link original…
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-quiet"
        disabled={busy}
        aria-label="Dismiss rebroadcast label"
        onclick={() => void onDismissCue()}
      >
        Dismiss
      </button>
    </div>
  </div>
{/if}

<style>
  .reader-rebroadcast-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 0.75rem;
    margin: -0.35rem 0 1.2rem;
    padding: 0.55rem 0.75rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-size: 0.84rem;
    color: var(--ink-soft);
  }

  .reader-rebroadcast-bar.is-redirected,
  .reader-rebroadcast-bar.is-newer-hint {
    border-left: 3px solid var(--accent);
  }

  .reader-rebroadcast-bar.is-standalone {
    background: transparent;
    border-style: dashed;
  }

  .reader-rebroadcast-summary {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem 0.55rem;
    min-width: 0;
  }

  .reader-rebroadcast-copy {
    color: var(--ink-soft);
    line-height: 1.35;
  }

  .reader-rebroadcast-notes-fallback {
    color: var(--ink-faint);
    font-style: italic;
    line-height: 1.35;
  }

  .reader-rebroadcast-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
    flex-shrink: 0;
  }

  .reader-rebroadcast-latest-link {
    text-decoration: none;
  }

  :global(.rebroadcast-editions-panel) {
    --popover-width: 24rem;
    --popover-padding: 0.8rem 0.9rem;
  }

  .rebroadcast-panel-head {
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-soft);
    padding-bottom: 0.45rem;
    border-bottom: 1px solid var(--rule);
  }

  .rebroadcast-editions-list {
    list-style: none;
    margin: 0.5rem 0 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 0.35rem;
    max-height: 18rem;
    overflow-y: auto;
  }

  .rebroadcast-edition-row {
    border: 1px solid transparent;
    border-radius: 2px;
  }

  .rebroadcast-edition-row.is-current {
    background: var(--paper);
    border-color: var(--rule);
  }

  .rebroadcast-edition-main,
  .rebroadcast-edition-link {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
    padding: 0.45rem 0.55rem;
    text-decoration: none;
    color: inherit;
    border-radius: 2px;
  }

  .rebroadcast-edition-link:hover {
    background: var(--paper);
  }

  @media (pointer: coarse) {
    .rebroadcast-edition-link {
      min-height: 44px;
      justify-content: center;
    }
  }

  .rebroadcast-edition-link:hover .rebroadcast-edition-title {
    color: var(--accent);
  }

  .rebroadcast-edition-title {
    font-size: 0.84rem;
    font-weight: 600;
    color: var(--ink);
    line-height: 1.3;
    overflow-wrap: anywhere;
  }

  .rebroadcast-edition-meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.3rem;
    font-size: 0.74rem;
    color: var(--ink-soft);
  }

  .rebroadcast-panel-foot {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.4rem;
    margin-top: 0.65rem;
    padding-top: 0.55rem;
    border-top: 1px solid var(--rule);
  }
</style>
