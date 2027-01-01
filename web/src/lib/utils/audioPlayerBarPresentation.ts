import { formatSpeedDisplay, formatTrimClock } from './playbackTrim';

export interface AudioPlayerBarPresentationInput {
  isMusicTrack: boolean;
  hasNextQueued: boolean;
  rate: number;
  hasPodcastSpeedOverride: boolean;
  activeSkipIntroSecs: number;
  activeSkipEndingSecs: number;
}

export interface AudioPlayerBarPresentation {
  isMusic: boolean;
  leadingButtonKind: 'restart' | 'rewind';
  leadingButtonTitle: string;
  leadingButtonAriaLabel: string | undefined;
  showForwardSkipButton: boolean;
  nextButtonTitle: string;
  nextButtonAriaLabel: string;
  speedButtonTitle: string;
  settingsPopoverAriaLabel: string;
  openNotesLinkLabel: string;
}

export function resolveOpenNotesLinkLabel(isMusicTrack: boolean): string {
  return isMusicTrack ? 'Open track details →' : 'Open episode notes →';
}

export function resolveAudioPlayerBarPresentation(
  input: AudioPlayerBarPresentationInput,
): AudioPlayerBarPresentation {
  const speedDisplay = formatSpeedDisplay(input.rate);
  const openNotesLinkLabel = resolveOpenNotesLinkLabel(input.isMusicTrack);

  if (input.isMusicTrack) {
    const nextLabel = input.hasNextQueued ? 'Play next queued track' : 'No next track in Up Next';
    return {
      isMusic: true,
      leadingButtonKind: 'restart',
      leadingButtonTitle: 'Restart track',
      leadingButtonAriaLabel: 'Restart track',
      showForwardSkipButton: false,
      nextButtonTitle: nextLabel,
      nextButtonAriaLabel: nextLabel,
      speedButtonTitle: `Playback settings · ${speedDisplay} · session speed`,
      settingsPopoverAriaLabel: 'Playback speed settings',
      openNotesLinkLabel,
    };
  }

  const speedParts = [`Playback settings · ${speedDisplay}`];
  if (input.hasPodcastSpeedOverride) speedParts.push('podcast speed');
  if (input.activeSkipIntroSecs > 0 || input.activeSkipEndingSecs > 0) {
    speedParts.push(
      `skip ${formatTrimClock(input.activeSkipIntroSecs)}/${formatTrimClock(input.activeSkipEndingSecs)}`,
    );
  }

  return {
    isMusic: false,
    leadingButtonKind: 'rewind',
    leadingButtonTitle: 'Back 15 seconds',
    leadingButtonAriaLabel: undefined,
    showForwardSkipButton: true,
    nextButtonTitle: input.hasNextQueued
      ? 'Play next queued episode'
      : 'No next episode in Up Next',
    nextButtonAriaLabel: 'Play next queued episode',
    speedButtonTitle: speedParts.join(' · '),
    settingsPopoverAriaLabel: 'Playback speed and trim settings',
    openNotesLinkLabel,
  };
}
