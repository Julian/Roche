import { describe, expect, it } from 'vitest';
import {
  resolveAudioPlayerBarPresentation,
  resolveOpenNotesLinkLabel,
} from './audioPlayerBarPresentation';

describe('resolveAudioPlayerBarPresentation', () => {
  it('adapts transport controls and labels cleanly for music tracks', () => {
    const withNext = resolveAudioPlayerBarPresentation({
      isMusicTrack: true,
      hasNextQueued: true,
      rate: 1,
      hasPodcastSpeedOverride: true,
      activeSkipIntroSecs: 30,
      activeSkipEndingSecs: 15,
    });

    expect(withNext.isMusic).toBe(true);
    expect(withNext.leadingButtonKind).toBe('restart');
    expect(withNext.leadingButtonTitle).toBe('Restart track');
    expect(withNext.leadingButtonAriaLabel).toBe('Restart track');
    expect(withNext.showForwardSkipButton).toBe(false);
    expect(withNext.nextButtonTitle).toBe('Play next queued track');
    expect(withNext.nextButtonAriaLabel).toBe('Play next queued track');
    expect(withNext.speedButtonTitle).toBe('Playback settings · 1x · session speed');
    expect(withNext.settingsPopoverAriaLabel).toBe('Playback speed settings');
    expect(withNext.openNotesLinkLabel).toBe('Open track details →');

    const withoutNext = resolveAudioPlayerBarPresentation({
      isMusicTrack: true,
      hasNextQueued: false,
      rate: 1.25,
      hasPodcastSpeedOverride: false,
      activeSkipIntroSecs: 0,
      activeSkipEndingSecs: 0,
    });

    expect(withoutNext.nextButtonTitle).toBe('No next track in Up Next');
    expect(withoutNext.nextButtonAriaLabel).toBe('No next track in Up Next');
    expect(withoutNext.speedButtonTitle).toBe('Playback settings · 1.25x · session speed');
  });

  it('preserves podcast transport controls, override hints, and copy for spoken word', () => {
    const overriddenPodcast = resolveAudioPlayerBarPresentation({
      isMusicTrack: false,
      hasNextQueued: true,
      rate: 1.5,
      hasPodcastSpeedOverride: true,
      activeSkipIntroSecs: 30,
      activeSkipEndingSecs: 45,
    });

    expect(overriddenPodcast.isMusic).toBe(false);
    expect(overriddenPodcast.leadingButtonKind).toBe('rewind');
    expect(overriddenPodcast.leadingButtonTitle).toBe('Back 15 seconds');
    expect(overriddenPodcast.leadingButtonAriaLabel).toBeUndefined();
    expect(overriddenPodcast.showForwardSkipButton).toBe(true);
    expect(overriddenPodcast.nextButtonTitle).toBe('Play next queued episode');
    expect(overriddenPodcast.nextButtonAriaLabel).toBe('Play next queued episode');
    expect(overriddenPodcast.speedButtonTitle).toBe(
      'Playback settings · 1.5x · podcast speed · skip 30s/45s',
    );
    expect(overriddenPodcast.settingsPopoverAriaLabel).toBe('Playback speed and trim settings');
    expect(overriddenPodcast.openNotesLinkLabel).toBe('Open episode notes →');

    const plainPodcastEmptyQueue = resolveAudioPlayerBarPresentation({
      isMusicTrack: false,
      hasNextQueued: false,
      rate: 1,
      hasPodcastSpeedOverride: false,
      activeSkipIntroSecs: 0,
      activeSkipEndingSecs: 0,
    });

    expect(plainPodcastEmptyQueue.nextButtonTitle).toBe('No next episode in Up Next');
    expect(plainPodcastEmptyQueue.nextButtonAriaLabel).toBe('Play next queued episode');
    expect(plainPodcastEmptyQueue.speedButtonTitle).toBe('Playback settings · 1x');
  });

  it('resolves open notes link labels directly without extra store inputs', () => {
    expect(resolveOpenNotesLinkLabel(true)).toBe('Open track details →');
    expect(resolveOpenNotesLinkLabel(false)).toBe('Open episode notes →');
  });
});
