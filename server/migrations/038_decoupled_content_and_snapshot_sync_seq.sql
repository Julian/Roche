-- 038_decoupled_content_and_snapshot_sync_seq.sql
--
-- Decouples large `entry_content` / remote `entry_media` payloads and `board_items` snapshots from
-- parent `entries.sync_seq` / `boards.sync_seq`, so read-state, metadata, and poll-telemetry
-- deltas do not re-transmit unchanged 512 KiB HTML bodies or 500-item board snapshots.
-- Also tracks per-peer active multi-page sync bounds (`paging_floor_seq`, `paging_target_seq`) on
-- `peer_nodes` so multi-page catchup/initial syncs never omit content/snapshots for entries or
-- boards whose parent `sync_seq` advanced past an intermediate page cutoff.

-- 1. Decoupled `entries.content_sync_seq`
ALTER TABLE entries ADD COLUMN content_sync_seq INTEGER NOT NULL DEFAULT 0;

UPDATE entries
SET content_sync_seq = sync_seq
WHERE EXISTS (SELECT 1 FROM entry_content ec WHERE ec.entry_id = entries.id)
   OR EXISTS (
       SELECT 1 FROM entry_media em
       WHERE em.entry_id = entries.id
         AND (em.remote_url IS NOT NULL OR em.duration IS NOT NULL)
   );

DROP TRIGGER IF EXISTS entry_content_sync_seq_ai;
CREATE TRIGGER entry_content_sync_seq_ai AFTER INSERT ON entry_content
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

DROP TRIGGER IF EXISTS entry_content_sync_seq_au;
CREATE TRIGGER entry_content_sync_seq_au
AFTER UPDATE OF content_html, content_type ON entry_content
WHEN old.content_html IS NOT new.content_html OR old.content_type IS NOT new.content_type
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.entry_id;
END;

DROP TRIGGER IF EXISTS entry_content_sync_seq_ad;
CREATE TRIGGER entry_content_sync_seq_ad AFTER DELETE ON entry_content
WHEN EXISTS (SELECT 1 FROM entries WHERE id = old.entry_id)
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        content_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = old.entry_id;
END;

DROP TRIGGER IF EXISTS entry_media_sync_seq_ai;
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

DROP TRIGGER IF EXISTS entry_media_sync_seq_au;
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

DROP TRIGGER IF EXISTS entry_media_sync_seq_ad;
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

-- 2. Decoupled `boards.snapshot_sync_seq`
ALTER TABLE boards ADD COLUMN snapshot_sync_seq INTEGER NOT NULL DEFAULT 0;

UPDATE boards
SET snapshot_sync_seq = sync_seq
WHERE TRIM(snapshot_hlc) != '';

DROP TRIGGER IF EXISTS boards_sync_seq_ai;
CREATE TRIGGER boards_sync_seq_ai AFTER INSERT ON boards
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE boards
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        snapshot_sync_seq = CASE
            WHEN TRIM(new.snapshot_hlc) != ''
            THEN (SELECT current_seq FROM sync_clock WHERE id = 1)
            ELSE 0
        END
    WHERE id = new.id;
END;

DROP TRIGGER IF EXISTS boards_sync_seq_au;
CREATE TRIGGER boards_sync_seq_au
AFTER UPDATE OF
    adapter_type, source_key, source_url, source_config_json, title, order_mode,
    poll_interval, is_active, last_polled_at, last_polled_by, last_error, last_error_by,
    consecutive_failures, snapshot_fetched_at, snapshot_hlc, updated_at, hlc
ON boards
WHEN old.adapter_type IS NOT new.adapter_type
  OR old.source_key IS NOT new.source_key
  OR old.source_url IS NOT new.source_url
  OR old.source_config_json IS NOT new.source_config_json
  OR old.title IS NOT new.title
  OR old.order_mode IS NOT new.order_mode
  OR old.poll_interval IS NOT new.poll_interval
  OR old.is_active IS NOT new.is_active
  OR old.last_polled_at IS NOT new.last_polled_at
  OR old.last_polled_by IS NOT new.last_polled_by
  OR old.last_error IS NOT new.last_error
  OR old.last_error_by IS NOT new.last_error_by
  OR old.consecutive_failures IS NOT new.consecutive_failures
  OR old.snapshot_fetched_at IS NOT new.snapshot_fetched_at
  OR old.snapshot_hlc IS NOT new.snapshot_hlc
  OR old.updated_at IS NOT new.updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE boards
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
        snapshot_sync_seq = CASE
            WHEN (
                old.snapshot_hlc IS NOT new.snapshot_hlc
                OR old.snapshot_fetched_at IS NOT new.snapshot_fetched_at
            )
             AND TRIM(new.snapshot_hlc) != ''
            THEN (SELECT current_seq FROM sync_clock WHERE id = 1)
            WHEN TRIM(new.snapshot_hlc) = ''
            THEN 0
            ELSE snapshot_sync_seq
        END
    WHERE id = new.id;
END;

-- 3. Multi-page sync content/snapshot watermark bounds per peer
ALTER TABLE peer_nodes ADD COLUMN paging_floor_seq INTEGER NOT NULL DEFAULT 0;
ALTER TABLE peer_nodes ADD COLUMN paging_target_seq INTEGER NOT NULL DEFAULT 0;
