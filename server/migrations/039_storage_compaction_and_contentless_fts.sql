-- no-transaction
-- 039_storage_compaction_and_contentless_fts.sql
--
-- Storage, FTS5, and index compaction:
-- 1. Convert `entries_fts` to a contentless FTS5 table (`content='', contentless_delete=1`),
--    eliminating the full duplicate copy of all text/HTML in `entries_fts_content` and queueing
--    mutations through `fts_pending` so Rust strips HTML tags via `HtmlSanitizer::plain_text`
--    before indexing.
-- 2. Add `content_html_zstd BLOB` + `content_html_bytes INTEGER` on `entry_content` so HTML
--    bodies can be stored zstd-compressed while preserving O(1) SQL byte-length checks.
-- 3. Rebuild `entry_identifiers`, `collection_entries`, and `entry_state` as
--    `WITHOUT ROWID, STRICT` to eliminate redundant `sqlite_autoindex_*` PK B-trees, and drop
--    redundant/low-value indexes (`idx_collection_entries_pos`, `idx_entries_kind`,
--    `idx_entries_url`, `idx_entry_media_entry_id`, `idx_consumption_log_entry_status`).
-- 4. Convert `idx_consumption_log_status_ts_iso` to a sparse partial index
--    (`WHERE status != 'consumed'`), fold `status` into `idx_consumption_log_entry_ts_iso`,
--    and make `idx_entry_media_sync_covering` unconditional (+ `local_path`) so it covers all
--    `entry_media` lookups cleanly.
-- 5. Stop `board_item_states_sync_seq_au` from bumping `sync_seq` on `last_seen_in_snapshot_at`-only
--    poll touches.

PRAGMA foreign_keys = OFF;
BEGIN IMMEDIATE;

-- 1. `entry_content`: add zstd BLOB column and uncompressed UTF-8 byte-length cache, plus
--    one-shot startup storage-upgrade marker on `sync_clock`.
ALTER TABLE sync_clock ADD COLUMN storage_upgrade_version INTEGER NOT NULL DEFAULT 0;
ALTER TABLE entry_content ADD COLUMN content_html_zstd BLOB;
ALTER TABLE entry_content ADD COLUMN content_html_bytes INTEGER NOT NULL DEFAULT 0 CHECK (content_html_bytes >= 0);

UPDATE entry_content
SET content_html_bytes = OCTET_LENGTH(content_html)
WHERE content_html IS NOT NULL AND content_html != '';

DROP TRIGGER IF EXISTS entry_content_sync_seq_au;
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

-- 2. Replace contentful `entries_fts` with contentless `content='', contentless_delete=1`
--    and trigger-fed `fts_pending` dirty queue (flushed atomically in `WriteTx::commit()` and
--    on startup in `verify_and_heal_fts_index_with_lock`).
DROP TRIGGER IF EXISTS entries_fts_ai;
DROP TRIGGER IF EXISTS entries_fts_au;
DROP TRIGGER IF EXISTS entries_fts_au_merge;
DROP TRIGGER IF EXISTS entries_fts_ad;
DROP TRIGGER IF EXISTS entry_content_fts_ai;
DROP TRIGGER IF EXISTS entry_content_fts_au;
DROP TRIGGER IF EXISTS entry_content_fts_ad;

DROP TABLE IF EXISTS entries_fts;
CREATE VIRTUAL TABLE entries_fts USING fts5(
    title,
    creators,
    summary,
    content_html,
    content='',
    contentless_delete=1,
    tokenize='porter unicode61 remove_diacritics 2'
);

CREATE TABLE IF NOT EXISTS fts_pending (
    entry_id TEXT PRIMARY KEY
) WITHOUT ROWID, STRICT;

INSERT OR IGNORE INTO fts_pending (entry_id)
SELECT id FROM entries WHERE merged_into_id IS NULL;

CREATE TRIGGER entries_fts_ai AFTER INSERT ON entries
WHEN new.merged_into_id IS NULL
BEGIN
    INSERT INTO fts_pending (entry_id) VALUES (new.id) ON CONFLICT(entry_id) DO NOTHING;
END;

CREATE TRIGGER entries_fts_au_merge
AFTER UPDATE OF merged_into_id ON entries
WHEN old.merged_into_id IS NULL AND new.merged_into_id IS NOT NULL
BEGIN
    DELETE FROM entries_fts WHERE rowid = old.rowid;
    DELETE FROM fts_pending WHERE entry_id = old.id;
END;

CREATE TRIGGER entries_fts_au
AFTER UPDATE OF title, creators_json, summary, merged_into_id ON entries
WHEN new.merged_into_id IS NULL
  AND (
      old.title IS NOT new.title
      OR old.creators_json IS NOT new.creators_json
      OR old.summary IS NOT new.summary
      OR old.merged_into_id IS NOT NULL
  )
BEGIN
    INSERT INTO fts_pending (entry_id) VALUES (new.id) ON CONFLICT(entry_id) DO NOTHING;
END;

CREATE TRIGGER entries_fts_ad AFTER DELETE ON entries
BEGIN
    DELETE FROM entries_fts WHERE rowid = old.rowid;
    DELETE FROM fts_pending WHERE entry_id = old.id;
    DELETE FROM entry_media WHERE entry_id = old.id AND local_path IS NULL;
END;

-- NOTE: Writers updating `entry_content` MUST use `ON CONFLICT(entry_id) DO UPDATE`
-- (never `INSERT OR REPLACE`, which deletes and re-inserts without firing `AFTER DELETE`
-- triggers under default `recursive_triggers = OFF`).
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

-- 3. Rebuild `entry_identifiers` as `WITHOUT ROWID, STRICT`.
CREATE TABLE entry_identifiers_new (
    scheme TEXT NOT NULL,
    value TEXT NOT NULL,
    entry_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    PRIMARY KEY (scheme, value)
) WITHOUT ROWID, STRICT;

INSERT INTO entry_identifiers_new (scheme, value, entry_id)
SELECT scheme, value, entry_id FROM entry_identifiers;

DROP TABLE entry_identifiers;
ALTER TABLE entry_identifiers_new RENAME TO entry_identifiers;

CREATE INDEX idx_entry_identifiers_entry_covering
    ON entry_identifiers(entry_id, scheme, value);

CREATE TRIGGER entry_identifiers_sync_seq_ai AFTER INSERT ON entry_identifiers
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

CREATE TRIGGER entry_identifiers_sync_seq_au
AFTER UPDATE OF scheme, value, entry_id ON entry_identifiers
WHEN old.scheme IS NOT new.scheme OR old.value IS NOT new.value OR old.entry_id IS NOT new.entry_id
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id IN (old.entry_id, new.entry_id);
END;

CREATE TRIGGER entry_identifiers_sync_seq_ad AFTER DELETE ON entry_identifiers
WHEN EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id)
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = old.entry_id;
END;

-- 4. Rebuild `collection_entries` as `WITHOUT ROWID, STRICT` and drop `idx_collection_entries_pos`.
CREATE TABLE collection_entries_new (
    collection_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    entry_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    position REAL,
    added_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    hlc TEXT NOT NULL DEFAULT '',
    sync_seq INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (collection_id, entry_id)
) WITHOUT ROWID, STRICT;

INSERT INTO collection_entries_new (collection_id, entry_id, position, added_at, hlc, sync_seq)
SELECT collection_id, entry_id, position, added_at, hlc, sync_seq FROM collection_entries;

DROP TABLE collection_entries;
ALTER TABLE collection_entries_new RENAME TO collection_entries;

CREATE INDEX idx_collection_entries_entry_id ON collection_entries(entry_id);
CREATE INDEX idx_collection_entries_sync_seq_collection
    ON collection_entries(sync_seq, collection_id);

CREATE TRIGGER collection_entries_sync_seq_ai AFTER INSERT ON collection_entries
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE collection_entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE collection_id = new.collection_id AND entry_id = new.entry_id;
END;

CREATE TRIGGER collection_entries_sync_seq_au
AFTER UPDATE OF position, added_at, hlc ON collection_entries
WHEN old.position IS NOT new.position
  OR old.added_at IS NOT new.added_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE collection_entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE collection_id = new.collection_id AND entry_id = new.entry_id;
END;

CREATE TRIGGER collection_entries_memberships_ver_ai
AFTER INSERT ON collection_entries
WHEN EXISTS (
    SELECT 1 FROM collection_specs cs
    WHERE cs.collection_id = new.collection_id
      AND cs.collection_role IN ('list', 'want')
      AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
)
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

CREATE TRIGGER collection_entries_memberships_ver_au
AFTER UPDATE OF collection_id, entry_id ON collection_entries
WHEN old.collection_id IS NOT new.collection_id OR old.entry_id IS NOT new.entry_id
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

CREATE TRIGGER collection_entries_memberships_ver_ad
AFTER DELETE ON collection_entries
WHEN EXISTS (
    SELECT 1 FROM collection_specs cs
    WHERE cs.collection_id = old.collection_id
      AND cs.collection_role IN ('list', 'want')
      AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
)
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

-- 5. Rebuild `entry_state` as `WITHOUT ROWID, STRICT`.
CREATE TABLE entry_state_new (
    entry_id TEXT PRIMARY KEY REFERENCES entries(id) ON DELETE CASCADE,
    inbox_state TEXT NOT NULL DEFAULT 'none' CHECK (inbox_state IN ('none', 'unread', 'dismissed')),
    read_at TEXT,
    progress REAL NOT NULL DEFAULT 0.0 CHECK (progress >= 0.0 AND progress <= 1.0),
    interaction_updated_at TEXT,
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    hlc TEXT NOT NULL DEFAULT ''
) WITHOUT ROWID, STRICT;

INSERT INTO entry_state_new (
    entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc
)
SELECT entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc
FROM entry_state;

DROP TABLE entry_state;
ALTER TABLE entry_state_new RENAME TO entry_state;

CREATE INDEX idx_entry_state_inbox ON entry_state(inbox_state, read_at);

CREATE TRIGGER entry_state_sync_seq_ai AFTER INSERT ON entry_state
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

CREATE TRIGGER entry_state_sync_seq_au
AFTER UPDATE OF inbox_state, read_at, progress, interaction_updated_at, hlc ON entry_state
WHEN old.inbox_state IS NOT new.inbox_state
  OR old.read_at IS NOT new.read_at
  OR old.progress IS NOT new.progress
  OR old.interaction_updated_at IS NOT new.interaction_updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

-- 6. Consolidate `consumption_log`, `entries`, and `entry_media` indexes.
DROP INDEX IF EXISTS idx_consumption_log_status_ts_iso;
CREATE INDEX idx_consumption_log_status_ts_iso
    ON consumption_log(status, strftime('%Y-%m-%dT%H:%M:%fZ', ts) DESC, id DESC)
    WHERE status != 'consumed';

DROP INDEX IF EXISTS idx_consumption_log_entry_status;
DROP INDEX IF EXISTS idx_consumption_log_entry_ts_iso;
CREATE INDEX idx_consumption_log_entry_ts_iso
    ON consumption_log(entry_id, strftime('%Y-%m-%dT%H:%M:%fZ', ts) DESC, id DESC, status);

DROP INDEX IF EXISTS idx_entries_kind;
DROP INDEX IF EXISTS idx_entries_url;

DROP INDEX IF EXISTS idx_entry_media_entry_id;
DROP INDEX IF EXISTS idx_entry_media_sync_covering;
CREATE INDEX idx_entry_media_sync_covering
    ON entry_media(entry_id ASC, created_at DESC, id, media_type, remote_url, duration, local_path);

-- 7. Avoid bumping `board_item_states.sync_seq` on `last_seen_in_snapshot_at`-only poll touches.
DROP TRIGGER IF EXISTS board_item_states_sync_seq_au;
CREATE TRIGGER board_item_states_sync_seq_au
AFTER UPDATE OF seen_at, dismissed_at, updated_at, hlc
ON board_item_states
WHEN old.seen_at IS NOT new.seen_at
  OR old.dismissed_at IS NOT new.dismissed_at
  OR old.updated_at IS NOT new.updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE board_item_states
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE board_id = new.board_id AND external_id = new.external_id;
END;

COMMIT;
PRAGMA foreign_keys = ON;
