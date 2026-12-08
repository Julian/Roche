<script lang="ts">
  import { untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { smartTube } from '../lib/stores/smarttube.svelte';
  import Icons from './Icons.svelte';

  let dialogEl = $state<HTMLDialogElement | null>(null);
  let pairingCode = $state('');
  let deviceName = $state('');
  let pairing = $state(false);
  let removingId = $state<string | null>(null);
  let confirmingRemoveId = $state<string | null>(null);
  let statusMsg = $state<string | null>(null);
  let errorMsg = $state<string | null>(null);

  $effect(() => {
    if (!dialogEl) return;
    if (modals.castModalOpen) {
      errorMsg = null;
      statusMsg = null;
      confirmingRemoveId = null;
      if (!dialogEl.open) {
        dialogEl.showModal();
      }
      untrack(() => {
        void smartTube.loadDevices();
      });
    } else if (dialogEl.open) {
      dialogEl.close();
    }
  });

  function handleDialogClose(): void {
    if (modals.castModalOpen) {
      modals.closeCastModal();
    }
  }

  function handleBackdropClick(e: MouseEvent): void {
    if (e.target === dialogEl) {
      modals.closeCastModal();
    }
  }

  async function handlePairSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    confirmingRemoveId = null;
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
      errorMsg = err instanceof ApiError ? err.message : 'Unable to link TV.';
    } finally {
      pairing = false;
    }
  }

  async function handleCheckStatus(deviceId: string, name: string): Promise<void> {
    confirmingRemoveId = null;
    errorMsg = null;
    statusMsg = null;
    try {
      const status = await smartTube.refreshStatus(deviceId);
      statusMsg = status.online ? `${name} is online.` : `${name} is offline.`;
    } catch (err) {
      const msg = err instanceof ApiError ? err.message : `Unable to reach ${name}.`;
      errorMsg = msg;
    }
  }

  async function handleRemove(deviceId: string, name: string): Promise<void> {
    removingId = deviceId;
    errorMsg = null;
    statusMsg = null;
    try {
      await smartTube.removeDevice(deviceId, { silent: true });
      confirmingRemoveId = null;
      statusMsg = `Removed ${name}.`;
    } catch (err) {
      errorMsg = err instanceof ApiError ? err.message : 'Unable to remove TV.';
    } finally {
      removingId = null;
    }
  }
</script>

<dialog
  id="roche-cast-dialog"
  bind:this={dialogEl}
  class="roche-modal"
  aria-labelledby="roche-cast-title"
  onclose={handleDialogClose}
  onclick={handleBackdropClick}
>
  <div class="roche-modal-head">
    <h2 id="roche-cast-title">Cast &amp; TV</h2>
    <button
      type="button"
      class="btn btn-small btn-ghost js-modal-close"
      aria-label="Close Cast & TV settings"
      onclick={() => modals.closeCastModal()}
    >
      ×
    </button>
  </div>

  <div class="roche-modal-body cast-modal-body">
    {#if errorMsg}
      <div class="notice notice-error cast-modal-notice" role="alert">{errorMsg}</div>
    {/if}
    {#if statusMsg}
      <div class="notice cast-modal-status" role="status">{statusMsg}</div>
    {/if}

    <section class="cast-section" aria-labelledby="cast-tv-heading">
      <h3 id="cast-tv-heading" class="mt-0">Linked TVs</h3>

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
            <li class="cast-device-row" class:is-selected={isSelected}>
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
                </div>
              </div>

              <div class="cast-device-actions">
                <button
                  type="button"
                  class="btn btn-small"
                  class:btn-primary={!isSelected}
                  class:btn-ghost={isSelected}
                  onclick={() => {
                    confirmingRemoveId = null;
                    smartTube.selectDevice(isSelected ? null : device.id);
                  }}
                >
                  {isSelected ? 'Disconnect' : 'Connect'}<span class="sr-only"> {device.name}</span>
                </button>
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  disabled={smartTube.checkingStatusId === device.id}
                  onclick={() => void handleCheckStatus(device.id, device.name)}
                >
                  {smartTube.checkingStatusId === device.id ? 'Checking…' : 'Check Status'}<span class="sr-only"> for {device.name}</span>
                </button>
                {#if confirmingRemoveId === device.id}
                  <button
                    type="button"
                    class="btn btn-small btn-primary"
                    disabled={removingId === device.id}
                    onclick={() => void handleRemove(device.id, device.name)}
                  >
                    {removingId === device.id ? 'Removing…' : 'Confirm Remove'}<span class="sr-only"> {device.name}</span>
                  </button>
                  <button
                    type="button"
                    class="btn btn-small btn-ghost"
                    aria-label={`Cancel removing ${device.name}`}
                    disabled={removingId === device.id}
                    onclick={() => {
                      confirmingRemoveId = null;
                    }}
                  >
                    Cancel
                  </button>
                {:else}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost btn-danger-quiet"
                    aria-label={`Remove ${device.name}`}
                    disabled={removingId === device.id}
                    onclick={() => {
                      confirmingRemoveId = device.id;
                    }}
                  >
                    Remove
                  </button>
                {/if}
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
      <h3 id="cast-chromecast-heading">Podcast Chromecast</h3>

      {#if chromecast.isConnected}
        <div class="cast-chromecast-active">
          <div class="cast-device-info">
            <span class="cast-device-name">
              <Icons name="cast" />
              <span>{chromecast.deviceName ?? 'Chromecast'}</span>
            </span>
            <span class="badge badge-finished">Casting</span>
          </div>
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => chromecast.disconnect(true)}
          >
            Disconnect
          </button>
        </div>
      {:else}
        <p class="cast-note">
          Start playing a podcast episode and click the Cast button in the audio player bar to send
          audio to a Chromecast device.
        </p>
        {#if !chromecast.isSupportedEnvironment}
          <p class="cast-hint">
            Chromecast requires Chrome or Edge over HTTPS (or localhost).
          </p>
        {/if}
      {/if}
    </section>
  </div>
</dialog>

<style>
  .cast-modal-body {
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

  .cast-device-info {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.45rem;
    min-width: 0;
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
</style>
