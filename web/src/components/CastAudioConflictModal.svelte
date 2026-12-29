<script lang="ts">
  import { player } from '../lib/stores/player.svelte';
  import { formatPlaybackClock } from '../lib/utils/format';
  import FallbackImg from './FallbackImg.svelte';
  import Icons from './Icons.svelte';
  import ModalDialog from './ModalDialog.svelte';

  let conflict = $derived(player.castConflict);
  let remote = $derived(conflict?.remoteMedia ?? null);

  let timeSummary = $derived(
    remote ? formatPlaybackClock(remote.currentTime, remote.duration) : null,
  );

  let statusLabel = $derived(
    remote?.playerState === 'PAUSED' || remote?.isPaused
      ? 'Paused on device'
      : 'Playing on device',
  );

  let busy = $state(false);

  async function handleReplace(): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await player.confirmCastConflictReplace();
    } finally {
      busy = false;
    }
  }

  function handlePlayLocally(): void {
    player.confirmCastConflictPlayLocally();
  }
</script>

<ModalDialog
  open={conflict !== null}
  id="roche-cast-audio-conflict-dialog"
  titleId="roche-cast-audio-conflict-title"
  describedBy="roche-cast-audio-conflict-desc"
  title={conflict ? `${conflict.deviceName} is already playing` : 'Device is already playing'}
  closeLabel="Cancel audio replacement"
  dialogClass="roche-cast-conflict-modal"
  {busy}
  onClose={() => player.dismissCastConflict()}
>
  {#if conflict && remote}
    <p id="roche-cast-audio-conflict-desc" class="conflict-intro">
      Playing <strong>{conflict.requestedTitle}</strong> on
      <strong>{conflict.deviceName}</strong> will replace what is currently playing there.
    </p>

    <section class="conflict-now-playing" aria-label="Currently playing on Chromecast">
      {#if remote.artworkUrl}
        <FallbackImg
          src={remote.artworkUrl}
          fallbackSrc={null}
          class="conflict-artwork"
          draggable={false}
        />
      {:else}
        <div class="conflict-icon-box" aria-hidden="true">
          <Icons name="cast" />
        </div>
      {/if}
      <div class="conflict-meta">
        <div class="conflict-badges">
          <span class="badge conflict-status-badge">
            <Icons name="cast" />
            <span>{statusLabel}</span>
          </span>
          {#if remote.isExternal}
            <span class="badge">Started outside this tab</span>
          {/if}
        </div>
        <div class="conflict-current-title">{remote.title}</div>
        {#if remote.subtitle || timeSummary}
          <div class="conflict-current-sub">
            {#if remote.subtitle}
              <span>{remote.subtitle}</span>
            {/if}
            {#if remote.subtitle && timeSummary}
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
          onclick={handlePlayLocally}
        >
          {conflict.reason === 'play'
            ? 'Play in browser'
            : 'Disconnect & keep playing locally'}
        </button>
        <button
          type="button"
          class="btn btn-ghost"
          disabled={busy}
          onclick={() => player.dismissCastConflict()}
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
        Replace &amp; cast now
      </button>
    </div>
  {/if}
</ModalDialog>

<style>
  :global(.roche-cast-conflict-modal) {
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

  .conflict-now-playing :global(.conflict-artwork) {
    width: 3.5rem;
    height: 3.5rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    object-fit: cover;
    flex-shrink: 0;
  }

  .conflict-icon-box {
    width: 3.5rem;
    height: 3.5rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    color: var(--accent);
    display: flex;
    align-items: center;
    justify-content: center;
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
