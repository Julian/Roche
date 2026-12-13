import { describe, expect, it } from 'vitest';
import { assignHeadingIdsAndExtractToc, type HeadingLike } from './readerProse';

function makeHeading(tagName: string, textContent: string | null, id = ''): HeadingLike {
  return { id, tagName, textContent };
}

describe('readerProse TOC extraction', () => {
  it('assigns deterministic prefixed IDs, deduplicates collisions, and extracts TOC levels', () => {
    const headings = [
      makeHeading('H2', 'Introduction', 'intro'),
      makeHeading('H3', 'Repeated Heading', 'intro'),
      makeHeading('H4', 'Another Collision', 'intro'),
      makeHeading('H2', 'Generated Section'),
      makeHeading('H3', '   '),
    ];

    const toc = assignHeadingIdsAndExtractToc(headings, 'sec');
    expect(headings.map((h) => h.id)).toEqual([
      'intro',
      'intro-2',
      'intro-3',
      'sec-4',
      'sec-5',
    ]);
    expect(toc).toEqual([
      { id: 'intro', text: 'Introduction', level: 2 },
      { id: 'intro-2', text: 'Repeated Heading', level: 3 },
      { id: 'intro-3', text: 'Another Collision', level: 4 },
      { id: 'sec-4', text: 'Generated Section', level: 2 },
    ]);
  });

  it('returns an empty TOC when fewer than two non-empty headings exist', () => {
    const single = [makeHeading('H2', 'Only Heading')];
    expect(assignHeadingIdsAndExtractToc(single, 'bsec')).toEqual([]);
    expect(single[0]?.id).toBe('bsec-1');
  });
});
