import { describe, expect, it } from 'vitest';
import { createDefaultPodcastSettingsDraft } from './podcastSettings';
import {
  buildCreateFeedRequest,
  clampFeedPollInterval,
  computePostSubscribeFilterReset,
  isPodcastSubscribeInput,
  MAX_FEED_POLL_INTERVAL,
  MIN_FEED_POLL_INTERVAL,
  resolveAutoSubscribeType,
  type SubscribeFormState,
} from './feedSubscribe';

function makeForm(overrides: Partial<SubscribeFormState> = {}): SubscribeFormState {
  return {
    url: 'https://feeds.simplecast.com/example',
    selectedType: 'auto',
    typeTouched: false,
    title: '',
    includeShorts: false,
    fetchFullContent: false,
    showInInbox: true,
    podcast: createDefaultPodcastSettingsDraft(),
    ...overrides,
  };
}

describe('feedSubscribe', () => {
  it('clamps feed poll interval to server bounds [5, 1440] and rejects malformed numbers', () => {
    expect(MIN_FEED_POLL_INTERVAL).toBe(5);
    expect(MAX_FEED_POLL_INTERVAL).toBe(1440);
    expect(clampFeedPollInterval('60')).toBe(60);
    expect(clampFeedPollInterval('060')).toBe(60);
    expect(clampFeedPollInterval(1)).toBe(5);
    expect(clampFeedPollInterval(10080)).toBe(1440);
    expect(clampFeedPollInterval('1440')).toBe(1440);
    expect(clampFeedPollInterval('1e21')).toBe(1440);
    expect(clampFeedPollInterval('60abc')).toBeUndefined();
    expect(clampFeedPollInterval('Infinity')).toBeUndefined();
    expect(clampFeedPollInterval('')).toBeUndefined();
    expect(clampFeedPollInterval(null)).toBeUndefined();
  });

  it('auto-switches untouched dropdown to youtube/podcast and cleanly reverts to auto', () => {
    expect(resolveAutoSubscribeType('@3Blue1Brown', 'auto', false)).toBe('youtube');
    expect(resolveAutoSubscribeType('', 'youtube', false)).toBe('auto');
    expect(resolveAutoSubscribeType('', 'podcast', false)).toBe('auto');
    expect(resolveAutoSubscribeType('https://blog.example/rss.xml', 'youtube', false)).toBe('auto');
    expect(resolveAutoSubscribeType('https://blog.example/rss.xml', 'podcast', false)).toBe('auto');
    expect(resolveAutoSubscribeType('https://podcast.example/rss.xml', 'auto', false)).toBe('auto');

    // Podcast schemes, wrappers, suffixes, known hosts, and directory links auto-switch to podcast
    for (const podcastUrl of [
      'https://subscribeonandroid.com/example.com/feed/podcast/',
      'subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/',
      'pcast://feeds.example.org/show.xml',
      'itpc://feeds.example.org/show.xml',
      'podcast://feeds.example.org/show.xml',
      'podcasts://feeds.example.org/show.xml',
      'pcast:https://feeds.example.org/show.xml',
      'PCAST:http://feeds.example.org/show.xml',
      'feed:https://subscribeonandroid.com/example.com/feed/podcast/',
      'https://example.org/feed/podcast',
      'https://example.org/feed/podcast/',
      'https://example.org/feed/podcast/my-show',
      'https://example.org/?feed=podcast',
      'https://example.org/podcast/rss',
      'https://example.org/podcast/feed',
      'https://example.org/podcast.json',
      'https://example.org/podcast/feed.json',
      'https://www.omnycontent.com/d/playlist/org/show/podcast.rss',
      'https://feeds.megaphone.fm/vergecast',
      'https://feeds.simplecast.com/54nAGcIl',
      'https://feeds.transistor.fm/my-show',
      'https://feeds.buzzsprout.com/12345.rss',
      'https://rss.buzzsprout.com/12345.rss',
      'https://feeds.libsyn.com/12345/rss',
      'https://feeds.acast.com/public/shows/my-show',
      'https://feeds.captivate.fm/my-show/',
      'https://feeds.npr.org/510289/podcast.xml',
      'https://rss.art19.com/my-show',
      'https://feeds.blubrry.com/feeds/my-show.xml',
      'https://podcasts.apple.com/us/podcast/my-show/id123456789',
      'https://itunes.apple.com/us/podcast/id123456789',
      'https://overcast.fm/itunes123456789/my-show',
      'https://overcast.fm/+AbCdEf123',
      'https://pca.st/abc123',
      'https://pocketcasts.com/podcast/my-show/abc-123',
    ]) {
      expect(isPodcastSubscribeInput(podcastUrl), podcastUrl).toBe(true);
      expect(resolveAutoSubscribeType(podcastUrl, 'auto', false), podcastUrl).toBe('podcast');
      expect(resolveAutoSubscribeType(podcastUrl, 'youtube', false), podcastUrl).toBe('podcast');
    }

    // Bare root pages, non-podcast directory pages, non-feed assets, and malformed wrappers do not false-positive
    for (const nonPodcast of [
      '',
      '   ',
      'https://blog.example/rss.xml',
      'https://podcast.example/rss.xml',
      'https://feeds.npr.org/1001/rss.xml',
      'https://feeds.simplecast.com/',
      'https://feeds.simplecast.com/cover.png',
      'https://feeds.simplecast.com/ep1.mp3',
      'https://feeds.simplecast.com/index.html',
      'https://feeds.megaphone.fm/~tracking',
      'https://podcasts.apple.com/',
      'https://podcasts.apple.com/us/podcast',
      'https://podcasts.apple.com/us/podcast/id0000',
      'https://podcasts.apple.com/us/artist/12345',
      'https://overcast.fm/',
      'https://overcast.fm/login',
      'https://overcast.fm/about',
      'https://overcast.fm/podcasts',
      'https://overcast.fm/privacy',
      'https://overcast.fm/itunes000',
      'https://overcast.fm/+',
      'https://pca.st/',
      'https://pocketcasts.com/podcasts',
      'https://pocketcasts.com/podcast/',
      'https://subscribeonandroid.com/',
      'https://subscribeonandroid.com/about',
      'https://subscribeonandroid.com//example.com/feed.xml',
      'https://subscribeonandroid.com/https://',
      'https://subscribeonandroid.com/example.com/../secret',
      'https://subscribeonandroid.com/example.com/%2e%2e/secret',
      'https://subscribeonandroid.com/faq.html?v=1',
      'https://subscribeonandroid.com/index.php?p=1',
      'https://subscribeonandroid.com/sitemap.xml?page=1',
      'https://subscribeonandroid.com/v1.2/guide',
      'https://subscribeonandroid.com/ep1.mp3?v=1',
      'pcast://',
      'pcast:///feed.xml',
      'pcast://ftp://example.com/feed.xml',
      'pcast://@example.com/feed.xml',
      'pcast:https://',
      'javascript:alert(1)',
    ]) {
      expect(isPodcastSubscribeInput(nonPodcast), nonPodcast).toBe(false);
    }

    // Respects explicit user override
    expect(resolveAutoSubscribeType('@3Blue1Brown', 'rss', true)).toBe('rss');
    expect(resolveAutoSubscribeType('https://feeds.simplecast.com/example', 'rss', true)).toBe(
      'rss',
    );
    expect(resolveAutoSubscribeType('https://blog.example/rss.xml', 'youtube', true)).toBe(
      'youtube',
    );
    expect(resolveAutoSubscribeType('https://blog.example/rss.xml', 'podcast', true)).toBe(
      'podcast',
    );
  });

  it('omits feed_type when untouched so the server can auto-detect podcasts', () => {
    const payload = buildCreateFeedRequest(
      makeForm({ selectedType: 'podcast', typeTouched: false, fetchFullContent: true }),
    );
    expect('feed_type' in payload).toBe(false);
    expect(payload.feed_type).toBeUndefined();
    expect(payload.fetch_full_content).toBeUndefined();
    expect(payload).toEqual({
      url: 'https://feeds.simplecast.com/example',
      title: null,
      show_in_inbox: true,
    });
  });

  it('omits feed_type for untouched auto-detected podcasts while forwarding edited podcast settings', () => {
    const podcastDraft = createDefaultPodcastSettingsDraft();
    podcastDraft.skip_intro_secs = '25';
    const payload = buildCreateFeedRequest(
      makeForm({
        url: 'https://feeds.simplecast.com/example',
        selectedType: 'podcast',
        typeTouched: false,
        podcast: podcastDraft,
      }),
    );
    expect('feed_type' in payload).toBe(false);
    expect(payload.skip_intro_secs).toBe(25);
  });

  it('omits feed_type for untouched YouTube handles while still forwarding include_shorts', () => {
    const payload = buildCreateFeedRequest(
      makeForm({
        url: '@3Blue1Brown',
        selectedType: 'youtube',
        typeTouched: false,
        includeShorts: true,
      }),
    );
    expect('feed_type' in payload).toBe(false);
    expect(payload.include_shorts).toBe(true);
  });

  it('includes explicit feed_type and type-specific settings when user explicitly chooses a type', () => {
    const rssPayload = buildCreateFeedRequest(
      makeForm({
        url: 'https://blog.example/rss.xml',
        selectedType: 'rss',
        typeTouched: true,
        title: '  My Blog  ',
        fetchFullContent: true,
        showInInbox: false,
      }),
    );
    expect(rssPayload).toEqual({
      url: 'https://blog.example/rss.xml',
      feed_type: 'rss',
      title: 'My Blog',
      show_in_inbox: false,
      fetch_full_content: true,
    });

    const podcastDraft = createDefaultPodcastSettingsDraft();
    podcastDraft.skip_intro_secs = '30';
    const podcastPayload = buildCreateFeedRequest(
      makeForm({
        selectedType: 'podcast',
        typeTouched: true,
        podcast: podcastDraft,
      }),
    );
    expect(podcastPayload.feed_type).toBe('podcast');
    expect(podcastPayload.skip_intro_secs).toBe(30);
    expect(podcastPayload.fetch_full_content).toBeUndefined();
  });

  it('clears only the active filters that would hide a newly subscribed feed', () => {
    const createdPodcast = {
      feed_type: 'podcast' as const,
      is_active: true,
      last_error: null,
      title: 'Design Radio',
      url: 'https://feeds.simplecast.com/design-radio',
      site_url: 'https://designradio.example',
      description: null,
    };

    // Matching filters stay untouched
    expect(
      computePostSubscribeFilterReset(createdPodcast, 'Design Radio', {
        statusFilter: 'active',
        kindFilter: 'podcast',
        searchQuery: 'design',
      }),
    ).toEqual({
      statusFilter: 'active',
      kindFilter: 'podcast',
      searchQuery: 'design',
      changed: false,
      kindChanged: false,
    });

    // Non-matching status, kind, and search filters reset cleanly
    expect(
      computePostSubscribeFilterReset(createdPodcast, 'Design Radio', {
        statusFilter: 'paused',
        kindFilter: 'rss',
        searchQuery: 'typography',
      }),
    ).toEqual({
      statusFilter: 'all',
      kindFilter: 'all',
      searchQuery: '',
      changed: true,
      kindChanged: true,
    });

    expect(
      computePostSubscribeFilterReset(createdPodcast, 'Design Radio', {
        statusFilter: 'errors',
        kindFilter: 'all',
        searchQuery: '',
      }),
    ).toEqual({
      statusFilter: 'all',
      kindFilter: 'all',
      searchQuery: '',
      changed: true,
      kindChanged: false,
    });
  });
});
