-- 042_rebroadcast_links.sql
--
-- Introduces non-destructive, CRDT-synced same-feed rebroadcast edition links (`rebroadcast_links`)
-- and standalone self-declared rebroadcast cues (`rebroadcast_cues`) with partial indexes for
-- O(log N) 1-hop directional suppression queries and pure `sync_seq`-only triggers matching
-- `041_simulcast_links.sql`.

CREATE TABLE rebroadcast_links (
    original_entry_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    rebroadcast_entry_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'linked' CHECK (status IN ('linked', 'rejected')),
    origin TEXT NOT NULL DEFAULT 'auto_match' CHECK (origin IN ('auto_match', 'manual')),
    confidence REAL CHECK (confidence IS NULL OR (confidence >= 0.0 AND confidence <= 1.0)),
    match_tier TEXT CHECK (
        match_tier IS NULL
        OR match_tier IN ('identity_reuse', 'title_and_structure', 'content_fingerprint')
    ),
    reasons_json TEXT NOT NULL DEFAULT '[]',
    has_updates INTEGER NOT NULL DEFAULT 0 CHECK (has_updates IN (0, 1)),
    update_reasons_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    hlc TEXT NOT NULL DEFAULT '',
    sync_seq INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (original_entry_id, rebroadcast_entry_id),
    CHECK (original_entry_id != rebroadcast_entry_id)
) STRICT;

CREATE INDEX idx_rebroadcast_links_reb_entry
    ON rebroadcast_links(rebroadcast_entry_id);
CREATE INDEX idx_rebroadcast_links_orig_linked
    ON rebroadcast_links(original_entry_id) WHERE status = 'linked';
CREATE INDEX idx_rebroadcast_links_reb_linked
    ON rebroadcast_links(rebroadcast_entry_id) WHERE status = 'linked';
CREATE INDEX idx_rebroadcast_links_reb_no_updates
    ON rebroadcast_links(rebroadcast_entry_id) WHERE status = 'linked' AND has_updates = 0;
CREATE INDEX idx_rebroadcast_links_sync_seq
    ON rebroadcast_links(sync_seq);

CREATE TRIGGER rebroadcast_links_sync_seq_ai AFTER INSERT ON rebroadcast_links
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE rebroadcast_links
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE original_entry_id = new.original_entry_id
      AND rebroadcast_entry_id = new.rebroadcast_entry_id;
END;

CREATE TRIGGER rebroadcast_links_sync_seq_au
AFTER UPDATE OF status, origin, confidence, match_tier, reasons_json, has_updates, update_reasons_json, updated_at, hlc ON rebroadcast_links
WHEN old.status IS NOT new.status
  OR old.origin IS NOT new.origin
  OR old.confidence IS NOT new.confidence
  OR old.match_tier IS NOT new.match_tier
  OR old.reasons_json IS NOT new.reasons_json
  OR old.has_updates IS NOT new.has_updates
  OR old.update_reasons_json IS NOT new.update_reasons_json
  OR old.updated_at IS NOT new.updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE rebroadcast_links
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE original_entry_id = new.original_entry_id
      AND rebroadcast_entry_id = new.rebroadcast_entry_id;
END;

CREATE TABLE rebroadcast_cues (
    entry_id TEXT NOT NULL PRIMARY KEY REFERENCES entries(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'detected' CHECK (status IN ('detected', 'rejected')),
    cues_json TEXT NOT NULL DEFAULT '[]',
    has_updates INTEGER NOT NULL DEFAULT 0 CHECK (has_updates IN (0, 1)),
    update_reasons_json TEXT NOT NULL DEFAULT '[]',
    original_air_hint TEXT,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    hlc TEXT NOT NULL DEFAULT '',
    sync_seq INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX idx_rebroadcast_cues_sync_seq
    ON rebroadcast_cues(sync_seq);

CREATE TRIGGER rebroadcast_cues_sync_seq_ai AFTER INSERT ON rebroadcast_cues
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE rebroadcast_cues
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE entry_id = new.entry_id;
END;

CREATE TRIGGER rebroadcast_cues_sync_seq_au
AFTER UPDATE OF status, cues_json, has_updates, update_reasons_json, original_air_hint, updated_at, hlc ON rebroadcast_cues
WHEN old.status IS NOT new.status
  OR old.cues_json IS NOT new.cues_json
  OR old.has_updates IS NOT new.has_updates
  OR old.update_reasons_json IS NOT new.update_reasons_json
  OR old.original_air_hint IS NOT new.original_air_hint
  OR old.updated_at IS NOT new.updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE rebroadcast_cues
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE entry_id = new.entry_id;
END;
