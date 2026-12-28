import { configureApiAuthBridge } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { SessionStatus } from '../api/types';
import { chromecast } from '../cast/chromecast.svelte';
import { router } from '../router.svelte';
import { audioQueue } from './audioQueue.svelte';
import { boardPreviews } from './boardPreviews.svelte';
import { confirmDialog } from './confirm.svelte';
import { dearrow } from './dearrow.svelte';
import { feedPrefs } from './feedPrefs.svelte';
import { player } from './player.svelte';
import { refresh } from './refresh.svelte';
import { smartTube } from '../cast/smarttube.svelte';
import { sharedYouTubeBackfill } from '../utils/youtubeBackfill.svelte';

class AuthStore {
  initialized = $state(false);
  authenticated = $state(false);
  private csrfToken: string | null = null;
  tailscaleEnabled = $state(false);
  tailscaleUser = $state<string | null>(null);
  sessionExpiredBanner = $state(false);

  constructor() {
    configureApiAuthBridge({
      getCsrfToken: () => this.csrfToken,
      refreshCsrfToken: () => this.refreshSessionCsrf(),
      onUnauthorized: () => this.handleUnauthorized(),
    });
  }

  async bootstrap(): Promise<SessionStatus> {
    try {
      const status = await endpoints.auth.session();
      this.applyStatus(status);
      return status;
    } catch {
      this.authenticated = false;
      this.csrfToken = null;
      this.initialized = true;
      this.syncCacheAuth(false);
      return {
        authenticated: false,
        csrf_token: null,
        tailscale_enabled: false,
        tailscale_user: null,
        is_refreshing: false,
        active_refresh_count: 0,
        unread_items_count: 0,
      };
    }
  }

  private syncCacheAuth(authenticated: boolean): void {
    dearrow.setAuthenticated(authenticated);
    boardPreviews.setAuthenticated(authenticated);
  }

  private applyStatus(status: SessionStatus): void {
    this.authenticated = status.authenticated;
    this.csrfToken = status.csrf_token;
    this.tailscaleEnabled = status.tailscale_enabled;
    this.tailscaleUser = status.tailscale_user;
    this.initialized = true;
    this.syncCacheAuth(status.authenticated);
    if (status.authenticated) {
      this.sessionExpiredBanner = false;
    }
  }

  private applyLoginResult(res: { authenticated: boolean; csrf_token: string | null }): void {
    this.authenticated = res.authenticated;
    this.csrfToken = res.csrf_token;
    this.sessionExpiredBanner = false;
    this.initialized = true;
    this.syncCacheAuth(res.authenticated);
    if (res.authenticated) {
      void smartTube.loadDevices();
      void audioQueue.load(true);
      void feedPrefs.load(true);
    }
  }

  private resetSessionState(): void {
    confirmDialog.reset();
    this.authenticated = false;
    this.csrfToken = null;
    this.syncCacheAuth(false);
    refresh.reset();
    smartTube.reset();
    audioQueue.reset();
    feedPrefs.reset();
    sharedYouTubeBackfill.reset();
  }

  private async refreshSessionCsrf(): Promise<string | null> {
    try {
      const status = await endpoints.auth.session();
      this.applyStatus(status);
      return status.csrf_token;
    } catch {
      return null;
    }
  }

  private handleUnauthorized(): void {
    this.resetSessionState();
    if (player.hasActiveTrack) {
      // Keep persistent audio playback uninterrupted; surface inline sign-in banner.
      this.sessionExpiredBanner = true;
      return;
    }
    if (router.pathname !== '/login') {
      const returnTo = encodeURIComponent(router.fullPath);
      router.navigate(`/login?return_to=${returnTo}`, { replace: true });
    }
  }

  async loginWithPairingCode(
    pairingCode: string,
    deviceName?: string,
  ): Promise<void> {
    const res = await endpoints.auth.login({
      pairing_code: pairingCode,
      device_name: deviceName?.trim() || undefined,
    });
    this.applyLoginResult(res);
  }

  async loginWithTailscale(): Promise<void> {
    const res = await endpoints.auth.loginTailscale();
    this.applyLoginResult(res);
  }

  async logout(): Promise<void> {
    try {
      await endpoints.auth.logout();
    } finally {
      this.resetSessionState();
      this.sessionExpiredBanner = false;
      player.close();
      if (chromecast.isConnected) {
        chromecast.disconnect(true);
      }
      router.navigate('/login', { replace: true });
    }
  }
}

export const auth = new AuthStore();
