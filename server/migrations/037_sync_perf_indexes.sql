-- 037_sync_perf_indexes.sql
--
-- Sync & query-plan performance optimizations:
-- 1. Derived `comparison_entries` index table + triggers eliminating `comparisons.ordering_json LIKE` full scans.
-- 2. Missing indexes on `collection_generators(current_entry_id)`, covering `entry_identifiers(entry_id, scheme, value)`,
--    covering `collection_entries(sync_seq, collection_id)`, and partial covering `entry_media` for sync hydration.
-- 3. Drop verified unused/superseded pre-014, pre-018, and pre-026 indexes to reduce write amplification.
-- 4. Guard FTS5 triggers (`entries_fts_au`, `entry_content_fts_ai/au/ad`) against no-op upserts and empty-HTML re-indexing.
-- 5. Add trigger-maintained `sync_clock.memberships_version` for airtight in-memory anti-entropy digest caching.

-- 1. Derived `comparison_entries` index table (ordered `WITHOUT ROWID, STRICT` so DDL ends with `STRICT`).
CREATE TABLE IF NOT EXISTS comparison_entries (
    entry_id TEXT NOT NULL,
    comparison_id TEXT NOT NULL REFERENCES comparisons(id) ON DELETE CASCADE,
    PRIMARY KEY (entry_id, comparison_id)
) WITHOUT ROWID, STRICT;

CREATE INDEX IF NOT EXISTS idx_comparison_entries_comparison_id
    ON comparison_entries(comparison_id);

INSERT OR IGNORE INTO comparison_entries (entry_id, comparison_id)
SELECT elem.value, c.id
FROM comparisons c
JOIN json_each(
    CASE
        WHEN json_valid(c.ordering_json) AND json_type(c.ordering_json) = 'array'
        THEN c.ordering_json
        ELSE '[]'
    END
) AS grp
JOIN json_each(
    CASE WHEN grp.type = 'array' THEN grp.value ELSE '[]' END
) AS elem
WHERE elem.type = 'text';

DROP TRIGGER IF EXISTS comparison_entries_ai;
CREATE TRIGGER comparison_entries_ai
AFTER INSERT ON comparisons
BEGIN
    INSERT OR IGNORE INTO comparison_entries (entry_id, comparison_id)
    SELECT elem.value, new.id
    FROM json_each(
        CASE
            WHEN json_valid(new.ordering_json) AND json_type(new.ordering_json) = 'array'
            THEN new.ordering_json
            ELSE '[]'
        END
    ) AS grp
    JOIN json_each(
        CASE WHEN grp.type = 'array' THEN grp.value ELSE '[]' END
    ) AS elem
    WHERE elem.type = 'text';
END;

DROP TRIGGER IF EXISTS comparison_entries_au;
CREATE TRIGGER comparison_entries_au
AFTER UPDATE OF ordering_json ON comparisons
WHEN old.ordering_json IS NOT new.ordering_json
BEGIN
    DELETE FROM comparison_entries WHERE comparison_id = old.id;
    INSERT OR IGNORE INTO comparison_entries (entry_id, comparison_id)
    SELECT elem.value, new.id
    FROM json_each(
        CASE
            WHEN json_valid(new.ordering_json) AND json_type(new.ordering_json) = 'array'
            THEN new.ordering_json
            ELSE '[]'
        END
    ) AS grp
    JOIN json_each(
        CASE WHEN grp.type = 'array' THEN grp.value ELSE '[]' END
    ) AS elem
    WHERE elem.type = 'text';
END;

DROP TRIGGER IF EXISTS comparison_entries_ad;
CREATE TRIGGER comparison_entries_ad
AFTER DELETE ON comparisons
BEGIN
    DELETE FROM comparison_entries WHERE comparison_id = old.id;
END;

-- 2. Missing sync/catalog indexes & covering replacements for superseded single-column indexes.
CREATE INDEX IF NOT EXISTS idx_collection_generators_current_entry
    ON collection_generators(current_entry_id)
    WHERE current_entry_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_entry_identifiers_entry_covering
    ON entry_identifiers(entry_id, scheme, value);
DROP INDEX IF EXISTS idx_entry_identifiers_entry_id;

CREATE INDEX IF NOT EXISTS idx_collection_entries_sync_seq_collection
    ON collection_entries(sync_seq, collection_id);
DROP INDEX IF EXISTS idx_collection_entries_sync_seq;

-- Partial covering index for `merge_out::load_entry_content_map` batch media hydration.
CREATE INDEX IF NOT EXISTS idx_entry_media_sync_covering
    ON entry_media(entry_id ASC, created_at DESC, id, media_type, remote_url, duration)
    WHERE remote_url IS NOT NULL OR duration IS NOT NULL;

-- 3. Drop verified unused/obsolete pre-014/018/026 indexes.
DROP INDEX IF EXISTS idx_entries_updated_at;
DROP INDEX IF EXISTS idx_entries_updated_at_iso;
DROP INDEX IF EXISTS idx_collection_entries_added_at_iso;
DROP INDEX IF EXISTS idx_consumption_log_ts;
DROP INDEX IF EXISTS idx_consumption_log_created_at;
DROP INDEX IF EXISTS idx_consumption_log_created_at_iso;
DROP INDEX IF EXISTS idx_comparisons_created_at;
DROP INDEX IF EXISTS idx_comparisons_created_at_iso;
DROP INDEX IF EXISTS idx_sync_tombstones_deleted_at;
DROP INDEX IF EXISTS idx_sync_tombstones_deleted_at_iso;
DROP INDEX IF EXISTS idx_board_items_url;
DROP INDEX IF EXISTS idx_board_item_states_prune;

-- 4. Value-change guards on FTS5 triggers to skip no-op upserts and empty-HTML double-indexing.
DROP TRIGGER IF EXISTS entries_fts_au;
CREATE TRIGGER entries_fts_au
AFTER UPDATE OF title, creators_json, summary, merged_into_id ON entries
WHEN old.title IS NOT new.title
  OR old.creators_json IS NOT new.creators_json
  OR old.summary IS NOT new.summary
  OR old.merged_into_id IS NOT new.merged_into_id
BEGIN
    DELETE FROM entries_fts WHERE rowid = old.rowid;
    INSERT INTO entries_fts (rowid, entry_id, title, creators, summary, content_html)
    SELECT
        new.rowid,
        new.id,
        new.title,
        new.creators_json,
        COALESCE(new.summary, ''),
        COALESCE((SELECT content_html FROM entry_content WHERE entry_id = new.id), '')
    WHERE new.merged_into_id IS NULL;
END;

-- NOTE: Writers updating `entry_content` MUST use `ON CONFLICT(entry_id) DO UPDATE`
-- (never `INSERT OR REPLACE`, which deletes and re-inserts without firing `AFTER DELETE`
-- triggers under default `recursive_triggers = OFF` and would skip clearing stale FTS body tokens
-- when replacing non-empty HTML with NULL/empty HTML).
DROP TRIGGER IF EXISTS entry_content_fts_ai;
CREATE TRIGGER entry_content_fts_ai
AFTER INSERT ON entry_content
WHEN new.content_html IS NOT NULL AND new.content_html != ''
BEGIN
    DELETE FROM entries_fts WHERE rowid = (SELECT rowid FROM entries WHERE id = new.entry_id);
    INSERT INTO entries_fts (rowid, entry_id, title, creators, summary, content_html)
    SELECT
        e.rowid,
        e.id,
        e.title,
        e.creators_json,
        COALESCE(e.summary, ''),
        COALESCE(new.content_html, '')
    FROM entries e
    WHERE e.id = new.entry_id AND e.merged_into_id IS NULL;
END;

DROP TRIGGER IF EXISTS entry_content_fts_au;
CREATE TRIGGER entry_content_fts_au
AFTER UPDATE OF content_html ON entry_content
WHEN old.content_html IS NOT new.content_html
BEGIN
    DELETE FROM entries_fts WHERE rowid = (SELECT rowid FROM entries WHERE id = new.entry_id);
    INSERT INTO entries_fts (rowid, entry_id, title, creators, summary, content_html)
    SELECT
        e.rowid,
        e.id,
        e.title,
        e.creators_json,
        COALESCE(e.summary, ''),
        COALESCE(new.content_html, '')
    FROM entries e
    WHERE e.id = new.entry_id AND e.merged_into_id IS NULL;
END;

DROP TRIGGER IF EXISTS entry_content_fts_ad;
CREATE TRIGGER entry_content_fts_ad
AFTER DELETE ON entry_content
WHEN old.content_html IS NOT NULL AND old.content_html != ''
  AND EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id AND merged_into_id IS NULL)
BEGIN
    DELETE FROM entries_fts WHERE rowid = (SELECT rowid FROM entries WHERE id = old.entry_id);
    INSERT INTO entries_fts (rowid, entry_id, title, creators, summary, content_html)
    SELECT
        e.rowid,
        e.id,
        e.title,
        e.creators_json,
        COALESCE(e.summary, ''),
        ''
    FROM entries e
    WHERE e.id = old.entry_id AND e.merged_into_id IS NULL;
END;

-- 5. Monotonic revision counter for live manual collection memberships digest caching.
ALTER TABLE sync_clock ADD COLUMN memberships_version INTEGER NOT NULL DEFAULT 0;

DROP TRIGGER IF EXISTS collection_entries_memberships_ver_ai;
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

DROP TRIGGER IF EXISTS collection_entries_memberships_ver_au;
CREATE TRIGGER collection_entries_memberships_ver_au
AFTER UPDATE OF collection_id, entry_id ON collection_entries
WHEN old.collection_id IS NOT new.collection_id OR old.entry_id IS NOT new.entry_id
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_entries_memberships_ver_ad;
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

DROP TRIGGER IF EXISTS collection_specs_memberships_ver_ai;
CREATE TRIGGER collection_specs_memberships_ver_ai
AFTER INSERT ON collection_specs
WHEN new.collection_role IN ('list', 'want')
  AND (new.rule_json IS NULL OR TRIM(new.rule_json) = '')
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_specs_memberships_ver_au;
CREATE TRIGGER collection_specs_memberships_ver_au
AFTER UPDATE OF collection_id, collection_role, rule_json ON collection_specs
WHEN old.collection_id IS NOT new.collection_id
  OR old.collection_role IS NOT new.collection_role
  OR COALESCE(TRIM(old.rule_json), '') IS NOT COALESCE(TRIM(new.rule_json), '')
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_specs_memberships_ver_ad;
CREATE TRIGGER collection_specs_memberships_ver_ad
AFTER DELETE ON collection_specs
WHEN old.collection_role IN ('list', 'want')
  AND (old.rule_json IS NULL OR TRIM(old.rule_json) = '')
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entries_memberships_ver_au;
CREATE TRIGGER entries_memberships_ver_au
AFTER UPDATE OF id, merged_into_id ON entries
WHEN old.id IS NOT new.id
  OR COALESCE(old.merged_into_id, '') IS NOT COALESCE(new.merged_into_id, '')
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entries_memberships_ver_ad;
CREATE TRIGGER entries_memberships_ver_ad
AFTER DELETE ON entries
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS feed_sources_memberships_ver_ai;
CREATE TRIGGER feed_sources_memberships_ver_ai
AFTER INSERT ON feed_sources
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS feed_sources_memberships_ver_au;
CREATE TRIGGER feed_sources_memberships_ver_au
AFTER UPDATE OF collection_id, feed_url ON feed_sources
WHEN old.collection_id IS NOT new.collection_id
  OR old.feed_url IS NOT new.feed_url
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS feed_sources_memberships_ver_ad;
CREATE TRIGGER feed_sources_memberships_ver_ad
AFTER DELETE ON feed_sources
BEGIN
    UPDATE sync_clock SET memberships_version = memberships_version + 1 WHERE id = 1;
END;
