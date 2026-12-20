import { READER_AUTO_READ_THRESHOLD } from '../api/types';

export function formatDuration(totalSeconds: number | null | undefined): string | null {
  if (
    totalSeconds === null ||
    totalSeconds === undefined ||
    !Number.isFinite(totalSeconds) ||
    totalSeconds <= 0
  ) {
    return null;
  }
  const s = Math.floor(totalSeconds);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (h > 0) {
    return `${h}h ${m}m`;
  }
  return `${Math.max(1, m)}m`;
}

/** Computes remaining playback seconds for an item given total duration and progress fraction. */
export function computeRemainingSeconds(
  durationSeconds: number | null | undefined,
  readProgress: number | null | undefined,
  isFinished = false,
): number {
  if (
    isFinished ||
    durationSeconds === null ||
    durationSeconds === undefined ||
    !Number.isFinite(durationSeconds) ||
    durationSeconds <= 0
  ) {
    return 0;
  }
  const frac =
    readProgress !== null && readProgress !== undefined && Number.isFinite(readProgress)
      ? Math.max(0, Math.min(1, readProgress))
      : 0;
  if (frac >= READER_AUTO_READ_THRESHOLD) {
    return 0;
  }
  return Math.max(0, Math.round(durationSeconds * (1 - frac)));
}

/** Formats remaining listening time (e.g. `1h 24m left`, `42m left`, `< 1m left`). */
export function formatRemainingListeningTime(
  totalSeconds: number | null | undefined,
): string | null {
  if (
    totalSeconds === null ||
    totalSeconds === undefined ||
    !Number.isFinite(totalSeconds) ||
    totalSeconds <= 0
  ) {
    return null;
  }
  if (totalSeconds < 60) {
    return '< 1m left';
  }
  const formatted = formatDuration(totalSeconds);
  return formatted ? `${formatted} left` : null;
}

export function formatClockDuration(totalSeconds: number | null | undefined): string | null {
  if (
    totalSeconds === null ||
    totalSeconds === undefined ||
    !Number.isFinite(totalSeconds) ||
    totalSeconds <= 0
  ) {
    return null;
  }
  const s = Math.floor(totalSeconds);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  if (h > 0) {
    return `${h}:${String(m).padStart(2, '0')}:${String(sec).padStart(2, '0')}`;
  }
  return `${m}:${String(sec).padStart(2, '0')}`;
}

export function formatTrackDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms <= 0) return '';
  const totalSecs = Math.round(ms / 1000);
  const m = Math.floor(totalSecs / 60);
  const s = totalSecs % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

export function formatAlbumTotalDuration(totalMs: number): string | null {
  if (!Number.isFinite(totalMs) || totalMs <= 0) return null;
  const totalMin = Math.round(totalMs / 60_000);
  if (totalMin >= 60) {
    const h = Math.floor(totalMin / 60);
    const m = totalMin % 60;
    return `${h}h ${m}m`;
  }
  return `${Math.max(1, totalMin)} min`;
}

const DATE_ONLY_RE = /^(\d{4})-(\d{2})-(\d{2})$/;

/**
 * Parses an ISO date or timestamp for local-timezone display.
 * Date-only strings (`YYYY-MM-DD`) are interpreted as local midnight so calendar dates
 * never shift backward by a day in negative UTC offsets.
 */
export function parseDisplayDate(iso: string | null | undefined): Date | null {
  if (!iso) return null;
  const trimmed = iso.trim();
  if (!trimmed) return null;
  const dateOnly = trimmed.match(DATE_ONLY_RE);
  if (dateOnly) {
    const year = Number(dateOnly[1]);
    const month = Number(dateOnly[2]);
    const day = Number(dateOnly[3]);
    const local = new Date(year, month - 1, day);
    if (
      local.getFullYear() !== year ||
      local.getMonth() !== month - 1 ||
      local.getDate() !== day
    ) {
      return null;
    }
    return local;
  }
  const d = new Date(trimmed);
  return Number.isNaN(d.getTime()) ? null : d;
}

const SHORT_DATE_FMT = new Intl.DateTimeFormat('en-US', {
  month: 'short',
  day: 'numeric',
  year: 'numeric',
});
const MONTH_DAY_FMT = new Intl.DateTimeFormat('en-US', {
  month: 'short',
  day: 'numeric',
});
const MONTH_YEAR_FMT = new Intl.DateTimeFormat('en-US', {
  month: 'long',
  year: 'numeric',
});
const WEEKDAY_FMT = new Intl.DateTimeFormat('en-US', {
  weekday: 'long',
});
const RELATIVE_TIME_FMT = new Intl.RelativeTimeFormat('en-US', {
  style: 'narrow',
  numeric: 'always',
});

export function formatShortDate(iso: string | null | undefined): string {
  const d = parseDisplayDate(iso);
  return d ? SHORT_DATE_FMT.format(d) : '';
}

export function formatMonthDay(iso: string | null | undefined): string {
  const d = parseDisplayDate(iso);
  return d ? MONTH_DAY_FMT.format(d) : '';
}

export function formatMonthYear(iso: string): string {
  const d = parseDisplayDate(iso);
  return d ? MONTH_YEAR_FMT.format(d) : 'Undated';
}

export function formatIsoDateInput(iso: string | null | undefined): string {
  const d = parseDisplayDate(iso);
  if (!d) return '';
  const y = String(d.getFullYear()).padStart(4, '0');
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
}

export function formatDayGroupHeading(iso: string | null | undefined, now = new Date()): string {
  const d = parseDisplayDate(iso);
  if (!d) return 'Earlier';
  const todayLocal = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate());
  const itemLocal = Date.UTC(d.getFullYear(), d.getMonth(), d.getDate());
  const diffDays = Math.round((todayLocal - itemLocal) / 86_400_000);
  if (diffDays === 0) {
    return `Today · ${MONTH_DAY_FMT.format(d)}`;
  }
  if (diffDays === 1) {
    return `Yesterday · ${MONTH_DAY_FMT.format(d)}`;
  }
  if (diffDays > 1 && diffDays < 7) {
    return `${WEEKDAY_FMT.format(d)} · ${MONTH_DAY_FMT.format(d)}`;
  }
  return SHORT_DATE_FMT.format(d);
}

export function formatRelativeAge(iso: string | null | undefined, now = Date.now()): string {
  const d = parseDisplayDate(iso);
  if (!d) return '';
  const ts = d.getTime();
  const diffSec = Math.max(0, Math.floor((now - ts) / 1000));
  if (diffSec < 60) return 'just now';
  const mins = Math.floor(diffSec / 60);
  if (mins < 60) return RELATIVE_TIME_FMT.format(-mins, 'minute');
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return RELATIVE_TIME_FMT.format(-hrs, 'hour');
  const days = Math.floor(hrs / 24);
  if (days < 30) return RELATIVE_TIME_FMT.format(-days, 'day');
  return SHORT_DATE_FMT.format(d);
}
