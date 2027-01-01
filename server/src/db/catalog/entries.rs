use std::collections::{BTreeMap, HashMap, HashSet};

use roche_core::UtcDateTime;
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use roche_core::{
    identity::deterministic_title_entry_id,
    identity_norm::{
        choose_deterministic_entry_id, normalize_identifier_scheme, normalize_identifier_value,
        normalize_spotify_identifier, strip_album_edition_suffix,
    },
};

use super::{
    CatalogRepo,
    batch::BatchTxCache,
    models::{
        CatalogEntry, ConsumptionLogRow, EntryDetailView, EntryIdentifier, EntryReaderMeta,
        RawEntryRow, UpdateEntryInput, UpsertEntryInput, collection_immutable_reason,
        is_dynamic_rule, raw_entry_columns,
    },
};
use crate::{
    db::{
        DbError, DbResult, WriteTx,
        entries_core::{self, EntryInsertParams},
    },
    domain::{CollectionRole, ContentType, EntryKind},
};

/// Optional SQL-level exclusions for [`CatalogRepo::search_entries_with_options`] applied before
/// `LIMIT` so workspace search never starves catalog results behind collections or subscribed feeds.
#[derive(Debug, Default, Clone, Copy)]
pub struct CatalogSearchOptions {
    pub exclude_collections: bool,
    pub exclude_subscribed_feeds: bool,
}

/// Optional transaction-level overrides for [`CatalogRepo::upsert_entry_in_tx`].
#[derive(Default)]
pub struct UpsertEntryTxOptions<'a> {
    pub explicit_created_at: Option<UtcDateTime>,
    pub explicit_hlc: Option<&'a str>,
    pub cache: Option<&'a mut BatchTxCache>,
}

struct PreparedUpsertEntry<'a> {
    kind: EntryKind,
    title: &'a str,
    clean_creators: Vec<String>,
    clean_url: Option<&'a str>,
    omit_shared_url_ident: bool,
    normalized_idents: Vec<EntryIdentifier>,
    creators_json: String,
    metadata_json: String,
    clean_summary: Option<&'a str>,
    clean_thumb: Option<&'a str>,
    effective_release_year: Option<i32>,
}

fn prepare_upsert_entry<'a>(
    input: &'a UpsertEntryInput,
    kind: EntryKind,
    title: &'a str,
) -> DbResult<PreparedUpsertEntry<'a>> {
    let clean_creators: Vec<String> = input
        .creators
        .iter()
        .map(|c| c.trim())
        .filter(|c| !c.is_empty())
        .map(ToOwned::to_owned)
        .collect();
    let clean_url = input.url.as_deref().map(str::trim).filter(|s| !s.is_empty());

    let omit_shared_url_ident =
        entries_core::should_preserve_omitted_url_identity(kind, &input.identifiers);
    let mut normalized_idents: Vec<EntryIdentifier> = Vec::new();
    let mut seen_idents: HashSet<(String, String)> = HashSet::new();
    if let Some(u) = clean_url {
        if !omit_shared_url_ident {
            let val = normalize_identifier_value(kind, "url", u);
            if !val.is_empty() && seen_idents.insert(("url".to_owned(), val.clone())) {
                normalized_idents.push(EntryIdentifier { scheme: "url".to_owned(), value: val });
            }
        }
        if let Some(arxiv_id) = crate::util::media_urls::extract_arxiv_id(u) {
            let norm_arxiv = normalize_identifier_value(kind, "arxiv", &arxiv_id);
            if !norm_arxiv.is_empty()
                && seen_idents.insert(("arxiv".to_owned(), norm_arxiv.clone()))
            {
                normalized_idents
                    .push(EntryIdentifier { scheme: "arxiv".to_owned(), value: norm_arxiv });
            }
        }
    }
    for ident in &input.identifiers {
        let scheme = normalize_identifier_scheme(&ident.scheme);
        if matches!(scheme.as_str(), "slug" | "tag" | "feed_url") {
            return Err(DbError::InvalidInput(format!(
                "Identifier scheme '{scheme}' is reserved for internal collections and feeds"
            )));
        }
        let val = normalize_identifier_value(kind, &scheme, &ident.value);
        if !scheme.is_empty()
            && !val.is_empty()
            && seen_idents.insert((scheme.clone(), val.clone()))
        {
            normalized_idents.push(EntryIdentifier { scheme, value: val });
        }
    }

    let creators_json = serde_json::to_string(&clean_creators).unwrap_or_else(|_| "[]".to_owned());
    let metadata_json = input
        .metadata
        .as_ref()
        .filter(|v| v.is_object())
        .and_then(|v| serde_json::to_string(v).ok())
        .unwrap_or_else(|| "{}".to_owned());
    let clean_summary = input.summary.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let clean_thumb = input.thumbnail_url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let effective_release_year =
        input.release_year.or_else(|| input.published_at.map(UtcDateTime::year));

    Ok(PreparedUpsertEntry {
        kind,
        title,
        clean_creators,
        clean_url,
        omit_shared_url_ident,
        normalized_idents,
        creators_json,
        metadata_json,
        clean_summary,
        clean_thumb,
        effective_release_year,
    })
}

/// Controls how [`CatalogRepo::apply_media_art_enrichment_with_policy`] interacts with user-edited
/// entries (`metadata_json.edited_hlc`) and existing usable artwork URLs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MediaArtWritePolicy {
    /// Automatic media-art enrichment (`Book`/`Movie`/`Tv`/`Game`): skips user-edited entries
    /// completely and never stamps `edited_hlc` on unedited entries.
    AutoSkipUserEdited,
    /// Automatic cover/identifier backfill (e.g. `Album` cover repair): never skips user-edited
    /// entries, only writes `thumbnail_url` when missing/unusable, attaches missing identifiers,
    /// never stamps `edited_hlc` on unedited entries, and advances `edited_hlc` when filling
    /// fields on an already-edited entry so CRDT peers converge.
    FillMissingOnly,
    /// Explicit user-triggered refresh: replaces an existing cover on unedited entries without
    /// stamping `edited_hlc`, while on user-edited entries only fills missing/unusable fields and
    /// advances `edited_hlc` when bibliographic fields change.
    ForceRefresh,
}

impl CatalogRepo<'_> {
    /// Looks up the live canonical `entry_id` owning `(scheme, value)`, if any.
    pub async fn find_entry_id_by_identifier(
        &self,
        scheme: &str,
        value: &str,
    ) -> DbResult<Option<String>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let found = match crate::db::entries_core::find_entry_id_by_identifier_in_tx(
            tx.conn(),
            scheme,
            value,
        )
        .await?
        {
            Some(raw_id) => Self::follow_merged_id_in_tx(tx.conn(), &raw_id).await?,
            None => None,
        };
        tx.commit().await?;
        Ok(found)
    }

    /// Replaces any prior identifier rows for `(entry_id, scheme)` with a single canonical `value`
    /// (used when a replacement local document upload overwrites an existing entry's file).
    pub async fn replace_entry_identifier_for_scheme(
        &self,
        entry_id: &str,
        scheme: &str,
        value: &str,
    ) -> DbResult<()> {
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        sqlx::query(
            "DELETE FROM entry_identifiers
             WHERE entry_id = ? AND scheme = ? AND value != ?",
        )
        .bind(entry_id)
        .bind(scheme)
        .bind(value)
        .execute(tx.conn())
        .await?;
        let _ = crate::db::entries_core::upsert_entry_identifier_changed_in_tx(
            tx.conn(),
            entry_id,
            scheme,
            value,
        )
        .await?;
        tx.commit().await?;
        Ok(())
    }

    pub async fn get_entry(&self, id: &str) -> DbResult<Option<CatalogEntry>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let entry = Self::get_entry_in_tx(tx.conn(), id).await?;
        tx.commit().await?;
        Ok(entry)
    }

    pub(super) async fn get_entry_in_tx(
        conn: &mut SqliteConnection,
        id: &str,
    ) -> DbResult<Option<CatalogEntry>> {
        let Some(raw) = Self::get_entry_raw_in_tx(&mut *conn, id).await? else {
            return Ok(None);
        };
        let idents = Self::load_identifiers_for_one_in_tx(&mut *conn, &raw.id).await?;
        Ok(Some(raw.into_entry(idents)))
    }

    pub(super) async fn get_entry_raw_in_tx(
        conn: &mut SqliteConnection,
        id: &str,
    ) -> DbResult<Option<RawEntryRow>> {
        let Some(target_id) = Self::follow_merged_id_in_tx(&mut *conn, id).await? else {
            return Ok(None);
        };
        let row: Option<RawEntryRow> = sqlx::query_as(concat!(
            "SELECT ",
            raw_entry_columns!(),
            " FROM entries WHERE id = ? AND merged_into_id IS NULL"
        ))
        .bind(&target_id)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(row)
    }

    /// Lightweight single-query reader metadata lookup for an already-loaded live entry,
    /// avoiding `get_entry_detail`'s full child/parent/log hydration in reader views.
    pub async fn get_entry_reader_meta(&self, id: &str) -> DbResult<Option<EntryReaderMeta>> {
        let row: Option<EntryReaderMeta> = sqlx::query_as(
            "SELECT e.release_year,
                    (SELECT ei.value
                     FROM entry_identifiers ei
                     WHERE ei.entry_id = e.id AND LOWER(ei.scheme) = 'arxiv'
                     ORDER BY ei.value ASC
                     LIMIT 1) AS arxiv_id,
                    EXISTS (
                        SELECT 1
                        FROM collection_entries ce
                        JOIN entries p ON p.id = ce.collection_id
                        LEFT JOIN collection_specs cs ON cs.collection_id = p.id
                        WHERE ce.entry_id = e.id
                          AND p.merged_into_id IS NULL
                          AND p.kind = 'collection'
                          AND (cs.collection_role IS NULL
                               OR cs.collection_role NOT IN ('system', 'tag'))
                    ) AS has_parent_collection
             FROM entries e
             WHERE e.id = ? AND e.merged_into_id IS NULL",
        )
        .bind(id)
        .fetch_optional(self.pool)
        .await?;
        Ok(row)
    }

    pub async fn get_entry_detail(&self, id: &str) -> DbResult<Option<EntryDetailView>> {
        const ENTRY_DETAIL_LOG_LIMIT: i64 = 100;

        let mut tx = crate::db::begin_read(self.pool).await?;
        let Some(entry) = Self::get_entry_in_tx(tx.conn(), id).await? else {
            return Ok(None);
        };
        let child_rows = Self::load_entry_detail_child_rows_in_tx(tx.conn(), &entry).await?;
        let children = Self::hydrate_entries_in_tx(tx.conn(), child_rows).await?;

        let parent_rows: Vec<RawEntryRow> = sqlx::query_as(concat!(
            "SELECT ",
            raw_entry_columns!(e),
            " FROM collection_entries ce
             JOIN entries e ON e.id = ce.collection_id
             LEFT JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE ce.entry_id = ?
               AND e.merged_into_id IS NULL
               AND (cs.collection_role IS NULL OR cs.collection_role NOT IN ('system', 'tag'))
             ORDER BY ",
            crate::db::sql_order_by_title!("e.title", "ASC"),
            ", e.id ASC"
        ))
        .bind(&entry.id)
        .fetch_all(tx.conn())
        .await?;
        let parents = Self::hydrate_entries_in_tx(tx.conn(), parent_rows).await?;

        let total_log_count_raw: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM consumption_log WHERE entry_id = ?")
                .bind(&entry.id)
                .fetch_one(tx.conn())
                .await?;
        let total_log_count = usize::try_from(total_log_count_raw).unwrap_or(0);

        let log_history: Vec<ConsumptionLogRow> = sqlx::query_as(
            "SELECT id, entry_id, ts, status, notes, created_at
             FROM consumption_log
             WHERE entry_id = ?
             ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ts) DESC, id DESC
             LIMIT ?",
        )
        .bind(&entry.id)
        .bind(ENTRY_DETAIL_LOG_LIMIT)
        .fetch_all(tx.conn())
        .await?;

        tx.commit().await?;
        Ok(Some(EntryDetailView { entry, children, parents, log_history, total_log_count }))
    }

    async fn fetch_collection_child_rows_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        extra_where: &str,
        limit: Option<i64>,
    ) -> std::result::Result<Vec<RawEntryRow>, sqlx::Error> {
        let mut qb = QueryBuilder::<Sqlite>::new(concat!(
            "SELECT ",
            raw_entry_columns!(e),
            " FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             WHERE ce.collection_id = ",
        ));
        qb.push_bind(collection_id).push(" AND e.merged_into_id IS NULL").push(extra_where).push(
            concat!(
                " ORDER BY ce.position ASC NULLS LAST,
                         COALESCE(e.release_year, 0) DESC, ",
                crate::db::sql_order_by_title!("e.title", "ASC"),
                ", e.id ASC"
            ),
        );
        if let Some(lim) = limit {
            qb.push(" LIMIT ").push_bind(lim);
        }
        qb.build_query_as::<RawEntryRow>().fetch_all(&mut *conn).await
    }

    async fn load_entry_detail_child_rows_in_tx(
        conn: &mut SqliteConnection,
        entry: &CatalogEntry,
    ) -> DbResult<Vec<RawEntryRow>> {
        const ARTIST_DETAIL_SONG_SAMPLE_LIMIT: i64 = 16;

        if entry.kind == EntryKind::Artist {
            // Load all non-song works (albums, books, films, etc.) plus a small bounded sample of
            // song children so prolific artists never truncate albums or hydrate thousands of tracks.
            let mut non_song_rows = Self::fetch_collection_child_rows_in_tx(
                conn,
                &entry.id,
                " AND e.kind != 'song'",
                None,
            )
            .await?;
            let song_sample = Self::fetch_collection_child_rows_in_tx(
                conn,
                &entry.id,
                " AND e.kind = 'song'",
                Some(ARTIST_DETAIL_SONG_SAMPLE_LIMIT),
            )
            .await?;
            non_song_rows.extend(song_sample);
            Ok(non_song_rows)
        } else {
            Ok(Self::fetch_collection_child_rows_in_tx(conn, &entry.id, "", None).await?)
        }
    }

    #[cfg(test)]
    pub async fn search_entries(
        &self,
        query: Option<&str>,
        kind: Option<EntryKind>,
        limit: usize,
    ) -> DbResult<Vec<CatalogEntry>> {
        self.search_entries_with_options(query, kind, limit, CatalogSearchOptions::default()).await
    }

    pub async fn search_entries_with_options(
        &self,
        query: Option<&str>,
        kind: Option<EntryKind>,
        limit: usize,
        options: CatalogSearchOptions,
    ) -> DbResult<Vec<CatalogEntry>> {
        let cap = i64::try_from(limit.clamp(1, 500)).unwrap_or(100);
        let trimmed = query.map(str::trim).filter(|s| !s.is_empty());
        let mut qb = QueryBuilder::<Sqlite>::new(concat!(
            "SELECT ",
            raw_entry_columns!(e),
            " FROM entries e
             LEFT JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE e.merged_into_id IS NULL
               AND (cs.collection_role IS NULL OR cs.collection_role NOT IN ('system', 'want', 'tag'))"
        ));
        if options.exclude_collections {
            qb.push(" AND e.kind != 'collection'");
        }
        if options.exclude_subscribed_feeds {
            qb.push(
                " AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collection_id = e.id)",
            );
        }
        if let Some(k) = kind {
            qb.push(" AND e.kind = ").push_bind(k);
        }
        if let Some(q) = trimmed {
            let terms = crate::db::ItemFilter::tokenize_search_terms(q);
            let Some(fts_query) =
                crate::db::search_sql::build_scoped_fts_query(&terms, "title creators summary")
            else {
                return Ok(Vec::new());
            };
            let pre_bounded: String =
                q.chars().take(crate::db::MAX_SEARCH_QUERY_CHARS * 2).collect();
            let nfc_q = roche_core::identity_norm::normalize_nfc(&pre_bounded);
            let bounded_q: String = nfc_q.chars().take(crate::db::MAX_SEARCH_QUERY_CHARS).collect();
            let escaped = crate::db::escape_like_literal(&bounded_q);
            let ident_pattern = format!("%{escaped}%");
            qb.push(" AND (e.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ")
                .push_bind(fts_query)
                .push(") OR EXISTS (SELECT 1 FROM entry_identifiers ei WHERE ei.entry_id = e.id AND ei.value LIKE ")
                .push_bind(ident_pattern)
                .push(" ESCAPE '\\'))");
        }
        qb.push(concat!(
            " ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', e.updated_at) DESC, ",
            crate::db::sql_order_by_title!("e.title", "ASC"),
            ", e.id ASC LIMIT "
        ))
        .push_bind(cap);
        let mut tx = crate::db::begin_read(self.pool).await?;
        let rows: Vec<RawEntryRow> = qb.build_query_as().fetch_all(tx.conn()).await?;
        let entries = Self::hydrate_entries_in_tx(tx.conn(), rows).await?;
        tx.commit().await?;
        Ok(entries)
    }

    pub async fn find_artist_ids_by_names(
        &self,
        names: &[String],
    ) -> DbResult<HashMap<String, String>> {
        let mut ascii_seen: HashSet<String> = HashSet::new();
        let mut ascii_lower_keys: Vec<String> = Vec::new();
        let mut non_ascii_seen: HashSet<String> = HashSet::new();
        for name in names {
            let trimmed = name.trim();
            if trimmed.is_empty() {
                continue;
            }
            let lower = trimmed.to_lowercase();
            if lower.is_ascii() {
                if ascii_seen.insert(lower.clone()) {
                    ascii_lower_keys.push(lower);
                }
            } else {
                non_ascii_seen.insert(lower);
            }
        }
        if ascii_seen.is_empty() && non_ascii_seen.is_empty() {
            return Ok(HashMap::new());
        }

        let mut out = HashMap::with_capacity(ascii_seen.len() + non_ascii_seen.len());
        let mut conn = self.pool.acquire().await?;

        // Fast indexed lookup via `idx_entries_kind_lower_title_id` for ASCII artist names.
        if !ascii_lower_keys.is_empty() {
            let lower_rows: Vec<(String, String)> = crate::db::query_util::fetch_chunked_by_ids(
                &mut conn,
                &ascii_lower_keys,
                "SELECT title, id FROM entries
                 WHERE kind = 'artist' AND merged_into_id IS NULL AND LOWER(title) IN (",
                ") ORDER BY updated_at DESC",
            )
            .await?;
            for (title, id) in lower_rows {
                let lower_title = title.trim().to_lowercase();
                if ascii_seen.contains(&lower_title) {
                    out.entry(lower_title).or_insert(id);
                }
            }
        }

        // Route all non-ASCII names directly through `GLOB '*[^ -~]*' ORDER BY updated_at DESC`
        // so SQLite's ASCII-only `LOWER()` never lets an older lowercase duplicate (e.g.
        // `"édith piaf"`) shadow a newer uppercase row (e.g. `"ÉDITH PIAF"`).
        if !non_ascii_seen.is_empty() {
            let rows: Vec<(String, String)> = sqlx::query_as(
                "SELECT title, id FROM entries
                 WHERE kind = 'artist' AND merged_into_id IS NULL AND title GLOB '*[^ -~]*'
                 ORDER BY updated_at DESC",
            )
            .fetch_all(&mut *conn)
            .await?;
            for (title, id) in rows {
                let lower_title = title.trim().to_lowercase();
                if non_ascii_seen.contains(&lower_title) {
                    out.entry(lower_title).or_insert(id);
                }
            }
        }
        Ok(out)
    }

    /// Batch-loads the primary subscribed feed's human title (stripped of inline math delimiters)
    /// for each entry in `entry_ids` belonging to at least one live titled feed, choosing the
    /// earliest `(added_at ASC, collection_id ASC)` titled feed and never falling back to raw URLs.
    pub async fn load_primary_feed_titles_for_entries(
        &self,
        entry_ids: &[String],
    ) -> DbResult<HashMap<String, String>> {
        if entry_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut seen: HashSet<&str> = HashSet::with_capacity(entry_ids.len());
        let unique_ids: Vec<&str> = entry_ids
            .iter()
            .map(String::as_str)
            .map(str::trim)
            .filter(|id| !id.is_empty() && seen.insert(*id))
            .collect();
        if unique_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String, Option<String>, String, String)> =
            crate::db::query_util::fetch_chunked_by_ids(
                &mut conn,
                &unique_ids,
                "SELECT ce_f.entry_id, fs_s.feed_title, fe_s.title, fs_s.feed_url \
                 FROM collection_entries ce_f \
                 JOIN feed_sources fs_s ON fs_s.collection_id = ce_f.collection_id \
                 JOIN entries fe_s ON fe_s.id = fs_s.collection_id \
                 WHERE fe_s.merged_into_id IS NULL AND ce_f.entry_id IN (",
                ") ORDER BY ce_f.entry_id ASC, ce_f.added_at ASC, ce_f.collection_id ASC",
            )
            .await?;
        let mut out = HashMap::with_capacity(rows.len());
        for (entry_id, feed_title, entry_title, feed_url) in rows {
            if out.contains_key(&entry_id) {
                continue;
            }
            let Some(real_title) = crate::db::FeedRepo::resolve_real_feed_title(
                feed_title.as_deref(),
                &entry_title,
                &feed_url,
            ) else {
                continue;
            };
            let plain = roche_core::math::strip_inline_math_delimiters(real_title);
            let clean = plain.trim();
            if !clean.is_empty() {
                out.insert(entry_id, clean.to_owned());
            }
        }
        Ok(out)
    }

    /// Evaluates `terms` once in Rust against all live subscribed feed titles, returning matching
    /// feed ID sets for list-detail search filtering.
    pub(crate) async fn find_matching_feed_ids(
        &self,
        terms: &[crate::db::items::SearchTerm],
    ) -> DbResult<crate::db::search_sql::MatchedCollectionIds> {
        crate::db::FeedRepo::find_matching_feed_ids_in_pool(self.pool, terms).await
    }

    /// Batch-loads `(entry_id -> matching collection_ids)` for entries in `entry_ids` belonging to
    /// any collection in `collection_ids`.
    pub(crate) async fn entry_collection_memberships_in(
        &self,
        entry_ids: &[String],
        collection_ids: &[String],
    ) -> DbResult<HashMap<String, HashSet<String>>> {
        if entry_ids.is_empty() || collection_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let Some(cols_json) = crate::db::search_sql::serialize_ids_json(collection_ids) else {
            return Ok(HashMap::new());
        };
        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String, String)> =
            crate::db::query_util::fetch_chunked_with_builder(&mut conn, entry_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT ce.entry_id, ce.collection_id \
                     FROM collection_entries ce \
                     WHERE ce.collection_id IN (SELECT value FROM json_each(",
                );
                qb.push_bind(cols_json.clone()).push(")) AND ce.entry_id IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        let mut out: HashMap<String, HashSet<String>> = HashMap::new();
        for (entry_id, collection_id) in rows {
            out.entry(entry_id).or_default().insert(collection_id);
        }
        Ok(out)
    }

    /// Resolves an entry by UUID, external identifier value, or exact case-insensitive title,
    /// mirroring Great's `resolve_item` semantics (with optional `kind` and `only_collection_id` scoping).
    pub async fn resolve_entry(
        &self,
        query: &str,
        kind: Option<EntryKind>,
        only_collection_id: Option<&str>,
    ) -> DbResult<CatalogEntry> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw = Self::resolve_entry_raw_in_tx(tx.conn(), query, kind, only_collection_id).await?;
        let idents = Self::load_identifiers_for_one_in_tx(tx.conn(), &raw.id).await?;
        tx.commit().await?;
        Ok(raw.into_entry(idents))
    }

    pub(super) async fn resolve_entry_raw_in_tx(
        conn: &mut SqliteConnection,
        query: &str,
        kind: Option<EntryKind>,
        only_collection_id: Option<&str>,
    ) -> DbResult<RawEntryRow> {
        let q = query.trim();
        if q.is_empty() {
            return Err(DbError::InvalidInput("Lookup query cannot be empty".to_owned()));
        }

        if let Some(by_id) = Self::get_entry_raw_in_tx(&mut *conn, q).await?
            && kind.is_none_or(|k| by_id.kind == k)
        {
            if let Some(col_id) = only_collection_id {
                let in_col = sqlx::query_scalar!(
                    r#"SELECT 1 as "found!: i64" FROM collection_entries WHERE collection_id = ? AND entry_id = ?"#,
                    col_id,
                    &by_id.id,
                )
                .fetch_optional(&mut *conn)
                .await?;
                if in_col.is_some() {
                    return Ok(by_id);
                }
            } else {
                return Ok(by_id);
            }
        }

        let mut qb = QueryBuilder::<Sqlite>::new(concat!(
            "SELECT DISTINCT ",
            raw_entry_columns!(e),
            " FROM entries e
             LEFT JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE e.merged_into_id IS NULL
               AND (cs.collection_role IS NULL OR cs.collection_role NOT IN ('system', 'want', 'tag'))"
        ));
        if let Some(k) = kind {
            qb.push(" AND e.kind = ").push_bind(k);
        }
        if let Some(col_id) = only_collection_id {
            qb.push(" AND EXISTS (SELECT 1 FROM collection_entries ce WHERE ce.collection_id = ")
                .push_bind(col_id)
                .push(" AND ce.entry_id = e.id)");
        }
        let norm_spotify = kind.map(|k| normalize_spotify_identifier(k, q));
        let norm_url = (q.starts_with("http://") || q.starts_with("https://"))
            .then(|| normalize_identifier_value(kind.unwrap_or(EntryKind::Article), "url", q));
        qb.push(" AND (LOWER(e.title) = LOWER(").push_bind(q).push(")");
        qb.push(" OR EXISTS (SELECT 1 FROM entry_identifiers ei WHERE ei.entry_id = e.id AND (ei.value = ")
            .push_bind(q)
            .push(" OR LOWER(ei.value) = LOWER(")
            .push_bind(q)
            .push(")");
        if let Some(sp) = norm_spotify {
            qb.push(" OR ei.value = ").push_bind(sp);
        }
        if let Some(cu) = norm_url {
            qb.push(" OR ei.value = ").push_bind(cu);
        }
        qb.push("))) ORDER BY e.created_at ASC, e.id ASC");

        let mut candidates: Vec<RawEntryRow> = qb.build_query_as().fetch_all(&mut *conn).await?;

        // Fallback for album edition-stripped title lookup
        if candidates.is_empty() && kind == Some(EntryKind::Album) {
            candidates =
                Self::resolve_album_edition_fallback_in_tx(&mut *conn, q, only_collection_id)
                    .await?;
        }

        if candidates.is_empty() {
            return Err(DbError::NotFound(format!("Entry '{q}'")));
        }
        if candidates.len() > 1 {
            let matched_candidates = candidates
                .iter()
                .map(|c| format!("'{}' (kind={}, id={})", c.title, c.kind.as_str(), c.id))
                .collect();
            return Err(DbError::AmbiguousLookup {
                query: q.to_owned(),
                candidates: matched_candidates,
            });
        }
        candidates.into_iter().next().ok_or_else(|| DbError::NotFound(format!("Entry '{q}'")))
    }

    async fn resolve_album_edition_fallback_in_tx(
        conn: &mut SqliteConnection,
        query: &str,
        only_collection_id: Option<&str>,
    ) -> DbResult<Vec<RawEntryRow>> {
        let stripped_q = strip_album_edition_suffix(query).to_lowercase();
        let mut aqb = QueryBuilder::<Sqlite>::new(concat!(
            "SELECT ",
            raw_entry_columns!(),
            " FROM entries WHERE kind = 'album' AND merged_into_id IS NULL"
        ));
        if let Some(col_id) = only_collection_id {
            aqb.push(" AND EXISTS (SELECT 1 FROM collection_entries ce WHERE ce.collection_id = ")
                .push_bind(col_id)
                .push(" AND ce.entry_id = entries.id)");
        }
        let albums: Vec<RawEntryRow> = aqb.build_query_as().fetch_all(&mut *conn).await?;
        Ok(albums
            .into_iter()
            .filter(|a| strip_album_edition_suffix(&a.title).to_lowercase() == stripped_q)
            .collect())
    }

    /// Upserts a catalog entry with upfront `entry_identifiers` deduplication, album edition-variant
    /// matching, and automatic `artist` synthesis for music works.
    pub async fn upsert_entry(&self, input: &UpsertEntryInput) -> DbResult<CatalogEntry> {
        let kind =
            input.kind.ok_or_else(|| DbError::InvalidInput("Entry kind is required".to_owned()))?;
        let title = input.title.trim();
        if title.is_empty() {
            return Err(DbError::InvalidInput("Entry title cannot be empty".to_owned()));
        }

        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let (entry_id, _) = Self::upsert_entry_in_tx(
            &mut tx,
            input,
            kind,
            title,
            now,
            UpsertEntryTxOptions::default(),
        )
        .await?;
        tx.commit().await?;

        self.get_entry(&entry_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{entry_id}'")))
    }

    /// Explicitly edits bibliographic metadata on an existing non-collection catalog entry.
    ///
    /// Stamps `"edited_hlc"` in `metadata_json` so explicit user corrections (including clearing
    /// creators, dates, summary, URL, or identifiers) win deterministically during peer sync and
    /// are protected from being clobbered by stale feed repolls.
    pub async fn update_entry(
        &self,
        id: &str,
        input: &UpdateEntryInput,
    ) -> DbResult<EntryDetailView> {
        self.update_entry_inner(id, input, false).await.map(|(detail, _)| detail)
    }

    /// Like [`Self::update_entry`], but defers deleting exclusively owned local `thumbnail`
    /// `entry_media` rows so the service layer can unlink their files from `MediaStore` first.
    pub(crate) async fn update_entry_deferring_thumbnail_unlink(
        &self,
        id: &str,
        input: &UpdateEntryInput,
    ) -> DbResult<(EntryDetailView, Vec<crate::db::Media>)> {
        self.update_entry_inner(id, input, true).await
    }

    async fn purge_stale_thumbnail_media_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        defer_local_unlink: bool,
    ) -> DbResult<Vec<crate::db::Media>> {
        // Remote-only thumbnail rows have no local file on disk to unlink.
        sqlx::query(
            "DELETE FROM entry_media
             WHERE entry_id = ? AND media_type = 'thumbnail' AND local_path IS NULL",
        )
        .bind(entry_id)
        .execute(&mut *conn)
        .await?;

        if !defer_local_unlink {
            sqlx::query(
                "DELETE FROM entry_media
                 WHERE entry_id = ? AND media_type = 'thumbnail'",
            )
            .bind(entry_id)
            .execute(&mut *conn)
            .await?;
            return Ok(Vec::new());
        }

        // If any other row still references the same local_path, delete only this entry's
        // thumbnail row without unlinking the shared file on disk.
        sqlx::query(
            "DELETE FROM entry_media
             WHERE entry_id = ?
               AND media_type = 'thumbnail'
               AND local_path IS NOT NULL
               AND EXISTS (
                   SELECT 1 FROM entry_media m2
                   WHERE m2.local_path = entry_media.local_path
                     AND m2.id != entry_media.id
                     AND (m2.entry_id != entry_media.entry_id OR m2.media_type != 'thumbnail')
               )",
        )
        .bind(entry_id)
        .execute(&mut *conn)
        .await?;

        Ok(sqlx::query_as::<_, crate::db::Media>(
            "SELECT m.id,
                    m.entry_id AS item_id,
                    m.media_type,
                    m.local_path AS path,
                    m.file_size,
                    m.duration
             FROM entry_media m
             WHERE m.entry_id = ?
               AND m.media_type = 'thumbnail'
               AND m.local_path IS NOT NULL",
        )
        .bind(entry_id)
        .fetch_all(&mut *conn)
        .await?)
    }

    #[expect(clippy::too_many_lines)]
    async fn update_entry_inner(
        &self,
        id: &str,
        input: &UpdateEntryInput,
        defer_local_thumbnail_unlink: bool,
    ) -> DbResult<(EntryDetailView, Vec<crate::db::Media>)> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let Some(canon_id) = Self::follow_merged_id_in_tx(tx.conn(), id).await? else {
            return Err(DbError::NotFound(format!("Entry '{id}'")));
        };
        if roche_core::identity::is_protected_system_collection_id(&canon_id) {
            return Err(DbError::Conflict(format!(
                "Protected system collection '{canon_id}' cannot be edited"
            )));
        }
        let Some(raw) = Self::get_entry_raw_in_tx(tx.conn(), &canon_id).await? else {
            return Err(DbError::NotFound(format!("Entry '{id}'")));
        };
        if raw.kind == EntryKind::Collection {
            return Err(DbError::Conflict(
                "Collections cannot be edited via entry update".to_owned(),
            ));
        }
        let is_collection_or_feed: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_specs WHERE collection_id = ?
             UNION ALL
             SELECT 1 FROM feed_sources WHERE collection_id = ?
             LIMIT 1",
        )
        .bind(&canon_id)
        .bind(&canon_id)
        .fetch_optional(tx.conn())
        .await?;
        if is_collection_or_feed.is_some() {
            return Err(DbError::Conflict(
                "Collections and feeds cannot be edited via entry update".to_owned(),
            ));
        }

        let target_kind = match input.kind {
            Some(EntryKind::Collection) => {
                return Err(DbError::InvalidInput(
                    "Entry kind cannot be changed to collection".to_owned(),
                ));
            }
            Some(k) => k,
            None => raw.kind,
        };

        let target_title = match input.title.as_deref() {
            Some(t) => {
                let trimmed = t.trim();
                if trimmed.is_empty() {
                    return Err(DbError::InvalidInput("Entry title cannot be empty".to_owned()));
                }
                trimmed.to_owned()
            }
            None => raw.title.clone(),
        };

        let (target_creators_json, parsed_creators) = match &input.creators {
            Some(list) => {
                let mut deduped = Vec::new();
                let mut seen = HashSet::new();
                for c in list {
                    let trimmed = c.trim();
                    if !trimmed.is_empty() && seen.insert(trimmed.to_lowercase()) {
                        deduped.push(trimmed.to_owned());
                    }
                }
                let json = serde_json::to_string(&deduped).unwrap_or_else(|_| "[]".to_owned());
                (json, Some(deduped))
            }
            None => (raw.creators_json.clone(), None),
        };

        let target_url = match &input.url {
            crate::util::Patch::Set(raw_url) => {
                let trimmed = raw_url.trim();
                if trimmed.is_empty() {
                    None
                } else {
                    validate_editable_entry_url(trimmed)?;
                    Some(trimmed.to_owned())
                }
            }
            crate::util::Patch::Clear => None,
            crate::util::Patch::Unchanged => raw.url.clone(),
        };

        if let crate::util::Patch::Set(yr) = input.release_year
            && !(1000..=2100).contains(&yr)
        {
            return Err(DbError::InvalidInput(
                "Release year must be between 1000 and 2100".to_owned(),
            ));
        }

        let (target_published_at, target_release_year) = harmonize_updated_publication_dates(
            raw.published_at,
            raw.release_year,
            input.published_at,
            input.release_year,
        );

        let target_summary = match &input.summary {
            crate::util::Patch::Set(s) => {
                let trimmed = s.trim();
                (!trimmed.is_empty()).then(|| trimmed.to_owned())
            }
            crate::util::Patch::Clear => None,
            crate::util::Patch::Unchanged => raw.summary.clone(),
        };

        let target_thumb = match &input.thumbnail_url {
            crate::util::Patch::Set(raw_thumb) => {
                let trimmed = raw_thumb.trim();
                if trimmed.is_empty() {
                    None
                } else if trimmed.len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
                    return Err(DbError::InvalidInput(format!(
                        "Thumbnail URL exceeds maximum length of {} bytes",
                        roche_core::url_guard::MAX_SYNC_URL_LEN
                    )));
                } else {
                    let validated =
                        roche_core::media_urls::resolve_and_validate_thumbnail_url(trimmed, None)
                            .ok_or_else(|| {
                            DbError::InvalidInput(
                                "Thumbnail URL must be a valid public http(s) image URL".to_owned(),
                            )
                        })?;
                    Some(validated)
                }
            }
            crate::util::Patch::Clear => None,
            crate::util::Patch::Unchanged => raw.thumbnail_url.clone(),
        };

        // Validate and deduplicate identifier updates before mutating anything
        let mut ident_patches: BTreeMap<String, Option<String>> = BTreeMap::new();
        for (raw_scheme, raw_val) in &input.identifier_updates {
            let scheme = normalize_identifier_scheme(raw_scheme);
            if scheme.is_empty() {
                return Err(DbError::InvalidInput("Identifier scheme cannot be empty".to_owned()));
            }
            if matches!(scheme.as_str(), "slug" | "tag" | "feed_url" | "url") {
                return Err(DbError::InvalidInput(format!(
                    "Identifier scheme '{scheme}' cannot be edited directly"
                )));
            }
            let normalized_val = match raw_val.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                None => None,
                Some(raw_v) => {
                    let validated =
                        match scheme.as_str() {
                            "doi" => roche_core::document_meta::normalize_doi(raw_v).ok_or_else(
                                || DbError::InvalidInput(format!("Invalid DOI: {raw_v}")),
                            )?,
                            "arxiv" => crate::util::media_urls::extract_arxiv_id(raw_v)
                                .ok_or_else(|| {
                                    DbError::InvalidInput(format!("Invalid arXiv ID: {raw_v}"))
                                })?,
                            "isbn" => roche_core::document_meta::normalize_isbn(raw_v).ok_or_else(
                                || DbError::InvalidInput(format!("Invalid ISBN: {raw_v}")),
                            )?,
                            "isrc" => roche_core::identity_norm::normalize_isrc(raw_v).ok_or_else(
                                || DbError::InvalidInput(format!("Invalid ISRC: {raw_v}")),
                            )?,
                            "musicbrainz_recording" => {
                                roche_core::identity_norm::normalize_musicbrainz_id(
                                    raw_v,
                                    "recording",
                                )
                                .ok_or_else(|| {
                                    DbError::InvalidInput(format!(
                                        "Invalid MusicBrainz recording ID: {raw_v}"
                                    ))
                                })?
                            }
                            "musicbrainz_release" => {
                                roche_core::identity_norm::normalize_musicbrainz_id(
                                    raw_v, "release",
                                )
                                .ok_or_else(|| {
                                    DbError::InvalidInput(format!(
                                        "Invalid MusicBrainz release ID: {raw_v}"
                                    ))
                                })?
                            }
                            "musicbrainz_artist" => {
                                roche_core::identity_norm::normalize_musicbrainz_id(raw_v, "artist")
                                    .ok_or_else(|| {
                                        DbError::InvalidInput(format!(
                                            "Invalid MusicBrainz artist ID: {raw_v}"
                                        ))
                                    })?
                            }
                            _ => normalize_identifier_value(target_kind, &scheme, raw_v),
                        };
                    (!validated.is_empty()).then_some(validated)
                }
            };
            if let Some(ref val) = normalized_val
                && let Some(owner_raw) =
                    entries_core::find_entry_id_by_identifier_in_tx(tx.conn(), &scheme, val).await?
                && let Some(owner_canon) =
                    Self::follow_merged_id_in_tx(tx.conn(), &owner_raw).await?
                && owner_canon != canon_id
            {
                return Err(DbError::Conflict(format!(
                    "Identifier {scheme}:{val} is already assigned to another entry"
                )));
            }
            ident_patches.insert(scheme, normalized_val);
        }

        // Check URL ownership conflict only when URL is explicitly being changed
        if !input.url.is_unchanged()
            && target_url != raw.url
            && let Some(ref new_u) = target_url
        {
            let new_norm = normalize_identifier_value(target_kind, "url", new_u);
            if !new_norm.is_empty()
                && let Some(owner_raw) =
                    entries_core::find_entry_id_by_identifier_in_tx(tx.conn(), "url", &new_norm)
                        .await?
                && let Some(owner_canon) =
                    Self::follow_merged_id_in_tx(tx.conn(), &owner_raw).await?
                && owner_canon != canon_id
            {
                let owner_kind: Option<EntryKind> =
                    sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
                        .bind(&owner_canon)
                        .fetch_optional(tx.conn())
                        .await?;
                if owner_kind == Some(target_kind) {
                    return Err(DbError::Conflict(format!(
                        "URL '{new_u}' is already assigned to another entry"
                    )));
                }
            }
        }

        let edit_hlc = tx.next_hlc().await?;
        let preserve_existing_url_match_key = input.url.is_unchanged() || target_url == raw.url;
        let stamped_meta = roche_core::crdt::stamp_entry_edited_hlc(&raw.metadata_json, &edit_hlc);
        let next_metadata_json = if preserve_existing_url_match_key {
            stamped_meta
        } else {
            roche_core::fetch_error::clear_fetch_error_in_metadata_json(&stamped_meta).0
        };
        let target_url_match_key = (!preserve_existing_url_match_key)
            .then(|| {
                target_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key)
            })
            .flatten();
        sqlx::query(
            "UPDATE entries
             SET kind = ?,
                 title = ?,
                 creators_json = ?,
                 url = ?,
                 url_match_key = CASE WHEN ? THEN url_match_key ELSE ? END,
                 published_at = ?,
                 release_year = ?,
                 summary = ?,
                 thumbnail_url = ?,
                 metadata_json = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(target_kind)
        .bind(&target_title)
        .bind(&target_creators_json)
        .bind(target_url.as_deref())
        .bind(preserve_existing_url_match_key)
        .bind(target_url_match_key.as_deref())
        .bind(target_published_at)
        .bind(target_release_year)
        .bind(target_summary.as_deref())
        .bind(target_thumb.as_deref())
        .bind(&next_metadata_json)
        .bind(now)
        .bind(&edit_hlc)
        .bind(&canon_id)
        .execute(tx.conn())
        .await?;

        let purge_thumbnail_media = !input.thumbnail_url.is_unchanged()
            && (target_thumb != raw.thumbnail_url || target_thumb.is_none());
        let stale_thumbnail_media = if purge_thumbnail_media {
            Self::purge_stale_thumbnail_media_in_tx(
                tx.conn(),
                &canon_id,
                defer_local_thumbnail_unlink,
            )
            .await?
        } else {
            Vec::new()
        };

        // Sync URL identifier when URL was explicitly patched
        if !input.url.is_unchanged() && target_url != raw.url {
            if let Some(ref old_url) = raw.url {
                let old_norm = normalize_identifier_value(raw.kind, "url", old_url);
                if !old_norm.is_empty() {
                    sqlx::query(
                        "DELETE FROM entry_identifiers
                         WHERE entry_id = ? AND scheme = 'url' AND value = ?",
                    )
                    .bind(&canon_id)
                    .bind(&old_norm)
                    .execute(tx.conn())
                    .await?;
                }
            }
            if let Some(ref new_u) = target_url {
                let new_norm = normalize_identifier_value(target_kind, "url", new_u);
                entries_core::upsert_entry_identifier_in_tx(tx.conn(), &canon_id, "url", &new_norm)
                    .await?;
                if !ident_patches.contains_key("arxiv")
                    && let Some(aid) = crate::util::media_urls::extract_arxiv_id(new_u)
                {
                    let norm_aid = normalize_identifier_value(target_kind, "arxiv", &aid);
                    entries_core::upsert_entry_identifier_in_tx(
                        tx.conn(),
                        &canon_id,
                        "arxiv",
                        &norm_aid,
                    )
                    .await?;
                }
            }
        }

        // Apply explicit identifier replacements / deletions
        for (scheme, val_opt) in ident_patches {
            sqlx::query("DELETE FROM entry_identifiers WHERE entry_id = ? AND scheme = ?")
                .bind(&canon_id)
                .bind(&scheme)
                .execute(tx.conn())
                .await?;
            if let Some(val) = val_opt {
                entries_core::upsert_entry_identifier_in_tx(tx.conn(), &canon_id, &scheme, &val)
                    .await?;
            }
        }

        // Keep `entry_content.content_type` coherent if entry kind changed
        if target_kind != raw.kind {
            Self::align_entry_content_type_for_kind_in_tx(tx.conn(), &canon_id, target_kind)
                .await?;
        }

        // Synthesize artist links when editing music works
        if matches!(target_kind, EntryKind::Album | EntryKind::Song)
            && let Some(ref creators) = parsed_creators
        {
            for creator in creators {
                let artist_id = Self::ensure_artist_entry_in_tx(&mut tx, creator, now).await?;
                let ce_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                     VALUES (?, ?, ?, ?)",
                )
                .bind(&artist_id)
                .bind(&canon_id)
                .bind(now)
                .bind(&ce_hlc)
                .execute(tx.conn())
                .await?;
            }
        }

        tx.commit().await?;

        let detail = self
            .get_entry_detail(&canon_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{canon_id}'")))?;
        Ok((detail, stale_thumbnail_media))
    }

    /// Merges explicit key overrides into an existing entry's `metadata_json` (replacing matching
    /// keys while preserving unrelated keys), bumping `updated_at` and `hlc` only when the
    /// serialized JSON actually changes.
    pub async fn replace_entry_metadata_keys(
        &self,
        id: &str,
        patch: &serde_json::Map<String, serde_json::Value>,
    ) -> DbResult<bool> {
        if patch.is_empty() {
            return Ok(false);
        }
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let Some(canon_id) = Self::follow_merged_id_in_tx(tx.conn(), id).await? else {
            return Err(DbError::NotFound(format!("Entry '{id}'")));
        };
        let cur_meta_str: String =
            sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                .bind(&canon_id)
                .fetch_one(tx.conn())
                .await?;
        let patch_val = serde_json::Value::Object(patch.clone());
        let merged_json =
            roche_core::crdt::merge_entry_metadata_json(&cur_meta_str, Some(&patch_val), true);
        if merged_json == cur_meta_str {
            return Ok(false);
        }
        let now = crate::util::clock::now_utc();
        let meta_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET metadata_json = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(&merged_json)
        .bind(now)
        .bind(&meta_hlc)
        .bind(&canon_id)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(true)
    }

    #[must_use]
    pub(crate) fn is_usable_media_art_url(raw: &str) -> bool {
        roche_core::media_urls::is_usable_media_art_url(raw)
    }

    /// Atomically persists media art enrichment (`thumbnail_url`, `summary`, external identifiers
    /// such as `wikipedia` / `openlibrary`, and optional `metadata.media_art_attempted_at`) inside
    /// a single [`WriteTx`].
    ///
    /// When `force_refresh` is `false`, returns `Ok(false)` if the live row already has
    /// `edited_hlc`; never stamps `edited_hlc` on unedited entries.
    pub async fn apply_media_art_enrichment(
        &self,
        id: &str,
        thumbnail_url: Option<&str>,
        summary: Option<&str>,
        identifiers: &[EntryIdentifier],
        attempted_at: Option<&str>,
        force_refresh: bool,
    ) -> DbResult<bool> {
        let policy = if force_refresh {
            MediaArtWritePolicy::ForceRefresh
        } else {
            MediaArtWritePolicy::AutoSkipUserEdited
        };
        self.apply_media_art_enrichment_with_policy(
            id,
            thumbnail_url,
            summary,
            identifiers,
            attempted_at,
            policy,
        )
        .await
    }

    async fn apply_fill_missing_enrichment(
        &self,
        id: &str,
        thumbnail_url: Option<&str>,
        summary: Option<&str>,
        identifiers: &[EntryIdentifier],
        force_refresh: bool,
    ) -> DbResult<bool> {
        let policy = if force_refresh {
            MediaArtWritePolicy::ForceRefresh
        } else {
            MediaArtWritePolicy::FillMissingOnly
        };
        self.apply_media_art_enrichment_with_policy(
            id,
            thumbnail_url,
            summary,
            identifiers,
            None,
            policy,
        )
        .await
    }

    /// Atomically persists artwork cover backfill and discovered identifiers (e.g. `Album` cover
    /// repair and `apple_music` IDs) inside a single [`WriteTx`].
    ///
    /// When `force_refresh` is `false`, fills missing/unusable `thumbnail_url` and missing
    /// identifiers even on user-edited entries without overwriting a usable cover; never stamps
    /// `edited_hlc` on unedited entries, and advances `edited_hlc` when filling fields on an
    /// already-edited row so CRDT peers converge.
    pub async fn apply_artwork_enrichment(
        &self,
        id: &str,
        thumbnail_url: Option<&str>,
        identifiers: &[EntryIdentifier],
        force_refresh: bool,
    ) -> DbResult<bool> {
        self.apply_fill_missing_enrichment(id, thumbnail_url, None, identifiers, force_refresh)
            .await
    }

    /// Persists artist portrait, bio summary, and external identifiers (`wikipedia`, `spotify`)
    /// using [`MediaArtWritePolicy::FillMissingOnly`] (or [`MediaArtWritePolicy::ForceRefresh`]
    /// on explicit refresh), repairing unusable thumbnails and advancing `edited_hlc` only when
    /// filling blank fields on already user-edited entries.
    pub async fn apply_artist_enrichment(
        &self,
        id: &str,
        thumbnail_url: Option<&str>,
        summary: Option<&str>,
        identifiers: &[EntryIdentifier],
        force_refresh: bool,
    ) -> DbResult<bool> {
        self.apply_fill_missing_enrichment(id, thumbnail_url, summary, identifiers, force_refresh)
            .await
    }

    async fn apply_media_art_enrichment_with_policy(
        &self,
        id: &str,
        thumbnail_url: Option<&str>,
        summary: Option<&str>,
        identifiers: &[EntryIdentifier],
        attempted_at: Option<&str>,
        policy: MediaArtWritePolicy,
    ) -> DbResult<bool> {
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let Some(canon_id) = Self::follow_merged_id_in_tx(tx.conn(), id).await? else {
            return Ok(false);
        };
        if roche_core::identity::is_protected_system_collection_id(&canon_id) {
            return Ok(false);
        }
        let Some((kind, existing_summary, existing_thumb, existing_meta_json)): Option<(
            EntryKind,
            Option<String>,
            Option<String>,
            String,
        )> = sqlx::query_as(
            "SELECT kind, summary, thumbnail_url, metadata_json
             FROM entries
             WHERE id = ? AND merged_into_id IS NULL",
        )
        .bind(&canon_id)
        .fetch_optional(tx.conn())
        .await?
        else {
            return Ok(false);
        };
        if kind == EntryKind::Collection {
            return Ok(false);
        }

        let user_edited = roche_core::crdt::is_entry_user_edited(&existing_meta_json);
        if policy == MediaArtWritePolicy::AutoSkipUserEdited && user_edited {
            return Ok(false);
        }

        let existing_thumb_usable =
            existing_thumb.as_deref().is_some_and(Self::is_usable_media_art_url);
        let allow_thumb_write =
            !existing_thumb_usable || (policy == MediaArtWritePolicy::ForceRefresh && !user_edited);
        let clean_thumb = thumbnail_url.map(str::trim).filter(|s| Self::is_usable_media_art_url(s));
        let next_thumb = if allow_thumb_write && clean_thumb.is_some() {
            clean_thumb.map(str::to_owned)
        } else {
            existing_thumb.clone()
        };

        let existing_summary_blank =
            existing_summary.as_deref().map(str::trim).is_none_or(str::is_empty);
        let clean_summary = summary.map(str::trim).filter(|s| !s.is_empty());
        let next_summary = if existing_summary_blank && clean_summary.is_some() {
            clean_summary.map(str::to_owned)
        } else {
            existing_summary.clone()
        };

        let biblio_changed = next_thumb != existing_thumb || next_summary != existing_summary;
        let ident_changed =
            attach_missing_identifiers_in_tx(tx.conn(), &canon_id, kind, identifiers).await?;

        let already_stamped = serde_json::from_str::<serde_json::Value>(&existing_meta_json)
            .is_ok_and(|v| CatalogEntry::has_media_art_attempt_stamp_value(&v));
        let inc_newer = biblio_changed || ident_changed || !already_stamped;
        let merged_meta_json =
            merge_media_art_attempt_stamp(&existing_meta_json, attempted_at, inc_newer);
        let meta_changed = merged_meta_json != existing_meta_json;

        if !biblio_changed && !ident_changed && !meta_changed {
            return Ok(false);
        }

        let now = crate::util::clock::now_utc();
        let entry_hlc = tx.next_hlc().await?;
        let final_meta_json = if user_edited && biblio_changed {
            roche_core::crdt::stamp_entry_edited_hlc(&merged_meta_json, &entry_hlc)
        } else {
            merged_meta_json
        };

        sqlx::query(
            "UPDATE entries
             SET summary = ?,
                 thumbnail_url = ?,
                 metadata_json = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(next_summary.as_deref())
        .bind(next_thumb.as_deref())
        .bind(&final_meta_json)
        .bind(now)
        .bind(&entry_hlc)
        .bind(&canon_id)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(true)
    }

    async fn align_entry_content_type_for_kind_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        target_kind: EntryKind,
    ) -> std::result::Result<(), sqlx::Error> {
        let existing_ct: Option<ContentType> =
            sqlx::query_scalar("SELECT content_type FROM entry_content WHERE entry_id = ?")
                .bind(entry_id)
                .fetch_optional(&mut *conn)
                .await?;
        let Some(cur_ct) = existing_ct else {
            return Ok(());
        };
        if matches!(cur_ct, ContentType::Pdf | ContentType::Epub) {
            return Ok(());
        }
        let next_ct = match target_kind {
            EntryKind::Paper if cur_ct == ContentType::Article => Some(ContentType::Paper),
            EntryKind::Article if cur_ct == ContentType::Paper => Some(ContentType::Article),
            EntryKind::Video => Some(ContentType::Video),
            EntryKind::PodcastEpisode => Some(ContentType::Audio),
            _ => None,
        };
        if let Some(ct) = next_ct
            && ct != cur_ct
        {
            sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                .bind(ct)
                .bind(entry_id)
                .execute(&mut *conn)
                .await?;
        }
        Ok(())
    }

    pub(crate) async fn upsert_entry_in_tx(
        tx: &mut WriteTx<'_>,
        input: &UpsertEntryInput,
        kind: EntryKind,
        title: &str,
        now: UtcDateTime,
        opts: UpsertEntryTxOptions<'_>,
    ) -> DbResult<(String, bool)> {
        if kind == EntryKind::Collection {
            return Err(DbError::InvalidInput(
                "Collections must be created via collection endpoints".to_owned(),
            ));
        }

        let prep = prepare_upsert_entry(input, kind, title)?;
        let matched_id = Self::resolve_upsert_match_in_tx(tx.conn(), input, &prep).await?;
        let resolved_parent_id = Self::resolve_upsert_parent_collection_in_tx(
            tx.conn(),
            input.parent_collection_id.as_deref(),
        )
        .await?;

        let (final_id, created) = if let Some(existing_id) = matched_id {
            Self::update_existing_entry_in_tx(
                tx,
                &existing_id,
                input,
                &prep,
                now,
                opts.explicit_hlc,
            )
            .await?;
            (existing_id, false)
        } else {
            Self::insert_or_resolve_deterministic_entry_in_tx(
                tx,
                input,
                &prep,
                now,
                opts.explicit_created_at,
                opts.explicit_hlc,
            )
            .await?
        };

        Self::link_upserted_entry_relations_in_tx(
            tx,
            &final_id,
            &prep,
            resolved_parent_id.as_deref().map(|id| (id, input.parent_position)),
            now,
            opts.cache,
        )
        .await?;

        Ok((final_id, created))
    }

    async fn resolve_upsert_match_in_tx(
        conn: &mut SqliteConnection,
        input: &UpsertEntryInput,
        prep: &PreparedUpsertEntry<'_>,
    ) -> DbResult<Option<String>> {
        // 1. Check explicit ID (following multi-hop merged_into_id)
        let mut matched_id = if let Some(explicit_id) =
            input.id.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            if roche_core::identity::is_protected_system_collection_id(explicit_id) {
                return Err(DbError::Conflict(format!(
                    "Protected system collection '{explicit_id}' cannot be modified via entry upsert"
                )));
            }
            Self::follow_merged_id_in_tx(conn, explicit_id).await?
        } else {
            None
        };

        // 2. Upfront deduplication across all normalized identifiers (walking merged chains).
        if matched_id.is_none() {
            matched_id =
                Self::find_entry_by_identifiers_in_tx(conn, prep.kind, &prep.normalized_idents)
                    .await?;
        }

        if let Some(ref existing_id) = matched_id {
            Self::ensure_upsert_target_mutable_in_tx(conn, existing_id, prep.kind).await?;
        }

        // 3. Album edition-variant matching (`(artist.casefold(), strip_album_edition_suffix(title).casefold())`)
        if matched_id.is_none()
            && prep.kind == EntryKind::Album
            && let Some(primary_artist) = prep.clean_creators.first()
        {
            matched_id = Self::find_album_edition_match_in_tx(
                conn,
                prep.title,
                primary_artist,
                input.metadata.as_ref(),
                &prep.normalized_idents,
            )
            .await?;
        }

        // 4. Exact title match for Artists when creators/identifiers are absent
        if matched_id.is_none() && prep.kind == EntryKind::Artist {
            matched_id = sqlx::query_scalar!(
                r#"SELECT id as "id!" FROM entries
                   WHERE kind = 'artist' AND merged_into_id IS NULL AND LOWER(title) = LOWER(?)
                   LIMIT 1"#,
                prep.title,
            )
            .fetch_optional(&mut *conn)
            .await?;
        }

        Ok(matched_id)
    }

    async fn find_entry_by_identifiers_in_tx(
        conn: &mut SqliteConnection,
        kind: EntryKind,
        normalized_idents: &[EntryIdentifier],
    ) -> DbResult<Option<String>> {
        // Evaluate strong non-URL identifiers (such as `feed_guid`, `doi`, `isbn`) before falling
        // back to `url`, so a GUID-bearing episode never collapses into an older GUID-less entry
        // that happens to share the same show homepage URL.
        let incoming_feed_guids: HashSet<&str> = normalized_idents
            .iter()
            .filter(|ident| ident.scheme == roche_core::identity::SCHEME_FEED_GUID)
            .map(|ident| ident.value.as_str())
            .collect();
        let ordered_idents = normalized_idents
            .iter()
            .filter(|ident| ident.scheme != "url")
            .chain(normalized_idents.iter().filter(|ident| ident.scheme == "url"));

        for ident in ordered_idents {
            let raw_owner =
                entries_core::find_entry_id_by_identifier_in_tx(conn, &ident.scheme, &ident.value)
                    .await?;
            let Some(owner_id) = raw_owner else {
                continue;
            };
            let Some(canon_owner) = Self::follow_merged_id_in_tx(conn, &owner_id).await? else {
                continue;
            };
            if roche_core::identity::is_protected_system_collection_id(&canon_owner) {
                continue;
            }
            // Never collapse distinct feed episodes sharing a homepage/network <link> URL.
            if ident.scheme == "url" && !incoming_feed_guids.is_empty() {
                let owner_guids: Vec<String> = sqlx::query_scalar(
                    "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?",
                )
                .bind(&canon_owner)
                .bind(roche_core::identity::SCHEME_FEED_GUID)
                .fetch_all(&mut *conn)
                .await?;
                let incoming_vec: Vec<String> =
                    incoming_feed_guids.iter().map(|g| (*g).to_owned()).collect();
                if roche_core::feeds::antennapod_feed_guid_sets_conflict(
                    &owner_guids,
                    &incoming_vec,
                ) {
                    continue;
                }
            }
            // Avoid colliding a podcast episode with a podcast/feed when both mention feed_url
            let owner_kind = sqlx::query_scalar!(
                r#"SELECT kind as "kind!: EntryKind" FROM entries WHERE id = ?"#,
                &canon_owner,
            )
            .fetch_optional(&mut *conn)
            .await?;
            let compatible = match owner_kind {
                Some(EntryKind::Collection) => kind == EntryKind::Collection,
                Some(ok) if ident.scheme == "feed_url" => ok == kind,
                Some(_) => kind != EntryKind::Collection,
                None => false,
            };
            if compatible {
                return Ok(Some(canon_owner));
            }
        }

        Ok(None)
    }

    async fn ensure_upsert_target_mutable_in_tx(
        conn: &mut SqliteConnection,
        existing_id: &str,
        kind: EntryKind,
    ) -> DbResult<()> {
        if roche_core::identity::is_protected_system_collection_id(existing_id) {
            return Err(DbError::Conflict(format!(
                "Protected system collection '{existing_id}' cannot be modified via entry upsert"
            )));
        }
        let existing_spec: Option<(String, Option<String>)> = sqlx::query_as(
            "SELECT collection_role, rule_json FROM collection_specs WHERE collection_id = ?",
        )
        .bind(existing_id)
        .fetch_optional(&mut *conn)
        .await?;
        if let Some((role, rule_json)) = existing_spec
            && (is_dynamic_rule(rule_json.as_deref())
                || matches!(role.as_str(), "system" | "feed" | "tag")
                || kind != EntryKind::Collection)
        {
            return Err(DbError::Conflict(format!(
                "Collection '{existing_id}' cannot be modified via entry upsert"
            )));
        }
        Ok(())
    }

    async fn find_album_edition_match_in_tx(
        conn: &mut SqliteConnection,
        title: &str,
        primary_artist: &str,
        metadata: Option<&serde_json::Value>,
        normalized_idents: &[EntryIdentifier],
    ) -> DbResult<Option<String>> {
        let target_artist = primary_artist.to_lowercase();
        let target_stripped = strip_album_edition_suffix(title).to_lowercase();
        if target_stripped.is_empty() {
            return Ok(None);
        }
        let target_release_type = infer_album_release_type_from_raw(title, metadata);
        let existing_albums: Vec<(String, String, String, String)> = if !target_stripped.is_ascii()
        {
            // SQLite `LOWER()` and `LIKE` are ASCII-only, so uppercase non-ASCII album titles
            // (e.g. `"Ágætis byrjun"`, `"ÜBER"`) fail lowercased prefix queries. Filter to
            // non-ASCII album titles in SQL and rely on Rust Unicode case-folding below.
            sqlx::query_as(
                "SELECT id, title, creators_json, metadata_json
                 FROM entries
                 WHERE kind = 'album'
                   AND merged_into_id IS NULL
                   AND title GLOB '*[^ -~]*'",
            )
            .fetch_all(&mut *conn)
            .await?
        } else if let Some(upper) = ascii_prefix_upper_bound(&target_stripped) {
            // Uses `idx_entries_kind_lower_title_id` (`O(log N)` range seek instead of
            // scanning all albums on every insert).
            sqlx::query_as(
                "SELECT id, title, creators_json, metadata_json
                 FROM entries
                 WHERE kind = 'album'
                   AND merged_into_id IS NULL
                   AND LOWER(title) >= ?
                   AND LOWER(title) < ?",
            )
            .bind(&target_stripped)
            .bind(&upper)
            .fetch_all(&mut *conn)
            .await?
        } else {
            // Degenerate all-0x7F ASCII fallback (no representable upper-bound byte).
            let escaped_prefix = crate::db::escape_like_literal(&target_stripped);
            let title_like = format!("{escaped_prefix}%");
            sqlx::query_as(
                "SELECT id, title, creators_json, metadata_json
                 FROM entries
                 WHERE kind = 'album'
                   AND merged_into_id IS NULL
                   AND LOWER(TRIM(title)) LIKE ? ESCAPE '\\'",
            )
            .bind(&title_like)
            .fetch_all(&mut *conn)
            .await?
        };

        for (cand_id, cand_title, cand_creators_json, cand_metadata_json) in existing_albums {
            let cand_creators: Vec<String> =
                serde_json::from_str(&cand_creators_json).unwrap_or_default();
            let same_artist = cand_creators
                .first()
                .map(|a| a.trim())
                .filter(|a| !a.is_empty())
                .is_some_and(|a| a.to_lowercase() == target_artist);
            if !same_artist
                || strip_album_edition_suffix(&cand_title).to_lowercase() != target_stripped
            {
                continue;
            }
            let cand_meta: Option<serde_json::Value> =
                serde_json::from_str(&cand_metadata_json).ok();
            let cand_release_type =
                infer_album_release_type_from_raw(&cand_title, cand_meta.as_ref());
            if cand_release_type != target_release_type {
                continue;
            }
            if Self::has_conflicting_streaming_id_in_tx(conn, &cand_id, normalized_idents).await? {
                continue;
            }
            return Ok(Some(cand_id));
        }
        Ok(None)
    }

    async fn resolve_upsert_parent_collection_in_tx(
        conn: &mut SqliteConnection,
        raw_parent_id: Option<&str>,
    ) -> DbResult<Option<String>> {
        let Some(parent_id) = raw_parent_id.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        let canon_parent = Self::follow_merged_id_in_tx(conn, parent_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Parent collection '{parent_id}'")))?;
        let spec_row = sqlx::query!(
            r#"SELECT e.title as "title!",
                          cs.collection_role as "collection_role!: CollectionRole",
                          cs.rule_json as "rule_json?"
                   FROM collection_specs cs
                   JOIN entries e ON e.id = cs.collection_id
                   WHERE cs.collection_id = ?
                   LIMIT 1"#,
            &canon_parent,
        )
        .fetch_optional(&mut *conn)
        .await?;
        if let Some(spec) = spec_row
            && let Some(reason) =
                collection_immutable_reason(spec.collection_role, spec.rule_json.as_deref())
        {
            return Err(DbError::ImmutableCollection { title: spec.title, reason });
        }
        Ok(Some(canon_parent))
    }

    async fn update_existing_entry_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        input: &UpsertEntryInput,
        prep: &PreparedUpsertEntry<'_>,
        now: UtcDateTime,
        explicit_hlc: Option<&str>,
    ) -> DbResult<()> {
        let clean_existing_title = if prep.kind == EntryKind::Album {
            let current_title = sqlx::query_scalar!(
                r#"SELECT title as "title!" FROM entries WHERE id = ?"#,
                existing_id,
            )
            .fetch_one(tx.conn())
            .await?;
            let cur_stripped = strip_album_edition_suffix(&current_title);
            let inc_stripped = strip_album_edition_suffix(prep.title);
            if current_title.len() > cur_stripped.len() && prep.title.len() == inc_stripped.len() {
                Some(prep.title)
            } else {
                None
            }
        } else {
            None
        };

        let update_hlc = match explicit_hlc {
            Some(h) if !h.is_empty() => h.to_owned(),
            _ => tx.next_hlc().await?,
        };
        let use_max_hlc = explicit_hlc.is_some_and(|h| !h.is_empty());
        let clean_url_match_key = (!prep.omit_shared_url_ident)
            .then(|| prep.clean_url.and_then(roche_core::identity::canonicalize_url_match_key))
            .flatten();
        sqlx::query(
            "UPDATE entries
             SET title = COALESCE(?, title),
                 creators_json = CASE WHEN creators_json = '[]' AND ? != '[]' THEN ? ELSE creators_json END,
                 url = COALESCE(url, ?),
                 url_match_key = CASE WHEN url IS NULL THEN ? ELSE url_match_key END,
                 published_at = COALESCE(published_at, ?),
                 release_year = COALESCE(release_year, ?),
                 summary = COALESCE(summary, ?),
                 thumbnail_url = COALESCE(thumbnail_url, ?),
                 metadata_json = CASE WHEN metadata_json = '{}' AND ? != '{}' THEN ? ELSE metadata_json END,
                 updated_at = ?,
                 hlc = CASE
                     WHEN ? THEN CASE WHEN ? > hlc THEN ? ELSE hlc END
                     ELSE ?
                 END
             WHERE id = ?
               AND (
                   (? AND ? > hlc)
                   OR (? IS NOT NULL AND ? IS NOT title)
                   OR (creators_json = '[]' AND ? != '[]')
                   OR (url IS NULL AND ? IS NOT NULL)
                   OR (published_at IS NULL AND ? IS NOT NULL)
                   OR (release_year IS NULL AND ? IS NOT NULL)
                   OR (summary IS NULL AND ? IS NOT NULL)
                   OR (thumbnail_url IS NULL AND ? IS NOT NULL)
                   OR (metadata_json = '{}' AND ? != '{}')
               )",
        )
        .bind(clean_existing_title)
        .bind(&prep.creators_json)
        .bind(&prep.creators_json)
        .bind(prep.clean_url)
        .bind(clean_url_match_key.as_deref())
        .bind(input.published_at)
        .bind(prep.effective_release_year)
        .bind(prep.clean_summary)
        .bind(prep.clean_thumb)
        .bind(&prep.metadata_json)
        .bind(&prep.metadata_json)
        .bind(now)
        .bind(use_max_hlc)
        .bind(&update_hlc)
        .bind(&update_hlc)
        .bind(&update_hlc)
        .bind(existing_id)
        .bind(use_max_hlc)
        .bind(&update_hlc)
        .bind(clean_existing_title)
        .bind(clean_existing_title)
        .bind(&prep.creators_json)
        .bind(prep.clean_url)
        .bind(input.published_at)
        .bind(prep.effective_release_year)
        .bind(prep.clean_summary)
        .bind(prep.clean_thumb)
        .bind(&prep.metadata_json)
        .execute(tx.conn())
        .await?;

        Self::merge_existing_entry_metadata_in_tx(
            tx,
            existing_id,
            input.metadata.as_ref(),
            now,
            explicit_hlc,
        )
        .await
    }

    async fn merge_existing_entry_metadata_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        incoming_metadata: Option<&serde_json::Value>,
        now: UtcDateTime,
        explicit_hlc: Option<&str>,
    ) -> DbResult<()> {
        let Some(serde_json::Value::Object(inc_map)) = incoming_metadata else {
            return Ok(());
        };
        if inc_map.is_empty() {
            return Ok(());
        }
        let cur_meta_str: String =
            sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                .bind(existing_id)
                .fetch_one(tx.conn())
                .await?;
        let merged_json =
            roche_core::crdt::merge_entry_metadata_json(&cur_meta_str, incoming_metadata, false);
        if merged_json == cur_meta_str {
            return Ok(());
        }
        let use_max_hlc = explicit_hlc.is_some_and(|h| !h.is_empty());
        let meta_hlc = match explicit_hlc {
            Some(h) if !h.is_empty() => h.to_owned(),
            _ => tx.next_hlc().await?,
        };
        sqlx::query(
            "UPDATE entries
             SET metadata_json = ?,
                 updated_at = ?,
                 hlc = CASE WHEN ? THEN CASE WHEN ? > hlc THEN ? ELSE hlc END ELSE ? END
             WHERE id = ?",
        )
        .bind(&merged_json)
        .bind(now)
        .bind(use_max_hlc)
        .bind(&meta_hlc)
        .bind(&meta_hlc)
        .bind(&meta_hlc)
        .bind(existing_id)
        .execute(tx.conn())
        .await?;
        Ok(())
    }

    async fn insert_or_resolve_deterministic_entry_in_tx(
        tx: &mut WriteTx<'_>,
        input: &UpsertEntryInput,
        prep: &PreparedUpsertEntry<'_>,
        now: UtcDateTime,
        explicit_created_at: Option<UtcDateTime>,
        explicit_hlc: Option<&str>,
    ) -> DbResult<(String, bool)> {
        let det_id = choose_deterministic_entry_id(
            input.id.as_deref(),
            prep.kind,
            prep.title,
            &prep.clean_creators,
            &prep.normalized_idents,
        );
        if let Some(found_det) = Self::follow_merged_id_in_tx(tx.conn(), &det_id).await? {
            if let Some(h) = explicit_hlc.filter(|s| !s.is_empty()) {
                sqlx::query("UPDATE entries SET hlc = ? WHERE id = ? AND ? > hlc")
                    .bind(h)
                    .bind(&found_det)
                    .bind(h)
                    .execute(tx.conn())
                    .await?;
            }
            return Ok((found_det, false));
        }

        entries_core::insert_entry_row_in_tx(
            tx,
            &EntryInsertParams {
                creators_json: &prep.creators_json,
                url: prep.clean_url,
                skip_url_match_key: prep.omit_shared_url_ident,
                published_at: input.published_at,
                release_year: prep.effective_release_year,
                summary: prep.clean_summary,
                thumbnail_url: prep.clean_thumb,
                metadata_json: &prep.metadata_json,
                hlc: explicit_hlc,
                ..EntryInsertParams::minimal(
                    &det_id,
                    prep.kind,
                    prep.title,
                    explicit_created_at.unwrap_or(now),
                    now,
                )
            },
        )
        .await?;
        Ok((det_id, true))
    }

    async fn link_upserted_entry_relations_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        prep: &PreparedUpsertEntry<'_>,
        parent: Option<(&str, Option<f64>)>,
        now: UtcDateTime,
        mut cache: Option<&mut BatchTxCache>,
    ) -> DbResult<()> {
        for ident in &prep.normalized_idents {
            entries_core::upsert_entry_identifier_in_tx(
                tx.conn(),
                entry_id,
                &ident.scheme,
                &ident.value,
            )
            .await?;
        }

        if let Some((canon_parent, position)) = parent {
            Self::attach_collection_member_in_tx(tx, canon_parent, entry_id, position, now, false)
                .await?;
        }

        // Synthesize `artist` entries for music `album` and `song` creators and link them
        if matches!(prep.kind, EntryKind::Album | EntryKind::Song) {
            for creator in &prep.clean_creators {
                let artist_id =
                    Self::ensure_artist_entry_cached_in_tx(tx, creator, now, cache.as_deref_mut())
                        .await?;
                let ce_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                     VALUES (?, ?, ?, ?)",
                )
                .bind(&artist_id)
                .bind(entry_id)
                .bind(now)
                .bind(&ce_hlc)
                .execute(tx.conn())
                .await?;
            }
        }

        Ok(())
    }

    pub(crate) async fn ensure_artist_entry_in_tx(
        tx: &mut WriteTx<'_>,
        artist_name: &str,
        now: UtcDateTime,
    ) -> DbResult<String> {
        Self::ensure_artist_entry_cached_in_tx(tx, artist_name, now, None).await
    }

    pub(super) async fn ensure_artist_entry_cached_in_tx(
        tx: &mut WriteTx<'_>,
        artist_name: &str,
        now: UtcDateTime,
        mut cache: Option<&mut BatchTxCache>,
    ) -> DbResult<String> {
        let trimmed = artist_name.trim();
        let lower_name = trimmed.to_lowercase();
        if let Some(cached) = cache.as_deref().and_then(|c| c.artist_ids.get(&lower_name)) {
            return Ok(cached.clone());
        }
        let det_artist_id = deterministic_title_entry_id("artist", &lower_name);
        if let Some(existing) = sqlx::query_scalar::<_, String>(
            "SELECT id FROM entries
             WHERE id = ? AND kind = 'artist' AND merged_into_id IS NULL
             LIMIT 1",
        )
        .bind(&det_artist_id)
        .fetch_optional(tx.conn())
        .await?
        {
            if let Some(c) = cache.as_deref_mut() {
                c.artist_ids.insert(lower_name, existing.clone());
            }
            return Ok(existing);
        }
        if let Some(existing) = sqlx::query_scalar::<_, String>(
            "SELECT id FROM entries
             WHERE kind = 'artist' AND merged_into_id IS NULL AND LOWER(title) = LOWER(?)
             LIMIT 1",
        )
        .bind(trimmed)
        .fetch_optional(tx.conn())
        .await?
        {
            if let Some(c) = cache.as_deref_mut() {
                c.artist_ids.insert(lower_name, existing.clone());
            }
            return Ok(existing);
        }
        if !trimmed.is_ascii() {
            let artist_rows: Vec<(String, String)> = sqlx::query_as(
                "SELECT id, title FROM entries
                 WHERE kind = 'artist' AND merged_into_id IS NULL AND title GLOB '*[^ -~]*'
                 ORDER BY updated_at DESC",
            )
            .fetch_all(tx.conn())
            .await?;
            for (row_id, row_title) in artist_rows {
                if row_title.trim().to_lowercase() == lower_name {
                    if let Some(c) = cache.as_deref_mut() {
                        c.artist_ids.insert(lower_name, row_id.clone());
                    }
                    return Ok(row_id);
                }
            }
        }

        // If this deterministic artist was previously merged into a differently-named canonical
        // artist, follow the merge chain instead of linking to a dead tombstone!
        if let Some(canon_artist_id) =
            Self::follow_merged_id_in_tx(tx.conn(), &det_artist_id).await?
        {
            if let Some(c) = cache.as_deref_mut() {
                c.artist_ids.insert(lower_name, canon_artist_id.clone());
            }
            return Ok(canon_artist_id);
        }

        let _ = entries_core::insert_entry_row_or_ignore_in_tx(
            tx,
            &EntryInsertParams::minimal(&det_artist_id, EntryKind::Artist, trimmed, now, now),
        )
        .await?;
        if let Some(c) = cache {
            c.artist_ids.insert(lower_name, det_artist_id.clone());
        }
        Ok(det_artist_id)
    }

    pub async fn follow_merged_id(&self, id: &str) -> DbResult<Option<String>> {
        let mut conn = self.pool.acquire().await?;
        Ok(Self::follow_merged_id_in_tx(&mut conn, id).await?)
    }

    pub(crate) async fn follow_merged_id_in_tx(
        conn: &mut SqliteConnection,
        id: &str,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let mut cur = id.trim().to_owned();
        if cur.is_empty() {
            return Ok(None);
        }
        let mut visited = HashSet::with_capacity(4);
        for _ in 0..32 {
            if !visited.insert(cur.clone()) {
                return Ok(None);
            }
            let row = sqlx::query!(
                r#"SELECT id as "id!", merged_into_id as "merged_into_id?" FROM entries WHERE id = ?"#,
                &cur,
            )
            .fetch_optional(&mut *conn)
            .await?;
            match row {
                None => return Ok(None),
                Some(r) => match r.merged_into_id {
                    None => return Ok(Some(r.id)),
                    Some(next_id) => cur = next_id,
                },
            }
        }
        Ok(None)
    }

    pub(super) async fn load_identifiers_for_one_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> DbResult<Vec<EntryIdentifier>> {
        Ok(sqlx::query_as!(
            EntryIdentifier,
            r#"SELECT scheme as "scheme!", value as "value!" FROM entry_identifiers
               WHERE entry_id = ?
               ORDER BY scheme ASC, value ASC"#,
            entry_id,
        )
        .fetch_all(&mut *conn)
        .await?)
    }

    pub(super) async fn hydrate_entries_in_tx(
        conn: &mut SqliteConnection,
        raw_rows: Vec<RawEntryRow>,
    ) -> DbResult<Vec<CatalogEntry>> {
        if raw_rows.is_empty() {
            return Ok(Vec::new());
        }
        let ids: Vec<&str> = raw_rows.iter().map(|r| r.id.as_str()).collect();
        let mut ident_map: BTreeMap<String, Vec<EntryIdentifier>> = BTreeMap::new();
        let rows: Vec<(String, String, String)> = crate::db::query_util::fetch_chunked_by_ids(
            &mut *conn,
            &ids,
            "SELECT entry_id, scheme, value FROM entry_identifiers WHERE entry_id IN (",
            ") ORDER BY scheme ASC, value ASC",
        )
        .await?;
        for (eid, scheme, value) in rows {
            ident_map.entry(eid).or_default().push(EntryIdentifier { scheme, value });
        }

        Ok(raw_rows
            .into_iter()
            .map(|r| {
                let idents = ident_map.remove(&r.id).unwrap_or_default();
                r.into_entry(idents)
            })
            .collect())
    }

    pub(super) async fn load_entries_by_ids_in_tx(
        conn: &mut SqliteConnection,
        ids: &[String],
    ) -> DbResult<HashMap<String, CatalogEntry>> {
        if ids.is_empty() {
            return Ok(HashMap::new());
        }
        let raw_rows: Vec<RawEntryRow> = crate::db::query_util::fetch_chunked_by_ids(
            &mut *conn,
            ids,
            concat!("SELECT ", raw_entry_columns!(), " FROM entries WHERE id IN ("),
            ")",
        )
        .await?;
        let hydrated = Self::hydrate_entries_in_tx(&mut *conn, raw_rows).await?;
        Ok(hydrated.into_iter().map(|e| (e.id.clone(), e)).collect())
    }

    /// Loads usable parent `Album` / `Podcast` artwork URLs for child entries (`Song` /
    /// `PodcastEpisode`) via `collection_entries` so child items inherit cover art when they have
    /// no usable thumbnail of their own.
    pub async fn load_parent_artwork_for_entries(
        &self,
        entry_ids: &[String],
    ) -> DbResult<HashMap<String, String>> {
        if entry_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String, String)> = crate::db::query_util::fetch_chunked_by_ids(
            &mut conn,
            entry_ids,
            "SELECT ce.entry_id, p.thumbnail_url \
             FROM collection_entries ce \
             JOIN entries p ON p.id = ce.collection_id AND p.merged_into_id IS NULL \
             WHERE ce.entry_id IN (",
            ") AND p.kind IN ('album', 'podcast') \
               AND p.thumbnail_url IS NOT NULL \
               AND TRIM(p.thumbnail_url) != '' \
             ORDER BY p.updated_at DESC",
        )
        .await?;
        let mut out = HashMap::new();
        for (entry_id, thumb) in rows {
            if !out.contains_key(&entry_id) && Self::is_usable_media_art_url(&thumb) {
                out.insert(entry_id, thumb);
            }
        }
        Ok(out)
    }

    async fn has_conflicting_streaming_id_in_tx(
        conn: &mut SqliteConnection,
        candidate_id: &str,
        incoming_idents: &[EntryIdentifier],
    ) -> DbResult<bool> {
        let streaming_incoming: Vec<&EntryIdentifier> = incoming_idents
            .iter()
            .filter(|i| matches!(i.scheme.as_str(), "apple_music" | "spotify"))
            .collect();
        if streaming_incoming.is_empty() {
            return Ok(false);
        }
        let existing: Vec<(String, String)> = sqlx::query_as(
            "SELECT scheme, value FROM entry_identifiers
             WHERE entry_id = ? AND scheme IN ('apple_music', 'spotify')",
        )
        .bind(candidate_id)
        .fetch_all(&mut *conn)
        .await?;
        for inc in streaming_incoming {
            let has_scheme = existing.iter().any(|(s, _)| s == &inc.scheme);
            let matches_value = existing.iter().any(|(s, v)| s == &inc.scheme && v == &inc.value);
            if has_scheme && !matches_value {
                return Ok(true);
            }
        }
        Ok(false)
    }
}

fn infer_album_release_type_from_raw(title: &str, metadata: Option<&serde_json::Value>) -> String {
    metadata
        .and_then(|m| m.get("release_type"))
        .and_then(serde_json::Value::as_str)
        .and_then(roche_core::discography::canonical_release_type)
        .map_or_else(
            || roche_core::discography::classify_and_clean_release_title(title).release_type,
            str::to_owned,
        )
}

fn ascii_prefix_upper_bound(prefix: &str) -> Option<String> {
    if prefix.is_empty() || !prefix.is_ascii() {
        return None;
    }
    let mut bytes = prefix.as_bytes().to_vec();
    while let Some(last) = bytes.pop() {
        if last < 0x7f {
            bytes.push(last + 1);
            return String::from_utf8(bytes).ok();
        }
    }
    None
}

fn validate_http_url(raw: &str, label: &str) -> DbResult<()> {
    let parsed = url::Url::parse(raw)
        .map_err(|_| DbError::InvalidInput(format!("{label} must be a valid URL")))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(DbError::InvalidInput(format!("{label} must use http or https")));
    }
    Ok(())
}

fn validate_editable_entry_url(raw: &str) -> DbResult<()> {
    if raw.starts_with("local-pdf://") {
        return Ok(());
    }
    validate_http_url(raw, "Entry URL")
}

fn harmonize_updated_publication_dates(
    existing_published_at: Option<UtcDateTime>,
    existing_release_year: Option<i32>,
    patch_published_at: crate::util::Patch<UtcDateTime>,
    patch_release_year: crate::util::Patch<i32>,
) -> (Option<UtcDateTime>, Option<i32>) {
    use crate::util::Patch;
    match patch_published_at {
        Patch::Set(dt) => match patch_release_year {
            Patch::Set(yr) if yr != dt.year() => {
                let same_date_as_existing =
                    existing_published_at.is_some_and(|ex| ex.date_utc() == dt.date_utc());
                let year_changed = existing_release_year != Some(yr);
                if same_date_as_existing && year_changed {
                    // User changed only the pre-filled Year input while Date stayed unchanged
                    (None, Some(yr))
                } else {
                    // User changed Date (or both); keep release_year aligned with published_at
                    (Some(dt), Some(dt.year()))
                }
            }
            Patch::Set(yr) => (Some(dt), Some(yr)),
            Patch::Clear | Patch::Unchanged => (Some(dt), Some(dt.year())),
        },
        Patch::Clear => (None, patch_release_year.apply_or(existing_release_year)),
        Patch::Unchanged => match patch_release_year {
            Patch::Set(yr) => {
                let pub_at = existing_published_at.filter(|dt| dt.year() == yr);
                (pub_at, Some(yr))
            }
            Patch::Clear => (None, None),
            Patch::Unchanged => (existing_published_at, existing_release_year),
        },
    }
}

async fn attach_missing_identifiers_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    kind: EntryKind,
    identifiers: &[EntryIdentifier],
) -> DbResult<bool> {
    let mut ident_changed = false;
    for ident in identifiers {
        let scheme = normalize_identifier_scheme(&ident.scheme);
        if scheme.is_empty() || matches!(scheme.as_str(), "slug" | "tag" | "feed_url") {
            continue;
        }
        let val = normalize_identifier_value(kind, &scheme, &ident.value);
        if val.is_empty() {
            continue;
        }
        let already_has_scheme: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM entry_identifiers WHERE entry_id = ? AND scheme = ? LIMIT 1",
        )
        .bind(entry_id)
        .bind(&scheme)
        .fetch_optional(&mut *conn)
        .await?;
        if already_has_scheme.is_some() {
            continue;
        }
        if entries_core::upsert_entry_identifier_changed_in_tx(&mut *conn, entry_id, &scheme, &val)
            .await?
        {
            ident_changed = true;
        }
    }
    Ok(ident_changed)
}

fn merge_media_art_attempt_stamp(
    existing_meta_json: &str,
    attempted_at: Option<&str>,
    inc_newer: bool,
) -> String {
    attempted_at.map(str::trim).filter(|s| !s.is_empty()).map_or_else(
        || existing_meta_json.to_owned(),
        |stamp| {
            let mut patch = serde_json::Map::new();
            patch.insert(
                "media_art_attempted_at".to_owned(),
                serde_json::Value::String(stamp.to_owned()),
            );
            let patch_val = serde_json::Value::Object(patch);
            roche_core::crdt::merge_entry_metadata_json(
                existing_meta_json,
                Some(&patch_val),
                inc_newer,
            )
        },
    )
}
