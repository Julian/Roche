/// <reference types="chromecast-caf-sender" />

// Augment `@types/chrome`'s Cast declarations for CAF properties used at runtime.
declare global {
  interface Window {
    chrome?: typeof chrome;
  }
  namespace chrome.cast.media {
    const DEFAULT_MEDIA_RECEIVER_APPLICATION_ID: string | undefined;
    interface Media {
      setPlaybackRate?: (
        rate: number,
        successCallback?: () => void,
        errorCallback?: (err: unknown) => void,
      ) => void;
    }
  }
}

export interface CastMediaCustomData {
  mediaId?: string;
  remoteAudioUrl?: string;
  publicArtworkUrl?: string;
  [key: string]: unknown;
}

export function inferAudioMimeType(rawUrl: string): string {
  try {
    const pathname = new URL(rawUrl).pathname.toLowerCase();
    if (pathname.endsWith('.m4a') || pathname.endsWith('.mp4') || pathname.endsWith('.aac')) {
      return 'audio/mp4';
    }
    if (pathname.endsWith('.ogg') || pathname.endsWith('.oga') || pathname.endsWith('.opus')) {
      return 'audio/ogg';
    }
    if (pathname.endsWith('.wav')) {
      return 'audio/wav';
    }
    if (pathname.endsWith('.webm')) {
      return 'audio/webm';
    }
    if (pathname.endsWith('.flac')) {
      return 'audio/flac';
    }
  } catch {
    // Fall back to audio/mpeg
  }
  return 'audio/mpeg';
}
