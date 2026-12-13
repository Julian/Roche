-- 032_podcast_feed_settings.sql
--
-- Adds synced per-podcast feed settings columns to `feed_sources` and refreshes
-- `feed_sources_sync_seq_au` so changes propagate via peer sync.

ALTER TABLE feed_sources ADD COLUMN auto_download_episodes INTEGER NOT NULL DEFAULT 0 CHECK (auto_download_episodes IN (0, 1));
ALTER TABLE feed_sources ADD COLUMN custom_playback_speed REAL CHECK (custom_playback_speed IS NULL OR (custom_playback_speed >= 0.5 AND custom_playback_speed <= 3.5));
ALTER TABLE feed_sources ADD COLUMN skip_intro_secs INTEGER NOT NULL DEFAULT 0 CHECK (skip_intro_secs >= 0 AND skip_intro_secs <= 3600);
ALTER TABLE feed_sources ADD COLUMN skip_ending_secs INTEGER NOT NULL DEFAULT 0 CHECK (skip_ending_secs >= 0 AND skip_ending_secs <= 3600);
ALTER TABLE feed_sources ADD COLUMN skip_silence INTEGER CHECK (skip_silence IS NULL OR skip_silence IN (0, 1));
ALTER TABLE feed_sources ADD COLUMN new_episodes_action TEXT NOT NULL DEFAULT 'inbox' CHECK (new_episodes_action IN ('inbox', 'queue_top', 'queue_bottom'));
ALTER TABLE feed_sources ADD COLUMN include_filter TEXT NOT NULL DEFAULT '' CHECK (length(include_filter) <= 1024);
ALTER TABLE feed_sources ADD COLUMN exclude_filter TEXT NOT NULL DEFAULT '' CHECK (length(exclude_filter) <= 1024);
ALTER TABLE feed_sources ADD COLUMN min_duration_secs INTEGER CHECK (min_duration_secs IS NULL OR (min_duration_secs >= 1 AND min_duration_secs <= 86400));

DROP TRIGGER IF EXISTS feed_sources_sync_seq_au;
CREATE TRIGGER feed_sources_sync_seq_au
AFTER UPDATE OF
    feed_url, source_type, feed_title, language, poll_interval, is_active, include_shorts,
    fetch_full_content, auto_download_episodes, custom_playback_speed, skip_intro_secs,
    skip_ending_secs, skip_silence, new_episodes_action, include_filter, exclude_filter,
    min_duration_secs, last_polled_at, last_polled_by, last_error, last_error_by,
    consecutive_failures, hlc
ON feed_sources
WHEN old.feed_url IS NOT new.feed_url
  OR old.source_type IS NOT new.source_type
  OR old.feed_title IS NOT new.feed_title
  OR old.language IS NOT new.language
  OR old.poll_interval IS NOT new.poll_interval
  OR old.is_active IS NOT new.is_active
  OR old.include_shorts IS NOT new.include_shorts
  OR old.fetch_full_content IS NOT new.fetch_full_content
  OR old.auto_download_episodes IS NOT new.auto_download_episodes
  OR old.custom_playback_speed IS NOT new.custom_playback_speed
  OR old.skip_intro_secs IS NOT new.skip_intro_secs
  OR old.skip_ending_secs IS NOT new.skip_ending_secs
  OR old.skip_silence IS NOT new.skip_silence
  OR old.new_episodes_action IS NOT new.new_episodes_action
  OR old.include_filter IS NOT new.include_filter
  OR old.exclude_filter IS NOT new.exclude_filter
  OR old.min_duration_secs IS NOT new.min_duration_secs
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
