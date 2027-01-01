import { describe, expect, it } from 'vitest';
import type { Feed } from '../api/types';
import {
  buildFeedUpdatePayload,
  formatFeedRefreshResultMessage,
  formatFeedUpdateSuccessMessage,
  isFeedUrlDraftDirty,
} from './feedEditPayload';
import { createFeedEditDraft } from './unsavedChanges';

function makeFeed(overrides: Partial<Feed> = {}): Feed {
  return {
    id: 'feed-1',
    feed_type: 'podcast',
    url: 'https://old.example.com/podcast.xml',
    site_url: 'https://old.example.com',
    title: 'The Distance',
    description: null,
    thumbnail_url: null,
    language: null,
    poll_interval: 60,
    last_polled: null,
    last_polled_by: null,
    last_error: 'Upstream server returned HTTP 404',
    last_error_by: null,
    consecutive_failures: 3,
    is_active: true,
    include_shorts: false,
    fetch_full_content: false,
    show_in_inbox: true,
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
    created_at: '2026-01-01T00:00:00Z',
    unread_count: 0,
    consumed_count: 0,
    entry_count: 0,
    latest_entry_at: null,
    ...overrides,
  };
}

describe('feedEditPayload helpers', () => {
  it('detects dirty feed URL edits with scheme and whitespace normalization', () => {
    const feed = makeFeed({ url: 'https://example.com/feed.xml' });
    expect(isFeedUrlDraftDirty(feed, { url: 'https://example.com/feed.xml' })).toBe(false);
    expect(isFeedUrlDraftDirty(feed, { url: '  example.com/feed.xml  ' })).toBe(false);
    expect(
      isFeedUrlDraftDirty(feed, { url: 'https://thedistance.basecamp.com/podcast-feed.xml' }),
    ).toBe(true);
    expect(isFeedUrlDraftDirty(feed, { url: 'http://example.com/feed.xml' })).toBe(true);
  });

  it('builds PATCH payload for podcast URL updates without clobbering unchanged fields', () => {
    const feed = makeFeed();
    const draft = createFeedEditDraft(feed);
    draft.url = '  https://thedistance.basecamp.com/podcast-feed.xml  ';

    const payload = buildFeedUpdatePayload(feed, draft);
    expect(payload).toEqual({
      url: 'https://thedistance.basecamp.com/podcast-feed.xml',
      title: undefined,
      poll_interval: undefined,
      feed_type: 'podcast',
      include_shorts: undefined,
      fetch_full_content: undefined,
      show_in_inbox: undefined,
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
    });
  });

  it('clamps legacy poll intervals and omits podcast settings for RSS feeds', () => {
    const rss = makeFeed({
      feed_type: 'rss',
      poll_interval: 10080,
      title: null,
      fetch_full_content: false,
    });
    const draft = createFeedEditDraft(rss);
    draft.show_in_inbox = false;

    const payload = buildFeedUpdatePayload(rss, draft);
    expect(payload.poll_interval).toBe(1440);
    expect(payload.title).toBeUndefined();
    expect(payload.show_in_inbox).toBe(false);
    expect(payload.feed_type).toBe('rss');
    expect(payload.fetch_full_content).toBe(false);
    expect('custom_playback_speed' in payload).toBe(false);
  });

  it('formats post-save messages accurately for URL, full-content, shorts, and plain updates', () => {
    const base = makeFeed({
      feed_type: 'rss',
      url: 'https://old.example/rss.xml',
      fetch_full_content: false,
      include_shorts: false,
      is_active: true,
    });
    expect(
      formatFeedUpdateSuccessMessage(base, {
        ...base,
        url: 'https://new.example/rss.xml',
      }),
    ).toBe('Updated feed URL (refreshing in background)');
    expect(
      formatFeedUpdateSuccessMessage(base, {
        ...base,
        fetch_full_content: true,
      }),
    ).toBe('Updated feed settings (fetching full articles in background)');
    expect(
      formatFeedUpdateSuccessMessage(base, {
        ...base,
        include_shorts: true,
      }),
    ).toBe('Updated feed settings (refreshing in background)');
    expect(formatFeedUpdateSuccessMessage(base, base)).toBe('Updated feed');
    expect(
      formatFeedUpdateSuccessMessage(base, {
        ...base,
        is_active: false,
        url: 'https://new.example/rss.xml',
      }),
    ).toBe('Updated feed');
  });

  it('formats foreground refresh results for new items, recovery, and up-to-date states', () => {
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 1, entry_count: 5, last_error: null },
        { unread_count: 2, entry_count: 6, last_error: null },
      ),
    ).toBe('Refreshed — 1 new item');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 0, entry_count: 5, last_error: null },
        { unread_count: 3, entry_count: 8, last_error: null },
      ),
    ).toBe('Refreshed — 3 new items');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 0, entry_count: 5, last_error: null },
        { unread_count: 0, entry_count: 7, last_error: null },
      ),
    ).toBe('Refreshed — 2 items added');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 0, entry_count: 5, last_error: 'HTTP 404' },
        { unread_count: 0, entry_count: 5, last_error: null },
      ),
    ).toBe('Refreshed — feed is healthy and up to date');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 0, entry_count: 5, last_error: null },
        { unread_count: 0, entry_count: 6, last_error: null },
      ),
    ).toBe('Refreshed — 1 item added');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 3, entry_count: 8, last_error: null },
        { unread_count: 1, entry_count: 8, last_error: null },
      ),
    ).toBe('Refreshed — already up to date');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 0, entry_count: 5, last_error: null },
        { unread_count: 0, entry_count: 5, last_error: 'HTTP 502 Bad Gateway' },
      ),
    ).toBe('HTTP 502 Bad Gateway');
    expect(
      formatFeedRefreshResultMessage(
        { unread_count: 0, entry_count: 5, last_error: null },
        { unread_count: 0, entry_count: 5, last_error: null },
      ),
    ).toBe('Refreshed — already up to date');
  });

  it('handles whitespace-only inputs, RSS-to-podcast switches, and YouTube include_shorts', () => {
    const rss = makeFeed({
      feed_type: 'rss',
      fetch_full_content: true,
      title: 'Old Title',
    });
    const draft = createFeedEditDraft(rss);
    draft.url = '   ';
    draft.title = '   ';
    draft.feed_type = 'podcast';
    const switched = buildFeedUpdatePayload(rss, draft);
    expect(switched.url).toBe('');
    expect(switched.title).toBe('');
    expect(switched.feed_type).toBe('podcast');
    expect(switched.fetch_full_content).toBe(false);
    expect(switched.new_episodes_action).toBe('inbox');

    const yt = makeFeed({ feed_type: 'youtube', include_shorts: false });
    const ytDraft = createFeedEditDraft(yt);
    ytDraft.include_shorts = true;
    const ytPayload = buildFeedUpdatePayload(yt, ytDraft);
    expect(ytPayload.include_shorts).toBe(true);
    expect(ytPayload.fetch_full_content).toBeUndefined();
  });
});
