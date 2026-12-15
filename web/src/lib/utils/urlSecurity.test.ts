import { describe, expect, it } from 'vitest';
import {
  classifyReturnTo,
  extractDisplayHost,
  isPublicFaviconHost,
  isYouTubeChannelId,
  isYouTubeHandle,
  normalizeUrlInput,
  returnToEntryBackLabel,
  returnToReaderBackLabel,
  safeDecodeSegment,
  safeHttpHref,
  safeLocalReturnTo,
  safePublicHttpHref,
} from './urlSecurity';

describe('urlSecurity utilities (direct module exports)', () => {
  it('extracts display hosts and validates YouTube handles and channel IDs', () => {
    expect(extractDisplayHost('https://www.example.org/post')).toBe('example.org');
    expect(extractDisplayHost('https://blog.example.org/post')).toBe('blog.example.org');
    expect(extractDisplayHost('not-a-url')).toBeNull();
    expect(extractDisplayHost(null)).toBeNull();

    expect(isYouTubeHandle('@3Blue1Brown')).toBe(true);
    expect(isYouTubeHandle('3Blue1Brown')).toBe(false);
    expect(isYouTubeChannelId('UCYO_jab_esuFRV4b17AJtAw')).toBe(true);
    expect(isYouTubeChannelId('UCshort')).toBe(false);
  });

  it('exports SSRF, URL normalization, and return_to helpers directly', () => {
    expect(normalizeUrlInput('example.org/feed')).toBe('https://example.org/feed');
    expect(safeHttpHref('https://example.org/a')).toBe('https://example.org/a');
    expect(safePublicHttpHref('https://example.org/a')).toBe('https://example.org/a');
    expect(safePublicHttpHref('http://127.0.0.1/admin')).toBeNull();
    expect(isPublicFaviconHost('https://example.org/a')).toBe('example.org');
    expect(safeDecodeSegment('hello%20world')).toBe('hello world');
    expect(classifyReturnTo('/lists/books')).toEqual({ kind: 'list_detail', slug: 'books' });
    expect(returnToReaderBackLabel('/boards/hn')).toBe('Back to Boards');
    expect(returnToEntryBackLabel('/lists/albums')).toBe('Albums');
    expect(safeLocalReturnTo('/queue')).toBe('/queue');
    expect(safeLocalReturnTo('/login')).toBe('/');
  });
});
