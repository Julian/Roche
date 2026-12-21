import type { ArticleFetchError } from '../api/types';

export interface ReaderFetchErrorNotice {
  kicker: string;
  message: string;
  isBotChallenge: boolean;
}

export function resolveReaderFetchErrorNotice(
  error: ArticleFetchError | null | undefined,
): ReaderFetchErrorNotice | null {
  if (!error || typeof error !== 'object' || typeof error.message !== 'string') return null;
  const message = error.message.trim();
  if (!message) return null;

  switch (error.kind) {
    case 'bot_challenge': {
      const provider = typeof error.provider === 'string' ? error.provider.trim() : '';
      return {
        kicker: provider
          ? `Blocked by ${provider} anti-bot challenge`
          : 'Blocked by anti-bot challenge',
        message,
        isBotChallenge: true,
      };
    }
    case 'http_status':
      return {
        kicker:
          typeof error.status === 'number' && error.status >= 100 && error.status <= 599
            ? `Could not fetch article (HTTP ${error.status})`
            : 'Could not fetch article',
        message,
        isBotChallenge: false,
      };
    case 'timeout':
      return {
        kicker: 'Timed out fetching article',
        message,
        isBotChallenge: false,
      };
    case 'unextractable':
      return {
        kicker: 'Readable text unavailable',
        message,
        isBotChallenge: false,
      };
    case 'network':
      return {
        kicker: 'Could not fetch article',
        message,
        isBotChallenge: false,
      };
    default:
      return null;
  }
}
