import { describe, expect, it } from 'vitest';
import { createFallbackImageState } from './fallbackImage.svelte';

describe('createFallbackImageState', () => {
  it('falls back from primary to fallback, tracks failedPrimarySrc, and resets synchronously on src change or reset()', () => {
    const dearrowThumb =
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=12';
    const origThumb = 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg';
    let currentSrc: string | null = dearrowThumb;
    let currentFallback: string | null = origThumb;

    const state = createFallbackImageState({
      getSrc: () => currentSrc,
      getFallbackSrc: () => currentFallback,
    });

    expect(state.activeSrc).toBe(dearrowThumb);
    expect(state.primaryFailed).toBe(false);
    expect(state.failedPrimarySrc).toBeNull();
    expect(state.hasImage).toBe(true);
    expect(state.hasAnyCandidate).toBe(true);

    // Primary error falls through to fallback and records the exact failed primary URL.
    state.handleError(dearrowThumb);
    expect(state.activeSrc).toBe(origThumb);
    expect(state.primaryFailed).toBe(true);
    expect(state.failedPrimarySrc).toBe(dearrowThumb);

    // Ignoring stale error events for non-active sources.
    state.handleError(dearrowThumb);
    expect(state.activeSrc).toBe(origThumb);

    // Fallback error clears activeSrc while preserving failedPrimarySrc and hasAnyCandidate.
    state.handleError(origThumb);
    expect(state.activeSrc).toBeNull();
    expect(state.hasImage).toBe(false);
    expect(state.hasAnyCandidate).toBe(true);
    expect(state.failedPrimarySrc).toBe(dearrowThumb);

    // Reset restores primary candidate cleanly.
    state.reset();
    expect(state.activeSrc).toBe(dearrowThumb);
    expect(state.primaryFailed).toBe(false);
    expect(state.failedPrimarySrc).toBeNull();

    // Fail primary, then switch src (e.g., toggling Show original): resets synchronously.
    state.handleError(dearrowThumb);
    expect(state.failedPrimarySrc).toBe(dearrowThumb);

    currentSrc = origThumb;
    currentFallback = null;
    expect(state.activeSrc).toBe(origThumb);
    expect(state.primaryFailed).toBe(false);
    expect(state.failedPrimarySrc).toBeNull();
  });

  it('rejects unsafe non-HTTP(S) URLs cleanly while allowing same-origin /api/v1/media assets', () => {
    const unsafe = createFallbackImageState({
      getSrc: () => 'javascript:alert(1)',
      getFallbackSrc: () => 'data:image/svg+xml,<svg/>',
    });
    expect(unsafe.activeSrc).toBeNull();
    expect(unsafe.hasImage).toBe(false);
    expect(unsafe.hasAnyCandidate).toBe(false);

    const local = createFallbackImageState({
      getSrc: () => '/api/v1/media/thumb-1',
      getFallbackSrc: () => 'https://cdn.example.com/remote.jpg',
    });
    expect(local.activeSrc).toBe('/api/v1/media/thumb-1');
    expect(local.hasImage).toBe(true);
    local.handleError('/api/v1/media/thumb-1');
    expect(local.activeSrc).toBe('https://cdn.example.com/remote.jpg');

    const traversal = createFallbackImageState({
      getSrc: () => '/api/v1/media/..%2Fsecret',
    });
    expect(traversal.activeSrc).toBeNull();
  });
});
