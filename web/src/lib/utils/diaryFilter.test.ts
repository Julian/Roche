import { describe, expect, it } from 'vitest';
import type { CatalogEntry, ConsumptionLogView } from '../api/types';
import { filterDiaryLogs } from './diaryFilter';

function makeLog(
  id: string,
  entryOverrides: Partial<CatalogEntry>,
  notes: string | null = null,
): ConsumptionLogView {
  return {
    id: `log-${id}`,
    ts: '2026-10-10T12:00:00Z',
    status: 'consumed',
    notes,
    created_at: '2026-10-10T12:00:00Z',
    entry: {
      id,
      kind: 'article',
      title: `Entry ${id}`,
      creators: [],
      url: null,
      published_at: null,
      release_year: null,
      summary: null,
      thumbnail_url: null,
      metadata: {},
      identifiers: [],
      merged_into_id: null,
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
      ...entryOverrides,
    },
  };
}

describe('filterDiaryLogs', () => {
  const logs = [
    makeLog(
      'a1',
      {
        kind: 'article',
        title: 'Error Correction <i>H<sub>2</sub>O</i> Milestones',
        creators: ['Alice Chen'],
      },
      'Great overview of surface codes.',
    ),
    makeLog(
      'b1',
      {
        kind: 'book',
        title: 'Grid Systems in Graphic Design',
        creators: ['Josef Müller-Brockmann'],
      },
      'Café typography and Swiss grids.',
    ),
  ];

  const feedTitles = {
    a1: 'CAFÉ Quantum Digest',
  };

  it('returns all logs when query is empty or whitespace and none for punctuation-only queries', () => {
    expect(filterDiaryLogs(logs, '', undefined, undefined, feedTitles)).toHaveLength(2);
    expect(filterDiaryLogs(logs, '   ', undefined, undefined, feedTitles)).toHaveLength(2);
    expect(filterDiaryLogs(logs, '---', undefined, undefined, feedTitles)).toHaveLength(0);
  });

  it('matches by entry_feed_titles with diacritic folding alone and combined with title tokens', () => {
    expect(
      filterDiaryLogs(logs, 'cafe quantum', undefined, undefined, feedTitles).map(
        (l) => l.entry.id,
      ),
    ).toEqual(['a1']);
    expect(
      filterDiaryLogs(logs, 'quantum milestones', undefined, undefined, feedTitles).map(
        (l) => l.entry.id,
      ),
    ).toEqual(['a1']);
    expect(
      filterDiaryLogs(logs, 'quantum muller', undefined, undefined, feedTitles),
    ).toHaveLength(0);
    // Works cleanly when entryFeedTitles is omitted
    expect(filterDiaryLogs(logs, 'quantum digest')).toHaveLength(0);
    expect(filterDiaryLogs(logs, 'muller cafe').map((l) => l.entry.id)).toEqual(['b1']);
  });

  it('still matches titlePlain, DeArrow display titles, creators, and notes', () => {
    const titlePlain = { a1: 'Error Correction H2O Milestones' };
    expect(
      filterDiaryLogs(logs, 'h2o surface', titlePlain, undefined, feedTitles).map(
        (l) => l.entry.id,
      ),
    ).toEqual(['a1']);
    expect(
      filterDiaryLogs(
        logs,
        'clean quantum',
        titlePlain,
        (_url, title) => (title.includes('Error') ? 'Clean Quantum Title' : title),
        feedTitles,
      ).map((l) => l.entry.id),
    ).toEqual(['a1']);
    expect(
      filterDiaryLogs(logs, 'josef muller-brockmann', titlePlain, undefined, feedTitles).map(
        (l) => l.entry.id,
      ),
    ).toEqual(['b1']);
  });
});
