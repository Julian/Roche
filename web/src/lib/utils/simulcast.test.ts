import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { endpoints } from '../api/endpoints';
import {
  MAX_SIMULCAST_GROUP_SIZE,
  type FeedLinksResponse,
  type FeedLinkView,
  type LinkCandidateItem,
  type ReaderLinkedSource,
  type SimulcastScanReport,
} from '../api/types';
import {
  canLinkMoreSources,
  filterLinkableCounterpartFeeds,
  formatFeedLinkCreatedToast,
  formatFeedLinkPairAccessibleLabel,
  formatFeedLinkPairSummary,
  formatFeedMatchReason,
  formatLinkCandidateMetaParts,
  formatLinkedSourceAccessibleLabel,
  formatLinkedSourceDuration,
  formatLinkedSourceLabel,
  formatSimulcastScanToast,
  hasDuplicateLinkedSourceLabel,
  linkedFormatBadgeLabel,
  linkedSourceFormatTag,
  linkedSourceOriginLabel,
  resolveLinkModalKeyAction,
  resolveYoutubeSideFeed,
} from './simulcast';

describe('simulcast formatting helpers', () => {
  it('computes dual-format and multi-source badge labels for item rows', () => {
    // Unlinked items render no badge
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 0, has_linked_audio: false, has_linked_video: false },
        { hasAudio: true, isVideo: false },
      ),
    ).toBeNull();

    // Podcast linked with YouTube -> Audio + Video
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: false, has_linked_video: true },
        { hasAudio: true, isVideo: false },
      ),
    ).toBe('Audio + Video');

    // YouTube linked with Podcast -> Audio + Video
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: true, has_linked_video: false },
        { hasAudio: false, isVideo: true },
      ),
    ).toBe('Audio + Video');

    // Blog article linked with both Podcast & YouTube -> Audio + Video
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 2, has_linked_audio: true, has_linked_video: true },
        { hasAudio: false, isVideo: false },
      ),
    ).toBe('Audio + Video');

    // Blog article linked with Podcast only -> + Audio
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: true, has_linked_video: false },
        { hasAudio: false, isVideo: false },
      ),
    ).toBe('+ Audio');

    // Blog article linked with YouTube only -> + Video
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: false, has_linked_video: true },
        { hasAudio: false, isVideo: false },
      ),
    ).toBe('+ Video');

    // Two articles linked -> 2 sources
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: false, has_linked_video: false },
        { hasAudio: false, isVideo: false },
      ),
    ).toBe('2 sources');

    // Same-format links (Podcast + Podcast, Video + Video) render N sources instead of + Audio/+ Video
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: true, has_linked_video: false },
        { hasAudio: true, isVideo: false },
      ),
    ).toBe('2 sources');
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 1, has_linked_audio: false, has_linked_video: true },
        { hasAudio: false, isVideo: true },
      ),
    ).toBe('2 sources');
    expect(
      linkedFormatBadgeLabel(
        { linked_count: 2, has_linked_audio: true, has_linked_video: false },
        { hasAudio: true, isVideo: false },
      ),
    ).toBe('3 sources');
  });

  it('formats linked source labels, duplicate disambiguators, durations, and origins', () => {
    const podSrc: ReaderLinkedSource = {
      entry_id: 'pod-1',
      feed_id: 'f-pod',
      feed_title: 'Mindscape',
      feed_type: 'podcast',
      url: 'https://pod.example/1',
      title: 'Ep 1',
      entry_kind: 'podcast_episode',
      content_type: 'audio',
      thumbnail_url: null,
      feed_thumbnail_url: null,
      favicon_candidates: [],
      duration: 3900,
      is_current: true,
      link_origin: null,
    };
    const ytSrc: ReaderLinkedSource = {
      entry_id: 'yt-1',
      feed_id: 'f-yt',
      feed_title: 'Mindscape',
      feed_type: 'youtube',
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      title: 'Ep 1 Video',
      entry_kind: 'video',
      content_type: 'video',
      thumbnail_url: null,
      feed_thumbnail_url: null,
      favicon_candidates: [],
      duration: 4200,
      is_current: false,
      link_origin: 'auto_match',
    };
    const standaloneSrc: ReaderLinkedSource = {
      entry_id: 'art-1',
      feed_id: null,
      feed_title: null,
      feed_type: null,
      url: 'https://blog.example/1',
      title: 'Transcript',
      entry_kind: 'article',
      content_type: 'article',
      thumbnail_url: null,
      feed_thumbnail_url: null,
      favicon_candidates: [],
      duration: null,
      is_current: false,
      link_origin: 'manual',
    };

    expect(formatLinkedSourceLabel(podSrc)).toBe('Mindscape');
    expect(formatLinkedSourceLabel(standaloneSrc)).toBe('Article');
    expect(linkedSourceFormatTag(podSrc)).toBe('Podcast');
    expect(linkedSourceFormatTag(ytSrc)).toBe('YouTube');
    expect(linkedSourceFormatTag(standaloneSrc)).toBe('Article');

    expect(hasDuplicateLinkedSourceLabel([podSrc, ytSrc, standaloneSrc], podSrc)).toBe(true);
    expect(hasDuplicateLinkedSourceLabel([podSrc, ytSrc, standaloneSrc], standaloneSrc)).toBe(
      false,
    );
    expect(formatLinkedSourceAccessibleLabel(podSrc, [podSrc, ytSrc])).toBe('Mindscape (Podcast)');
    expect(formatLinkedSourceAccessibleLabel(ytSrc, [podSrc, ytSrc])).toBe('Mindscape (YouTube)');
    expect(
      formatLinkedSourceAccessibleLabel({ ...ytSrc, feed_title: 'Mindscape YouTube' }, [
        podSrc,
        { ...ytSrc, feed_title: 'Mindscape YouTube' },
      ]),
    ).toBe('Mindscape YouTube');

    expect(formatLinkedSourceDuration(podSrc)).toBe('1h 5m');
    expect(formatLinkedSourceDuration(ytSrc)).toBe('1:10:00');
    expect(formatLinkedSourceDuration(standaloneSrc)).toBeNull();

    expect(linkedSourceOriginLabel(null)).toBeNull();
    expect(linkedSourceOriginLabel('manual')).toBe('Manual');
    expect(linkedSourceOriginLabel('auto_url')).toBe('URL match');
    expect(linkedSourceOriginLabel('auto_match')).toBe('Auto-matched');

    expect(canLinkMoreSources(0)).toBe(true);
    expect(canLinkMoreSources(MAX_SIMULCAST_GROUP_SIZE - 1)).toBe(true);
    expect(canLinkMoreSources(MAX_SIMULCAST_GROUP_SIZE)).toBe(false);
  });

  it('formats link candidate metadata parts without duplicating format tags already in feed title', () => {
    const candidate: LinkCandidateItem = {
      entry_id: 'yt-9',
      title: 'Episode 300',
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      thumbnail_url: null,
      feed_id: 'yt-feed',
      feed_title: 'Mindscape YouTube',
      feed_type: 'youtube',
      feed_thumbnail_url: null,
      favicon_candidates: [],
      entry_kind: 'video',
      content_type: 'video',
      published_at: '2026-04-15',
      duration: 215,
    };
    expect(formatLinkCandidateMetaParts(candidate)).toEqual([
      'Mindscape YouTube',
      '3:35',
      'Apr 15, 2026',
    ]);

    const genericFeedCandidate: LinkCandidateItem = {
      ...candidate,
      feed_title: 'Sean Carroll',
    };
    expect(formatLinkCandidateMetaParts(genericFeedCandidate)).toEqual([
      'Sean Carroll',
      'YouTube',
      '3:35',
      'Apr 15, 2026',
    ]);
  });

  it('guards LinkEntryModal keyboard actions against stale/debouncing/loading candidate lists', () => {
    // Enter while debouncing triggers immediate search instead of selecting stale candidate #0
    expect(
      resolveLinkModalKeyAction({
        key: 'Enter',
        query: 'quantum',
        lastSearchedQuery: '',
        hasPendingDebounce: true,
        loading: false,
        candidateCount: 3,
        activeIndex: 0,
      }),
    ).toEqual({ kind: 'search_now' });

    // Arrow keys while debouncing, loading, or query-mismatched are suppressed
    expect(
      resolveLinkModalKeyAction({
        key: 'ArrowDown',
        query: 'quantum',
        lastSearchedQuery: '',
        hasPendingDebounce: true,
        loading: false,
        candidateCount: 3,
        activeIndex: 0,
      }),
    ).toEqual({ kind: 'suppress' });
    expect(
      resolveLinkModalKeyAction({
        key: 'Enter',
        query: 'quantum',
        lastSearchedQuery: 'quantum',
        hasPendingDebounce: false,
        loading: true,
        candidateCount: 3,
        activeIndex: 0,
      }),
    ).toEqual({ kind: 'suppress' });
    expect(
      resolveLinkModalKeyAction({
        key: 'ArrowUp',
        query: 'quantum',
        lastSearchedQuery: 'quantum',
        hasPendingDebounce: false,
        loading: true,
        candidateCount: 3,
        activeIndex: 1,
      }),
    ).toEqual({ kind: 'suppress' });

    // Fresh results support wrapping arrow navigation and Enter selection
    expect(
      resolveLinkModalKeyAction({
        key: 'ArrowDown',
        query: 'quantum',
        lastSearchedQuery: 'quantum',
        hasPendingDebounce: false,
        loading: false,
        candidateCount: 3,
        activeIndex: 2,
      }),
    ).toEqual({ kind: 'highlight', index: 0 });
    expect(
      resolveLinkModalKeyAction({
        key: 'ArrowUp',
        query: 'quantum',
        lastSearchedQuery: 'quantum',
        hasPendingDebounce: false,
        loading: false,
        candidateCount: 3,
        activeIndex: 0,
      }),
    ).toEqual({ kind: 'highlight', index: 2 });
    expect(
      resolveLinkModalKeyAction({
        key: 'Enter',
        query: 'quantum',
        lastSearchedQuery: 'quantum',
        hasPendingDebounce: false,
        loading: false,
        candidateCount: 3,
        activeIndex: 1,
      }),
    ).toEqual({ kind: 'select', index: 1 });
  });

  it('formats feed match reasons, resolves YouTube sides, and formats pair toasts', () => {
    expect(formatFeedMatchReason('site_url_youtube_match')).toBe('Channel URL match');
    expect(formatFeedMatchReason('exact_normalized_title')).toBe('Matching title');
    expect(formatFeedMatchReason('observed_cross_links', 1)).toBe('1 cross-link');
    expect(formatFeedMatchReason('observed_cross_links', 3)).toBe('3 cross-links');
    expect(formatFeedMatchReason('observed_cross_links', 0)).toBe('Observed cross-links');
    expect(formatFeedMatchReason('shared_domain_and_title')).toBe('Shared site');
    expect(formatFeedMatchReason('partial_title_overlap')).toBe('Similar title');

    expect(
      resolveYoutubeSideFeed({
        feed_a_id: 'pod-1',
        feed_a_type: 'podcast',
        feed_b_id: 'yt-1',
        feed_b_type: 'youtube',
        static_video_feed_id: 'yt-1',
      }),
    ).toEqual({ id: 'yt-1', isStatic: true });

    expect(
      resolveYoutubeSideFeed({
        feed_a_id: 'yt-2',
        feed_a_type: 'youtube',
        feed_b_id: 'rss-1',
        feed_b_type: 'rss',
        static_video_feed_id: null,
      }),
    ).toEqual({ id: 'yt-2', isStatic: false });

    expect(
      resolveYoutubeSideFeed({
        feed_a_id: 'pod-1',
        feed_a_type: 'podcast',
        feed_b_id: 'rss-1',
        feed_b_type: 'rss',
        static_video_feed_id: null,
      }),
    ).toBeNull();

    expect(
      resolveYoutubeSideFeed({
        feed_a_id: 'yt-1',
        feed_a_type: 'youtube',
        feed_b_id: 'yt-2',
        feed_b_type: 'youtube',
        static_video_feed_id: null,
      }),
    ).toBeNull();

    expect(
      formatFeedLinkPairAccessibleLabel({
        feed_a_title: 'Behind the Bastards',
        feed_a_type: 'podcast',
        feed_b_title: 'Behind the Bastards',
        feed_b_type: 'youtube',
      }),
    ).toBe('Behind the Bastards (Podcast) and Behind the Bastards (YouTube)');

    expect(
      formatFeedLinkPairSummary('Behind the Bastards', 'podcast', 'Behind the Bastards', 'youtube'),
    ).toBe('Behind the Bastards feeds');
    expect(
      formatFeedLinkPairSummary('Mindscape Podcast', 'podcast', 'Sean Carroll', 'youtube'),
    ).toBe('Mindscape Podcast and Sean Carroll');
    expect(formatFeedLinkPairSummary(null, 'podcast', '', 'youtube')).toBe('Podcast and YouTube');

    expect(
      formatFeedLinkCreatedToast({
        feed_a_title: 'Behind the Bastards',
        feed_a_type: 'podcast',
        feed_b_title: 'Behind the Bastards',
        feed_b_type: 'youtube',
        newly_linked_entries: 22,
      }),
    ).toBe('Linked Behind the Bastards feeds · 22 episodes combined');

    expect(
      formatFeedLinkCreatedToast({
        feed_a_title: 'Mindscape Podcast',
        feed_a_type: 'podcast',
        feed_b_title: 'Sean Carroll',
        feed_b_type: 'youtube',
        newly_linked_entries: 1,
      }),
    ).toBe('Linked Mindscape Podcast and Sean Carroll · 1 episode combined');

    expect(
      formatFeedLinkCreatedToast({
        feed_a_title: 'Mindscape Podcast',
        feed_a_type: 'podcast',
        feed_b_title: 'Sean Carroll',
        feed_b_type: 'youtube',
        newly_linked_entries: 0,
      }),
    ).toBe('Linked Mindscape Podcast and Sean Carroll');
  });

  it('filters linkable counterpart feeds sorting cross-type before same-type and excluding active links', () => {
    const feeds = [
      {
        id: 'pod-1',
        feed_type: 'podcast' as const,
        title: 'The Mindscape Podcast',
        url: 'https://pod1.example',
      },
      {
        id: 'pod-2',
        feed_type: 'podcast' as const,
        title: 'Another Podcast (Patreon)',
        url: 'https://pod2.example',
      },
      {
        id: 'pod-3',
        feed_type: 'podcast' as const,
        title: 'Bonus Feed',
        url: 'https://pod3.example',
      },
      {
        id: 'yt-1',
        feed_type: 'youtube' as const,
        title: 'Zeta Channel',
        url: 'https://yt1.example',
      },
      {
        id: 'yt-2',
        feed_type: 'youtube' as const,
        title: 'The Alpha Channel',
        url: 'https://yt2.example',
      },
      { id: 'rss-1', feed_type: 'rss' as const, title: 'Beta Blog', url: 'https://rss1.example' },
      {
        id: 'rss-2',
        feed_type: 'rss' as const,
        title: 'Rejected Blog',
        url: 'https://rss2.example',
      },
    ];
    const existingLinks: Array<Pick<FeedLinkView, 'feed_a_id' | 'feed_b_id' | 'status'>> = [
      { feed_a_id: 'pod-1', feed_b_id: 'yt-1', status: 'linked' },
      { feed_a_id: 'pod-1', feed_b_id: 'rss-2', status: 'rejected' },
    ];

    const result = filterLinkableCounterpartFeeds(feeds, 'pod-1', existingLinks);
    // Cross-type feeds first (sorted ignoring articles), then same-type feeds (sorted ignoring articles)
    expect(result.map((f) => f.id)).toEqual(['yt-2', 'rss-1', 'rss-2', 'pod-2', 'pod-3']);
    expect(filterLinkableCounterpartFeeds(feeds, null, existingLinks)).toEqual([]);
    expect(filterLinkableCounterpartFeeds(feeds, 'missing', existingLinks)).toEqual([]);
  });

  it('formats simulcast scan report toast messages cleanly', () => {
    const baseReport: SimulcastScanReport = {
      dry_run: false,
      feeds_scanned: 10,
      feed_links_created: 0,
      entry_links_created: 0,
      proposed_feed_links: [],
      suggested_feed_links: [],
      proposed_entry_links: [],
    };

    expect(formatSimulcastScanToast(baseReport)).toBe('No new simulcasts found');
    expect(
      formatSimulcastScanToast({ ...baseReport, feed_links_created: 2, entry_links_created: 14 }),
    ).toBe('Linked 2 feed pairs and 14 episodes');
    expect(
      formatSimulcastScanToast({ ...baseReport, feed_links_created: 1, entry_links_created: 1 }),
    ).toBe('Linked 1 feed pair and 1 episode');
    expect(formatSimulcastScanToast({ ...baseReport, feed_links_created: 1 })).toBe(
      'Linked 1 feed pair',
    );
    expect(formatSimulcastScanToast({ ...baseReport, entry_links_created: 5 })).toBe(
      'Linked 5 episodes',
    );
    expect(
      formatSimulcastScanToast({
        ...baseReport,
        suggested_feed_links: [
          {
            feed_a_id: 'f1',
            feed_a_title: 'Pod',
            feed_a_type: 'podcast',
            feed_a_thumbnail_url: null,
            feed_a_favicon_candidates: [],
            feed_b_id: 'f2',
            feed_b_title: 'YT',
            feed_b_type: 'youtube',
            feed_b_thumbnail_url: null,
            feed_b_favicon_candidates: [],
            reason: 'partial_title_overlap',
            confidence: 0.72,
            observed_cross_links: 0,
          },
        ],
      }),
    ).toBe('Found 1 suggested feed pair');
  });
});

describe('endpoints.simulcast', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('dispatches typed simulcast REST endpoints with expected paths, params, and payloads', async () => {
    const getSpy = vi.spyOn(api, 'get').mockResolvedValue({} as never);
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({} as never);
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue({} as never);
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValue(undefined as never);

    await endpoints.simulcast.linkEntries('entry/1', 'entry/2');
    expect(postSpy).toHaveBeenCalledWith('/api/v1/entries/entry%2F1/links', {
      target_entry_id: 'entry/2',
    });

    await endpoints.simulcast.unlinkEntryPair('entry/1', 'entry/2');
    expect(deleteSpy).toHaveBeenCalledWith('/api/v1/entries/entry%2F1/links/entry%2F2');

    await endpoints.simulcast.splitEntry('entry/1');
    expect(postSpy).toHaveBeenCalledWith('/api/v1/entries/entry%2F1/split');

    const ac = new AbortController();
    await endpoints.simulcast.searchLinkCandidates('entry-1', 'quantum', 15, ac.signal);
    expect(getSpy).toHaveBeenCalledWith(
      '/api/v1/entries/entry-1/link-candidates?q=quantum&limit=15',
      ac.signal,
    );

    await endpoints.simulcast.listFeedLinks();
    expect(getSpy).toHaveBeenCalledWith('/api/v1/feed-links');

    await endpoints.simulcast.createFeedLink({
      feed_a_id: 'f1',
      feed_b_id: 'f2',
      static_video_feed_id: 'f2',
    });
    expect(postSpy).toHaveBeenCalledWith('/api/v1/feed-links', {
      feed_a_id: 'f1',
      feed_b_id: 'f2',
      static_video_feed_id: 'f2',
    });

    await endpoints.simulcast.updateFeedLink({
      feed_a_id: 'f1',
      feed_b_id: 'f2',
      static_video_feed_id: null,
    });
    expect(patchSpy).toHaveBeenCalledWith('/api/v1/feed-links', {
      feed_a_id: 'f1',
      feed_b_id: 'f2',
      static_video_feed_id: null,
    });

    await endpoints.simulcast.deleteFeedLink('f/1', 'f/2');
    expect(deleteSpy).toHaveBeenCalledWith('/api/v1/feed-links/f%2F1/f%2F2');

    await endpoints.simulcast.scanSimulcasts({ dry_run: false });
    expect(postSpy).toHaveBeenCalledWith('/api/v1/simulcast/scan', { dry_run: false });

    await endpoints.simulcast.scanSimulcasts();
    expect(postSpy).toHaveBeenCalledWith('/api/v1/simulcast/scan');

    const mockFeedLinksRes: FeedLinksResponse = {
      links: [],
      suggestions: [
        {
          feed_a_id: 'pod-1',
          feed_a_title: 'Show',
          feed_a_type: 'podcast',
          feed_a_thumbnail_url: null,
          feed_a_favicon_candidates: [],
          feed_b_id: 'yt-1',
          feed_b_title: 'Show Video',
          feed_b_type: 'youtube',
          feed_b_thumbnail_url: null,
          feed_b_favicon_candidates: [],
          reason: 'partial_title_overlap',
          confidence: 0.75,
          observed_cross_links: 0,
        },
      ],
    };
    getSpy.mockResolvedValueOnce(mockFeedLinksRes);
    const listed = await endpoints.simulcast.listFeedLinks();
    expect(listed.suggestions).toHaveLength(1);
    expect(listed.suggestions[0]?.reason).toBe('partial_title_overlap');
  });
});
