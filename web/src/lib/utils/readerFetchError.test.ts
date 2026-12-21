import { describe, expect, it } from 'vitest';
import { resolveReaderFetchErrorNotice } from './readerFetchError';

describe('resolveReaderFetchErrorNotice', () => {
  it('returns null for absent or blank fetch errors', () => {
    expect(resolveReaderFetchErrorNotice(null)).toBeNull();
    expect(resolveReaderFetchErrorNotice(undefined)).toBeNull();
    expect(
      resolveReaderFetchErrorNotice({
        kind: 'http_status',
        message: '   ',
        status: 403,
      }),
    ).toBeNull();
  });

  it('formats Cloudflare bot challenge errors with provider kicker', () => {
    const notice = resolveReaderFetchErrorNotice({
      kind: 'bot_challenge',
      message: 'Blocked by Cloudflare anti-bot challenge. Open in browser or subscribe via RSS.',
      status: 403,
      provider: 'Cloudflare',
      at: '2026-12-21T07:30:00Z',
    });
    expect(notice).toEqual({
      kicker: 'Blocked by Cloudflare anti-bot challenge',
      message: 'Blocked by Cloudflare anti-bot challenge. Open in browser or subscribe via RSS.',
      isBotChallenge: true,
    });
  });

  it('formats HTTP status, timeout, unextractable, and network errors cleanly', () => {
    expect(
      resolveReaderFetchErrorNotice({
        kind: 'http_status',
        message: 'Upstream server returned HTTP 403',
        status: 403,
      })?.kicker,
    ).toBe('Could not fetch article (HTTP 403)');

    expect(
      resolveReaderFetchErrorNotice({
        kind: 'timeout',
        message: 'Timed out fetching original article',
      })?.kicker,
    ).toBe('Timed out fetching article');

    expect(
      resolveReaderFetchErrorNotice({
        kind: 'unextractable',
        message: 'Could not extract readable article content from the original page',
      })?.kicker,
    ).toBe('Readable text unavailable');

    expect(
      resolveReaderFetchErrorNotice({
        kind: 'network',
        message: 'Unable to connect to upstream host',
      })?.kicker,
    ).toBe('Could not fetch article');
  });

  it('safely returns null for malformed or unknown runtime payloads without throwing', () => {
    expect(resolveReaderFetchErrorNotice({} as never)).toBeNull();
    expect(resolveReaderFetchErrorNotice({ kind: 'bot_challenge' } as never)).toBeNull();
    expect(
      resolveReaderFetchErrorNotice({ kind: 'bot_challenge', message: 42 } as never),
    ).toBeNull();
    expect(
      resolveReaderFetchErrorNotice({ kind: 'unknown_future_kind', message: 'oops' } as never),
    ).toBeNull();
  });
});
