import type { ContentType, EntryKind } from '../api/types';

export interface PlayableAudioLikeItem {
  audio_url?: string | null;
  video_url?: string | null;
  content_type?: ContentType | null;
  entry_kind?: EntryKind | null;
}

/**
 * Returns true if an item is a playable audio/podcast item eligible for audio playback
 * and the synced Up Next audio queue.
 */
export function isPlayableAudioItem(
  item: PlayableAudioLikeItem | null | undefined,
  audioMediaId?: string | null,
): boolean {
  if (!item) return false;
  return Boolean(
    item.audio_url?.trim() ||
      audioMediaId ||
      item.content_type === 'audio' ||
      (item.entry_kind === 'podcast_episode' && item.video_url?.trim()),
  );
}
