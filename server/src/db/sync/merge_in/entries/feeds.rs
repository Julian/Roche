use std::collections::HashMap;

use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        EditMergeAuthority, FeedTitleMergeInput, FeedTitleMergeOutcome, PollTelemetrySnapshot,
        extract_entry_edited_hlc, extract_entry_edited_hlc_from_value, lww_incoming_wins,
        merge_entry_metadata_json, opt_f64_bits_eq, resolve_edit_merge_authority,
        resolve_merged_feed_source_title, resolve_merged_poll_telemetry,
    },
    feeds::is_url_placeholder_feed_title,
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_timestamp_opt, compare_hlc, max_hlc,
        resolve_or_synthesize_hlc,
    },
    hrw::normalize_consecutive_failures,
    identity::{canonicalize_sync_url, deterministic_feed_id, feed_natural_key},
    url_guard::is_syncable_public_url,
};
use sqlx::SqliteConnection;

use super::{
    super::{
        super::{
            SyncRepo,
            models::{
                PreparedSyncEntry, SyncCollectionSpec, SyncFeedSource, format_sync_volume_boost,
            },
        },
        MergeContext,
    },
    metadata_json_matches_incoming,
};
use crate::db::{
    ActivityEntityType, DbResult as Result, EntryKind, FeedRepo, FeedType, WriteTx, entries_core,
    feeds::{NewFeedRow, entry_kind_for_feed_type},
};

#[derive(sqlx::FromRow)]
#[expect(clippy::struct_excessive_bools)]
struct ExistingFeedRow {
    collection_id: String,
    feed_url: String,
    source_type: FeedType,
    entry_kind: EntryKind,
    feed_title: Option<String>,
    site_url: Option<String>,
    feed_language: Option<String>,
    entry_title: String,
    entry_created_at_raw: String,
    entry_summary: Option<String>,
    entry_thumbnail_url: Option<String>,
    entry_metadata_json: String,
    last_polled_at: Option<UtcDateTime>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    is_active: bool,
    include_shorts: bool,
    fetch_full_content: bool,
    show_in_inbox: bool,
    hlc: String,
    entry_hlc: String,
    entry_sync_seq: i64,
}

struct NormalizedFeedFields<'a> {
    feed_url: &'a str,
    raw_entry_title: &'a str,
    raw_created_at: Option<UtcDateTime>,
    det_id: String,
    entry_hlc: String,
    fs_hlc: String,
    clean_feed_title: Option<&'a str>,
    clean_site_url: Option<&'a str>,
    clean_desc: Option<&'a str>,
    clean_thumb: Option<&'a str>,
    metadata: Option<&'a serde_json::Value>,
    clean_lang: Option<&'a str>,
    clean_err: Option<&'a str>,
    clean_polled_by: Option<&'a str>,
    clean_err_by: Option<&'a str>,
    clean_consecutive_failures: i64,
    interval: i64,
    feed_url_rewritten: bool,
}

impl<'a> NormalizedFeedFields<'a> {
    fn from_sync(
        prep: &'a PreparedSyncEntry,
        fs: &'a SyncFeedSource,
        feed_url: &'a str,
        det_id: String,
        entry_hlc: String,
        fs_hlc: String,
    ) -> Self {
        let rec = &prep.record;
        let clean_feed_title = fs
            .feed_title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !is_url_placeholder_feed_title(s, feed_url))
            .or_else(|| {
                let t = rec.title.trim();
                (!t.is_empty() && !is_url_placeholder_feed_title(t, feed_url)).then_some(t)
            });
        let clean_site_url = fs
            .site_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && is_syncable_public_url(s));
        let clean_err = fs.last_error.as_deref().map(str::trim).filter(|s| !s.is_empty());
        Self {
            feed_url,
            raw_entry_title: rec.title.trim(),
            raw_created_at: rec.created_at,
            det_id,
            entry_hlc,
            fs_hlc,
            clean_feed_title,
            clean_site_url,
            clean_desc: prep.clean_summary.as_deref(),
            clean_thumb: prep.clean_thumb.as_deref(),
            metadata: rec.metadata.as_ref(),
            clean_lang: fs.language.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            clean_err,
            clean_polled_by: fs.last_polled_by.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            clean_err_by: clean_err
                .and_then(|_| fs.last_error_by.as_deref().map(str::trim).filter(|s| !s.is_empty())),
            clean_consecutive_failures: normalize_consecutive_failures(
                clean_err,
                fs.consecutive_failures,
            ),
            interval: fs.poll_interval.clamp(5, 1440),
            feed_url_rewritten: prep.feed_url_rewritten,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum FeedUrlChangeDisposition {
    Unchanged,
    Apply,
    DeferredCollision,
}

struct ResolvedExistingFeedMerge<'a> {
    config_newer: bool,
    url_change: FeedUrlChangeDisposition,
    merged_type: FeedType,
    target_feed_url: &'a str,
    title_outcome: FeedTitleMergeOutcome,
    inc_telemetry: PollTelemetrySnapshot,
    merged_telemetry: PollTelemetrySnapshot,
    telemetry_changed_for_effective_url: bool,
    target_site_url: Option<&'a str>,
    target_thumb: Option<&'a str>,
    converged_created_at: Option<UtcDateTime>,
    merged_metadata_json: String,
    yt_channel_id: Option<String>,
}

impl ResolvedExistingFeedMerge<'_> {
    const fn apply_url_change(&self) -> bool {
        matches!(self.url_change, FeedUrlChangeDisposition::Apply)
    }

    const fn deferred_url_collision(&self) -> bool {
        matches!(self.url_change, FeedUrlChangeDisposition::DeferredCollision)
    }

    const fn target_kind(&self) -> EntryKind {
        entry_kind_for_feed_type(self.merged_type)
    }

    fn kind_mismatch(&self, existing: &ExistingFeedRow) -> bool {
        existing.entry_kind != self.target_kind()
    }

    fn entry_title_diverged(&self, existing: &ExistingFeedRow) -> bool {
        existing.entry_title != self.title_outcome.title
    }

    const fn clear_yt_channel_fields(&self) -> bool {
        self.apply_url_change()
            && matches!(self.merged_type, FeedType::Youtube)
            && self.yt_channel_id.is_none()
    }

    fn has_non_telemetry_changes(&self, existing: &ExistingFeedRow) -> bool {
        self.config_newer
            || self.kind_mismatch(existing)
            || self.apply_url_change()
            || self.converged_created_at.is_some()
            || (self.merged_type != FeedType::Rss && existing.fetch_full_content)
            || self.title_outcome.feed_title.as_deref() != existing.feed_title.as_deref()
            || self.entry_title_diverged(existing)
            || self.merged_type != existing.source_type
            || self.target_site_url != existing.site_url.as_deref()
            || self.target_thumb != existing.entry_thumbnail_url.as_deref()
            || self.merged_metadata_json != existing.entry_metadata_json
    }

    fn resolve_final_entry_hlc<'a>(
        &self,
        existing: &'a ExistingFeedRow,
        fields: &'a NormalizedFeedFields<'_>,
        target_hlc: &'a str,
        minted_hlc: bool,
    ) -> &'a str {
        let target_entry_hlc = if self.deferred_url_collision() {
            existing.hlc.as_str()
        } else if minted_hlc
            || self.kind_mismatch(existing)
            || self.apply_url_change()
            || self.entry_title_diverged(existing)
        {
            max_hlc(&fields.entry_hlc, target_hlc)
        } else {
            fields.entry_hlc.as_str()
        };
        max_hlc(&existing.entry_hlc, target_entry_hlc)
    }

    fn is_clean_echo(
        &self,
        existing: &ExistingFeedRow,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        podcast_settings: &crate::domain::PodcastFeedSettings,
        now: UtcDateTime,
        since_seq: i64,
    ) -> bool {
        let existing_created_at =
            UtcDateTime::parse_sqlite_or_rfc3339(&existing.entry_created_at_raw);
        existing.entry_sync_seq <= since_seq
            && compare_hlc(&fields.fs_hlc, &existing.hlc).is_gt()
            && compare_hlc(&fields.entry_hlc, &existing.entry_hlc).is_gt()
            && self.url_change == FeedUrlChangeDisposition::Unchanged
            && !self.kind_mismatch(existing)
            && self.converged_created_at.is_none()
            && (fields.raw_created_at.is_none() || existing_created_at == fields.raw_created_at)
            && (self.merged_type == FeedType::Rss || !fs.fetch_full_content)
            && !self.title_outcome.needs_heal_hlc_bump
            && self.title_outcome.feed_title.as_deref() == fs.feed_title.as_deref()
            && self.title_outcome.title == fields.raw_entry_title
            && self.merged_telemetry == self.inc_telemetry
            && self.target_site_url == fs.site_url.as_deref()
            && self.target_thumb == fields.clean_thumb
            && (fields.clean_lang.is_some() || existing.feed_language.is_none())
            && (fields.clean_desc.is_some() || existing.entry_summary.is_none())
            && self.config_newer
            && fs.has_podcast_settings()
            && fs.has_volume_boost()
            && self.yt_channel_id.is_none()
            && !self.clear_yt_channel_fields()
            && feed_echo_fields_match(fs, fields, podcast_settings, &self.merged_metadata_json, now)
    }
}

struct FeedMergeOutcome {
    local_id: String,
    effective_url: String,
    url_changed: bool,
    deferred_url_collision: bool,
    is_clean_echo: bool,
    reclassify_items_to: Option<FeedType>,
}

pub(super) type Pass1aPartition<'a> = (
    Vec<(&'a PreparedSyncEntry, &'a SyncCollectionSpec)>,
    Vec<(&'a PreparedSyncEntry, &'a SyncFeedSource)>,
    Vec<(&'a PreparedSyncEntry, &'a SyncFeedSource)>,
);

pub(super) fn partition_pass_1a_entries<'a>(
    entries: &'a [PreparedSyncEntry],
    feed_url_by_id: &HashMap<String, String>,
    pending_merges: &mut Vec<(&'a PreparedSyncEntry, String)>,
) -> Pass1aPartition<'a> {
    let mut existing_feeds = Vec::new();
    let mut new_feeds = Vec::new();
    let mut spec_entries = Vec::new();
    for prep in entries {
        let rec = &prep.record;
        if let Some(target_merge) =
            rec.merged_into_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            pending_merges.push((prep, target_merge.to_owned()));
            continue;
        }
        if let Some(ref fs) = rec.feed_source {
            if feed_url_by_id.contains_key(rec.id.trim()) {
                existing_feeds.push((prep, fs));
            } else {
                new_feeds.push((prep, fs));
            }
        } else if let Some(ref cs) = rec.collection_spec {
            spec_entries.push((prep, cs));
        }
    }
    (spec_entries, existing_feeds, new_feeds)
}

fn record_feed_url_mapping(
    feed_url_by_id: &mut HashMap<String, String>,
    raw_incoming_id: &str,
    outcome: FeedMergeOutcome,
) {
    feed_url_by_id.insert(outcome.local_id, outcome.effective_url.clone());
    let trimmed = raw_incoming_id.trim();
    if !trimmed.is_empty() {
        feed_url_by_id.insert(trimmed.to_owned(), outcome.effective_url);
    }
}

fn resolve_existing_feed_telemetry(
    existing: &ExistingFeedRow,
    fs: &SyncFeedSource,
    fields: &NormalizedFeedFields<'_>,
    config_newer: bool,
    url_change: FeedUrlChangeDisposition,
    target_feed_url: &str,
    now: UtcDateTime,
) -> (PollTelemetrySnapshot, PollTelemetrySnapshot, bool, bool) {
    let apply_url_change = url_change == FeedUrlChangeDisposition::Apply;
    let poll_matches_effective_url =
        canonicalize_sync_url(fields.feed_url) == canonicalize_sync_url(target_feed_url);
    let target_active = if config_newer { fs.is_active } else { existing.is_active };
    let unarchived = !existing.is_active && target_active;
    let ex_telemetry_norm = PollTelemetrySnapshot {
        last_polled_at: existing.last_polled_at,
        last_polled_by: existing.last_polled_by.clone(),
        last_error: existing.last_error.clone(),
        last_error_by: existing.last_error_by.clone(),
        consecutive_failures: existing.consecutive_failures,
    }
    .normalized();
    let inc_telemetry = PollTelemetrySnapshot {
        last_polled_at: fs.last_polled_at,
        last_polled_by: fields.clean_polled_by.map(str::to_owned),
        last_error: fields.clean_err.map(str::to_owned),
        last_error_by: fields.clean_err_by.map(str::to_owned),
        consecutive_failures: fields.clean_consecutive_failures,
    };
    let merged_telemetry = if poll_matches_effective_url {
        resolve_merged_poll_telemetry(
            &ex_telemetry_norm,
            &inc_telemetry,
            now,
            config_newer,
            apply_url_change,
            unarchived,
        )
    } else {
        ex_telemetry_norm.clone()
    };
    let changed = poll_matches_effective_url && merged_telemetry != ex_telemetry_norm;
    (inc_telemetry, merged_telemetry, poll_matches_effective_url, changed)
}

fn converge_feed_created_at(
    existing_raw: &str,
    incoming: Option<UtcDateTime>,
    now: UtcDateTime,
) -> Option<UtcDateTime> {
    let existing_created_at = UtcDateTime::parse_sqlite_or_rfc3339(existing_raw);
    let incoming_created_at = clamp_incoming_timestamp_opt(incoming, now);
    match (existing_created_at, incoming_created_at) {
        (Some(ex), Some(inc)) if inc < ex => Some(inc),
        (None, Some(inc)) => Some(inc),
        _ => None,
    }
}

fn resolve_existing_feed_merge<'a>(
    existing: &'a ExistingFeedRow,
    fs: &SyncFeedSource,
    fields: &'a NormalizedFeedFields<'a>,
    config_newer: bool,
    url_change: FeedUrlChangeDisposition,
    now: UtcDateTime,
) -> ResolvedExistingFeedMerge<'a> {
    let entry_newer = lww_incoming_wins(&fields.entry_hlc, &existing.entry_hlc);
    let merged_type = if config_newer { fs.source_type } else { existing.source_type };
    let apply_url_change = url_change == FeedUrlChangeDisposition::Apply;
    let deferred_url_collision = url_change == FeedUrlChangeDisposition::DeferredCollision;
    let target_feed_url =
        if apply_url_change { fields.feed_url } else { existing.feed_url.as_str() };

    let title_outcome = resolve_merged_feed_source_title(&FeedTitleMergeInput {
        existing_feed_title: existing.feed_title.clone(),
        existing_entry_title: Some(existing.entry_title.clone()),
        existing_feed_url: existing.feed_url.clone(),
        incoming_feed_title: fs.feed_title.clone(),
        incoming_entry_title: (!fields.raw_entry_title.is_empty())
            .then(|| fields.raw_entry_title.to_owned()),
        incoming_feed_url: fields.feed_url.to_owned(),
        target_feed_url: target_feed_url.to_owned(),
        config_wins: config_newer,
        url_changed: apply_url_change,
        deferred_url_collision,
    });

    let (
        inc_telemetry,
        merged_telemetry,
        poll_matches_effective_url,
        telemetry_changed_for_effective_url,
    ) = resolve_existing_feed_telemetry(
        existing,
        fs,
        fields,
        config_newer,
        url_change,
        target_feed_url,
        now,
    );

    let existing_clean_site_url =
        existing.site_url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let target_site_url = if apply_url_change {
        fields.clean_site_url
    } else if !poll_matches_effective_url {
        existing_clean_site_url
    } else if config_newer {
        fields.clean_site_url.or(existing_clean_site_url)
    } else {
        existing_clean_site_url.or(fields.clean_site_url)
    };

    let existing_edited_hlc = extract_entry_edited_hlc(&existing.entry_metadata_json);
    let incoming_edited_hlc = extract_entry_edited_hlc_from_value(fields.metadata);
    let edit_authority =
        resolve_edit_merge_authority(existing_edited_hlc.as_deref(), incoming_edited_hlc);

    let existing_clean_thumb =
        existing.entry_thumbnail_url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let target_thumb = if apply_url_change {
        fields.clean_thumb
    } else if !poll_matches_effective_url {
        existing_clean_thumb
    } else {
        match edit_authority {
            EditMergeAuthority::IncomingEdit => fields.clean_thumb,
            EditMergeAuthority::ExistingEdit => existing_clean_thumb,
            EditMergeAuthority::Unedited => {
                if entry_newer {
                    fields.clean_thumb.or(existing_clean_thumb)
                } else {
                    existing_clean_thumb.or(fields.clean_thumb)
                }
            }
        }
    };

    let merged_metadata_json = if apply_url_change || poll_matches_effective_url {
        let meta_incoming_wins = edit_authority == EditMergeAuthority::IncomingEdit
            || (edit_authority == EditMergeAuthority::Unedited && entry_newer);
        merge_entry_metadata_json(
            &existing.entry_metadata_json,
            fields.metadata,
            meta_incoming_wins,
        )
    } else {
        existing.entry_metadata_json.clone()
    };
    let converged_created_at =
        converge_feed_created_at(&existing.entry_created_at_raw, fields.raw_created_at, now);

    let yt_channel_id = (merged_type == FeedType::Youtube)
        .then(|| crate::util::media_urls::extract_youtube_channel_id(target_feed_url))
        .flatten();

    ResolvedExistingFeedMerge {
        config_newer,
        url_change,
        merged_type,
        target_feed_url,
        title_outcome,
        inc_telemetry,
        merged_telemetry,
        telemetry_changed_for_effective_url,
        target_site_url,
        target_thumb,
        converged_created_at,
        merged_metadata_json,
        yt_channel_id,
    }
}

fn feed_echo_fields_match(
    fs: &SyncFeedSource,
    fields: &NormalizedFeedFields<'_>,
    podcast_settings: &crate::domain::PodcastFeedSettings,
    persisted_meta_json: &str,
    now: UtcDateTime,
) -> bool {
    clamp_incoming_timestamp_opt(fs.last_polled_at, now) == fs.last_polled_at
        && fields.clean_err == fs.last_error.as_deref()
        && fields.clean_polled_by == fs.last_polled_by.as_deref()
        && fields.clean_err_by == fs.last_error_by.as_deref()
        && fields.clean_consecutive_failures == fs.consecutive_failures
        && fields.clean_lang == fs.language.as_deref()
        && fields.interval == fs.poll_interval
        && fs.show_in_inbox.is_some()
        && podcast_settings_match_raw(fs, podcast_settings)
        && metadata_json_matches_incoming(persisted_meta_json, fields.metadata)
}

fn podcast_settings_match_raw(
    fs: &SyncFeedSource,
    sanitized: &crate::domain::PodcastFeedSettings,
) -> bool {
    fs.auto_download_episodes.unwrap_or(false) == sanitized.auto_download_episodes
        && opt_f64_bits_eq(fs.custom_playback_speed, sanitized.custom_playback_speed)
        && fs.skip_intro_secs.unwrap_or(0) == sanitized.skip_intro_secs
        && fs.skip_ending_secs.unwrap_or(0) == sanitized.skip_ending_secs
        && fs.skip_silence == sanitized.skip_silence
        && fs.volume_boost.as_deref() == Some(format_sync_volume_boost(sanitized.volume_boost))
        && fs.new_episodes_action.unwrap_or_default() == sanitized.new_episodes_action
        && fs.include_filter.as_deref().unwrap_or("") == sanitized.include_filter
        && fs.exclude_filter.as_deref().unwrap_or("") == sanitized.exclude_filter
        && fs.min_duration_secs == sanitized.min_duration_secs
}

impl SyncRepo<'_> {
    pub(super) async fn merge_pass_1a_feeds_in_tx(
        tx: &mut WriteTx<'_>,
        existing_feeds: Vec<(&PreparedSyncEntry, &SyncFeedSource)>,
        new_feeds: Vec<(&PreparedSyncEntry, &SyncFeedSource)>,
        feed_url_by_id: &mut HashMap<String, String>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let mut moved_feeds: Vec<(String, String)> = Vec::new();
        let mut pending_existing = existing_feeds;
        loop {
            let mut next_deferred: Vec<(&PreparedSyncEntry, &SyncFeedSource)> = Vec::new();
            let prev_len = pending_existing.len();
            for (prep, fs) in pending_existing {
                if let Some(outcome) =
                    Self::merge_single_feed_entry_in_tx(tx, prep, fs, ctx).await?
                {
                    if outcome.url_changed {
                        moved_feeds.push((outcome.local_id.clone(), outcome.effective_url.clone()));
                    }
                    if outcome.deferred_url_collision {
                        next_deferred.push((prep, fs));
                    }
                    record_feed_url_mapping(feed_url_by_id, &prep.record.id, outcome);
                }
            }
            if next_deferred.is_empty() || next_deferred.len() >= prev_len {
                break;
            }
            pending_existing = next_deferred;
        }
        for (prep, fs) in new_feeds {
            if let Some(outcome) = Self::merge_single_feed_entry_in_tx(tx, prep, fs, ctx).await? {
                if outcome.url_changed {
                    moved_feeds.push((outcome.local_id.clone(), outcome.effective_url.clone()));
                }
                record_feed_url_mapping(feed_url_by_id, &prep.record.id, outcome);
            }
        }
        for (local_fid, new_url) in moved_feeds {
            Self::enforce_item_tombstones_for_feed_in_tx(tx, &local_fid, &new_url, ctx).await?;
        }
        Ok(())
    }

    #[expect(clippy::too_many_lines)]
    async fn merge_single_feed_entry_in_tx(
        tx: &mut WriteTx<'_>,
        prep: &PreparedSyncEntry,
        fs: &SyncFeedSource,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<FeedMergeOutcome>> {
        let rec = &prep.record;
        let feed_url = fs.feed_url.trim();
        if feed_url.is_empty() {
            return Ok(None);
        }
        let nat_key = feed_natural_key(feed_url);
        let entry_hlc = resolve_or_synthesize_hlc(
            &rec.hlc,
            rec.updated_at.or(rec.created_at),
            ctx.now,
            ctx.peer_id,
        );
        let fs_hlc = if fs.hlc.trim().is_empty() {
            entry_hlc.clone()
        } else {
            resolve_or_synthesize_hlc(
                &fs.hlc,
                rec.updated_at.or(rec.created_at),
                ctx.now,
                ctx.peer_id,
            )
        };
        let effective_hlc = max_hlc(&entry_hlc, &fs_hlc);

        let incoming_id = rec.id.trim();
        let det_id = deterministic_feed_id(feed_url);
        if Self::check_and_clear_any_tombstone_in_tx(
            tx.conn(),
            ActivityEntityType::Feed,
            &[&nat_key, incoming_id],
            effective_hlc,
        )
        .await?
        {
            if !incoming_id.is_empty() {
                ctx.echo(|s| s.entries.taint(incoming_id.to_owned()));
            }
            ctx.echo(|s| s.entries.taint(det_id.clone()));
            return Ok(None);
        }

        let existing: Option<ExistingFeedRow> = sqlx::query_as(
            "SELECT fs.collection_id, fs.feed_url, fs.source_type, e.kind AS entry_kind,
                    fs.feed_title, fs.site_url, fs.language AS feed_language,
                    e.title AS entry_title, e.created_at AS entry_created_at_raw,
                    e.summary AS entry_summary,
                    e.thumbnail_url AS entry_thumbnail_url, e.metadata_json AS entry_metadata_json,
                    fs.last_polled_at, fs.last_polled_by, fs.last_error, fs.last_error_by,
                    fs.consecutive_failures, fs.is_active, fs.include_shorts,
                    fs.fetch_full_content, fs.show_in_inbox, fs.hlc, e.hlc AS entry_hlc,
                    e.sync_seq AS entry_sync_seq
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
                OR fs.feed_url = ?
                OR EXISTS (
                    SELECT 1 FROM entry_identifiers ei
                    WHERE ei.entry_id = fs.collection_id
                      AND ei.scheme = 'feed_url'
                      AND ei.value = ?
                )
                OR (? = '' AND fs.collection_id = ?)
             ORDER BY CASE
                 WHEN fs.collection_id = ? THEN 0
                 WHEN fs.feed_url = ? THEN 1
                 WHEN EXISTS (
                     SELECT 1 FROM entry_identifiers ei
                     WHERE ei.entry_id = fs.collection_id
                       AND ei.scheme = 'feed_url'
                       AND ei.value = ?
                 ) THEN 2
                 ELSE 3
             END
             LIMIT 1",
        )
        .bind(incoming_id)
        .bind(feed_url)
        .bind(&nat_key)
        .bind(incoming_id)
        .bind(&det_id)
        .bind(incoming_id)
        .bind(feed_url)
        .bind(&nat_key)
        .fetch_optional(tx.conn())
        .await?;

        let fields = NormalizedFeedFields::from_sync(prep, fs, feed_url, det_id, entry_hlc, fs_hlc);

        let outcome = if let Some(existing_feed) = existing {
            Self::update_existing_feed_in_tx(tx, existing_feed, fs, &fields, ctx.now, ctx.since_seq)
                .await?
        } else {
            Self::insert_new_feed_in_tx(
                tx,
                incoming_id,
                rec.created_at,
                fs,
                &fields,
                ctx.now,
                ctx.echo_skip.is_some(),
            )
            .await?
        };
        let expected_kind = entry_kind_for_feed_type(fs.source_type);
        let is_clean = outcome.is_clean_echo
            && !prep.server_modified
            && !incoming_id.is_empty()
            && rec.id == outcome.local_id
            && rec.kind == expected_kind
            && rec.creators.is_empty()
            && rec.url.is_none()
            && rec.published_at.is_none()
            && rec.release_year.is_none()
            && rec.content.is_none()
            && rec.state.is_none()
            && !rec.hlc.trim().is_empty()
            && fields.entry_hlc == rec.hlc.trim()
            && !fs.hlc.trim().is_empty()
            && fields.fs_hlc == fs.hlc.trim()
            && fs.feed_url == fields.feed_url
            && rec.title == fields.raw_entry_title
            && !outcome.url_changed
            && !outcome.deferred_url_collision;
        if let Some(new_type) = outcome.reclassify_items_to {
            ctx.deferred_feed_type_reclassifications.push((outcome.local_id.clone(), new_type));
        }
        ctx.echo(|s| s.entries.record(outcome.local_id.clone(), is_clean));
        ctx.id_resolver.record(&rec.id, &outcome.local_id);
        Ok(Some(outcome))
    }

    async fn update_feed_poll_telemetry_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        telemetry: &PollTelemetrySnapshot,
    ) -> Result<()> {
        sqlx::query(
            "UPDATE feed_sources
             SET last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = ?,
                 last_error_by = ?,
                 consecutive_failures = ?
             WHERE collection_id = ?",
        )
        .bind(telemetry.last_polled_at)
        .bind(telemetry.last_polled_by.as_deref())
        .bind(telemetry.last_error.as_deref())
        .bind(telemetry.last_error_by.as_deref())
        .bind(telemetry.consecutive_failures)
        .bind(collection_id)
        .execute(conn)
        .await?;
        Ok(())
    }

    async fn can_apply_synced_feed_url_change_in_tx(
        tx: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        incoming_url: &str,
    ) -> Result<bool> {
        let incoming_nat_key = feed_natural_key(incoming_url);
        if FeedRepo::has_conflicting_feed_url_owner_in_tx(
            tx,
            &existing.collection_id,
            incoming_url,
            &incoming_nat_key,
        )
        .await?
        {
            tracing::warn!(
                collection_id = %existing.collection_id,
                incoming_url = %incoming_url,
                "Skipping synced feed_url update due to conflict with another subscribed feed"
            );
            return Ok(false);
        }
        Ok(true)
    }

    async fn maybe_mint_title_heal_hlc_in_tx(
        tx: &mut WriteTx<'_>,
        existing: &ExistingFeedRow,
        fields: &NormalizedFeedFields<'_>,
        needs_heal: bool,
        now: UtcDateTime,
    ) -> Result<Option<String>> {
        if !needs_heal {
            return Ok(None);
        }
        let now_ms = now.timestamp_millis();
        tx.witness_hlc(&existing.hlc, now_ms).await?;
        tx.witness_hlc(&fields.fs_hlc, now_ms).await?;
        tx.witness_hlc(&fields.entry_hlc, now_ms).await?;
        Ok(Some(tx.next_hlc_at(now_ms).await?))
    }

    async fn update_existing_feed_in_tx(
        tx: &mut WriteTx<'_>,
        existing: ExistingFeedRow,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        now: UtcDateTime,
        since_seq: i64,
    ) -> Result<FeedMergeOutcome> {
        let config_newer = lww_incoming_wins(&fields.fs_hlc, &existing.hlc);
        let url_change = if config_newer && fields.feed_url != existing.feed_url {
            if Self::can_apply_synced_feed_url_change_in_tx(tx.conn(), &existing, fields.feed_url)
                .await?
            {
                FeedUrlChangeDisposition::Apply
            } else {
                FeedUrlChangeDisposition::DeferredCollision
            }
        } else {
            FeedUrlChangeDisposition::Unchanged
        };
        let plan =
            resolve_existing_feed_merge(&existing, fs, fields, config_newer, url_change, now);

        if !plan.has_non_telemetry_changes(&existing) {
            if plan.telemetry_changed_for_effective_url {
                Self::update_feed_poll_telemetry_in_tx(
                    tx.conn(),
                    &existing.collection_id,
                    &plan.merged_telemetry,
                )
                .await?;
            }
            return Ok(FeedMergeOutcome {
                local_id: existing.collection_id,
                effective_url: existing.feed_url,
                url_changed: false,
                deferred_url_collision: false,
                is_clean_echo: false,
                reclassify_items_to: None,
            });
        }

        let incoming_podcast_settings = fs.sanitized_podcast_settings();
        // Advance HLC when healing/guarding a placeholder title out-of-LWW-order so every peer
        // (including legacy peers holding the poisoned URL at `existing.hlc` or `fields.fs_hlc`)
        // converges to the healed title. Do not advance on a deferred URL collision.
        let needs_rewrite_hlc_bump =
            fields.feed_url_rewritten && config_newer && !plan.deferred_url_collision();
        let minted_hlc = Self::maybe_mint_title_heal_hlc_in_tx(
            tx,
            &existing,
            fields,
            plan.title_outcome.needs_heal_hlc_bump || needs_rewrite_hlc_bump,
            now,
        )
        .await?;
        let fallback_hlc = if config_newer && !plan.deferred_url_collision() {
            fields.fs_hlc.as_str()
        } else {
            existing.hlc.as_str()
        };
        let target_hlc = minted_hlc.as_deref().unwrap_or(fallback_hlc);
        Self::persist_existing_feed_source_in_tx(
            tx.conn(),
            &existing,
            fs,
            fields,
            &plan,
            &incoming_podcast_settings,
            target_hlc,
        )
        .await?;

        Self::sync_existing_feed_identifiers_in_tx(tx.conn(), &existing, &plan).await?;

        let final_entry_hlc =
            plan.resolve_final_entry_hlc(&existing, fields, target_hlc, minted_hlc.is_some());
        Self::persist_existing_feed_entry_in_tx(
            tx.conn(),
            &existing,
            fields,
            &plan,
            now,
            final_entry_hlc,
        )
        .await?;

        let reclassify_items_to = matches!(
            (existing.source_type, plan.merged_type),
            (FeedType::Rss, FeedType::Podcast) | (FeedType::Podcast, FeedType::Rss)
        )
        .then_some(plan.merged_type);

        let is_clean_echo = minted_hlc.is_none()
            && final_entry_hlc == fields.entry_hlc
            && target_hlc == fields.fs_hlc
            && plan.is_clean_echo(
                &existing,
                fs,
                fields,
                &incoming_podcast_settings,
                now,
                since_seq,
            );
        let effective_url = plan.target_feed_url.to_owned();
        let url_changed = plan.apply_url_change();
        let deferred_url_collision = plan.deferred_url_collision();
        Ok(FeedMergeOutcome {
            local_id: existing.collection_id,
            effective_url,
            url_changed,
            deferred_url_collision,
            is_clean_echo,
            reclassify_items_to,
        })
    }

    async fn persist_existing_feed_source_in_tx(
        conn: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        plan: &ResolvedExistingFeedMerge<'_>,
        incoming_podcast_settings: &crate::domain::PodcastFeedSettings,
        target_hlc: &str,
    ) -> Result<()> {
        let config_newer = plan.config_newer;
        let target_active = if config_newer { fs.is_active } else { existing.is_active };
        let target_include_shorts =
            if config_newer { fs.include_shorts } else { existing.include_shorts };
        let target_fetch_full_content = plan.merged_type == FeedType::Rss
            && if config_newer { fs.fetch_full_content } else { existing.fetch_full_content };
        let target_show_in_inbox = if config_newer {
            fs.show_in_inbox.unwrap_or(existing.show_in_inbox)
        } else {
            existing.show_in_inbox
        };
        let apply_podcast_settings = config_newer && fs.has_podcast_settings();
        let apply_volume_boost = config_newer && fs.has_volume_boost();
        sqlx::query(
            "UPDATE feed_sources
             SET feed_url = ?,
                 source_type = ?,
                 feed_title = ?,
                 site_url = ?,
                 language = CASE WHEN ? THEN COALESCE(?, language) ELSE COALESCE(language, ?) END,
                 poll_interval = CASE WHEN ? THEN ? ELSE poll_interval END,
                 is_active = ?,
                 include_shorts = ?,
                 fetch_full_content = ?,
                 show_in_inbox = ?,
                 auto_download_episodes = CASE WHEN ? THEN ? ELSE auto_download_episodes END,
                 custom_playback_speed = CASE WHEN ? THEN ? ELSE custom_playback_speed END,
                 skip_intro_secs = CASE WHEN ? THEN ? ELSE skip_intro_secs END,
                 skip_ending_secs = CASE WHEN ? THEN ? ELSE skip_ending_secs END,
                 skip_silence = CASE WHEN ? THEN ? ELSE skip_silence END,
                 volume_boost = CASE WHEN ? THEN ? ELSE volume_boost END,
                 new_episodes_action = CASE WHEN ? THEN ? ELSE new_episodes_action END,
                 include_filter = CASE WHEN ? THEN ? ELSE include_filter END,
                 exclude_filter = CASE WHEN ? THEN ? ELSE exclude_filter END,
                 min_duration_secs = CASE WHEN ? THEN ? ELSE min_duration_secs END,
                 last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = ?,
                 last_error_by = ?,
                 consecutive_failures = ?,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(plan.target_feed_url)
        .bind(plan.merged_type)
        .bind(plan.title_outcome.feed_title.as_deref())
        .bind(plan.target_site_url)
        .bind(config_newer)
        .bind(fields.clean_lang)
        .bind(fields.clean_lang)
        .bind(config_newer)
        .bind(fields.interval)
        .bind(target_active)
        .bind(target_include_shorts)
        .bind(target_fetch_full_content)
        .bind(target_show_in_inbox)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.auto_download_episodes)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.custom_playback_speed)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.skip_intro_secs)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.skip_ending_secs)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.skip_silence)
        .bind(apply_volume_boost)
        .bind(incoming_podcast_settings.volume_boost)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.new_episodes_action)
        .bind(apply_podcast_settings)
        .bind(&incoming_podcast_settings.include_filter)
        .bind(apply_podcast_settings)
        .bind(&incoming_podcast_settings.exclude_filter)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.min_duration_secs)
        .bind(plan.merged_telemetry.last_polled_at)
        .bind(plan.merged_telemetry.last_polled_by.as_deref())
        .bind(plan.merged_telemetry.last_error.as_deref())
        .bind(plan.merged_telemetry.last_error_by.as_deref())
        .bind(plan.merged_telemetry.consecutive_failures)
        .bind(target_hlc)
        .bind(&existing.collection_id)
        .execute(&mut *conn)
        .await?;
        Ok(())
    }

    async fn sync_existing_feed_identifiers_in_tx(
        conn: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        plan: &ResolvedExistingFeedMerge<'_>,
    ) -> Result<()> {
        let yt_channel_id = plan.yt_channel_id.as_deref();
        if plan.apply_url_change() {
            let new_nat_key = feed_natural_key(plan.target_feed_url);
            entries_core::replace_entry_identifier_in_tx(
                conn,
                &existing.collection_id,
                "feed_url",
                &new_nat_key,
            )
            .await?;
            if let Some(cid) = yt_channel_id {
                entries_core::replace_entry_identifier_in_tx(
                    conn,
                    &existing.collection_id,
                    "youtube",
                    cid,
                )
                .await?;
            } else if plan.clear_yt_channel_fields() {
                sqlx::query(
                    "DELETE FROM entry_identifiers WHERE scheme = 'youtube' AND entry_id = ?",
                )
                .bind(&existing.collection_id)
                .execute(&mut *conn)
                .await?;
            }
            SyncRepo::copy_item_tombstones_for_feed_url_change(
                conn,
                &existing.feed_url,
                plan.target_feed_url,
            )
            .await?;
            if !is_syncable_public_url(&existing.feed_url)
                && is_syncable_public_url(plan.target_feed_url)
            {
                FeedRepo::bump_feed_member_sync_and_content_seq_in_tx(
                    conn,
                    &existing.collection_id,
                )
                .await?;
            }
        } else if let Some(cid) = yt_channel_id {
            entries_core::upsert_entry_identifier_in_tx(
                conn,
                &existing.collection_id,
                "youtube",
                cid,
            )
            .await?;
        }
        Ok(())
    }

    async fn persist_existing_feed_entry_in_tx(
        conn: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        fields: &NormalizedFeedFields<'_>,
        plan: &ResolvedExistingFeedMerge<'_>,
        now: UtcDateTime,
        final_entry_hlc: &str,
    ) -> Result<()> {
        let collection_id = existing.collection_id.as_str();
        let clear_yt_channel_fields = plan.clear_yt_channel_fields();
        let yt_channel_url = plan
            .yt_channel_id
            .as_deref()
            .map(|cid| format!("https://www.youtube.com/channel/{cid}"));
        let yt_url_match_key =
            yt_channel_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key);
        sqlx::query(
            "UPDATE entries
             SET kind = ?,
                 title = ?,
                 url = CASE WHEN ? THEN NULL ELSE COALESCE(?, url) END,
                 url_match_key = CASE WHEN ? THEN NULL ELSE COALESCE(?, url_match_key) END,
                 summary = CASE WHEN ? THEN COALESCE(?, summary) ELSE COALESCE(summary, ?) END,
                 thumbnail_url = ?,
                 metadata_json = ?,
                 created_at = COALESCE(?, created_at),
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(plan.target_kind())
        .bind(plan.title_outcome.title.as_str())
        .bind(clear_yt_channel_fields)
        .bind(yt_channel_url.as_deref())
        .bind(clear_yt_channel_fields)
        .bind(yt_url_match_key.as_deref())
        .bind(plan.config_newer)
        .bind(fields.clean_desc)
        .bind(fields.clean_desc)
        .bind(plan.target_thumb)
        .bind(&plan.merged_metadata_json)
        .bind(plan.converged_created_at)
        .bind(now)
        .bind(final_entry_hlc)
        .bind(collection_id)
        .execute(&mut *conn)
        .await?;
        if plan.converged_created_at.is_some() {
            // `entries_sync_seq_au` does not watch `created_at`; advance `sync_seq` if no other
            // column triggered a bump so peers pull the converged earlier subscription timestamp.
            let current_seq: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
                .bind(collection_id)
                .fetch_one(&mut *conn)
                .await?;
            if current_seq == existing.entry_sync_seq {
                sqlx::query("UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1")
                    .execute(&mut *conn)
                    .await?;
                sqlx::query(
                    "UPDATE entries
                     SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
                     WHERE id = ?",
                )
                .bind(collection_id)
                .execute(&mut *conn)
                .await?;
            }
        }
        Ok(())
    }

    async fn insert_new_feed_in_tx(
        tx: &mut WriteTx<'_>,
        incoming_id: &str,
        rec_created_at: Option<UtcDateTime>,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        now: UtcDateTime,
        track_echo: bool,
    ) -> Result<FeedMergeOutcome> {
        let candidate_id =
            if uuid::Uuid::parse_str(incoming_id).is_ok() { incoming_id } else { &fields.det_id };
        let taken: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM feed_sources WHERE collection_id = ? LIMIT 1")
                .bind(candidate_id)
                .fetch_optional(tx.conn())
                .await?;
        let local_id = if taken.is_some() {
            uuid::Uuid::new_v4().to_string()
        } else {
            candidate_id.to_owned()
        };
        let existed_in_entries = track_echo
            && sqlx::query_scalar::<_, i64>("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                .bind(&local_id)
                .fetch_optional(tx.conn())
                .await?
                .is_some();
        let created_at = clamp_incoming_timestamp(rec_created_at.unwrap_or(now), now);
        let clamped_polled_at = clamp_incoming_timestamp_opt(fs.last_polled_at, now);
        let podcast_settings = fs.sanitized_podcast_settings();
        let effective_fetch_full_content = fs.source_type == FeedType::Rss && fs.fetch_full_content;
        let rewritten_hlc = if fields.feed_url_rewritten {
            let now_ms = now.timestamp_millis();
            tx.witness_hlc(&fields.fs_hlc, now_ms).await?;
            tx.witness_hlc(&fields.entry_hlc, now_ms).await?;
            Some(tx.next_hlc_at(now_ms).await?)
        } else {
            None
        };
        let insert_entry_hlc = rewritten_hlc.as_deref().unwrap_or(&fields.entry_hlc);
        let insert_feed_hlc = rewritten_hlc.as_deref().unwrap_or(&fields.fs_hlc);
        FeedRepo::insert_feed_in_tx(
            tx,
            &NewFeedRow {
                id: &local_id,
                feed_url: fields.feed_url,
                site_url: fields.clean_site_url,
                feed_type: fs.source_type,
                title: fields.clean_feed_title,
                description: fields.clean_desc,
                thumbnail_url: fields.clean_thumb,
                language: fields.clean_lang,
                poll_interval: fields.interval,
                is_active: fs.is_active,
                include_shorts: fs.include_shorts,
                fetch_full_content: effective_fetch_full_content,
                show_in_inbox: fs.show_in_inbox.unwrap_or(true),
                podcast_settings: podcast_settings.clone(),
                last_polled: clamped_polled_at,
                last_polled_by: fields.clean_polled_by,
                last_error: fields.clean_err,
                last_error_by: fields.clean_err_by,
                consecutive_failures: fields.clean_consecutive_failures,
                created_at,
                updated_at: now,
                entry_hlc: Some(insert_entry_hlc),
                feed_hlc: Some(insert_feed_hlc),
            },
        )
        .await?;
        let persisted_meta_json = if fields.metadata.is_some() {
            let merged_meta = merge_entry_metadata_json("{}", fields.metadata, true);
            if merged_meta != "{}" {
                sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
                    .bind(&merged_meta)
                    .bind(&local_id)
                    .execute(tx.conn())
                    .await?;
            }
            merged_meta
        } else {
            "{}".to_owned()
        };

        let persisted_entry_title = fields.clean_feed_title.unwrap_or(fields.feed_url);
        let is_clean_echo = !existed_in_entries
            && local_id == incoming_id
            && fields.raw_entry_title == persisted_entry_title
            && rec_created_at == Some(created_at)
            && effective_fetch_full_content == fs.fetch_full_content
            && fields.clean_feed_title == fs.feed_title.as_deref()
            && fields.clean_site_url == fs.site_url.as_deref()
            && fs.source_type != FeedType::Youtube
            && feed_echo_fields_match(fs, fields, &podcast_settings, &persisted_meta_json, now);
        Ok(FeedMergeOutcome {
            local_id,
            effective_url: fields.feed_url.to_owned(),
            url_changed: false,
            deferred_url_collision: false,
            is_clean_echo,
            reclassify_items_to: None,
        })
    }
}
