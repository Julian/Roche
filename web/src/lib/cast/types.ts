// Minimal TypeScript declarations for the lazy-loaded Google Cast Web Sender SDK.

export interface CastImage {
  url: string;
}

export interface CastGenericMediaMetadata {
  title?: string;
  subtitle?: string;
  artist?: string;
  albumName?: string;
  images?: CastImage[];
}

export interface CastMediaCustomData {
  mediaId?: string;
  remoteAudioUrl?: string;
  publicArtworkUrl?: string;
  [key: string]: unknown;
}

export interface CastMediaInfo {
  contentId: string;
  contentType: string;
  duration?: number | null;
  metadata?: CastGenericMediaMetadata;
  customData?: CastMediaCustomData | null;
}

export interface CastLoadRequest {
  autoplay?: boolean;
  currentTime?: number;
  playbackRate?: number;
  media: CastMediaInfo;
}

export interface CastMediaSession {
  mediaSessionId: number;
  playerState?: string;
  idleReason?: string | null;
  currentTime?: number | null;
  media?: {
    contentId?: string;
    contentType?: string;
    duration?: number | null;
    metadata?: CastGenericMediaMetadata | null;
    customData?: CastMediaCustomData | null;
  } | null;
  customData?: CastMediaCustomData | null;
  getEstimatedTime?: () => number;
  setPlaybackRate?: (
    rate: number,
    successCallback?: () => void,
    errorCallback?: (err: unknown) => void,
  ) => void;
}

export interface CastDeviceInfo {
  friendlyName?: string;
}

export interface CastSession {
  getCastDevice(): CastDeviceInfo | null;
  getMediaSession(): CastMediaSession | null;
  loadMedia(request: CastLoadRequest): Promise<string | null | undefined>;
  sendMessage(namespace: string, message: Record<string, unknown>): Promise<void>;
}

export interface CastSessionStateEventData {
  sessionState: string;
  session?: CastSession | null;
}

export interface CastContext {
  setOptions(options: {
    receiverApplicationId: string;
    autoJoinPolicy: string;
  }): void;
  requestSession(): Promise<string | null | undefined>;
  endCurrentSession(stopCasting: boolean): void;
  getCurrentSession(): CastSession | null;
  addEventListener(
    type: string,
    handler: (event: CastSessionStateEventData) => void,
  ): void;
}

export interface CastRemotePlayer {
  isConnected: boolean;
  isMediaLoaded: boolean;
  isPaused: boolean;
  currentTime: number;
  duration: number;
  playerState: string | null;
  title?: string | null;
  mediaInfo?: CastMediaInfo | null;
}

export interface CastRemotePlayerChangedEvent {
  field: string;
  value: unknown;
}

export interface CastRemotePlayerController {
  playOrPause(): void;
  seek(): void;
  stop(): void;
  addEventListener(
    type: string,
    handler: (event: CastRemotePlayerChangedEvent) => void,
  ): void;
}

export interface CastFrameworkGlobal {
  CastContext: {
    getInstance(): CastContext;
  };
  CastContextEventType: {
    SESSION_STATE_CHANGED: string;
  };
  SessionState: {
    SESSION_STARTED: string;
    SESSION_RESUMED: string;
    SESSION_ENDED: string;
    SESSION_START_FAILED: string;
  };
  RemotePlayer: new () => CastRemotePlayer;
  RemotePlayerController: new (player: CastRemotePlayer) => CastRemotePlayerController;
  RemotePlayerEventType: {
    IS_CONNECTED_CHANGED: string;
    IS_MEDIA_LOADED_CHANGED: string;
    IS_PAUSED_CHANGED: string;
    CURRENT_TIME_CHANGED: string;
    DURATION_CHANGED: string;
    PLAYER_STATE_CHANGED: string;
    MEDIA_INFO_CHANGED?: string;
  };
}

export interface ChromeCastGlobal {
  AutoJoinPolicy: {
    ORIGIN_SCOPED: string;
  };
  Image: new (url: string) => CastImage;
  media: {
    DEFAULT_MEDIA_RECEIVER_APPLICATION_ID: string;
    MediaInfo: new (contentId: string, contentType: string) => CastMediaInfo;
    GenericMediaMetadata: new () => CastGenericMediaMetadata;
    LoadRequest: new (mediaInfo: CastMediaInfo) => CastLoadRequest;
  };
}

export interface CastWindow extends Window {
  chrome?: {
    cast?: ChromeCastGlobal;
  };
  cast?: {
    framework?: CastFrameworkGlobal;
  };
  __onGCastApiAvailable?: (isAvailable: boolean, reason?: string) => void;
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
