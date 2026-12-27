import { describe, expect, it } from 'vitest';
import { clampUnitVolume, PlayerVolumeBoostController } from './volumeBoost';

describe('PlayerVolumeBoostController', () => {
  it('clamps invalid or out-of-range volume numbers safely to [0, 1]', () => {
    expect(clampUnitVolume(0.4)).toBe(0.4);
    expect(clampUnitVolume(-0.2)).toBe(0);
    expect(clampUnitVolume(1.5)).toBe(1);
    expect(clampUnitVolume(Number.NaN)).toBe(1);
    expect(clampUnitVolume(Number.POSITIVE_INFINITY)).toBe(1);
  });

  it('scales attenuation relative to listener base volume and restores base volume cleanly', () => {
    const ctrl = new PlayerVolumeBoostController();
    const audio = { volume: 0.4 };
    ctrl.bind(audio);

    // Boost/off leaves user volume untouched
    ctrl.apply(audio, 'heavy_boost');
    expect(audio.volume).toBeCloseTo(0.4);

    // Light reduction scales to 50% of 0.4 = 0.2
    ctrl.apply(audio, 'light_reduction');
    expect(audio.volume).toBeCloseTo(0.2);

    // Programmatic volumechange echo is ignored without drifting base volume
    ctrl.handleVolumeChange(audio);

    // Heavy reduction scales to 20% of 0.4 = 0.08
    ctrl.apply(audio, 'heavy_reduction');
    expect(audio.volume).toBeCloseTo(0.08);
    ctrl.handleVolumeChange(audio);

    // Clearing attenuation restores 0.4
    ctrl.apply(audio, null);
    expect(audio.volume).toBeCloseTo(0.4);
  });

  it('tracks manual listener volume changes made while attenuated and on direct slider changes', () => {
    const ctrl = new PlayerVolumeBoostController();
    const audio = { volume: 0.8 };
    ctrl.bind(audio);

    ctrl.apply(audio, 'light_reduction');
    expect(audio.volume).toBeCloseTo(0.4);
    ctrl.handleVolumeChange(audio);

    // User drags slider while reduced (0.3 / 0.5 => base 0.6)
    audio.volume = 0.3;
    ctrl.handleVolumeChange(audio);

    // Clearing reduction restores derived base 0.6
    ctrl.apply(audio, 'off');
    expect(audio.volume).toBeCloseTo(0.6);

    // Synchronous drift before next apply() (without volumechange event) is also reconciled
    audio.volume = 0.5;
    ctrl.apply(audio, 'light_reduction');
    expect(audio.volume).toBeCloseTo(0.25);
  });

  it('ignores null audio targets without throwing', () => {
    const ctrl = new PlayerVolumeBoostController();
    expect(() => {
      ctrl.bind(null);
      ctrl.apply(null, 'light_reduction');
      ctrl.handleVolumeChange(null);
    }).not.toThrow();
  });
});
