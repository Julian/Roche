import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { endpoints } from '../api/endpoints';
import { MAX_BOARD_PREVIEW_BATCH_URLS } from '../api/types';
import {
  boardPreviews,
  normalizeEligibleBoardPreviewUrl,
} from './boardPreviews.svelte';

describe('boardPreviews store', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    boardPreviews.resetForTests();
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('skips existing usable thumbs, HN self-posts, YouTube URLs, non-public hosts, and unsafe schemes without fetching', async () => {
    const spy = vi.spyOn(endpoints.boards, 'previews');

    expect(
      boardPreviews.resolve(
        'https://blog.example.com/already',
        'https://cdn.example.com/existing.jpg',
      ),
    ).toBe('https://cdn.example.com/existing.jpg');

    expect(boardPreviews.resolve('https://news.ycombinator.com/item?id=40001')).toBeNull();
    expect(boardPreviews.resolve('https://news.ycombinator.com/')).toBeNull();
    expect(boardPreviews.resolve('https://www.youtube.com/watch?v=dQw4w9WgXcQ')).toBe(
      'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg',
    );
    expect(boardPreviews.resolve('https://youtu.be/9bZkp7q19f0')).toBe(
      'https://i.ytimg.com/vi/9bZkp7q19f0/hqdefault.jpg',
    );
    expect(boardPreviews.resolve('http://127.0.0.1/private')).toBeNull();
    expect(boardPreviews.resolve('https://localhost/test')).toBeNull();
    expect(boardPreviews.resolve('https://roche.local/items/1')).toBeNull();
    expect(boardPreviews.resolve('javascript:alert(1)')).toBeNull();
    expect(boardPreviews.resolve('')).toBeNull();

    expect(normalizeEligibleBoardPreviewUrl('https://news.ycombinator.com/item?id=99')).toBeNull();
    expect(normalizeEligibleBoardPreviewUrl('https://blog.example.com/post')).toBe(
      'https://blog.example.com/post',
    );
    expect(normalizeEligibleBoardPreviewUrl('https://blog.example.com/post#section-1')).toBe(
      'https://blog.example.com/post',
    );
    expect(normalizeEligibleBoardPreviewUrl('https://localhost../private')).toBeNull();
    const base = 'https://blog.example.com/';
    expect(normalizeEligibleBoardPreviewUrl(`${base}${'a'.repeat(2048 - base.length)}`)).not.toBeNull();
    expect(normalizeEligibleBoardPreviewUrl(`${base}${'a'.repeat(2049 - base.length)}`)).toBeNull();

    await vi.advanceTimersByTimeAsync(100);
    expect(spy).not.toHaveBeenCalled();
  });

  it('strips URL fragments so anchor variants coalesce into one preview request and share cache hits', async () => {
    const spy = vi.spyOn(endpoints.boards, 'previews').mockResolvedValue({
      previews: {
        'https://blog.example.com/deep-dive': 'https://cdn.example.com/deep-dive.jpg',
      },
      failed_urls: [],
    });

    expect(boardPreviews.resolve('https://blog.example.com/deep-dive#intro')).toBeNull();
    expect(boardPreviews.resolve('https://blog.example.com/deep-dive#conclusion')).toBeNull();

    await vi.advanceTimersByTimeAsync(45);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(spy).toHaveBeenCalledWith(
      ['https://blog.example.com/deep-dive'],
      expect.any(AbortSignal),
    );

    expect(boardPreviews.resolve('https://blog.example.com/deep-dive#appendix')).toBe(
      'https://cdn.example.com/deep-dive.jpg',
    );
    expect(boardPreviews.peek('https://blog.example.com/deep-dive#notes')).toBe(
      'https://cdn.example.com/deep-dive.jpg',
    );
    expect(spy).toHaveBeenCalledTimes(1);
  });

  it('batches eligible URLs, caches positive and authoritative empty results, and sanitizes returned thumbnails', async () => {
    const spy = vi.spyOn(endpoints.boards, 'previews').mockResolvedValue({
      previews: {
        'https://blog.example.com/story-1': 'https://cdn.example.com/hero.webp',
        'https://blog.example.com/story-empty': null,
        'https://blog.example.com/story-icon': 'https://blog.example.com/favicon.ico',
      },
      failed_urls: [],
    });

    expect(boardPreviews.resolve('https://blog.example.com/story-1')).toBeNull();
    expect(boardPreviews.resolve('https://blog.example.com/story-empty')).toBeNull();
    expect(boardPreviews.resolve('https://blog.example.com/story-icon')).toBeNull();
    // Side-effect-free peek does not schedule uncached URLs.
    expect(boardPreviews.peek('https://blog.example.com/uncached')).toBeNull();

    await vi.advanceTimersByTimeAsync(45);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(spy).toHaveBeenCalledWith(
      [
        'https://blog.example.com/story-1',
        'https://blog.example.com/story-empty',
        'https://blog.example.com/story-icon',
      ],
      expect.any(AbortSignal),
    );

    expect(boardPreviews.resolve('https://blog.example.com/story-1')).toBe(
      'https://cdn.example.com/hero.webp',
    );
    expect(boardPreviews.peek('https://blog.example.com/story-1')).toBe(
      'https://cdn.example.com/hero.webp',
    );
    expect(boardPreviews.resolve('https://blog.example.com/story-empty')).toBeNull();
    expect(boardPreviews.resolve('https://blog.example.com/story-icon')).toBeNull();

    // Cached hits and authoritative empty results do not re-fetch within TTL.
    await vi.advanceTimersByTimeAsync(100);
    expect(spy).toHaveBeenCalledTimes(1);
  });

  it('chunks >MAX_BOARD_PREVIEW_BATCH_URLS without duplicate fetches when chunk 1 settles', async () => {
    const chunks: string[][] = [];
    const spy = vi.spyOn(endpoints.boards, 'previews').mockImplementation(async (urls) => {
      chunks.push([...urls]);
      if (chunks.length === 1) {
        boardPreviews.resolve('https://stories.example.com/post-35');
      }
      const previews: Record<string, string | null> = {};
      for (const u of urls) previews[u] = null;
      return { previews, failed_urls: [] };
    });

    for (let i = 0; i < MAX_BOARD_PREVIEW_BATCH_URLS + 12; i += 1) {
      boardPreviews.resolve(`https://stories.example.com/post-${i}`);
    }

    await vi.advanceTimersByTimeAsync(60);
    expect(spy).toHaveBeenCalledTimes(2);
    expect(chunks[0]).toHaveLength(MAX_BOARD_PREVIEW_BATCH_URLS);
    expect(chunks[1]).toHaveLength(12);
  });

  it('applies cooldown on failed_urls and retries cleanly after cooldown expires', async () => {
    const spy = vi
      .spyOn(endpoints.boards, 'previews')
      .mockResolvedValueOnce({
        previews: {},
        failed_urls: ['https://flaky.example.com/post'],
      })
      .mockResolvedValueOnce({
        previews: {
          'https://flaky.example.com/post': 'https://cdn.example.com/recovered.jpg',
        },
        failed_urls: [],
      });

    boardPreviews.resolve('https://flaky.example.com/post');
    await vi.advanceTimersByTimeAsync(45);
    expect(spy).toHaveBeenCalledTimes(1);

    // Calling resolve() again during cooldown must NOT storm the server.
    expect(boardPreviews.resolve('https://flaky.example.com/post')).toBeNull();
    await vi.advanceTimersByTimeAsync(60_000);
    expect(spy).toHaveBeenCalledTimes(1);

    // After 2-minute cooldown, retry timer wakes and next resolve fetches cleanly.
    await vi.advanceTimersByTimeAsync(60_100);
    boardPreviews.resolve('https://flaky.example.com/post');
    await vi.advanceTimersByTimeAsync(45);
    expect(spy).toHaveBeenCalledTimes(2);
    expect(boardPreviews.resolve('https://flaky.example.com/post')).toBe(
      'https://cdn.example.com/recovered.jpg',
    );
  });

  it('skips fetches when unauthenticated and aborts/resets cache on logout', async () => {
    let capturedSignal: AbortSignal | undefined;
    let resolvePending!: (val: { previews: Record<string, string | null>; failed_urls: string[] }) => void;
    const spy = vi.spyOn(endpoints.boards, 'previews').mockImplementation((_urls, signal) => {
      capturedSignal = signal;
      return new Promise((resolve) => {
        resolvePending = resolve;
      });
    });

    boardPreviews.setAuthenticated(false);
    boardPreviews.resolve('https://blog.example.com/a');
    await vi.advanceTimersByTimeAsync(60);
    expect(spy).not.toHaveBeenCalled();

    boardPreviews.setAuthenticated(true);
    boardPreviews.resolve('https://blog.example.com/a');
    await vi.advanceTimersByTimeAsync(45);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(capturedSignal?.aborted).toBe(false);

    boardPreviews.setAuthenticated(false);
    expect(capturedSignal?.aborted).toBe(true);
    resolvePending({
      previews: { 'https://blog.example.com/a': 'https://cdn.example.com/late.jpg' },
      failed_urls: [],
    });
    await Promise.resolve();
    expect(boardPreviews.peek('https://blog.example.com/a')).toBeNull();
  });
});
