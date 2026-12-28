-- 043_inbox_and_progress_perf_indexes.sql
--
-- Inbox, In-Progress, and link-graph CTE performance indexes:
-- 1. Partial covering index on `entry_state(progress, entry_id)` for O(K) In-Progress candidate
--    seeding and batch-dismiss protection (`0 < progress < 1`).
-- 2. Covering partial index `idx_entries_merged_into_id` replacing `idx_entries_merged_into` so
--    `_merged` CTE scans are index-only without heap lookups on `entries`.
-- 3. Trigger-maintained `entry_state.sort_ts` (`COALESCE(entries.published_at, entries.created_at)`)
--    plus `idx_entry_state_inbox_sort(inbox_state, sort_ts DESC, entry_id DESC)` so Global Inbox
--    pagination streams directly in display order with zero `TEMP B-TREE` sort and stays O(1) on
--    Inbox Zero. Updating `sort_ts` never fires `entry_state_sync_seq_au` (which watches only
--    `inbox_state, read_at, progress, interaction_updated_at, hlc`).

-- 1. Partial index for In-Progress candidate seeding & batch-dismiss protection.
CREATE INDEX IF NOT EXISTS idx_entry_state_partial_progress
    ON entry_state(progress, entry_id)
    WHERE progress > 0.0 AND progress < 1.0;

-- 2. Covering partial index for merged entry IDs (retains `merged_into_id` as leading key).
DROP INDEX IF EXISTS idx_entries_merged_into;
CREATE INDEX IF NOT EXISTS idx_entries_merged_into_id
    ON entries(merged_into_id, id)
    WHERE merged_into_id IS NOT NULL;

-- 3. Trigger-maintained `sort_ts` on `entry_state` + Global Inbox display-order index.
ALTER TABLE entry_state ADD COLUMN sort_ts TEXT NOT NULL DEFAULT '';

UPDATE entry_state
SET sort_ts = COALESCE(
    (SELECT COALESCE(published_at, created_at) FROM entries WHERE entries.id = entry_state.entry_id),
    ''
);

DROP TRIGGER IF EXISTS entry_state_sort_ts_ai;
CREATE TRIGGER entry_state_sort_ts_ai
AFTER INSERT ON entry_state
WHEN NEW.sort_ts != COALESCE((SELECT COALESCE(published_at, created_at) FROM entries WHERE id = NEW.entry_id), '')
BEGIN
    UPDATE entry_state
    SET sort_ts = COALESCE((SELECT COALESCE(published_at, created_at) FROM entries WHERE id = NEW.entry_id), '')
    WHERE entry_id = NEW.entry_id;
END;

DROP TRIGGER IF EXISTS entries_sort_ts_au;
CREATE TRIGGER entries_sort_ts_au
AFTER UPDATE OF published_at, created_at ON entries
WHEN COALESCE(OLD.published_at, OLD.created_at) IS NOT COALESCE(NEW.published_at, NEW.created_at)
BEGIN
    UPDATE entry_state
    SET sort_ts = COALESCE(NEW.published_at, NEW.created_at, '')
    WHERE entry_id = NEW.id
      AND sort_ts != COALESCE(NEW.published_at, NEW.created_at, '');
END;

CREATE INDEX IF NOT EXISTS idx_entry_state_inbox_sort
    ON entry_state(inbox_state, sort_ts DESC, entry_id DESC);
