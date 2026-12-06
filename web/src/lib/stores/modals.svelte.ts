export type QuickLogTab = 'media' | 'url';

class ModalsStore {
  quickLogOpen = $state(false);
  quickLogTab = $state<QuickLogTab>('media');
  shortcutsOpen = $state(false);
  castModalOpen = $state(false);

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

  toggleCastModal(): void {
    if (this.castModalOpen) {
      this.castModalOpen = false;
    } else {
      this.openCastModal();
    }
  }

  closeCastModal(): void {
    this.castModalOpen = false;
  }

  closeAll(): void {
    this.quickLogOpen = false;
    this.shortcutsOpen = false;
    this.castModalOpen = false;
  }

  get anyOpen(): boolean {
    return this.quickLogOpen || this.shortcutsOpen || this.castModalOpen;
  }
}

export const modals = new ModalsStore();
