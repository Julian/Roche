import { describe, expect, it } from 'vitest';
import type { EpubPackage, EpubSpineItem, EpubTocEntry } from '../api/types';
import {
  MAX_UPLOAD_EPUB_BYTES,
  MAX_UPLOAD_PDF_BYTES,
  computeWeightedBookProgress,
  deriveFallbackTitleFromFilename,
  detectUploadDocFormat,
  epubFragmentsMatch,
  estimateRemainingBookMinutes,
  findActiveEpubTocIndex,
  findNearestTextMatch,
  findNextLinearSpineIndex,
  findPrevLinearSpineIndex,
  formatFileSize,
  getLinearPositionInfo,
  getLinearSpineIndices,
  isLastLinearSpineIndex,
  normalizeEpubFragmentId,
  parseEpubInternalHref,
  resolveChapterDisplayTitle,
  resolveInitialSpineIndex,
  splitSearchSnippet,
  validateUploadDocumentFile,
} from './epubReader';

function makeSpine(specs: Array<{ linear?: boolean }>): EpubSpineItem[] {
  return specs.map((spec, index) => ({
    index,
    idref: `item-${index}`,
    path: `OEBPS/ch${index}.xhtml`,
    media_type: 'application/xhtml+xml',
    linear: spec.linear ?? true,
  }));
}

function makePkg(overrides: Partial<EpubPackage> = {}): EpubPackage {
  return {
    package_path: 'OEBPS/package.opf',
    metadata: {
      title: 'Sample Book',
      subtitle: null,
      authors: ['Author'],
      contributors: [],
      description: null,
      publisher: null,
      language: 'en',
      published_at: null,
      release_year: null,
      isbn: null,
      identifiers: [],
      subjects: [],
      series_name: null,
      series_index: null,
      cover_path: null,
      cover_media_type: null,
      epub_version: 'epub3',
    },
    spine: makeSpine([{}, {}, {}]),
    toc: [],
    landmarks: {
      bodymatter_spine_index: null,
      toc_spine_index: null,
      cover_spine_index: null,
    },
    ...overrides,
  };
}

describe('epubReader utilities', () => {
  it('resolves linear spine indices, navigation boundaries, and initial spine index', () => {
    const spine = makeSpine([
      { linear: false },
      { linear: true },
      { linear: false },
      { linear: true },
    ]);
    expect(getLinearSpineIndices(spine)).toEqual([1, 3]);
    expect(findPrevLinearSpineIndex(spine, 1)).toBeNull();
    expect(findNextLinearSpineIndex(spine, 1)).toBe(3);
    expect(findPrevLinearSpineIndex(spine, 3)).toBe(1);
    expect(findNextLinearSpineIndex(spine, 3)).toBeNull();
    // From non-linear appendix (index 2), prev/next jump cleanly to surrounding linear items
    expect(findPrevLinearSpineIndex(spine, 2)).toBe(1);
    expect(findNextLinearSpineIndex(spine, 2)).toBe(3);
    expect(isLastLinearSpineIndex(spine, 3)).toBe(true);
    expect(isLastLinearSpineIndex(spine, 1)).toBe(false);
    expect(getLinearPositionInfo(spine, 1)).toEqual({ current: 1, total: 2 });
    expect(getLinearPositionInfo(spine, 3)).toEqual({ current: 2, total: 2 });
    expect(getLinearPositionInfo(spine, 2)).toBeNull();

    // All non-linear spine falls back to all indices
    const allNonLinear = makeSpine([{ linear: false }, { linear: false }]);
    expect(getLinearSpineIndices(allNonLinear)).toEqual([0, 1]);

    // Initial spine priority: valid saved position -> bodymatter -> first linear -> 0
    const pkg = makePkg({
      spine,
      landmarks: { bodymatter_spine_index: 3, toc_spine_index: null, cover_spine_index: 0 },
    });
    expect(
      resolveInitialSpineIndex(pkg, { spine_index: 1, chapter_progress: 0.4, fragment: null }),
    ).toBe(1);
    expect(
      resolveInitialSpineIndex(pkg, { spine_index: 99, chapter_progress: 0.4, fragment: null }),
    ).toBe(3);
    expect(resolveInitialSpineIndex(pkg, null)).toBe(3);

    const noBodymatter = makePkg({ spine });
    expect(resolveInitialSpineIndex(noBodymatter, null)).toBe(1);
  });

  it('computes weighted whole-book progress and remaining reading minutes', () => {
    const weights = [1000, 3000, 1000]; // total = 5000
    expect(computeWeightedBookProgress(0, 0, weights)).toBe(0);
    expect(computeWeightedBookProgress(0, 0.5, weights)).toBeCloseTo(0.1, 5);
    expect(computeWeightedBookProgress(1, 0.5, weights)).toBeCloseTo(0.5, 5);
    expect(computeWeightedBookProgress(2, 1, weights)).toBe(1);
    // Clamping out-of-range inputs
    expect(computeWeightedBookProgress(1, 5, weights)).toBeCloseTo(0.8, 5);
    expect(computeWeightedBookProgress(1, -2, weights)).toBeCloseTo(0.2, 5);
    // Uniform fallback when weights sum to 0
    expect(computeWeightedBookProgress(1, 0.5, [0, 0, 0])).toBeCloseTo(0.5, 5);
    expect(computeWeightedBookProgress(1, 0, [], 4)).toBeCloseTo(0.25, 5);
    // Linear-only weighting excludes trailing non-linear appendix from total weight
    const spineWithAppendix = makeSpine([{ linear: true }, { linear: true }, { linear: false }]);
    expect(computeWeightedBookProgress(1, 1, [1000, 1000, 5000], 3, spineWithAppendix)).toBe(1);
    expect(estimateRemainingBookMinutes([1150, 1150, 5000], 1, 1, spineWithAppendix)).toBe(0);

    // Remaining reading minutes
    expect(estimateRemainingBookMinutes([50, 50], 0, 0)).toBeNull();
    expect(estimateRemainingBookMinutes([1150, 2300], 0, 0)).toBe(3);
    expect(estimateRemainingBookMinutes([1150, 2300], 1, 0.5)).toBe(1);
    expect(estimateRemainingBookMinutes([1150, 2300], 1, 1)).toBe(0);
  });

  it('parses sanitized internal EPUB links strictly and rejects unsafe or external hrefs', () => {
    expect(parseEpubInternalHref('#prose-fn1')).toEqual({
      kind: 'same_chapter',
      fragment: 'prose-fn1',
    });
    expect(parseEpubInternalHref('#epub-spine-0')).toEqual({
      kind: 'spine',
      spineIndex: 0,
      fragment: null,
    });
    expect(parseEpubInternalHref('#epub-spine-12--prose-sec_2')).toEqual({
      kind: 'spine',
      spineIndex: 12,
      fragment: 'prose-sec_2',
    });

    // Rejects leading-zero spine indices, empty fragments, selector injection, external links
    expect(parseEpubInternalHref('#epub-spine-01')).toBeNull();
    expect(parseEpubInternalHref('#epub-spine-1--')).toBeNull();
    expect(parseEpubInternalHref('#epub-spine-1--bad[id]')).toBeNull();
    expect(parseEpubInternalHref('#123invalid')).toBeNull();
    expect(parseEpubInternalHref('#')).toBeNull();
    expect(parseEpubInternalHref('https://example.com/#sec1')).toBeNull();
    expect(parseEpubInternalHref('javascript:alert(1)')).toBeNull();
    expect(parseEpubInternalHref('mailto:test@example.com')).toBeNull();

    expect(normalizeEpubFragmentId('#prose-a1')).toBe('prose-a1');
    expect(normalizeEpubFragmentId('prose-a1')).toBe('prose-a1');
    expect(normalizeEpubFragmentId('bad space')).toBeNull();
    expect(epubFragmentsMatch('prose-sec1', '#sec1')).toBe(true);
    expect(epubFragmentsMatch('prose-sec1', 'prose-sec2')).toBe(false);
  });

  it('resolves chapter titles and active hierarchical TOC entries', () => {
    const toc: EpubTocEntry[] = [
      {
        index: 0,
        parent_index: null,
        depth: 0,
        label: 'Part I',
        href: null,
        spine_index: 0,
        fragment: null,
      },
      {
        index: 1,
        parent_index: 0,
        depth: 1,
        label: 'Section A',
        href: null,
        spine_index: 0,
        fragment: 'prose-a',
      },
      {
        index: 2,
        parent_index: null,
        depth: 0,
        label: 'Chapter 2',
        href: null,
        spine_index: 2,
        fragment: null,
      },
    ];
    const pkg = makePkg({ spine: makeSpine([{}, {}, {}]), toc });

    expect(resolveChapterDisplayTitle(pkg, 0, null)).toBe('Part I');
    expect(
      resolveChapterDisplayTitle(pkg, 1, {
        spine_index: 1,
        path: 'OEBPS/ch1.xhtml',
        title: 'Interlude',
        html: '',
        plain_char_count: 10,
        word_count: 2,
        reading_minutes: 1,
      }),
    ).toBe('Interlude');
    expect(resolveChapterDisplayTitle(pkg, 1, null)).toBe('Section 2');

    expect(findActiveEpubTocIndex(toc, 0, 'prose-a')).toBe(1);
    expect(findActiveEpubTocIndex(toc, 0, null)).toBe(0);
    // Spine index 1 has no TOC entry -> falls back to nearest preceding entry
    expect(findActiveEpubTocIndex(toc, 1, null)).toBe(1);
    expect(findActiveEpubTocIndex(toc, 2, null)).toBe(2);
  });

  it('splits plain-text search snippets safely without HTML injection', () => {
    expect(splitSearchSnippet('Call me Ishmael. Ishmael sailed.', 'ishmael')).toEqual([
      { text: 'Call me ', match: false },
      { text: 'Ishmael', match: true },
      { text: '. ', match: false },
      { text: 'Ishmael', match: true },
      { text: ' sailed.', match: false },
    ]);
    expect(splitSearchSnippet('<b>raw</b> text', 'raw')).toEqual([
      { text: '<b>', match: false },
      { text: 'raw', match: true },
      { text: '</b> text', match: false },
    ]);
    expect(splitSearchSnippet('No hit here', '')).toEqual([{ text: 'No hit here', match: false }]);
    // Dotted capital İ changes string length under toLowerCase() -> Unicode-aware mapping still highlights accurately
    expect(splitSearchSnippet('İstanbul harbor', 'harbor')).toEqual([
      { text: 'İstanbul ', match: false },
      { text: 'harbor', match: true },
    ]);
  });

  it('locates nearest cross-node text match by charOffset with Unicode case-folding safety', () => {
    // Phrase spanning inline <em> element across multiple text nodes
    const segments = ['The ', 'white ', 'whale', ' breached twice; another white whale dived.'];
    // Occurrence 1 starts at char 4 ("white whale"); occurrence 2 starts at char 39
    expect(findNearestTextMatch(segments, 'white whale', 2)).toEqual([
      { nodeIndex: 1, start: 0, end: 6 },
      { nodeIndex: 2, start: 0, end: 5 },
    ]);
    expect(findNearestTextMatch(segments, 'white whale', 38)).toEqual([
      { nodeIndex: 3, start: 25, end: 36 },
    ]);
    // Unicode İ before target must not corrupt match slice offsets
    expect(findNearestTextMatch(['İstanbul ', 'harbor lights'], 'harbor', 9)).toEqual([
      { nodeIndex: 1, start: 0, end: 6 },
    ]);
    // Multi-word phrase spanning pretty-printed XHTML newline/indentation matches cleanly
    expect(findNearestTextMatch(['Call me\n   Ishmael today.'], 'call me ishmael', 0)).toEqual([
      { nodeIndex: 0, start: 0, end: 18 },
    ]);
    expect(findNearestTextMatch(segments, 'nonexistent', 0)).toEqual([]);
  });

  it('validates unified EPUB and PDF upload files against format and size limits', () => {
    expect(detectUploadDocFormat({ name: 'Novel.EPUB' })).toBe('epub');
    expect(detectUploadDocFormat({ name: 'paper.pdf' })).toBe('pdf');
    expect(detectUploadDocFormat({ name: 'download', type: 'application/epub+zip' })).toBe('epub');
    expect(detectUploadDocFormat({ name: 'download', type: 'application/pdf' })).toBe('pdf');
    expect(detectUploadDocFormat({ name: 'notes.txt', type: 'text/plain' })).toBeNull();

    expect(
      validateUploadDocumentFile({
        name: 'book.epub',
        size: 1024 * 1024,
        type: 'application/epub+zip',
      }),
    ).toEqual({
      ok: true,
      format: 'epub',
      maxBytes: MAX_UPLOAD_EPUB_BYTES,
      sizeLabel: '1.0 MiB',
    });

    expect(validateUploadDocumentFile({ name: 'empty.pdf', size: 0 })).toEqual({
      ok: false,
      error: 'Selected file is empty.',
    });

    const overPdf = validateUploadDocumentFile({
      name: 'huge.pdf',
      size: MAX_UPLOAD_PDF_BYTES + 1,
    });
    expect(overPdf).toEqual({
      ok: false,
      error: expect.stringContaining('50 MiB'),
    });

    const overEpub = validateUploadDocumentFile({
      name: 'huge.epub',
      size: MAX_UPLOAD_EPUB_BYTES + 1,
    });
    expect(overEpub).toEqual({
      ok: false,
      error: expect.stringContaining('100 MiB'),
    });

    expect(formatFileSize(512)).toBe('512 B');
    expect(formatFileSize(2048)).toBe('2.0 KiB');
    expect(formatFileSize(5 * 1024 * 1024)).toBe('5.0 MiB');
    expect(deriveFallbackTitleFromFilename('dir/moby_dick-1851.epub')).toBe('moby dick 1851');
  });
});
