import { describe, expect, it } from 'vitest';
import crossStackVectors from '../../../../testdata/cross_stack_vectors.json';
import type { DeArrowBranding, DeArrowPresentation } from '../api/types';
import {
  buildDeArrowThumbnailUrl,
  formatDeArrowFallbackTitle,
  resolveDeArrowPresentation,
} from './dearrowTitle';

interface SharedDeArrowVectors {
  dearrow_fallback_titles: Array<{ raw: string; expected: string }>;
  dearrow_thumbnail_urls: Array<{
    video_id: string;
    timestamp: number | null;
    expected: string | null;
  }>;
  dearrow_presentations: Array<{
    name: string;
    video_id: string;
    original_title: string;
    original_thumbnail_url: string | null;
    branding_loaded: boolean;
    branding: DeArrowBranding | null;
    show_original: boolean;
    expected: DeArrowPresentation;
  }>;
}

const vectors = crossStackVectors as unknown as SharedDeArrowVectors;

describe('DeArrow cross-stack vectors (Rust <-> Web parity)', () => {
  it('formatDeArrowFallbackTitle matches every vector in testdata/cross_stack_vectors.json', () => {
    expect(vectors.dearrow_fallback_titles.length).toBeGreaterThanOrEqual(30);
    for (const vec of vectors.dearrow_fallback_titles) {
      expect(formatDeArrowFallbackTitle(vec.raw), `raw=${JSON.stringify(vec.raw)}`).toBe(
        vec.expected,
      );
    }
  });

  it('buildDeArrowThumbnailUrl matches every vector and handles NaN/Infinity/-0/excess duration', () => {
    expect(vectors.dearrow_thumbnail_urls.length).toBeGreaterThanOrEqual(5);
    for (const vec of vectors.dearrow_thumbnail_urls) {
      expect(buildDeArrowThumbnailUrl(vec.video_id, vec.timestamp)).toBe(vec.expected);
    }
    expect(buildDeArrowThumbnailUrl('dQw4w9WgXcQ', Number.NaN)).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ',
    );
    expect(buildDeArrowThumbnailUrl('dQw4w9WgXcQ', Number.POSITIVE_INFINITY)).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ',
    );
    expect(buildDeArrowThumbnailUrl('dQw4w9WgXcQ', -0)).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=0',
    );
    expect(buildDeArrowThumbnailUrl('dQw4w9WgXcQ', 8 * 86_400)).toBe(
      'https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ',
    );
  });

  it('resolveDeArrowPresentation matches every shared vector in testdata/cross_stack_vectors.json', () => {
    expect(vectors.dearrow_presentations.length).toBeGreaterThanOrEqual(5);
    for (const vec of vectors.dearrow_presentations) {
      const actual = resolveDeArrowPresentation({
        videoId: vec.video_id,
        originalTitle: vec.original_title,
        originalThumbnailUrl: vec.original_thumbnail_url,
        brandingLoaded: vec.branding_loaded,
        branding: vec.branding,
        showOriginal: vec.show_original,
      });
      expect(actual, vec.name).toEqual(vec.expected);
    }
  });
});
