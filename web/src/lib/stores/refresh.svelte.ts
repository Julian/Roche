import { ApiError } from '../api/client';
import { endpoints } from '../api/endpoints';
import { toast } from './toast.svelte';

type RefreshCompleteListener = (deltaUnread: number) => void;

const MAX_POLL_ERRORS = 4;

class RefreshStore {
  isRefreshing = $state(false);
  activeCount = $state(0);
  unreadCount = $state(0);
  pendingReloadDelta = $state<number | null>(null);
  dataRevision = $state(0);
  #timer: ReturnType<typeof setTimeout> | null = null;
  #baselineUnread: number | null = null;
  #errorCount = 0;
  #pollGen = 0;
  #unreadSyncGen = 0;
  #listeners = new Set<RefreshCompleteListener>();

  syncInitial(isRefreshing: boolean, activeCount: number, unreadCount: number): void {
    this.setUnread(unreadCount);
    this.activeCount = activeCount;
    if (isRefreshing) {
      this.startPolling(unreadCount);
    }
  }

  adjustUnread(delta: number): void {
    this.#unreadSyncGen += 1;
    this.unreadCount = Math.max(0, this.unreadCount + delta);
  }

  setUnread(count: number): void {
    this.#unreadSyncGen += 1;
    this.unreadCount = Math.max(0, count);
  }

  async syncUnread(): Promise<number | null> {
    const gen = ++this.#unreadSyncGen;
    try {
      const status = await endpoints.sync.status();
      if (gen !== this.#unreadSyncGen) {
        return null;
      }
      const nextCount = Math.max(0, status.unread_items_count);
      const prevCount = this.unreadCount;
      this.unreadCount = nextCount;
      if (this.isRefreshing && this.#baselineUnread !== null) {
        this.#baselineUnread = Math.max(0, this.#baselineUnread + (nextCount - prevCount));
      }
      return nextCount;
    } catch {
      return null;
    }
  }

  onRefreshComplete(cb: RefreshCompleteListener): () => void {
    this.#listeners.add(cb);
    return () => this.#listeners.delete(cb);
  }

  /**
   * Notifies active routes to re-fetch in place without unmounting component trees
   * or discarding scroll position / open disclosures / unsaved forms.
   */
  invalidateData(): void {
    this.dataRevision += 1;
  }

  startPolling(baselineUnread?: number): void {
    this.isRefreshing = true;
    this.pendingReloadDelta = null;
    this.#errorCount = 0;
    if (this.#baselineUnread === null) {
      this.#baselineUnread = baselineUnread ?? this.unreadCount;
    }
    this.schedulePoll(1_200);
  }

  async triggerRefreshAll(): Promise<void> {
    this.startPolling();
    try {
      await endpoints.refresh.all();
    } catch (err) {
      this.stopPolling();
      toast.show(err instanceof ApiError ? err.message : 'Unable to start refresh.', {
        isError: true,
      });
    }
  }

  clearPendingReload(): void {
    this.pendingReloadDelta = null;
  }

  stopPolling(): void {
    this.#pollGen += 1;
    if (this.#timer !== null) {
      clearTimeout(this.#timer);
      this.#timer = null;
    }
    this.isRefreshing = false;
    this.activeCount = 0;
    this.#baselineUnread = null;
    this.#errorCount = 0;
  }

  reset(): void {
    this.stopPolling();
    this.#unreadSyncGen += 1;
    this.unreadCount = 0;
    this.pendingReloadDelta = null;
  }

  private schedulePoll(delayMs: number): void {
    if (this.#timer !== null) {
      clearTimeout(this.#timer);
    }
    this.#timer = setTimeout(() => {
      void this.pollOnce();
    }, delayMs);
  }

  private async pollOnce(): Promise<void> {
    this.#timer = null;
    const pollGen = this.#pollGen;
    const unreadGen = ++this.#unreadSyncGen;
    try {
      const status = await endpoints.sync.status();
      if (pollGen !== this.#pollGen) return;
      this.#errorCount = 0;
      const nextCount = Math.max(0, status.unread_items_count);
      if (unreadGen === this.#unreadSyncGen) {
        this.unreadCount = nextCount;
      }
      this.activeCount = status.active_refresh_count;
      if (status.is_refreshing) {
        this.isRefreshing = true;
        this.schedulePoll(1_500);
      } else {
        const currentUnread = this.unreadCount;
        const delta = Math.max(0, currentUnread - (this.#baselineUnread ?? currentUnread));
        this.isRefreshing = false;
        this.#baselineUnread = null;
        if (this.hasDirtyFormOrOpenDetails()) {
          this.pendingReloadDelta = delta;
        } else {
          for (const cb of this.#listeners) {
            cb(delta);
          }
        }
      }
    } catch {
      if (pollGen !== this.#pollGen) return;
      this.#errorCount += 1;
      if (this.#errorCount >= MAX_POLL_ERRORS) {
        this.stopPolling();
      } else {
        this.schedulePoll(1_500 * Math.pow(2, this.#errorCount - 1));
      }
    }
  }

  private hasDirtyFormOrOpenDetails(): boolean {
    if (typeof document === 'undefined') return false;
    const main = document.getElementById('roche-main');
    if (!main) return false;
    const active = document.activeElement;
    if (
      active &&
      main.contains(active) &&
      (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.tagName === 'SELECT')
    ) {
      return true;
    }
    for (const det of main.querySelectorAll('details[open]')) {
      if (!det.hasAttribute('data-default-open')) {
        return true;
      }
    }
    return false;
  }
}

export const refresh = new RefreshStore();
