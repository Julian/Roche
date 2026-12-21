import { describe, expect, it } from 'vitest';
import {
  compareTitleIdAsciiIgnoringArticles,
  compareTitleIdIgnoringArticles,
  compareTitlesIgnoringArticles,
  sortTitleKey,
  stripLeadingSortArticle,
} from './sort';

describe('stripLeadingSortArticle', () => {
  it('strips a single leading English article and following spaces when remainder is non-empty', () => {
    expect(stripLeadingSortArticle('The Beatles')).toBe('Beatles');
    expect(stripLeadingSortArticle('Beatles')).toBe('Beatles');
    expect(stripLeadingSortArticle('  The   Strokes ')).toBe('Strokes');
    expect(stripLeadingSortArticle('THE VELVET UNDERGROUND')).toBe('VELVET UNDERGROUND');
    expect(stripLeadingSortArticle('A Clockwork Orange')).toBe('Clockwork Orange');
    expect(stripLeadingSortArticle('An American Tail')).toBe('American Tail');
    expect(stripLeadingSortArticle('The The')).toBe('The');
    expect(stripLeadingSortArticle('A A')).toBe('A');
    expect(stripLeadingSortArticle('The A Team')).toBe('A Team');
  });

  it('preserves bare articles, prefixed words, and non-English articles', () => {
    expect(stripLeadingSortArticle('The')).toBe('The');
    expect(stripLeadingSortArticle('The   ')).toBe('The');
    expect(stripLeadingSortArticle('A')).toBe('A');
    expect(stripLeadingSortArticle('An')).toBe('An');
    expect(stripLeadingSortArticle('There Will Be Blood')).toBe('There Will Be Blood');
    expect(stripLeadingSortArticle('Ant-Man')).toBe('Ant-Man');
    expect(stripLeadingSortArticle('A-ha')).toBe('A-ha');
    expect(stripLeadingSortArticle('Die Hard')).toBe('Die Hard');
    expect(stripLeadingSortArticle('La La Land')).toBe('La La Land');
    expect(stripLeadingSortArticle('Los Angeles')).toBe('Los Angeles');
    expect(stripLeadingSortArticle('El Camino')).toBe('El Camino');
    expect(stripLeadingSortArticle('')).toBe('');
    expect(stripLeadingSortArticle('   ')).toBe('');
  });
});

describe('sortTitleKey and comparators', () => {
  it('computes lowercased primary sort keys', () => {
    expect(sortTitleKey('The Beatles')).toBe('beatles');
    expect(sortTitleKey('Beatles')).toBe('beatles');
    expect(sortTitleKey('  The   Strokes ')).toBe('strokes');
    expect(sortTitleKey('A Clockwork Orange')).toBe('clockwork orange');
    expect(sortTitleKey('An American Tail')).toBe('american tail');
    expect(sortTitleKey('The')).toBe('the');
    expect(sortTitleKey('A')).toBe('a');
    expect(sortTitleKey('An')).toBe('an');
    expect(sortTitleKey('There Will Be Blood')).toBe('there will be blood');
    expect(sortTitleKey('Ant-Man')).toBe('ant-man');
    expect(sortTitleKey('A-ha')).toBe('a-ha');
  });

  it('orders deterministically with full-title and id tie-breaking', () => {
    expect(compareTitlesIgnoringArticles('Beatles', 'The Beatles')).toBeLessThan(0);
    expect(compareTitlesIgnoringArticles('The Beatles', 'Beatles')).toBeGreaterThan(0);
    expect(compareTitlesIgnoringArticles('The Web', 'Web')).toBeLessThan(0);
    expect(compareTitlesIgnoringArticles('The Beatles', 'the beatles')).toBe(0);
    expect(
      compareTitleIdIgnoringArticles('The Beatles', 'id-1', 'the beatles', 'id-2'),
    ).toBeLessThan(0);

    const titles = [
      'The Strokes',
      'There Will Be Blood',
      'The Beatles',
      'Beatles',
      'A-ha',
      'An American Tail',
      'Ant-Man',
      'A Clockwork Orange',
      'The',
      'A',
      'An',
      'Die Hard',
      'La La Land',
    ];
    titles.sort(compareTitlesIgnoringArticles);
    expect(titles).toEqual([
      'A',
      'A-ha',
      'An American Tail',
      'An',
      'Ant-Man',
      'Beatles',
      'The Beatles',
      'A Clockwork Orange',
      'Die Hard',
      'La La Land',
      'The Strokes',
      'The',
      'There Will Be Blood',
    ]);
  });

  it('matches SQLite/Rust ASCII-only case-folding and space-trimming in compareTitleIdAsciiIgnoringArticles', () => {
    // Non-ASCII 'É' (U+00C9) is NOT folded by SQLite LOWER(), so 'The Éclair' sorts before 'The éclair'.
    expect(
      compareTitleIdAsciiIgnoringArticles('The Éclair', 'z', 'The éclair', 'a'),
    ).toBeLessThan(0);
    // Tab is NOT trimmed by SQLite TRIM(), so '\tThe Beatles' does not strip 'The ' and sorts before 'Beatles'.
    expect(
      compareTitleIdAsciiIgnoringArticles('\tThe Beatles', 'z', 'The Beatles', 'a'),
    ).toBeLessThan(0);
    expect(
      compareTitleIdAsciiIgnoringArticles('  The   Strokes ', 'id-1', 'The Strokes', 'id-2'),
    ).toBeLessThan(0);
    expect(compareTitleIdAsciiIgnoringArticles('The Web', 'id-2', 'Web', 'id-1')).toBeLessThan(0);
  });
});
