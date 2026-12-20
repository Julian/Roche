// Thin barrel re-exporting Rust-generated wire types (`./types.generated.ts`)
// alongside frontend-only collection identifier constants.

export * from './types.generated';

export const WANT_TO_READ_COLLECTION_ID = '2ef71101-a716-5331-9515-cb7b5ce8b3c3';
export const WANT_TO_READ_SLUG = 'want:read';
export const WANT_TO_WATCH_VIDEOS_SLUG = 'want:videos';

/** Shared progress thresholds matching `core/src/domain.rs`. */
export const IN_PROGRESS_MIN_PROGRESS = 0.03;
export const READER_AUTO_READ_THRESHOLD = 0.98;
