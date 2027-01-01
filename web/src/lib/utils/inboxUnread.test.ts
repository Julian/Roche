import { describe, expect, it } from 'vitest';
import type { Feed, Item } from '../api/types';
import {
  computeBackfillUnreadDelta,
  computeQueueUnreadDelta,
  computeUnreadRemovalEffect,
  isUnreadFeedItem,
  shouldFeedCountTowardInbox,
  shouldItemCountTowardInbox,
  shouldRefreshAfterFeedUpdate,
} from './inboxUnread';

function makeItem(overrides: Partial<Item> = {}): Item {
  return {
    id: 'item-1',
    entry_kind: 'article',
    feed_id: 'feed-1',
    feed_url: 'https://example.org/rss.xml',
    feed_title: 'Example Feed',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    title: 'Sample Item',
    url: 'https://example.org/post-1',
    author: null,
    published_at: '2026-05-01T10:00:00Z',
    created_at: '2026-05-01T10:00:00Z',
    summary: null,
    content_html: null,
    thumbnail_url: null,
    audio_url: null,
    video_url: null,
    content_type: 'article',
    status: 'unread',
    inbox_state: 'unread',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: null,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
    ...overrides,
  };
}

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-1',
    feed_type: 'rss',
    url: 'https://example.org/rss.xml',
    site_url: 'https://example.org',
    title: 'Example Feed',
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    last_polled: null,
    last_polled_by: null,
    last_error: null,
    last_error_by: null,
    consecutive_failures: 0,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
    created_at: '2026-01-01T00:00:00Z',
    unread_count: 3,
    consumed_count: 0,
    entry_count: 0,
    latest_entry_at: null,
    auto_download_episodes: false,
    custom_playback_speed: null,
    skip_intro_secs: 0,
    skip_ending_secs: 0,
    skip_silence: null,
    volume_boost: null,
    new_episodes_action: 'inbox',
    include_filter: '',
    exclude_filter: '',
    min_duration_secs: null,
    ...overrides,
  };
}

describe('inboxUnread helpers', () => {
  it('checks feed, item inbox eligibility, and unread feed state accurately', () => {
    expect(shouldFeedCountTowardInbox({ show_in_inbox: true })).toBe(true);
    expect(shouldFeedCountTowardInbox({ show_in_inbox: false })).toBe(false);
    expect(shouldFeedCountTowardInbox(null)).toBe(false);

    expect(shouldItemCountTowardInbox({ feed_id: 'feed-1', feed_show_in_inbox: true })).toBe(true);
    expect(shouldItemCountTowardInbox({ feed_id: 'feed-1', feed_show_in_inbox: false })).toBe(
      false,
    );
    expect(shouldItemCountTowardInbox({ feed_id: null, feed_show_in_inbox: false })).toBe(false);
    expect(shouldItemCountTowardInbox({ feed_id: null, feed_show_in_inbox: true })).toBe(false);
    expect(shouldItemCountTowardInbox(undefined)).toBe(false);

    expect(isUnreadFeedItem(makeItem())).toBe(true);
    expect(isUnreadFeedItem(makeItem({ inbox_state: 'none' }))).toBe(false);
    expect(isUnreadFeedItem(makeItem({ inbox_state: 'dismissed' }))).toBe(false);
    expect(isUnreadFeedItem(makeItem({ is_finished: true }))).toBe(false);
    expect(isUnreadFeedItem(makeItem({ status: 'archived' }))).toBe(false);
    expect(isUnreadFeedItem(makeItem({ feed_id: null }))).toBe(false);
  });

  it('guards YouTube backfill global unread delta by feed.show_in_inbox', () => {
    expect(computeBackfillUnreadDelta(makeFeed({ show_in_inbox: true }), 15)).toBe(15);
    expect(computeBackfillUnreadDelta(makeFeed({ show_in_inbox: false }), 15)).toBe(0);
    expect(computeBackfillUnreadDelta(makeFeed({ show_in_inbox: true }), 0)).toBe(0);
    expect(computeBackfillUnreadDelta(makeFeed({ show_in_inbox: true }), -2)).toBe(0);
    expect(computeBackfillUnreadDelta(null, 10)).toBe(0);
  });

  it('decrements per-feed count for hidden feed items without decrementing global Inbox count', () => {
    // Visible unread inbox feed item -> decrements both global and feed unread counts
    expect(
      computeUnreadRemovalEffect(
        makeItem({
          feed_id: 'feed-visible',
          status: 'unread',
          inbox_state: 'unread',
          is_finished: false,
          feed_show_in_inbox: true,
        }),
      ),
    ).toEqual({
      decrementGlobal: true,
      decrementFeedId: 'feed-visible',
    });

    // Hidden unread inbox feed item -> decrements per-feed count ONLY, NOT global Inbox count
    expect(
      computeUnreadRemovalEffect(
        makeItem({
          feed_id: 'feed-hidden',
          status: 'unread',
          inbox_state: 'unread',
          is_finished: false,
          feed_show_in_inbox: false,
        }),
      ),
    ).toEqual({
      decrementGlobal: false,
      decrementFeedId: 'feed-hidden',
    });

    // Auto-queued / non-inbox feed item (inbox_state: 'none' with status: 'unread') -> decrements neither
    expect(
      computeUnreadRemovalEffect(
        makeItem({
          feed_id: 'feed-visible',
          status: 'unread',
          inbox_state: 'none',
          is_finished: false,
          feed_show_in_inbox: true,
        }),
      ),
    ).toEqual({
      decrementGlobal: false,
      decrementFeedId: null,
    });

    // Already finished or archived item -> decrements neither
    expect(
      computeUnreadRemovalEffect(
        makeItem({
          feed_id: 'feed-visible',
          status: 'unread',
          inbox_state: 'unread',
          is_finished: true,
          feed_show_in_inbox: true,
        }),
      ),
    ).toEqual({
      decrementGlobal: false,
      decrementFeedId: null,
    });
    expect(
      computeUnreadRemovalEffect(
        makeItem({
          feed_id: 'feed-visible',
          status: 'archived',
          inbox_state: 'dismissed',
          feed_show_in_inbox: true,
        }),
      ),
    ).toEqual({
      decrementGlobal: false,
      decrementFeedId: null,
    });

    // Manual saved item (no feed_id) -> decrements neither
    expect(
      computeUnreadRemovalEffect(
        makeItem({
          feed_id: null,
          status: 'unread',
          inbox_state: 'none',
          feed_show_in_inbox: false,
        }),
      ),
    ).toEqual({
      decrementGlobal: false,
      decrementFeedId: null,
    });
  });

  it('guards QueuePage optimistic unread deltas by inbox_state, is_finished, and feed_show_in_inbox', () => {
    const visibleItem = makeItem({
      feed_id: 'feed-1',
      status: 'unread',
      inbox_state: 'unread',
      is_finished: false,
      feed_show_in_inbox: true,
    });
    const hiddenItem = makeItem({
      feed_id: 'feed-2',
      status: 'unread',
      inbox_state: 'unread',
      is_finished: false,
      feed_show_in_inbox: false,
    });
    const nonInboxFeedItem = makeItem({
      feed_id: 'feed-1',
      status: 'unread',
      inbox_state: 'none',
      is_finished: false,
      feed_show_in_inbox: true,
    });
    const finishedFeedItem = makeItem({
      feed_id: 'feed-1',
      status: 'unread',
      inbox_state: 'unread',
      is_finished: true,
      feed_show_in_inbox: true,
    });
    const savedItem = makeItem({
      feed_id: null,
      status: 'unread',
      inbox_state: 'none',
      feed_show_in_inbox: false,
    });

    expect(computeQueueUnreadDelta(visibleItem, 'finish')).toBe(-1);
    expect(computeQueueUnreadDelta(visibleItem, 'dismiss')).toBe(-1);
    expect(computeQueueUnreadDelta(visibleItem, 'restore')).toBe(1);

    for (const item of [hiddenItem, nonInboxFeedItem, finishedFeedItem, savedItem]) {
      expect(computeQueueUnreadDelta(item, 'finish')).toBe(0);
      expect(computeQueueUnreadDelta(item, 'dismiss')).toBe(0);
      expect(computeQueueUnreadDelta(item, 'restore')).toBe(0);
    }
  });

  it('does not trigger background refresh when only show_in_inbox changes', () => {
    const prev = makeFeed({
      show_in_inbox: true,
      fetch_full_content: false,
      include_shorts: false,
    });

    expect(shouldRefreshAfterFeedUpdate(prev, { ...prev, show_in_inbox: false })).toBe(false);
    expect(
      shouldRefreshAfterFeedUpdate(
        { ...prev, show_in_inbox: false },
        { ...prev, show_in_inbox: true },
      ),
    ).toBe(false);

    // Still refreshes on URL change, enabling shorts, or enabling full content on active feeds
    expect(
      shouldRefreshAfterFeedUpdate(prev, { ...prev, url: 'https://example.org/atom.xml' }),
    ).toBe(true);
    expect(shouldRefreshAfterFeedUpdate(prev, { ...prev, include_shorts: true })).toBe(true);
    expect(shouldRefreshAfterFeedUpdate(prev, { ...prev, fetch_full_content: true })).toBe(true);
    expect(
      shouldRefreshAfterFeedUpdate(prev, { ...prev, fetch_full_content: true, is_active: false }),
    ).toBe(false);
  });
});
