import { afterEach, describe, expect, it, vi } from 'vitest';
import { endpoints } from '../api/endpoints';
import { smartTube } from '../cast/smarttube.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import {
  resolveCatalogEntryPresentation,
  type CatalogEntryPresentationInput,
} from './catalogEntryPresentation';

function makeEntry(
  overrides: Partial<CatalogEntryPresentationInput> = {},
): CatalogEntryPresentationInput {
  return {
    id: 'entry-1',
    kind: 'article',
    title: 'Systems Architecture',
    creators: ['Ada Lovelace'],
    url: 'https://example.com/systems',
    thumbnail_url: 'https://cdn.example/cover.jpg',
    ...overrides,
  };
}

describe('resolveCatalogEntryPresentation', () => {
  afterEach(() => {
    dearrow.resetForTests();
    smartTube.activeDevice = null;
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('resolves reader, catalog, and subscribed podcast routes across openReaderOnPrimary modes', () => {
    const subscribed = new Set(['pod-1']);
    const readers = new Set(['pod-1', 'ep-1', 'art-1']);

    // Subscribed podcast always routes to all feed items and never treats itself as a reader item
    const pod = resolveCatalogEntryPresentation(
      makeEntry({ id: 'pod-1', kind: 'podcast', title: 'Deep Cuts' }),
      { subscribedFeedIds: subscribed, readerItemIds: readers, returnTo: '/diary' },
    );
    expect(pod.isPodcastFeed).toBe(true);
    expect(pod.hasReader).toBe(false);
    expect(pod.href).toBe('/?status=all&feed=pod-1');
    expect(pod.entryHref).toBe('/entries/pod-1?return_to=%2Fdiary');
    expect(pod.readerHref).toBe('/reader/pod-1?return_to=%2Fdiary');

    // Unsubscribed podcast stays on entry detail (preserving return_to and ID encoding)
    const manualPod = resolveCatalogEntryPresentation(
      makeEntry({ id: 'pod manual/2', kind: 'podcast', title: 'Manual Show' }),
      { subscribedFeedIds: subscribed, readerItemIds: readers, returnTo: '/diary' },
    );
    expect(manualPod.isPodcastFeed).toBe(false);
    expect(manualPod.hasReader).toBe(false);
    expect(manualPod.href).toBe('/entries/pod%20manual%2F2?return_to=%2Fdiary');
    expect(manualPod.entryHref).toBe('/entries/pod%20manual%2F2?return_to=%2Fdiary');

    // Reader-openable entry routes to /reader when openReaderOnPrimary is true (default)
    const direct = resolveCatalogEntryPresentation(
      makeEntry({ id: 'ep-1', kind: 'podcast_episode' }),
      { subscribedFeedIds: subscribed, readerItemIds: readers, returnTo: '/search?q=foo' },
    );
    expect(direct.isPodcastFeed).toBe(false);
    expect(direct.hasReader).toBe(true);
    expect(direct.href).toBe('/reader/ep-1?return_to=%2Fsearch%3Fq%3Dfoo');
    expect(direct.entryHref).toBe('/entries/ep-1?return_to=%2Fsearch%3Fq%3Dfoo');

    // Diary exactEdition routes readerHref with edition=exact so the played edition stays open
    const diaryExact = resolveCatalogEntryPresentation(
      makeEntry({ id: 'ep-1', kind: 'podcast_episode' }),
      {
        subscribedFeedIds: subscribed,
        readerItemIds: readers,
        returnTo: '/diary',
        exactEdition: true,
      },
    );
    expect(diaryExact.href).toBe('/reader/ep-1?edition=exact&return_to=%2Fdiary');
    expect(diaryExact.readerHref).toBe('/reader/ep-1?edition=exact&return_to=%2Fdiary');

    // Surfaces with separate Read -> badges keep primary href on /entries while preserving hasReader
    const split = resolveCatalogEntryPresentation(
      makeEntry({ id: 'art-1', kind: 'article' }),
      {
        subscribedFeedIds: subscribed,
        readerItemIds: readers,
        openReaderOnPrimary: false,
      },
    );
    expect(split.hasReader).toBe(true);
    expect(split.href).toBe('/entries/art-1');
    expect(split.entryHref).toBe('/entries/art-1');
    expect(split.readerHref).toBe('/reader/art-1');
  });

  it('deduplicates feed titles against creators and falls back to distinct feed title for SmartTube channel', () => {
    smartTube.activeDevice = {
      id: 'tv-1',
      name: 'Living Room TV',
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
    };
    const resolveLinkSpy = vi.spyOn(smartTube, 'resolveLink');

    // Feed title duplicating creator (case/diacritic insensitive) is omitted from feedTitle
    const dup = resolveCatalogEntryPresentation(
      makeEntry({
        id: 'vid-dup',
        kind: 'video',
        creators: ['Café Talks'],
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
      {
        readerItemIds: new Set(['vid-dup']),
        entryFeedTitles: { 'vid-dup': 'cafe talks' },
      },
    );
    expect(dup.feedTitle).toBeNull();
    expect(dup.tvLink.canCast).toBe(true);
    expect(dup.tvLink.deviceName).toBe('Living Room TV');
    expect(resolveLinkSpy).toHaveBeenLastCalledWith(
      expect.objectContaining({
        itemId: 'vid-dup',
        channel: 'Café Talks',
        preferServerResume: true,
      }),
    );

    // Missing creator falls back to trimmed feed title for SmartTube channel attribution
    const noCreator = resolveCatalogEntryPresentation(
      makeEntry({
        id: 'vid-feed',
        kind: 'video',
        creators: [],
        url: 'https://www.youtube.com/watch?v=9bZkp7q19f0',
      }),
      {
        entryFeedTitles: { 'vid-feed': '  Systems Channel  ' },
      },
    );
    expect(noCreator.feedTitle).toBe('Systems Channel');
    expect(resolveLinkSpy).toHaveBeenLastCalledWith(
      expect.objectContaining({
        itemId: null,
        channel: 'Systems Channel',
        preferServerResume: false,
      }),
    );
  });

  it('applies DeArrow title/thumbnail overrides while passing original titlePlain to SmartTube', async () => {
    vi.useFakeTimers();
    vi.spyOn(endpoints.dearrow, 'branding').mockResolvedValue({
      entries: {
        dQw4w9WgXcQ: {
          video_id: 'dQw4w9WgXcQ',
          title: 'Clean Technical Talk',
          title_is_original: false,
          thumbnail_timestamp: 15,
          thumbnail_is_original: false,
          thumbnail_is_crowdsourced: true,
          thumbnail_url:
            'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=15',
        },
      },
      failed_ids: [],
    });
    smartTube.activeDevice = {
      id: 'tv-1',
      name: 'Office TV',
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
    };
    dearrow.setEnabled(true);

    const entry = makeEntry({
      id: 'yt-1',
      kind: 'video',
      title: '<em>SHOCKING</em> TALK!!!',
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      thumbnail_url: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
    });
    const opts = {
      titlePlain: { 'yt-1': 'SHOCKING TALK!!!' },
      titleHtml: { 'yt-1': '<em>SHOCKING</em> TALK!!!' },
    };

    // First call schedules batched branding lookup
    expect(resolveCatalogEntryPresentation(entry, opts).title).toBe('SHOCKING TALK!!!');
    await vi.advanceTimersByTimeAsync(35);

    const resolveLinkSpy = vi.spyOn(smartTube, 'resolveLink');
    const resolved = resolveCatalogEntryPresentation(entry, opts);
    expect(resolved.title).toBe('Clean Technical Talk');
    expect(resolved.titleHtml).toBeUndefined();
    expect(resolved.thumbnailUrl).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=15',
    );
    expect(resolved.fallbackThumbnailUrl).toBe('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
    expect(resolveLinkSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        title: 'SHOCKING TALK!!!',
      }),
    );
  });
});
