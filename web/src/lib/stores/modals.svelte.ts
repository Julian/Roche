import { smartTube } from '../cast/smarttube.svelte';
import { confirmDialog } from './confirm.svelte';
import { player } from './player.svelte';

export type QuickLogTab = 'media' | 'url' | 'upload';

class ModalsStore {
  quickLogOpen = $state(false);
  quickLogTab = $state<QuickLogTab>('media');
  shortcutsOpen = $state(false);
  castModalOpen = $state(false);
  readerLinkSheetOpen = $state(false);
  anyOpen = $derived(
    this.quickLogOpen ||
      this.shortcutsOpen ||
      this.castModalOpen ||
      this.readerLinkSheetOpen ||
      confirmDialog.open ||
      smartTube.hasPendingConflict ||
      player.hasPendingCastConflict,
  );

  setReaderLinkSheetOpen(open: boolean): void {
    this.readerLinkSheetOpen = open;
  }

  openQuickLog(tab: QuickLogTab = 'media'): void {
    this.shortcutsOpen = false;
    this.castModalOpen = false;
    this.quickLogTab = tab;
    this.quickLogOpen = true;
  }

  closeQuickLog(): void {
    this.quickLogOpen = false;
  }

  openShortcuts(): void {
    this.quickLogOpen = false;
    this.castModalOpen = false;
    this.shortcutsOpen = true;
  }

  toggleShortcuts(): void {
    if (this.shortcutsOpen) {
      this.shortcutsOpen = false;
    } else {
      this.openShortcuts();
    }
  }

  closeShortcuts(): void {
    this.shortcutsOpen = false;
  }

  openCastModal(): void {
    this.quickLogOpen = false;
    this.shortcutsOpen = false;
    this.castModalOpen = true;
  }

  closeCastModal(): void {
    this.castModalOpen = false;
  }
}

export const modals = new ModalsStore();
