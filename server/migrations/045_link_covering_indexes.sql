-- 045_link_covering_indexes.sql
--
-- Adds covering partial/composite indexes eliminating runtime `AUTOMATIC PARTIAL COVERING INDEX`
-- builds and heap-table lookups across inbox pagination, unread counts, batch dismiss, and feed
-- stats queries:
-- 1. `entry_links` and `rebroadcast_links` covering partial indexes (replacing narrow non-covering
--    partial indexes) so `_sim_live`, `_reb_raw`, and correlated link probes are 100% index-only.
-- 2. `idx_entry_state_entry_inbox_sort(entry_id, inbox_state, sort_ts)` so `feeds/mod.rs`,
--    `FeedScoped`, `_prop_d`, and correlated sibling probes read `(inbox_state, sort_ts)` by
--    `entry_id` index-only without touching `entry_state` table pages.
-- 3. `idx_feed_sources_inbox_cover(collection_id) WHERE show_in_inbox = 1` so Global Inbox
--    visibility probes resolve index-only in a few B-tree pages without touching `feed_sources`
--    table pages.

DROP INDEX IF EXISTS idx_entry_links_a_linked;
DROP INDEX IF EXISTS idx_entry_links_b_linked;

CREATE INDEX IF NOT EXISTS idx_entry_links_linked_cover
    ON entry_links(entry_a_id, entry_b_id)
    WHERE status = 'linked';

CREATE INDEX IF NOT EXISTS idx_entry_links_b_linked_cover
    ON entry_links(entry_b_id, entry_a_id)
    WHERE status = 'linked';

DROP INDEX IF EXISTS idx_rebroadcast_links_orig_linked;
DROP INDEX IF EXISTS idx_rebroadcast_links_reb_linked;
DROP INDEX IF EXISTS idx_rebroadcast_links_reb_no_updates;

CREATE INDEX IF NOT EXISTS idx_rebroadcast_links_linked_cover
    ON rebroadcast_links(original_entry_id, rebroadcast_entry_id, has_updates)
    WHERE status = 'linked';

CREATE INDEX IF NOT EXISTS idx_rebroadcast_links_reb_linked_cover
    ON rebroadcast_links(rebroadcast_entry_id, has_updates, original_entry_id)
    WHERE status = 'linked';

CREATE INDEX IF NOT EXISTS idx_entry_state_entry_inbox_sort
    ON entry_state(entry_id, inbox_state, sort_ts);

CREATE INDEX IF NOT EXISTS idx_feed_sources_inbox_cover
    ON feed_sources(collection_id)
    WHERE show_in_inbox = 1;
