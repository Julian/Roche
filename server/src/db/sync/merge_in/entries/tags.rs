use roche_core::UtcDateTime;
use roche_core::{
    crdt::lww_incoming_wins,
    domain::is_want_collection_identity,
    hlc::{clamp_incoming_timestamp, compare_hlc, resolve_or_synthesize_hlc},
    identity::{
        STARRED_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID, deterministic_tag_id, tag_natural_key,
    },
};
use sqlx::SqliteConnection;

use super::super::{
    super::{
        SyncRepo,
        models::{PreparedSyncEntry, SyncCollectionSpec},
    },
    IndexedTag, MergeContext,
};
use crate::db::{
    ActivityEntityType, CollectionRole, DbResult as Result, EntryKind, HexColor, entries_core,
};

struct TagMergeInput<'a> {
    clean_name: &'a str,
    nat_key: &'a str,
    tag_slug: String,
    parsed_color: Option<String>,
    entry_hlc: String,
}

impl SyncRepo<'_> {
    pub(super) async fn merge_collection_spec_entry_in_tx(
        tx: &mut SqliteConnection,
        prep: &PreparedSyncEntry,
        cs: &SyncCollectionSpec,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let rec = &prep.record;
        match cs.role {
            CollectionRole::Tag => {
                Self::merge_single_tag_entry_in_tx(tx, prep, cs, ctx).await?;
            }
            CollectionRole::Want => {
                if cs.is_dynamic() {
                    if is_want_collection_identity(Some(rec.id.trim()), cs.slug.as_deref(), cs.role)
                    {
                        ctx.id_resolver.record_alias(rec.id.trim(), WANT_TO_READ_COLLECTION_ID);
                    }
                } else {
                    Self::merge_single_collection_entry_in_tx(tx, prep, cs, ctx).await?;
                }
            }
            CollectionRole::List if !cs.is_dynamic() => {
                Self::merge_single_collection_entry_in_tx(tx, prep, cs, ctx).await?;
            }
            CollectionRole::System
                if !cs.is_dynamic()
                    && (rec.id.trim().eq_ignore_ascii_case(STARRED_COLLECTION_ID)
                        || cs
                            .slug
                            .as_deref()
                            .is_some_and(|s| s.trim().eq_ignore_ascii_case("starred"))) =>
            {
                let mut upgraded = cs.clone();
                upgraded.role = CollectionRole::List;
                Self::merge_single_collection_entry_in_tx(tx, prep, &upgraded, ctx).await?;
            }
            CollectionRole::System
                if is_want_collection_identity(
                    Some(rec.id.trim()),
                    cs.slug.as_deref(),
                    cs.role,
                ) =>
            {
                ctx.id_resolver.record_alias(rec.id.trim(), WANT_TO_READ_COLLECTION_ID);
            }
            CollectionRole::Feed | CollectionRole::System | CollectionRole::List => {}
        }
        Ok(())
    }

    async fn merge_single_tag_entry_in_tx(
        tx: &mut SqliteConnection,
        prep: &PreparedSyncEntry,
        cs: &SyncCollectionSpec,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let rec = &prep.record;
        let clean_name = rec.title.trim();
        if clean_name.is_empty() {
            return Ok(());
        }
        let nat_key = tag_natural_key(clean_name);
        let entry_hlc = resolve_or_synthesize_hlc(
            &rec.hlc,
            rec.updated_at.or(rec.created_at),
            ctx.now,
            ctx.peer_id,
        );

        if Self::check_and_clear_tombstone_in_tx(tx, ActivityEntityType::Tag, &nat_key, &entry_hlc)
            .await?
        {
            let trimmed_id = rec.id.trim();
            if !trimmed_id.is_empty() {
                ctx.echo(|s| s.entries.taint(trimmed_id.to_owned()));
            }
            return Ok(());
        }

        let det_id = deterministic_tag_id(clean_name);
        let tag_slug = format!("tag:{nat_key}");
        let rec_id = rec.id.trim();
        let parsed_color: Option<String> =
            HexColor::from_stored_tolerant(cs.color.as_deref()).map(String::from);

        ctx.tag_index.ensure_loaded(&mut *tx).await?;
        let found = ctx.tag_index.find_live_for_merge(&det_id, &tag_slug, &nat_key, rec_id);
        let base_clean = !prep.server_modified
            && !rec_id.is_empty()
            && rec.id == rec_id
            && rec.kind == EntryKind::Collection
            && rec.creators.is_empty()
            && rec.url.is_none()
            && rec.published_at.is_none()
            && rec.release_year.is_none()
            && rec.summary.is_none()
            && rec.thumbnail_url.is_none()
            && rec.metadata.is_none()
            && rec.content.is_none()
            && rec.state.is_none()
            && !rec.hlc.trim().is_empty()
            && entry_hlc == rec.hlc.trim()
            && clean_name == rec.title
            && parsed_color == cs.color
            && cs.slug.as_deref() == Some(tag_slug.as_str());
        let tag_input =
            TagMergeInput { clean_name, nat_key: &nat_key, tag_slug, parsed_color, entry_hlc };

        let (local_id, is_clean) = if let Some(existing_tag) = found {
            let local_id = existing_tag.id.clone();
            let ex_sync_seq = existing_tag.sync_seq;
            let ex_hlc = existing_tag.hlc.clone();
            let ex_has_color = existing_tag.color.is_some();
            let inc_has_color = tag_input.parsed_color.is_some();
            let incoming_hlc = tag_input.entry_hlc.clone();
            let no_slug_conflict = lww_incoming_wins(&tag_input.entry_hlc, &existing_tag.hlc)
                && Self::update_existing_tag_in_tx(tx, existing_tag, tag_input, ctx).await?;
            let is_clean = base_clean
                && rec_id == local_id
                && ex_sync_seq <= ctx.since_seq
                && compare_hlc(&incoming_hlc, &ex_hlc).is_gt()
                && no_slug_conflict
                && (inc_has_color || !ex_has_color);
            (local_id, is_clean)
        } else {
            let existed_in_entries = ctx.echo_skip.is_some()
                && sqlx::query_scalar::<_, i64>("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                    .bind(&det_id)
                    .fetch_optional(&mut *tx)
                    .await?
                    .is_some();
            let created_input = rec.created_at.unwrap_or(ctx.now);
            let safe_created_at = clamp_incoming_timestamp(created_input, ctx.now);
            let local_id =
                Self::insert_new_tag_in_tx(tx, det_id, tag_input, created_input, ctx).await?;
            let is_clean = base_clean
                && rec_id == local_id
                && !existed_in_entries
                && rec.created_at == Some(safe_created_at);
            (local_id, is_clean)
        };
        ctx.echo(|s| s.entries.record(local_id.clone(), is_clean));
        ctx.id_resolver.record(rec_id, &local_id);
        Ok(())
    }

    async fn update_existing_tag_in_tx(
        tx: &mut SqliteConnection,
        mut existing: IndexedTag,
        input: TagMergeInput<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<bool> {
        let local_id = existing.id.clone();
        if input.parsed_color.is_some() && input.parsed_color != existing.color {
            sqlx::query("UPDATE collection_specs SET color = ? WHERE collection_id = ?")
                .bind(input.parsed_color.as_deref())
                .bind(&local_id)
                .execute(&mut *tx)
                .await?;
            existing.color = input.parsed_color;
        }
        let slug_conflict: Option<String> = sqlx::query_scalar(
            "SELECT collection_id FROM collection_specs WHERE slug = ? AND collection_id != ?",
        )
        .bind(&input.tag_slug)
        .bind(&local_id)
        .fetch_optional(&mut *tx)
        .await?;
        let no_slug_conflict = slug_conflict.is_none();
        if no_slug_conflict {
            if existing.slug.as_deref() != Some(input.tag_slug.as_str()) {
                sqlx::query("UPDATE collection_specs SET slug = ? WHERE collection_id = ?")
                    .bind(&input.tag_slug)
                    .bind(&local_id)
                    .execute(&mut *tx)
                    .await?;
                entries_core::replace_entry_identifier_in_tx(tx, &local_id, "tag", input.nat_key)
                    .await?;
                existing.slug = Some(input.tag_slug);
            }
            sqlx::query("UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(input.clean_name)
                .bind(ctx.now)
                .bind(&input.entry_hlc)
                .bind(&local_id)
                .execute(&mut *tx)
                .await?;
            existing.title = input.clean_name.to_owned();
        } else {
            sqlx::query("UPDATE entries SET updated_at = ?, hlc = ? WHERE id = ?")
                .bind(ctx.now)
                .bind(&input.entry_hlc)
                .bind(&local_id)
                .execute(&mut *tx)
                .await?;
        }
        existing.hlc = input.entry_hlc;
        existing.sync_seq = ctx.since_seq.saturating_add(1);
        ctx.tag_index.insert_or_replace(existing);
        Ok(no_slug_conflict)
    }

    async fn insert_new_tag_in_tx(
        tx: &mut SqliteConnection,
        det_id: String,
        input: TagMergeInput<'_>,
        created_at: UtcDateTime,
        ctx: &mut MergeContext<'_>,
    ) -> Result<String> {
        let safe_created_at = clamp_incoming_timestamp(created_at, ctx.now);
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'collection', ?, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                 title = excluded.title,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(&det_id)
        .bind(input.clean_name)
        .bind(safe_created_at)
        .bind(ctx.now)
        .bind(&input.entry_hlc)
        .execute(&mut *tx)
        .await?;

        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role, color)
             VALUES (?, ?, 'tag', ?)
             ON CONFLICT(collection_id) DO UPDATE SET
                 slug = excluded.slug,
                 color = COALESCE(excluded.color, collection_specs.color)",
        )
        .bind(&det_id)
        .bind(&input.tag_slug)
        .bind(input.parsed_color.as_deref())
        .execute(&mut *tx)
        .await?;

        entries_core::upsert_entry_identifier_in_tx(tx, &det_id, "tag", input.nat_key).await?;

        ctx.tag_index.insert_or_replace(IndexedTag {
            id: det_id.clone(),
            title: input.clean_name.to_owned(),
            slug: Some(input.tag_slug),
            color: input.parsed_color,
            hlc: input.entry_hlc,
            merged_into_id: None,
            sync_seq: ctx.since_seq.saturating_add(1),
        });
        Ok(det_id)
    }
}
