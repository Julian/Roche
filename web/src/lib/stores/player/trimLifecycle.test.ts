import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../../api/client';
import type { ItemDetail } from '../../api/types';
import { audioQueue } from '../audioQueue.svelte';
import { toast } from '../toast.svelte';
import { PlaybackSeekController } from './playbackPlan';
import {
  applyLocalMediaIntroSeek,
  showIntroSkippedToast,
  showOutroSkippedToast,
  undoAutoFinishedPodcastEpisode,
} from './trimLifecycle';

describe('podcast trimLifecycle helpers', () => {
  beforeEach(() => {
    toast.items = [];
  });

  afterEach(() => {
    toast.items = [];
    vi.restoreAllMocks();
  });

  it('applies local media intro seek, suppresses internal seeked, and restores 0:00 on Undo', () => {
    const mediaEl = { currentTime: 0, duration: 1200 };
    const seekCtrl = new PlaybackSeekController();
    const seenTimes: number[] = [];
    let allowUndo = true;

    applyLocalMediaIntroSeek({
      mediaEl,
      seekCtrl,
      introTarget: 45,
      onSeeked: (t) => seenTimes.push(t),
      canUndo: () => allowUndo,
      getSkipEndingSecs: () => 30,
    });

    expect(mediaEl.currentTime).toBe(45);
    expect(seenTimes).toEqual([45]);
    expect(seekCtrl.consumeInternalSeekedIfMatched(45)).toBe(true);
    expect(toast.items).toHaveLength(1);
    expect(toast.items[0]?.message).toBe('Skipped 45s intro');
    expect(toast.items[0]?.undoLabel).toBe('Start at 0:00');

    toast.items[0]?.onUndo?.();
    expect(mediaEl.currentTime).toBe(0);
    expect(seenTimes).toEqual([45, 0]);

    // Guarded undo when item/component is no longer active
    allowUndo = false;
    mediaEl.currentTime = 90;
    toast.items[0]?.onUndo?.();
    expect(mediaEl.currentTime).toBe(90);

    expect(showIntroSkippedToast(0, () => {})).toBeNull();
  });

  it('shows outro-skip toasts for both single-finish and auto-advance flows', () => {
    const onUndo = vi.fn();
    showOutroSkippedToast({ skipEndingSecs: 65, onUndo });
    expect(toast.items.at(-1)?.message).toBe('Skipped 1:05 outro · Finished episode');

    showOutroSkippedToast({
      skipEndingSecs: 30,
      nextTitle: 'Next Deep Dive Episode',
      onUndo,
    });
    expect(toast.items.at(-1)?.message).toBe('Skipped 30s outro · Up next: Next Deep Dive Episode');
  });

  it('unfinishes auto-finished podcast episodes and restores Up Next queue position when queued', async () => {
    const fakeDetail = { id: 'ep-42', is_finished: false } as ItemDetail;
    const postSpy = vi.spyOn(api, 'post').mockResolvedValueOnce(fakeDetail);
    const addSpy = vi.spyOn(audioQueue, 'add').mockResolvedValueOnce(true);
    const onBeforeUnfinish = vi.fn();
    const onUnfinished = vi.fn();

    const updated = await undoAutoFinishedPodcastEpisode({
      itemId: 'ep-42',
      wasQueued: true,
      onBeforeUnfinish,
      onUnfinished,
    });

    expect(updated).toBe(fakeDetail);
    expect(onBeforeUnfinish).toHaveBeenCalledTimes(1);
    expect(postSpy).toHaveBeenCalledWith('/api/v1/items/ep-42/unfinish', { requeue: true });
    expect(onUnfinished).toHaveBeenCalledWith(fakeDetail);
    expect(addSpy).toHaveBeenCalledWith('ep-42', 'top', null, { silent: true });
    expect(toast.items.at(-1)?.message).toBe('Marked unfinished');
  });
});
