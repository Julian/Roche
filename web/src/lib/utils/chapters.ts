import type { PodcastChapter } from '../api/types';
import { safePublicHttpHref } from './format';

const BLOCK_END_TAG_RE = /<\/(?:p|div|li|h[1-6]|tr|blockquote|section|article|ul|ol)\s*>/gi;
const LINE_BREAK_TAG_RE = /<br\s*\/?>/gi;
const ANY_HTML_TAG_RE = /<[^>]+>/g;

// Matches leading timestamps in show-notes lines:
//   "00:00 Intro", "12:34 - Topic", "[12:34] Topic", "(1:02:03) - Deep Dive", "- 05:10 Segment"
const SHOW_NOTES_CHAPTER_RE =
  /^\s*(?:[-*•]\s+)?(?:\[(\d{1,3}:\d{2}(?::\d{2})?)\]|\((\d{1,3}:\d{2}(?::\d{2})?)\)|(\d{1,3}:\d{2}(?::\d{2})?))\s*(?:[-–—:|]\s*)?(.+?)\s*$/;

// Rejects clock times like "10:30 AM meeting" or "2:00 p.m. call"
const CLOCK_MERIDIEM_PREFIX_RE = /^(?:a\.?m\.?|p\.?m\.?)(?:\b|$)/i;

function decodeHtmlEntities(input: string): string {
  return input
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;/gi, '&')
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&#(\d+);/g, (_m, dec: string) => {
      const code = Number.parseInt(dec, 10);
      return Number.isFinite(code) && code > 0 && code <= 0x10ffff
        ? String.fromCodePoint(code)
        : '';
    })
    .replace(/&#x([0-9a-f]+);/gi, (_m, hex: string) => {
      const code = Number.parseInt(hex, 16);
      return Number.isFinite(code) && code > 0 && code <= 0x10ffff
        ? String.fromCodePoint(code)
        : '';
    });
}

function htmlOrTextToLines(raw: string): string[] {
  const withBreaks = raw
    .replace(/\r\n?/g, '\n')
    .replace(LINE_BREAK_TAG_RE, '\n')
    .replace(BLOCK_END_TAG_RE, '\n')
    .replace(ANY_HTML_TAG_RE, '');
  return decodeHtmlEntities(withBreaks).split('\n');
}

function parseTimestampToMs(raw: string): number | null {
  const parts = raw.split(':').map((p) => Number.parseInt(p, 10));
  if (parts.some((n) => !Number.isFinite(n) || n < 0)) return null;

  if (parts.length === 2) {
    const [mins, secs] = parts as [number, number];
    if (secs >= 60) return null;
    return (mins * 60 + secs) * 1000;
  }

  if (parts.length === 3) {
    const [hrs, mins, secs] = parts as [number, number, number];
    if (mins >= 60 || secs >= 60) return null;
    return (hrs * 3600 + mins * 60 + secs) * 1000;
  }

  return null;
}

function normalizeChapterTitle(raw: string): string {
  return raw
    .replace(/^[-–—:|•*]+\s*/, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function sortAndDedupeChapters(chapters: PodcastChapter[]): PodcastChapter[] {
  const sorted = [...chapters].sort((a, b) => a.start_ms - b.start_ms);
  const seenStartMs = new Set<number>();
  const deduped: PodcastChapter[] = [];
  for (const ch of sorted) {
    if (seenStartMs.has(ch.start_ms)) continue;
    seenStartMs.add(ch.start_ms);
    deduped.push(ch);
  }
  return deduped;
}

function extractStructuredChapters(metadata: unknown): PodcastChapter[] {
  if (!metadata || typeof metadata !== 'object') return [];
  const rawList = (metadata as Record<string, unknown>).chapters;
  if (!Array.isArray(rawList)) return [];

  const valid: PodcastChapter[] = [];
  for (const entry of rawList) {
    if (!entry || typeof entry !== 'object') continue;
    const rec = entry as Record<string, unknown>;
    if (typeof rec.title !== 'string') continue;
    const title = rec.title.replace(/\s+/g, ' ').trim();
    if (!title) continue;
    if (typeof rec.start_ms !== 'number' || !Number.isFinite(rec.start_ms) || rec.start_ms < 0) {
      continue;
    }
    const link = typeof rec.link === 'string' ? safePublicHttpHref(rec.link) : null;
    const imageUrl = typeof rec.image_url === 'string' ? safePublicHttpHref(rec.image_url) : null;
    const chapter: PodcastChapter = {
      title,
      start_ms: Math.round(rec.start_ms),
    };
    if (link) chapter.link = link;
    if (imageUrl) chapter.image_url = imageUrl;
    valid.push(chapter);
  }

  return sortAndDedupeChapters(valid);
}

function extractShowNotesChapters(showNotesHtmlOrText: string | null | undefined): PodcastChapter[] {
  if (!showNotesHtmlOrText) return [];
  const lines = htmlOrTextToLines(showNotesHtmlOrText);
  const parsed: PodcastChapter[] = [];

  for (const line of lines) {
    const match = line.match(SHOW_NOTES_CHAPTER_RE);
    if (!match) continue;
    const tsRaw = match[1] ?? match[2] ?? match[3];
    const titleRaw = match[4];
    if (!tsRaw || !titleRaw) continue;

    // Only reject clock times when the timestamp was unbracketed (e.g. "10:30 AM meeting")
    if (match[3] && CLOCK_MERIDIEM_PREFIX_RE.test(titleRaw.trim())) {
      continue;
    }

    const startMs = parseTimestampToMs(tsRaw);
    if (startMs === null) continue;

    const title = normalizeChapterTitle(titleRaw);
    if (!title || !/[\p{L}\p{N}]/u.test(title)) continue;

    parsed.push({ title, start_ms: startMs });
  }

  return sortAndDedupeChapters(parsed);
}

/**
 * Extracts episode chapters from structured `metadata.chapters` first, falling back to
 * show-notes timestamp lines (`00:00 Title`, `[12:34] Title`, `1:02:03 - Title`).
 */
export function extractEpisodeChapters(
  metadata: unknown,
  showNotesHtmlOrText?: string | null,
): PodcastChapter[] {
  const structured = extractStructuredChapters(metadata);
  if (structured.length > 0) {
    return structured;
  }
  return extractShowNotesChapters(showNotesHtmlOrText);
}

/**
 * Returns the index of the active chapter for `currentTimeSec`, or `-1` if none matches.
 */
export function findActiveChapterIndex(
  chapters: readonly PodcastChapter[],
  currentTimeSec: number,
): number {
  if (chapters.length === 0 || !Number.isFinite(currentTimeSec) || currentTimeSec < 0) {
    return -1;
  }
  const currentMs = currentTimeSec * 1000;
  let active = -1;
  for (let i = 0; i < chapters.length; i++) {
    const ch = chapters[i];
    if (ch && ch.start_ms <= currentMs) {
      active = i;
    } else {
      break;
    }
  }
  return active;
}

/**
 * Formats a chapter start timestamp in milliseconds as `M:SS` or `H:MM:SS`.
 */
export function formatChapterTimestamp(startMs: number): string {
  if (!Number.isFinite(startMs) || startMs <= 0) {
    return '0:00';
  }
  const totalSec = Math.floor(startMs / 1000);
  const h = Math.floor(totalSec / 3600);
  const m = Math.floor((totalSec % 3600) / 60);
  const s = totalSec % 60;
  if (h > 0) {
    return `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }
  return `${m}:${String(s).padStart(2, '0')}`;
}
