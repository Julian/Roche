import { describe, expect, it } from 'vitest';
import type { CatalogEntry } from '../api/types';
import { deriveWantEntryMeta } from './wantEntry';

function makeEntry(overrides: Partial<CatalogEntry> = {}): CatalogEntry {
  return {
    id: 'entry-1',
    kind: 'article',
    title: 'Design Patterns',
    creators: ['Ada Lovelace'],
    release_year: 2024,
    published_at: null,
    summary: null,
    url: 'https://example.com/design',
    thumbnail_url: null,
    identifiers: [],
    metadata: {},
    merged_into_id: null,
    created_at: '2026-06-01T12:00:00Z',
    updated_at: '2026-06-01T12:00:00Z',
    ...overrides,
  };
}

describe('deriveWantEntryMeta', () => {
  it('routes subscribed podcasts to episodes href while preserving catalog detailsHref', () => {
    const podcast = makeEntry({ id: 'pod-42', kind: 'podcast', title: 'Deep Cuts' });

    const viaSet = deriveWantEntryMeta({
      entry: podcast,
      isReader: true,
      subscribedFeedIds: new Set(['pod-42']),
      returnTo: '/queue',
    });
    expect(viaSet.isPodcastFeed).toBe(true);
    expect(viaSet.primaryHref).toBe('/?status=all&feed=pod-42');
    expect(viaSet.detailsHref).toBe('/entries/pod-42?return_to=%2Fqueue');

    const viaFlag = deriveWantEntryMeta({
      entry: podcast,
      isSubscribedFeed: true,
    });
    expect(viaFlag.isPodcastFeed).toBe(true);
    expect(viaFlag.primaryHref).toBe('/?status=all&feed=pod-42');
    expect(viaFlag.detailsHref).toBe('/entries/pod-42');

    // Non-podcast kind should never be treated as a subscribed podcast even if ID matches.
    const nonPodcast = makeEntry({ id: 'pod-42', kind: 'book' });
    const bookMeta = deriveWantEntryMeta({
      entry: nonPodcast,
      isSubscribedFeed: true,
      subscribedFeedIds: new Set(['pod-42']),
    });
    expect(bookMeta.isPodcastFeed).toBe(false);
    expect(bookMeta.primaryHref).toBe('/entries/pod-42');
  });

  it('routes embeddable YouTube videos in-app with TV cast metadata while keeping non-YouTube videos external', () => {
    const yt = makeEntry({
      id: 'vid-1',
      kind: 'video',
      title: 'Math Talk <i>Live</i>',
      creators: ['3Blue1Brown'],
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      metadata: { duration_seconds: 125 },
    });

    const meta = deriveWantEntryMeta({
      entry: yt,
      titlePlain: 'Clean DeArrow Title',
      castTitle: 'Math Talk Live',
      isReader: true,
      returnTo: '/queue?q=math',
      inProgressFraction: 0.42,
      hasActiveTvDevice: true,
    });

    expect(meta.plainTitle).toBe('Clean DeArrow Title');
    expect(meta.detailsHref).toBe('/reader/vid-1?return_to=%2Fqueue%3Fq%3Dmath');
    expect(meta.isVideo).toBe(true);
    expect(meta.opensExternally).toBe(false);
    expect(meta.primaryHref).toBe('/reader/vid-1?return_to=%2Fqueue%3Fq%3Dmath');
    expect(meta.ytVideoId).toBe('dQw4w9WgXcQ');
    expect(meta.canCastTv).toBe(true);
    expect(meta.durationSeconds).toBe(125);
    expect(meta.videoDuration).toBe('2:05');
    expect(meta.tvCastTarget).toEqual({
      url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      kind: 'video',
      itemId: 'vid-1',
      title: 'Math Talk Live',
      channel: '3Blue1Brown',
      readProgress: 0.42,
      duration: 125,
      preferServerResume: true,
    });
    expect(meta.hasProgressBar).toBe(true);
    expect(meta.progressPct).toBe(42);

    // Non-YouTube external videos still open in a new tab with Details link
    const vimeo = makeEntry({
      id: 'vid-2',
      kind: 'video',
      title: 'Vimeo Short',
      url: 'https://vimeo.com/123456',
      metadata: { duration_seconds: 90 },
    });
    const vimeoMeta = deriveWantEntryMeta({
      entry: vimeo,
      isReader: true,
      returnTo: '/queue',
    });
    expect(vimeoMeta.isVideo).toBe(true);
    expect(vimeoMeta.opensExternally).toBe(true);
    expect(vimeoMeta.primaryHref).toBe('https://vimeo.com/123456');
    expect(vimeoMeta.videoDuration).toBe('1:30');

    // Catalog-only (non-reader) YouTube video routes to /entries/{id} when no TV is active
    const catalogMeta = deriveWantEntryMeta({
      entry: yt,
      isReader: false,
      hasActiveTvDevice: false,
    });
    expect(catalogMeta.opensExternally).toBe(false);
    expect(catalogMeta.canCastTv).toBe(false);
    expect(catalogMeta.primaryHref).toBe('/entries/vid-1');

    // Channel entries never classify as videos or castable TV targets (even with a watch URL)
    const channelMeta = deriveWantEntryMeta({
      entry: makeEntry({
        id: 'chan-1',
        kind: 'channel',
        url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      }),
      hasActiveTvDevice: true,
    });
    expect(channelMeta.isVideo).toBe(false);
    expect(channelMeta.ytVideoId).toBeNull();
    expect(channelMeta.canCastTv).toBe(false);
    expect(channelMeta.opensExternally).toBe(false);
    expect(channelMeta.primaryHref).toBe('/entries/chan-1');
  });

  it('respects duration precedence, publishedLabel fallback, and progress bar bounds', () => {
    const entryWithDuration = makeEntry({
      published_at: null,
      release_year: 1999,
      metadata: { duration: 600, duration_seconds: 900 },
    });

    const fromMeta = deriveWantEntryMeta({
      entry: entryWithDuration,
      inProgressFraction: 0.01,
    });
    expect(fromMeta.durationSeconds).toBe(600);
    expect(fromMeta.publishedLabel).toBe('1999');
    expect(fromMeta.hasProgressBar).toBe(false);
    expect(fromMeta.progressPct).toBe(0);

    const finished = deriveWantEntryMeta({
      entry: entryWithDuration,
      durationSeconds: 300,
      inProgressFraction: 0.5,
      isFinished: true,
    });
    expect(finished.durationSeconds).toBe(300);
    expect(finished.hasProgressBar).toBe(false);
    expect(finished.progressPct).toBe(0);

    const nearComplete = deriveWantEntryMeta({
      entry: entryWithDuration,
      inProgressFraction: 0.98,
    });
    expect(nearComplete.hasProgressBar).toBe(false);
  });
});
