import { describe, expect, it } from 'vitest';
import {
  MAX_SEARCH_QUERY_CHARS,
  distinctFeedTitle,
  foldSearchText,
  matchesFeedFilter,
  matchesSearchTokens,
  stripHtmlAndMathDelimiters,
  stripUrlScheme,
  tokenizeSearchQuery,
} from './textSearch';

describe('textSearch utilities', () => {
  it('folds Latin diacritics across all 5 Unicode combining blocks, ligatures, and NFC/NFD kana parity', () => {
    expect(foldSearchText('CAFÉ WEEKLY')).toBe('cafe weekly');
    expect(foldSearchText('Résumé')).toBe('resume');
    expect(foldSearchText('Re\u0301sume\u0301')).toBe('resume');
    expect(foldSearchText('Josef Müller-Brockmann')).toBe('josef muller-brockmann');
    expect(foldSearchText('François Dupont & José Silva')).toBe('francois dupont & jose silva');
    expect(foldSearchText('Straße')).toBe('strasse');
    expect(foldSearchText('STRAẞE')).toBe('strasse');
    expect(foldSearchText('Æon Cœur Søren Łódź Đorđe Þór')).toBe(
      'aeon coeur soren lodz dorde thor',
    );
    expect(foldSearchText('ﬁle')).toBe('file');
    // Strips all 5 Unicode combining diacritical mark blocks
    expect(foldSearchText('a\u0301b\u1ab0c\u1dc0d\u20d0e\ufe20')).toBe('abcde');
    // Preserves technical punctuation and composes Japanese voiced kana cleanly to NFC
    expect(foldSearchText('C++ O(n) cs.AI')).toBe('c++ o(n) cs.ai');
    expect(foldSearchText('が')).toBe('が');
    expect(foldSearchText('か\u3099')).toBe('が');
    expect(foldSearchText('が')).not.toBe(foldSearchText('か'));
  });

  it('tokenizes queries by stripping outer quotes and leading #, rejecting punctuation-only input', () => {
    expect(tokenizeSearchQuery('')).toEqual([]);
    expect(tokenizeSearchQuery('   ')).toEqual([]);
    expect(tokenizeSearchQuery('###')).toEqual([]);
    expect(tokenizeSearchQuery('--- ??? ""')).toEqual([]);

    expect(tokenizeSearchQuery('  #CAFÉ   "weekly"  ')).toEqual(['cafe', 'weekly']);
    expect(tokenizeSearchQuery('##"Straße"')).toEqual(['strasse']);
    expect(tokenizeSearchQuery('Research c++ O(n) cs.AI')).toEqual([
      'research',
      'c++',
      'o(n)',
      'cs.ai',
    ]);
    expect(tokenizeSearchQuery('arxiv 1706.03762')).toEqual(['arxiv', '1706.03762']);

    // Caps long queries at MAX_SEARCH_QUERY_CHARS without breaking
    const longQuery = `${'a'.repeat(MAX_SEARCH_QUERY_CHARS)} trailingtoken`;
    const tokens = tokenizeSearchQuery(longQuery);
    expect(tokens).toHaveLength(1);
    expect(tokens[0]?.length).toBe(MAX_SEARCH_QUERY_CHARS);
  });

  it('strips leading http/https schemes and HTML/math delimiters cleanly', () => {
    expect(stripUrlScheme('https://editorial.example/rss.xml')).toBe('editorial.example/rss.xml');
    expect(stripUrlScheme('HTTP://Example.ORG/feed')).toBe('Example.ORG/feed');
    expect(stripUrlScheme('editorial.example/rss.xml')).toBe('editorial.example/rss.xml');
    expect(stripUrlScheme(null)).toBe('');
    expect(stripUrlScheme(undefined)).toBe('');

    expect(stripHtmlAndMathDelimiters('<i>H<sub>2</sub>O</i> and $O(n)$ algorithms')).toBe(
      'H2O and O(n) algorithms',
    );
    expect(stripHtmlAndMathDelimiters('')).toBe('');
  });

  it('matches tokens across haystack parts with diacritic folding and scheme exclusion', () => {
    expect(matchesSearchTokens(['CAFÉ WEEKLY', 'editorial.example'], tokenizeSearchQuery('CAFÉ'))).toBe(
      true,
    );
    expect(
      matchesSearchTokens(
        [stripUrlScheme('https://editorial.example/rss.xml')],
        tokenizeSearchQuery('https'),
      ),
    ).toBe(false);
    expect(
      matchesSearchTokens(
        ['Editorial Essays', null, undefined, 'typography'],
        tokenizeSearchQuery('editorial type'),
      ),
    ).toBe(false);
    expect(
      matchesSearchTokens(
        ['Editorial Essays', null, undefined, 'typography'],
        tokenizeSearchQuery('editorial typo'),
      ),
    ).toBe(true);
  });

  it('filters feeds across plainTitle, raw title, scheme-stripped URLs, and markup/math descriptions', () => {
    const cafeFeed = {
      title: 'CAFÉ WEEKLY $O(n)$',
      url: 'https://cafe-press.example/rss.xml',
      site_url: 'https://www.cafemag.example',
      description: 'Essays on <i>H<sub>2</sub>O</i>, $O(n)$ algorithms, and Straße culture.',
    };

    expect(matchesFeedFilter(cafeFeed, '', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, '   ', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, '###', 'CAFÉ WEEKLY O(n)')).toBe(false);

    expect(matchesFeedFilter(cafeFeed, 'cafe', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, '#CAFÉ weekly', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, 'h2o', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, 'o(n) algorithms', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, '$O(n)$', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, 'strasse h2o', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, 'cafemag.example', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, 'cafe-press.example', 'CAFÉ WEEKLY O(n)')).toBe(true);
    expect(matchesFeedFilter(cafeFeed, 'https', 'CAFÉ WEEKLY O(n)')).toBe(false);
    expect(matchesFeedFilter(cafeFeed, 'podcast', 'CAFÉ WEEKLY O(n)')).toBe(false);
  });

  it('returns distinctFeedTitle only when non-empty and not duplicating a creator', () => {
    expect(distinctFeedTitle('Quantum Digest', ['Alice Chen'])).toBe('Quantum Digest');
    expect(distinctFeedTitle('  Quantum Digest  ', [])).toBe('Quantum Digest');
    expect(distinctFeedTitle('Design Talks', ['Design Talks'])).toBeNull();
    expect(distinctFeedTitle('Café Weekly', ['cafe weekly'])).toBeNull();
    expect(distinctFeedTitle('', ['Alice'])).toBeNull();
    expect(distinctFeedTitle(null, ['Alice'])).toBeNull();
  });
});
