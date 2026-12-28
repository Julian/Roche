-- 044_read_cache_version_triggers.sql
--
-- Adds a monotonic `sync_clock.read_cache_version` counter for airtight, trigger-invalidated
-- in-memory read caching (`DbReadCaches`: `ItemRepo::count_unread`, `FeedRepo::list`, and
-- `TagRepo::list`), complementing `restore_epoch`, `current_seq`, and `memberships_version`.
--
-- Trigger audit across all 9 tables read by cached projections:
-- - `entries`: INSERT (`entries_sync_seq_ai`), UPDATE (`entries_sync_seq_au` +
--   `entries_memberships_ver_au`), DELETE (`entries_memberships_ver_ad`).
--   Gap filled: `AFTER UPDATE OF created_at` (`entries_created_at_read_cache_au`).
-- - `entry_state`: INSERT (`entry_state_sync_seq_ai`), UPDATE (`entry_state_sync_seq_au` covers
--   `inbox_state, read_at, progress, interaction_updated_at, hlc`; `sort_ts` changes only when
--   `entries.published_at`/`created_at` change).
--   Gaps filled: `AFTER DELETE` (`entry_state_read_cache_ad`) and PK `AFTER UPDATE OF entry_id`
--   (`entry_state_pk_read_cache_au`).
-- - `entry_content`: INSERT (`entry_content_sync_seq_ai`), UPDATE (`entry_content_sync_seq_au`),
--   DELETE (`entry_content_sync_seq_ad` when parent `entries` exists; parent CASCADE hits
--   `entries_memberships_ver_ad`).
--   Gap filled: PK `AFTER UPDATE OF entry_id` (`entry_content_pk_read_cache_au`), zero
--   `total_changes()` impact on normal inserts/updates/deletes.
-- - `collection_entries`: INSERT (`collection_entries_sync_seq_ai`), UPDATE
--   (`collection_entries_sync_seq_au` + `collection_entries_memberships_ver_au`).
--   Gap filled: unconditional `AFTER DELETE` (`collection_entries_read_cache_ad`) covering feeds
--   and tags as well as lists/wants.
-- - `collection_specs`: INSERT (`collection_specs_sync_seq_ai` when `rule_json IS NULL` and
--   `collection_role != 'system'`), UPDATE (`collection_specs_sync_seq_au` covers `slug,
--   collection_role, rule_json, color`).
--   Gaps filled: guarded `AFTER INSERT` (`collection_specs_read_cache_ai` when
--   `rule_json IS NOT NULL OR collection_role = 'system'`) and unconditional `AFTER DELETE`
--   (`collection_specs_read_cache_ad`).
-- - `feed_sources`: INSERT (`feed_sources_sync_seq_ai` + `feed_sources_memberships_ver_ai`),
--   UPDATE (`feed_sources_sync_seq_au` covers all 26 non-PK columns +
--   `feed_sources_memberships_ver_au` covers `collection_id`), DELETE
--   (`feed_sources_memberships_ver_ad`).
-- - `consumption_log`: INSERT (`consumption_log_sync_seq_ai`), UPDATE
--   (`consumption_log_sync_seq_au`).
--   Gap filled: `AFTER DELETE` (`consumption_log_read_cache_ad`) covering unfinish/log deletion.
-- - `entry_links`: INSERT (`entry_links_sync_seq_ai`), UPDATE (`entry_links_sync_seq_au`).
--   Gaps filled: `AFTER DELETE` (`entry_links_read_cache_ad`) and PK `AFTER UPDATE`
--   (`entry_links_pk_read_cache_au`).
-- - `rebroadcast_links`: INSERT (`rebroadcast_links_sync_seq_ai`), UPDATE
--   (`rebroadcast_links_sync_seq_au`).
--   Gaps filled: `AFTER DELETE` (`rebroadcast_links_read_cache_ad`) and PK `AFTER UPDATE`
--   (`rebroadcast_links_pk_read_cache_au`).

ALTER TABLE sync_clock ADD COLUMN read_cache_version INTEGER NOT NULL DEFAULT 0;

DROP TRIGGER IF EXISTS entry_state_read_cache_ad;
CREATE TRIGGER entry_state_read_cache_ad
AFTER DELETE ON entry_state
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entry_state_pk_read_cache_au;
CREATE TRIGGER entry_state_pk_read_cache_au
AFTER UPDATE OF entry_id ON entry_state
WHEN old.entry_id IS NOT new.entry_id
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entry_content_pk_read_cache_au;
CREATE TRIGGER entry_content_pk_read_cache_au
AFTER UPDATE OF entry_id ON entry_content
WHEN old.entry_id IS NOT new.entry_id
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_entries_read_cache_ad;
CREATE TRIGGER collection_entries_read_cache_ad
AFTER DELETE ON collection_entries
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS consumption_log_read_cache_ad;
CREATE TRIGGER consumption_log_read_cache_ad
AFTER DELETE ON consumption_log
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entry_links_read_cache_ad;
CREATE TRIGGER entry_links_read_cache_ad
AFTER DELETE ON entry_links
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entry_links_pk_read_cache_au;
CREATE TRIGGER entry_links_pk_read_cache_au
AFTER UPDATE OF entry_a_id, entry_b_id ON entry_links
WHEN old.entry_a_id IS NOT new.entry_a_id OR old.entry_b_id IS NOT new.entry_b_id
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS rebroadcast_links_read_cache_ad;
CREATE TRIGGER rebroadcast_links_read_cache_ad
AFTER DELETE ON rebroadcast_links
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS rebroadcast_links_pk_read_cache_au;
CREATE TRIGGER rebroadcast_links_pk_read_cache_au
AFTER UPDATE OF original_entry_id, rebroadcast_entry_id ON rebroadcast_links
WHEN old.original_entry_id IS NOT new.original_entry_id
  OR old.rebroadcast_entry_id IS NOT new.rebroadcast_entry_id
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_specs_read_cache_ai;
CREATE TRIGGER collection_specs_read_cache_ai
AFTER INSERT ON collection_specs
WHEN new.rule_json IS NOT NULL OR new.collection_role = 'system'
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS collection_specs_read_cache_ad;
CREATE TRIGGER collection_specs_read_cache_ad
AFTER DELETE ON collection_specs
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;

DROP TRIGGER IF EXISTS entries_created_at_read_cache_au;
CREATE TRIGGER entries_created_at_read_cache_au
AFTER UPDATE OF created_at ON entries
WHEN old.created_at IS NOT new.created_at
BEGIN
    UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1;
END;
