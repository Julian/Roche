import type { Feed, UpdateFeedRequest } from '../api/types';
import { clampFeedPollInterval } from './feedSubscribe';
import { normalizeUrlInput } from './format';
import { shouldRefreshAfterFeedUpdate } from './inboxUnread';
import { buildPodcastUpdatePayload } from './podcastSettings';
import type { FeedEditDraft } from './unsavedChanges';

function normalizedFeedUrl(raw: string | null | undefined): string {
  const clean = (raw ?? '').trim();
  if (!clean) return '';
  return normalizeUrlInput(clean) || clean;
}

/**
 * Returns `true` when the user has edited the Feed URL box relative to the saved `feed.url`.
 */
export function isFeedUrlDraftDirty(
  feed: Pick<Feed, 'url'>,
  draft: Pick<FeedEditDraft, 'url'>,
): boolean {
  return normalizedFeedUrl(draft.url) !== normalizedFeedUrl(feed.url);
}

/**
 * Builds the `PATCH /api/v1/feeds/{id}` request body from the saved `feed` and edited `draft`.
 */
export function buildFeedUpdatePayload(feed: Feed, draft: FeedEditDraft): UpdateFeedRequest {
  const normalizedUrl = normalizeUrlInput(draft.url);
  const urlChanged = normalizedUrl !== feed.url;
  const trimmedTitle = draft.title.trim();
  const existingTitle = (feed.title ?? '').trim();
  const titleChanged = trimmedTitle !== existingTitle;
  const clampedPoll = clampFeedPollInterval(draft.poll_interval);
  const baselinePoll = clampFeedPollInterval(feed.poll_interval) ?? feed.poll_interval;
  const pollChangedOrLegacy =
    clampedPoll !== undefined &&
    (clampedPoll !== baselinePoll || feed.poll_interval !== baselinePoll);
  const showInInboxChanged = Boolean(draft.show_in_inbox) !== Boolean(feed.show_in_inbox);
  const isYouTube = feed.feed_type === 'youtube' || draft.feed_type === 'youtube';
  const isRss = draft.feed_type === 'rss';
  const isPodcast = draft.feed_type === 'podcast';

  return {
    url: urlChanged ? normalizedUrl : undefined,
    title: titleChanged ? trimmedTitle : undefined,
    poll_interval: pollChangedOrLegacy ? clampedPoll : undefined,
    feed_type: draft.feed_type,
    include_shorts: isYouTube ? draft.include_shorts : undefined,
    fetch_full_content: isRss
      ? draft.fetch_full_content
      : feed.fetch_full_content
        ? false
        : undefined,
    show_in_inbox: showInInboxChanged ? draft.show_in_inbox : undefined,
    ...(isPodcast ? buildPodcastUpdatePayload(draft.podcast) : {}),
  };
}

/**
 * Formats the post-save confirmation toast describing whether background refresh/backfill started.
 */
export function formatFeedUpdateSuccessMessage(
  prev: Pick<Feed, 'url' | 'include_shorts' | 'fetch_full_content'>,
  updated: Pick<Feed, 'is_active' | 'url' | 'include_shorts' | 'fetch_full_content'>,
): string {
  const shouldRefresh = shouldRefreshAfterFeedUpdate(prev, updated);
  if (!shouldRefresh) return 'Updated feed';
  if (prev.url !== updated.url) {
    return 'Updated feed URL (refreshing in background)';
  }
  const enabledFullContent = !prev.fetch_full_content && Boolean(updated.fetch_full_content);
  if (enabledFullContent) {
    return 'Updated feed settings (fetching full articles in background)';
  }
  return 'Updated feed settings (refreshing in background)';
}

/**
 * Formats the inline result message after a foreground single-feed refresh completes inside the
 * Feed Settings modal.
 */
export function formatFeedRefreshResultMessage(
  prev: Pick<Feed, 'unread_count' | 'entry_count' | 'last_error'>,
  refreshed: Pick<Feed, 'unread_count' | 'entry_count' | 'last_error'>,
): string {
  const err = refreshed.last_error?.trim();
  if (err) {
    return err;
  }
  const newUnread = Math.max(0, refreshed.unread_count - prev.unread_count);
  if (newUnread > 0) {
    return `Refreshed — ${newUnread.toLocaleString('en-US')} new item${newUnread === 1 ? '' : 's'}`;
  }
  const newEntries = Math.max(0, refreshed.entry_count - prev.entry_count);
  if (newEntries > 0) {
    return `Refreshed — ${newEntries.toLocaleString('en-US')} item${newEntries === 1 ? '' : 's'} added`;
  }
  if (prev.last_error && !refreshed.last_error) {
    return 'Refreshed — feed is healthy and up to date';
  }
  return 'Refreshed — already up to date';
}
