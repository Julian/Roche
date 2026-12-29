<script lang="ts">
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { formatPlaybackClock, safeHttpHref } from '../lib/utils/format';
  import { resolveYoutubeThumbnailFallback } from '../lib/utils/thumbnails';
  import FallbackImg from './FallbackImg.svelte';
  import Icons from './Icons.svelte';
  import ModalDialog from './ModalDialog.svelte';

  let conflict = $derived(smartTube.pendingConflict);
  let current = $derived(conflict?.currentPlayback ?? null);
  let requested = $derived(conflict?.requested ?? null);

  let currentDearrow = $derived(
    current ? dearrow.resolveByVideoId(current.videoId, current.title) : null,
  );
  let currentFallbackThumb = $derived(
    current ? resolveYoutubeThumbnailFallback(null, current.videoId) : null,
  );
  let currentTitle = $derived(currentDearrow?.title ?? current?.title ?? 'Playing on TV');
  let requestedDearrow = $derived(
    requested ? dearrow.resolveByVideoId(requested.videoId, requested.title) : null,
  );
  let requestedTitle = $derived(requestedDearrow?.title ?? requested?.title ?? 'Video');

  let timeSummary = $derived(
    current ? formatPlaybackClock(current.currentTime, current.duration) : null,
  );
  let canOpenInRoche = $derived(
    Boolean(
      requested?.itemId &&
        !(router.route.name === 'reader' && router.route.id === requested.itemId),
    ),
  );

  let statusLabel = $derived(
    current?.state === 'paused'
      ? 'Paused on TV'
      : current?.state === 'buffering'
        ? 'Loading on TV'
        : 'Playing on TV',
  );

  let busy = $state(false);

  async function handleReplace(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await smartTube.confirmConflictReplace();
    } finally {
      busy = false;
    }
  }

  async function handleQueue(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await smartTube.confirmConflictQueue();
    } finally {
      busy = false;
    }
  }

  function handleOpenLocally(): void {
    const itemId = requested?.itemId ?? null;
    const openInApp = canOpenInRoche && itemId !== null;
    const rawUrl = smartTube.confirmConflictOpenLocally();
    if (openInApp) {
      router.navigate(`/reader/${encodeURIComponent(itemId)}`);
      return;
    }
    const safeUrl = safeHttpHref(rawUrl);
    if (safeUrl && typeof window !== 'undefined') {
      window.open(safeUrl, '_blank', 'noopener,noreferrer');
    }
  }
</script>

<ModalDialog
  open={conflict !== null}
  id="roche-tv-conflict-dialog"
  titleId="roche-tv-conflict-title"
  describedBy="roche-tv-conflict-desc"
  title={conflict ? `${conflict.deviceName} is already playing` : 'TV is already playing'}
  closeLabel="Cancel casting"
  dialogClass="roche-tv-conflict-modal"
  {busy}
  onClose={() => smartTube.dismissConflict()}
>
  {#if conflict && current && requested}
    <p id="roche-tv-conflict-desc" class="conflict-intro">
      Casting <strong>{requestedTitle}</strong> will replace what is currently on
      <strong>{conflict.deviceName}</strong>.
    </p>

    <section class="conflict-now-playing" aria-label="Currently playing on TV">
      <FallbackImg
        src={currentDearrow?.thumbnailUrl ?? currentFallbackThumb}
        fallbackSrc={currentDearrow?.fallbackThumbnailUrl ?? currentFallbackThumb}
        class="conflict-thumb"
        draggable={false}
      />
      <div class="conflict-meta">
        <div class="conflict-badges">
          <span class="badge conflict-status-badge">
            <Icons name="tv" />
            <span>{statusLabel}</span>
          </span>
          {#if current.origin === 'external'}
            <span class="badge">Started outside Roche</span>
          {/if}
        </div>
        <div class="conflict-current-title">{currentTitle}</div>
        {#if current.channel || timeSummary}
          <div class="conflict-current-sub">
            {#if current.channel}
              <span>{current.channel}</span>
            {/if}
            {#if current.channel && timeSummary}
              <span aria-hidden="true">·</span>
            {/if}
            {#if timeSummary}
              <span class="conflict-time">{timeSummary}</span>
            {/if}
          </div>
        {/if}
      </div>
    </section>

    <div class="conflict-actions">
      <div class="conflict-actions-safe">
        <button
          type="button"
          class="btn btn-primary"
          disabled={busy}
          onclick={() => void handleQueue()}
        >
          Add to TV queue
        </button>
        <button
          type="button"
          class="btn btn-ghost"
          disabled={busy}
          onclick={handleOpenLocally}
        >
          {canOpenInRoche ? 'Open in Roche' : 'Open on YouTube'}
        </button>
        <button
          type="button"
          class="btn btn-ghost"
          disabled={busy}
          onclick={() => smartTube.dismissConflict()}
        >
          Cancel
        </button>
      </div>
      <button
        type="button"
        class="btn btn-danger"
        disabled={busy}
        onclick={() => void handleReplace()}
      >
        Replace &amp; play now
      </button>
    </div>
  {/if}
</ModalDialog>

<style>
  :global(.roche-tv-conflict-modal) {
    width: min(30rem, calc(100vw - 1.5rem));
  }

  .conflict-intro {
    margin: 0 0 0.85rem;
    font-size: 0.92rem;
    line-height: 1.5;
    color: var(--ink-soft);
    overflow-wrap: anywhere;
  }

  .conflict-now-playing {
    display: flex;
    align-items: flex-start;
    gap: 0.75rem;
    padding: 0.7rem 0.8rem;
    margin-bottom: 1rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .conflict-now-playing :global(.conflict-thumb) {
    width: 5.5rem;
    height: 3.1rem;
    aspect-ratio: 16 / 9;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    object-fit: cover;
    flex-shrink: 0;
  }

  .conflict-meta {
    min-width: 0;
    flex: 1 1 auto;
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
  }

  .conflict-badges {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
  }

  .conflict-status-badge {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    color: var(--accent);
    border-color: var(--accent);
  }

  .conflict-current-title {
    font-family: var(--display);
    font-size: 0.96rem;
    line-height: 1.3;
    color: var(--ink);
    overflow-wrap: anywhere;
  }

  .conflict-current-sub {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
    font-size: 0.78rem;
    color: var(--ink-faint);
  }

  .conflict-time {
    font-family: var(--mono);
    font-variant-numeric: tabular-nums;
  }

  .conflict-actions {
    display: flex;
    flex-direction: column;
    gap: 0.65rem;
  }

  .conflict-actions-safe {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  .conflict-actions > .btn-danger {
    align-self: flex-start;
  }
</style>
