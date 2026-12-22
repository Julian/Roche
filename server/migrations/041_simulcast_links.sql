-- 041_simulcast_links.sql
--
-- Introduces non-destructive, CRDT-synced cross-feed simulcast linking tables (`feed_links` and
-- `entry_links`) with partial indexes for O(log N) 1-hop group queries and pure `sync_seq`-only
-- triggers matching `023_boards.sql` / `038_decoupled_content_and_snapshot_sync_seq.sql`.

CREATE TABLE feed_links (
    feed_a_id TEXT NOT NULL REFERENCES feed_sources(collection_id) ON DELETE CASCADE,
    feed_b_id TEXT NOT NULL REFERENCES feed_sources(collection_id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'linked' CHECK (status IN ('linked', 'rejected')),
    origin TEXT NOT NULL DEFAULT 'manual' CHECK (origin IN ('auto', 'manual')),
    static_video_feed_id TEXT REFERENCES feed_sources(collection_id) ON DELETE SET NULL,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    hlc TEXT NOT NULL DEFAULT '',
    sync_seq INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (feed_a_id, feed_b_id),
    CHECK (feed_a_id < feed_b_id),
    CHECK (static_video_feed_id IS NULL OR static_video_feed_id IN (feed_a_id, feed_b_id))
) STRICT;

CREATE INDEX idx_feed_links_a_linked ON feed_links(feed_a_id) WHERE status = 'linked';
CREATE INDEX idx_feed_links_b_linked ON feed_links(feed_b_id) WHERE status = 'linked';
CREATE INDEX idx_feed_links_sync_seq ON feed_links(sync_seq);

CREATE TRIGGER feed_links_sync_seq_ai AFTER INSERT ON feed_links
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE feed_links
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE feed_a_id = new.feed_a_id AND feed_b_id = new.feed_b_id;
END;

CREATE TRIGGER feed_links_sync_seq_au
AFTER UPDATE OF status, origin, static_video_feed_id, updated_at, hlc ON feed_links
WHEN old.status IS NOT new.status
  OR old.origin IS NOT new.origin
  OR old.static_video_feed_id IS NOT new.static_video_feed_id
  OR old.updated_at IS NOT new.updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE feed_links
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE feed_a_id = new.feed_a_id AND feed_b_id = new.feed_b_id;
END;

CREATE TABLE entry_links (
    entry_a_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    entry_b_id TEXT NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'linked' CHECK (status IN ('linked', 'rejected')),
    origin TEXT NOT NULL DEFAULT 'manual' CHECK (origin IN ('auto_url', 'auto_match', 'manual')),
    confidence REAL CHECK (confidence IS NULL OR (confidence >= 0.0 AND confidence <= 1.0)),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%S+00:00', 'now')),
    hlc TEXT NOT NULL DEFAULT '',
    sync_seq INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (entry_a_id, entry_b_id),
    CHECK (entry_a_id < entry_b_id)
) STRICT;

CREATE INDEX idx_entry_links_a_linked ON entry_links(entry_a_id) WHERE status = 'linked';
CREATE INDEX idx_entry_links_b_linked ON entry_links(entry_b_id) WHERE status = 'linked';
CREATE INDEX idx_entry_links_sync_seq ON entry_links(sync_seq);

CREATE TRIGGER entry_links_sync_seq_ai AFTER INSERT ON entry_links
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entry_links
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE entry_a_id = new.entry_a_id AND entry_b_id = new.entry_b_id;
END;

CREATE TRIGGER entry_links_sync_seq_au
AFTER UPDATE OF status, origin, confidence, updated_at, hlc ON entry_links
WHEN old.status IS NOT new.status
  OR old.origin IS NOT new.origin
  OR old.confidence IS NOT new.confidence
  OR old.updated_at IS NOT new.updated_at
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entry_links
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE entry_a_id = new.entry_a_id AND entry_b_id = new.entry_b_id;
END;
