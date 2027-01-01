import { describe, expect, it } from 'vitest';
import {
  clampCastPlaybackRate,
  normalizeExplicitStartSeconds,
  PlaybackSeekController,
  planTrackStart,
  resolveCastPendingSeek,
  resolveEffectiveDurationAndTime,
  resolveLoadedMetadataSeek,
  shouldBypassSkipEndingOnSettingChange,
} from './playbackPlan';

describe('player playbackPlan helpers', () => {
  it('plans track start for explicit chapter seek, fresh skip-intro, and saved progress resume', () => {
    // Explicit chapter inside outro zone sets skipEndingBypassed
    expect(
      planTrackStart({
        explicitStartSec: 980,
        progress: 0.2,
        estDuration: 1000,
        skipIntroSecs: 30,
        skipEndingSecs: 30,
      }),
    ).toEqual({
      startSec: 980,
      pendingSeekTime: 980,
      pendingSeekFraction: null,
      pendingSkipIntroSecs: null,
      pendingFreshStartForPrefs: false,
      skipEndingBypassed: true,
      castImmediateIntroSkip: null,
    });

    // Fresh start with skipIntroSecs defers skip intro and computes preview start
    expect(
      planTrackStart({
        explicitStartSec: null,
        progress: 0,
        estDuration: 1800,
        skipIntroSecs: 45,
        skipEndingSecs: 0,
      }),
    ).toEqual({
      startSec: 45,
      pendingSeekTime: null,
      pendingSeekFraction: null,
      pendingSkipIntroSecs: 45,
      pendingFreshStartForPrefs: true,
      skipEndingBypassed: false,
      castImmediateIntroSkip: null,
    });

    // Resumable progress with unknown duration falls back to pendingSeekFraction
    expect(
      planTrackStart({
        explicitStartSec: null,
        progress: 0.5,
        estDuration: 0,
        skipIntroSecs: 45,
        skipEndingSecs: 0,
      }),
    ).toEqual({
      startSec: 0,
      pendingSeekTime: null,
      pendingSeekFraction: 0.5,
      pendingSkipIntroSecs: null,
      pendingFreshStartForPrefs: false,
      skipEndingBypassed: false,
      castImmediateIntroSkip: null,
    });
  });

  it('resolves loadedmetadata and Chromecast pending seeks cleanly', () => {
    expect(
      resolveLoadedMetadataSeek({
        durationSecs: 100,
        pendingSeekTime: 120,
        pendingSkipIntroSecs: null,
        pendingSeekFraction: null,
      }),
    ).toEqual({ kind: 'seek', targetSec: 99, clearFreshStart: true });

    // Unknown/non-finite stream duration still honors explicit pendingSeekTime without discarding deferred intro/fraction
    expect(
      resolveLoadedMetadataSeek({
        durationSecs: 0,
        pendingSeekTime: 120,
        pendingSkipIntroSecs: null,
        pendingSeekFraction: null,
      }),
    ).toEqual({ kind: 'seek', targetSec: 120, clearFreshStart: true });

    expect(
      resolveLoadedMetadataSeek({
        durationSecs: Number.NaN,
        pendingSeekTime: null,
        pendingSkipIntroSecs: 30,
        pendingSeekFraction: 0.5,
      }),
    ).toEqual({ kind: 'none' });

    expect(
      resolveLoadedMetadataSeek({
        durationSecs: 40,
        pendingSeekTime: null,
        pendingSkipIntroSecs: 45,
        pendingSeekFraction: null,
      }),
    ).toEqual({ kind: 'intro_noop' });

    expect(
      resolveCastPendingSeek({
        currentTimeSecs: 0.5,
        durationSecs: 1200,
        pendingSkipIntroSecs: 30,
        pendingSeekFraction: null,
      }),
    ).toEqual({ kind: 'seek', targetSec: 30, clearSkipIntro: true, clearFraction: false });

    expect(
      resolveCastPendingSeek({
        currentTimeSecs: 10,
        durationSecs: 1200,
        pendingSkipIntroSecs: 30,
        pendingSeekFraction: null,
      }),
    ).toEqual({ kind: 'clear_only', clearSkipIntro: true, clearFraction: false });
  });

  it('clamps cast playback rates, validates explicit starts, and resolves effective time/duration', () => {
    expect(clampCastPlaybackRate(0.25)).toBe(0.5);
    expect(clampCastPlaybackRate(2.5)).toBe(2);
    expect(normalizeExplicitStartSeconds(0)).toBe(0);
    expect(normalizeExplicitStartSeconds(-5)).toBeNull();
    expect(normalizeExplicitStartSeconds(Number.NaN)).toBeNull();

    expect(
      shouldBypassSkipEndingOnSettingChange({
        nextSkipEndingSecs: 45,
        currentTimeSecs: 955,
        durationSecs: 1000,
      }),
    ).toBe(true);
    expect(
      shouldBypassSkipEndingOnSettingChange({
        nextSkipEndingSecs: 20,
        currentTimeSecs: 955,
        durationSecs: 1000,
      }),
    ).toBe(false);

    expect(
      resolveEffectiveDurationAndTime({
        isCasting: true,
        trackCurrentTime: 620,
        trackDuration: 0,
        castDuration: 1000,
        audioCurrentTime: 12,
        audioDuration: 1000,
      }),
    ).toEqual({ currentTime: 620, duration: 1000 });
  });

  it('tracks seek, intro, and outro state transitions inside PlaybackSeekController', () => {
    const ctrl = new PlaybackSeekController();
    const { startSec, castImmediateIntroSkip } = ctrl.planNewTrack({
      explicitStartSec: null,
      progress: 0,
      estDuration: 0,
      skipIntroSecs: 0,
      skipEndingSecs: 30,
    });
    expect(startSec).toBe(0);
    expect(castImmediateIntroSkip).toBeNull();

    // Late-hydrated skip_intro defers when duration is still unknown, then resolves on metadata
    expect(ctrl.resolveLateHydratedIntro(30, 0.5, 0)).toBeNull();
    expect(ctrl.resolveLocalLoadedMetadata(600)).toEqual({ kind: 'intro', targetSec: 30 });

    // Internal programmatic seek is ignored when seeked fires near target
    ctrl.markExpectedInternalSeek(30);
    expect(ctrl.consumeInternalSeekedIfMatched(30.4)).toBe(true);
    expect(ctrl.shouldTriggerOutro(575, 600, 30)).toBe(true);

    // User scrubbing into outro zone bypasses outro until scrubbing back before threshold
    ctrl.onUserSeek(580, 600, 30);
    expect(ctrl.shouldTriggerOutro(582, 600, 30)).toBe(false);
    ctrl.onUserSeek(500, 600, 30);
    expect(ctrl.shouldTriggerOutro(575, 600, 30)).toBe(true);

    // Video-style flow: metadata already loaded before Play -> resolveLateHydratedIntro returns target immediately
    ctrl.planNewTrack({
      explicitStartSec: null,
      progress: 0,
      estDuration: 0,
      skipIntroSecs: 0,
      skipEndingSecs: 20,
    });
    expect(ctrl.resolveLateHydratedIntro(45, 0.1, 600)).toBe(45);
    // Subsequent play events do not re-trigger intro skip
    expect(ctrl.resolveLateHydratedIntro(45, 0.1, 600)).toBeNull();
  });

  it('corrects resumed seek target when real loadedmetadata duration drifts from RSS estimate (DAI)', () => {
    const ctrl = new PlaybackSeekController();
    // RSS says 30:00 (1800s), saved progress 0.50 -> initial preview is 900s
    const { startSec } = ctrl.planNewTrack({
      explicitStartSec: null,
      progress: 0.5,
      estDuration: 1800,
      skipIntroSecs: 0,
      skipEndingSecs: 60,
    });
    expect(startSec).toBe(900);

    // Real audio duration is 42:00 (2520s) -> corrects target to 0.50 * 2520 = 1260s
    expect(ctrl.resolveLocalLoadedMetadata(2520)).toEqual({
      kind: 'seek',
      targetSec: 1260,
      clearFreshStart: true,
    });

    // Within 2s tolerance keeps planned seek time untouched
    ctrl.planNewTrack({
      explicitStartSec: null,
      progress: 0.5,
      estDuration: 1800,
      skipIntroSecs: 0,
      skipEndingSecs: 60,
    });
    expect(ctrl.resolveLocalLoadedMetadata(1801)).toEqual({
      kind: 'seek',
      targetSec: 900,
      clearFreshStart: true,
    });

    // Explicit user seek before loadedmetadata clears duration correction
    ctrl.planNewTrack({
      explicitStartSec: null,
      progress: 0.5,
      estDuration: 1800,
      skipIntroSecs: 0,
      skipEndingSecs: 60,
    });
    ctrl.onUserSeek(400, 1800, 60);
    expect(ctrl.resolveLocalLoadedMetadata(2520)).toEqual({ kind: 'none' });

    // Restored snapshot preserves exact ms without applying fractional duration correction
    ctrl.resetForRestore(900, 1800, 60);
    expect(ctrl.resolveLocalLoadedMetadata(2520)).toEqual({
      kind: 'seek',
      targetSec: 900,
      clearFreshStart: true,
    });
  });

  it('corrects resumed Chromecast seek target when Cast reports real DAI duration', () => {
    const ctrl = new PlaybackSeekController();
    ctrl.planNewTrack({
      explicitStartSec: null,
      progress: 0.5,
      estDuration: 1800,
      skipIntroSecs: 0,
      skipEndingSecs: 60,
      isCasting: true,
    });

    // Fallback RSS duration (reportedDurationSecs null) must NOT consume correction
    expect(ctrl.resolveCastUpdate(900, 1800, null)).toEqual({ kind: 'none' });

    // Real Chromecast duration (2520s) arrives -> corrects to 0.50 * 2520 = 1260s
    expect(ctrl.resolveCastUpdate(902, 2520, 2520)).toEqual({
      kind: 'seek',
      targetSec: 1260,
      clearSkipIntro: false,
      clearFraction: true,
    });
    expect(ctrl.shouldTriggerOutro(2470, 2520, 60)).toBe(true);

    // Subsequent Cast timeupdate does not re-seek
    expect(ctrl.resolveCastUpdate(1265, 2520, 2520)).toEqual({ kind: 'none' });
  });
});
