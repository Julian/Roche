import { READER_AUTO_READ_THRESHOLD } from '../../api/types';
import {
  clampTrimSeconds,
  isInsideSkipEndingZone,
  resolveSkipIntroTarget,
  shouldTriggerSkipEnding,
} from '../../utils/playbackTrim';

export function clampCastPlaybackRate(rate: number): number {
  return Math.max(0.5, Math.min(2, rate));
}

export function normalizeExplicitStartSeconds(
  startTimeSeconds: number | null | undefined,
): number | null {
  return typeof startTimeSeconds === 'number' &&
    Number.isFinite(startTimeSeconds) &&
    startTimeSeconds >= 0
    ? startTimeSeconds
    : null;
}

export interface TrackStartPlan {
  startSec: number;
  pendingSeekTime: number | null;
  pendingSeekFraction: number | null;
  pendingSkipIntroSecs: number | null;
  pendingFreshStartForPrefs: boolean;
  skipEndingBypassed: boolean;
  castImmediateIntroSkip: number | null;
}

/**
 * Computes initial playback position, deferred seek targets, and intro/outro bypass flags
 * when loading a new track into `AudioPlayerStore`.
 */
export function planTrackStart(opts: {
  explicitStartSec: number | null;
  progress: number | undefined;
  estDuration: number;
  skipIntroSecs: number;
  skipEndingSecs: number;
  isCasting?: boolean;
}): TrackStartPlan {
  const { explicitStartSec, progress, estDuration, skipIntroSecs, skipEndingSecs, isCasting } =
    opts;

  if (explicitStartSec !== null) {
    return {
      startSec: explicitStartSec,
      pendingSeekTime: explicitStartSec > 0 ? explicitStartSec : null,
      pendingSeekFraction: null,
      pendingSkipIntroSecs: null,
      pendingFreshStartForPrefs: false,
      skipEndingBypassed: isInsideSkipEndingZone(explicitStartSec, estDuration, skipEndingSecs),
      castImmediateIntroSkip: null,
    };
  }

  const isFreshStart = !progress || progress < 0.01;
  if (isFreshStart && skipIntroSecs > 0) {
    const previewTarget = resolveSkipIntroTarget({
      skipIntroSecs,
      durationSecs: estDuration,
      progress,
      explicitStartSec: null,
    });
    const castImmediate = isCasting && previewTarget !== null ? previewTarget : null;
    return {
      startSec: previewTarget ?? 0,
      pendingSeekTime: null,
      pendingSeekFraction: null,
      pendingSkipIntroSecs: castImmediate !== null ? null : skipIntroSecs,
      pendingFreshStartForPrefs: castImmediate === null,
      skipEndingBypassed: false,
      castImmediateIntroSkip: castImmediate,
    };
  }

  const resumableFrac =
    progress && progress >= 0.01 && progress < READER_AUTO_READ_THRESHOLD ? progress : null;
  const startSec = estDuration > 0 && resumableFrac !== null ? resumableFrac * estDuration : 0;
  return {
    startSec,
    pendingSeekTime: startSec > 0 ? startSec : null,
    pendingSeekFraction: startSec === 0 && resumableFrac !== null ? resumableFrac : null,
    pendingSkipIntroSecs: null,
    pendingFreshStartForPrefs: isFreshStart,
    skipEndingBypassed: false,
    castImmediateIntroSkip: null,
  };
}

export type LoadedMetadataSeekAction =
  | { kind: 'seek'; targetSec: number; clearFreshStart: boolean }
  | { kind: 'intro'; targetSec: number }
  | { kind: 'intro_noop' }
  | { kind: 'fraction_noop' }
  | { kind: 'none' };

/** Resolves pending resume / intro seek state once local `<audio>` reports a valid duration. */
export function resolveLoadedMetadataSeek(opts: {
  durationSecs: number;
  pendingSeekTime: number | null;
  pendingSkipIntroSecs: number | null;
  pendingSeekFraction: number | null;
}): LoadedMetadataSeekAction {
  const { durationSecs, pendingSeekTime, pendingSkipIntroSecs, pendingSeekFraction } = opts;
  if (pendingSeekTime !== null) {
    const targetSec =
      Number.isFinite(durationSecs) && durationSecs > 0
        ? Math.max(0, Math.min(pendingSeekTime, Math.max(0, durationSecs - 1)))
        : Math.max(0, pendingSeekTime);
    return { kind: 'seek', targetSec, clearFreshStart: true };
  }
  if (!Number.isFinite(durationSecs) || durationSecs <= 0) {
    return { kind: 'none' };
  }
  if (pendingSkipIntroSecs !== null) {
    const introTarget = resolveSkipIntroTarget({
      skipIntroSecs: pendingSkipIntroSecs,
      durationSecs,
    });
    return introTarget !== null
      ? { kind: 'intro', targetSec: introTarget }
      : { kind: 'intro_noop' };
  }
  if (pendingSeekFraction !== null) {
    const targetSec = Math.min(pendingSeekFraction * durationSecs, Math.max(0, durationSecs - 2));
    return targetSec > 1
      ? { kind: 'seek', targetSec, clearFreshStart: false }
      : { kind: 'fraction_noop' };
  }
  return { kind: 'none' };
}

export type CastPendingSeekAction =
  | { kind: 'seek'; targetSec: number; clearSkipIntro: boolean; clearFraction: boolean }
  | { kind: 'clear_only'; clearSkipIntro: boolean; clearFraction: boolean }
  | { kind: 'none' };

/** Resolves pending skip-intro or resume-fraction seeks once Chromecast reports duration. */
export function resolveCastPendingSeek(opts: {
  currentTimeSecs: number;
  durationSecs: number;
  pendingSkipIntroSecs: number | null;
  pendingSeekFraction: number | null;
}): CastPendingSeekAction {
  const { currentTimeSecs, durationSecs, pendingSkipIntroSecs, pendingSeekFraction } = opts;
  if (!Number.isFinite(durationSecs) || durationSecs <= 0) {
    return { kind: 'none' };
  }
  if (pendingSkipIntroSecs !== null) {
    const introTarget = resolveSkipIntroTarget({
      skipIntroSecs: pendingSkipIntroSecs,
      durationSecs,
    });
    if (introTarget !== null && currentTimeSecs < 2) {
      return { kind: 'seek', targetSec: introTarget, clearSkipIntro: true, clearFraction: false };
    }
    return { kind: 'clear_only', clearSkipIntro: true, clearFraction: false };
  }
  if (pendingSeekFraction !== null) {
    const targetSec = Math.min(pendingSeekFraction * durationSecs, Math.max(0, durationSecs - 2));
    if (targetSec > 1) {
      return { kind: 'seek', targetSec, clearSkipIntro: false, clearFraction: true };
    }
    return { kind: 'clear_only', clearSkipIntro: false, clearFraction: true };
  }
  return { kind: 'none' };
}

export function shouldBypassSkipEndingOnSettingChange(opts: {
  nextSkipEndingSecs: number;
  bypassCurrent?: boolean;
  currentTimeSecs: number;
  durationSecs: number;
}): boolean {
  const clamped = clampTrimSeconds(opts.nextSkipEndingSecs);
  if (clamped <= 0) return false;
  if (opts.bypassCurrent) return true;
  return (
    Number.isFinite(opts.durationSecs) &&
    opts.durationSecs > clamped + 5 &&
    Number.isFinite(opts.currentTimeSecs) &&
    opts.currentTimeSecs + 1.5 >= opts.durationSecs - clamped
  );
}

export function resolveEffectiveDurationAndTime(opts: {
  overrideTime?: number;
  overrideDuration?: number;
  isCasting: boolean;
  trackCurrentTime: number;
  trackDuration: number;
  castDuration: number;
  audioCurrentTime?: number;
  audioDuration?: number;
}): { currentTime: number; duration: number } {
  const duration =
    typeof opts.overrideDuration === 'number' &&
    Number.isFinite(opts.overrideDuration) &&
    opts.overrideDuration > 0
      ? opts.overrideDuration
      : opts.isCasting
        ? opts.trackDuration > 0
          ? opts.trackDuration
          : opts.castDuration
        : (opts.audioDuration ?? opts.trackDuration);

  const currentTime =
    typeof opts.overrideTime === 'number' &&
    Number.isFinite(opts.overrideTime) &&
    opts.overrideTime >= 0
      ? opts.overrideTime
      : opts.isCasting
        ? opts.trackCurrentTime
        : (opts.audioCurrentTime ?? opts.trackCurrentTime);

  return { currentTime, duration };
}

/**
 * Cohesive state machine for deferred seeks, intro skipping, outro bypass,
 * and programmatic vs. user-initiated seek disambiguation.
 */
export class PlaybackSeekController {
  #pendingSeekTime: number | null = null;
  #pendingSeekFraction: number | null = null;
  #pendingDurationCorrection: {
    fraction: number;
    estDuration: number;
    skipEndingSecs: number;
  } | null = null;
  #pendingSkipIntroSecs: number | null = null;
  #pendingFreshStartForPrefs = false;
  #skipEndingBypassed = false;
  #restoredTimePendingOutroCheck: number | null = null;
  #expectedInternalSeekTarget: number | null = null;

  get hasPendingSeek(): boolean {
    return this.#pendingSeekTime !== null || this.#pendingSeekFraction !== null;
  }

  resetAll(): void {
    this.#pendingSeekTime = null;
    this.#pendingSeekFraction = null;
    this.#pendingDurationCorrection = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    this.#skipEndingBypassed = false;
    this.#restoredTimePendingOutroCheck = null;
    this.#expectedInternalSeekTarget = null;
  }

  resetForRestore(currentTime: number, duration = 0, skipEndingSecs: number | null = null): void {
    this.resetAll();
    this.#pendingSeekTime = currentTime > 1 ? currentTime : null;
    if (skipEndingSecs !== null && duration > 0) {
      this.#skipEndingBypassed =
        skipEndingSecs > 0 && isInsideSkipEndingZone(currentTime, duration, skipEndingSecs);
      this.#restoredTimePendingOutroCheck = null;
    } else {
      this.#skipEndingBypassed = false;
      this.#restoredTimePendingOutroCheck = currentTime > 0 ? currentTime : null;
    }
  }

  planNewTrack(opts: {
    explicitStartSec: number | null;
    progress: number | undefined;
    estDuration: number;
    skipIntroSecs: number;
    skipEndingSecs: number;
    isCasting?: boolean;
  }): { startSec: number; castImmediateIntroSkip: number | null } {
    const plan = planTrackStart(opts);
    this.#pendingSeekTime = plan.pendingSeekTime;
    this.#pendingSeekFraction = plan.pendingSeekFraction;
    const resumableFrac =
      opts.explicitStartSec === null &&
      opts.progress !== undefined &&
      opts.progress >= 0.01 &&
      opts.progress < READER_AUTO_READ_THRESHOLD
        ? opts.progress
        : null;
    this.#pendingDurationCorrection =
      resumableFrac !== null && opts.estDuration > 0
        ? {
            fraction: resumableFrac,
            estDuration: opts.estDuration,
            skipEndingSecs: opts.skipEndingSecs,
          }
        : null;
    this.#pendingSkipIntroSecs = plan.pendingSkipIntroSecs;
    this.#pendingFreshStartForPrefs = plan.pendingFreshStartForPrefs;
    this.#skipEndingBypassed = plan.skipEndingBypassed;
    this.#restoredTimePendingOutroCheck = null;
    this.#expectedInternalSeekTarget = null;
    return {
      startSec: plan.startSec,
      castImmediateIntroSkip: plan.castImmediateIntroSkip,
    };
  }

  clearPendingIntro(): void {
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
  }

  clearPendingIntroAndRestored(): void {
    this.#expectedInternalSeekTarget = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
  }

  bypassSkipEnding(): void {
    this.#skipEndingBypassed = true;
  }

  hydrateRestoredOutroBypass(
    durationSecs: number,
    skipEndingSecs: number,
    fallbackCurrentTimeSecs: number,
  ): void {
    if (skipEndingSecs <= 0 || !Number.isFinite(durationSecs) || durationSecs <= 0) {
      return;
    }
    const ct =
      this.#restoredTimePendingOutroCheck ?? this.#pendingSeekTime ?? fallbackCurrentTimeSecs;
    this.#restoredTimePendingOutroCheck = null;
    if (isInsideSkipEndingZone(ct, durationSecs, skipEndingSecs)) {
      this.#skipEndingBypassed = true;
    }
  }

  applyRestoredOutroCheckOnProgress(durationSecs: number, skipEndingSecs: number): void {
    if (this.#restoredTimePendingOutroCheck === null || skipEndingSecs <= 0) {
      return;
    }
    if (isInsideSkipEndingZone(this.#restoredTimePendingOutroCheck, durationSecs, skipEndingSecs)) {
      this.#skipEndingBypassed = true;
    }
    this.#restoredTimePendingOutroCheck = null;
  }

  deferExplicitSeek(targetSec: number, durationSecs: number, skipEndingSecs: number): void {
    this.#pendingSeekTime = targetSec;
    this.#pendingSeekFraction = null;
    this.#pendingDurationCorrection = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    this.updateSkipEndingBypass(targetSec, durationSecs, skipEndingSecs);
  }

  setResumeSeekOnCastDisconnect(resumeTime: number): void {
    this.#pendingSeekTime = resumeTime > 1 ? resumeTime : null;
    this.#pendingDurationCorrection = null;
  }

  clearPendingSeek(): void {
    this.#pendingSeekTime = null;
    this.#pendingSeekFraction = null;
    this.#pendingDurationCorrection = null;
  }

  markExpectedInternalSeek(targetSec: number): void {
    this.#expectedInternalSeekTarget = targetSec;
  }

  onUserSeek(targetSec: number, durationSecs: number, skipEndingSecs: number): void {
    this.#pendingSeekTime = null;
    this.#pendingSeekFraction = null;
    this.#pendingDurationCorrection = null;
    this.#expectedInternalSeekTarget = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    this.updateSkipEndingBypass(targetSec, durationSecs, skipEndingSecs);
  }

  /**
   * Returns `true` if a browser `seeked` event matches a programmatic seek we triggered
   * (so it should be ignored rather than treated as a user scrub into the outro zone).
   */
  consumeInternalSeekedIfMatched(currentTimeSecs: number): boolean {
    if (
      this.#expectedInternalSeekTarget !== null &&
      Number.isFinite(currentTimeSecs) &&
      Math.abs(currentTimeSecs - this.#expectedInternalSeekTarget) < 1.5
    ) {
      this.#expectedInternalSeekTarget = null;
      return true;
    }
    this.#pendingSeekTime = null;
    this.#pendingSeekFraction = null;
    this.#pendingDurationCorrection = null;
    this.#expectedInternalSeekTarget = null;
    this.#restoredTimePendingOutroCheck = null;
    this.#pendingSkipIntroSecs = null;
    this.#pendingFreshStartForPrefs = false;
    return false;
  }

  resolveLocalLoadedMetadata(durationSecs: number): LoadedMetadataSeekAction {
    const durationCorrection = this.#pendingDurationCorrection;
    this.#pendingDurationCorrection = null;
    let effectivePendingSeekTime = this.#pendingSeekTime;
    if (
      durationCorrection !== null &&
      Number.isFinite(durationSecs) &&
      durationSecs > 0 &&
      Math.abs(durationSecs - durationCorrection.estDuration) > 2
    ) {
      effectivePendingSeekTime = Math.min(
        durationCorrection.fraction * durationSecs,
        Math.max(0, durationSecs - 1),
      );
    }
    const action = resolveLoadedMetadataSeek({
      durationSecs,
      pendingSeekTime: effectivePendingSeekTime,
      pendingSkipIntroSecs: this.#pendingSkipIntroSecs,
      pendingSeekFraction: this.#pendingSeekFraction,
    });
    switch (action.kind) {
      case 'seek':
        this.#expectedInternalSeekTarget = action.targetSec;
        this.#pendingSeekFraction = null;
        if (action.clearFreshStart) {
          this.#pendingSeekTime = null;
          this.#pendingSkipIntroSecs = null;
          this.#pendingFreshStartForPrefs = false;
        }
        break;
      case 'intro':
      case 'intro_noop':
        this.#pendingSkipIntroSecs = null;
        this.#pendingFreshStartForPrefs = false;
        break;
      case 'fraction_noop':
        this.#pendingSeekFraction = null;
        break;
      case 'none':
        break;
    }
    return action;
  }

  resolveCastUpdate(
    currentTimeSecs: number,
    durationSecs: number,
    reportedDurationSecs: number | null = durationSecs,
  ): CastPendingSeekAction {
    if (
      this.#pendingDurationCorrection !== null &&
      reportedDurationSecs !== null &&
      Number.isFinite(reportedDurationSecs) &&
      reportedDurationSecs > 0
    ) {
      const correction = this.#pendingDurationCorrection;
      this.#pendingDurationCorrection = null;
      if (Math.abs(reportedDurationSecs - correction.estDuration) > 2) {
        const targetSec = Math.min(
          correction.fraction * reportedDurationSecs,
          Math.max(0, reportedDurationSecs - 1),
        );
        if (targetSec > 1) {
          this.#pendingSeekTime = null;
          this.#pendingSeekFraction = null;
          this.#pendingSkipIntroSecs = null;
          this.#pendingFreshStartForPrefs = false;
          this.updateSkipEndingBypass(targetSec, reportedDurationSecs, correction.skipEndingSecs);
          return {
            kind: 'seek',
            targetSec,
            clearSkipIntro: false,
            clearFraction: true,
          };
        }
      }
    }
    const action = resolveCastPendingSeek({
      currentTimeSecs,
      durationSecs,
      pendingSkipIntroSecs: this.#pendingSkipIntroSecs,
      pendingSeekFraction: this.#pendingSeekFraction,
    });
    if (action.kind !== 'none') {
      if (action.clearSkipIntro) {
        this.#pendingSkipIntroSecs = null;
        this.#pendingFreshStartForPrefs = false;
      }
      if (action.clearFraction) {
        this.#pendingSeekFraction = null;
      }
    }
    return action;
  }

  /**
   * Resolves a late-loaded podcast `skip_intro_secs` preference for a freshly started track.
   * Returns a seek target if playback should jump immediately, or `null` if deferred/ignored.
   */
  resolveLateHydratedIntro(
    skipIntroSecs: number,
    currentPos: number,
    knownDur: number,
  ): number | null {
    if (!this.#pendingFreshStartForPrefs || skipIntroSecs <= 0) {
      return null;
    }
    this.#pendingFreshStartForPrefs = false;
    if (currentPos >= 2) {
      return null;
    }
    if (knownDur > 0) {
      return resolveSkipIntroTarget({ skipIntroSecs, durationSecs: knownDur });
    }
    this.#pendingSkipIntroSecs = skipIntroSecs;
    return null;
  }

  updateSkipEndingBypass(
    currentTimeSecs: number,
    durationSecs: number,
    skipEndingSecs: number,
  ): void {
    if (skipEndingSecs <= 0 || !Number.isFinite(durationSecs) || durationSecs <= 0) {
      this.#skipEndingBypassed = false;
      return;
    }
    this.#skipEndingBypassed = isInsideSkipEndingZone(
      currentTimeSecs,
      durationSecs,
      skipEndingSecs,
    );
  }

  syncSkipEndingSetting(opts: {
    nextSkipEndingSecs: number;
    bypassCurrent?: boolean;
    currentTimeSecs: number;
    durationSecs: number;
  }): void {
    this.#skipEndingBypassed = shouldBypassSkipEndingOnSettingChange(opts);
  }

  shouldTriggerOutro(
    currentTimeSecs: number,
    durationSecs: number,
    skipEndingSecs: number,
  ): boolean {
    return shouldTriggerSkipEnding({
      currentTimeSecs,
      durationSecs,
      skipEndingSecs,
      bypassed: this.#skipEndingBypassed,
    });
  }
}
