-- 027_feed_include_shorts.sql
--
-- Adds per-feed `include_shorts` opt-in for YouTube subscriptions (defaults to 0 = exclude Shorts)
-- and refreshes `feed_sources_sync_seq_au` so toggling `include_shorts` propagates via peer sync.

ALTER TABLE feed_sources ADD COLUMN include_shorts INTEGER NOT NULL DEFAULT 0;

DROP TRIGGER IF EXISTS feed_sources_sync_seq_au;
CREATE TRIGGER feed_sources_sync_seq_au
AFTER UPDATE OF
    feed_url, source_type, feed_title, language, poll_interval, is_active, include_shorts,
    last_polled_at, last_polled_by, last_error, last_error_by, consecutive_failures, hlc
ON feed_sources
WHEN old.feed_url IS NOT new.feed_url
  OR old.source_type IS NOT new.source_type
  OR old.feed_title IS NOT new.feed_title
  OR old.language IS NOT new.language
  OR old.poll_interval IS NOT new.poll_interval
  OR old.is_active IS NOT new.is_active
  OR old.include_shorts IS NOT new.include_shorts
  OR old.last_polled_at IS NOT new.last_polled_at
  OR old.last_polled_by IS NOT new.last_polled_by
  OR old.last_error IS NOT new.last_error
  OR old.last_error_by IS NOT new.last_error_by
  OR old.consecutive_failures IS NOT new.consecutive_failures
  OR old.hlc IS NOT new.hlc
BEGIN
    UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1;
    UPDATE entries
    SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
    WHERE id = new.collection_id;
END;
