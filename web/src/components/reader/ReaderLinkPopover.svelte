<script lang="ts">
  import {
    autoUpdate,
    computePosition,
    flip,
    offset,
    shift,
    type VirtualElement,
  } from '@floating-ui/dom';
  import { onDestroy, tick } from 'svelte';
  import type { ReaderLinksController } from '../../lib/utils/readerLinks.svelte';

  interface Props {
    links: ReaderLinksController;
  }

  let { links }: Props = $props();

  let popoverEl = $state<HTMLElement | null>(null);
  let posTop = $state<number>(0);
  let posLeft = $state<number>(12);
  let measured = $state(false);
  let refocusAfterStateSwap = false;

  let open = $derived(
    links.activeMode === 'popover' && Boolean(links.activeHref) && Boolean(links.activeRect),
  );
  let libState = $derived(links.libraryState);
  let queueCtaLabel = $derived(links.actionBusy ? 'Saving…' : '+ Queue');

  function readBottomDockHeight(): number {
    if (typeof window === 'undefined' || typeof document === 'undefined') return 0;
    const parsed = Number.parseFloat(
      window.getComputedStyle(document.documentElement).getPropertyValue('--bottom-dock-height'),
    );
    return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
  }

  $effect(() => {
    links.setPopoverEl(open ? popoverEl : null);
    if (!open || !popoverEl || typeof window === 'undefined') {
      measured = false;
      return;
    }

    const floatingEl = popoverEl;
    const anchorEl = links.activeAnchorEl;
    const fallbackRect = links.activeRect;
    if (!anchorEl && !fallbackRect) {
      measured = false;
      return;
    }

    const reference: HTMLElement | VirtualElement = anchorEl ?? {
      getBoundingClientRect: () => ({
        ...fallbackRect!,
        x: fallbackRect!.left,
        y: fallbackRect!.top,
      }),
    };

    let cancelled = false;
    const update = () => {
      if (anchorEl && !anchorEl.isConnected) {
        links.close();
        return;
      }
      const padding = {
        top: 10,
        right: 10,
        bottom: 10 + readBottomDockHeight(),
        left: 10,
      };
      void computePosition(reference, floatingEl, {
        strategy: 'fixed',
        placement: 'bottom-start',
        middleware: [offset(6), flip({ padding }), shift({ padding })],
      }).then(({ x, y }) => {
        if (cancelled) return;
        posLeft = Math.round(x);
        posTop = Math.round(y);
        measured = true;
      });
    };

    const stop = autoUpdate(reference, floatingEl, update);
    return () => {
      cancelled = true;
      stop();
    };
  });

  $effect(() => {
    if (!open) {
      refocusAfterStateSwap = false;
      return;
    }
    if (refocusAfterStateSwap && libState !== 'loading' && !links.actionBusy) {
      refocusAfterStateSwap = false;
      void tick().then(() => {
        if (!open || !popoverEl) return;
        const active = typeof document !== 'undefined' ? document.activeElement : null;
        if (active && popoverEl.contains(active)) return;
        const first = popoverEl.querySelector<HTMLElement>(
          'a[href], button:not([disabled])',
        );
        first?.focus({ preventScroll: true });
      });
    }
  });

  function captureFocusForSwap(e: MouseEvent): void {
    const active = typeof document !== 'undefined' ? document.activeElement : null;
    refocusAfterStateSwap =
      e.detail === 0 || Boolean(active && popoverEl && popoverEl.contains(active));
  }

  function handleRetryClick(e: MouseEvent): void {
    captureFocusForSwap(e);
    links.retryLookup();
  }

  function handleQueueClick(e: MouseEvent): void {
    captureFocusForSwap(e);
    void links.queueCurrentLink();
  }

  function handleNoteFoundClick(e: MouseEvent): void {
    captureFocusForSwap(e);
    void links.noteFoundHere();
  }

  function handleRemoveClick(e: MouseEvent): void {
    captureFocusForSwap(e);
    void links.removeCurrentLinkFromQueue();
  }

  onDestroy(() => {
    links.setPopoverEl(null);
  });
</script>

{#if open && links.activeHref}
  <div
    bind:this={popoverEl}
    class="reader-link-popover"
    class:is-measured={measured}
    role="group"
    aria-label="Inline link actions"
    style:top={`${posTop}px`}
    style:left={`${posLeft}px`}
    onpointerenter={links.handlePopoverPointerEnter}
    onpointerleave={links.handlePopoverPointerLeave}
    onfocusin={links.handlePopoverFocusIn}
    onfocusout={links.handlePopoverFocusOut}
  >
    {#if libState === 'loading'}
      <span class="reader-link-popover-status">Checking…</span>
    {:else if libState === 'lookup_error'}
      <span class="reader-link-popover-error" role="status">Lookup failed</span>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        onclick={handleRetryClick}
      >
        Retry
      </button>
    {:else if libState === 'self'}
      <span class="badge">Current article</span>
    {:else if libState === 'not_in_library'}
      <button
        type="button"
        class="btn btn-small btn-primary"
        disabled={links.actionBusy}
        title="Alt+Click any link to queue immediately"
        onclick={handleQueueClick}
      >
        {queueCtaLabel}
      </button>
    {:else if libState === 'in_queue'}
      <span class="badge badge-started">✓ In Queue</span>
      {#if links.readerHref}
        <a
          class="btn btn-small btn-ghost"
          href={links.readerHref}
          onclick={() => links.close()}
        >
          Open in Reader
        </a>
      {/if}
      {#if !links.alreadyHasOrigin && links.hasValidOrigin}
        <button
          type="button"
          class="btn btn-small btn-ghost"
          disabled={links.actionBusy}
          onclick={handleNoteFoundClick}
        >
          {links.actionBusy ? 'Saving…' : '+ Note found here'}
        </button>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-ghost btn-danger-quiet"
        disabled={links.actionBusy}
        title="Remove from Queue"
        aria-label="Remove from Queue"
        onclick={handleRemoveClick}
      >
        {links.actionBusy ? 'Removing…' : 'Remove'}
      </button>
    {:else if libState === 'in_inbox' || libState === 'dismissed' || libState === 'existing_other'}
      {#if libState === 'in_inbox'}
        <span class="badge">In Inbox</span>
      {:else if libState === 'dismissed'}
        <span class="badge badge-dismissed">Dismissed</span>
      {:else}
        <span class="badge">In Library</span>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-primary"
        disabled={links.actionBusy}
        onclick={handleQueueClick}
      >
        {queueCtaLabel}
      </button>
      {#if links.readerHref}
        <a
          class="btn btn-small btn-ghost"
          href={links.readerHref}
          onclick={() => links.close()}
        >
          Open in Reader
        </a>
      {/if}
    {:else if libState === 'finished'}
      <span class="badge badge-finished">
        {links.isVideoLink ? '✓ Watched' : '✓ Finished'}
      </span>
      {#if links.readerHref}
        <a
          class="btn btn-small btn-ghost"
          href={links.readerHref}
          onclick={() => links.close()}
        >
          Open in Reader
        </a>
      {/if}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        disabled={links.actionBusy}
        onclick={handleQueueClick}
      >
        {links.actionBusy ? 'Saving…' : '+ Re-queue'}
      </button>
    {/if}

    <button
      type="button"
      class="btn btn-small btn-ghost"
      onclick={() => void links.copyCurrentLink()}
    >
      {links.copied ? 'Copied' : 'Copy'}
    </button>
  </div>
{/if}

<style>
  .reader-link-popover {
    position: fixed;
    z-index: 85;
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.32rem;
    max-width: min(30rem, calc(100vw - 1.25rem));
    padding: 0.3rem 0.44rem;
    background: var(--paper-deep);
    color: var(--ink);
    border: 1px solid var(--control-border);
    border-radius: 3px;
    box-shadow: 0 8px 24px var(--shadow-art);
    opacity: 0;
    transition: opacity 90ms ease;
  }

  .reader-link-popover.is-measured {
    opacity: 1;
  }

  .reader-link-popover-status {
    font-size: 0.76rem;
    color: var(--ink-soft);
    padding-inline: 0.25rem;
  }

  .reader-link-popover-error {
    font-size: 0.76rem;
    color: var(--status-danger);
    padding-inline: 0.25rem;
  }
</style>
