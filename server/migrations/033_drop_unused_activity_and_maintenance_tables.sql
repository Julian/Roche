-- Drop write-only `activity_log` (superseded by per-table `sync_seq` and `sync_tombstones`)
-- and unused `maintenance_runs`.
DROP TABLE IF EXISTS activity_log;
DROP TABLE IF EXISTS maintenance_runs;
