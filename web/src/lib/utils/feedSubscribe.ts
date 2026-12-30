import type { CreateFeedRequest, FeedType } from '../api/types';
import { buildPodcastCreatePayload, type PodcastSettingsDraft } from './podcastSettings';
import { isYouTubeChannelInput } from './video';

export type SubscribeFeedTypeOption = 'auto' | FeedType;

export interface SubscribeFormState {
  url: string;
  selectedType: SubscribeFeedTypeOption;
  typeTouched: boolean;
  title: string;
  includeShorts: boolean;
  fetchFullContent: boolean;
  showInInbox: boolean;
  podcast: PodcastSettingsDraft;
}

/**
 * Resolves the subscribe dropdown value as the user types a URL when they have not
 * explicitly overridden the feed type: YouTube channel/playlist inputs surface the
 * YouTube-specific controls while non-YouTube inputs remain on Auto-detect.
 */
export function resolveAutoSubscribeType(
  rawUrl: string,
  currentType: SubscribeFeedTypeOption,
  typeTouched: boolean,
): SubscribeFeedTypeOption {
  if (typeTouched) return currentType;
  if (isYouTubeChannelInput(rawUrl)) return 'youtube';
  return currentType === 'youtube' ? 'auto' : currentType;
}

/**
 * Builds the `CreateFeedRequest` payload from the subscribe form.
 * When `typeTouched` is false (or `'auto'` is selected), omits `feed_type` so the
 * server can auto-detect Podcasts, YouTube, arXiv, and RSS feeds.
 */
export function buildCreateFeedRequest(form: SubscribeFormState): CreateFeedRequest {
  const explicitType: FeedType | undefined =
    form.typeTouched && form.selectedType !== 'auto' ? form.selectedType : undefined;
  const isYouTubeInput =
    explicitType === 'youtube' || (!explicitType && isYouTubeChannelInput(form.url));

  const payload: CreateFeedRequest = {
    url: form.url,
    title: form.title.trim() || null,
    show_in_inbox: form.showInInbox,
  };
  if (explicitType) {
    payload.feed_type = explicitType;
  }
  if (isYouTubeInput) {
    payload.include_shorts = form.includeShorts;
  } else if (explicitType === 'rss') {
    payload.fetch_full_content = form.fetchFullContent;
  } else if (explicitType === 'podcast') {
    Object.assign(payload, buildPodcastCreatePayload(form.podcast));
  }
  return payload;
}
