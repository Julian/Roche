import { describe, expect, it } from 'vitest';
import type { Feed, WorkspaceSearchResults } from '../api/types';
import {
  countWorkspaceSearchHits,
  feedInboxHref,
  formatSearchFeedMeta,
  hasMoreWorkspaceSearchHits,
} from './searchFeeds';

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-1',
    feed_type: 'rss',
    url: 'https://editorial.example/rss.xml',
    site_url: 'https://www.editorial.example',
    title: 'Editorial Essays',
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
    unread_count: 0,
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

describe('searchFeeds utilities', () => {
  it('builds inbox hrefs selecting new when unread > 0 and all otherwise', () => {
    expect(feedInboxHref({ id: 'feed-1', unread_count: 3 })).toBe('/?status=new&feed=feed-1');
    expect(feedInboxHref({ id: 'feed-1', unread_count: 0 })).toBe('/?status=all&feed=feed-1');
    expect(feedInboxHref({ id: 'feed/a b', unread_count: 1 })).toBe(
      '/?status=new&feed=feed%2Fa%20b',
    );
  });

  it('formats concise metadata with host fallback, unread count, and feed stats', () => {
    expect(
      formatSearchFeedMeta(
        makeFeed({
          site_url: 'https://www.youtube.com/channel/UC123',
          url: 'https://www.youtube.com/feeds/videos.xml?channel_id=UC123',
        }),
      ),
    ).toBe('youtube.com');

    expect(
      formatSearchFeedMeta(
        makeFeed({
          site_url: 'https://editorial.example',
          unread_count: 4,
          consumed_count: 2,
          entry_count: 15,
        }),
      ),
    ).toBe('editorial.example · 4 new · 2 consumed · 15 entries');

    expect(
      formatSearchFeedMeta(
        makeFeed({
          site_url: null,
          url: 'https://feeds.podcast.example/show.xml',
          unread_count: 0,
          consumed_count: 0,
          entry_count: 1,
        }),
      ),
    ).toBe('feeds.podcast.example · 1 entry');

    // Falls back to feed url when site_url is empty or malformed
    expect(
      formatSearchFeedMeta(
        makeFeed({
          site_url: 'not-a-valid-url',
          url: 'https://notes.example.org/atom.xml',
          unread_count: 1,
          consumed_count: 0,
          entry_count: 0,
        }),
      ),
    ).toBe('notes.example.org · 1 new');

    expect(
      formatSearchFeedMeta(
        makeFeed({
          site_url: null,
          url: 'not-a-url',
          unread_count: 0,
          consumed_count: 0,
          entry_count: 0,
        }),
      ),
    ).toBeNull();
  });

  it('counts total workspace hits and detects truncation flags across all groups', () => {
    const empty: WorkspaceSearchResults = {
      query: 'design',
      feeds: [],
      catalog_entries: [],
      collections: [],
      want_entries: [],
      inbox_items: [],
      diary_logs: [],
      feeds_has_more: false,
      catalog_entries_has_more: false,
      collections_has_more: false,
      want_entries_has_more: false,
      inbox_items_has_more: false,
      diary_logs_has_more: false,
    };
    expect(countWorkspaceSearchHits(empty)).toBe(0);
    expect(hasMoreWorkspaceSearchHits(empty)).toBe(false);

    const populated: WorkspaceSearchResults = {
      ...empty,
      feeds: [makeFeed()],
      catalog_entries: [{} as never, {} as never],
      collections: [{} as never],
      want_entries: [{} as never],
      inbox_items: [{} as never, {} as never, {} as never],
      diary_logs: [{} as never],
      inbox_items_has_more: true,
    };
    expect(countWorkspaceSearchHits(populated)).toBe(9);
    expect(hasMoreWorkspaceSearchHits(populated)).toBe(true);
  });
});
