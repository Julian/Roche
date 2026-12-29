<script lang="ts">
  import { apiErrorMessage } from '../lib/api/client';
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { confirmDialog } from '../lib/stores/confirm.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { formatPlaybackClock } from '../lib/utils/format';
  import { isCastPairingDraftDirty } from '../lib/utils/unsavedChanges';
  import Icons from './Icons.svelte';
  import ModalDialog from './ModalDialog.svelte';

  function tvRowPlaybackSummary(deviceId: string): {
    statusWord: string;
    isPlaying: boolean;
    title: string;
    channel: string | null;
    clock: string | null;
    originLabel: string | null;
  } | null {
    const active =
      smartTube.activePlayback?.deviceId === deviceId && smartTube.activePlayback.state !== 'idle'
        ? smartTube.activePlayback
        : null;
    if (active) {
      const da = dearrow.resolveByVideoId(active.videoId, active.title);
      return {
        statusWord: active.state === 'paused' ? 'Paused' : 'Playing',
        isPlaying: active.state === 'playing' || active.state === 'buffering',
        title: da?.title ?? active.title,
        channel: active.channel,
        clock: formatPlaybackClock(active.currentTime, active.duration),
        originLabel: active.origin === 'external' ? 'Started outside Roche' : null,
      };
    }
    const polled = smartTube.devicePlayback[deviceId];
    if (polled && polled.state !== 'idle' && polled.video_id) {
      const rawTitle = polled.title?.trim() || 'Playing on TV';
      const da = dearrow.resolveByVideoId(polled.video_id, rawTitle);
      return {
        statusWord: polled.state === 'paused' ? 'Paused' : 'Playing',
        isPlaying: polled.state === 'playing' || polled.state === 'buffering',
        title: da?.title ?? rawTitle,
        channel: polled.channel?.trim() || null,
        clock: formatPlaybackClock(polled.current_time, polled.duration),
        originLabel: 'In use on TV',
      };
    }
    return null;
  }

  let pairingCode = $state('');
  let deviceName = $state('');
  let pairing = $state(false);
  let removingId = $state<string | null>(null);
  let statusMsg = $state<string | null>(null);
  let errorMsg = $state<string | null>(null);
  let dirty = $derived(isCastPairingDraftDirty({ pairingCode, deviceName }));

  function handleClose(): void {
    pairingCode = '';
    deviceName = '';
    modals.closeCastModal();
  }

  function handleOpen(): void {
    errorMsg = null;
    statusMsg = null;
    void smartTube.loadDevices().then(() => smartTube.refreshAllStatuses());
  }

  async function handlePairSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const cleaned = pairingCode.replace(/\s+/g, '').trim();
    if (!cleaned) {
      errorMsg = 'Enter the 12-digit TV code shown on your TV.';
      statusMsg = null;
      return;
    }
    pairing = true;
    errorMsg = null;
    statusMsg = null;
    try {
      const linked = await smartTube.pairDevice(cleaned, deviceName, { silent: true });
      pairingCode = '';
      deviceName = '';
      statusMsg = `Linked ${linked.name}.`;
    } catch (err) {
      errorMsg = apiErrorMessage(err, 'Unable to link TV.');
    } finally {
      pairing = false;
    }
  }

  async function handleCheckStatus(deviceId: string, name: string): Promise<void> {
    errorMsg = null;
    statusMsg = null;
    try {
      const status = await smartTube.refreshStatus(deviceId);
      if (!status.online) {
        statusMsg = `${name} is offline.`;
      } else if (status.playback && status.playback.state !== 'idle' && status.playback.video_id) {
        const rawTitle = status.playback.title?.trim() || 'a video';
        const da = dearrow.resolveByVideoId(status.playback.video_id, rawTitle);
        const title = da?.title ?? rawTitle;
        const verb = status.playback.state === 'paused' ? 'paused on' : 'playing';
        statusMsg = `${name} is online — ${verb} "${title}".`;
      } else {
        statusMsg = `${name} is online and idle.`;
      }
    } catch (err) {
      errorMsg = apiErrorMessage(err, `Unable to reach ${name}.`);
    }
  }

  async function handleRemove(deviceId: string, name: string): Promise<void> {
    if (removingId === deviceId) return;
    const confirmed = await confirmDialog.ask({
      title: 'Remove Linked TV',
      message: `Remove '${name}' from your linked TVs?`,
      confirmLabel: 'Remove TV',
      destructive: true,
    });
    if (!confirmed || removingId === deviceId) return;
    removingId = deviceId;
    errorMsg = null;
    statusMsg = null;
    try {
      await smartTube.removeDevice(deviceId, { silent: true });
      statusMsg = `Removed ${name}.`;
    } catch (err) {
      errorMsg = apiErrorMessage(err, 'Unable to remove TV.');
    } finally {
      removingId = null;
    }
  }
</script>

<ModalDialog
  open={modals.castModalOpen}
  id="roche-cast-dialog"
  titleId="roche-cast-title"
  title="Cast & TV"
  closeLabel="Close Cast & TV settings"
  bodyClass="cast-modal-body"
  {dirty}
  busy={pairing}
  onOpen={handleOpen}
  onClose={handleClose}
>
    {#if errorMsg}
      <div class="notice notice-error cast-modal-notice" role="alert">{errorMsg}</div>
    {/if}
    {#if statusMsg}
      <div class="notice cast-modal-status" role="status">{statusMsg}</div>
    {/if}

    <section class="cast-section" aria-labelledby="cast-tv-heading">
      <h3 id="cast-tv-heading" class="mt-0">Linked TVs (YouTube Videos)</h3>

      {#if smartTube.devices.length === 0}
        <p class="cast-note">
          No TVs linked yet. Enter a TV code below to cast videos directly from Roche.
        </p>
      {:else}
        <ul class="cast-device-list">
          {#each smartTube.devices as device (device.id)}
            {@const isSelected = smartTube.activeDeviceId === device.id}
            {@const hasStatus = device.id in smartTube.deviceOnline}
            {@const isOnline = smartTube.deviceOnline[device.id] === true}
            {@const rowPlayback = tvRowPlaybackSummary(device.id)}
            <li class="cast-device-row" class:is-selected={isSelected}>
              <div class="cast-device-main">
                <div class="cast-device-info">
                  <span class="cast-device-name">
                    <Icons name="tv" />
                    <span>{device.name}</span>
                  </span>
                  <div class="cast-device-badges">
                    {#if isSelected}
                      <span class="badge badge-finished">Connected</span>
                    {/if}
                    {#if hasStatus}
                      <span class="badge" class:badge-finished={isOnline} class:badge-dismissed={!isOnline}>
                        {isOnline ? 'Online' : 'Offline'}
                      </span>
                    {/if}
                    {#if rowPlayback?.originLabel}
                      <span class="badge">{rowPlayback.originLabel}</span>
                    {/if}
                  </div>
                </div>

                {#if rowPlayback}
                  <div class="cast-now-playing-line">
                    <strong>{rowPlayback.statusWord}:</strong>
                    <span>{rowPlayback.title}</span>
                    {#if rowPlayback.channel}
                      <span aria-hidden="true">·</span>
                      <span>{rowPlayback.channel}</span>
                    {/if}
                    {#if rowPlayback.clock}
                      <span aria-hidden="true">·</span>
                      <span class="cast-clock">{rowPlayback.clock}</span>
                    {/if}
                  </div>
                {/if}
              </div>

              <div class="cast-device-actions">
                {#if isSelected && rowPlayback}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost"
                    aria-label={`${rowPlayback.isPlaying ? 'Pause' : 'Play'} ${device.name}`}
                    onclick={() => void smartTube.control(rowPlayback.isPlaying ? 'pause' : 'play')}
                  >
                    {rowPlayback.isPlaying ? 'Pause' : 'Play'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-small btn-danger-outline"
                    aria-label={`Stop TV playback on ${device.name}`}
                    onclick={async () => {
                      errorMsg = null;
                      statusMsg = null;
                      const ok = await smartTube.control('stop');
                      if (ok) {
                        statusMsg = `Stopped playback on ${device.name}.`;
                      } else {
                        errorMsg = `Unable to stop playback on ${device.name}.`;
                      }
                    }}
                  >
                    Stop TV
                  </button>
                {/if}
                <button
                  type="button"
                  class="btn btn-small"
                  class:btn-primary={!isSelected}
                  class:btn-ghost={isSelected}
                  aria-label={`${isSelected ? 'Disconnect' : 'Connect'} ${device.name}`}
                  onclick={() => {
                    errorMsg = null;
                    if (isSelected) {
                      statusMsg = `${smartTube.disconnectDevice({ silent: true })}.`;
                    } else {
                      smartTube.selectDevice(device.id);
                      statusMsg = `Connected to ${device.name}.`;
                    }
                  }}
                >
                  {isSelected ? 'Disconnect' : 'Connect'}
                </button>
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  aria-label={smartTube.checkingStatusId === device.id
                    ? `Checking ${device.name}`
                    : `Check Status for ${device.name}`}
                  disabled={smartTube.checkingStatusId === device.id}
                  onclick={() => void handleCheckStatus(device.id, device.name)}
                >
                  {smartTube.checkingStatusId === device.id ? 'Checking…' : 'Check Status'}
                </button>
                <button
                  type="button"
                  class="btn btn-small btn-ghost btn-danger-quiet"
                  aria-label={removingId === device.id
                    ? `Removing ${device.name}`
                    : `Remove ${device.name}`}
                  disabled={removingId === device.id}
                  onclick={() => void handleRemove(device.id, device.name)}
                >
                  {removingId === device.id ? 'Removing…' : 'Remove'}
                </button>
              </div>
            </li>
          {/each}
        </ul>
      {/if}

      <form class="cast-pair-form" onsubmit={handlePairSubmit}>
        <div class="cast-pair-title">Link with TV code</div>
        <p id="cast-pair-hint" class="cast-hint">
          Open Settings → Link with TV code in your TV video app.
        </p>
        <div class="roche-modal-grid">
          <div class="field">
            <label for="cast-pairing-code">12-Digit TV Code</label>
            <input
              id="cast-pairing-code"
              type="text"
              inputmode="numeric"
              autocomplete="off"
              required
              aria-describedby="cast-pair-hint"
              placeholder="123 456 789 012"
              bind:value={pairingCode}
            />
          </div>
          <div class="field">
            <label for="cast-device-name">TV Name (optional)</label>
            <input
              id="cast-device-name"
              type="text"
              autocomplete="off"
              placeholder="Living Room TV"
              bind:value={deviceName}
            />
          </div>
        </div>
        <div class="roche-modal-actions">
          <button type="submit" class="btn btn-primary btn-small" disabled={pairing}>
            {pairing ? 'Linking…' : 'Link TV'}
          </button>
        </div>
      </form>
    </section>

    <section class="cast-section" aria-labelledby="cast-chromecast-heading">
      <h3 id="cast-chromecast-heading">Podcast Audio (Chromecast)</h3>

      {#if chromecast.isConnected}
        {@const ccMedia = chromecast.hasActiveRemoteMedia ? chromecast.remoteMedia : null}
        {@const ccClock = ccMedia ? formatPlaybackClock(ccMedia.currentTime, ccMedia.duration) : null}
        <div class="cast-chromecast-active">
          <div class="cast-device-main">
            <div class="cast-device-info">
              <span class="cast-device-name">
                <Icons name="cast" />
                <span>{chromecast.deviceName ?? 'Chromecast'}</span>
              </span>
              <span class="badge badge-finished">Podcast audio only</span>
              {#if ccMedia?.isExternal}
                <span class="badge">Already playing</span>
              {/if}
            </div>
            {#if ccMedia}
              <div class="cast-now-playing-line">
                <strong>{ccMedia.isPaused || ccMedia.playerState === 'PAUSED' ? 'Paused:' : 'Playing:'}</strong>
                <span>{ccMedia.title}</span>
                {#if ccMedia.subtitle}
                  <span aria-hidden="true">·</span>
                  <span>{ccMedia.subtitle}</span>
                {/if}
                {#if ccClock}
                  <span aria-hidden="true">·</span>
                  <span class="cast-clock">{ccClock}</span>
                {/if}
              </div>
            {:else}
              <div class="cast-now-playing-line">Idle — ready to cast a podcast episode.</div>
            {/if}
          </div>
          <div class="cast-device-actions">
            {#if ccMedia}
              <button
                type="button"
                class="btn btn-small btn-danger-outline"
                aria-label={`Stop casting on ${chromecast.deviceName ?? 'Chromecast'}`}
                onclick={() => {
                  const name = chromecast.deviceName ?? 'Chromecast';
                  chromecast.stopAndDisconnect();
                  errorMsg = null;
                  statusMsg = `Stopped casting on ${name}.`;
                }}
              >
                Stop
              </button>
              <button
                type="button"
                class="btn btn-small btn-ghost"
                aria-label={`Disconnect from ${chromecast.deviceName ?? 'Chromecast'} without stopping`}
                title="Disconnect without stopping playback on device"
                onclick={() => {
                  const name = chromecast.deviceName ?? 'Chromecast';
                  chromecast.disconnect(false);
                  errorMsg = null;
                  statusMsg = `Disconnected from ${name} — playback continues on device.`;
                }}
              >
                Disconnect
              </button>
            {:else}
              <button
                type="button"
                class="btn btn-small btn-ghost"
                aria-label={`Disconnect ${chromecast.deviceName ?? 'Chromecast'}`}
                onclick={() => {
                  const name = chromecast.deviceName ?? 'Chromecast';
                  chromecast.disconnect(true);
                  errorMsg = null;
                  statusMsg = `Disconnected from ${name}.`;
                }}
              >
                Disconnect
              </button>
            {/if}
          </div>
        </div>
        <p class="cast-hint cast-chromecast-hint">
          Chromecast plays podcast audio only. To cast YouTube videos to a TV, connect a Linked TV
          above.
        </p>
      {:else}
        <p class="cast-note">
          Connect to a Chromecast device for podcast audio, or click the Cast button in the audio
          player bar while listening. Selecting a device running another app (like YouTube or
          Spotify) will switch it to podcast casting. YouTube videos require a Linked TV above.
        </p>
        {#if chromecast.isSupportedEnvironment}
          <div class="roche-modal-actions cast-cc-connect-row">
            <button
              type="button"
              class="btn btn-small btn-primary"
              disabled={chromecast.isConnecting}
              onclick={() => void chromecast.requestCast()}
            >
              {chromecast.isConnecting ? 'Connecting…' : 'Connect Chromecast'}
            </button>
          </div>
        {:else}
          <p class="cast-hint">
            Chromecast requires Chrome or Edge over HTTPS (or localhost).
          </p>
        {/if}
      {/if}
    </section>
</ModalDialog>

<style>
  :global(.cast-modal-body) {
    display: flex;
    flex-direction: column;
    gap: 1.15rem;
  }

  .cast-modal-notice,
  .cast-modal-status {
    margin-bottom: 0;
  }

  .cast-section h3 {
    margin-top: 0;
    margin-bottom: 0.65rem;
  }

  .cast-note {
    margin: 0 0 0.65rem;
    font-size: 0.88rem;
    color: var(--ink-soft);
    line-height: 1.45;
  }

  .cast-hint {
    margin: 0 0 0.6rem;
    font-size: 0.8rem;
    color: var(--ink-faint);
    line-height: 1.4;
  }

  .cast-device-list {
    list-style: none;
    margin: 0 0 0.9rem;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }

  .cast-device-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 0.75rem;
    padding: 0.6rem 0.75rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .cast-device-row.is-selected {
    border-color: var(--accent);
  }

  .cast-device-main {
    display: flex;
    flex-direction: column;
    gap: 0.3rem;
    min-width: 0;
    flex: 1 1 12rem;
  }

  .cast-device-info {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem;
    min-width: 0;
  }

  .cast-now-playing-line {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: 0.3rem;
    font-size: 0.78rem;
    color: var(--ink-soft);
    line-height: 1.35;
    overflow-wrap: anywhere;
  }

  .cast-clock {
    font-family: var(--mono);
    font-variant-numeric: tabular-nums;
    color: var(--ink-faint);
  }

  .cast-cc-connect-row {
    justify-content: flex-start;
  }

  .cast-device-name {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    font-family: var(--display);
    font-size: 0.96rem;
    color: var(--ink);
  }

  .cast-device-badges {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
  }

  .cast-device-actions {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .cast-pair-form {
    padding: 0.75rem 0.85rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .cast-pair-title {
    font-size: 0.82rem;
    font-weight: 600;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--ink);
    margin-bottom: 0.25rem;
  }

  .cast-chromecast-active {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 0.75rem;
    padding: 0.6rem 0.75rem;
    background: var(--paper-deep);
    border: 1px solid var(--accent);
    border-radius: 2px;
  }

  .cast-chromecast-hint {
    margin-top: 0.5rem;
  }
</style>
