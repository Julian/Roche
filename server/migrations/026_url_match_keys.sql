-- 026_url_match_keys.sql
--
-- Adds indexed derived `url_match_key` columns to `entries` and `board_items` so loose canonical
-- URL matching (scheme, `www.`, trailing slash, tracking query params, fragments, arXiv, YouTube)
-- runs in O(log N) in both directions:
--   * Board -> Feed hydration (feed pill, subtle highlight, coupled dismiss, finished/progress sync)
--   * Feed / Regular Reader -> Board lookup (live HN comments link for stories currently on a board)
--
-- Neither column triggers `sync_seq` or FTS updates; each peer derives and maintains it locally.

ALTER TABLE entries ADD COLUMN url_match_key TEXT;
CREATE INDEX idx_entries_url_match_key
    ON entries(url_match_key)
    WHERE url_match_key IS NOT NULL;

ALTER TABLE board_items ADD COLUMN url_match_key TEXT;
CREATE INDEX idx_board_items_url_match_key
    ON board_items(url_match_key)
    WHERE url_match_key IS NOT NULL;
