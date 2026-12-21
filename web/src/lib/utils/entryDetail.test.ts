import { describe, expect, it } from 'vitest';
import type { CatalogEntry, DiscographyAlbum, EntryDetailRichPayload } from '../api/types';
import {
  buildEntryActionExternalLinks,
  buildEntryReturnHref,
  buildUnifiedDiscography,
  computeDiscogTypeCounts,
  externalAlbumKey,
  formatDiscogSummaryCount,
  formatReleaseMeta,
  isSubscribedPodcast,
  podcastEpisodesHref,
  resolveCatalogEntryHref,
  resolveEntryChildHref,
  trackSpotifyUrl,
} from './entryDetail';

function makeAlbumEntry(id: string, title: string, release_year: number | null): CatalogEntry {
  return {
    id,
    kind: 'album',
    title,
    creators: ['Miles Davis'],
    release_year,
    published_at: null,
    summary: null,
    url: null,
    thumbnail_url: null,
    identifiers: [],
    metadata: {},
    merged_into_id: null,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
  };
}

describe('entryDetail utilities', () => {
  it('merges and sorts library and external discography by year desc, release type rank, then title', () => {
    const ownedA = makeAlbumEntry('a1', 'Kind of Blue', 1959);
    const ownedB = makeAlbumEntry('a2', 'Bitches Brew', 1970);
    const extEp: DiscographyAlbum = {
      title: 'Blue EP',
      release_year: 1959,
      release_type: 'ep',
      thumbnail_url: null,
      apple_music_id: 'am-1',
      track_count: 4,
    };
    const extSingle: DiscographyAlbum = {
      title: 'Alpha Single',
      release_year: 1959,
      release_type: 'single',
      thumbnail_url: null,
      apple_music_id: null,
      track_count: 1,
    };

    const payload = {
      child_release_types: { a1: 'album', a2: 'album' },
      child_tiers: { a1: 'S' },
      external_discography: [extSingle, extEp],
    } as unknown as EntryDetailRichPayload;

    const unified = buildUnifiedDiscography(payload, [ownedA, ownedB]);
    expect(unified.map((i) => i.title)).toEqual([
      'Bitches Brew',
      'Kind of Blue',
      'Blue EP',
      'Alpha Single',
    ]);
    expect(unified[1]?.tier).toBe('S');
    expect(computeDiscogTypeCounts(unified)).toEqual([
      ['album', 2],
      ['ep', 1],
      ['single', 1],
    ]);

    const taggedA = makeAlbumEntry('t1', '<i>Aardvark</i>', 2020);
    const taggedB = makeAlbumEntry('t2', 'Boreal', 2020);
    const extMath: DiscographyAlbum = {
      title: '<i>C</i> $O(n)$',
      release_year: 2020,
      release_type: 'album',
      thumbnail_url: null,
      apple_music_id: null,
      track_count: 5,
    };
    const taggedPayload = {
      child_release_types: { t1: 'album', t2: 'album' },
      child_title_plain: { t1: 'Aardvark', t2: 'Boreal' },
      child_tiers: {},
      external_discography: [extMath],
      external_discography_title_plain: ['C O(n)'],
    } as unknown as EntryDetailRichPayload;
    const sortedTagged = buildUnifiedDiscography(taggedPayload, [taggedB, taggedA]);
    expect(sortedTagged.map((i) => i.title)).toEqual(['<i>Aardvark</i>', 'Boreal', '<i>C</i> $O(n)$']);
    expect(sortedTagged.map((i) => i.displayTitle)).toEqual(['Aardvark', 'Boreal', 'C O(n)']);
  });

  it('formats discography summary counts, release metadata, external keys, return hrefs, and Spotify URLs', () => {
    expect(formatDiscogSummaryCount(0, 0, false)).toBe('');
    expect(formatDiscogSummaryCount(1, 1, false)).toBe('1 release in library');
    expect(formatDiscogSummaryCount(3, 3, false)).toBe('3 releases in library');
    expect(formatDiscogSummaryCount(2, 5, true)).toBe('2 of 5 in library');

    expect(formatReleaseMeta('ep', 2024)).toBe('EP · 2024');
    expect(formatReleaseMeta('album', null)).toBe('Album');

    expect(
      externalAlbumKey(
        {
          title: 'Test',
          release_year: 2020,
          release_type: 'album',
          thumbnail_url: null,
          apple_music_id: '12345',
          track_count: 10,
        },
        0,
      ),
    ).toBe('ext:am:12345:0');

    expect(buildEntryReturnHref('entry 1', '/entries/artist-1')).toBe(
      '/entries/entry%201?return_to=%2Fentries%2Fartist-1',
    );
    expect(buildEntryReturnHref('entry-1', '')).toBe('/entries/entry-1');

    expect(trackSpotifyUrl('spotify:track:4uLU6hMCjMI75M1A2tKUQC')).toBe(
      'https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC',
    );
    expect(trackSpotifyUrl('spotify:track:bad/uri')).toBeNull();
    expect(trackSpotifyUrl(null)).toBeNull();
  });

  it('routes subscribed podcasts to their episode list while keeping unsubscribed podcasts on entry detail', () => {
    const subscribed = new Set(['pod-sub']);
    const readable = new Set(['ep-1', 'pod-sub']);

    expect(podcastEpisodesHref('pod sub/1')).toBe('/?status=all&feed=pod%20sub%2F1');
    expect(isSubscribedPodcast({ id: 'pod-sub', kind: 'podcast' }, subscribed)).toBe(true);
    expect(isSubscribedPodcast({ id: 'pod-manual', kind: 'podcast' }, subscribed)).toBe(false);
    expect(isSubscribedPodcast({ id: 'pod-sub', kind: 'publication' }, subscribed)).toBe(false);

    // Subscribed podcast wins even if also present in readerItemIds
    expect(
      resolveCatalogEntryHref(
        { id: 'pod-sub', kind: 'podcast' },
        { subscribedFeedIds: subscribed, readerItemIds: readable, returnTo: '/queue' },
      ),
    ).toBe('/?status=all&feed=pod-sub');

    // Unsubscribed podcast stays on entry detail
    expect(
      resolveCatalogEntryHref(
        { id: 'pod-manual', kind: 'podcast' },
        { subscribedFeedIds: subscribed, returnTo: '/diary' },
      ),
    ).toBe('/entries/pod-manual?return_to=%2Fdiary');

    // Readable non-podcast entry opens reader
    expect(
      resolveCatalogEntryHref(
        { id: 'ep-1', kind: 'podcast_episode' },
        { subscribedFeedIds: subscribed, readerItemIds: readable, returnTo: '/search?q=test' },
      ),
    ).toBe('/reader/ep-1?return_to=%2Fsearch%3Fq%3Dtest');

    // Child entries in Contains route to /reader when reader-openable, otherwise /entries
    expect(
      resolveEntryChildHref(
        { id: 'ep-1', kind: 'podcast_episode' },
        { childReaderItemIds: new Set(['ep-1']), returnPathname: '/entries/pod-sub' },
      ),
    ).toBe('/reader/ep-1?return_to=%2Fentries%2Fpod-sub');
    expect(
      resolveEntryChildHref(
        { id: 'alb-1', kind: 'album' },
        { childReaderItemIds: new Set(['ep-1']), returnPathname: '/entries/artist-1' },
      ),
    ).toBe('/entries/alb-1?return_to=%2Fentries%2Fartist-1');

    // Subscribed feed entry detail keeps site URL as a secondary Website link
    expect(
      buildEntryActionExternalLinks(
        [
          { label: 'Web', href: 'https://pod.example.com', icon: 'external' },
          { label: 'RSS', href: 'https://pod.example.com/feed.xml', icon: 'rss' },
        ],
        { isSubscribedFeed: true, entryHref: 'https://pod.example.com' },
      ),
    ).toEqual([
      { label: 'Website', href: 'https://pod.example.com', icon: 'external' },
      { label: 'RSS', href: 'https://pod.example.com/feed.xml', icon: 'rss' },
    ]);

    expect(
      buildEntryActionExternalLinks(
        [{ label: 'Web', href: 'https://pod.example.com', icon: 'external' }],
        { isSubscribedFeed: false, entryHref: 'https://pod.example.com' },
      ),
    ).toEqual([]);
  });
});
