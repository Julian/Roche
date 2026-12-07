-- Local-only derived cache of solved EP connected-component scores (excluded from peer sync)
-- so server restarts do not incur cold EP recomputation on large ranked collections.
CREATE TABLE IF NOT EXISTS ep_component_cache (
    digest BLOB PRIMARY KEY NOT NULL CHECK(length(digest) = 32),
    item_count INTEGER NOT NULL CHECK(item_count > 0),
    scores_blob BLOB NOT NULL,
    updated_at INTEGER NOT NULL
) STRICT;

CREATE INDEX IF NOT EXISTS idx_ep_component_cache_updated_at
    ON ep_component_cache(updated_at ASC, digest DESC);

-- Covering partial index for non-ASCII artist lookups so mixed-kind views (e.g. Starred) never
-- scan all artists or visit the base table to read titles.
CREATE INDEX IF NOT EXISTS idx_entries_non_ascii_artists
    ON entries(updated_at DESC, id, title)
    WHERE kind = 'artist' AND merged_into_id IS NULL AND title GLOB '*[^ -~]*';
