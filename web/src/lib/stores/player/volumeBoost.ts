import type { VolumeBoost } from '../../api/types';
import { volumeBoostWebAudioVolume } from '../../utils/podcastSettings';

export type VolumeTarget = Pick<HTMLAudioElement, 'volume'>;

export function clampUnitVolume(value: number): number {
  return Number.isFinite(value) ? Math.max(0, Math.min(1, value)) : 1;
}

/**
 * Manages `<audio>.volume` attenuation for podcast `volume_boost` presets while
 * preserving the listener's own base volume slider setting across tracks, settings
 * updates, and player close.
 */
export class PlayerVolumeBoostController {
  #userBaseVolume = 1;
  #appliedVolumeFactor = 1;
  #lastProgrammaticVolume: number | null = null;
  #applyingProgrammaticVolume = false;

  bind(audioEl: VolumeTarget | null): void {
    this.#appliedVolumeFactor = 1;
    this.#lastProgrammaticVolume = null;
    if (audioEl) {
      this.#userBaseVolume = clampUnitVolume(audioEl.volume);
    }
  }

  apply(audioEl: VolumeTarget | null, boost: VolumeBoost | null | undefined): void {
    if (!audioEl) return;
    const current = clampUnitVolume(audioEl.volume);
    const expectedCurrent = clampUnitVolume(this.#userBaseVolume * this.#appliedVolumeFactor);
    if (Math.abs(current - expectedCurrent) > 1e-6) {
      this.#userBaseVolume =
        this.#appliedVolumeFactor > 0
          ? clampUnitVolume(current / this.#appliedVolumeFactor)
          : current;
      this.#lastProgrammaticVolume = null;
    }
    const nextFactor = volumeBoostWebAudioVolume(boost);
    if (nextFactor === this.#appliedVolumeFactor) return;
    const nextVolume = clampUnitVolume(this.#userBaseVolume * nextFactor);
    this.#appliedVolumeFactor = nextFactor;
    this.#lastProgrammaticVolume = nextVolume;
    this.#applyingProgrammaticVolume = true;
    try {
      audioEl.volume = nextVolume;
    } finally {
      this.#applyingProgrammaticVolume = false;
    }
  }

  handleVolumeChange(audioEl: VolumeTarget | null): void {
    if (!audioEl || this.#applyingProgrammaticVolume) return;
    const current = clampUnitVolume(audioEl.volume);
    if (
      this.#lastProgrammaticVolume !== null &&
      Math.abs(current - this.#lastProgrammaticVolume) < 1e-6
    ) {
      this.#lastProgrammaticVolume = null;
      return;
    }
    this.#lastProgrammaticVolume = null;
    this.#userBaseVolume =
      this.#appliedVolumeFactor > 0
        ? clampUnitVolume(current / this.#appliedVolumeFactor)
        : current;
  }
}
