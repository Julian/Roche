import { buildQuery } from '../api/client';
import {
  MAX_REBROADCAST_CHAIN_SIZE,
  type Item,
  type ReaderRebroadcastEdition,
  type RebroadcastScanSummary,
} from '../api/types';
import { formatDuration, formatShortDate } from './format';

export { MAX_REBROADCAST_CHAIN_SIZE };

export function canLinkMoreRebroadcastEditions(editionCount: number): boolean {
  return editionCount < MAX_REBROADCAST_CHAIN_SIZE;
}

/** Badge label displayed on Inbox rows and cards for rebroadcasted episodes. */
export function rebroadcastBadgeLabel(
  item: Pick<Item, 'is_rebroadcast' | 'is_updated_rebroadcast'>,
): string | null {
  if (item.is_updated_rebroadcast) return 'Updated rebroadcast';
  if (item.is_rebroadcast) return 'Rebroadcast';
  return null;
}

/** Tooltip text explaining a rebroadcast badge on an Inbox row or card. */
export function rebroadcastBadgeTitle(
  item: Pick<Item, 'is_rebroadcast' | 'is_updated_rebroadcast' | 'rebroadcast_edition_count'>,
): string | undefined {
  if (!item.is_rebroadcast && !item.is_updated_rebroadcast) return undefined;
  const count = item.rebroadcast_edition_count ?? 0;
  if (item.is_updated_rebroadcast) {
    return count >= 2
      ? `Updated rebroadcast (${count} editions in feed)`
      : 'Updated rebroadcast';
  }
  return count >= 2
    ? `Rebroadcast (${count} editions in feed)`
    : 'Self-declared rebroadcast';
}

/** Builds a Reader href targeting a specific edition (passing `edition=exact` for older editions). */
export function buildEditionReaderHref(
  entryId: string,
  opts: { isLatest?: boolean; returnTo?: string | null } = {},
): string {
  const qs = buildQuery({
    edition: opts.isLatest ? undefined : 'exact',
    return_to: opts.returnTo || undefined,
  });
  return `/reader/${encodeURIComponent(entryId)}${qs}`;
}

/** Formats concise metadata (`Aug 21, 2026 · 40 min`) for an edition row in the Reader switcher. */
export function formatRebroadcastEditionMeta(edition: ReaderRebroadcastEdition): string {
  const parts: string[] = [];
  if (edition.published_at) {
    const date = formatShortDate(edition.published_at);
    if (date) parts.push(date);
  }
  const dur = formatDuration(edition.duration);
  if (dur) {
    parts.push(dur);
  }
  return parts.join(' · ');
}

/** Formats a concise toast summary for a completed `POST /api/v1/rebroadcast/scan` run. */
export function formatRebroadcastScanToast(summary: RebroadcastScanSummary): string {
  const parts: string[] = [];
  if (summary.links_created > 0) {
    parts.push(
      `Linked ${summary.links_created} rebroadcast${summary.links_created === 1 ? '' : 's'}`,
    );
  }
  if (summary.links_updated > 0) {
    parts.push(
      `Updated ${summary.links_updated} rebroadcast link${summary.links_updated === 1 ? '' : 's'}`,
    );
  }
  if (summary.cues_created > 0) {
    parts.push(
      `Flagged ${summary.cues_created} self-declared rebroadcast${summary.cues_created === 1 ? '' : 's'}`,
    );
  }
  if (summary.queue_swapped > 0) {
    parts.push(`${summary.queue_swapped} Up Next updated`);
  }
  if (summary.queue_pruned > 0) {
    parts.push(`${summary.queue_pruned} Up Next pruned`);
  }
  if (parts.length > 0) {
    return parts.join(' · ');
  }
  return 'No new rebroadcasts found';
}
