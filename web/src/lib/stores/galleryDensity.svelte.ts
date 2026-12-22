import {
  GALLERY_DENSITY_STORAGE_KEY,
  readGalleryDensity,
  writeGalleryDensity,
  type GalleryDensity,
} from '../utils/viewMode';

class GalleryDensityStore {
  value = $state<GalleryDensity>(readGalleryDensity());

  constructor() {
    if (typeof window !== 'undefined') {
      window.addEventListener('storage', (e) => {
        if (e.key === null || e.key === GALLERY_DENSITY_STORAGE_KEY) {
          this.syncFromStorage();
        }
      });
    }
  }

  set(next: GalleryDensity): void {
    this.value = next;
    writeGalleryDensity(next);
  }

  syncFromStorage(): void {
    this.value = readGalleryDensity();
  }
}

export const galleryDensity = new GalleryDensityStore();
