//! Composable, link-driven `MATERIALIZED` CTE builders for simulcast + rebroadcast group state.
//!
//! Evaluating the per-row correlated SQL predicates in [`crate::db::entries_core`]
//! (`IS_GROUP_DISMISSED_SQL_*`, `IS_GROUP_CONSUMED_SQL_*`,
//! `IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_*`, `IS_SHADOWED_IN_GLOBAL_INBOX_SQL_*`,
//! `IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E`) over tens of thousands of inbox rows performs ~10+
//! correlated B-tree lookups per row across `entry_links`, `rebroadcast_links`, `entry_state`,
//! and `consumption_log`.
//!
//! Because live `entry_links` and `rebroadcast_links` graphs are orders of magnitude smaller than
//! `entries` and `entry_state`, materializing the propagated sets from the link tables ONCE per
//! query turns per-row multi-hop traversals into single Bloom-filtered `IN` / `NOT IN` probes
//! while preserving 100% semantic equivalence.
//!
//! ## SQLite Planner Rule
//! Whenever a `MATERIALIZED` CTE (which has no `sqlite_stat1` histogram) is joined against a large
//! indexed base table (`entry_state`, `entries`, `rebroadcast_links`, `consumption_log`), every
//! CTE below uses `CROSS JOIN` (or correlated `EXISTS` / `IN` subqueries) to force SQLite to drive
//! from the small CTE rather than full-scanning the large table.
//!
//! ## NULL-Safety of `IN` / `NOT IN`
//! Every ID emitted by `_merged`, `_sim`, `_reb`, `_prop_d`, `_prop_c`, `_reb_sh`, `_sim_sh`, and
//! `_prot_ids` comes from a `TEXT NOT NULL` primary or foreign-key column (`entries.id`,
//! `entry_links.entry_{a,b}_id`, `rebroadcast_links.{original,rebroadcast}_entry_id`,
//! `entry_state.entry_id`, `collection_entries.entry_id`, `consumption_log.entry_id`). None of
//! these CTEs can ever yield `NULL`, so `NOT IN (SELECT id FROM ...)` is strictly NULL-safe and
//! allows SQLite to attach an ephemeral B-tree + Bloom filter.

use sqlx::{QueryBuilder, Sqlite};

use super::entries_core::{
    in_progress_min_progress_sql_literal, reader_auto_read_threshold_sql_literal,
    sibling_higher_priority_sql, sibling_is_feed_inbox_sql, started_log_not_superseded_sql,
    up_next_collection_id_literal,
};

/// Covering index-only CTE of all merged entry IDs (`idx_entries_merged_into_id`).
const MERGED_CTE_SQL: &str = "_merged(id) AS MATERIALIZED (
    SELECT id FROM entries WHERE merged_into_id IS NOT NULL
)";

/// Live symmetric 1-hop `'linked'` simulcast edges excluding merged endpoints.
const SIM_CTES_SQL: &str = "_sim_live(a, b) AS MATERIALIZED (
    SELECT el.entry_a_id, el.entry_b_id
    FROM entry_links el
    WHERE el.status = 'linked'
      AND el.entry_a_id NOT IN (SELECT id FROM _merged)
      AND el.entry_b_id NOT IN (SELECT id FROM _merged)
),
_sim(a, b) AS MATERIALIZED (
    SELECT a, b FROM _sim_live
    UNION ALL
    SELECT b, a FROM _sim_live
)";

/// Live `'linked'` rebroadcast edges excluding merged endpoints (reused by `_reb`, `_reb_sh`,
/// `_prot_ids`, and tag rebroadcast shadowing so `rebroadcast_links` and `_merged` are scanned
/// only once).
const REB_RAW_CTE_SQL: &str = "_reb_raw(orig, reb, has_updates) AS MATERIALIZED (
    SELECT rl.original_entry_id, rl.rebroadcast_entry_id, rl.has_updates
    FROM rebroadcast_links rl
    WHERE rl.status = 'linked'
      AND rl.original_entry_id NOT IN (SELECT id FROM _merged)
      AND rl.rebroadcast_entry_id NOT IN (SELECT id FROM _merged)
)";

/// Directional rebroadcast state-propagation edges `(a, b)` where `a` inherits dismissed/consumed
/// from `b`:
/// - `(orig, reb)` unconditionally (newer rebroadcast satisfies older original),
/// - `(reb, orig)` when `has_updates = 0` (un-updated rebroadcast inherits older original).
const REB_EDGES_CTE_SQL: &str = "_reb(a, b) AS MATERIALIZED (
    SELECT orig, reb FROM _reb_raw
    UNION
    SELECT reb, orig FROM _reb_raw WHERE has_updates = 0
)";

/// Propagated `'dismissed'` entry IDs across all non-self paths of `IS_GROUP_DISMISSED_SQL_*`:
/// - Path 2 (`_sim_d`): `a --sim--> b` where `b` is dismissed
/// - Path 3 (`_reb_d`): `a --reb--> b` where `b` is dismissed or `b` is in `_sim_d`
/// - Path 4 (`_prop_d` 3rd arm): `a --sim--> b` where `b` is in `_reb_d`
const PROP_DISMISSED_CTES_SQL: &str = "_sim_d(id) AS MATERIALIZED (
    SELECT DISTINCT s.a
    FROM _sim s
    CROSS JOIN entry_state es ON es.entry_id = s.b
    WHERE es.inbox_state = 'dismissed'
),
_reb_d(id) AS MATERIALIZED (
    SELECT r.a
    FROM _reb r
    CROSS JOIN entry_state es ON es.entry_id = r.b
    WHERE es.inbox_state = 'dismissed'
    UNION
    SELECT r.a
    FROM _reb r
    WHERE r.b IN (SELECT id FROM _sim_d)
),
_prop_d(id) AS MATERIALIZED (
    SELECT id FROM _sim_d
    UNION
    SELECT id FROM _reb_d
    UNION
    SELECT s.a FROM _sim s WHERE s.b IN (SELECT id FROM _reb_d)
)";

/// Propagated `'consumed'` entry IDs across all non-self paths of `IS_GROUP_CONSUMED_SQL_*`:
/// - Path 2 (`_sim_c`): `a --sim--> b` where `b` has a `'consumed'` log
/// - Path 3 (`_reb_c`): `a --reb--> b` where `b` has a `'consumed'` log or `b` is in `_sim_c`
/// - Path 4 (`_prop_c` 3rd arm): `a --sim--> b` where `b` is in `_reb_c`
const PROP_CONSUMED_CTES_SQL: &str = "_sim_c(id) AS MATERIALIZED (
    SELECT DISTINCT s.a
    FROM _sim s
    WHERE EXISTS (
        SELECT 1 FROM consumption_log cl
        WHERE cl.entry_id = s.b AND cl.status = 'consumed'
    )
),
_reb_c(id) AS MATERIALIZED (
    SELECT r.a
    FROM _reb r
    WHERE EXISTS (
        SELECT 1 FROM consumption_log cl
        WHERE cl.entry_id = r.b AND cl.status = 'consumed'
    )
    UNION
    SELECT r.a
    FROM _reb r
    WHERE r.b IN (SELECT id FROM _sim_c)
),
_prop_c(id) AS MATERIALIZED (
    SELECT id FROM _sim_c
    UNION
    SELECT id FROM _reb_c
    UNION
    SELECT s.a FROM _sim s WHERE s.b IN (SELECT id FROM _reb_c)
)";

/// Original entry IDs shadowed by a newer live linked rebroadcast edition in Inbox
/// (`es.inbox_state IN ('unread', 'dismissed')`), matching `IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_*`.
const REB_SHADOW_CTE_SQL: &str = "_reb_sh(id) AS MATERIALIZED (
    SELECT DISTINCT r.orig
    FROM _reb_raw r
    CROSS JOIN entry_state es ON es.entry_id = r.reb
    WHERE es.inbox_state IN ('unread', 'dismissed')
)";

/// Live entry IDs shadowed in Global Inbox by a strictly higher-priority live 1-hop `'linked'`
/// Feed Inbox sibling (`es_sib.inbox_state IN ('unread', 'dismissed')` in any `feed_sources`,
/// intentionally NOT requiring `show_in_inbox = 1`), matching `IS_SHADOWED_IN_GLOBAL_INBOX_SQL_*`.
///
/// Reuses `sibling_higher_priority_sql!` and `sibling_is_feed_inbox_sql!` from `entries_core` as
/// the single source of truth for simulcast ranking and feed-inbox membership.
const GLOBAL_INBOX_SHADOW_CTE_SQL: &str = concat!(
    "_sim_sh(id) AS MATERIALIZED (
    SELECT DISTINCT s.a
    FROM _sim s
    CROSS JOIN entries ea ON ea.id = s.a
    CROSS JOIN entries e_sib ON e_sib.id = s.b
    CROSS JOIN entry_state es_sib ON es_sib.entry_id = s.b
    WHERE ",
    sibling_higher_priority_sql!("ea"),
    "
      AND ",
    sibling_is_feed_inbox_sql!(),
    "
)"
);

/// Live entry IDs protected from batch dismiss, matching `IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E`:
/// - Self in Audio Up Next (`UP_NEXT_COLLECTION_ID`), in progress (`0.03 <= progress < 0.98`), or
///   having an active `'started'` log (not superseded by `'consumed'` or `'abandoned'`).
/// - Live 1-hop `'linked'` simulcast sibling satisfying any of the above.
/// - Live older rebroadcast edition (`orig -> reb`, regardless of `has_updates`) in Audio Up Next
///   (even if dismissed), OR non-dismissed (`COALESCE(inbox_state, 'none') != 'dismissed'`) and
///   in-progress / actively started.
/// - Live un-updated (`has_updates = 0`) newer rebroadcast edition (`orig -> reb`) satisfying any
///   of the self-protection conditions.
///
/// ## Syntactic Partial-Index Guards
/// SQLite's partial-index matcher is syntactic rather than algebraic:
/// - `es.progress > 0.0 AND es.progress < 1.0` is repeated explicitly alongside `[0.03, 0.98)` so
///   SQLite proves implication for `idx_entry_state_partial_progress`.
/// - `cl.status != 'consumed'` is repeated explicitly alongside `cl.status = 'started'` so SQLite
///   matches `idx_consumption_log_status_ts_iso (WHERE status != 'consumed')` instead of scanning
///   the entire 100k+ row `idx_consumption_log_entry_ts_iso` covering index.
const BATCH_PROTECTION_CTES_SQL: &str = concat!(
    "_prot_up_next(id) AS MATERIALIZED (
    SELECT ce.entry_id
    FROM collection_entries ce
    WHERE ce.collection_id = '",
    up_next_collection_id_literal!(),
    "'
      AND ce.entry_id NOT IN (SELECT id FROM _merged)
),
_prot_active(id) AS MATERIALIZED (
    SELECT es.entry_id
    FROM entry_state es
    WHERE es.progress > 0.0
      AND es.progress < 1.0
      AND es.progress >= ",
    in_progress_min_progress_sql_literal!(),
    "
      AND es.progress < ",
    reader_auto_read_threshold_sql_literal!(),
    "
      AND es.entry_id NOT IN (SELECT id FROM _merged)
    UNION
    SELECT cl.entry_id
    FROM consumption_log cl
    WHERE cl.status = 'started'
      AND cl.status != 'consumed'
      AND cl.entry_id NOT IN (SELECT id FROM _merged)
      AND ",
    started_log_not_superseded_sql!("cl", "cl_sup"),
    "
),
_prot_self(id) AS MATERIALIZED (
    SELECT id FROM _prot_up_next
    UNION
    SELECT id FROM _prot_active
),
_prot_ids(id) AS MATERIALIZED (
    SELECT id FROM _prot_self
    UNION
    SELECT s.a
    FROM _sim s
    WHERE s.b IN (SELECT id FROM _prot_self)
    UNION
    SELECT r.reb
    FROM _reb_raw r
    WHERE r.orig IN (SELECT id FROM _prot_up_next)
    UNION
    SELECT r.reb
    FROM _reb_raw r
    WHERE r.orig IN (
        SELECT p.id
        FROM _prot_active p
        LEFT JOIN entry_state es ON es.entry_id = p.id
        WHERE COALESCE(es.inbox_state, 'none') != 'dismissed'
    )
    UNION
    SELECT r.orig
    FROM _reb_raw r
    WHERE r.has_updates = 0
      AND r.reb IN (SELECT id FROM _prot_self)
)"
);

/// Candidate-seeding CTE for `in_progress_only = Some(true)` queries: every entry whose
/// `EFFECTIVE_READ_PROGRESS_SQL_I` can fall in `[0.03, 0.98)` either has its own partial progress
/// `0 < progress < 1` or has a 1-hop `has_updates = 0` `'linked'` rebroadcast peer with
/// `0 < progress < 1`. Backed by `idx_entry_state_partial_progress`.
pub const IN_PROGRESS_CANDIDATES_CTE_SQL: &str = "_in_progress_candidates(id) AS MATERIALIZED (
    SELECT es_p.entry_id
    FROM entry_state es_p
    WHERE es_p.progress > 0.0 AND es_p.progress < 1.0
    UNION
    SELECT rl.original_entry_id
    FROM entry_state es_p
    CROSS JOIN rebroadcast_links rl ON rl.rebroadcast_entry_id = es_p.entry_id
    WHERE es_p.progress > 0.0 AND es_p.progress < 1.0
      AND rl.status = 'linked'
      AND rl.has_updates = 0
    UNION
    SELECT rl.rebroadcast_entry_id
    FROM entry_state es_p
    CROSS JOIN rebroadcast_links rl ON rl.original_entry_id = es_p.entry_id
    WHERE es_p.progress > 0.0 AND es_p.progress < 1.0
      AND rl.status = 'linked'
      AND rl.has_updates = 0
)";

/// Full Global Inbox unread CTE scope (`_prop_d`, `_prop_c`, `_reb_sh`, `_sim_sh`).
pub const GLOBAL_INBOX_UNREAD_CTES: GroupStateCteSet = GroupStateCteSet::empty()
    .with_dismissed()
    .with_consumed()
    .with_rebroadcast_shadow()
    .with_global_inbox_shadow();

/// Row predicate asserting `i.id` is NOT group-dismissed when `es.inbox_state = 'unread'`
/// already excludes self-dismissal (requires `_prop_d` CTE in scope).
pub const CTE_NOT_PROP_DISMISSED_I_SQL: &str = "i.id NOT IN (SELECT id FROM _prop_d)";

/// Row predicate matching `IS_GROUP_DISMISSED_SQL_I` (requires `_prop_d` CTE and alias `es`).
pub const CTE_IS_GROUP_DISMISSED_I_SQL: &str =
    "(COALESCE(es.inbox_state, 'none') = 'dismissed' OR i.id IN (SELECT id FROM _prop_d))";

/// Negation of [`CTE_IS_GROUP_DISMISSED_I_SQL`] (requires `_prop_d` CTE and alias `es`).
pub const CTE_NOT_GROUP_DISMISSED_I_SQL: &str =
    "(COALESCE(es.inbox_state, 'none') != 'dismissed' AND i.id NOT IN (SELECT id FROM _prop_d))";

/// Row predicate matching `IS_GROUP_CONSUMED_SQL_I` (requires `_prop_c` CTE in scope).
///
/// Checks the Bloom-filtered `_prop_c` CTE before probing `consumption_log`.
pub const CTE_IS_GROUP_CONSUMED_I_SQL: &str = "(i.id IN (SELECT id FROM _prop_c) OR EXISTS (
    SELECT 1 FROM consumption_log cl_gc
    WHERE cl_gc.entry_id = i.id AND cl_gc.status = 'consumed'
))";

/// Negation of [`CTE_IS_GROUP_CONSUMED_I_SQL`] (requires `_prop_c` CTE in scope).
///
/// Checks the Bloom-filtered `_prop_c` CTE before probing `consumption_log`.
pub const CTE_NOT_GROUP_CONSUMED_I_SQL: &str =
    "(i.id NOT IN (SELECT id FROM _prop_c) AND NOT EXISTS (
    SELECT 1 FROM consumption_log cl_gc
    WHERE cl_gc.entry_id = i.id AND cl_gc.status = 'consumed'
))";

/// Negation of `IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I` (requires `_reb_sh` CTE in scope).
pub const CTE_NOT_REBROADCAST_SHADOWED_I_SQL: &str = "i.id NOT IN (SELECT id FROM _reb_sh)";

/// Negation of `IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I` (requires `_sim_sh` CTE in scope).
pub const CTE_NOT_GLOBAL_INBOX_SHADOWED_I_SQL: &str = "i.id NOT IN (SELECT id FROM _sim_sh)";

/// Canonical `WHERE` predicate matching live, unread, non-group-dismissed, non-group-consumed,
/// non-rebroadcast-shadowed `entry_state es` rows (requires `_merged`, `_prop_d`, `_prop_c`, and
/// `_reb_sh` CTEs in scope). Keeps `es.inbox_state = 'unread'` as a pure leading equality term so
/// SQLite streams directly from `idx_entry_state_inbox_sort` and evaluates all cheap
/// Bloom-filtered CTE exclusions before probing `consumption_log`.
pub const CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL: &str = concat!(
    "es.inbox_state = 'unread' AND ",
    "es.entry_id NOT IN (SELECT id FROM _merged) AND ",
    "es.entry_id NOT IN (SELECT id FROM _prop_d) AND ",
    "es.entry_id NOT IN (SELECT id FROM _prop_c) AND ",
    "es.entry_id NOT IN (SELECT id FROM _reb_sh) AND ",
    "NOT EXISTS (
        SELECT 1 FROM consumption_log cl_gc
        WHERE cl_gc.entry_id = es.entry_id AND cl_gc.status = 'consumed'
    )"
);

/// Canonical `WHERE` predicate matching Global Inbox unread `entry_state es` rows (live, unread,
/// non-dismissed, non-consumed, non-rebroadcast-shadowed, non-simulcast-shadowed, belonging to a
/// `show_in_inbox = 1` feed). Shared across `count_unread`, `list_filtered_page` Global Inbox
/// Unread, and `archive_batch(AllUnread)` (requires [`GLOBAL_INBOX_UNREAD_CTES`] in scope).
///
/// All cheap Bloom-filtered `NOT IN` CTE checks (`_merged`, `_prop_d`, `_prop_c`, `_reb_sh`,
/// `_sim_sh`) precede the base-table `EXISTS (consumption_log)` and `EXISTS (collection_entries)`
/// probes so excluded rows are filtered out before touching base tables.
pub const CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL: &str = concat!(
    "es.inbox_state = 'unread' AND ",
    "es.entry_id NOT IN (SELECT id FROM _merged) AND ",
    "es.entry_id NOT IN (SELECT id FROM _prop_d) AND ",
    "es.entry_id NOT IN (SELECT id FROM _prop_c) AND ",
    "es.entry_id NOT IN (SELECT id FROM _reb_sh) AND ",
    "es.entry_id NOT IN (SELECT id FROM _sim_sh) AND ",
    "NOT EXISTS (
        SELECT 1 FROM consumption_log cl_gc
        WHERE cl_gc.entry_id = es.entry_id AND cl_gc.status = 'consumed'
    ) AND ",
    "EXISTS (
        SELECT 1 FROM collection_entries ce_fi
        JOIN feed_sources fs_fi ON fs_fi.collection_id = ce_fi.collection_id
        WHERE ce_fi.entry_id = es.entry_id
          AND fs_fi.show_in_inbox = 1
    )"
);

/// Row predicate matching `IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E` keyed on `es.entry_id`
/// (requires `_prot_ids` CTE in scope).
pub const CTE_IS_PROTECTED_ES_SQL: &str = "es.entry_id IN (SELECT id FROM _prot_ids)";

/// Negation of [`CTE_IS_PROTECTED_ES_SQL`] (requires `_prot_ids` CTE in scope).
pub const CTE_NOT_PROTECTED_ES_SQL: &str = "es.entry_id NOT IN (SELECT id FROM _prot_ids)";

/// Tag-scoped rebroadcast shadowing predicate backed by the materialized `_reb_raw` CTE
/// (requires `_reb_raw` in scope, e.g. via `with_dismissed()` or `with_consumed()`), with tag
/// entry alias `e` and member entry alias `i`.
pub const CTE_TAG_REBROADCAST_SHADOW_SQL: &str = " AND NOT EXISTS (
    SELECT 1
    FROM _reb_raw rl_sh
    CROSS JOIN entry_state es_rl_sh ON es_rl_sh.entry_id = rl_sh.reb
    WHERE rl_sh.orig = i.id
      AND es_rl_sh.inbox_state IN ('unread', 'dismissed')
      AND EXISTS (
          SELECT 1 FROM collection_entries ce_rb_t
          WHERE ce_rb_t.collection_id = e.id AND ce_rb_t.entry_id = rl_sh.reb
      )
)";

/// Appends the tag-scoped simulcast shadowing `AND NOT EXISTS (...)` predicate backed by the
/// materialized `_sim` CTE (requires `_sim` in scope, e.g. via `with_dismissed()` or
/// `with_consumed()`), delegating shared sibling eligibility predicates to
/// `push_sibling_predicates`.
pub fn push_cte_tag_simulcast_shadow(
    qb: &mut QueryBuilder<Sqlite>,
    push_sibling_predicates: impl FnOnce(&mut QueryBuilder<Sqlite>),
) {
    qb.push(
        " AND NOT EXISTS (
            SELECT 1
            FROM _sim s_sh
            CROSS JOIN entries e_sib ON e_sib.id = s_sh.b
            LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id
            LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id
            WHERE s_sh.a = i.id
              AND ",
    );
    push_sibling_predicates(qb);
}

/// Composable bitmask selecting which link-driven `MATERIALIZED` CTEs to emit so each caller
/// materializes ONLY the minimal dependency closure required by its active predicates.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct GroupStateCteSet(u8);

impl GroupStateCteSet {
    const DISMISSED: u8 = 1 << 0;
    const CONSUMED: u8 = 1 << 1;
    const REBROADCAST_SHADOW: u8 = 1 << 2;
    const GLOBAL_INBOX_SHADOW: u8 = 1 << 3;
    const BATCH_PROTECTION: u8 = 1 << 4;

    /// Returns an empty set (no CTEs emitted).
    #[must_use]
    pub const fn empty() -> Self {
        Self(0)
    }

    /// Includes `_prop_d` (propagated dismissed across simulcast + rebroadcast edges).
    #[must_use]
    pub const fn with_dismissed(self) -> Self {
        Self(self.0 | Self::DISMISSED)
    }

    /// Includes `_prop_c` (propagated consumed across simulcast + rebroadcast edges).
    #[must_use]
    pub const fn with_consumed(self) -> Self {
        Self(self.0 | Self::CONSUMED)
    }

    /// Includes `_reb_sh` (originals shadowed by a newer live linked rebroadcast in Inbox).
    #[must_use]
    pub const fn with_rebroadcast_shadow(self) -> Self {
        Self(self.0 | Self::REBROADCAST_SHADOW)
    }

    /// Includes `_sim_sh` (entries shadowed in Global Inbox by a higher-priority Feed Inbox sibling).
    #[must_use]
    pub const fn with_global_inbox_shadow(self) -> Self {
        Self(self.0 | Self::GLOBAL_INBOX_SHADOW)
    }

    /// Includes `_prot_ids` (entries protected from batch dismiss).
    #[must_use]
    pub const fn with_batch_protection(self) -> Self {
        Self(self.0 | Self::BATCH_PROTECTION)
    }

    #[must_use]
    const fn has(self, flag: u8) -> bool {
        (self.0 & flag) != 0
    }

    /// Returns `true` when no CTEs are selected.
    #[must_use]
    pub const fn is_empty(self) -> bool {
        self.0 == 0
    }

    /// Returns `true` when `_prop_d` is included.
    #[must_use]
    pub const fn has_dismissed(self) -> bool {
        self.has(Self::DISMISSED)
    }

    /// Returns `true` when `_prop_c` is included.
    #[must_use]
    pub const fn has_consumed(self) -> bool {
        self.has(Self::CONSUMED)
    }

    /// Returns `true` when `_reb_sh` is included.
    #[must_use]
    pub const fn has_rebroadcast_shadow(self) -> bool {
        self.has(Self::REBROADCAST_SHADOW)
    }

    /// Returns `true` when `_sim_sh` is included.
    #[must_use]
    pub const fn has_global_inbox_shadow(self) -> bool {
        self.has(Self::GLOBAL_INBOX_SHADOW)
    }

    /// Visits every required CTE fragment in topological dependency order.
    fn visit_parts(self, mut emit: impl FnMut(&'static str)) {
        if self.is_empty() {
            return;
        }
        let needs_sim = self.has(
            Self::DISMISSED | Self::CONSUMED | Self::GLOBAL_INBOX_SHADOW | Self::BATCH_PROTECTION,
        );
        let needs_reb_raw = self.has(
            Self::DISMISSED | Self::CONSUMED | Self::REBROADCAST_SHADOW | Self::BATCH_PROTECTION,
        );
        let needs_reb = self.has(Self::DISMISSED | Self::CONSUMED);

        emit(MERGED_CTE_SQL);
        if needs_sim {
            emit(SIM_CTES_SQL);
        }
        if needs_reb_raw {
            emit(REB_RAW_CTE_SQL);
        }
        if needs_reb {
            emit(REB_EDGES_CTE_SQL);
        }
        if self.has_dismissed() {
            emit(PROP_DISMISSED_CTES_SQL);
        }
        if self.has_consumed() {
            emit(PROP_CONSUMED_CTES_SQL);
        }
        if self.has_rebroadcast_shadow() {
            emit(REB_SHADOW_CTE_SQL);
        }
        if self.has_global_inbox_shadow() {
            emit(GLOBAL_INBOX_SHADOW_CTE_SQL);
        }
        if self.has(Self::BATCH_PROTECTION) {
            emit(BATCH_PROTECTION_CTES_SQL);
        }
    }

    /// Pushes comma-separated CTE definitions (without leading `WITH `) onto `qb` in topological
    /// dependency order.
    pub fn push_ctes(self, qb: &mut QueryBuilder<Sqlite>) {
        let mut first = true;
        self.visit_parts(|part| {
            if !first {
                qb.push(",\n");
            }
            first = false;
            qb.push(part);
        });
    }

    /// Pushes a complete `WITH ... ` prefix onto `qb` when non-empty.
    pub fn push_with_clause(self, qb: &mut QueryBuilder<Sqlite>) {
        if self.is_empty() {
            return;
        }
        qb.push("WITH ");
        self.push_ctes(qb);
        qb.push("\n");
    }

    /// Renders comma-separated CTE definitions (without leading `WITH `) as a `String` for
    /// static `LazyLock<String>` SQL queries.
    #[must_use]
    pub fn render_ctes(self) -> String {
        let mut parts: Vec<&'static str> = Vec::with_capacity(9);
        self.visit_parts(|part| parts.push(part));
        parts.join(",\n")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cte_set_emits_only_minimal_dependency_closure() {
        assert!(GroupStateCteSet::empty().is_empty());
        assert_eq!(GroupStateCteSet::empty().render_ctes(), "");

        let sim_only = GroupStateCteSet::empty().with_global_inbox_shadow().render_ctes();
        assert!(sim_only.contains("_merged(id)"));
        assert!(sim_only.contains("_sim(a, b)"));
        assert!(sim_only.contains("_sim_sh(id)"));
        assert!(!sim_only.contains("_reb_raw"));
        assert!(!sim_only.contains("_prop_d"));
        assert!(!sim_only.contains("_prop_c"));
        assert!(!sim_only.contains("_prot_ids"));

        let reb_sh_only = GroupStateCteSet::empty().with_rebroadcast_shadow().render_ctes();
        assert!(reb_sh_only.contains("_merged(id)"));
        assert!(reb_sh_only.contains("_reb_raw"));
        assert!(reb_sh_only.contains("_reb_sh(id)"));
        assert!(!reb_sh_only.contains("_sim("));
        assert!(!reb_sh_only.contains("_reb("));

        let consumed_only = GroupStateCteSet::empty().with_consumed().render_ctes();
        assert!(consumed_only.contains("_prop_c(id)"));
        assert!(!consumed_only.contains("_prop_d(id)"));
        assert!(!consumed_only.contains("_reb_sh(id)"));
        assert!(!consumed_only.contains("_sim_sh(id)"));

        let all = GLOBAL_INBOX_UNREAD_CTES.with_batch_protection().render_ctes();
        for expected in [
            "_merged(id)",
            "_sim_live(a, b)",
            "_sim(a, b)",
            "_reb_raw(orig, reb, has_updates)",
            "_reb(a, b)",
            "_prop_d(id)",
            "_prop_c(id)",
            "_reb_sh(id)",
            "_sim_sh(id)",
            "_prot_ids(id)",
        ] {
            assert!(all.contains(expected), "missing CTE {expected}");
        }
    }
}
