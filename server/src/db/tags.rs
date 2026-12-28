use roche_core::UtcDateTime;
use roche_core::identity::{collection_entry_natural_key, deterministic_tag_id, tag_natural_key};
use serde::{Deserialize, Serialize};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection, SqlitePool};

#[cfg(test)]
use super::DbError;
use super::{
    ActivityEntityType, DbResult as Result, EntryKind, HexColor, SyncRepo, WriteLock, WriteTx,
    entries_core::{
        self, EntryInsertParams, IS_GROUP_CONSUMED_SQL_I, IS_GROUP_DISMISSED_SQL_I,
        IS_IN_ANY_WANT_QUEUE_SQL_I, IS_IN_ANY_WANT_QUEUE_SQL_SIB, IS_LIVE_ITEM_SQL,
        IS_LIVE_SIBLING_SQL, SIBLING_HIGHER_PRIORITY_SQL_I,
    },
    group_state_cte::{
        CTE_NOT_GROUP_CONSUMED_I_SQL, CTE_NOT_GROUP_DISMISSED_I_SQL, GroupStateCteSet,
    },
};

/// Query execution strategy for tag unread counts:
/// - `MaterializedCtes`: amortizes simulcast/rebroadcast link-graph propagation once across bulk
///   `TagRepo::list` / `list_in_tx` reads and reuses `_reb_raw` / `_sim` for tag-scoped shadowing.
/// - `Correlated`: avoids materializing full-DB CTEs during single-tag point lookups (`get`,
///   `list_for_item`, and `WriteTx`-scoped `get_or_create_and_attach_in_tx`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TagQueryStrategy {
    MaterializedCtes,
    Correlated,
}

const TAG_REBROADCAST_SHADOW_CORRELATED_SQL: &str = " AND NOT EXISTS (
    SELECT 1
    FROM rebroadcast_links rl_sh
    JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id
    JOIN entry_state es_rl_sh ON es_rl_sh.entry_id = e_rl_sh.id
    WHERE rl_sh.original_entry_id = i.id
      AND rl_sh.status = 'linked'
      AND e_rl_sh.merged_into_id IS NULL
      AND es_rl_sh.inbox_state IN ('unread', 'dismissed')
      AND EXISTS (
          SELECT 1 FROM collection_entries ce_rb_t
          WHERE ce_rb_t.collection_id = e.id AND ce_rb_t.entry_id = e_rl_sh.id
      )
)";

const TAG_REBROADCAST_SHADOW_CTE_SQL: &str = " AND NOT EXISTS (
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

fn push_tag_simulcast_shadow_sibling_predicates(qb: &mut QueryBuilder<Sqlite>) {
    qb.push(SIBLING_HIGHER_PRIORITY_SQL_I)
        .push(" AND ")
        .push(IS_LIVE_SIBLING_SQL)
        .push(
            " AND EXISTS (
                  SELECT 1 FROM collection_entries ce_sib_t
                  WHERE ce_sib_t.collection_id = e.id AND ce_sib_t.entry_id = e_sib.id
              )
              AND (
                  es_sib.inbox_state = 'unread'
                  OR (COALESCE(es_sib.inbox_state, 'none') = 'none' AND (es_sib.read_at IS NULL OR ",
        )
        .push(IS_IN_ANY_WANT_QUEUE_SQL_SIB)
        .push("))))");
}

fn push_tag_simulcast_shadow_cte(qb: &mut QueryBuilder<Sqlite>) {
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
    push_tag_simulcast_shadow_sibling_predicates(qb);
}

fn push_tag_simulcast_shadow_correlated(qb: &mut QueryBuilder<Sqlite>) {
    qb.push(" AND NOT (");
    for arm in 0..2 {
        if arm == 1 {
            qb.push(" OR ");
        }
        if arm == 0 {
            qb.push(
                "EXISTS (
                    SELECT 1
                    FROM entry_links el_sa
                    JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id
                    LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id
                    LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id
                    WHERE el_sa.entry_a_id = i.id
                      AND el_sa.status = 'linked'",
            );
        } else {
            qb.push(
                "EXISTS (
                    SELECT 1
                    FROM entry_links el_sb
                    JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id
                    LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id
                    LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id
                    WHERE el_sb.entry_b_id = i.id
                      AND el_sb.status = 'linked'",
            );
        }
        qb.push(" AND e_sib.merged_into_id IS NULL AND ");
        push_tag_simulcast_shadow_sibling_predicates(qb);
    }
    qb.push(")");
}

fn build_tag_select_query(
    strategy: TagQueryStrategy,
    suffix: &'static str,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::new("");
    if strategy == TagQueryStrategy::MaterializedCtes {
        GroupStateCteSet::empty().with_dismissed().with_consumed().push_with_clause(&mut qb);
    }
    qb.push(
        "SELECT e.id,
       e.title AS name,
       cs.color,
       e.created_at,
       (SELECT COUNT(*)
        FROM collection_entries ce
        LEFT JOIN entry_state es ON es.entry_id = ce.entry_id
        LEFT JOIN entry_content ec ON ec.entry_id = ce.entry_id
        JOIN entries i ON i.id = ce.entry_id
        WHERE ce.collection_id = e.id
          AND i.merged_into_id IS NULL
          AND ",
    );
    qb.push(IS_LIVE_ITEM_SQL)
        .push(
            "
          AND (
              es.inbox_state = 'unread'
              OR (
                  COALESCE(es.inbox_state, 'none') = 'none'
                  AND (
                      es.read_at IS NULL
                      OR ",
        )
        .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
        .push(
            "
                  )
              )
          )",
        );
    match strategy {
        TagQueryStrategy::MaterializedCtes => {
            qb.push(" AND ")
                .push(CTE_NOT_GROUP_DISMISSED_I_SQL)
                .push(" AND ")
                .push(CTE_NOT_GROUP_CONSUMED_I_SQL)
                .push(TAG_REBROADCAST_SHADOW_CTE_SQL);
            push_tag_simulcast_shadow_cte(&mut qb);
        }
        TagQueryStrategy::Correlated => {
            qb.push(" AND NOT ")
                .push(IS_GROUP_DISMISSED_SQL_I)
                .push(" AND NOT ")
                .push(IS_GROUP_CONSUMED_SQL_I)
                .push(TAG_REBROADCAST_SHADOW_CORRELATED_SQL);
            push_tag_simulcast_shadow_correlated(&mut qb);
        }
    }
    qb.push(
        ") AS unread_count
FROM entries e
JOIN collection_specs cs ON cs.collection_id = e.id ",
    );
    qb.push(suffix);
    qb
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct Tag {
    pub id: String,
    pub name: String,
    pub color: Option<HexColor>,
    pub created_at: UtcDateTime,
    pub unread_count: i64,
}

pub struct TagRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
}

impl<'a> TagRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    pub async fn get(&self, id: &str) -> Result<Option<Tag>> {
        let mut qb = build_tag_select_query(
            TagQueryStrategy::Correlated,
            "WHERE cs.collection_role = 'tag' AND e.merged_into_id IS NULL AND e.id = ",
        );
        qb.push_bind(id.to_owned());
        Ok(qb.build_query_as::<Tag>().fetch_optional(self.pool).await?)
    }

    pub async fn list(&self) -> Result<Vec<Tag>> {
        let mut conn = self.pool.acquire().await?;
        Self::list_in_tx(&mut conn).await
    }

    pub(crate) async fn list_in_tx(conn: &mut SqliteConnection) -> Result<Vec<Tag>> {
        let mut qb = build_tag_select_query(
            TagQueryStrategy::MaterializedCtes,
            concat!(
                "WHERE cs.collection_role = 'tag' AND e.merged_into_id IS NULL ORDER BY ",
                crate::db::sql_order_by_title!("e.title", "ASC"),
                ", e.id ASC"
            ),
        );
        Ok(qb.build_query_as::<Tag>().fetch_all(conn).await?)
    }

    pub(crate) async fn get_or_create_in_tx(
        tx: &mut WriteTx<'_>,
        name: &str,
        color: Option<&HexColor>,
        created_at: UtcDateTime,
        now: UtcDateTime,
    ) -> std::result::Result<String, sqlx::Error> {
        let new_tag_id = deterministic_tag_id(name);
        let nat_key = tag_natural_key(name);
        let slug = format!("tag:{nat_key}");
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Tag, &nat_key).await?;

        let existing_id = sqlx::query_scalar!(
            "SELECT e.id
             FROM entries e
             JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE cs.collection_role = 'tag'
               AND (e.id = ? OR cs.slug = ? OR LOWER(e.title) = LOWER(?))
             LIMIT 1",
            new_tag_id,
            slug,
            name,
        )
        .fetch_optional(tx.conn())
        .await?;

        if let Some(id) = existing_id {
            return Ok(id);
        }

        let inserted = entries_core::insert_entry_row_or_ignore_in_tx(
            tx,
            &EntryInsertParams::minimal(&new_tag_id, EntryKind::Collection, name, created_at, now),
        )
        .await?;

        if inserted {
            sqlx::query!(
                "INSERT OR IGNORE INTO collection_specs (collection_id, slug, collection_role, color)
                 VALUES (?, ?, 'tag', ?)",
                new_tag_id,
                slug,
                color as _,
            )
            .execute(tx.conn())
            .await?;
            entries_core::upsert_entry_identifier_in_tx(tx.conn(), &new_tag_id, "tag", &nat_key)
                .await?;
        }
        sqlx::query_scalar!(
            "SELECT e.id
             FROM entries e
             JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE cs.collection_role = 'tag'
               AND (e.id = ? OR cs.slug = ? OR LOWER(e.title) = LOWER(?))
             LIMIT 1",
            new_tag_id,
            slug,
            name,
        )
        .fetch_one(tx.conn())
        .await
    }

    pub(crate) async fn get_or_create_and_attach_in_tx(
        tx: &mut WriteTx<'_>,
        item_id: &str,
        name: &str,
        now: UtcDateTime,
    ) -> std::result::Result<Tag, sqlx::Error> {
        let tag_id = Self::get_or_create_in_tx(tx, name, None, now, now).await?;
        Self::attach_in_tx(tx, item_id, &tag_id, now).await?;

        let mut qb = build_tag_select_query(
            TagQueryStrategy::Correlated,
            "WHERE cs.collection_role = 'tag' AND e.merged_into_id IS NULL AND e.id = ",
        );
        qb.push_bind(tag_id.clone());
        let tag = qb.build_query_as::<Tag>().fetch_one(tx.conn()).await?;
        Ok(tag)
    }

    pub(crate) async fn attach_in_tx(
        tx: &mut WriteTx<'_>,
        item_id: &str,
        tag_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let nat_key = collection_entry_natural_key(tag_id, item_id);
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &nat_key).await?;
        let ce_hlc = tx.next_hlc().await?;
        let res = sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
             SELECT cs.collection_id, ?, ?, ?
             FROM collection_specs cs
             WHERE cs.collection_id = ? AND cs.collection_role = 'tag'",
        )
        .bind(item_id)
        .bind(now)
        .bind(&ce_hlc)
        .bind(tag_id)
        .execute(tx.conn())
        .await?;
        if res.rows_affected() > 0 {
            let state_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entry_state
                 SET interaction_updated_at = ?, updated_at = ?, hlc = ?
                 WHERE entry_id = ?",
            )
            .bind(now)
            .bind(now)
            .bind(&state_hlc)
            .bind(item_id)
            .execute(tx.conn())
            .await?;
        }
        Ok(())
    }

    pub async fn add_to_item(&self, item_id: &str, tag_id: &str) -> Result<()> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        Self::attach_in_tx(&mut tx, item_id, tag_id, now).await?;
        tx.commit().await?;
        Ok(())
    }

    pub async fn add_named_to_item(&self, item_id: &str, name: &str) -> Result<Tag> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let tag = Self::get_or_create_and_attach_in_tx(&mut tx, item_id, name, now).await?;
        tx.commit().await?;
        Ok(tag)
    }

    pub async fn remove_from_item(&self, item_id: &str, tag_id: &str) -> Result<bool> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let res = sqlx::query!(
            "DELETE FROM collection_entries
             WHERE collection_id = ?
               AND entry_id = ?
               AND EXISTS (
                   SELECT 1 FROM collection_specs cs
                   WHERE cs.collection_id = collection_entries.collection_id
                     AND cs.collection_role = 'tag'
               )",
            tag_id,
            item_id,
        )
        .execute(tx.conn())
        .await?;
        if res.rows_affected() == 0 {
            return Ok(false);
        }
        let nat_key = collection_entry_natural_key(tag_id, item_id);
        SyncRepo::record_tombstone(&mut tx, ActivityEntityType::CollectionEntry, &nat_key, now)
            .await?;
        let state_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entry_state
             SET interaction_updated_at = ?, updated_at = ?, hlc = ?
             WHERE entry_id = ?",
        )
        .bind(now)
        .bind(now)
        .bind(&state_hlc)
        .bind(item_id)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(true)
    }

    pub async fn list_for_item(&self, item_id: &str) -> Result<Vec<Tag>> {
        let mut qb = build_tag_select_query(
            TagQueryStrategy::Correlated,
            "WHERE cs.collection_role = 'tag'
       AND e.merged_into_id IS NULL
       AND EXISTS (
           SELECT 1 FROM collection_entries ce_item
           WHERE ce_item.collection_id = e.id AND ce_item.entry_id = ",
        );
        qb.push_bind(item_id.to_owned());
        qb.push(concat!(
            ") ORDER BY ",
            crate::db::sql_order_by_title!("e.title", "ASC"),
            ", e.id ASC"
        ));
        Ok(qb.build_query_as::<Tag>().fetch_all(self.pool).await?)
    }
}

#[cfg(test)]
impl TagRepo<'_> {
    pub async fn create(&self, name: &str, color: Option<&HexColor>) -> Result<Tag> {
        let id = deterministic_tag_id(name);
        let nat_key = tag_natural_key(name);
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Tag, &nat_key).await?;

        let existing = sqlx::query_scalar!(
            "SELECT e.id
             FROM entries e
             JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE cs.collection_role = 'tag' AND (e.id = ? OR LOWER(e.title) = LOWER(?))
             LIMIT 1",
            id,
            name,
        )
        .fetch_optional(tx.conn())
        .await?;
        if existing.is_some() {
            return Err(DbError::Conflict(format!("Tag '{name}' already exists")));
        }

        let id = Self::get_or_create_in_tx(&mut tx, name, color, now, now).await?;

        tx.commit().await?;

        Ok(Tag {
            id,
            name: name.to_string(),
            color: color.cloned(),
            created_at: now,
            unread_count: 0,
        })
    }

    pub async fn update(
        &self,
        id: &str,
        name: Option<&str>,
        color: Option<&HexColor>,
    ) -> Result<bool> {
        if name.is_none() && color.is_none() {
            return Ok(self.get(id).await?.is_some());
        }

        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let exists = sqlx::query_scalar!(
            "SELECT 1 AS \"found!: i64\" FROM collection_specs WHERE collection_id = ? AND collection_role = 'tag'",
            id,
        )
        .fetch_optional(tx.conn())
        .await?;
        if exists.is_none() {
            return Ok(false);
        }

        if let Some(n) = name {
            let nat_key = tag_natural_key(n);
            let slug = format!("tag:{nat_key}");
            let duplicate = sqlx::query_scalar!(
                "SELECT e.id
                 FROM entries e
                 JOIN collection_specs cs ON cs.collection_id = e.id
                 WHERE cs.collection_role = 'tag'
                   AND e.id != ?
                   AND (cs.slug = ? OR LOWER(e.title) = LOWER(?))
                 LIMIT 1",
                id,
                slug,
                n,
            )
            .fetch_optional(tx.conn())
            .await?;
            if duplicate.is_some() {
                return Err(DbError::Conflict(format!("Tag '{n}' already exists")));
            }
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(n)
                .bind(now)
                .bind(&entry_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
            sqlx::query!("UPDATE collection_specs SET slug = ? WHERE collection_id = ?", slug, id)
                .execute(tx.conn())
                .await?;
            entries_core::replace_entry_identifier_in_tx(tx.conn(), id, "tag", &nat_key).await?;
        }

        if let Some(c) = color {
            sqlx::query!(
                "UPDATE collection_specs SET color = ? WHERE collection_id = ?",
                c as _,
                id,
            )
            .execute(tx.conn())
            .await?;
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET updated_at = ?, hlc = ? WHERE id = ?")
                .bind(now)
                .bind(&entry_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
        }

        tx.commit().await?;
        Ok(true)
    }

    pub async fn delete(&self, id: &str) -> Result<bool> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let exists = sqlx::query_scalar!(
            "SELECT 1 AS \"found!: i64\" FROM collection_specs WHERE collection_id = ? AND collection_role = 'tag'",
            id,
        )
        .fetch_optional(tx.conn())
        .await?;
        if exists.is_none() {
            return Ok(false);
        }

        let deleted_name = sqlx::query_scalar!(
            "DELETE FROM entries WHERE id = ? RETURNING title AS \"title!: String\"",
            id,
        )
        .fetch_optional(tx.conn())
        .await?;
        let Some(tag_name) = deleted_name else {
            return Ok(false);
        };

        SyncRepo::record_tombstone(
            &mut tx,
            ActivityEntityType::Tag,
            &tag_natural_key(&tag_name),
            now,
        )
        .await?;
        tx.commit().await?;
        Ok(true)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use roche_core::UtcDateTime;
    use url::Url;

    use crate::db::{
        ContentType, Db, EntryKind, ItemFilter, ItemStatus, ItemStatusFilter, ManualItemInput,
        ReadAtPatch, UpsertEntryInput,
    };

    #[tokio::test]
    async fn test_tag_unread_count_matches_unread_filter_for_read_wtr_item_and_excludes_non_reader()
    {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let url = Url::parse("https://example.com/wtr-reread").unwrap();
        let (item, tags) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &url,
                title: "Re-read Essay",
                summary: None,
                content_html: Some("<p>Body</p>"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &["essays".to_owned()],
            })
            .await
            .unwrap();
        let tag_id = &tags[0].id;
        assert_eq!(tags[0].unread_count, 1);

        // Tag a non-reader catalog entry (Movie with no entry_content / entry_state) — must NOT count
        let movie = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Stalker".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.tags().add_to_item(&movie.id, tag_id).await.unwrap();
        assert_eq!(db.tags().get(tag_id).await.unwrap().unwrap().unread_count, 1);

        // Mark item read and archive (removes from Want-to-Read) -> unread_count drops to 0
        db.items()
            .update_with_source(
                &item.id,
                Some(ItemStatus::Archived),
                None,
                Some(1.0),
                ReadAtPatch::MarkRead(UtcDateTime::now()),
                None,
            )
            .await
            .unwrap();
        let unread_page_archived = db
            .items()
            .list_filtered_page(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                tag_id: Some(tag_id.clone()),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        assert_eq!(unread_page_archived.items.len(), 0);
        assert_eq!(db.tags().get(tag_id).await.unwrap().unwrap().unread_count, 0);

        // Re-add read item to Want-to-Read (read_at IS NOT NULL, in WTR) -> unread_count == 1
        db.catalog().add_collection_entry("want:read", &item.id, None).await.unwrap();
        let unread_page_reread = db
            .items()
            .list_filtered_page(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                tag_id: Some(tag_id.clone()),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        assert_eq!(unread_page_reread.items.len(), 1);
        assert_eq!(unread_page_reread.items[0].id, item.id);
        assert!(unread_page_reread.items[0].read_at.is_some());
        assert_eq!(db.tags().get(tag_id).await.unwrap().unwrap().unread_count, 1);
        assert_eq!(db.tags().list().await.unwrap()[0].unread_count, 1);
        assert_eq!(db.tags().list_for_item(&item.id).await.unwrap()[0].unread_count, 1);
    }
}
