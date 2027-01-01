use roche_core::UtcDateTime;
use roche_core::identity::{UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID};
use sqlx::SqliteConnection;

use super::{CatalogRepo, tx::WriteTx};
use crate::domain::{
    ContentType, EntryKind, IN_PROGRESS_MIN_PROGRESS, InboxState, READER_AUTO_READ_THRESHOLD,
};

macro_rules! is_live_item_sql {
    ($entry_alias:literal, $es_alias:literal, $ec_alias:literal) => {
        concat!(
            "(",
            $es_alias,
            ".inbox_state IN ('unread', 'dismissed')
    OR ",
            $ec_alias,
            ".entry_id IS NOT NULL
    OR (
        ",
            $entry_alias,
            ".kind IN ('article', 'paper', 'video', 'podcast_episode')
        AND EXISTS (
            SELECT 1 FROM collection_entries ce_li
            JOIN collection_specs cs_li ON cs_li.collection_id = ce_li.collection_id
            WHERE ce_li.entry_id = ",
            $entry_alias,
            ".id
              AND cs_li.collection_role IN ('want', 'list')
        )
    )
)"
        )
    };
}

/// Canonical SQL predicate defining the read-only `Item` projection boundary over unified `entries`.
///
/// `Item` (along with [`crate::db::Feed`]) is a read-only projection over `entries` plus its
/// satellite tables (`entry_state`, `entry_content`, `entry_media`, `collection_entries`, and
/// `feed_sources`), rather than a separate backing table. An `entries` row (aliased as `i`, joined
/// to `entry_state es` and `entry_content ec`) is projected as a live reader `Item` when
/// `i.merged_into_id IS NULL` and at least one of the following holds:
/// - `es.inbox_state IN ('unread', 'dismissed')` (Feed Inbox emission),
/// - `ec.entry_id IS NOT NULL` (saved/enriched reader body or media content), or
/// - `i.kind` is reader-openable (`article`, `paper`, `video`, `podcast_episode`) and the entry
///   belongs to a `want` or `list` collection.
///
/// Non-reader catalog works (such as `movie`, `book`, `album`, `game`, `artist`, or `collection`)
/// without reader state/content are excluded from this projection.
pub const IS_LIVE_ITEM_SQL: &str = is_live_item_sql!("i", "es", "ec");

/// Variant of [`IS_LIVE_ITEM_SQL`] for queries that omit `LEFT JOIN entry_content ec`.
///
/// Short-circuits immediately on `es.inbox_state IN ('unread', 'dismissed')` (>99.9% of feed
/// items) and probes `entry_content` by primary key only when `inbox_state` is `'none'` / `NULL`.
pub const IS_LIVE_ITEM_EXISTS_EC_SQL: &str = "(es.inbox_state IN ('unread', 'dismissed')
    OR EXISTS (SELECT 1 FROM entry_content ec WHERE ec.entry_id = i.id)
    OR (
        i.kind IN ('article', 'paper', 'video', 'podcast_episode')
        AND EXISTS (
            SELECT 1 FROM collection_entries ce_li
            JOIN collection_specs cs_li ON cs_li.collection_id = ce_li.collection_id
            WHERE ce_li.entry_id = i.id
              AND cs_li.collection_role IN ('want', 'list')
        )
    )
)";

/// Variant of [`IS_LIVE_ITEM_EXISTS_EC_SQL`] keyed on `ce.entry_id` + `LEFT JOIN entry_state es`
/// for queries (such as `FeedRepo` stats) that avoid joining `entries` on every row.
///
/// Short-circuits immediately on `es.inbox_state IN ('unread', 'dismissed')` (>99.9% of feed
/// items) and only probes `entry_content` or `entries` when `inbox_state` is `'none'` / `NULL`.
pub const IS_LIVE_ENTRY_ID_CE_SQL: &str = "(es.inbox_state IN ('unread', 'dismissed')
    OR EXISTS (SELECT 1 FROM entry_content ec WHERE ec.entry_id = ce.entry_id)
    OR EXISTS (
        SELECT 1 FROM entries i_li
        WHERE i_li.id = ce.entry_id
          AND i_li.kind IN ('article', 'paper', 'video', 'podcast_episode')
          AND EXISTS (
              SELECT 1 FROM collection_entries ce_li
              JOIN collection_specs cs_li ON cs_li.collection_id = ce_li.collection_id
              WHERE ce_li.entry_id = ce.entry_id
                AND cs_li.collection_role IN ('want', 'list')
          )
    )
)";

/// Expands to a SQL predicate that holds iff `$col` is a canonical `AutoSi` UTC `+00:00` RFC 3339
/// string (`YYYY-MM-DDTHH:MM:SS[.(ddd|dddddd|ddddddddd)]+00:00` without trailing `000` fractional
/// groups), whose ASCII lexicographical order strictly equals chronological UTC order.
macro_rules! is_canonical_plus_utc_ts_sql {
    ($col:literal) => {
        concat!(
            "(",
            $col,
            " GLOB '[0-9][0-9][0-9][0-9]-[01][0-9]-[0-3][0-9]T[0-2][0-9]:[0-5][0-9]:[0-5][0-9]+00:00'
             OR (",
            $col,
            " NOT LIKE '%000+00:00'
                 AND (",
            $col,
            " GLOB '[0-9][0-9][0-9][0-9]-[01][0-9]-[0-3][0-9]T[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]+00:00'
                  OR ",
            $col,
            " GLOB '[0-9][0-9][0-9][0-9]-[01][0-9]-[0-3][0-9]T[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9][0-9][0-9][0-9]+00:00'
                  OR ",
            $col,
            " GLOB '[0-9][0-9][0-9][0-9]-[01][0-9]-[0-3][0-9]T[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]+00:00'
                 )
             ))"
        )
    };
}
pub(crate) use is_canonical_plus_utc_ts_sql;

/// Same as [`IS_LIVE_ITEM_SQL`] for linked sibling alias `e_sib` (joined to `entry_state es_sib`
/// and `entry_content ec_sib`).
pub const IS_LIVE_SIBLING_SQL: &str = is_live_item_sql!("e_sib", "es_sib", "ec_sib");

/// Variant of [`IS_LIVE_SIBLING_SQL`] for queries that omit `LEFT JOIN entry_content ec_sib`.
pub const IS_LIVE_SIBLING_EXISTS_EC_SQL: &str = "(es_sib.inbox_state IN ('unread', 'dismissed')
    OR EXISTS (SELECT 1 FROM entry_content ec_sib WHERE ec_sib.entry_id = e_sib.id)
    OR (
        e_sib.kind IN ('article', 'paper', 'video', 'podcast_episode')
        AND EXISTS (
            SELECT 1 FROM collection_entries ce_li
            JOIN collection_specs cs_li ON cs_li.collection_id = ce_li.collection_id
            WHERE ce_li.entry_id = e_sib.id
              AND cs_li.collection_role IN ('want', 'list')
        )
    )
)";

/// Stricter SQL predicate narrowing [`IS_LIVE_ITEM_SQL`] to Feed Inbox emissions belonging to at
/// least one subscribed `feed_sources` collection regardless of `show_in_inbox` (used when viewing
/// a specific feed with `inbox_only = true` so hidden feeds remain browsable).
pub const IS_ANY_FEED_ITEM_SQL: &str = "(
    es.inbox_state IN ('unread', 'dismissed')
    AND EXISTS (
        SELECT 1 FROM collection_entries ce_fi
        JOIN feed_sources fs_fi ON fs_fi.collection_id = ce_fi.collection_id
        WHERE ce_fi.entry_id = i.id
    )
)";

/// Stricter SQL predicate narrowing [`IS_LIVE_ITEM_SQL`] strictly to global Feed Inbox emissions:
/// entries with `es.inbox_state IN ('unread', 'dismissed')` that belong to at least one subscribed
/// `feed_sources` collection with `show_in_inbox = 1`.
pub const IS_FEED_INBOX_ITEM_SQL: &str = "(
    es.inbox_state IN ('unread', 'dismissed')
    AND EXISTS (
        SELECT 1 FROM collection_entries ce_fi
        JOIN feed_sources fs_fi ON fs_fi.collection_id = ce_fi.collection_id
        WHERE ce_fi.entry_id = i.id
          AND fs_fi.show_in_inbox = 1
    )
)";

macro_rules! entry_content_type_sql {
    ($entry_alias:literal, $ec_alias:literal) => {
        concat!(
            "COALESCE(",
            $ec_alias,
            ".content_type, CASE ",
            $entry_alias,
            ".kind
    WHEN 'video' THEN 'video'
    WHEN 'paper' THEN 'paper'
    WHEN 'podcast_episode' THEN 'audio'
    ELSE 'article'
END)"
        )
    };
}

/// Canonical SQL expression resolving an entry's effective reader `ContentType` (aliased as `i`
/// with optional `entry_content ec`), mirroring [`EntryKind::default_reader_content_type`].
pub const ENTRY_DEFAULT_CONTENT_TYPE_SQL: &str = entry_content_type_sql!("i", "ec");

/// Shared `LEFT JOIN` resolving primary feed metadata (`fs_primary`, `fe_primary`) for entry alias `i`.
pub const ENTRY_PRIMARY_FEED_JOIN_SQL_I: &str =
    "LEFT JOIN feed_sources fs_primary ON fs_primary.collection_id = (
    SELECT ce_f.collection_id
    FROM collection_entries ce_f
    JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
    WHERE ce_f.entry_id = i.id
    ORDER BY ce_f.added_at ASC, ce_f.collection_id ASC
    LIMIT 1
)
LEFT JOIN entries fe_primary ON fe_primary.id = fs_primary.collection_id";

/// Shared scalar subquery resolving primary remote `audio_url` for entry alias `i`.
pub const ENTRY_AUDIO_URL_SUBQUERY_SQL_I: &str = "(SELECT m.remote_url
 FROM entry_media m
 WHERE m.entry_id = i.id AND m.media_type = 'audio' AND m.remote_url IS NOT NULL
 ORDER BY m.created_at DESC
 LIMIT 1)";

/// Shared scalar expression resolving primary enclosure or metadata `video_url` for entry alias `i`.
pub const ENTRY_VIDEO_URL_SUBQUERY_SQL_I: &str = "COALESCE(
    (SELECT m.remote_url
     FROM entry_media m
     WHERE m.entry_id = i.id
       AND m.media_type = 'video'
       AND m.remote_url IS NOT NULL
       AND m.id LIKE 'enclosure:%'
     ORDER BY m.created_at DESC
     LIMIT 1),
    json_extract(i.metadata_json, '$.video_url')
)";

/// Shared scalar subquery resolving preferred media `duration` (local file first) for entry alias `i`.
pub const ENTRY_DURATION_SUBQUERY_SQL_I: &str = "(SELECT m.duration
 FROM entry_media m
 WHERE m.entry_id = i.id AND m.duration IS NOT NULL
 ORDER BY CASE WHEN m.local_path IS NOT NULL THEN 0 ELSE 1 END ASC, m.created_at DESC
 LIMIT 1)";

macro_rules! is_consumed_entry_sql {
    () => {
        "EXISTS (
    SELECT 1 FROM consumption_log cl_c
    WHERE cl_c.entry_id = e.id AND cl_c.status = 'consumed'
)"
    };
}

macro_rules! active_started_log_sql {
    ($cl_alias:literal, $ab_alias:literal) => {
        concat!(
            $cl_alias,
            ".status = 'started'
              AND NOT EXISTS (
                  SELECT 1 FROM consumption_log ",
            $ab_alias,
            "
                  WHERE ",
            $ab_alias,
            ".entry_id = ",
            $cl_alias,
            ".entry_id
                    AND ",
            $ab_alias,
            ".status = 'abandoned'
                    AND strftime('%Y-%m-%dT%H:%M:%fZ', ",
            $ab_alias,
            ".ts) >= strftime('%Y-%m-%dT%H:%M:%fZ', ",
            $cl_alias,
            ".ts)
              )"
        )
    };
}

macro_rules! engaged_log_sql {
    ($cl_alias:literal, $ab_alias:literal) => {
        concat!(
            "(
          ",
            $cl_alias,
            ".status = 'consumed'
          OR (
              ",
            active_started_log_sql!($cl_alias, $ab_alias),
            "
          )
      )"
        )
    };
}

macro_rules! album_engaged_via_track_sql {
    () => {
        concat!(
            "(e.kind = 'album' AND NOT EXISTS (
    SELECT 1 FROM consumption_log cl_aab
    WHERE cl_aab.entry_id = e.id AND cl_aab.status = 'abandoned'
) AND EXISTS (
    SELECT 1
    FROM collection_entries ce_tr
    JOIN entries e_tr ON e_tr.id = ce_tr.entry_id
    JOIN consumption_log cl_tr ON cl_tr.entry_id = e_tr.id
    WHERE ce_tr.collection_id = e.id
      AND e_tr.kind = 'song'
      AND e_tr.merged_into_id IS NULL
      AND ",
            engaged_log_sql!("cl_tr", "cl_tab"),
            "
))"
        )
    };
}

/// Canonical SQL predicate checking whether an entry (aliased as `e`) has at least one `'consumed'`
/// row in `consumption_log`.
pub const IS_CONSUMED_ENTRY_SQL: &str = is_consumed_entry_sql!();

/// Canonical SQL predicate checking whether an entry (aliased as `e`) has been started (without a
/// superseding `'abandoned'` log) or finished — directly via `consumption_log`, or implicitly for
/// a non-abandoned album via any actively started or finished non-merged child song.
pub const IS_ENGAGED_ENTRY_SQL: &str = concat!(
    "(EXISTS (
    SELECT 1 FROM consumption_log cl_e
    WHERE cl_e.entry_id = e.id
      AND ",
    engaged_log_sql!("cl_e", "cl_ab"),
    "
) OR ",
    album_engaged_via_track_sql!(),
    ")"
);

/// Canonical SQL predicate checking whether an entry (aliased as `e`) is actively started
/// (directly without a superseding `'abandoned'` log, or via an actively started/finished child
/// track on a non-abandoned album) and NOT yet finished (`'consumed'`).
pub const IS_STARTED_ONLY_ENTRY_SQL: &str = concat!(
    "(NOT ",
    is_consumed_entry_sql!(),
    " AND (EXISTS (
    SELECT 1 FROM consumption_log cl_s
    WHERE cl_s.entry_id = e.id
      AND ",
    active_started_log_sql!("cl_s", "cl_ab"),
    "
) OR ",
    album_engaged_via_track_sql!(),
    "))"
);

/// Expands to an SQL expression checking whether `$entry_id_expr` has at least one live
/// (`merged_into_id IS NULL`) 1-hop `'linked'` sibling `$sib_alias` satisfying `$sib_predicate`.
///
/// Split into two covering index-backed `EXISTS` arms (`idx_entry_links_linked_cover` and
/// `idx_entry_links_b_linked_cover`) so SQLite always uses index-only B-tree lookups rather than
/// scanning `entry_links`.
macro_rules! exists_linked_live_sibling_sql {
    ($entry_id_expr:expr, $sib_alias:literal, $sib_extra_joins:literal, $sib_predicate:expr) => {
        concat!(
            "(EXISTS (
                SELECT 1
                FROM entry_links el_sa
                JOIN entries ",
            $sib_alias,
            " ON ",
            $sib_alias,
            ".id = el_sa.entry_b_id ",
            $sib_extra_joins,
            " WHERE el_sa.entry_a_id = ",
            $entry_id_expr,
            "
                  AND el_sa.status = 'linked'
                  AND ",
            $sib_alias,
            ".merged_into_id IS NULL
                  AND ",
            $sib_predicate,
            "
            ) OR EXISTS (
                SELECT 1
                FROM entry_links el_sb
                JOIN entries ",
            $sib_alias,
            " ON ",
            $sib_alias,
            ".id = el_sb.entry_a_id ",
            $sib_extra_joins,
            " WHERE el_sb.entry_b_id = ",
            $entry_id_expr,
            "
                  AND el_sb.status = 'linked'
                  AND ",
            $sib_alias,
            ".merged_into_id IS NULL
                  AND ",
            $sib_predicate,
            "
            ))"
        )
    };
}

/// Primary representative kind rank matching [`roche_core::simulcast::simulcast_primary_rank`]:
/// `podcast_episode` (0) < `article` (1) < `paper` (2) < `video` (3) < other (4).
macro_rules! entry_simulcast_rank_sql {
    ($alias:literal) => {
        concat!(
            "CASE ",
            $alias,
            ".kind
                WHEN 'podcast_episode' THEN 0
                WHEN 'article' THEN 1
                WHEN 'paper' THEN 2
                WHEN 'video' THEN 3
                ELSE 4
            END"
        )
    };
}
pub(crate) use entry_simulcast_rank_sql;

macro_rules! is_simulcast_group_consumed_sql {
    ($entry_id:literal) => {
        concat!(
            "(EXISTS (
                SELECT 1 FROM consumption_log cl_gc
                WHERE cl_gc.entry_id = ",
            $entry_id,
            " AND cl_gc.status = 'consumed'
            ) OR ",
            exists_linked_live_sibling_sql!(
                $entry_id,
                "e_sib",
                "",
                "EXISTS (SELECT 1 FROM consumption_log cl_gcs WHERE cl_gcs.entry_id = e_sib.id AND cl_gcs.status = 'consumed')"
            ),
            ")"
        )
    };
}

macro_rules! is_rebroadcast_only_consumed_sql {
    ($entry_id:literal) => {
        concat!(
            "(EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_nc
                JOIN entries e_rl_nc ON e_rl_nc.id = rl_nc.rebroadcast_entry_id
                WHERE rl_nc.original_entry_id = ",
            $entry_id,
            "
                  AND rl_nc.status = 'linked'
                  AND e_rl_nc.merged_into_id IS NULL
                  AND ",
            is_simulcast_group_consumed_sql!("e_rl_nc.id"),
            "
            ) OR EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_oc
                JOIN entries e_rl_oc ON e_rl_oc.id = rl_oc.original_entry_id
                WHERE rl_oc.rebroadcast_entry_id = ",
            $entry_id,
            "
                  AND rl_oc.status = 'linked'
                  AND rl_oc.has_updates = 0
                  AND e_rl_oc.merged_into_id IS NULL
                  AND ",
            is_simulcast_group_consumed_sql!("e_rl_oc.id"),
            "
            ))"
        )
    };
}

macro_rules! is_group_consumed_sql {
    ($entry_id:literal) => {
        concat!(
            "(",
            is_simulcast_group_consumed_sql!($entry_id),
            " OR ",
            is_rebroadcast_only_consumed_sql!($entry_id),
            " OR ",
            exists_linked_live_sibling_sql!(
                $entry_id,
                "e_sim_rbc",
                "",
                is_rebroadcast_only_consumed_sql!("e_sim_rbc.id")
            ),
            ")"
        )
    };
}

macro_rules! is_simulcast_group_dismissed_sql {
    ($entry_id:literal, $es_alias:literal) => {
        concat!(
            "(COALESCE(",
            $es_alias,
            ".inbox_state, 'none') = 'dismissed' OR ",
            exists_linked_live_sibling_sql!(
                $entry_id,
                "e_sib",
                "JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
                "COALESCE(es_sib.inbox_state, 'none') = 'dismissed'"
            ),
            ")"
        )
    };
}

macro_rules! is_rebroadcast_only_dismissed_sql {
    ($entry_id:literal) => {
        concat!(
            "(EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_nd
                JOIN entries e_rl_nd ON e_rl_nd.id = rl_nd.rebroadcast_entry_id
                LEFT JOIN entry_state es_rl_nd ON es_rl_nd.entry_id = e_rl_nd.id
                WHERE rl_nd.original_entry_id = ",
            $entry_id,
            "
                  AND rl_nd.status = 'linked'
                  AND e_rl_nd.merged_into_id IS NULL
                  AND ",
            is_simulcast_group_dismissed_sql!("e_rl_nd.id", "es_rl_nd"),
            "
            ) OR EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_od
                JOIN entries e_rl_od ON e_rl_od.id = rl_od.original_entry_id
                LEFT JOIN entry_state es_rl_od ON es_rl_od.entry_id = e_rl_od.id
                WHERE rl_od.rebroadcast_entry_id = ",
            $entry_id,
            "
                  AND rl_od.status = 'linked'
                  AND rl_od.has_updates = 0
                  AND e_rl_od.merged_into_id IS NULL
                  AND ",
            is_simulcast_group_dismissed_sql!("e_rl_od.id", "es_rl_od"),
            "
            ))"
        )
    };
}

macro_rules! is_group_dismissed_sql {
    ($entry_id:literal) => {
        concat!(
            "(",
            is_simulcast_group_dismissed_sql!($entry_id, "es"),
            " OR ",
            is_rebroadcast_only_dismissed_sql!($entry_id),
            " OR ",
            exists_linked_live_sibling_sql!(
                $entry_id,
                "e_sim_rbd",
                "",
                is_rebroadcast_only_dismissed_sql!("e_sim_rbd.id")
            ),
            ")"
        )
    };
}

macro_rules! is_shadowed_by_newer_rebroadcast_sql {
    ($alias:literal) => {
        concat!(
            "EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_sh
                JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id
                JOIN entry_state es_rl_sh ON es_rl_sh.entry_id = e_rl_sh.id
                WHERE rl_sh.original_entry_id = ",
            $alias,
            ".id
                  AND rl_sh.status = 'linked'
                  AND e_rl_sh.merged_into_id IS NULL
                  AND es_rl_sh.inbox_state IN ('unread', 'dismissed')
            )"
        )
    };
}

macro_rules! sibling_higher_priority_sql {
    ($alias:literal) => {
        concat!(
            "(",
            $crate::db::entries_core::entry_simulcast_rank_sql!("e_sib"),
            " < ",
            $crate::db::entries_core::entry_simulcast_rank_sql!($alias),
            " OR (",
            $crate::db::entries_core::entry_simulcast_rank_sql!("e_sib"),
            " = ",
            $crate::db::entries_core::entry_simulcast_rank_sql!($alias),
            " AND e_sib.id < ",
            $alias,
            ".id))"
        )
    };
}
pub(crate) use sibling_higher_priority_sql;

macro_rules! sibling_is_feed_inbox_sql {
    () => {
        "(
    es_sib.inbox_state IN ('unread', 'dismissed')
    AND EXISTS (
        SELECT 1 FROM collection_entries ce_sib
        JOIN feed_sources fs_sib ON fs_sib.collection_id = ce_sib.collection_id
        WHERE ce_sib.entry_id = e_sib.id
    )
)"
    };
}
pub(crate) use sibling_is_feed_inbox_sql;

/// Predicate checking whether sibling `e_sib` (joined to `entry_state es_sib`) is a Feed Inbox
/// emission (regardless of `show_in_inbox`).
pub const SIBLING_IS_FEED_INBOX_SQL: &str = sibling_is_feed_inbox_sql!();

/// Predicate checking whether feed sibling `e_sib` does NOT belong to any `show_in_inbox = 1`
/// feed (so a hidden Podcast primary suppresses linked `YouTube` siblings in Global Inbox).
pub const SIBLING_IS_HIDDEN_FEED_SQL: &str = "NOT EXISTS (
    SELECT 1 FROM collection_entries ce_sib_v
    JOIN feed_sources fs_sib_v ON fs_sib_v.collection_id = ce_sib_v.collection_id
    WHERE ce_sib_v.entry_id = e_sib.id
      AND fs_sib_v.show_in_inbox = 1
)";

/// Predicate checking whether sibling `e_sib` has strictly higher simulcast primary priority than
/// entry alias `i`.
pub const SIBLING_HIGHER_PRIORITY_SQL_I: &str = sibling_higher_priority_sql!("i");

macro_rules! is_shadowed_in_global_inbox_sql {
    ($alias:literal) => {
        exists_linked_live_sibling_sql!(
            concat!($alias, ".id"),
            "e_sib",
            "JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
            concat!(
                sibling_higher_priority_sql!($alias),
                " AND es_sib.inbox_state IN ('unread', 'dismissed')
                  AND EXISTS (
                      SELECT 1 FROM collection_entries ce_sib
                      JOIN feed_sources fs_sib ON fs_sib.collection_id = ce_sib.collection_id
                      WHERE ce_sib.entry_id = e_sib.id
                  )"
            )
        )
    };
}

macro_rules! entry_has_audio_sql {
    ($entry_alias:literal, $ec_alias:literal) => {
        concat!(
            "(COALESCE(",
            $ec_alias,
            ".content_type, CASE ",
            $entry_alias,
            ".kind WHEN 'podcast_episode' THEN 'audio' ELSE 'article' END) = 'audio'
             OR EXISTS (
                 SELECT 1 FROM entry_media m_saud
                 WHERE m_saud.entry_id = ",
            $entry_alias,
            ".id
                   AND m_saud.media_type = 'audio'
                   AND (m_saud.remote_url IS NOT NULL OR m_saud.local_path IS NOT NULL)
             ))"
        )
    };
}

macro_rules! entry_has_video_sql {
    ($entry_alias:literal, $ec_alias:literal) => {
        concat!(
            "(COALESCE(",
            $ec_alias,
            ".content_type, CASE ",
            $entry_alias,
            ".kind
                 WHEN 'video' THEN 'video'
                 WHEN 'paper' THEN 'paper'
                 WHEN 'podcast_episode' THEN 'audio'
                 ELSE 'article'
             END) = 'video'
             OR ",
            $entry_alias,
            ".kind = 'video'
             OR EXISTS (
                 SELECT 1 FROM entry_media m_svid
                 WHERE m_svid.entry_id = ",
            $entry_alias,
            ".id
                   AND m_svid.media_type = 'video'
                   AND (m_svid.remote_url IS NOT NULL OR m_svid.local_path IS NOT NULL)
             )
             OR TRIM(COALESCE(json_extract(",
            $entry_alias,
            ".metadata_json, '$.video_url'), '')) != '')"
        )
    };
}

/// Simulcast-only group `'consumed'` predicate (ignores `rebroadcast_links` so rebroadcast scans
/// can inspect pre-chain consumption state without self-referential recursion).
pub const IS_SIMULCAST_GROUP_CONSUMED_SQL_I: &str = is_simulcast_group_consumed_sql!("i.id");

/// Simulcast-only group `'dismissed'` predicate (ignores `rebroadcast_links`).
pub const IS_SIMULCAST_GROUP_DISMISSED_SQL_I: &str =
    is_simulcast_group_dismissed_sql!("i.id", "es");

/// Fused correlated `WHERE` predicate for Global Inbox Unread (`FROM entry_state es CROSS JOIN
/// entries i ON i.id = es.entry_id`) matching [`crate::db::group_state_cte::CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL`]
/// row-for-row without materializing the 10 link-graph CTEs on bounded early-page queries.
///
/// Fuses dismissal, consumption, and shadowing per edge-table direction (`rebroadcast_links`
/// original/rebroadcast, `entry_links` a/b) so unlinked entries (>95% of inbox rows) execute at
/// most 4 empty B-tree probes and skip all nested 2-hop subqueries.
macro_rules! corr_sim_peer_handled_sql {
    ($peer_id:literal) => {
        concat!(
            "(EXISTS (
                SELECT 1
                FROM entry_links el_pa
                JOIN entries e_ps ON e_ps.id = el_pa.entry_b_id
                LEFT JOIN entry_state es_ps ON es_ps.entry_id = e_ps.id
                WHERE el_pa.entry_a_id = ",
            $peer_id,
            "
                  AND el_pa.status = 'linked'
                  AND e_ps.merged_into_id IS NULL
                  AND (
                      COALESCE(es_ps.inbox_state, 'none') = 'dismissed'
                      OR EXISTS (
                          SELECT 1 FROM consumption_log cl_ps
                          WHERE cl_ps.entry_id = e_ps.id AND cl_ps.status = 'consumed'
                      )
                  )
            ) OR EXISTS (
                SELECT 1
                FROM entry_links el_pb
                JOIN entries e_ps ON e_ps.id = el_pb.entry_a_id
                LEFT JOIN entry_state es_ps ON es_ps.entry_id = e_ps.id
                WHERE el_pb.entry_b_id = ",
            $peer_id,
            "
                  AND el_pb.status = 'linked'
                  AND e_ps.merged_into_id IS NULL
                  AND (
                      COALESCE(es_ps.inbox_state, 'none') = 'dismissed'
                      OR EXISTS (
                          SELECT 1 FROM consumption_log cl_ps
                          WHERE cl_ps.entry_id = e_ps.id AND cl_ps.status = 'consumed'
                      )
                  )
            ))"
        )
    };
}

macro_rules! corr_reb_handled_sql {
    ($entry_id:literal, $newer_state_check:literal) => {
        concat!(
            "(EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_rn
                JOIN entries e_rn ON e_rn.id = rl_rn.rebroadcast_entry_id
                LEFT JOIN entry_state es_rn ON es_rn.entry_id = e_rn.id
                WHERE rl_rn.original_entry_id = ",
            $entry_id,
            "
                  AND rl_rn.status = 'linked'
                  AND e_rn.merged_into_id IS NULL
                  AND (",
            $newer_state_check,
            "
                      OR EXISTS (
                          SELECT 1 FROM consumption_log cl_rn
                          WHERE cl_rn.entry_id = e_rn.id AND cl_rn.status = 'consumed'
                      )
                      OR ",
            corr_sim_peer_handled_sql!("e_rn.id"),
            "
                  )
            ) OR EXISTS (
                SELECT 1
                FROM rebroadcast_links rl_ro
                JOIN entries e_ro ON e_ro.id = rl_ro.original_entry_id
                LEFT JOIN entry_state es_ro ON es_ro.entry_id = e_ro.id
                WHERE rl_ro.rebroadcast_entry_id = ",
            $entry_id,
            "
                  AND rl_ro.status = 'linked'
                  AND rl_ro.has_updates = 0
                  AND e_ro.merged_into_id IS NULL
                  AND (
                      COALESCE(es_ro.inbox_state, 'none') = 'dismissed'
                      OR EXISTS (
                          SELECT 1 FROM consumption_log cl_ro
                          WHERE cl_ro.entry_id = e_ro.id AND cl_ro.status = 'consumed'
                      )
                      OR ",
            corr_sim_peer_handled_sql!("e_ro.id"),
            "
                  )
            ))"
        )
    };
}

macro_rules! global_inbox_unread_corr_probes_sql {
    () => {
        concat!(
            "NOT EXISTS (
          SELECT 1 FROM consumption_log cl_gc
          WHERE cl_gc.entry_id = i.id AND cl_gc.status = 'consumed'
      )
      AND EXISTS (
          SELECT 1 FROM collection_entries ce_fi
          JOIN feed_sources fs_fi ON fs_fi.collection_id = ce_fi.collection_id
          WHERE ce_fi.entry_id = i.id
            AND fs_fi.show_in_inbox = 1
      )
      AND NOT ",
            corr_reb_handled_sql!(
                "i.id",
                "COALESCE(es_rn.inbox_state, 'none') IN ('unread', 'dismissed')"
            ),
            "
      AND NOT ",
            exists_linked_live_sibling_sql!(
                "i.id",
                "e_sib",
                "LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
                concat!(
                    "(COALESCE(es_sib.inbox_state, 'none') = 'dismissed'
              OR EXISTS (
                  SELECT 1 FROM consumption_log cl_sib
                  WHERE cl_sib.entry_id = e_sib.id AND cl_sib.status = 'consumed'
              )
              OR (",
                    sibling_is_feed_inbox_sql!(),
                    " AND ",
                    sibling_higher_priority_sql!("i"),
                    ")
              OR ",
                    corr_reb_handled_sql!(
                        "e_sib.id",
                        "COALESCE(es_rn.inbox_state, 'none') = 'dismissed'"
                    ),
                    ")"
                )
            )
        )
    };
}

/// Correlated probe tail of [`GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL`] (assumes the caller already
/// enforces `es.inbox_state = 'unread' AND i.merged_into_id IS NULL`), allowing cheap/selective
/// format predicates (`content_type`, `podcast_only`, `has_audio`) to run before link probes.
pub const GLOBAL_INBOX_UNREAD_CORR_PROBES_SQL: &str = global_inbox_unread_corr_probes_sql!();

pub const GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL: &str = concat!(
    "es.inbox_state = 'unread'
      AND i.merged_into_id IS NULL
      AND ",
    global_inbox_unread_corr_probes_sql!()
);

/// Fused correlated unread predicate for feed-scoped views (assumes the caller already enforces
/// feed membership, `es.inbox_state = 'unread'`, and `i.merged_into_id IS NULL`).
///
/// Mirrors [`GLOBAL_INBOX_UNREAD_CORR_PROBES_SQL`] with one deliberate difference: per-feed views
/// NEVER apply Global Inbox simulcast shadowing (only cross-sibling consumption/dismissal and
/// same-feed rebroadcast shadowing/consumption/dismissal).
pub const FEED_INBOX_UNREAD_CORR_PROBES_SQL: &str = concat!(
    "NOT EXISTS (
          SELECT 1 FROM consumption_log cl_gc
          WHERE cl_gc.entry_id = i.id AND cl_gc.status = 'consumed'
      )
      AND NOT ",
    corr_reb_handled_sql!("i.id", "COALESCE(es_rn.inbox_state, 'none') IN ('unread', 'dismissed')"),
    "
      AND NOT ",
    exists_linked_live_sibling_sql!(
        "i.id",
        "e_sib",
        "LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
        concat!(
            "(COALESCE(es_sib.inbox_state, 'none') = 'dismissed'
              OR EXISTS (
                  SELECT 1 FROM consumption_log cl_sib
                  WHERE cl_sib.entry_id = e_sib.id AND cl_sib.status = 'consumed'
              )
              OR ",
            corr_reb_handled_sql!("e_sib.id", "COALESCE(es_rn.inbox_state, 'none') = 'dismissed'"),
            ")"
        )
    )
);

/// Fused correlated predicate equivalent to
/// `NOT IS_GROUP_CONSUMED_SQL_I AND NOT IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I`, halving `entry_links`
/// probes on bounded Global Inbox Dismissed queries.
pub const GLOBAL_INBOX_NOT_CONSUMED_OR_SHADOWED_CORR_SQL: &str = concat!(
    "NOT EXISTS (
          SELECT 1 FROM consumption_log cl_gc
          WHERE cl_gc.entry_id = i.id AND cl_gc.status = 'consumed'
      )
      AND NOT ",
    is_rebroadcast_only_consumed_sql!("i.id"),
    "
      AND NOT ",
    exists_linked_live_sibling_sql!(
        "i.id",
        "e_sib",
        "LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
        concat!(
            "(EXISTS (
                  SELECT 1 FROM consumption_log cl_sib
                  WHERE cl_sib.entry_id = e_sib.id AND cl_sib.status = 'consumed'
              )
              OR (",
            sibling_is_feed_inbox_sql!(),
            " AND ",
            sibling_higher_priority_sql!("i"),
            ")
              OR ",
            is_rebroadcast_only_consumed_sql!("e_sib.id"),
            ")"
        )
    )
);

/// Group-aware `'consumed'` predicate for entry alias `i`: true if `i`, a live 1-hop simulcast
/// sibling, a newer linked rebroadcast edition (or its simulcast sibling), or an older linked
/// original edition with `has_updates = 0` (or its simulcast sibling) has a `'consumed'` log.
pub const IS_GROUP_CONSUMED_SQL_I: &str = is_group_consumed_sql!("i.id");
/// Same as [`IS_GROUP_CONSUMED_SQL_I`] for entry alias `e`.
pub const IS_GROUP_CONSUMED_SQL_E: &str = is_group_consumed_sql!("e.id");

/// Group-aware `'dismissed'` predicate for entry alias `i` (joined to `entry_state es`): true if
/// `i`, a live 1-hop simulcast sibling, a newer linked rebroadcast edition (or its simulcast
/// sibling), or an older linked original edition with `has_updates = 0` (or its simulcast sibling)
/// has `entry_state.inbox_state = 'dismissed'`.
pub const IS_GROUP_DISMISSED_SQL_I: &str = is_group_dismissed_sql!("i.id");
/// Same as [`IS_GROUP_DISMISSED_SQL_I`] for entry alias `e` (joined to `entry_state es`).
pub const IS_GROUP_DISMISSED_SQL_E: &str = is_group_dismissed_sql!("e.id");

/// Rebroadcast shadowing predicate for entry alias `i`: true iff `i` has a newer live `'linked'`
/// rebroadcast edition in Inbox (`unread` or `dismissed`), hiding the superseded older edition
/// from Global Inbox, Feed Unread, unread counts, and batch-dismiss counts.
pub const IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I: &str = is_shadowed_by_newer_rebroadcast_sql!("i");
/// Same as [`IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I`] for entry alias `e`.
#[cfg(test)]
pub const IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_E: &str = is_shadowed_by_newer_rebroadcast_sql!("e");

/// Effective read/playback progress for entry alias `i`: preserves `i`'s own progress and carries
/// partial resume progress (`0 < progress < 1`) across un-updated (`has_updates = 0`) live linked
/// rebroadcast editions ordered by `interaction_updated_at` recency so seeking backwards,
/// restarting, or unfinishing on a newer edition is never snapped back by an older edition.
pub const EFFECTIVE_READ_PROGRESS_SQL_I: &str = "CASE
    WHEN COALESCE(es.progress, 0.0) >= 1.0 THEN COALESCE(es.progress, 0.0)
    ELSE COALESCE((
        SELECT rp.progress
        FROM (
            SELECT COALESCE(es_rp1.progress, 0.0) AS progress,
                   strftime('%Y-%m-%dT%H:%M:%fZ', es_rp1.interaction_updated_at) AS ts,
                   e_rp1.id AS id
            FROM rebroadcast_links rl_rp1
            JOIN entries e_rp1 ON e_rp1.id = rl_rp1.rebroadcast_entry_id
            JOIN entry_state es_rp1 ON es_rp1.entry_id = e_rp1.id
            WHERE rl_rp1.original_entry_id = i.id
              AND rl_rp1.status = 'linked'
              AND rl_rp1.has_updates = 0
              AND e_rp1.merged_into_id IS NULL
              AND COALESCE(es_rp1.progress, 0.0) > 0.0
              AND COALESCE(es_rp1.progress, 0.0) < 1.0
            UNION ALL
            SELECT COALESCE(es_rp2.progress, 0.0) AS progress,
                   strftime('%Y-%m-%dT%H:%M:%fZ', es_rp2.interaction_updated_at) AS ts,
                   e_rp2.id AS id
            FROM rebroadcast_links rl_rp2
            JOIN entries e_rp2 ON e_rp2.id = rl_rp2.original_entry_id
            JOIN entry_state es_rp2 ON es_rp2.entry_id = e_rp2.id
            WHERE rl_rp2.rebroadcast_entry_id = i.id
              AND rl_rp2.status = 'linked'
              AND rl_rp2.has_updates = 0
              AND e_rp2.merged_into_id IS NULL
              AND COALESCE(es_rp2.progress, 0.0) > 0.0
              AND COALESCE(es_rp2.progress, 0.0) < 1.0
        ) rp
        WHERE COALESCE(es.progress, 0.0) <= 0.0
        OR (
            es.interaction_updated_at IS NULL
            AND (
                rp.ts IS NOT NULL
                OR rp.progress > COALESCE(es.progress, 0.0)
            )
        ) OR (
            es.interaction_updated_at IS NOT NULL
            AND rp.ts IS NOT NULL
            AND (
                rp.ts > strftime('%Y-%m-%dT%H:%M:%fZ', es.interaction_updated_at)
                OR (
                    rp.ts = strftime('%Y-%m-%dT%H:%M:%fZ', es.interaction_updated_at)
                    AND rp.progress > COALESCE(es.progress, 0.0)
                )
            )
        )
        ORDER BY rp.ts DESC NULLS LAST, rp.progress DESC, rp.id ASC
        LIMIT 1
    ), COALESCE(es.progress, 0.0))
END";

/// True iff entry alias `i` is either a matched newer rebroadcast edition (`rebroadcast_links`)
/// or carries an active standalone self-declared rebroadcast cue (`rebroadcast_cues`) when not
/// already actively linked in `rebroadcast_links`.
pub const IS_REBROADCAST_SQL_I: &str = "(
    EXISTS (
        SELECT 1
        FROM rebroadcast_links rl_rb
        JOIN entries e_rl_rb ON e_rl_rb.id = rl_rb.original_entry_id
        WHERE rl_rb.rebroadcast_entry_id = i.id
          AND rl_rb.status = 'linked'
          AND e_rl_rb.merged_into_id IS NULL
    )
    OR (
        EXISTS (
            SELECT 1
            FROM rebroadcast_cues rc_rb
            WHERE rc_rb.entry_id = i.id
              AND rc_rb.status = 'detected'
        )
        AND NOT EXISTS (
            SELECT 1
            FROM rebroadcast_links rl_rbg1
            JOIN entries e_rl_rbg1 ON e_rl_rbg1.id = rl_rbg1.rebroadcast_entry_id
            WHERE rl_rbg1.original_entry_id = i.id
              AND rl_rbg1.status = 'linked'
              AND e_rl_rbg1.merged_into_id IS NULL
        )
        AND NOT EXISTS (
            SELECT 1
            FROM rebroadcast_links rl_rbg2
            JOIN entries e_rl_rbg2 ON e_rl_rbg2.id = rl_rbg2.original_entry_id
            WHERE rl_rbg2.rebroadcast_entry_id = i.id
              AND rl_rbg2.status = 'linked'
              AND e_rl_rbg2.merged_into_id IS NULL
        )
    )
)";

/// True iff entry alias `i` is a rebroadcast carrying updates (either a linked rebroadcast edge
/// with `has_updates = 1` or a detected standalone cue with `has_updates = 1` when unlinked).
pub const IS_UPDATED_REBROADCAST_SQL_I: &str = "(
    EXISTS (
        SELECT 1
        FROM rebroadcast_links rl_ru
        JOIN entries e_rl_ru ON e_rl_ru.id = rl_ru.original_entry_id
        WHERE rl_ru.rebroadcast_entry_id = i.id
          AND rl_ru.status = 'linked'
          AND rl_ru.has_updates = 1
          AND e_rl_ru.merged_into_id IS NULL
    )
    OR (
        EXISTS (
            SELECT 1
            FROM rebroadcast_cues rc_ru
            WHERE rc_ru.entry_id = i.id
              AND rc_ru.status = 'detected'
              AND rc_ru.has_updates = 1
        )
        AND NOT EXISTS (
            SELECT 1
            FROM rebroadcast_links rl_rug1
            JOIN entries e_rl_rug1 ON e_rl_rug1.id = rl_rug1.rebroadcast_entry_id
            WHERE rl_rug1.original_entry_id = i.id
              AND rl_rug1.status = 'linked'
              AND e_rl_rug1.merged_into_id IS NULL
        )
        AND NOT EXISTS (
            SELECT 1
            FROM rebroadcast_links rl_rug2
            JOIN entries e_rl_rug2 ON e_rl_rug2.id = rl_rug2.original_entry_id
            WHERE rl_rug2.rebroadcast_entry_id = i.id
              AND rl_rug2.status = 'linked'
              AND e_rl_rug2.merged_into_id IS NULL
        )
    )
)";

/// Total number of live editions in `i`'s rebroadcast chain (0 if `i` has no active linked
/// rebroadcast edges; `1 + linked_editions` when linked).
pub const REBROADCAST_EDITION_COUNT_SQL_I: &str = "CASE
    WHEN EXISTS (
        SELECT 1 FROM rebroadcast_links rl_ec1
        JOIN entries e_ec1 ON e_ec1.id = rl_ec1.rebroadcast_entry_id
        WHERE rl_ec1.original_entry_id = i.id AND rl_ec1.status = 'linked' AND e_ec1.merged_into_id IS NULL
    ) OR EXISTS (
        SELECT 1 FROM rebroadcast_links rl_ec2
        JOIN entries e_ec2 ON e_ec2.id = rl_ec2.original_entry_id
        WHERE rl_ec2.rebroadcast_entry_id = i.id AND rl_ec2.status = 'linked' AND e_ec2.merged_into_id IS NULL
    ) THEN 1
        + (SELECT COUNT(*)
           FROM rebroadcast_links rl_eca
           JOIN entries e_eca ON e_eca.id = rl_eca.rebroadcast_entry_id
           WHERE rl_eca.original_entry_id = i.id AND rl_eca.status = 'linked' AND e_eca.merged_into_id IS NULL)
        + (SELECT COUNT(*)
           FROM rebroadcast_links rl_ecb
           JOIN entries e_ecb ON e_ecb.id = rl_ecb.original_entry_id
           WHERE rl_ecb.rebroadcast_entry_id = i.id AND rl_ecb.status = 'linked' AND e_ecb.merged_into_id IS NULL)
    ELSE 0
END";

/// Global Inbox shadowing predicate for entry alias `i`: true iff `i` has a live 1-hop `'linked'`
/// Feed Inbox sibling (`es_sib.inbox_state IN ('unread', 'dismissed')` belonging to at least one
/// `feed_sources` row) with strictly smaller `(simulcast_primary_rank(kind), id)`.
///
/// Intentionally does NOT require `show_in_inbox = 1` on `e_sib` so a hidden Podcast primary
/// suppresses its linked `YouTube` sibling in Global Inbox while remaining browsable per-feed and
/// in Audio Up Next; manually saved Want items (`inbox_state = 'none'`) can never shadow Feed Inbox
/// emissions.
pub const IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I: &str = is_shadowed_in_global_inbox_sql!("i");
/// Same as [`IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I`] for entry alias `e`.
#[cfg(test)]
pub const IS_SHADOWED_IN_GLOBAL_INBOX_SQL_E: &str = is_shadowed_in_global_inbox_sql!("e");

/// Single-entry audio capability predicate for entry alias `i` (joined to `entry_content ec`).
pub const HAS_AUDIO_SELF_SQL_I: &str = entry_has_audio_sql!("i", "ec");

/// Linked-sibling audio capability predicate for entry alias `i`.
pub const HAS_LINKED_AUDIO_SQL_I: &str = exists_linked_live_sibling_sql!(
    "i.id",
    "e_sib",
    "LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id",
    entry_has_audio_sql!("e_sib", "ec_sib")
);

/// Linked-sibling video capability predicate for entry alias `i`.
pub const HAS_LINKED_VIDEO_SQL_I: &str = exists_linked_live_sibling_sql!(
    "i.id",
    "e_sib",
    "LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id",
    entry_has_video_sql!("e_sib", "ec_sib")
);

/// Linked-sibling article content-type predicate for entry alias `i`.
pub const HAS_LINKED_ARTICLE_SQL_I: &str = exists_linked_live_sibling_sql!(
    "i.id",
    "e_sib",
    "LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id",
    concat!(entry_content_type_sql!("e_sib", "ec_sib"), " = 'article'")
);

/// Linked-sibling paper content-type predicate for entry alias `i`.
pub const HAS_LINKED_PAPER_SQL_I: &str = exists_linked_live_sibling_sql!(
    "i.id",
    "e_sib",
    "LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id",
    concat!(entry_content_type_sql!("e_sib", "ec_sib"), " = 'paper'")
);

/// Linked-sibling PDF content-type predicate for entry alias `i`.
pub const HAS_LINKED_PDF_SQL_I: &str = exists_linked_live_sibling_sql!(
    "i.id",
    "e_sib",
    "LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id",
    concat!(entry_content_type_sql!("e_sib", "ec_sib"), " = 'pdf'")
);

/// Linked-sibling EPUB content-type predicate for entry alias `i`.
pub const HAS_LINKED_EPUB_SQL_I: &str = exists_linked_live_sibling_sql!(
    "i.id",
    "e_sib",
    "LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id",
    concat!(entry_content_type_sql!("e_sib", "ec_sib"), " = 'epub'")
);

/// Returns the linked-sibling SQL capability predicate for any [`ContentType`] on entry alias `i`.
#[must_use]
pub const fn has_linked_content_type_sql_i(ct: ContentType) -> &'static str {
    match ct {
        ContentType::Video => HAS_LINKED_VIDEO_SQL_I,
        ContentType::Audio => HAS_LINKED_AUDIO_SQL_I,
        ContentType::Article => HAS_LINKED_ARTICLE_SQL_I,
        ContentType::Paper => HAS_LINKED_PAPER_SQL_I,
        ContentType::Pdf => HAS_LINKED_PDF_SQL_I,
        ContentType::Epub => HAS_LINKED_EPUB_SQL_I,
    }
}

/// Linked-sibling podcast episode predicate for entry alias `i`.
pub const HAS_LINKED_PODCAST_SQL_I: &str =
    exists_linked_live_sibling_sql!("i.id", "e_sib", "", "e_sib.kind = 'podcast_episode'");

/// Exact count of live 1-hop `'linked'` siblings for entry alias `i`.
pub const LINKED_SIBLING_COUNT_SQL_I: &str = "(
    (SELECT COUNT(*)
     FROM entry_links el_ca
     JOIN entries e_ca ON e_ca.id = el_ca.entry_b_id
     WHERE el_ca.entry_a_id = i.id
       AND el_ca.status = 'linked'
       AND e_ca.merged_into_id IS NULL)
    +
    (SELECT COUNT(*)
     FROM entry_links el_cb
     JOIN entries e_cb ON e_cb.id = el_cb.entry_a_id
     WHERE el_cb.entry_b_id = i.id
       AND el_cb.status = 'linked'
       AND e_cb.merged_into_id IS NULL)
)";

/// Canonical SQL predicate matching unread, non-dismissed, non-consumed, non-rebroadcast-shadowed
/// inbox items (aliased as `e` joined to `entry_state es`), respecting simulcast and directional
/// rebroadcast completion/dismissal.
pub const IS_UNREAD_INBOX_ENTRY_SQL: &str = concat!(
    "(es.inbox_state = 'unread' AND NOT ",
    is_group_dismissed_sql!("e.id"),
    " AND NOT ",
    is_group_consumed_sql!("e.id"),
    " AND NOT ",
    is_shadowed_by_newer_rebroadcast_sql!("e"),
    ")"
);

macro_rules! want_to_read_collection_id_literal {
    () => {
        "2ef71101-a716-5331-9515-cb7b5ce8b3c3"
    };
}

// Compile-time guarantee that `in_any_want_queue_sql!` never drifts from
// `roche_core::identity::WANT_TO_READ_COLLECTION_ID`.
const _: () = {
    let expected = WANT_TO_READ_COLLECTION_ID.as_bytes();
    let literal = want_to_read_collection_id_literal!().as_bytes();
    assert!(
        expected.len() == literal.len(),
        "want_to_read_collection_id_literal! must match roche_core::identity::WANT_TO_READ_COLLECTION_ID"
    );
    let mut i = 0;
    while i < expected.len() {
        assert!(
            expected[i] == literal[i],
            "want_to_read_collection_id_literal! must match roche_core::identity::WANT_TO_READ_COLLECTION_ID"
        );
        i += 1;
    }
};

macro_rules! in_any_want_queue_sql {
    ($entry_expr:literal) => {
        concat!(
            "EXISTS (
                SELECT 1 FROM collection_entries ce_w
                LEFT JOIN collection_specs cs_w ON cs_w.collection_id = ce_w.collection_id
                WHERE ce_w.entry_id = ",
            $entry_expr,
            " AND (ce_w.collection_id = '",
            want_to_read_collection_id_literal!(),
            "'
                   OR cs_w.collection_role = 'want')
            )"
        )
    };
}

/// Canonical SQL predicate checking whether `i.id` belongs to the unified `Queue`
/// (`want:read` or any `collection_role = 'want'` collection).
pub const IS_IN_ANY_WANT_QUEUE_SQL_I: &str = in_any_want_queue_sql!("i.id");
/// Same as [`IS_IN_ANY_WANT_QUEUE_SQL_I`] for table alias `e`.
pub const IS_IN_ANY_WANT_QUEUE_SQL_E: &str = in_any_want_queue_sql!("e.id");
/// Same as [`IS_IN_ANY_WANT_QUEUE_SQL_I`] for linked sibling alias `e_sib`.
pub const IS_IN_ANY_WANT_QUEUE_SQL_SIB: &str = in_any_want_queue_sql!("e_sib.id");

macro_rules! up_next_collection_id_literal {
    () => {
        "3864ff37-5ed3-5256-9380-f85ff8054f1c"
    };
}
pub(crate) use up_next_collection_id_literal;

macro_rules! in_progress_min_progress_sql_literal {
    () => {
        "0.03"
    };
}
pub(crate) use in_progress_min_progress_sql_literal;

macro_rules! reader_auto_read_threshold_sql_literal {
    () => {
        "0.98"
    };
}
pub(crate) use reader_auto_read_threshold_sql_literal;

// Compile-time guarantees that SQL literal constants never drift from `roche_core` domain/identity
// constants.
const _: () = {
    let expected = UP_NEXT_COLLECTION_ID.as_bytes();
    let literal = up_next_collection_id_literal!().as_bytes();
    assert!(
        expected.len() == literal.len(),
        "up_next_collection_id_literal! must match roche_core::identity::UP_NEXT_COLLECTION_ID"
    );
    let mut i = 0;
    while i < expected.len() {
        assert!(
            expected[i] == literal[i],
            "up_next_collection_id_literal! must match roche_core::identity::UP_NEXT_COLLECTION_ID"
        );
        i += 1;
    }

    assert!(
        IN_PROGRESS_MIN_PROGRESS.to_bits() == 0.03_f64.to_bits(),
        "in_progress_min_progress_sql_literal! must match roche_core::domain::IN_PROGRESS_MIN_PROGRESS"
    );
    assert!(
        READER_AUTO_READ_THRESHOLD.to_bits() == 0.98_f64.to_bits(),
        "reader_auto_read_threshold_sql_literal! must match roche_core::domain::READER_AUTO_READ_THRESHOLD"
    );
};

macro_rules! is_in_progress_fraction_sql {
    ($es_alias:literal) => {
        concat!(
            "(COALESCE(",
            $es_alias,
            ".progress, 0.0) >= ",
            in_progress_min_progress_sql_literal!(),
            " AND COALESCE(",
            $es_alias,
            ".progress, 0.0) < ",
            reader_auto_read_threshold_sql_literal!(),
            ")"
        )
    };
}

macro_rules! started_log_not_superseded_sql {
    ($cl_alias:literal, $sup_alias:literal) => {
        concat!(
            "NOT EXISTS (
                  SELECT 1 FROM consumption_log ",
            $sup_alias,
            "
                  WHERE ",
            $sup_alias,
            ".entry_id = ",
            $cl_alias,
            ".entry_id
                    AND ",
            $sup_alias,
            ".status IN ('consumed', 'abandoned')
                    AND strftime('%Y-%m-%dT%H:%M:%fZ', ",
            $sup_alias,
            ".ts) >= strftime('%Y-%m-%dT%H:%M:%fZ', ",
            $cl_alias,
            ".ts)
              )"
        )
    };
}
pub(crate) use started_log_not_superseded_sql;

macro_rules! has_active_started_log_sql {
    ($entry_id_expr:literal, $cl_alias:literal, $sup_alias:literal) => {
        concat!(
            "EXISTS (
                SELECT 1 FROM consumption_log ",
            $cl_alias,
            " WHERE ",
            $cl_alias,
            ".entry_id = ",
            $entry_id_expr,
            " AND ",
            $cl_alias,
            ".status = 'started'
              AND ",
            started_log_not_superseded_sql!($cl_alias, $sup_alias),
            "
            )"
        )
    };
}

macro_rules! in_up_next_queue_sql {
    ($entry_expr:literal, $ce_alias:literal) => {
        concat!(
            "EXISTS (
                SELECT 1 FROM collection_entries ",
            $ce_alias,
            " WHERE ",
            $ce_alias,
            ".collection_id = '",
            up_next_collection_id_literal!(),
            "' AND ",
            $ce_alias,
            ".entry_id = ",
            $entry_expr,
            "
            )"
        )
    };
}

/// Canonical SQL predicate checking whether an entry (aliased as `e`, joined to `entry_state es`)
/// is protected from batch dismiss:
/// - In progress (`IN_PROGRESS_MIN_PROGRESS <= progress < READER_AUTO_READ_THRESHOLD`) on self,
///   any live 1-hop `'linked'` simulcast sibling, any live non-dismissed older rebroadcast edition
///   (regardless of `has_updates`, since dismissing `e` would satisfy the older edition and hide
///   it from In Progress), or any live un-updated (`has_updates = 0`) newer rebroadcast edition,
/// - Has an active `'started'` log (not superseded by `'consumed'` or `'abandoned'`) on self,
///   any live 1-hop `'linked'` simulcast sibling, any live non-dismissed older rebroadcast
///   edition, or any live un-updated newer rebroadcast edition,
/// - Belongs to Audio Up Next (`UP_NEXT_COLLECTION_ID`) on self, any live 1-hop `'linked'`
///   simulcast sibling, or any rebroadcast edition that dismissing `e` would satisfy (older
///   editions or un-updated newer editions).
pub const IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E: &str = concat!(
    "(",
    is_in_progress_fraction_sql!("es"),
    " OR ",
    has_active_started_log_sql!("e.id", "cl_ps", "cl_ps_sup"),
    " OR ",
    in_up_next_queue_sql!("e.id", "ce_up"),
    " OR ",
    exists_linked_live_sibling_sql!(
        "e.id",
        "e_sib",
        "LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
        concat!(
            "(",
            is_in_progress_fraction_sql!("es_sib"),
            " OR ",
            has_active_started_log_sql!("e_sib.id", "cl_ps_sib", "cl_ps_sib_sup"),
            " OR ",
            in_up_next_queue_sql!("e_sib.id", "ce_up_sib"),
            ")"
        )
    ),
    " OR EXISTS (
        SELECT 1
        FROM rebroadcast_links rl_pr1
        JOIN entries e_pr1 ON e_pr1.id = rl_pr1.original_entry_id
        LEFT JOIN entry_state es_pr1 ON es_pr1.entry_id = e_pr1.id
        WHERE rl_pr1.rebroadcast_entry_id = e.id
          AND rl_pr1.status = 'linked'
          AND e_pr1.merged_into_id IS NULL
          AND (
              ",
    in_up_next_queue_sql!("e_pr1.id", "ce_up_pr1"),
    " OR (
                  COALESCE(es_pr1.inbox_state, 'none') != 'dismissed' AND (
                      ",
    is_in_progress_fraction_sql!("es_pr1"),
    " OR ",
    has_active_started_log_sql!("e_pr1.id", "cl_ps_pr1", "cl_ps_pr1_sup"),
    "
                  )
              )
          )
    )",
    " OR EXISTS (
        SELECT 1
        FROM rebroadcast_links rl_pr2
        JOIN entries e_pr2 ON e_pr2.id = rl_pr2.rebroadcast_entry_id
        LEFT JOIN entry_state es_pr2 ON es_pr2.entry_id = e_pr2.id
        WHERE rl_pr2.original_entry_id = e.id
          AND rl_pr2.status = 'linked'
          AND rl_pr2.has_updates = 0
          AND e_pr2.merged_into_id IS NULL
          AND (
              ",
    in_up_next_queue_sql!("e_pr2.id", "ce_up_pr2"),
    " OR ",
    is_in_progress_fraction_sql!("es_pr2"),
    " OR ",
    has_active_started_log_sql!("e_pr2.id", "cl_ps_pr2", "cl_ps_pr2_sup"),
    "
          )
    )",
    ")"
);

const INSERT_ENTRY_SQL: &str = "INSERT INTO entries
    (id, kind, title, creators_json, url, url_match_key, published_at, release_year, summary,
     thumbnail_url, metadata_json, merged_into_id, created_at, updated_at, hlc)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

const INSERT_ENTRY_OR_IGNORE_SQL: &str = "INSERT OR IGNORE INTO entries
    (id, kind, title, creators_json, url, url_match_key, published_at, release_year, summary,
     thumbnail_url, metadata_json, merged_into_id, created_at, updated_at, hlc)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

/// Canonical parameter bundle for inserting a new row into the unified `entries` table.
#[derive(Debug, Clone, Copy)]
pub struct EntryInsertParams<'a> {
    pub id: &'a str,
    pub kind: EntryKind,
    pub title: &'a str,
    pub creators_json: &'a str,
    pub url: Option<&'a str>,
    /// When `true`, leaves `entries.url_match_key` as `NULL` (used for podcast episodes whose
    /// `url` is a shared show homepage rather than an episode-unique permalink).
    pub skip_url_match_key: bool,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<&'a str>,
    pub thumbnail_url: Option<&'a str>,
    pub metadata_json: &'a str,
    pub merged_into_id: Option<&'a str>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub hlc: Option<&'a str>,
}

impl<'a> EntryInsertParams<'a> {
    /// Constructs an entry insert payload with canonical defaults (`creators_json = "[]"`,
    /// `metadata_json = "{}"`, no optional metadata, and a causal HLC minted by `WriteTx`).
    #[must_use]
    pub const fn minimal(
        id: &'a str,
        kind: EntryKind,
        title: &'a str,
        created_at: UtcDateTime,
        updated_at: UtcDateTime,
    ) -> Self {
        Self {
            id,
            kind,
            title,
            creators_json: "[]",
            url: None,
            skip_url_match_key: false,
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata_json: "{}",
            merged_into_id: None,
            created_at,
            updated_at,
            hlc: None,
        }
    }
}

/// Parameters for upserting an entry's reader/inbox `entry_state` row.
#[derive(Debug, Clone, Copy)]
pub struct EntryStateUpsert<'a> {
    pub entry_id: &'a str,
    pub inbox_state: InboxState,
    pub read_at: Option<UtcDateTime>,
    pub progress: f64,
    pub interaction_updated_at: Option<UtcDateTime>,
    pub updated_at: UtcDateTime,
}

/// Policy-driven metadata backfill payload for updating missing fields on a live `entries` row
/// while respecting user `edited_hlc` markers unless explicitly overridden.
#[derive(Debug, Default, Clone)]
pub struct EntryMetadataBackfill<'a> {
    pub title: Option<&'a str>,
    pub heal_unnormalized_title: bool,
    pub creators_json: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<&'a str>,
    pub thumbnail_url: Option<&'a str>,
    pub promote_article_to_kind: Option<EntryKind>,
    pub respect_user_edits: bool,
}

pub use roche_core::math::should_heal_unnormalized_title;

impl EntryMetadataBackfill<'_> {
    #[must_use]
    pub const fn is_empty(&self) -> bool {
        self.title.is_none()
            && self.creators_json.is_none()
            && self.published_at.is_none()
            && self.release_year.is_none()
            && self.summary.is_none()
            && self.thumbnail_url.is_none()
            && self.promote_article_to_kind.is_none()
    }
}

#[derive(sqlx::FromRow)]
struct EntryBackfillSnapshot {
    kind: EntryKind,
    title: String,
    url: Option<String>,
    creators_json: String,
    published_at: Option<UtcDateTime>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    metadata_json: String,
}

/// Container entry kinds excluded from reader/board URL deduplication so a publication or
/// channel homepage never steals an article/video/paper URL match.
pub const DEDUP_CONTAINER_KINDS_SQL: &str =
    "('publication', 'podcast', 'channel', 'collection', 'artist')";

/// Unified 5-tier dedup candidate priority shared across Board hydration, Board actions, and
/// URL/identifier deduplication (requires `entries e` and `LEFT JOIN entry_state es ON es.entry_id = e.id`):
/// 0. Subscribed feed entry + finished
/// 1. Any finished entry
/// 2. Subscribed feed entry + unread
/// 3. Any subscribed feed entry
/// 4. Other non-container entry
///
/// Tie-breaker: `e.created_at ASC, e.id ASC`.
pub const DEDUP_CANDIDATE_ORDER_SQL: &str = "CASE
    WHEN EXISTS (
        SELECT 1 FROM consumption_log cl_c
        WHERE cl_c.entry_id = e.id AND cl_c.status = 'consumed'
    ) AND EXISTS (
        SELECT 1 FROM collection_entries ce_f
        JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
        WHERE ce_f.entry_id = e.id
    ) THEN 0
    WHEN EXISTS (
        SELECT 1 FROM consumption_log cl_c
        WHERE cl_c.entry_id = e.id AND cl_c.status = 'consumed'
    ) THEN 1
    WHEN es.inbox_state = 'unread' AND EXISTS (
        SELECT 1 FROM collection_entries ce_f
        JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
        WHERE ce_f.entry_id = e.id
    ) THEN 2
    WHEN EXISTS (
        SELECT 1 FROM collection_entries ce_f
        JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
        WHERE ce_f.entry_id = e.id
    ) THEN 3
    ELSE 4
END ASC,
e.created_at ASC,
e.id ASC";

/// Picks the best live non-container entry among `candidate_ids` using [`DEDUP_CANDIDATE_ORDER_SQL`].
pub async fn pick_best_dedup_entry_id_in_tx(
    conn: &mut SqliteConnection,
    candidate_ids: &[String],
) -> std::result::Result<Option<String>, sqlx::Error> {
    if candidate_ids.is_empty() {
        return Ok(None);
    }
    let mut qb = sqlx::QueryBuilder::<sqlx::Sqlite>::new(
        "SELECT e.id
         FROM entries e
         LEFT JOIN entry_state es ON es.entry_id = e.id
         WHERE e.merged_into_id IS NULL
           AND e.kind NOT IN ",
    );
    qb.push(DEDUP_CONTAINER_KINDS_SQL).push(" AND e.id IN (");
    let mut sep = qb.separated(", ");
    for id in candidate_ids {
        sep.push_bind(id);
    }
    qb.push(") ORDER BY ").push(DEDUP_CANDIDATE_ORDER_SQL).push(" LIMIT 1");
    qb.build_query_scalar().fetch_optional(&mut *conn).await
}

/// Returns `true` when `entry_id` exists, is not merged, and is not a container entry kind
/// (`podcast`, `publication`, `channel`, `collection`, `artist`).
pub async fn is_live_non_container_entry_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
) -> std::result::Result<bool, sqlx::Error> {
    if entry_id.is_empty() {
        return Ok(false);
    }
    let mut qb = sqlx::QueryBuilder::<sqlx::Sqlite>::new("SELECT 1 FROM entries WHERE id = ");
    qb.push_bind(entry_id)
        .push(" AND merged_into_id IS NULL AND kind NOT IN ")
        .push(DEDUP_CONTAINER_KINDS_SQL)
        .push(" LIMIT 1");
    Ok(qb.build_query_scalar::<i64>().fetch_optional(&mut *conn).await?.is_some())
}

/// Collects all unique canonical live candidate entry IDs matching `det_id`, `arxiv_id`,
/// `canon_url`, or `url_match_key` (including multiple `url_match_key` matches so callers can
/// filter out conflicting `feed_guid` candidates before calling [`pick_best_dedup_entry_id_in_tx`]).
pub async fn collect_dedup_entry_ids_in_tx(
    conn: &mut SqliteConnection,
    det_id: &str,
    canon_url: &str,
    arxiv_id: Option<&str>,
) -> std::result::Result<Vec<String>, sqlx::Error> {
    let mut candidates: Vec<String> = Vec::with_capacity(4);
    let mut push_unique = |id: String| {
        if !candidates.iter().any(|existing| existing == &id) {
            candidates.push(id);
        }
    };

    if !det_id.is_empty()
        && let Some(found) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, det_id).await?
    {
        push_unique(found);
    }

    if let Some(aid) = arxiv_id
        && let Some(raw_id) = find_entry_id_by_identifier_in_tx(&mut *conn, "arxiv", aid).await?
        && let Some(canon) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
    {
        push_unique(canon);
    }

    if !canon_url.is_empty()
        && let Some(raw_id) =
            find_entry_id_by_identifier_in_tx(&mut *conn, "url", canon_url).await?
        && let Some(canon) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
    {
        push_unique(canon);
    }

    if let Some(match_key) = roche_core::identity::canonicalize_url_match_key(canon_url) {
        let mut qb = sqlx::QueryBuilder::<sqlx::Sqlite>::new(
            "SELECT e.id
             FROM entries e
             WHERE e.merged_into_id IS NULL
               AND e.url_match_key = ",
        );
        qb.push_bind(match_key).push(" AND e.kind NOT IN ").push(DEDUP_CONTAINER_KINDS_SQL);
        let rows: Vec<String> = qb.build_query_scalar().fetch_all(&mut *conn).await?;
        for found in rows {
            push_unique(found);
        }
    }

    Ok(candidates)
}

/// Resolves an existing canonical entry ID by deterministic ID, arXiv identifier, canonical
/// URL identifier, or loose `url_match_key` (following multi-hop `merged_into_id` chains and
/// ranking all candidates with [`DEDUP_CANDIDATE_ORDER_SQL`]).
pub async fn resolve_dedup_entry_id(
    conn: &mut SqliteConnection,
    det_id: &str,
    canon_url: &str,
    arxiv_id: Option<&str>,
) -> std::result::Result<Option<String>, sqlx::Error> {
    let candidates = collect_dedup_entry_ids_in_tx(&mut *conn, det_id, canon_url, arxiv_id).await?;
    pick_best_dedup_entry_id_in_tx(&mut *conn, &candidates).await
}

/// Returns `true` when `entry_id` already owns a `feed_guid` identifier that conflicts with
/// `(feed_id, incoming_feed_guid)` — preventing same-feed different-GUID collisions and
/// cross-feed collisions when episodes share a generic homepage `<link>`, while allowing real
/// same-feed RSS GUIDs to match and upgrade synthetic `ap-fallback:` identifiers.
pub async fn entry_has_conflicting_feed_guid_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    feed_id: &str,
    incoming_feed_guid: Option<&str>,
) -> std::result::Result<bool, sqlx::Error> {
    let existing_guids: Vec<String> =
        sqlx::query_scalar("SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?")
            .bind(entry_id)
            .bind(roche_core::identity::SCHEME_FEED_GUID)
            .fetch_all(&mut *conn)
            .await?;
    Ok(roche_core::feeds::antennapod_has_conflicting_feed_guid(
        &existing_guids,
        feed_id,
        incoming_feed_guid,
        None,
    ))
}

/// Resolves the best existing canonical entry ID matching `(det_id, canon_url, arxiv_id)` whose
/// `feed_guid` identifiers do not conflict with `(feed_id, real_feed_guid, fallback_feed_guid)`.
pub async fn resolve_non_conflicting_dedup_entry_id_in_tx(
    conn: &mut SqliteConnection,
    det_id: &str,
    canon_url: &str,
    arxiv_id: Option<&str>,
    feed_id: &str,
    real_feed_guid: Option<&str>,
    fallback_feed_guid: Option<&str>,
) -> std::result::Result<Option<String>, sqlx::Error> {
    let candidates = collect_dedup_entry_ids_in_tx(&mut *conn, det_id, canon_url, arxiv_id).await?;
    if candidates.is_empty() {
        return Ok(None);
    }
    let mut non_conflicting = Vec::with_capacity(candidates.len());
    for cand in candidates {
        let existing_guids: Vec<String> = sqlx::query_scalar(
            "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?",
        )
        .bind(&cand)
        .bind(roche_core::identity::SCHEME_FEED_GUID)
        .fetch_all(&mut *conn)
        .await?;
        if !roche_core::feeds::antennapod_has_conflicting_feed_guid(
            &existing_guids,
            feed_id,
            real_feed_guid,
            fallback_feed_guid,
        ) {
            non_conflicting.push(cand);
        }
    }
    pick_best_dedup_entry_id_in_tx(&mut *conn, &non_conflicting).await
}

/// Finds the best live non-container entry owning `match_key` using [`DEDUP_CANDIDATE_ORDER_SQL`].
pub async fn find_best_entry_id_by_url_match_key_in_tx(
    conn: &mut SqliteConnection,
    match_key: &str,
) -> std::result::Result<Option<String>, sqlx::Error> {
    if match_key.is_empty() {
        return Ok(None);
    }
    let mut qb = sqlx::QueryBuilder::<sqlx::Sqlite>::new(
        "SELECT e.id
         FROM entries e
         LEFT JOIN entry_state es ON es.entry_id = e.id
         WHERE e.merged_into_id IS NULL
           AND e.url_match_key = ",
    );
    qb.push_bind(match_key)
        .push(" AND e.kind NOT IN ")
        .push(DEDUP_CONTAINER_KINDS_SQL)
        .push(" ORDER BY ")
        .push(DEDUP_CANDIDATE_ORDER_SQL)
        .push(" LIMIT 1");
    qb.build_query_scalar().fetch_optional(&mut *conn).await
}

/// Touches `entries.updated_at` AND mints a fresh causal `entries.hlc`, advancing `sync_seq` and
/// causal LWW ordering together (used when identifiers, content, or media owned by the entry
/// record change and must propagate as a newer entry revision).
pub async fn touch_entry_with_hlc_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    now: UtcDateTime,
) -> std::result::Result<bool, sqlx::Error> {
    let hlc = tx.next_hlc().await?;
    let res = sqlx::query("UPDATE entries SET updated_at = ?, hlc = ? WHERE id = ?")
        .bind(now)
        .bind(&hlc)
        .bind(entry_id)
        .execute(tx.conn())
        .await?;
    Ok(res.rows_affected() > 0)
}

fn resolve_backfill_title(
    existing: &EntryBackfillSnapshot,
    backfill: &EntryMetadataBackfill<'_>,
    user_edited: bool,
) -> String {
    backfill
        .title
        .and_then(|cand| {
            let placeholder_upgrade = !roche_core::document_meta::is_placeholder_entry_title(
                cand,
                existing.url.as_deref(),
            ) && roche_core::document_meta::is_placeholder_entry_title(
                &existing.title,
                existing.url.as_deref(),
            );
            if placeholder_upgrade {
                return Some(cand.to_owned());
            }
            if backfill.heal_unnormalized_title
                && !user_edited
                && should_heal_unnormalized_title(&existing.title, cand)
            {
                let norm = roche_core::math::normalize_title_text(cand);
                if !norm.is_empty() {
                    return Some(norm);
                }
            }
            None
        })
        .unwrap_or_else(|| existing.title.clone())
}

/// Fills missing metadata fields (and upgrades placeholder titles or `Article` -> `PodcastEpisode`
/// kinds when requested) on a live `entries` row.
///
/// When `backfill.respect_user_edits` is `true`, entries carrying a non-empty `metadata_json.edited_hlc`
/// are never modified. Only mints a new HLC and updates `entries` when at least one field actually
/// changes, returning `true` when mutated.
pub async fn backfill_entry_metadata_in_tx(
    tx: &mut WriteTx<'_>,
    id: &str,
    backfill: &EntryMetadataBackfill<'_>,
    now: UtcDateTime,
) -> std::result::Result<bool, sqlx::Error> {
    if backfill.is_empty() {
        return Ok(false);
    }
    let Some(existing) = sqlx::query_as::<_, EntryBackfillSnapshot>(
        "SELECT kind, title, url, creators_json, published_at, release_year,
                summary, thumbnail_url, metadata_json
         FROM entries WHERE id = ? AND merged_into_id IS NULL",
    )
    .bind(id)
    .fetch_optional(tx.conn())
    .await?
    else {
        return Ok(false);
    };

    let user_edited = roche_core::crdt::is_entry_user_edited(&existing.metadata_json);
    if backfill.respect_user_edits && user_edited {
        return Ok(false);
    }

    let new_kind = match backfill.promote_article_to_kind {
        Some(target) if existing.kind == EntryKind::Article => target,
        _ => existing.kind,
    };

    let new_title = resolve_backfill_title(&existing, backfill, user_edited);

    let new_creators_json = if existing.creators_json == "[]" {
        backfill.creators_json.clone().unwrap_or_else(|| existing.creators_json.clone())
    } else {
        existing.creators_json.clone()
    };

    let new_published_at = existing.published_at.or(backfill.published_at);
    let candidate_year =
        backfill.release_year.or_else(|| backfill.published_at.map(UtcDateTime::year));
    let new_release_year = existing.release_year.or(candidate_year);
    let new_summary = existing.summary.clone().or_else(|| backfill.summary.map(str::to_owned));
    let new_thumb =
        existing.thumbnail_url.clone().or_else(|| backfill.thumbnail_url.map(str::to_owned));

    let changed = new_kind != existing.kind
        || new_title != existing.title
        || new_creators_json != existing.creators_json
        || new_published_at != existing.published_at
        || new_release_year != existing.release_year
        || new_summary != existing.summary
        || new_thumb != existing.thumbnail_url;
    if !changed {
        return Ok(false);
    }

    let entry_hlc = tx.next_hlc().await?;
    let next_metadata_json = if user_edited {
        roche_core::crdt::stamp_entry_edited_hlc(&existing.metadata_json, &entry_hlc)
    } else {
        existing.metadata_json
    };

    sqlx::query(
        "UPDATE entries
         SET kind = ?,
             title = ?,
             creators_json = ?,
             published_at = ?,
             release_year = ?,
             summary = ?,
             thumbnail_url = ?,
             metadata_json = ?,
             updated_at = ?,
             hlc = ?
         WHERE id = ?",
    )
    .bind(new_kind)
    .bind(&new_title)
    .bind(&new_creators_json)
    .bind(new_published_at)
    .bind(new_release_year)
    .bind(new_summary.as_deref())
    .bind(new_thumb.as_deref())
    .bind(&next_metadata_json)
    .bind(now)
    .bind(&entry_hlc)
    .bind(id)
    .execute(tx.conn())
    .await?;
    Ok(true)
}

/// Removes `fetch_error` from `entries.metadata_json` without touching `hlc` (for callers that
/// already advance the entry's HLC in the same transaction). Returns `true` when modified.
pub async fn clear_entry_fetch_error_in_tx(
    conn: &mut SqliteConnection,
    id: &str,
) -> std::result::Result<bool, sqlx::Error> {
    let Some(cur_meta): Option<String> = sqlx::query_scalar(
        "SELECT metadata_json FROM entries WHERE id = ? AND merged_into_id IS NULL",
    )
    .bind(id)
    .fetch_optional(&mut *conn)
    .await?
    else {
        return Ok(false);
    };
    let (next_meta, changed) =
        roche_core::fetch_error::clear_fetch_error_in_metadata_json(&cur_meta);
    if !changed {
        return Ok(false);
    }
    sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
        .bind(&next_meta)
        .bind(id)
        .execute(&mut *conn)
        .await?;
    Ok(true)
}

/// Persists or clears `entries.metadata_json.fetch_error` and advances the entry's `hlc` and
/// `updated_at` without touching `edited_hlc` or unrelated metadata keys. Returns `true` when
/// modified.
pub async fn set_entry_fetch_error_in_tx(
    tx: &mut WriteTx<'_>,
    id: &str,
    error: Option<&roche_core::fetch_error::ArticleFetchError>,
    now: UtcDateTime,
) -> std::result::Result<bool, sqlx::Error> {
    let Some(cur_meta): Option<String> = sqlx::query_scalar(
        "SELECT metadata_json FROM entries WHERE id = ? AND merged_into_id IS NULL",
    )
    .bind(id)
    .fetch_optional(tx.conn())
    .await?
    else {
        return Ok(false);
    };
    let (next_meta, changed) = error.map_or_else(
        || roche_core::fetch_error::clear_fetch_error_in_metadata_json(&cur_meta),
        |err| {
            let next = roche_core::fetch_error::set_fetch_error_in_metadata_json(&cur_meta, err);
            let changed = next != cur_meta;
            (next, changed)
        },
    );
    if !changed {
        return Ok(false);
    }
    let entry_hlc = tx.next_hlc().await?;
    sqlx::query("UPDATE entries SET metadata_json = ?, updated_at = ?, hlc = ? WHERE id = ?")
        .bind(&next_meta)
        .bind(now)
        .bind(&entry_hlc)
        .bind(id)
        .execute(tx.conn())
        .await?;
    Ok(true)
}

async fn execute_entry_insert_in_tx(
    tx: &mut WriteTx<'_>,
    sql: &'static str,
    params: &EntryInsertParams<'_>,
) -> std::result::Result<u64, sqlx::Error> {
    let hlc = match params.hlc {
        Some(explicit) if !explicit.is_empty() => explicit.to_owned(),
        _ => tx.next_hlc().await?,
    };
    let url_match_key = (!params.skip_url_match_key)
        .then_some(params.url)
        .flatten()
        .and_then(roche_core::identity::canonicalize_url_match_key);
    let res = sqlx::query(sql)
        .bind(params.id)
        .bind(params.kind)
        .bind(params.title)
        .bind(params.creators_json)
        .bind(params.url)
        .bind(url_match_key.as_deref())
        .bind(params.published_at)
        .bind(params.release_year)
        .bind(params.summary)
        .bind(params.thumbnail_url)
        .bind(params.metadata_json)
        .bind(params.merged_into_id)
        .bind(params.created_at)
        .bind(params.updated_at)
        .bind(&hlc)
        .execute(tx.conn())
        .await?;
    Ok(res.rows_affected())
}

/// Inserts a new row into `entries`, failing if `params.id` already exists.
pub async fn insert_entry_row_in_tx(
    tx: &mut WriteTx<'_>,
    params: &EntryInsertParams<'_>,
) -> std::result::Result<(), sqlx::Error> {
    let _ = execute_entry_insert_in_tx(tx, INSERT_ENTRY_SQL, params).await?;
    Ok(())
}

/// Inserts a new row into `entries` with `INSERT OR IGNORE`, returning `true` when a new row was
/// inserted and `false` when `params.id` already existed.
pub async fn insert_entry_row_or_ignore_in_tx(
    tx: &mut WriteTx<'_>,
    params: &EntryInsertParams<'_>,
) -> std::result::Result<bool, sqlx::Error> {
    Ok(execute_entry_insert_in_tx(tx, INSERT_ENTRY_OR_IGNORE_SQL, params).await? > 0)
}

/// Inserts an `entry_identifiers` mapping (`(scheme, value) -> entry_id`) using `INSERT OR IGNORE`
/// so existing canonical owners are preserved. Empty schemes or values are ignored.
pub async fn upsert_entry_identifier_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    scheme: &str,
    value: &str,
) -> std::result::Result<(), sqlx::Error> {
    let _ = upsert_entry_identifier_changed_in_tx(tx, entry_id, scheme, value).await?;
    Ok(())
}

/// Inserts an `entry_identifiers` mapping using `INSERT OR IGNORE`, returning `true` only when a
/// new row was inserted (or when upgrading a real `feed_guid` pruned stale same-feed
/// `ap-fallback:` identifiers owned by `entry_id`).
pub async fn upsert_entry_identifier_changed_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    scheme: &str,
    value: &str,
) -> std::result::Result<bool, sqlx::Error> {
    if scheme.is_empty() || value.is_empty() {
        return Ok(false);
    }
    if scheme == roche_core::identity::SCHEME_FEED_GUID
        && roche_core::feeds::is_antennapod_fallback_feed_guid(value)
        && let Some((feed_id, _)) = value.split_once(':')
        && !feed_id.is_empty()
    {
        // Never resurrect a synthetic `ap-fallback:` GUID when `entry_id` already owns a real
        // `feed_guid` for the same feed.
        let feed_lo = format!("{feed_id}:");
        let feed_hi = format!("{feed_id};");
        let fb_lo = format!("{feed_id}:ap-fallback:");
        let fb_hi = format!("{feed_id}:ap-fallback;");
        let has_real_guid: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM entry_identifiers
             WHERE entry_id = ? AND scheme = ?
               AND value >= ? AND value < ?
               AND NOT (value >= ? AND value < ?)
             LIMIT 1",
        )
        .bind(entry_id)
        .bind(scheme)
        .bind(&feed_lo)
        .bind(&feed_hi)
        .bind(&fb_lo)
        .bind(&fb_hi)
        .fetch_optional(&mut *tx)
        .await?;
        if has_real_guid.is_some() {
            return Ok(false);
        }
    }
    let res = sqlx::query(
        "INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id)
         VALUES (?, ?, ?)",
    )
    .bind(scheme)
    .bind(value)
    .bind(entry_id)
    .execute(&mut *tx)
    .await?;
    let inserted = res.rows_affected() > 0;
    if scheme == roche_core::identity::SCHEME_FEED_GUID
        && !roche_core::feeds::is_antennapod_fallback_feed_guid(value)
        && let Some((feed_id, _)) = value.split_once(':')
        && !feed_id.is_empty()
        && (inserted
            || find_entry_id_by_identifier_in_tx(&mut *tx, scheme, value).await?.as_deref()
                == Some(entry_id))
    {
        // ASCII ';' immediately follows ':' (58 -> 59), giving an exact wildcard-free prefix range.
        let prefix_lo = format!("{feed_id}:ap-fallback:");
        let prefix_hi = format!("{feed_id}:ap-fallback;");
        let pruned = sqlx::query(
            "DELETE FROM entry_identifiers
             WHERE entry_id = ? AND scheme = ? AND value >= ? AND value < ?",
        )
        .bind(entry_id)
        .bind(scheme)
        .bind(&prefix_lo)
        .bind(&prefix_hi)
        .execute(&mut *tx)
        .await?;
        return Ok(inserted || pruned.rows_affected() > 0);
    }
    Ok(inserted)
}

/// Replaces an entry's sole identifier for `scheme` (for example when renaming a `'tag'`
/// collection).
///
/// Uses explicit `DELETE` + `INSERT` instead of `INSERT OR REPLACE` so deleting any prior owner's
/// conflicting row fires `entry_identifiers_sync_seq_ad` under default `recursive_triggers = OFF`.
pub async fn replace_entry_identifier_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    scheme: &str,
    value: &str,
) -> std::result::Result<(), sqlx::Error> {
    sqlx::query("DELETE FROM entry_identifiers WHERE scheme = ? AND entry_id = ?")
        .bind(scheme)
        .bind(entry_id)
        .execute(&mut *tx)
        .await?;
    if !scheme.is_empty() && !value.is_empty() {
        sqlx::query("DELETE FROM entry_identifiers WHERE scheme = ? AND value = ?")
            .bind(scheme)
            .bind(value)
            .execute(&mut *tx)
            .await?;
        sqlx::query(
            "INSERT INTO entry_identifiers (scheme, value, entry_id)
             VALUES (?, ?, ?)",
        )
        .bind(scheme)
        .bind(value)
        .bind(entry_id)
        .execute(&mut *tx)
        .await?;
    }
    Ok(())
}

/// Inserts canonical `'url'` (and optional `'arxiv'`) identifiers for an entry.
pub async fn upsert_url_and_arxiv_identifiers_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    canon_url: &str,
    arxiv_id: Option<&str>,
) -> std::result::Result<(), sqlx::Error> {
    upsert_entry_identifier_in_tx(tx, entry_id, "url", canon_url).await?;
    if let Some(aid) = arxiv_id {
        upsert_entry_identifier_in_tx(tx, entry_id, "arxiv", aid).await?;
    }
    Ok(())
}

/// Looks up the owning `entry_id` for a `(scheme, value)` pair in `entry_identifiers`.
pub async fn find_entry_id_by_identifier_in_tx(
    tx: &mut SqliteConnection,
    scheme: &str,
    value: &str,
) -> std::result::Result<Option<String>, sqlx::Error> {
    if scheme.is_empty() || value.is_empty() {
        return Ok(None);
    }
    sqlx::query_scalar(
        "SELECT entry_id FROM entry_identifiers WHERE scheme = ? AND value = ? LIMIT 1",
    )
    .bind(scheme)
    .bind(value)
    .fetch_optional(&mut *tx)
    .await
}

/// Inserts an initial `entry_content` row for a freshly created entry.
pub async fn insert_entry_content_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: Option<&str>,
    content_type: ContentType,
) -> std::result::Result<(), sqlx::Error> {
    super::content_codec::insert_encoded_entry_content_in_tx(
        tx,
        entry_id,
        content_html,
        content_type,
    )
    .await
}

/// Resolves the appropriate `entry_content.content_type` for `entry_id`, preferring
/// [`ContentType::Epub`] or [`ContentType::Pdf`] whenever local document media is attached in
/// `entry_media`.
pub async fn resolve_entry_content_type_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    entry_kind: EntryKind,
) -> std::result::Result<ContentType, sqlx::Error> {
    let local_doc_media: Option<String> = sqlx::query_scalar(
        "SELECT media_type FROM entry_media
         WHERE entry_id = ? AND media_type IN ('epub', 'pdf') AND local_path IS NOT NULL
         ORDER BY CASE media_type WHEN 'epub' THEN 0 ELSE 1 END ASC
         LIMIT 1",
    )
    .bind(entry_id)
    .fetch_optional(&mut *tx)
    .await?;
    Ok(match local_doc_media.as_deref() {
        Some("epub") => ContentType::Epub,
        Some("pdf") => ContentType::Pdf,
        _ => entry_kind.default_content_type(),
    })
}

/// Inserts or updates an `entry_content` row, returning `true` when the row was inserted or
/// modified.
///
/// When `overwrite_html` is `false`, existing non-empty `content_html` is preserved. When
/// `content_type` is [`ContentType::Pdf`] or [`ContentType::Epub`], an existing `'paper'` or
/// `'article'` row is upgraded so clients recognize cached local document media.
pub async fn upsert_entry_content_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    content_html: Option<&str>,
    content_type: ContentType,
    overwrite_html: bool,
) -> std::result::Result<bool, sqlx::Error> {
    let clean_html = content_html.filter(|s| !s.trim().is_empty());
    let existing = super::content_codec::select_entry_content_in_tx(tx, entry_id).await?;

    let Some((cur_html, cur_ct)) = existing else {
        super::content_codec::insert_encoded_entry_content_in_tx(
            tx,
            entry_id,
            clean_html,
            content_type,
        )
        .await?;
        return Ok(true);
    };

    let has_cur_html = cur_html.as_deref().is_some_and(|s| !s.trim().is_empty());
    let next_html = clean_html.map_or(cur_html.as_deref(), |new_html| {
        if overwrite_html || !has_cur_html { Some(new_html) } else { cur_html.as_deref() }
    });
    let next_ct = if matches!(content_type, ContentType::Pdf | ContentType::Epub)
        && matches!(cur_ct, ContentType::Paper | ContentType::Article)
    {
        content_type
    } else {
        cur_ct
    };

    let html_changed = next_html != cur_html.as_deref();
    let ct_changed = next_ct != cur_ct;
    if !html_changed && !ct_changed {
        return Ok(false);
    }

    super::content_codec::upsert_encoded_entry_content_overwrite_in_tx(
        tx, entry_id, next_html, next_ct,
    )
    .await?;
    Ok(true)
}

/// Ensures an `entry_state` row exists with the given initial `inbox_state` and `progress = 0.0`
/// without overwriting any existing state row.
pub async fn ensure_entry_state_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    inbox_state: InboxState,
    updated_at: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    let hlc = tx.next_hlc().await?;
    sqlx::query(
        "INSERT OR IGNORE INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, ?, 0.0, ?, ?)",
    )
    .bind(entry_id)
    .bind(inbox_state)
    .bind(updated_at)
    .bind(&hlc)
    .execute(tx.conn())
    .await?;
    Ok(())
}

/// Inserts or updates an `entry_state` row with full reader/inbox state fields.
pub async fn upsert_entry_state_in_tx(
    tx: &mut WriteTx<'_>,
    state: &EntryStateUpsert<'_>,
) -> std::result::Result<(), sqlx::Error> {
    let hlc = tx.next_hlc().await?;
    sqlx::query(
        "INSERT INTO entry_state
         (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
         VALUES (?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(entry_id) DO UPDATE SET
             inbox_state = excluded.inbox_state,
             read_at = excluded.read_at,
             progress = excluded.progress,
             interaction_updated_at = excluded.interaction_updated_at,
             updated_at = excluded.updated_at,
             hlc = excluded.hlc",
    )
    .bind(state.entry_id)
    .bind(state.inbox_state)
    .bind(state.read_at)
    .bind(state.progress)
    .bind(state.interaction_updated_at)
    .bind(state.updated_at)
    .bind(&hlc)
    .execute(tx.conn())
    .await?;
    Ok(())
}

/// Returns `true` when a `podcast_episode` carries a `feed_guid` identifier while intentionally
/// omitting `scheme = "url"` (shared show homepage / fallback GUID identity), so catalog/sync
/// upserts must not synthesize a colliding `url` identifier or `url_match_key`.
#[must_use]
pub fn should_preserve_omitted_url_identity(
    kind: EntryKind,
    idents: &[crate::db::EntryIdentifier],
) -> bool {
    kind == EntryKind::PodcastEpisode
        && idents.iter().any(|i| {
            crate::db::normalize_identifier_scheme(&i.scheme)
                == roche_core::identity::SCHEME_FEED_GUID
        })
        && !idents.iter().any(|i| crate::db::normalize_identifier_scheme(&i.scheme) == "url")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn want_queue_sql_matches_want_to_read_collection_id() {
        let quoted = format!("'{WANT_TO_READ_COLLECTION_ID}'");
        assert!(IS_IN_ANY_WANT_QUEUE_SQL_I.contains(&quoted));
        assert!(IS_IN_ANY_WANT_QUEUE_SQL_E.contains(&quoted));
    }

    #[test]
    fn engagement_sql_constants_share_album_track_clause_and_balance_parens() {
        for sql in [
            IS_CONSUMED_ENTRY_SQL,
            IS_ENGAGED_ENTRY_SQL,
            IS_STARTED_ONLY_ENTRY_SQL,
            IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E,
            IS_LIVE_ENTRY_ID_CE_SQL,
            GLOBAL_INBOX_UNREAD_CORR_PROBES_SQL,
            GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL,
            FEED_INBOX_UNREAD_CORR_PROBES_SQL,
            GLOBAL_INBOX_NOT_CONSUMED_OR_SHADOWED_CORR_SQL,
            is_canonical_plus_utc_ts_sql!("es.sort_ts"),
        ] {
            let mut depth = 0i32;
            for ch in sql.chars() {
                match ch {
                    '(' => depth += 1,
                    ')' => {
                        depth -= 1;
                        assert!(depth >= 0, "unmatched ')' in SQL constant: {sql}");
                    }
                    _ => {}
                }
            }
            assert_eq!(depth, 0, "unbalanced parentheses in SQL constant: {sql}");
        }

        let album_clause = album_engaged_via_track_sql!();
        assert!(IS_ENGAGED_ENTRY_SQL.contains(album_clause));
        assert!(IS_STARTED_ONLY_ENTRY_SQL.contains(album_clause));
        assert!(IS_STARTED_ONLY_ENTRY_SQL.contains(IS_CONSUMED_ENTRY_SQL));
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn batch_dismiss_protection_sql_matches_core_constants() {
        let up_next_quoted = format!("'{UP_NEXT_COLLECTION_ID}'");
        assert!(IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E.contains(&up_next_quoted));

        let min_lit: f64 = in_progress_min_progress_sql_literal!().parse().unwrap();
        let auto_lit: f64 = reader_auto_read_threshold_sql_literal!().parse().unwrap();
        assert_eq!(min_lit.to_bits(), IN_PROGRESS_MIN_PROGRESS.to_bits());
        assert_eq!(auto_lit.to_bits(), READER_AUTO_READ_THRESHOLD.to_bits());
        assert!(
            IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E.contains(in_progress_min_progress_sql_literal!())
        );
        assert!(
            IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E
                .contains(reader_auto_read_threshold_sql_literal!())
        );
    }

    #[test]
    fn should_heal_unnormalized_title_handles_math_generics_whitespace_and_guards_distinct_titles()
    {
        // Legacy raw HTML, whitespace, and double-encoded titles heal cleanly.
        assert!(should_heal_unnormalized_title(
            r#"<span class="j"><i>Nature</i></span> &mdash; Study"#,
            "<i>Nature</i> — Study"
        ));
        assert!(should_heal_unnormalized_title(
            "<i>Nature</i>   &mdash;   Study",
            "<i>Nature</i> — Study"
        ));
        assert!(should_heal_unnormalized_title(
            "Review of &lt;i&gt;Nature&lt;/i&gt;",
            "Review of <i>Nature</i>"
        ));

        // Plain -> formatted upgrades work even alongside `$...$` math and `Vec<T>` generics.
        assert!(should_heal_unnormalized_title(
            r"Bounds for $o(n \log n)$ in Nature",
            r"Bounds for $o(n \log n)$ in <i>Nature</i>"
        ));
        assert!(should_heal_unnormalized_title("Vec<T> in Nature", "Vec<T> in <i>Nature</i>"));

        // Never downgrades formatted -> plain, never no-ops, never overwrites distinct titles.
        assert!(!should_heal_unnormalized_title("Bounds in <i>Nature</i>", "Bounds in Nature"));
        assert!(!should_heal_unnormalized_title("<i>Nature</i> — Study", "<i>Nature</i> — Study"));
        assert!(!should_heal_unnormalized_title("Rust 2.0", "Rust <i>2.1</i>"));
        assert!(!should_heal_unnormalized_title("Old <em>Title</em>", "Completely Different"));
    }
}
