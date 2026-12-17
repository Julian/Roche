-- Track per-peer in-progress full resyncs started from `since_seq = 0` so multi-page catchups
-- whose intermediate page cursors are still below `sync_clock.min_retained_seq` do not loop on
-- `tombstones_pruned` resets before crossing `min_retained_seq`.
ALTER TABLE peer_nodes ADD COLUMN resync_min_retained_seq INTEGER NOT NULL DEFAULT 0;
