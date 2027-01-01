-- no-transaction
-- 047_epub_support.sql
--
-- Widens `entry_content.content_type` and `entry_media.media_type` CHECK constraints to accept
-- `'epub'`, rebuilding both STRICT tables while preserving all columns, indexes, FTS triggers,
-- decoupled sync_seq triggers, and read-cache invalidation triggers.

PRAGMA foreign_keys = OFF;
BEGIN IMMEDIATE;

-- 1. Rebuild `entry_content` with `'epub'` in `content_type`.
DROP TRIGGER IF EXISTS entry_content_sync_seq_ai;
DROP TRIGGER IF EXISTS entry_content_sync_seq_au;
DROP TRIGGER IF EXISTS entry_content_sync_seq_ad;
DROP TRIGGER IF EXISTS entry_content_fts_ai;
DROP TRIGGER IF EXISTS entry_content_fts_au;
DROP TRIGGER IF EXISTS entry_content_fts_ad;
DROP TRIGGER IF EXISTS entry_content_pk_read_cache_au;

CREATE TABLE entry_content_new (
    entry_id TEXT PRIMARY KEY REFERENCES entries(id) ON DELETE CASCADE,
    content_html TEXT,
    content_type TEXT NOT NULL DEFAULT 'article' CHECK (content_type IN ('article', 'video', 'paper', 'audio', 'pdf', 'epub')),
    content_html_zstd BLOB,
    content_html_bytes INTEGER NOT NULL DEFAULT 0 CHECK (content_html_bytes >= 0)
) STRICT;

INSERT INTO entry_content_new (entry_id, content_html, content_type, content_html_zstd, content_html_bytes)
SELECT entry_id, content_html, content_type, content_html_zstd, content_html_bytes
FROM entry_content
WHERE entry_id IN (SELECT id FROM entries);

DROP TABLE entry_content;
ALTER TABLE entry_content_new RENAME TO entry_content;

CREATE TRIGGER entry_content_sync_seq_ai AFTER INSERT ON entry_content
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

CREATE TRIGGER entry_content_sync_seq_au
AFTER UPDATE OF content_html, content_html_zstd, content_type ON entry_content
WHEN old.content_html IS NOT new.content_html
  OR old.content_html_zstd IS NOT new.content_html_zstd
  OR old.content_type IS NOT new.content_type
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

CREATE TRIGGER entry_content_sync_seq_ad AFTER DELETE ON entry_content
WHEN EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id)
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = old.entry_id;
END;

CREATE TRIGGER entry_content_fts_ai
AFTER INSERT ON entry_content
WHEN ((new.content_html IS NOT NULL AND new.content_html != '') OR new.content_html_zstd IS NOT NULL)
  AND EXISTS (SELECT 1 FROM entries WHERE id = new.entry_id AND merged_into_id IS NULL)
BEGIN
    INSERT INTO fts_pending (entry_id) VALUES (new.entry_id) ON CONFLICT(entry_id) DO NOTHING;
END;

CREATE TRIGGER entry_content_fts_au
AFTER UPDATE OF content_html, content_html_zstd ON entry_content
WHEN (old.content_html IS NOT new.content_html OR old.content_html_zstd IS NOT new.content_html_zstd)
  AND EXISTS (SELECT 1 FROM entries WHERE id = new.entry_id AND merged_into_id IS NULL)
BEGIN
    INSERT INTO fts_pending (entry_id) VALUES (new.entry_id) ON CONFLICT(entry_id) DO NOTHING;
END;

CREATE TRIGGER entry_content_fts_ad
AFTER DELETE ON entry_content
WHEN ((old.content_html IS NOT NULL AND old.content_html != '') OR old.content_html_zstd IS NOT NULL)
  AND EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id AND merged_into_id IS NULL)
BEGIN
    INSERT INTO fts_pending (entry_id) VALUES (old.entry_id) ON CONFLICT(entry_id) DO NOTHING;
END;

CREATE TRIGGER entry_content_pk_read_cache_au
AFTER UPDATE OF entry_id ON entry_content
WHEN old.entry_id IS NOT new.entry_id
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

-- 2. Rebuild `entry_media` with `'epub'` in `media_type`.
-- `entries_fts_ad` references `entry_media`, so drop and recreate it across the table swap so
-- SQLite's `ALTER TABLE ... RENAME` trigger validation succeeds cleanly.
DROP TRIGGER IF EXISTS entries_fts_ad;
DROP TRIGGER IF EXISTS entry_media_sync_seq_ai;
DROP TRIGGER IF EXISTS entry_media_sync_seq_au;
DROP TRIGGER IF EXISTS entry_media_sync_seq_ad;

CREATE TABLE entry_media_new (
    id TEXT PRIMARY KEY,
    entry_id TEXT NOT NULL,
    media_type TEXT NOT NULL CHECK (media_type IN ('video', 'audio', 'pdf', 'epub', 'thumbnail')),
    remote_url TEXT,
    local_path TEXT,
    file_size INTEGER CHECK (file_size IS NULL OR file_size >= 0),
    duration INTEGER CHECK (duration IS NULL OR duration >= 0),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now'))
) STRICT;

INSERT INTO entry_media_new (id, entry_id, media_type, remote_url, local_path, file_size, duration, created_at)
SELECT id, entry_id, media_type, remote_url, local_path, file_size, duration, created_at
FROM entry_media;

DROP TABLE entry_media;
ALTER TABLE entry_media_new RENAME TO entry_media;

CREATE INDEX idx_entry_media_local_path ON entry_media(entry_id) WHERE local_path IS NOT NULL;
CREATE INDEX idx_entry_media_sync_covering
    ON entry_media(entry_id ASC, created_at DESC, id, media_type, remote_url, duration, local_path);

CREATE TRIGGER entries_fts_ad AFTER DELETE ON entries
BEGIN
    DELETE FROM entries_fts WHERE rowid = old.rowid;
    DELETE FROM fts_pending WHERE entry_id = old.id;
    DELETE FROM entry_media WHERE entry_id = old.id AND local_path IS NULL;
END;

CREATE TRIGGER entry_media_sync_seq_ai AFTER INSERT ON entry_media
WHEN (new.local_path IS NULL OR new.remote_url IS NOT NULL OR new.duration IS NOT NULL)
  AND EXISTS (SELECT 1 FROM entries WHERE id = new.entry_id)
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

CREATE TRIGGER entry_media_sync_seq_au
AFTER UPDATE OF entry_id, remote_url, duration, local_path, media_type ON entry_media
WHEN (
    (
        old.entry_id IS NOT new.entry_id
        AND (
            old.remote_url IS NOT NULL
            OR new.remote_url IS NOT NULL
            OR old.duration IS NOT NULL
            OR new.duration IS NOT NULL
        )
    )
    OR (
        (
            old.local_path IS NULL
            OR new.local_path IS NULL
            OR old.remote_url IS NOT NULL
            OR new.remote_url IS NOT NULL
            OR old.duration IS NOT NULL
            OR new.duration IS NOT NULL
        )
        AND (
            old.remote_url IS NOT new.remote_url
            OR old.duration IS NOT new.duration
            OR old.media_type IS NOT new.media_type
        )
    )
)
  AND (
      EXISTS (SELECT 1 FROM entries WHERE id = new.entry_id)
      OR EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id)
  )
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id IN (new.entry_id, old.entry_id);
END;

CREATE TRIGGER entry_media_sync_seq_ad AFTER DELETE ON entry_media
WHEN (old.local_path IS NULL OR old.remote_url IS NOT NULL OR old.duration IS NOT NULL)
  AND EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id)
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = old.entry_id;
END;

COMMIT;
PRAGMA foreign_keys = ON;
