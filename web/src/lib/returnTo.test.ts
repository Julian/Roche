import { describe, expect, it } from 'vitest';
import {
  classifyReturnTo,
  returnToEntryBackLabel,
  returnToReaderBackLabel,
  safeDecodeSegment,
  safeLocalReturnTo,
} from './returnTo';

describe('returnTo routing helpers', () => {
  it('validates safe local return_to paths and blocks open redirects', () => {
    expect(safeLocalReturnTo('/inbox?kind=article')).toBe('/inbox?kind=article');
    expect(safeLocalReturnTo('/queue')).toBe('/queue');
    expect(safeLocalReturnTo('//evil.example/phish')).toBe('/');
    expect(safeLocalReturnTo('https://evil.example')).toBe('/');
    expect(safeLocalReturnTo('/login')).toBe('/');
    expect(safeLocalReturnTo('/api')).toBe('/');
    expect(safeLocalReturnTo('/api/v1/items')).toBe('/');
    expect(safeLocalReturnTo('/web')).toBe('/');
    expect(safeLocalReturnTo('/web/foo')).toBe('/');
    expect(safeLocalReturnTo('/foo\\bar')).toBe('/');
    expect(safeLocalReturnTo('/foo\nbar')).toBe('/');
    expect(safeLocalReturnTo(null)).toBe('/');
  });

  it('safely decodes URL segments and classifies return_to paths and back labels', () => {
    expect(safeDecodeSegment('design%20classics')).toBe('design classics');
    expect(safeDecodeSegment('%E0%A4%A')).toBe('%E0%A4%A');

    expect(classifyReturnTo('/?feed=123')).toEqual({ kind: 'home' });
    expect(classifyReturnTo('/inbox')).toEqual({ kind: 'home' });
    expect(classifyReturnTo('/boards/hn-top')).toEqual({ kind: 'boards' });
    expect(classifyReturnTo('/boards/hn-top/read/42001')).toEqual({
      kind: 'board_reader',
      boardId: 'hn-top',
      externalId: '42001',
    });
    expect(classifyReturnTo('/lists/starred')).toEqual({ kind: 'starred' });
    expect(classifyReturnTo('/lists/books?tier=S')).toEqual({ kind: 'list_detail', slug: 'books' });
    expect(classifyReturnTo('/entries/entry-42')).toEqual({
      kind: 'entry_detail',
      entryId: 'entry-42',
    });
    expect(classifyReturnTo('/reader/art-7?return_to=%2Fqueue')).toEqual({
      kind: 'reader',
      entryId: 'art-7',
    });

    expect(returnToReaderBackLabel('/?status=all')).toBe('Back to Home');
    expect(returnToReaderBackLabel('/boards/hn')).toBe('Back to Boards');
    expect(returnToReaderBackLabel('/boards/hn/read/42001')).toBe('Back to Previous');
    expect(returnToReaderBackLabel('/queue')).toBe('Back to Queue');
    expect(returnToReaderBackLabel('/search?q=type')).toBe('Back to Search');
    expect(returnToReaderBackLabel('/lists/starred')).toBe('Back to Starred');
    expect(returnToReaderBackLabel('/lists/books')).toBe('Back to List');
    expect(returnToReaderBackLabel('/reader/art-7?return_to=%2Fqueue')).toBe('Back to Previous');

    expect(returnToEntryBackLabel('/')).toBe('Home');
    expect(returnToEntryBackLabel('/diary?year=2026')).toBe('Diary');
    expect(returnToEntryBackLabel('/lists')).toBe('All Lists');
    expect(returnToEntryBackLabel('/lists/books')).toBe('Books');
    expect(returnToEntryBackLabel('/lists/albums')).toBe('Albums');
    expect(
      returnToEntryBackLabel('/entries/artist-1', (id) =>
        id === 'artist-1' ? 'Miles Davis' : undefined,
      ),
    ).toBe('Miles Davis');
    expect(returnToEntryBackLabel('/unknown')).toBe('Back');
  });
});
