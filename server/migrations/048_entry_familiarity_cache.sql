-- Local-only derived consumption familiarity cache for frecency-guided ranking selection.
--
-- Excluded from peer CRDT sync and stripped from backups; lazily refreshed per kind scope
-- (`direct:<kind>` or `album`) only when relevant `consumption_log`, `entries`, or album
-- `collection_entries` rows change (never invalidated by ranking `comparisons`, RSS polling,
-- article reading/finishing for albums, podcast progress ticks, or queue edits).
--
-- Uses `WITHOUT ROWID, STRICT` so each table occupies a single clustered B-tree (no redundant
-- rowid or `sqlite_autoindex_*` B-trees), and `PRIMARY KEY (entry_kind, entry_id)` prevents
-- cross-scope stale reads if `entries.kind` changes while supporting direct PK range/point scans.

CREATE TABLE entry_familiarity_cache (
    entry_kind TEXT NOT NULL,
    entry_id TEXT NOT NULL,
    play_count INTEGER NOT NULL CHECK(play_count >= 0),
    last_consumed_ms INTEGER,
    PRIMARY KEY (entry_kind, entry_id)
) WITHOUT ROWID, STRICT;

CREATE TABLE entry_familiarity_cache_meta (
    cache_scope TEXT PRIMARY KEY,
    cache_version INTEGER NOT NULL,
    source_revision TEXT NOT NULL,
    updated_at INTEGER NOT NULL
) WITHOUT ROWID, STRICT;

-- Monotonic O(1) trigger-maintained revision counters on `sync_clock` so warm familiarity cache
-- hits validate via a single-row PK lookup (`SELECT ... FROM sync_clock WHERE id = 1`) instead
-- of scanning `consumption_log` / `entries` / `collection_entries`.
--
-- `familiarity_version` tracks non-album (`direct:<kind>`) familiarity changes;
-- `album_familiarity_version` tracks album familiarity changes (direct album logs, child song
-- logs, album/song identity or merge changes, album metadata/title edits, and album track links),
-- keeping non-music completions (e.g. finishing RSS articles, podcasts, books, movies) decoupled
-- from the expensive album completion cache.
ALTER TABLE sync_clock ADD COLUMN familiarity_version INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sync_clock ADD COLUMN album_familiarity_version INTEGER NOT NULL DEFAULT 0;

DROP TRIGGER IF EXISTS consumption_log_familiarity_ai;
CREATE TRIGGER consumption_log_familiarity_ai
AFTER INSERT ON consumption_log
WHEN new.status = 'consumed'
BEGIN
    UPDATE sync_clock
    SET familiarity_version = familiarity_version + CASE
            WHEN NOT EXISTS (SELECT 1 FROM entries WHERE id = new.entry_id AND kind = 'album')
            THEN 1 ELSE 0
        END,
        album_familiarity_version = album_familiarity_version + CASE
            WHEN EXISTS (SELECT 1 FROM entries WHERE id = new.entry_id AND kind IN ('album', 'song'))
            THEN 1 ELSE 0
        END
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS consumption_log_familiarity_ad;
CREATE TRIGGER consumption_log_familiarity_ad
AFTER DELETE ON consumption_log
WHEN old.status = 'consumed'
BEGIN
    UPDATE sync_clock
    SET familiarity_version = familiarity_version + CASE
            WHEN NOT EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id AND kind = 'album')
            THEN 1 ELSE 0
        END,
        album_familiarity_version = album_familiarity_version + CASE
            WHEN EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id AND kind IN ('album', 'song'))
            THEN 1 ELSE 0
        END
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS consumption_log_familiarity_au;
CREATE TRIGGER consumption_log_familiarity_au
AFTER UPDATE OF entry_id, ts, status ON consumption_log
WHEN (old.status = 'consumed' OR new.status = 'consumed')
  AND (old.entry_id IS NOT new.entry_id OR old.ts IS NOT new.ts OR old.status IS NOT new.status)
BEGIN
    UPDATE sync_clock
    SET familiarity_version = familiarity_version + CASE
            WHEN EXISTS (
                SELECT 1 FROM entries
                WHERE id IN (old.entry_id, new.entry_id) AND kind != 'album'
            )
            THEN 1 ELSE 0
        END,
        album_familiarity_version = album_familiarity_version + CASE
            WHEN EXISTS (
                SELECT 1 FROM entries
                WHERE id IN (old.entry_id, new.entry_id) AND kind IN ('album', 'song')
            )
            THEN 1 ELSE 0
        END
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entries_familiarity_ad;
CREATE TRIGGER entries_familiarity_ad
AFTER DELETE ON entries
WHEN old.kind = 'album'
  OR old.kind = 'song'
  OR EXISTS (
      SELECT 1 FROM entry_familiarity_cache
      WHERE entry_kind = old.kind AND entry_id = old.id
  )
BEGIN
    UPDATE sync_clock
    SET familiarity_version = familiarity_version + CASE
            WHEN old.kind != 'album' THEN 1 ELSE 0
        END,
        album_familiarity_version = album_familiarity_version + CASE
            WHEN old.kind IN ('album', 'song') THEN 1 ELSE 0
        END
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entries_familiarity_au;
CREATE TRIGGER entries_familiarity_au
AFTER UPDATE OF id, kind, merged_into_id ON entries
WHEN old.id IS NOT new.id
  OR old.kind IS NOT new.kind
  OR old.merged_into_id IS NOT new.merged_into_id
BEGIN
    UPDATE sync_clock
    SET familiarity_version = familiarity_version + CASE
            WHEN old.kind != 'album' OR new.kind != 'album' THEN 1 ELSE 0
        END,
        album_familiarity_version = album_familiarity_version + CASE
            WHEN old.kind IN ('album', 'song') OR new.kind IN ('album', 'song') THEN 1 ELSE 0
        END
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entries_album_meta_familiarity_au;
CREATE TRIGGER entries_album_meta_familiarity_au
AFTER UPDATE OF title, metadata_json ON entries
WHEN (old.kind = 'album' OR new.kind = 'album')
  AND (old.title IS NOT new.title OR old.metadata_json IS NOT new.metadata_json)
BEGIN
    UPDATE sync_clock
    SET album_familiarity_version = album_familiarity_version + 1
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_entries_album_familiarity_ai;
CREATE TRIGGER collection_entries_album_familiarity_ai
AFTER INSERT ON collection_entries
WHEN EXISTS (SELECT 1 FROM entries WHERE id = new.collection_id AND kind = 'album')
BEGIN
    UPDATE sync_clock
    SET album_familiarity_version = album_familiarity_version + 1
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_entries_album_familiarity_ad;
CREATE TRIGGER collection_entries_album_familiarity_ad
AFTER DELETE ON collection_entries
WHEN EXISTS (SELECT 1 FROM entries WHERE id = old.collection_id AND kind = 'album')
BEGIN
    UPDATE sync_clock
    SET album_familiarity_version = album_familiarity_version + 1
    WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_entries_album_familiarity_au;
CREATE TRIGGER collection_entries_album_familiarity_au
AFTER UPDATE OF collection_id, entry_id ON collection_entries
WHEN (old.collection_id IS NOT new.collection_id OR old.entry_id IS NOT new.entry_id)
  AND (
      EXISTS (SELECT 1 FROM entries WHERE id = old.collection_id AND kind = 'album')
      OR EXISTS (SELECT 1 FROM entries WHERE id = new.collection_id AND kind = 'album')
  )
BEGIN
    UPDATE sync_clock
    SET album_familiarity_version = album_familiarity_version + 1
    WHERE id = 1;
END;
