<script lang="ts">
  import { onDestroy, tick } from 'svelte';
  import { modals } from '../../lib/stores/modals.svelte';
  import { extractDisplayHost, safeHttpHref } from '../../lib/utils/format';
  import type { ReaderLinksController } from '../../lib/utils/readerLinks.svelte';
  import Icons from '../Icons.svelte';
  import ModalDialog from '../ModalDialog.svelte';

  interface Props {
    links: ReaderLinksController;
    fallbackFocusEl?: HTMLElement | null;
  }

  let { links, fallbackFocusEl = null }: Props = $props();

  let primaryActionEl = $state<HTMLElement | null>(null);
  let openExternalEl = $state<HTMLAnchorElement | null>(null);
  let returnAnchorEl = $state<HTMLAnchorElement | null>(null);
  let wasLoading = false;

  let open = $derived(links.activeMode === 'sheet' && Boolean(links.activeHref));
  let safeHref = $derived(safeHttpHref(links.activeHref));
  let host = $derived(extractDisplayHost(safeHref));
  let libState = $derived(links.libraryState);

  let knownTitle = $derived(links.lookup?.found ? (links.lookup.title?.trim() || null) : null);
  let anchorText = $derived.by(() => {
    const text = links.activeAnchorText.trim();
    if (!text) return null;
    if (safeHref && text === safeHref) return null;
    return text;
  });
  let primaryTitle = $derived(knownTitle ?? anchorText);
  let secondaryAnchorLabel = $derived(
    knownTitle && anchorText && knownTitle.toLowerCase() !== anchorText.toLowerCase()
      ? anchorText
      : null,
  );
  let queueLabel = $derived(
    links.actionBusy
      ? 'Saving…'
      : links.isVideoLink
        ? 'Add to Video Queue'
        : 'Add to Queue',
  );

  $effect(() => {
    modals.setReaderLinkSheetOpen(open);
    if (open && links.activeAnchorEl) {
      returnAnchorEl = links.activeAnchorEl;
    }
  });

  // When an uncached lookup resolves while the sheet is open, move focus cleanly to the
  // newly-enabled primary CTA if the user hasn't already focused another action button.
  $effect(() => {
    const isLoading = open && libState === 'loading';
    if (open && wasLoading && !isLoading) {
      void tick().then(() => {
        if (!open) return;
        const active = typeof document !== 'undefined' ? document.activeElement : null;
        const userFocusedExplicitAction =
          active instanceof HTMLElement &&
          active.closest('.link-sheet-actions') !== null &&
          active !== openExternalEl;
        if (!userFocusedExplicitAction) {
          (primaryActionEl ?? openExternalEl)?.focus({ preventScroll: true });
        }
      });
    }
    wasLoading = isLoading;
  });

  onDestroy(() => {
    modals.setReaderLinkSheetOpen(false);
  });

  function handleOpen(): void {
    void tick().then(() => {
      (primaryActionEl ?? openExternalEl)?.focus({ preventScroll: true });
    });
  }

  function closeSheet(): void {
    if (returnAnchorEl) {
      links.suppressNextFocusOn(returnAnchorEl);
    }
    links.close();
  }
</script>

<ModalDialog
  {open}
  id="roche-reader-link-sheet"
  titleId="roche-reader-link-sheet-title"
  describedBy={safeHref ? 'roche-reader-link-sheet-url' : undefined}
  title={host || 'Link Actions'}
  closeLabel="Close link actions"
  dialogClass="reader-link-sheet-dialog"
  bodyClass="reader-link-sheet-body"
  busy={links.actionBusy}
  returnFocusEl={returnAnchorEl}
  {fallbackFocusEl}
  preventScrollOnRestore
  onOpen={handleOpen}
  onClose={closeSheet}
>
  <div class="link-sheet-header">
    <div class="link-sheet-badges">
      {#if libState === 'loading'}
        <span class="badge">Checking library…</span>
      {:else if libState === 'lookup_error'}
        <span class="badge link-sheet-badge-error" role="status">Could not check library</span>
      {:else if libState === 'self'}
        <span class="badge">Current article</span>
      {:else if libState === 'in_queue'}
        <span class="badge badge-started">✓ In Queue</span>
      {:else if libState === 'finished'}
        <span class="badge badge-finished">
          {links.isVideoLink ? '✓ Watched' : '✓ Finished'}
        </span>
      {:else if libState === 'in_inbox'}
        <span class="badge">In Inbox</span>
      {:else if libState === 'dismissed'}
        <span class="badge badge-dismissed">Dismissed</span>
      {:else if libState === 'existing_other'}
        <span class="badge">In Library</span>
      {/if}
      {#if links.lookup?.found && links.lookup.feed_title}
        <span class="link-sheet-source">{links.lookup.feed_title}</span>
      {/if}
    </div>

    {#if primaryTitle}
      <p class="link-sheet-title">{primaryTitle}</p>
    {/if}
    {#if secondaryAnchorLabel}
      <p class="link-sheet-anchor-context">Link text: “{secondaryAnchorLabel}”</p>
    {/if}
    {#if safeHref}
      <p id="roche-reader-link-sheet-url" class="link-sheet-url">{safeHref}</p>
    {/if}
  </div>

  <div class="link-sheet-actions">
    {#if libState === 'loading'}
      <button
        type="button"
        class="btn btn-primary link-sheet-btn"
        disabled
        aria-busy="true"
      >
        Checking library…
      </button>
    {:else if libState === 'lookup_error'}
      <button
        bind:this={primaryActionEl}
        type="button"
        class="btn btn-primary link-sheet-btn"
        onclick={() => links.retryLookup()}
      >
        Retry
      </button>
    {:else if libState === 'not_in_library'}
      <button
        bind:this={primaryActionEl}
        type="button"
        class="btn btn-primary link-sheet-btn"
        disabled={links.actionBusy}
        onclick={() => void links.queueCurrentLink({ closeOnSuccess: true })}
      >
        {queueLabel}
      </button>
    {:else if libState === 'in_queue'}
      {#if links.readerHref}
        <a
          bind:this={primaryActionEl}
          class="btn btn-primary link-sheet-btn"
          href={links.readerHref}
          onclick={closeSheet}
        >
          Open in Reader
        </a>
      {/if}
      {#if !links.alreadyHasOrigin && links.hasValidOrigin}
        <button
          type="button"
          class="btn btn-ghost link-sheet-btn"
          disabled={links.actionBusy}
          onclick={() => void links.noteFoundHere({ closeOnSuccess: true })}
        >
          {links.actionBusy ? 'Saving…' : 'Note “Found in this article”'}
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-ghost btn-danger-quiet link-sheet-btn"
        disabled={links.actionBusy}
        onclick={() => void links.removeCurrentLinkFromQueue({ closeOnSuccess: true })}
      >
        {links.actionBusy ? 'Removing…' : 'Remove from Queue'}
      </button>
    {:else if libState === 'in_inbox' || libState === 'dismissed' || libState === 'existing_other'}
      <button
        bind:this={primaryActionEl}
        type="button"
        class="btn btn-primary link-sheet-btn"
        disabled={links.actionBusy}
        onclick={() => void links.queueCurrentLink({ closeOnSuccess: true })}
      >
        {queueLabel}
      </button>
      {#if links.readerHref}
        <a
          class="btn btn-ghost link-sheet-btn"
          href={links.readerHref}
          onclick={closeSheet}
        >
          Open in Reader
        </a>
      {/if}
    {:else if libState === 'finished'}
      {#if links.readerHref}
        <a
          bind:this={primaryActionEl}
          class="btn btn-primary link-sheet-btn"
          href={links.readerHref}
          onclick={closeSheet}
        >
          Open in Reader
        </a>
      {/if}
      <button
        type="button"
        class="btn btn-ghost link-sheet-btn"
        disabled={links.actionBusy}
        onclick={() => void links.queueCurrentLink({ closeOnSuccess: true })}
      >
        {links.actionBusy ? 'Saving…' : 'Re-add to Queue'}
      </button>
    {/if}

    {#if links.canCastToTv}
      <button
        type="button"
        class="btn btn-ghost link-sheet-btn"
        onclick={() => void links.castCurrentLinkToTv()}
      >
        <Icons name="tv" />
        <span>Cast to {links.activeTvLabel}</span>
      </button>
    {/if}

    {#if safeHref}
      <a
        bind:this={openExternalEl}
        class="btn btn-ghost link-sheet-btn"
        href={safeHref}
        target="_blank"
        rel="noopener noreferrer"
        onclick={closeSheet}
      >
        Open Link ↗<span class="sr-only"> (opens in new tab)</span>
      </a>
      <button
        type="button"
        class="btn btn-ghost link-sheet-btn"
        onclick={() => void links.copyCurrentLink()}
      >
        {links.copied ? 'Copied Link' : 'Copy Link'}
      </button>
    {/if}
  </div>
</ModalDialog>

<style>
  :global(.reader-link-sheet-dialog) {
    width: min(26rem, calc(100vw - 1.5rem));
  }

  :global(.reader-link-sheet-body) {
    display: flex;
    flex-direction: column;
    gap: 0.9rem;
  }

  .link-sheet-header {
    display: flex;
    flex-direction: column;
    gap: 0.35rem;
  }

  .link-sheet-badges {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }

  .link-sheet-badge-error {
    color: var(--status-danger);
    border-color: var(--status-danger);
  }

  .link-sheet-source {
    font-size: 0.78rem;
    color: var(--ink-soft);
  }

  .link-sheet-title {
    margin: 0;
    font-family: var(--display);
    font-size: 1.02rem;
    line-height: 1.3;
    color: var(--ink);
    overflow-wrap: break-word;
  }

  .link-sheet-anchor-context {
    margin: 0;
    font-size: 0.8rem;
    color: var(--ink-soft);
    line-height: 1.35;
  }

  .link-sheet-url {
    margin: 0;
    font-family: var(--mono);
    font-size: 0.75rem;
    line-height: 1.4;
    color: var(--ink-faint);
    word-break: break-all;
    display: -webkit-box;
    -webkit-line-clamp: 3;
    line-clamp: 3;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  .link-sheet-actions {
    display: flex;
    flex-direction: column;
    gap: 0.45rem;
  }

  .link-sheet-btn {
    width: 100%;
    min-height: 44px;
    justify-content: center;
  }

  @media (max-width: 600px) {
    :global(.reader-link-sheet-dialog) {
      width: 100%;
      max-width: 100%;
      margin-top: auto;
      margin-bottom: 0;
      border-bottom-left-radius: 0;
      border-bottom-right-radius: 0;
      border-bottom: 0;
      border-inline: 0;
    }
  }
</style>
