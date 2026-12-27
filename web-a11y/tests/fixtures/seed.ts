import { expect } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import { runServerCli } from './serverHarness';

export function seedFixtures(serverBin: string, dataDir: string): void {
  const batchPayload = {
    entries: [
      {
        ref_key: 'e1',
        kind: 'book',
        title: 'The Design of Everyday Things',
        creators: ['Don Norman'],
        release_year: 1988,
      },
      {
        ref_key: 'e2',
        kind: 'book',
        title: 'Inclusive Components',
        creators: ['Heydon Pickering'],
        release_year: 2019,
      },
      {
        ref_key: 'e3',
        kind: 'book',
        title: 'The Elements of Typographic Style',
        creators: ['Robert Bringhurst'],
        release_year: 1992,
      },
      {
        ref_key: 'e4',
        kind: 'book',
        title: 'Grid Systems in Graphic Design',
        creators: ['Josef Müller-Brockmann'],
        release_year: 1981,
      },
      {
        ref_key: 'e5',
        kind: 'album',
        title: 'Kind of Blue',
        creators: ['Miles Davis'],
        release_year: 1959,
      },
      {
        ref_key: 'e6',
        kind: 'movie',
        title: 'Stalker',
        creators: ['Andrei Tarkovsky'],
        release_year: 1979,
      },
      {
        ref_key: 'e7',
        kind: 'book',
        title: 'Thinking with Type',
        creators: ['Ellen Lupton'],
        release_year: 2004,
      },
      {
        ref_key: 'e8',
        kind: 'book',
        title: 'Envisioning Information',
        creators: ['Edward Tufte'],
        release_year: 1990,
      },
    ],
    collections: [
      {
        ref_key: 'classics',
        title: 'Design Classics',
        slug: 'design-classics',
        role: 'list',
        summary: 'Foundational texts on usability, typography, and systems.',
        members: [
          { entry_ref: 'e1' },
          { entry_ref: 'e2' },
          { entry_ref: 'e3' },
          { entry_ref: 'e4' },
          { entry_ref: 'e7' },
          { entry_ref: 'e8' },
        ],
      },
      {
        ref_key: 'want-books',
        title: 'Want to Read (Books)',
        slug: 'want:book',
        role: 'want',
        members: [{ entry_ref: 'e3' }, { entry_ref: 'e4' }],
      },
    ],
    logs: [
      {
        entry_ref: 'e1',
        status: 'consumed',
        notes: 'Essential mental models for affordances and signifiers.',
        ts: '2026-09-14T18:00:00Z',
      },
      {
        entry_ref: 'e2',
        status: 'consumed',
        notes: 'Practical ARIA patterns and semantic HTML.',
        ts: '2026-10-02T19:30:00Z',
      },
      {
        entry_ref: 'e7',
        status: 'consumed',
        notes: 'Clear visual guide to letterforms, grids, and hierarchy.',
        ts: '2026-10-05T14:00:00Z',
      },
      {
        entry_ref: 'e8',
        status: 'consumed',
        notes: 'Dense analytical design principles for information displays.',
        ts: '2026-10-09T16:15:00Z',
      },
      {
        entry_ref: 'e5',
        status: 'started',
        notes: 'Evening listening session.',
        ts: '2026-10-18T21:00:00Z',
      },
      {
        entry_ref: 'e6',
        status: 'abandoned',
        notes: 'Saving for a quieter weekend.',
        ts: '2026-08-22T20:00:00Z',
      },
    ],
    comparisons: [
      {
        scope_collection_id: 'classics',
        ordering: [['e1'], ['e2'], ['e3'], ['e4']],
        ts: '2026-10-03T12:00:00Z',
      },
    ],
    generators: [
      {
        collection_ref: 'classics',
        enabled: true,
        current_entry_ref: 'e3',
        drawn_at: '2026-10-20T09:00:00Z',
      },
    ],
  };

  runServerCli(serverBin, ['--data-dir', dataDir, 'catalog', 'apply', '-'], dataDir, {
    input: JSON.stringify(batchPayload),
  });

  const opmlPath = path.join(dataDir, 'seed.opml');
  fs.writeFileSync(
    opmlPath,
    `<?xml version="1.0" encoding="UTF-8"?>
<opml version="2.0">
  <head><title>Roche Seed Feeds</title></head>
  <body>
    <outline text="Editorial Essays" title="Editorial Essays" type="rss" xmlUrl="https://editorial.example/rss.xml" htmlUrl="https://editorial.example"/>
    <outline text="Design Talks" title="Design Talks" type="rss" xmlUrl="https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890" htmlUrl="https://www.youtube.com/channel/UC1234567890"/>
  </body>
</opml>`,
    'utf8'
  );

  runServerCli(serverBin, ['--data-dir', dataDir, 'import', opmlPath], dataDir);
}

export async function pairSyncToken(
  serverBin: string,
  dataDir: string,
  baseUrl: string,
  deviceName: string
): Promise<string> {
  const apiPairCode = runServerCli(serverBin, ['--data-dir', dataDir, 'pair'], dataDir).trim();
  const pairRes = await fetch(`${baseUrl}/auth/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ device_name: deviceName, pairing_code: apiPairCode }),
  });
  expect(pairRes.status).toBe(200);
  const { token } = (await pairRes.json()) as { token: string };
  return token;
}

export async function pushPeerSync<T = Record<string, unknown>>(
  baseUrl: string,
  token: string,
  payload: {
    peer_id: string;
    since_seq?: number;
    entries?: unknown[];
    collection_entries?: unknown[];
    consumption_log?: unknown[];
    boards?: unknown[];
  }
): Promise<T> {
  const res = await fetch(`${baseUrl}/api/v1/sync/peer`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${token}`,
    },
    body: JSON.stringify({
      since_seq: 0,
      ...payload,
    }),
  });
  expect(res.status).toBe(200);
  return (await res.json()) as T;
}

export const PNG_1X1 = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8b8AAAAASUVORK5CYII=',
  'base64'
);

export function makeFeedSyncEntry(opts: {
  id: string;
  kind: 'publication' | 'podcast' | 'channel';
  sourceType: 'rss' | 'podcast' | 'youtube' | 'arxiv';
  title: string;
  url: string;
  createdAt: string;
  hlc: string;
  pollInterval?: number;
  isActive?: boolean;
}): Record<string, unknown> {
  return {
    id: opts.id,
    kind: opts.kind,
    title: opts.title,
    url: opts.url,
    created_at: opts.createdAt,
    updated_at: opts.createdAt,
    hlc: opts.hlc,
    collection_spec: { role: 'feed' },
    feed_source: {
      feed_url: opts.url,
      source_type: opts.sourceType,
      feed_title: opts.title,
      poll_interval: opts.pollInterval ?? 60,
      is_active: opts.isActive ?? true,
      hlc: opts.hlc,
    },
  };
}

export function makeArticleSyncEntry(opts: {
  id: string;
  title: string;
  url: string;
  summary: string;
  contentHtml: string;
  createdAt: string;
  hlc: string;
  publishedAt?: string;
  inboxState?: 'unread' | 'dismissed';
  progress?: number;
}) {
  return {
    id: opts.id,
    kind: 'article' as const,
    title: opts.title,
    url: opts.url,
    summary: opts.summary,
    ...(opts.publishedAt !== undefined ? { published_at: opts.publishedAt } : {}),
    created_at: opts.createdAt,
    updated_at: opts.createdAt,
    hlc: opts.hlc,
    content: {
      content_type: 'article' as const,
      content_html: opts.contentHtml,
    },
    state: {
      inbox_state: opts.inboxState ?? 'unread',
      progress: opts.progress ?? 0.0,
      interaction_updated_at: opts.createdAt,
      hlc: opts.hlc,
    },
  };
}
