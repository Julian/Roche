import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { endpoints } from '../api/endpoints';
import type { FoundInSource, ItemLookupResponse, ReaderFoundInLink } from '../api/types';
import {
  buildReaderHref,
  extractProseAnchorHref,
  formatFoundInTooltip,
  hasOriginInFoundIn,
  isQueueableVideoHref,
  isSelfReferenceLookup,
  isSelfReferenceUrl,
  isVideoEmbedPosterAnchor,
  normalizeComparableUrl,
  resolveFoundInLinks,
  sanitizeFoundInOrigin,
  type AnchorLike,
} from './foundIn';

function makeAnchor(
  rawHref: string | null,
  resolvedHref?: string,
  parentIsVideoEmbed = false,
): AnchorLike {
  return {
    getAttribute: (name: string) => (name === 'href' ? rawHref : null),
    href: resolvedHref ?? rawHref ?? '',
    parentElement: parentIsVideoEmbed
      ? { matches: (sel: string) => sel === 'figure.video-embed' }
      : { matches: () => false },
  };
}

describe('foundIn utilities', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('builds safe bounded internal reader return_to hrefs', () => {
    expect(buildReaderHref('entry-1', '/queue')).toBe('/reader/entry-1?return_to=%2Fqueue');
    expect(buildReaderHref('entry/a b', '/reader/prev?return_to=%2Fqueue')).toBe(
      '/reader/entry%2Fa%20b?return_to=%2Freader%2Fprev%3Freturn_to%3D%252Fqueue',
    );
    expect(buildReaderHref('entry-1', 'https://evil.example/phish')).toBe('/reader/entry-1');
    expect(buildReaderHref('entry-1', null)).toBe('/reader/entry-1');

    const hugeNested = `/reader/deep?return_to=${'a'.repeat(600)}`;
    expect(buildReaderHref('entry-2', hugeNested)).toBe(
      '/reader/entry-2?return_to=%2Freader%2Fdeep',
    );
  });

  it('resolves ReaderFoundInLink items across internal, external, plain, and unsafe URLs', () => {
    const links: ReaderFoundInLink[] = [
      {
        entry_id: 'src-1',
        target_entry_id: 'live-1',
        title: 'Why Software Takes So Long',
        url: 'https://danluu.com/slow/',
        source_name: 'Dan Luu',
      },
      {
        entry_id: 'src-dup',
        target_entry_id: 'live-1',
        title: 'Duplicate target',
        url: 'https://danluu.com/slow/',
      },
      {
        entry_id: null,
        target_entry_id: null,
        title: 'HN Front Page Story',
        url: 'https://example.org/story',
        source_name: 'Hacker News',
      },
      {
        entry_id: 'deleted-1',
        target_entry_id: null,
        title: 'Local PDF Source',
        url: null,
      },
      {
        entry_id: 'bad-url',
        target_entry_id: null,
        title: 'Unsafe Link Source',
        url: 'javascript:alert(1)',
      },
      {
        entry_id: 'roche-local',
        target_entry_id: null,
        title: 'Synthetic Local Source',
        url: 'https://item.roche.local/123',
      },
      {
        entry_id: 'empty',
        target_entry_id: null,
        title: '   ',
        url: 'https://example.org/ignored',
      },
    ];

    const resolved = resolveFoundInLinks(links, '/queue');
    expect(resolved).toEqual([
      {
        key: 'entry:live-1',
        kind: 'internal',
        title: 'Why Software Takes So Long',
        href: '/reader/live-1?return_to=%2Fqueue',
        targetEntryId: 'live-1',
        sourceName: 'Dan Luu',
      },
      {
        key: 'url:https://example.org/story',
        kind: 'external',
        title: 'HN Front Page Story',
        href: 'https://example.org/story',
        targetEntryId: null,
        sourceName: 'Hacker News',
      },
      {
        key: 'plain:local pdf source',
        kind: 'plain',
        title: 'Local PDF Source',
        href: null,
        targetEntryId: null,
        sourceName: null,
      },
      {
        key: 'plain:unsafe link source',
        kind: 'plain',
        title: 'Unsafe Link Source',
        href: null,
        targetEntryId: null,
        sourceName: null,
      },
      {
        key: 'plain:synthetic local source',
        kind: 'plain',
        title: 'Synthetic Local Source',
        href: null,
        targetEntryId: null,
        sourceName: null,
      },
    ]);

    expect(formatFoundInTooltip([resolved[0]!])).toBe(
      'Found in Why Software Takes So Long (Dan Luu)',
    );
    expect(formatFoundInTooltip(resolved.slice(0, 2))).toBe(
      'Found in: Why Software Takes So Long (Dan Luu) · HN Front Page Story (Hacker News)',
    );
  });

  it('sanitizes FoundInSource origins and strips non-public hosts', () => {
    expect(
      sanitizeFoundInOrigin({
        entry_id: 'e-1',
        title: '  My Article  ',
        url: 'https://example.org/post',
        source_name: '  Blog  ',
      }),
    ).toEqual({
      entry_id: 'e-1',
      title: 'My Article',
      url: 'https://example.org/post',
      source_name: 'Blog',
      saved_at: null,
    });

    // Local PDF entry with entry_id but private/non-HTTP URL retains entry_id and drops url
    expect(
      sanitizeFoundInOrigin({
        entry_id: 'pdf-1',
        title: 'Local Paper',
        url: 'http://127.0.0.1/local.pdf',
        source_name: null,
      }),
    ).toEqual({
      entry_id: 'pdf-1',
      title: 'Local Paper',
      url: null,
      source_name: null,
      saved_at: null,
    });

    // Unpromoted board story with only public URL is valid
    expect(
      sanitizeFoundInOrigin({
        entry_id: null,
        title: 'Board Story',
        url: 'https://news.example.org/item',
        source_name: 'Hacker News',
      }),
    ).toEqual({
      entry_id: null,
      title: 'Board Story',
      url: 'https://news.example.org/item',
      source_name: 'Hacker News',
      saved_at: null,
    });

    // Rejects blank title or missing both entry_id and public url
    expect(
      sanitizeFoundInOrigin({ entry_id: 'e-1', title: '   ', url: 'https://example.org' }),
    ).toBeNull();
    expect(
      sanitizeFoundInOrigin({ entry_id: null, title: 'No ref', url: 'http://localhost/x' }),
    ).toBeNull();
  });

  it('normalizes comparable URLs and detects self-links & duplicate provenance origins', () => {
    expect(normalizeComparableUrl('http://www.Example.com/post/?utm_source=hn&b=2&a=1#top')).toBe(
      'example.com/post?a=1&b=2',
    );
    expect(normalizeComparableUrl('https://youtu.be/dQw4w9WgXcQ?t=42')).toBe('yt:dQw4w9WgXcQ');
    expect(normalizeComparableUrl('https://www.youtube.com/watch?v=dQw4w9WgXcQ')).toBe(
      'yt:dQw4w9WgXcQ',
    );
    expect(normalizeComparableUrl('https://arxiv.org/pdf/2301.07041v2.pdf')).toBe(
      'arxiv:2301.07041',
    );
    expect(normalizeComparableUrl('https://arxiv.org/abs/2301.07041')).toBe('arxiv:2301.07041');

    const origin: FoundInSource = {
      entry_id: 'entry-cur',
      title: 'Current Essay',
      url: 'https://example.com/current-essay/',
    };

    expect(
      isSelfReferenceUrl('http://www.example.com/current-essay?utm_medium=email#sec', origin),
    ).toBe(true);
    expect(isSelfReferenceUrl('https://example.com/other-essay', origin)).toBe(false);

    const selfLookup: ItemLookupResponse = {
      found: true,
      queueable: true,
      entry_id: 'entry-cur',
      in_queue: false,
      is_finished: false,
      is_dismissed: false,
      in_inbox: true,
      is_starred: false,
    };
    expect(isSelfReferenceLookup(selfLookup, 'https://short.example/alias', origin)).toBe(true);

    const siblingLookup: ItemLookupResponse = {
      ...selfLookup,
      entry_id: 'sibling-1',
    };
    expect(
      isSelfReferenceLookup(siblingLookup, 'https://youtu.be/abc123XYZ00', origin, ['sibling-1']),
    ).toBe(true);

    expect(hasOriginInFoundIn([{ entry_id: 'entry-cur', title: 'Old Title' }], origin)).toBe(true);
    expect(
      hasOriginInFoundIn(
        [{ title: 'Board Copy', url: 'https://www.example.com/current-essay' }],
        origin,
      ),
    ).toBe(true);
    expect(
      hasOriginInFoundIn(
        [{ entry_id: 'entry-cur', title: 'Saved Entry', url: 'https://example.com/current-essay' }],
        {
          entry_id: null,
          title: 'Unpromoted Board View',
          url: 'https://www.example.com/current-essay/',
        },
      ),
    ).toBe(true);
    expect(
      hasOriginInFoundIn(
        [{ entry_id: 'other', title: 'Other', url: 'https://other.org/1' }],
        origin,
      ),
    ).toBe(false);

    // Shared-URL podcast episodes: distinct non-empty entry_ids sharing the same show homepage URL
    // must NOT be conflated.
    const ep1: FoundInSource = {
      entry_id: 'ep-1',
      title: 'Episode 1: Intro',
      url: 'https://podcast.example.org/show',
      source_name: 'Tech Podcast',
    };
    const ep2: FoundInSource = {
      entry_id: 'ep-2',
      title: 'Episode 2: Deep Dive',
      url: 'https://podcast.example.org/show',
      source_name: 'Tech Podcast',
    };
    expect(hasOriginInFoundIn([ep1], ep2)).toBe(false);
    expect(hasOriginInFoundIn([ep1, ep2], ep2)).toBe(true);
    expect(
      hasOriginInFoundIn(
        [{ entry_id: null, title: 'Show Page', url: 'https://www.podcast.example.org/show/' }],
        ep2,
      ),
    ).toBe(true);
  });

  it('extracts valid prose HTTP(S) anchor hrefs and ignores fragments, non-HTTP(S) schemes, and video posters', () => {
    const loc = { origin: 'https://roche.example', pathname: '/reader/e-1', search: '' };

    expect(extractProseAnchorHref(makeAnchor('#section-1'), loc)).toBeNull();
    expect(extractProseAnchorHref(makeAnchor('#prose-fn-2'), loc)).toBeNull();
    expect(extractProseAnchorHref(makeAnchor('mailto:hello@example.com'), loc)).toBeNull();
    expect(extractProseAnchorHref(makeAnchor('javascript:alert(1)'), loc)).toBeNull();
    expect(extractProseAnchorHref(makeAnchor('tel:+15551234567'), loc)).toBeNull();
    expect(extractProseAnchorHref(makeAnchor('data:text/html,hi'), loc)).toBeNull();
    expect(
      extractProseAnchorHref(
        makeAnchor(
          'https://roche.example/reader/e-1#sec-2',
          'https://roche.example/reader/e-1#sec-2',
        ),
        loc,
      ),
    ).toBeNull();

    expect(extractProseAnchorHref(makeAnchor('https://example.org/essay#part-2'), loc)).toBe(
      'https://example.org/essay#part-2',
    );
    expect(extractProseAnchorHref(makeAnchor('//example.org/proto-rel'), loc)).toBe(
      'https://example.org/proto-rel',
    );

    expect(
      isVideoEmbedPosterAnchor(makeAnchor('https://youtu.be/dQw4w9WgXcQ', undefined, true)),
    ).toBe(true);
    expect(
      isVideoEmbedPosterAnchor(makeAnchor('https://youtu.be/dQw4w9WgXcQ', undefined, false)),
    ).toBe(false);
    expect(isQueueableVideoHref('https://youtu.be/dQw4w9WgXcQ')).toBe(true);
    expect(isQueueableVideoHref('https://example.org/post')).toBe(false);
  });

  it('wires endpoints.items.lookup, save (with optional foundIn), and attachFoundIn correctly', async () => {
    const getSpy = vi.spyOn(api, 'get').mockResolvedValue({ found: false, queueable: true });
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({});

    const ac = new AbortController();
    await endpoints.items.lookup('https://example.org/a?x=1', ac.signal);
    expect(getSpy).toHaveBeenCalledWith(
      '/api/v1/items/lookup?url=https%3A%2F%2Fexample.org%2Fa%3Fx%3D1',
      ac.signal,
    );

    // Backward-compatible save without foundIn preserves exact body reference
    const plainBody = { url: 'https://example.org/plain' };
    await endpoints.items.save(plainBody);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/save', plainBody);

    // Extended save with optional second foundIn param injects found_in
    const origin: FoundInSource = {
      entry_id: 'src-1',
      title: 'Source',
      url: 'https://src.example/1',
    };
    await endpoints.items.save({ url: 'https://example.org/with-prov' }, origin);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/save', {
      url: 'https://example.org/with-prov',
      found_in: origin,
    });

    await endpoints.items.attachFoundIn('entry/1', { found_in: origin, add_to_queue: true });
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/entry%2F1/found-in', {
      found_in: origin,
      add_to_queue: true,
    });

    await endpoints.items.undoQueue('entry/1', { was_newly_inserted: true });
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/entry%2F1/undo-queue', {
      was_newly_inserted: true,
    });
  });
});
