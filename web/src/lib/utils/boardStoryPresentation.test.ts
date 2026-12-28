import { afterEach, describe, expect, it, vi } from 'vitest';
import type { BoardItemView } from '../api/types';
import { smartTube } from '../cast/smarttube.svelte';
import { boardPreviews } from '../stores/boardPreviews.svelte';
import { dearrow } from '../stores/dearrow.svelte';
import { resolveBoardStoryPresentation } from './boardStoryPresentation';

const BASE_STORY: BoardItemView = {
  board_id: 'board-1',
  external_id: 'hn-101',
  rank: 3,
  title: 'Original Video Title!!!',
  title_html: '<em>Original Video Title!!!</em>',
  url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
  discussion_url: 'https://news.ycombinator.com/item?id=101',
  author: 'alice',
  domain: 'youtube.com',
  published_at: '2026-10-01T00:00:00Z',
  score: 210,
  comment_count: 64,
  summary: null,
  self_text_html: null,
  thumbnail_url: null,
  fetched_at: '2026-10-01T00:00:00Z',
  is_seen: false,
  seen_at: null,
  is_dismissed: false,
  dismissed_at: null,
  linked_entry_id: 'entry-55',
  in_want_to_read: false,
  is_favorite: false,
  is_finished: false,
  linked_feed_id: 'feed-7',
  linked_feed_title: 'Systems Channel',
  linked_inbox_state: 'unread',
  linked_read_progress: 0.4,
  dismissed_in_feed: false,
};

function makeClickEvent(overrides: { metaKey?: boolean } = {}): MouseEvent {
  const ev = {
    button: 0,
    metaKey: Boolean(overrides.metaKey),
    ctrlKey: false,
    shiftKey: false,
    altKey: false,
    defaultPrevented: false,
    preventDefault() {
      ev.defaultPrevented = true;
    },
  };
  return ev as unknown as MouseEvent;
}

describe('resolveBoardStoryPresentation', () => {
  afterEach(() => {
    dearrow.resetForTests();
    boardPreviews.resetForTests();
    smartTube.reset();
    vi.restoreAllMocks();
  });

  it('unifies preview resolution, DeArrow overrides, metadata, SmartTube casting, menu actions, and primary click handling', () => {
    const previewSpy = vi
      .spyOn(boardPreviews, 'resolve')
      .mockReturnValue('https://cdn.example/og-preview.jpg');
    const queueSpy = vi.spyOn(smartTube, 'queueVideo').mockResolvedValue(true);
    const playSpy = vi.spyOn(smartTube, 'tryPlayUrl').mockReturnValue(true);
    const onOpenStory = vi.fn();
    const onFinish = vi.fn();

    smartTube.devices = [
      {
        id: 'tv-1',
        name: 'Living Room TV',
        created_at: '2026-01-01T00:00:00Z',
        updated_at: '2026-01-01T00:00:00Z',
      },
    ];
    smartTube.selectDevice('tv-1');

    const pres = resolveBoardStoryPresentation({
      story: BASE_STORY,
      plainTitle: 'Original Video Title!!!',
      readerHref: '/boards/board-1/read/hn-101',
      includeDiscussion: true,
      onOpenStory,
      onFinish,
    });

    expect(previewSpy).toHaveBeenCalledWith(BASE_STORY.url, null);
    expect(pres.displayTitle).toBe('Original Video Title!!!');
    expect(pres.dearrow.thumbnailUrl).toBe('https://cdn.example/og-preview.jpg');
    expect(pres.meta.isInFeed).toBe(true);
    expect(pres.meta.linkedFeedLabel).toBe('Systems Channel');
    expect(pres.tvLink.canCast).toBe(true);
    expect(pres.tvLink.videoId).toBe('dQw4w9WgXcQ');
    expect(pres.tvLink.deviceName).toBe('Living Room TV');

    expect(pres.menuActions.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
      'Mark watched',
      '---',
      'Queue on Living Room TV',
      '---',
      'Details',
      'Open discussion (64 comments)',
      'Open original',
    ]);

    const tvQueueAction = pres.menuActions.find(
      (a) => a.kind === 'button' && a.id === 'tv-queue',
    );
    expect(tvQueueAction?.kind).toBe('button');
    if (tvQueueAction?.kind === 'button') {
      tvQueueAction.onSelect(null);
    }
    expect(queueSpy).toHaveBeenCalledWith({
      videoId: 'dQw4w9WgXcQ',
      itemId: 'entry-55',
      title: 'Original Video Title!!!',
      channel: 'Systems Channel',
    });

    // Modified clicks (e.g. Cmd/Ctrl-click) are ignored so browser opens a new tab natively.
    const modifiedEvent = makeClickEvent({ metaKey: true });
    pres.handlePrimaryClick(modifiedEvent);
    expect(playSpy).not.toHaveBeenCalled();
    expect(onOpenStory).not.toHaveBeenCalled();

    // Unmodified primary click casts to TV (preventing navigation) and reports wasCast: true.
    const primaryEvent = makeClickEvent();
    pres.handlePrimaryClick(primaryEvent);
    expect(playSpy).toHaveBeenCalledTimes(1);
    expect(primaryEvent.defaultPrevented).toBe(true);
    expect(onOpenStory).toHaveBeenCalledWith(BASE_STORY, { wasCast: true });
  });

  it('reports wasCast: false when no TV is connected and omits discussion link by default', () => {
    const onOpenStory = vi.fn();
    const articleStory: BoardItemView = {
      ...BASE_STORY,
      url: 'https://example.org/post',
      linked_entry_id: null,
      linked_feed_id: null,
      linked_feed_title: null,
    };

    const pres = resolveBoardStoryPresentation({
      story: articleStory,
      plainTitle: 'Deep Dive Post',
      readerHref: '/boards/board-1/read/hn-101',
      onOpenStory,
    });

    expect(pres.tvLink.canCast).toBe(false);
    expect(pres.menuActions.map((a) => (a.kind === 'divider' ? '---' : a.label))).toEqual([
      '---',
      'Open original',
    ]);

    const clickEvent = makeClickEvent();
    pres.handlePrimaryClick(clickEvent);
    expect(clickEvent.defaultPrevented).toBe(false);
    expect(onOpenStory).toHaveBeenCalledWith(articleStory, { wasCast: false });
  });

  it('uses DeArrow title for displayTitle while preserving original plainTitle for TV casting', () => {
    vi.spyOn(dearrow, 'resolve').mockReturnValue({
      videoId: 'dQw4w9WgXcQ',
      title: 'Clean DeArrow Title',
      titleHtml: undefined,
      thumbnailUrl: 'https://cdn.example/dearrow-thumb.jpg',
      fallbackThumbnailUrl: null,
      titleSource: 'crowdsourced',
      activeTitleSource: 'crowdsourced',
      activeThumbnailSource: 'crowdsourced',
      hasTitleOverride: true,
      hasThumbnailOverride: true,
      hasOverride: true,
      isShowingOriginal: false,
    });
    const queueSpy = vi.spyOn(smartTube, 'queueVideo').mockResolvedValue(true);

    smartTube.devices = [
      {
        id: 'tv-1',
        name: 'Living Room TV',
        created_at: '2026-01-01T00:00:00Z',
        updated_at: '2026-01-01T00:00:00Z',
      },
    ];
    smartTube.selectDevice('tv-1');

    const pres = resolveBoardStoryPresentation({
      story: BASE_STORY,
      plainTitle: 'Clickbait Original Title!!!',
      readerHref: '/boards/board-1/read/hn-101',
      onOpenStory: vi.fn(),
    });

    expect(pres.displayTitle).toBe('Clean DeArrow Title');
    const tvQueueAction = pres.menuActions.find(
      (a) => a.kind === 'button' && a.id === 'tv-queue',
    );
    expect(tvQueueAction?.kind).toBe('button');
    if (tvQueueAction?.kind === 'button') {
      tvQueueAction.onSelect(null);
    }
    expect(queueSpy).toHaveBeenCalledWith({
      videoId: 'dQw4w9WgXcQ',
      itemId: 'entry-55',
      title: 'Clickbait Original Title!!!',
      channel: 'Systems Channel',
    });
  });
});
