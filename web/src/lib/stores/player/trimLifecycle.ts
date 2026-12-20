import { endpoints } from '../../api/endpoints';
import type { ItemDetail } from '../../api/types';
import { clampExcerpt } from '../../utils/format';
import { formatTrimClock } from '../../utils/playbackTrim';
import { audioQueue } from '../audioQueue.svelte';
import { toast } from '../toast.svelte';
import type { PlaybackSeekController } from './playbackPlan';

/** Displays a toast announcing an automatic podcast intro skip with a "Start at 0:00" undo action. */
export function showIntroSkippedToast(
  introSecs: number,
  onUndo: () => void,
): number | null {
  if (!Number.isFinite(introSecs) || introSecs <= 0) return null;
  return toast.show(`Skipped ${formatTrimClock(introSecs)} intro`, {
    undoLabel: 'Start at 0:00',
    onUndo,
  });
}

/**
 * Seeks a local `<audio>` or `<video>` element past a configured podcast intro, marks the
 * programmatic seek so `seeked` listeners don't treat it as a user scrub, and displays the
 * undo toast that resets playback to `0:00`.
 */
export function applyLocalMediaIntroSeek(opts: {
  mediaEl: Pick<HTMLMediaElement, 'currentTime' | 'duration'>;
  seekCtrl: PlaybackSeekController;
  introTarget: number;
  onSeeked?: (targetSec: number) => void;
  canUndo: () => boolean;
  getSkipEndingSecs: () => number;
}): void {
  opts.seekCtrl.markExpectedInternalSeek(opts.introTarget);
  opts.mediaEl.currentTime = opts.introTarget;
  opts.onSeeked?.(opts.introTarget);
  showIntroSkippedToast(opts.introTarget, () => {
    if (!opts.canUndo()) return;
    const dur =
      Number.isFinite(opts.mediaEl.duration) && opts.mediaEl.duration > 0
        ? opts.mediaEl.duration
        : 0;
    opts.seekCtrl.onUserSeek(0, dur, opts.getSkipEndingSecs());
    opts.mediaEl.currentTime = 0;
    opts.onSeeked?.(0);
  });
}

/**
 * Undoes an automatic podcast episode finish (normal completion or outro skip):
 * calls `endpoints.items.unfinish`, restores the episode to Up Next if it was queued,
 * and shows the confirmation toast.
 */
export async function undoAutoFinishedPodcastEpisode(opts: {
  itemId: string;
  wasQueued: boolean;
  onBeforeUnfinish?: () => void;
  onUnfinished?: (updated: ItemDetail) => void;
}): Promise<ItemDetail> {
  opts.onBeforeUnfinish?.();
  const updated = await endpoints.items.unfinish(opts.itemId, { requeue: true });
  opts.onUnfinished?.(updated);
  if (opts.wasQueued) {
    await audioQueue.add(opts.itemId, 'top', null, { silent: true });
  }
  toast.show('Marked unfinished');
  return updated;
}

/** Displays a toast announcing an automatic podcast outro skip with an Undo callback. */
export function showOutroSkippedToast(opts: {
  skipEndingSecs: number;
  nextTitle?: string | null;
  onUndo: () => void | Promise<void>;
}): number {
  const trimLabel = formatTrimClock(opts.skipEndingSecs);
  const msg = opts.nextTitle
    ? `Skipped ${trimLabel} outro · Up next: ${clampExcerpt(opts.nextTitle, 48)}`
    : `Skipped ${trimLabel} outro · Finished episode`;
  return toast.show(msg, { onUndo: opts.onUndo });
}
