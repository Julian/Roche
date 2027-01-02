use std::{
    cmp::Ordering,
    collections::{HashMap, HashSet},
};

use crate::{
    UtcDateTime,
    boards::merge_discussions_json_arrays,
    document_meta::is_placeholder_entry_title,
    domain::{EntryKind, InboxState},
    feeds::{
        is_placeholder_feed_title, is_sync_placeholder_feed_title, is_url_placeholder_feed_title,
    },
    found_in::{
        ENTRY_FOUND_IN_META_KEY, merge_found_in_json_arrays, sanitize_entry_metadata_found_in,
    },
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_timestamp_opt, clamp_incoming_upper_timestamp,
        compare_hlc, max_hlc,
    },
    hrw::normalize_consecutive_failures,
    identity::{deterministic_auto_consumption_log_id, deterministic_consumption_log_id},
    identity_norm::{normalize_identifier_scheme, strip_album_edition_suffix},
};

/// Maximum number of `collection_generators` allowed in a single peer sync request.
pub const MAX_SYNC_GENERATORS: usize = 64;
/// Maximum number of `boards` allowed in a single peer sync request.
pub const MAX_SYNC_BOARDS: usize = 256;
/// Maximum number of `snapshot_items` per board allowed in a single peer sync request.
pub const MAX_SYNC_BOARD_SNAPSHOT_ITEMS: usize = 500;
/// Maximum inline `content_html` byte budget emitted per entry in peer sync payloads.
pub const MAX_SYNC_INLINE_HTML_BYTES: usize = 512_000;

/// Truncates `s` to at most `max_bytes` UTF-8 bytes without splitting a multi-byte character.
#[must_use]
pub fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes { s } else { &s[..s.floor_char_boundary(max_bytes)] }
}

/// Exact bitwise equality for optional `f64` values (used for CRDT float comparisons).
#[must_use]
pub const fn opt_f64_bits_eq(a: Option<f64>, b: Option<f64>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(x), Some(y)) => x.to_bits() == y.to_bits(),
        _ => false,
    }
}

/// Standard strict Last-Write-Wins (LWW) HLC comparison.
///
/// Returns `true` iff `incoming_hlc` strictly supersedes `existing_hlc`
/// (`incoming_hlc > existing_hlc`). Because HLCs embed a unique peer tie-breaker
/// (`<ms>-<counter>-<peer_id>`), equal HLCs represent the same logical event and are treated as
/// idempotent no-ops unless an entity defines an explicit equal-HLC join.
#[must_use]
pub fn lww_incoming_wins(incoming_hlc: &str, existing_hlc: &str) -> bool {
    compare_hlc(incoming_hlc, existing_hlc).is_gt()
}

/// Delete-biased tombstone dominance check: returns `true` when `tombstone_hlc` suppresses or
/// deletes a record carrying `record_hlc` (`record_hlc <= tombstone_hlc`).
///
/// Ties resolve in favor of deletion so concurrent or same-HLC replays never resurrect a deleted
/// entity.
#[must_use]
pub fn tombstone_beats_record(tombstone_hlc: &str, record_hlc: &str) -> bool {
    !lww_incoming_wins(record_hlc, tombstone_hlc)
}

/// Returns `true` when an incoming sync record carrying `incoming_hlc` should overwrite a local
/// row carrying `local_hlc` and dirty flag `local_dirty`.
///
/// Blank/absent `local_hlc` always yields `true`; dirty local rows require strict LWW superiority
/// (`incoming > local`), whereas clean local rows accept same-HLC server echoes (`incoming >= local`).
#[must_use]
pub fn should_incoming_win_hlc(
    incoming_hlc: &str,
    local_hlc: Option<&str>,
    local_dirty: bool,
) -> bool {
    let Some(local) = local_hlc.map(str::trim).filter(|s| !s.is_empty()) else {
        return true;
    };
    let cmp = compare_hlc(incoming_hlc, local);
    if local_dirty { cmp.is_gt() } else { cmp.is_ge() }
}

/// Pure value representation of an entry's reader/inbox state for CRDT merging.
#[derive(Debug, Clone, PartialEq)]
pub struct EntryStateSnapshot {
    pub inbox_state: InboxState,
    pub read_at: Option<UtcDateTime>,
    pub progress: f64,
    pub interaction_updated_at: Option<UtcDateTime>,
    pub hlc: String,
}

/// Clamps an incoming progress ratio into `[0.0, 1.0]`, replacing non-finite values with `0.0`.
#[must_use]
const fn clamp_progress(raw: f64) -> f64 {
    if raw.is_finite() { raw.clamp(0.0, 1.0) } else { 0.0 }
}

/// Normalizes and clamps a brand-new incoming `entry_state` snapshot when no local row exists.
///
/// Guarantees `progress` is in `[0.0, 1.0]`, `interaction_updated_at` is truncated to millisecond
/// precision, timestamps are drift-clamped, and `Dismissed` rows carry a populated `read_at`.
#[must_use]
pub fn normalize_incoming_entry_state(
    incoming: &EntryStateSnapshot,
    now: UtcDateTime,
) -> EntryStateSnapshot {
    let progress = clamp_progress(incoming.progress);
    let interaction_updated_at = clamp_incoming_timestamp_opt(incoming.interaction_updated_at, now)
        .map(UtcDateTime::trunc_millis);
    let clamped_read = clamp_incoming_timestamp_opt(incoming.read_at, now);
    let read_at = if incoming.inbox_state == InboxState::Dismissed {
        clamped_read.or(interaction_updated_at).or(Some(now))
    } else {
        clamped_read
    };
    EntryStateSnapshot {
        inbox_state: incoming.inbox_state,
        read_at,
        progress,
        interaction_updated_at,
        hlc: incoming.hlc.clone(),
    }
}

/// Pure CRDT LWW + equal-HLC join-semilattice merge for `entry_state`.
///
/// - When `incoming.hlc > existing.hlc`: incoming wins.
/// - When `incoming.hlc == existing.hlc`: monotonic join (`Dismissed > Unread > None`,
///   `max(read_at)`, `max(progress)`, `max(interaction_updated_at)`).
/// - When `incoming.hlc < existing.hlc`: existing wins.
/// - Guarantees `read_at` is populated whenever the resulting `inbox_state` is `Dismissed`.
#[must_use]
pub fn resolve_merged_entry_state(
    existing: &EntryStateSnapshot,
    incoming: &EntryStateSnapshot,
    now: UtcDateTime,
) -> EntryStateSnapshot {
    let ex_progress = clamp_progress(existing.progress);
    let inc_progress = clamp_progress(incoming.progress);
    let ex_inter = existing.interaction_updated_at.map(UtcDateTime::trunc_millis);
    let inc_inter = clamp_incoming_timestamp_opt(incoming.interaction_updated_at, now)
        .map(UtcDateTime::trunc_millis);
    let inc_read_at = clamp_incoming_timestamp_opt(incoming.read_at, now);

    let (inbox_state, raw_read_at, progress, interaction_updated_at, hlc) =
        match compare_hlc(incoming.hlc.as_str(), existing.hlc.as_str()) {
            Ordering::Greater => {
                (incoming.inbox_state, inc_read_at, inc_progress, inc_inter, incoming.hlc.clone())
            }
            Ordering::Equal => (
                join_inbox_state(existing.inbox_state, incoming.inbox_state),
                existing.read_at.max(inc_read_at),
                ex_progress.max(inc_progress),
                ex_inter.max(inc_inter),
                existing.hlc.clone(),
            ),
            Ordering::Less => (
                existing.inbox_state,
                existing.read_at,
                ex_progress,
                existing.interaction_updated_at,
                existing.hlc.clone(),
            ),
        };

    let read_at = if inbox_state == InboxState::Dismissed {
        raw_read_at.or(existing.read_at).or(inc_read_at).or(interaction_updated_at).or(Some(now))
    } else {
        raw_read_at
    };
    EntryStateSnapshot { inbox_state, read_at, progress, interaction_updated_at, hlc }
}

/// Monotonic join over `InboxState` (`Dismissed > Unread > None`).
#[must_use]
const fn join_inbox_state(a: InboxState, b: InboxState) -> InboxState {
    if matches!(a, InboxState::Dismissed) || matches!(b, InboxState::Dismissed) {
        InboxState::Dismissed
    } else if matches!(a, InboxState::Unread) || matches!(b, InboxState::Unread) {
        InboxState::Unread
    } else {
        InboxState::None
    }
}

/// Merges a duplicate entry's reader state into a canonical entry's reader state during duplicate
/// folding (`merged_into_id`).
#[must_use]
pub fn merge_entry_state_for_duplicate_fold(
    canonical: Option<&EntryStateSnapshot>,
    duplicate: &EntryStateSnapshot,
) -> (InboxState, Option<UtcDateTime>, f64, Option<UtcDateTime>) {
    let dup_progress = clamp_progress(duplicate.progress);
    let Some(canon) = canonical else {
        return (
            duplicate.inbox_state,
            duplicate.read_at,
            dup_progress,
            duplicate.interaction_updated_at,
        );
    };
    let inbox = join_inbox_state(canon.inbox_state, duplicate.inbox_state);
    let read_at = match (canon.read_at, duplicate.read_at) {
        (Some(a), Some(b)) => Some(a.min(b)),
        (Some(a), None) => Some(a),
        (None, Some(b)) => Some(b),
        (None, None) => None,
    };
    let progress = clamp_progress(canon.progress).max(dup_progress);
    let inter_ts = canon.interaction_updated_at.max(duplicate.interaction_updated_at);
    (inbox, read_at, progress, inter_ts)
}

/// Chooses the merged title between an existing entry row and an incoming sync record, replacing
/// URL-placeholder titles and preferring base album titles over edition-suffixed variants.
#[must_use]
fn compute_merged_entry_title(
    existing_title: &str,
    existing_url: Option<&str>,
    inc_url: Option<&str>,
    target_kind: EntryKind,
    final_title: &str,
    inc_newer: bool,
) -> String {
    let clean_inc = final_title.trim();
    if clean_inc.is_empty() {
        return existing_title.to_owned();
    }
    let clean_ex = existing_title.trim();
    if clean_ex.is_empty() {
        return clean_inc.to_owned();
    }
    let ex_is_url_placeholder = is_placeholder_entry_title(clean_ex, existing_url)
        || is_placeholder_entry_title(clean_ex, inc_url);
    let inc_is_url_placeholder = is_placeholder_entry_title(clean_inc, inc_url)
        || is_placeholder_entry_title(clean_inc, existing_url);
    if ex_is_url_placeholder && !inc_is_url_placeholder {
        return clean_inc.to_owned();
    }
    if inc_is_url_placeholder && !ex_is_url_placeholder {
        return existing_title.to_owned();
    }
    if target_kind == EntryKind::Album {
        let cur_stripped = strip_album_edition_suffix(clean_ex);
        let inc_stripped = strip_album_edition_suffix(clean_inc);
        let ex_has_suffix = clean_ex.len() > cur_stripped.len();
        let inc_has_suffix = clean_inc.len() > inc_stripped.len();
        if ex_has_suffix != inc_has_suffix
            && cur_stripped.to_lowercase() == inc_stripped.to_lowercase()
        {
            return if inc_has_suffix { existing_title.to_owned() } else { clean_inc.to_owned() };
        }
    }
    if inc_newer { clean_inc.to_owned() } else { existing_title.to_owned() }
}

/// Authority governing bibliographic field merges when explicit user edits (`edited_hlc`) exist.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum EditMergeAuthority {
    /// Incoming carries a strictly newer `edited_hlc` (or an `edited_hlc` where existing has none)
    /// and exercises full LWW authority over editable bibliographic fields.
    IncomingEdit,
    /// Existing carries an equal or newer `edited_hlc` and protects curated bibliographic fields.
    ExistingEdit,
    /// Neither side carries an `edited_hlc`; standard unedited CRDT heuristics apply.
    Unedited,
}

/// Resolves bibliographic [`EditMergeAuthority`] using canonical [`compare_hlc`] ordering.
///
/// Equal `edited_hlc` timestamps resolve to [`EditMergeAuthority::ExistingEdit`] so idempotent
/// re-syncs preserve curated fields and never revert to unedited heuristics.
#[must_use]
pub fn resolve_edit_merge_authority(
    existing_edited_hlc: Option<&str>,
    incoming_edited_hlc: Option<&str>,
) -> EditMergeAuthority {
    let ex = existing_edited_hlc.map(str::trim).filter(|s| !s.is_empty());
    let inc = incoming_edited_hlc.map(str::trim).filter(|s| !s.is_empty());
    match (ex, inc) {
        (Some(ex_e), Some(inc_e)) => {
            if compare_hlc(inc_e, ex_e).is_gt() {
                EditMergeAuthority::IncomingEdit
            } else {
                EditMergeAuthority::ExistingEdit
            }
        }
        (None, Some(_)) => EditMergeAuthority::IncomingEdit,
        (Some(_), None) => EditMergeAuthority::ExistingEdit,
        (None, None) => EditMergeAuthority::Unedited,
    }
}

/// Pure value representation of an entry's bibliographic fields for CRDT merging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EntryBibliographicSnapshot {
    pub kind: EntryKind,
    pub title: String,
    pub creators: Vec<String>,
    pub url: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
    pub edited_hlc: Option<String>,
    pub hlc: String,
}

/// Merged bibliographic entry fields and LWW authority flags produced by
/// [`resolve_merged_entry_fields`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MergedEntryFields {
    pub authority: EditMergeAuthority,
    pub kind: EntryKind,
    pub title: String,
    pub creators: Vec<String>,
    pub url: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
    pub edited_hlc: Option<String>,
    pub hlc: String,
    pub metadata_incoming_wins: bool,
    pub content_incoming_wins: bool,
}

fn clean_opt_string(raw: Option<&str>) -> Option<String> {
    raw.map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
}

fn clean_creators_list(creators: &[String]) -> Vec<String> {
    creators
        .iter()
        .map(String::as_str)
        .map(str::trim)
        .filter(|c| !c.is_empty())
        .map(str::to_owned)
        .collect()
}

fn merge_edited_hlc(existing: Option<&str>, incoming: Option<&str>) -> Option<String> {
    let ex = existing.map(str::trim).filter(|s| !s.is_empty());
    let inc = incoming.map(str::trim).filter(|s| !s.is_empty());
    match (ex, inc) {
        (Some(a), Some(b)) => Some(max_hlc(a, b).to_owned()),
        (Some(a), None) => Some(a.to_owned()),
        (None, Some(b)) => Some(b.to_owned()),
        (None, None) => None,
    }
}

struct ResolvedBibliographicParts {
    kind: EntryKind,
    title: String,
    creators: Vec<String>,
    url: Option<String>,
    published_at: Option<UtcDateTime>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
}

fn resolve_unedited_entry_fields(
    existing: &EntryBibliographicSnapshot,
    incoming: &EntryBibliographicSnapshot,
    clamped_published: Option<UtcDateTime>,
    inc_newer: bool,
) -> ResolvedBibliographicParts {
    let is_collection = existing.kind == EntryKind::Collection;
    let next_kind = if is_collection || incoming.kind == EntryKind::Collection {
        existing.kind
    } else if matches!(
        (existing.kind, incoming.kind),
        (EntryKind::Article, EntryKind::Book) | (EntryKind::Book, EntryKind::Article)
    ) {
        // Commutative monotone upgrade for extension-less EPUB auto-promotion: unedited `Book`
        // dominates unedited `Article` regardless of timestamp order so peers never split-brain.
        EntryKind::Book
    } else if inc_newer && existing.kind.is_reader_openable() && incoming.kind.is_reader_openable()
    {
        incoming.kind
    } else {
        existing.kind
    };

    let clean_inc_title = incoming.title.trim();
    let clean_ex_url = clean_opt_string(existing.url.as_deref());
    let clean_inc_url = clean_opt_string(incoming.url.as_deref());
    let next_title = if is_collection {
        if inc_newer && !clean_inc_title.is_empty() {
            clean_inc_title.to_owned()
        } else {
            existing.title.clone()
        }
    } else {
        compute_merged_entry_title(
            &existing.title,
            clean_ex_url.as_deref(),
            clean_inc_url.as_deref(),
            next_kind,
            clean_inc_title,
            inc_newer,
        )
    };

    let clean_ex_creators = clean_creators_list(&existing.creators);
    let clean_inc_creators = clean_creators_list(&incoming.creators);
    let next_creators =
        if (clean_ex_creators.is_empty() || inc_newer) && !clean_inc_creators.is_empty() {
            clean_inc_creators
        } else {
            clean_ex_creators
        };

    let next_url = if inc_newer && clean_inc_url.is_some() {
        clean_inc_url
    } else {
        clean_ex_url.or(clean_inc_url)
    };

    let next_published = existing.published_at.or(clamped_published);
    let next_year = if inc_newer && incoming.release_year.is_some() {
        incoming.release_year
    } else {
        existing.release_year.or(incoming.release_year)
    };

    let clean_inc_summary = clean_opt_string(incoming.summary.as_deref());
    let next_summary = if is_collection {
        let ex_nonblank =
            existing.summary.as_deref().filter(|s| !s.trim().is_empty()).map(str::to_owned);
        if inc_newer {
            clean_inc_summary.or(ex_nonblank)
        } else {
            ex_nonblank.or(clean_inc_summary)
        }
    } else {
        pick_richer_text(existing.summary.as_deref(), clean_inc_summary.as_deref())
            .map(str::to_owned)
    };

    let clean_ex_thumb = clean_opt_string(existing.thumbnail_url.as_deref());
    let clean_inc_thumb = clean_opt_string(incoming.thumbnail_url.as_deref());
    let next_thumb = match (clean_ex_thumb, clean_inc_thumb) {
        (Some(ex), Some(inc)) => {
            let ex_usable = crate::media_urls::is_usable_media_art_url(&ex);
            let inc_usable = crate::media_urls::is_usable_media_art_url(&inc);
            match (ex_usable, inc_usable) {
                (false, true) => Some(inc),
                (true, false) => Some(ex),
                _ => match compare_hlc(&incoming.hlc, &existing.hlc) {
                    Ordering::Greater => Some(inc),
                    Ordering::Less => Some(ex),
                    Ordering::Equal => Some(if inc > ex { inc } else { ex }),
                },
            }
        }
        (ex, inc) => ex.or(inc),
    };

    ResolvedBibliographicParts {
        kind: next_kind,
        title: next_title,
        creators: next_creators,
        url: next_url,
        published_at: next_published,
        release_year: next_year,
        summary: next_summary,
        thumbnail_url: next_thumb,
    }
}

/// Pure CRDT merge for entry bibliographic fields unifying explicit user-edit LWW
/// ([`EditMergeAuthority`]) with unedited placeholder/backfill/richer-text rules.
///
/// Pass `local_dirty = true` on server or dirty Android rows for strict `incoming > existing` LWW,
/// or `local_dirty = false` on clean Android rows to accept same-HLC server echoes.
#[must_use]
pub fn resolve_merged_entry_fields(
    existing: &EntryBibliographicSnapshot,
    incoming: &EntryBibliographicSnapshot,
    now: UtcDateTime,
    local_dirty: bool,
) -> MergedEntryFields {
    let inc_newer = should_incoming_win_hlc(&incoming.hlc, Some(&existing.hlc), local_dirty);
    let authority = resolve_edit_merge_authority(
        existing.edited_hlc.as_deref(),
        incoming.edited_hlc.as_deref(),
    );
    let clamped_published = incoming.published_at.map(|ts| clamp_incoming_upper_timestamp(ts, now));

    let parts = match authority {
        EditMergeAuthority::IncomingEdit => {
            let next_kind = if existing.kind != EntryKind::Collection
                && incoming.kind != EntryKind::Collection
            {
                incoming.kind
            } else {
                existing.kind
            };
            let clean_inc_title = incoming.title.trim();
            let next_title = if clean_inc_title.is_empty() {
                existing.title.clone()
            } else {
                clean_inc_title.to_owned()
            };
            let next_year =
                incoming.release_year.or_else(|| clamped_published.map(UtcDateTime::year));
            let next_thumb = clean_opt_string(incoming.thumbnail_url.as_deref())
                .or_else(|| clean_opt_string(existing.thumbnail_url.as_deref()));
            ResolvedBibliographicParts {
                kind: next_kind,
                title: next_title,
                creators: clean_creators_list(&incoming.creators),
                url: clean_opt_string(incoming.url.as_deref()),
                published_at: clamped_published,
                release_year: next_year,
                summary: clean_opt_string(incoming.summary.as_deref()),
                thumbnail_url: next_thumb,
            }
        }
        EditMergeAuthority::ExistingEdit => ResolvedBibliographicParts {
            kind: existing.kind,
            title: existing.title.clone(),
            creators: existing.creators.clone(),
            url: existing.url.clone(),
            published_at: existing.published_at,
            release_year: existing.release_year,
            summary: existing.summary.clone(),
            thumbnail_url: existing
                .thumbnail_url
                .clone()
                .filter(|s| !s.trim().is_empty())
                .or_else(|| clean_opt_string(incoming.thumbnail_url.as_deref())),
        },
        EditMergeAuthority::Unedited => {
            resolve_unedited_entry_fields(existing, incoming, clamped_published, inc_newer)
        }
    };

    let edited_hlc =
        merge_edited_hlc(existing.edited_hlc.as_deref(), incoming.edited_hlc.as_deref());
    let hlc = max_hlc(&existing.hlc, &incoming.hlc).to_owned();

    MergedEntryFields {
        authority,
        kind: parts.kind,
        title: parts.title,
        creators: parts.creators,
        url: parts.url,
        published_at: parts.published_at,
        release_year: parts.release_year,
        summary: parts.summary,
        thumbnail_url: parts.thumbnail_url,
        edited_hlc,
        hlc,
        metadata_incoming_wins: inc_newer,
        content_incoming_wins: inc_newer || authority == EditMergeAuthority::IncomingEdit,
    }
}

/// Pure value representation of feed or board poll telemetry for CRDT merging.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PollTelemetrySnapshot {
    pub last_polled_at: Option<UtcDateTime>,
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    pub last_error_by: Option<String>,
    pub consecutive_failures: i64,
}

impl PollTelemetrySnapshot {
    /// Trims optional strings, strips `last_error_by` when `last_error` is absent, and normalizes
    /// `consecutive_failures` via [`normalize_consecutive_failures`].
    #[must_use]
    pub fn normalized(&self) -> Self {
        let last_polled_by = clean_opt_string(self.last_polled_by.as_deref());
        let last_error = clean_opt_string(self.last_error.as_deref());
        let last_error_by =
            last_error.as_ref().and_then(|_| clean_opt_string(self.last_error_by.as_deref()));
        let consecutive_failures =
            normalize_consecutive_failures(last_error.as_deref(), self.consecutive_failures);
        Self {
            last_polled_at: self.last_polled_at,
            last_polled_by,
            last_error,
            last_error_by,
            consecutive_failures,
        }
    }
}

/// Pure CRDT merge for feed and board poll telemetry.
///
/// - Clamps incoming `last_polled_at` via [`clamp_incoming_timestamp`].
/// - On `url_changed`: resets stale telemetry (adopting clamped incoming telemetry only if
///   `incoming.last_polled_at` is present).
/// - Otherwise uses strict `incoming.last_polled_at > existing.last_polled_at` (or `Some` over
///   `None`); on equal or both-`None`, existing wins.
/// - On remote unarchive (`config_wins && unarchived`) when incoming is not a newer poll and
///   carries no error, clears stale `last_error`, `last_error_by`, and `consecutive_failures`
///   while preserving `last_polled_at` / `last_polled_by`.
#[must_use]
pub fn resolve_merged_poll_telemetry(
    existing: &PollTelemetrySnapshot,
    incoming: &PollTelemetrySnapshot,
    now: UtcDateTime,
    config_wins: bool,
    url_changed: bool,
    unarchived: bool,
) -> PollTelemetrySnapshot {
    let ex = existing.normalized();
    let mut inc = incoming.normalized();
    inc.last_polled_at = clamp_incoming_timestamp_opt(inc.last_polled_at, now);

    if url_changed {
        return if inc.last_polled_at.is_some() { inc } else { PollTelemetrySnapshot::default() };
    }

    let inc_poll_newer = match (inc.last_polled_at, ex.last_polled_at) {
        (Some(inc_ts), Some(ex_ts)) => inc_ts > ex_ts,
        (Some(_), None) => true,
        (None, _) => false,
    };

    if inc_poll_newer {
        return inc;
    }

    if config_wins && unarchived && inc.last_error.is_none() {
        return PollTelemetrySnapshot {
            last_polled_at: ex.last_polled_at,
            last_polled_by: ex.last_polled_by,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };
    }

    ex
}

/// Inputs for resolving a synced feed's title across the 3-tier placeholder rules.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FeedTitleMergeInput {
    pub existing_feed_title: Option<String>,
    pub existing_entry_title: Option<String>,
    pub existing_feed_url: String,
    pub incoming_feed_title: Option<String>,
    pub incoming_entry_title: Option<String>,
    pub incoming_feed_url: String,
    pub target_feed_url: String,
    pub config_wins: bool,
    pub url_changed: bool,
    pub deferred_url_collision: bool,
}

/// Outcome of [`resolve_merged_feed_source_title`].
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FeedTitleMergeOutcome {
    /// Merged `feed_sources.feed_title` (`None` when both sides only carry URL/sync placeholders).
    pub feed_title: Option<String>,
    /// Merged non-empty `entries.title` (`feed_title` or `target_feed_url` fallback).
    pub title: String,
    /// Whether the caller must mint a causal HLC bump so peers converge on a title healed or
    /// guarded out of LWW order.
    pub needs_heal_hlc_bump: bool,
}

/// Resolves a synced feed's title under the 3-tier placeholder rules:
/// 1. URL/channel-ID placeholders (`is_url_placeholder_feed_title`) are stripped before merging.
/// 2. Sync placeholders (`is_sync_placeholder_feed_title`, e.g. `youtube.com` on `YouTube` feeds)
///    yield to real titles regardless of LWW order.
/// 3. Hostname placeholders (`is_placeholder_feed_title`) yield to incoming titles when a feed
///    URL changes (`url_changed`).
#[must_use]
pub fn resolve_merged_feed_source_title(input: &FeedTitleMergeInput) -> FeedTitleMergeOutcome {
    let existing_clean_title = input.existing_feed_title.as_deref().map(str::trim).filter(|s| {
        !s.is_empty()
            && !is_url_placeholder_feed_title(s, &input.existing_feed_url)
            && !is_url_placeholder_feed_title(s, &input.target_feed_url)
    });
    let incoming_clean_title = input
        .incoming_feed_title
        .as_deref()
        .map(str::trim)
        .filter(|s| {
            !s.is_empty()
                && !is_url_placeholder_feed_title(s, &input.incoming_feed_url)
                && !is_url_placeholder_feed_title(s, &input.target_feed_url)
        })
        .or_else(|| {
            input.incoming_entry_title.as_deref().map(str::trim).filter(|s| {
                !s.is_empty()
                    && !is_url_placeholder_feed_title(s, &input.incoming_feed_url)
                    && !is_url_placeholder_feed_title(s, &input.target_feed_url)
            })
        });

    let existing_is_placeholder =
        is_sync_placeholder_feed_title(existing_clean_title, &input.existing_feed_url)
            || is_sync_placeholder_feed_title(existing_clean_title, &input.target_feed_url);
    let incoming_is_placeholder =
        is_sync_placeholder_feed_title(incoming_clean_title, &input.target_feed_url);

    let target_feed_title = if input.url_changed
        && is_placeholder_feed_title(existing_clean_title, &input.existing_feed_url)
    {
        incoming_clean_title
    } else {
        match (existing_clean_title, incoming_clean_title) {
            (Some(ex), Some(inc)) => {
                if existing_is_placeholder && !incoming_is_placeholder {
                    Some(inc)
                } else if !existing_is_placeholder && incoming_is_placeholder {
                    Some(ex)
                } else if input.config_wins {
                    Some(inc)
                } else {
                    Some(ex)
                }
            }
            (Some(ex), None) => {
                if input.config_wins && existing_is_placeholder {
                    None
                } else {
                    Some(ex)
                }
            }
            (None, Some(inc)) => Some(inc),
            (None, None) => None,
        }
    };

    let entry_title = target_feed_title.unwrap_or(input.target_feed_url.as_str());
    let entry_title_diverged =
        input.existing_entry_title.as_deref().is_some_and(|ex_entry| ex_entry != entry_title);
    let raw_incoming_feed_title =
        input.incoming_feed_title.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let title_healed_from_older = !input.config_wins
        && (target_feed_title != input.existing_feed_title.as_deref() || entry_title_diverged);
    let target_is_real_title = target_feed_title
        .is_some_and(|t| !is_sync_placeholder_feed_title(Some(t), &input.target_feed_url));
    let preserved_real_over_newer_placeholder = input.config_wins
        && target_is_real_title
        && (incoming_clean_title != target_feed_title
            || raw_incoming_feed_title
                .is_some_and(|r| is_sync_placeholder_feed_title(Some(r), &input.target_feed_url)));
    let needs_heal_hlc_bump = !input.deferred_url_collision
        && (title_healed_from_older || preserved_real_over_newer_placeholder);

    FeedTitleMergeOutcome {
        feed_title: target_feed_title.map(str::to_owned),
        title: entry_title.to_owned(),
        needs_heal_hlc_bump,
    }
}

/// Canonicalized consumption-log ID resolution for peer sync after `merged_into_id` redirection.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ResolvedConsumptionLogId {
    pub log_id: String,
    pub auto_log_id: String,
    pub is_auto_log: bool,
    pub tombstone_keys: Vec<String>,
}

/// Canonicalizes an incoming synced `consumption_log` ID against `resolved_entry_id`.
///
/// Rewrites `deterministic_auto_consumption_log_id(raw_entry_id)` to
/// `deterministic_auto_consumption_log_id(resolved_entry_id)` (for `consumed` logs) and rewrites
/// `deterministic_consumption_log_id(raw_entry_id, ts_ms, status)` to
/// `deterministic_consumption_log_id(resolved_entry_id, ts_ms, status)` when the entry was
/// redirected, returning deduplicated non-empty `tombstone_keys` covering both canonical and raw
/// IDs.
#[must_use]
pub fn resolve_incoming_consumption_log_id(
    raw_log_id: &str,
    raw_entry_id: &str,
    resolved_entry_id: &str,
    ts_ms: i64,
    status: &str,
) -> ResolvedConsumptionLogId {
    let trimmed_log = raw_log_id.trim();
    let trimmed_raw_entry = raw_entry_id.trim();
    let trimmed_resolved_entry = resolved_entry_id.trim();
    let norm_status = status.trim().to_ascii_lowercase();
    let auto_log_id = deterministic_auto_consumption_log_id(trimmed_resolved_entry);

    let is_auto_log = norm_status == "consumed"
        && !trimmed_log.is_empty()
        && (trimmed_log == auto_log_id
            || (!trimmed_raw_entry.is_empty()
                && trimmed_log == deterministic_auto_consumption_log_id(trimmed_raw_entry)));

    let log_id = if is_auto_log {
        auto_log_id.clone()
    } else if trimmed_log.is_empty()
        || (!trimmed_raw_entry.is_empty()
            && trimmed_raw_entry != trimmed_resolved_entry
            && trimmed_log
                == deterministic_consumption_log_id(trimmed_raw_entry, ts_ms, &norm_status))
    {
        deterministic_consumption_log_id(trimmed_resolved_entry, ts_ms, &norm_status)
    } else {
        trimmed_log.to_owned()
    };

    let mut tombstone_keys = Vec::with_capacity(2);
    if !log_id.is_empty() {
        tombstone_keys.push(log_id.clone());
    }
    if !trimmed_log.is_empty() && trimmed_log != log_id {
        tombstone_keys.push(trimmed_log.to_owned());
    }

    ResolvedConsumptionLogId { log_id, auto_log_id, is_auto_log, tombstone_keys }
}

/// Pure value representation of a `collection_generators` row for CRDT merging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GeneratorMergeSnapshot {
    pub enabled: bool,
    pub current_entry_id: Option<String>,
    pub drawn_at: Option<UtcDateTime>,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Outcome of [`resolve_winning_generator_state`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GeneratorMergeOutcome {
    pub state: GeneratorMergeSnapshot,
    pub incoming_won: bool,
    pub local_won_conflict: bool,
}

/// Resolves the winning generator state between an optional local row and an incoming peer row.
///
/// Compares HLCs with [`compare_hlc`], clamps incoming `drawn_at` and `updated_at` timestamps,
/// and applies a deterministic, commutative equal-HLC tie-break.
#[must_use]
pub fn resolve_winning_generator_state(
    existing: Option<&GeneratorMergeSnapshot>,
    incoming: &GeneratorMergeSnapshot,
    now: UtcDateTime,
) -> GeneratorMergeOutcome {
    let inc_entry = clean_opt_string(incoming.current_entry_id.as_deref());
    let inc_drawn = clamp_incoming_timestamp_opt(incoming.drawn_at, now);
    let inc_updated = clamp_incoming_timestamp(incoming.updated_at, now);

    let Some(ex) = existing else {
        return GeneratorMergeOutcome {
            state: GeneratorMergeSnapshot {
                enabled: incoming.enabled,
                current_entry_id: inc_entry,
                drawn_at: inc_drawn,
                updated_at: inc_updated,
                hlc: incoming.hlc.clone(),
            },
            incoming_won: true,
            local_won_conflict: false,
        };
    };

    let ex_entry = clean_opt_string(ex.current_entry_id.as_deref());
    match compare_hlc(&incoming.hlc, &ex.hlc) {
        Ordering::Greater => GeneratorMergeOutcome {
            state: GeneratorMergeSnapshot {
                enabled: incoming.enabled,
                current_entry_id: inc_entry,
                drawn_at: inc_drawn,
                updated_at: inc_updated,
                hlc: incoming.hlc.clone(),
            },
            incoming_won: true,
            local_won_conflict: false,
        },
        Ordering::Equal => {
            let next_enabled = ex.enabled || incoming.enabled;
            let (chosen_entry, chosen_drawn) = match (ex_entry.as_ref(), inc_entry.as_ref()) {
                (None, Some(inc_id)) => (Some(inc_id.clone()), inc_drawn.or(ex.drawn_at)),
                (Some(ex_id), None) => (Some(ex_id.clone()), ex.drawn_at.or(inc_drawn)),
                (Some(ex_id), Some(inc_id)) if inc_id != ex_id => {
                    if inc_id > ex_id {
                        (Some(inc_id.clone()), inc_drawn)
                    } else {
                        (Some(ex_id.clone()), ex.drawn_at)
                    }
                }
                (same, _) => (same.cloned(), ex.drawn_at.max(inc_drawn)),
            };
            let next_updated = ex.updated_at.max(inc_updated);
            let incoming_won = next_enabled != ex.enabled
                || chosen_entry != ex_entry
                || chosen_drawn != ex.drawn_at
                || next_updated != ex.updated_at;
            GeneratorMergeOutcome {
                state: GeneratorMergeSnapshot {
                    enabled: next_enabled,
                    current_entry_id: chosen_entry,
                    drawn_at: chosen_drawn,
                    updated_at: next_updated,
                    hlc: ex.hlc.clone(),
                },
                incoming_won,
                local_won_conflict: false,
            }
        }
        Ordering::Less => {
            let differs = incoming.enabled != ex.enabled || inc_entry != ex_entry;
            GeneratorMergeOutcome {
                state: GeneratorMergeSnapshot {
                    enabled: ex.enabled,
                    current_entry_id: ex_entry,
                    drawn_at: ex.drawn_at,
                    updated_at: ex.updated_at,
                    hlc: ex.hlc.clone(),
                },
                incoming_won: false,
                local_won_conflict: differs,
            }
        }
    }
}

/// Pure value representation of a `collection_entries` membership row for CRDT merging.
#[derive(Debug, Clone, PartialEq)]
pub struct CollectionEntryMergeSnapshot {
    pub position: Option<f64>,
    pub added_at: UtcDateTime,
    pub hlc: String,
}

/// Outcome of [`resolve_merged_collection_entry`].
#[derive(Debug, Clone, PartialEq)]
pub struct CollectionEntryMergeOutcome {
    pub state: CollectionEntryMergeSnapshot,
    pub changed: bool,
}

fn opt_f64_eq(a: Option<f64>, b: Option<f64>) -> bool {
    match (a, b) {
        (Some(x), Some(y)) => x.total_cmp(&y).is_eq(),
        (None, None) => true,
        _ => false,
    }
}

fn sanitize_position(pos: Option<f64>) -> Option<f64> {
    pos.filter(|p| p.is_finite()).map(|p| if p.total_cmp(&-0.0).is_eq() { 0.0 } else { p })
}

/// Pure CRDT LWW + equal-HLC `position` backfill merge for `collection_entries`.
///
/// - Filters non-finite `position` values (`NaN`, `±Inf`) to `None` and normalizes `-0.0` to `0.0`.
/// - Clamps incoming `added_at` via [`clamp_incoming_timestamp`].
/// - On `incoming.hlc > existing.hlc`: adopts incoming (`position` falls back to existing when
///   incoming `position` is `None`).
/// - On `incoming.hlc == existing.hlc`: backfills missing `position` (or takes the smaller finite
///   value commutatively on conflicting non-`None` positions) and takes `min(added_at)`.
/// - On `incoming.hlc < existing.hlc`: preserves existing unchanged (`changed = false`).
#[must_use]
pub fn resolve_merged_collection_entry(
    existing: Option<&CollectionEntryMergeSnapshot>,
    incoming: &CollectionEntryMergeSnapshot,
    now: UtcDateTime,
) -> CollectionEntryMergeOutcome {
    let inc_pos = sanitize_position(incoming.position);
    let inc_added = clamp_incoming_timestamp(incoming.added_at, now);

    let Some(ex) = existing else {
        return CollectionEntryMergeOutcome {
            state: CollectionEntryMergeSnapshot {
                position: inc_pos,
                added_at: inc_added,
                hlc: incoming.hlc.clone(),
            },
            changed: true,
        };
    };

    let ex_pos = sanitize_position(ex.position);
    match compare_hlc(&incoming.hlc, &ex.hlc) {
        Ordering::Greater => CollectionEntryMergeOutcome {
            state: CollectionEntryMergeSnapshot {
                position: inc_pos.or(ex_pos),
                added_at: inc_added,
                hlc: incoming.hlc.clone(),
            },
            changed: true,
        },
        Ordering::Equal => {
            let next_pos = match (ex_pos, inc_pos) {
                (None, Some(p)) => Some(p),
                (Some(a), Some(b)) if b.total_cmp(&a).is_lt() => Some(b),
                (prev, _) => prev,
            };
            let next_added = ex.added_at.min(inc_added);
            let changed = !opt_f64_eq(next_pos, ex_pos)
                || !opt_f64_eq(ex.position, ex_pos)
                || next_added != ex.added_at;
            CollectionEntryMergeOutcome {
                state: CollectionEntryMergeSnapshot {
                    position: next_pos,
                    added_at: next_added,
                    hlc: ex.hlc.clone(),
                },
                changed,
            }
        }
        Ordering::Less => CollectionEntryMergeOutcome {
            state: CollectionEntryMergeSnapshot {
                position: ex_pos,
                added_at: ex.added_at,
                hlc: ex.hlc.clone(),
            },
            changed: false,
        },
    }
}

fn resolve_redirect_chain<'a, S: std::hash::BuildHasher>(
    id: &'a str,
    redirects: &'a HashMap<String, String, S>,
) -> &'a str {
    let mut cur = id;
    for _ in 0..16 {
        let Some(next) =
            redirects.get(cur).map(String::as_str).map(str::trim).filter(|s| !s.is_empty())
        else {
            break;
        };
        if next == cur {
            break;
        }
        cur = next;
    }
    cur
}

/// Canonicalizes a comparison ordering with redirects and deduplication.
///
/// Unconditionally trims entry IDs, applies any `redirects` (following chains safely),
/// deduplicates entry IDs globally across tie groups preserving first appearance, and drops
/// emptied tie groups — even when `redirects` is empty.
#[must_use]
pub fn canonicalize_comparison_ordering<S: std::hash::BuildHasher>(
    ordering: &[Vec<String>],
    redirects: &HashMap<String, String, S>,
) -> Vec<Vec<String>> {
    let mut seen = HashSet::new();
    let mut out = Vec::with_capacity(ordering.len());
    for group in ordering {
        let mut new_group = Vec::with_capacity(group.len());
        for raw_id in group {
            let trimmed = raw_id.trim();
            if trimmed.is_empty() {
                continue;
            }
            let mapped = if redirects.is_empty() {
                trimmed
            } else {
                resolve_redirect_chain(trimmed, redirects)
            };
            if seen.insert(mapped.to_owned()) {
                new_group.push(mapped.to_owned());
            }
        }
        if !new_group.is_empty() {
            out.push(new_group);
        }
    }
    out
}

/// Metadata keys produced purely by feed/inbox ingestion or media playback (not catalog curation).
const INBOX_ONLY_METADATA_KEYS: [&str; 11] = [
    "chapters",
    "podcastindex_chapter_url",
    "podcastindex_transcript_url",
    "podcastindex_transcript_type",
    "enclosure_mime_type",
    "enclosure_file_size",
    "video_url",
    "played_duration_ms",
    "discussions",
    crate::fetch_error::ENTRY_FETCH_ERROR_META_KEY,
    ENTRY_FOUND_IN_META_KEY,
];

/// Returns `true` when `scheme` is a sync-reserved structural identifier scheme (`"slug"`,
/// `"tag"`, or `"feed_url"`).
#[must_use]
pub fn is_reserved_sync_ident_scheme(scheme: &str) -> bool {
    matches!(normalize_identifier_scheme(scheme).as_str(), "slug" | "tag" | "feed_url")
}

/// Returns `true` when `scheme` is an editable bibliographic document identifier scheme (`"doi"`,
/// `"isbn"`, `"arxiv"`, or `"url"`).
#[must_use]
pub fn is_editable_ident_scheme(scheme: &str) -> bool {
    matches!(normalize_identifier_scheme(scheme).as_str(), "doi" | "isbn" | "arxiv" | "url")
}

/// Returns `true` when an entry suppressed by an `item` tombstone is a pure reader/inbox record
/// (as opposed to a curated catalog work) and can be skipped outright.
///
/// Requires `kind.is_reader_openable()`, `release_year.is_none()`, every metadata key in
/// [`INBOX_ONLY_METADATA_KEYS`], and every normalized identifier scheme in
/// `{"url", "arxiv", "feed_guid"}`.
#[must_use]
pub fn is_pure_inbox_record<M, I>(
    kind: EntryKind,
    release_year: Option<i32>,
    metadata_keys: &[M],
    ident_schemes: &[I],
) -> bool
where
    M: AsRef<str>,
    I: AsRef<str>,
{
    kind.is_reader_openable()
        && release_year.is_none()
        && metadata_keys.iter().all(|k| INBOX_ONLY_METADATA_KEYS.contains(&k.as_ref().trim()))
        && ident_schemes.iter().all(|s| {
            matches!(
                normalize_identifier_scheme(s.as_ref()).as_str(),
                "url" | "arxiv" | "feed_guid"
            )
        })
}

/// Pure value representation of a board item's user interaction state for CRDT merging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BoardItemStateSnapshot {
    pub seen_at: Option<UtcDateTime>,
    pub dismissed_at: Option<UtcDateTime>,
    pub last_seen_in_snapshot_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Normalizes and drift-clamps a brand-new incoming `board_item_states` snapshot when no local
/// row exists.
#[must_use]
pub fn normalize_incoming_board_item_state(
    incoming: &BoardItemStateSnapshot,
    now: UtcDateTime,
) -> BoardItemStateSnapshot {
    BoardItemStateSnapshot {
        seen_at: clamp_incoming_timestamp_opt(incoming.seen_at, now),
        dismissed_at: clamp_incoming_timestamp_opt(incoming.dismissed_at, now),
        last_seen_in_snapshot_at: clamp_incoming_timestamp(incoming.last_seen_in_snapshot_at, now),
        updated_at: clamp_incoming_timestamp(incoming.updated_at, now),
        hlc: incoming.hlc.clone(),
    }
}

/// Pure CRDT LWW + equal-HLC commutative join for `board_item_states`.
///
/// - `last_seen_in_snapshot_at` is always monotonic `max(existing, clamped_incoming)`.
/// - When `incoming.hlc > existing.hlc`: incoming wins (`seen_at`, `dismissed_at`, `updated_at`,
///   `hlc`).
/// - When `incoming.hlc == existing.hlc`: commutative join (`max(seen_at)`, `max(dismissed_at)`,
///   `max(updated_at)`).
/// - When `incoming.hlc < existing.hlc`: existing wins (`seen_at`, `dismissed_at`, `updated_at`,
///   `hlc`).
#[must_use]
pub fn resolve_merged_board_item_state(
    existing: &BoardItemStateSnapshot,
    incoming: &BoardItemStateSnapshot,
    now: UtcDateTime,
) -> BoardItemStateSnapshot {
    let inc_seen = clamp_incoming_timestamp_opt(incoming.seen_at, now);
    let inc_dismissed = clamp_incoming_timestamp_opt(incoming.dismissed_at, now);
    let inc_last_seen = clamp_incoming_timestamp(incoming.last_seen_in_snapshot_at, now);
    let inc_updated = clamp_incoming_timestamp(incoming.updated_at, now);
    let last_seen_in_snapshot_at = existing.last_seen_in_snapshot_at.max(inc_last_seen);

    match compare_hlc(incoming.hlc.as_str(), existing.hlc.as_str()) {
        Ordering::Greater => BoardItemStateSnapshot {
            seen_at: inc_seen,
            dismissed_at: inc_dismissed,
            last_seen_in_snapshot_at,
            updated_at: inc_updated,
            hlc: incoming.hlc.clone(),
        },
        Ordering::Equal => BoardItemStateSnapshot {
            seen_at: existing.seen_at.max(inc_seen),
            dismissed_at: existing.dismissed_at.max(inc_dismissed),
            last_seen_in_snapshot_at,
            updated_at: existing.updated_at.max(inc_updated),
            hlc: existing.hlc.clone(),
        },
        Ordering::Less => BoardItemStateSnapshot {
            seen_at: existing.seen_at,
            dismissed_at: existing.dismissed_at,
            last_seen_in_snapshot_at,
            updated_at: existing.updated_at,
            hlc: existing.hlc.clone(),
        },
    }
}

/// Metadata key storing the HLC of the latest explicit user metadata edit on an entry.
///
/// Entries carrying a strictly newer `edited_hlc` exercise full LWW authority over editable
/// bibliographic fields (`kind`, `title`, `creators`, `url`, `published_at`, `release_year`,
/// `summary`, `thumbnail_url`, and document identifiers) during peer sync—allowing explicit
/// user edits to shorten or clear fields while preventing stale feed repolls or unedited peers
/// from clobbering user corrections.
const ENTRY_EDITED_HLC_META_KEY: &str = "edited_hlc";

/// Metadata key storing a grow-only sorted set of user-edited feed setting keys.
///
/// Tracks feed setting field names explicitly changed inside Roche so re-importing an
/// `AntennaPod` backup never overrides them, even when a setting was reset back to its default.
pub const ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY: &str = "user_edited_feed_settings";

pub const FEED_SETTING_AUTO_DOWNLOAD_EPISODES: &str = "auto_download_episodes";
pub const FEED_SETTING_CUSTOM_PLAYBACK_SPEED: &str = "custom_playback_speed";
pub const FEED_SETTING_EXCLUDE_FILTER: &str = "exclude_filter";
pub const FEED_SETTING_FEED_TITLE: &str = "feed_title";
pub const FEED_SETTING_FEED_TYPE: &str = "feed_type";
pub const FEED_SETTING_INCLUDE_FILTER: &str = "include_filter";
pub const FEED_SETTING_MIN_DURATION_SECS: &str = "min_duration_secs";
pub const FEED_SETTING_NEW_EPISODES_ACTION: &str = "new_episodes_action";
pub const FEED_SETTING_SKIP_ENDING_SECS: &str = "skip_ending_secs";
pub const FEED_SETTING_SKIP_INTRO_SECS: &str = "skip_intro_secs";
pub const FEED_SETTING_SKIP_SILENCE: &str = "skip_silence";
pub const FEED_SETTING_VOLUME_BOOST: &str = "volume_boost";

/// Canonical allowlist of feed setting field names tracked in
/// [`ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY`].
pub const ALLOWED_USER_EDITED_FEED_SETTINGS: [&str; 12] = [
    FEED_SETTING_AUTO_DOWNLOAD_EPISODES,
    FEED_SETTING_CUSTOM_PLAYBACK_SPEED,
    FEED_SETTING_EXCLUDE_FILTER,
    FEED_SETTING_FEED_TITLE,
    FEED_SETTING_FEED_TYPE,
    FEED_SETTING_INCLUDE_FILTER,
    FEED_SETTING_MIN_DURATION_SECS,
    FEED_SETTING_NEW_EPISODES_ACTION,
    FEED_SETTING_SKIP_ENDING_SECS,
    FEED_SETTING_SKIP_INTRO_SECS,
    FEED_SETTING_SKIP_SILENCE,
    FEED_SETTING_VOLUME_BOOST,
];

fn canonical_user_edited_feed_setting_key(raw: &str) -> Option<&'static str> {
    let trimmed = raw.trim();
    ALLOWED_USER_EDITED_FEED_SETTINGS.iter().copied().find(|&k| k == trimmed)
}

fn collect_canonical_user_edited_feed_settings(arr: &[serde_json::Value]) -> Vec<&'static str> {
    let mut out: Vec<&'static str> = arr
        .iter()
        .filter_map(serde_json::Value::as_str)
        .filter_map(canonical_user_edited_feed_setting_key)
        .collect();
    out.sort_unstable();
    out.dedup();
    out
}

fn merge_user_edited_feed_settings_arrays(
    existing: &[serde_json::Value],
    incoming: &[serde_json::Value],
) -> Vec<serde_json::Value> {
    let mut out = collect_canonical_user_edited_feed_settings(existing);
    out.extend(collect_canonical_user_edited_feed_settings(incoming));
    out.sort_unstable();
    out.dedup();
    out.into_iter().map(|s| serde_json::Value::String(s.to_owned())).collect()
}

fn sanitize_entry_metadata_user_edited_feed_settings(val: &mut serde_json::Value) {
    let Some(obj) = val.as_object_mut() else {
        return;
    };
    let Some(raw_val) = obj.get(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY) else {
        return;
    };
    let cleaned = raw_val.as_array().map_or_default(|arr| {
        collect_canonical_user_edited_feed_settings(arr)
            .into_iter()
            .map(|s| serde_json::Value::String(s.to_owned()))
            .collect::<Vec<_>>()
    });
    if cleaned.is_empty() {
        obj.remove(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY);
    } else {
        obj.insert(
            ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY.to_owned(),
            serde_json::Value::Array(cleaned),
        );
    }
}

/// Extracts the canonical, sorted, deduplicated list of user-edited feed setting keys from a
/// parsed JSON metadata value.
#[must_use]
pub fn extract_user_edited_feed_settings_from_value(
    meta: Option<&serde_json::Value>,
) -> Vec<String> {
    meta.and_then(serde_json::Value::as_object)
        .and_then(|obj| obj.get(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY))
        .and_then(serde_json::Value::as_array)
        .map_or_default(|arr| {
            collect_canonical_user_edited_feed_settings(arr)
                .into_iter()
                .map(str::to_owned)
                .collect()
        })
}

/// Extracts the canonical, sorted, deduplicated list of user-edited feed setting keys from a
/// serialized `entries.metadata_json` string.
#[must_use]
pub fn extract_user_edited_feed_settings(metadata_json: &str) -> Vec<String> {
    let Ok(val) = serde_json::from_str::<serde_json::Value>(metadata_json) else {
        return Vec::new();
    };
    extract_user_edited_feed_settings_from_value(Some(&val))
}

/// Stamps allowlisted feed setting keys monotonically into `entries.metadata_json`.
///
/// Returns `(next_metadata_json, changed)` where `changed` is `true` only when the canonical
/// key set actually grew or had to be normalized.
#[must_use]
pub fn stamp_user_edited_feed_settings_changed(
    metadata_json: &str,
    fields: &[&str],
) -> (String, bool) {
    let mut obj = serde_json::from_str::<serde_json::Value>(metadata_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let existing_keys: Vec<&'static str> = obj
        .get(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY)
        .and_then(serde_json::Value::as_array)
        .map_or_default(|arr| collect_canonical_user_edited_feed_settings(arr));
    let mut merged = existing_keys.clone();
    for raw in fields {
        if let Some(canon) = canonical_user_edited_feed_setting_key(raw) {
            merged.push(canon);
        }
    }
    merged.sort_unstable();
    merged.dedup();

    let raw_was_canonical = match obj.get(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY) {
        None => merged.is_empty(),
        Some(serde_json::Value::Array(arr)) => {
            arr.len() == existing_keys.len()
                && arr.iter().zip(existing_keys.iter()).all(|(v, &k)| v.as_str() == Some(k))
        }
        Some(_) => false,
    };
    if merged == existing_keys && raw_was_canonical {
        return (metadata_json.to_owned(), false);
    }
    if merged.is_empty() {
        obj.remove(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY);
    } else {
        obj.insert(
            ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY.to_owned(),
            serde_json::Value::Array(
                merged.into_iter().map(|s| serde_json::Value::String(s.to_owned())).collect(),
            ),
        );
    }
    (serde_json::Value::Object(obj).to_string(), true)
}

/// Stamps allowlisted feed setting keys monotonically into an `entries.metadata_json` string.
#[must_use]
pub fn stamp_user_edited_feed_settings(metadata_json: &str, fields: &[&str]) -> String {
    stamp_user_edited_feed_settings_changed(metadata_json, fields).0
}

/// Metadata JSON key storing the HLC-stamped EPUB reading position (`spine_index`,
/// `chapter_progress`, optional normalized `fragment`, and `updated_hlc`).
pub const ENTRY_EPUB_POSITION_META_KEY: &str = "epub_position";

const MAX_EPUB_POSITION_SPINE_INDEX: u32 = 2_000;
const MAX_EPUB_POSITION_HLC_BYTES: usize = 128;

/// Synced, CRDT-merged reading location inside an EPUB book.
///
/// Overall book progress (`0.0..=1.0`) continues to live on `entry_state.progress`, while this
/// structured bookmark tracks the exact spine chapter, intra-chapter scroll fraction, and optional
/// anchor fragment so multi-device reading resumes at the exact paragraph.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EpubReadingPosition {
    pub spine_index: u32,
    pub chapter_progress: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub fragment: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub updated_hlc: Option<String>,
}

impl EpubReadingPosition {
    /// Returns a validated, clamped copy of this reading position, or `None` if `spine_index` or
    /// `chapter_progress` is invalid.
    #[must_use]
    pub fn sanitized(&self) -> Option<Self> {
        if self.spine_index > MAX_EPUB_POSITION_SPINE_INDEX || !self.chapter_progress.is_finite() {
            return None;
        }
        let clamped = self.chapter_progress.clamp(0.0, 1.0);
        let chapter_progress = if clamped == 0.0 { 0.0 } else { clamped };
        let fragment =
            self.fragment.as_deref().map(str::trim).filter(|s| !s.is_empty()).and_then(|raw| {
                let bare = raw.strip_prefix('#').unwrap_or(raw);
                crate::html::policy::normalize_prose_id(bare).map(std::borrow::Cow::into_owned)
            });
        let updated_hlc = self
            .updated_hlc
            .as_deref()
            .map(str::trim)
            .filter(|s| {
                !s.is_empty()
                    && s.len() <= MAX_EPUB_POSITION_HLC_BYTES
                    && !crate::url_guard::has_ascii_control_byte(s)
            })
            .and_then(crate::hlc::HlcTimestamp::parse)
            .map(|ts| ts.encode());
        Some(Self { spine_index: self.spine_index, chapter_progress, fragment, updated_hlc })
    }
}

/// Drift-clamps incoming `metadata_json.epub_position.updated_hlc` to `now + MAX_CLOCK_DRIFT_MS`.
///
/// Synthesizes from `fallback_hlc` when omitted or invalid, preventing a future-skewed or rogue
/// peer from freezing local EPUB reading progress.
#[must_use]
pub fn clamp_entry_metadata_epub_position_hlc<'a>(
    meta: Option<&'a serde_json::Value>,
    fallback_hlc: &str,
    now: UtcDateTime,
    peer_id: &str,
) -> Option<std::borrow::Cow<'a, serde_json::Value>> {
    let root = meta?;
    let Some(raw_pos) = root.as_object().and_then(|obj| obj.get(ENTRY_EPUB_POSITION_META_KEY))
    else {
        return Some(std::borrow::Cow::Borrowed(root));
    };
    let mut cloned = root.clone();
    let Some(obj) = cloned.as_object_mut() else {
        return Some(std::borrow::Cow::Borrowed(root));
    };
    let Some(mut pos) = serde_json::from_value::<EpubReadingPosition>(raw_pos.clone())
        .ok()
        .and_then(|p| p.sanitized())
    else {
        obj.remove(ENTRY_EPUB_POSITION_META_KEY);
        return Some(std::borrow::Cow::Owned(cloned));
    };
    let raw_hlc = pos.updated_hlc.as_deref().unwrap_or(fallback_hlc);
    let clamped_hlc = crate::hlc::resolve_or_synthesize_hlc(raw_hlc, None, now, peer_id);
    if pos.updated_hlc.as_deref() == Some(clamped_hlc.as_str()) {
        return Some(std::borrow::Cow::Borrowed(root));
    }
    pos.updated_hlc = Some(clamped_hlc);
    if let Ok(val) = serde_json::to_value(pos) {
        obj.insert(ENTRY_EPUB_POSITION_META_KEY.to_owned(), val);
    }
    Some(std::borrow::Cow::Owned(cloned))
}

/// Drift-clamps incoming `metadata_json.epub_position.updated_hlc` in a serialized JSON string.
///
/// Returns `None` when `metadata_json` is not valid JSON or has no root object; otherwise returns
/// the serialized JSON object with `epub_position.updated_hlc` clamped to `now + MAX_CLOCK_DRIFT_MS`
/// (and removes malformed `epub_position` objects).
#[must_use]
pub fn clamp_entry_metadata_epub_position_hlc_str(
    metadata_json: &str,
    fallback_hlc: &str,
    now: UtcDateTime,
    peer_id: &str,
) -> Option<String> {
    let parsed = serde_json::from_str::<serde_json::Value>(metadata_json).ok()?;
    let clamped =
        clamp_entry_metadata_epub_position_hlc(Some(&parsed), fallback_hlc, now, peer_id)?;
    Some(clamped.into_owned().to_string())
}

fn compare_epub_positions(a: &EpubReadingPosition, b: &EpubReadingPosition) -> std::cmp::Ordering {
    match (a.updated_hlc.as_deref(), b.updated_hlc.as_deref()) {
        (Some(ha), Some(hb)) => compare_hlc(ha, hb),
        (Some(_), None) => std::cmp::Ordering::Greater,
        (None, Some(_)) => std::cmp::Ordering::Less,
        (None, None) => std::cmp::Ordering::Equal,
    }
    .then_with(|| a.spine_index.cmp(&b.spine_index))
    .then_with(|| a.chapter_progress.total_cmp(&b.chapter_progress))
    .then_with(|| a.fragment.cmp(&b.fragment))
}

/// Extracts and validates an [`EpubReadingPosition`] from a parsed `entries.metadata_json` value.
#[must_use]
pub fn extract_epub_position_from_value(
    meta: Option<&serde_json::Value>,
) -> Option<EpubReadingPosition> {
    let raw = meta
        .and_then(serde_json::Value::as_object)
        .and_then(|obj| obj.get(ENTRY_EPUB_POSITION_META_KEY))?;
    serde_json::from_value::<EpubReadingPosition>(raw.clone()).ok()?.sanitized()
}

/// Extracts and validates an [`EpubReadingPosition`] from a serialized `entries.metadata_json`
/// string.
#[must_use]
pub fn extract_epub_position(metadata_json: &str) -> Option<EpubReadingPosition> {
    let parsed = serde_json::from_str::<serde_json::Value>(metadata_json).ok()?;
    extract_epub_position_from_value(Some(&parsed))
}

/// Writes a validated [`EpubReadingPosition`] into `entries.metadata_json` without HLC regression.
///
/// Returns `None` when the position is invalid, rejected by HLC ordering, or already matches the
/// stored `(spine_index, chapter_progress, fragment)` so no-op saves do not churn `sync_seq`.
#[must_use]
pub fn write_epub_position_into_metadata_json(
    metadata_json: &str,
    pos: &EpubReadingPosition,
    hlc: &str,
) -> Option<String> {
    let mut candidate = pos.sanitized()?;
    let trimmed_hlc = hlc.trim();
    if let Some(parsed) = crate::hlc::HlcTimestamp::parse(trimmed_hlc) {
        candidate.updated_hlc = Some(parsed.encode());
    }
    let mut obj = serde_json::from_str::<serde_json::Value>(metadata_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    if let Some(cur) = obj
        .get(ENTRY_EPUB_POSITION_META_KEY)
        .and_then(|v| serde_json::from_value::<EpubReadingPosition>(v.clone()).ok())
        .and_then(|p| p.sanitized())
    {
        if !compare_epub_positions(&candidate, &cur).is_ge() {
            return None;
        }
        if cur.updated_hlc.is_some()
            && cur.spine_index == candidate.spine_index
            && cur.chapter_progress.to_bits() == candidate.chapter_progress.to_bits()
            && cur.fragment == candidate.fragment
        {
            return None;
        }
    }
    let val = serde_json::to_value(&candidate).ok()?;
    obj.insert(ENTRY_EPUB_POSITION_META_KEY.to_owned(), val);
    Some(serde_json::Value::Object(obj).to_string())
}

fn sanitize_entry_metadata_epub_position(meta: &mut serde_json::Value) {
    let Some(obj) = meta.as_object_mut() else {
        return;
    };
    let Some(raw) = obj.get(ENTRY_EPUB_POSITION_META_KEY) else {
        return;
    };
    let sanitized = serde_json::from_value::<EpubReadingPosition>(raw.clone())
        .ok()
        .and_then(|p| p.sanitized())
        .and_then(|p| serde_json::to_value(p).ok());
    if let Some(clean) = sanitized {
        obj.insert(ENTRY_EPUB_POSITION_META_KEY.to_owned(), clean);
    } else {
        obj.remove(ENTRY_EPUB_POSITION_META_KEY);
    }
}

/// Extracts a non-empty `edited_hlc` marker from a parsed JSON metadata value.
#[must_use]
pub fn extract_entry_edited_hlc_from_value(meta: Option<&serde_json::Value>) -> Option<&str> {
    meta.and_then(serde_json::Value::as_object)
        .and_then(|obj| obj.get(ENTRY_EDITED_HLC_META_KEY))
        .and_then(serde_json::Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

/// Extracts a non-empty `edited_hlc` marker from a serialized `entries.metadata_json` string.
#[must_use]
pub fn extract_entry_edited_hlc(metadata_json: &str) -> Option<String> {
    let val = serde_json::from_str::<serde_json::Value>(metadata_json).ok()?;
    extract_entry_edited_hlc_from_value(Some(&val)).map(str::to_owned)
}

/// Returns `true` when `metadata_json` carries an explicit user-edit HLC marker.
#[must_use]
pub fn is_entry_user_edited(metadata_json: &str) -> bool {
    extract_entry_edited_hlc(metadata_json).is_some()
}

/// Stamps `edited_hlc` monotonically into an `entries.metadata_json` object string
/// (preserving existing keys and never regressing a newer `edited_hlc`).
#[must_use]
pub fn stamp_entry_edited_hlc(metadata_json: &str, hlc: &str) -> String {
    let mut obj = serde_json::from_str::<serde_json::Value>(metadata_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let trimmed = hlc.trim();
    if !trimmed.is_empty() {
        let prev = obj
            .get(ENTRY_EDITED_HLC_META_KEY)
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty());
        if prev.is_none_or(|p| compare_hlc(trimmed, p).is_gt()) {
            obj.insert(
                ENTRY_EDITED_HLC_META_KEY.to_owned(),
                serde_json::Value::String(trimmed.to_owned()),
            );
        }
    }
    serde_json::Value::Object(obj).to_string()
}

/// Merges the `"epub_position"` JSON value using total HLC ordering with deterministic
/// tie-breaking so concurrent reading updates across devices are commutative and idempotent.
fn merge_epub_position_field(
    cur_obj: &mut serde_json::Map<String, serde_json::Value>,
    incoming: &serde_json::Value,
) {
    let inc_pos = serde_json::from_value::<EpubReadingPosition>(incoming.clone())
        .ok()
        .and_then(|p| p.sanitized());
    let cur_pos = cur_obj
        .get(ENTRY_EPUB_POSITION_META_KEY)
        .and_then(|val| serde_json::from_value::<EpubReadingPosition>(val.clone()).ok())
        .and_then(|p| p.sanitized());
    let winner = match (cur_pos, inc_pos) {
        (Some(cur), Some(inc)) => {
            if compare_epub_positions(&inc, &cur).is_gt() {
                Some(inc)
            } else {
                Some(cur)
            }
        }
        (None, Some(inc)) => Some(inc),
        (Some(cur), None) => Some(cur),
        (None, None) => None,
    };
    match winner.and_then(|w| serde_json::to_value(w).ok()) {
        Some(val) => {
            cur_obj.insert(ENTRY_EPUB_POSITION_META_KEY.to_owned(), val);
        }
        None => {
            cur_obj.remove(ENTRY_EPUB_POSITION_META_KEY);
        }
    }
}

/// Merges incoming JSON metadata object keys into `existing_json`, overwriting existing keys only
/// when `inc_newer` is true and backfilling missing keys regardless.
///
/// The `"discussions"` array performs a grow-only deduplicated set-union by canonicalized `url`
/// regardless of `inc_newer`, preserving existing order and enriching blank fields from incoming.
/// The `"found_in"` array performs a grow-only commutative, bounded set-union across `entry_id`
/// and canonicalized `url` regardless of `inc_newer`.
/// The `"edited_hlc"` marker always takes the lexicographical maximum regardless of `inc_newer`.
/// The `"epub_position"` object performs HLC-ordered LWW merge with deterministic tie-breaking.
#[must_use]
pub fn merge_entry_metadata_json(
    existing_json: &str,
    incoming_meta: Option<&serde_json::Value>,
    inc_newer: bool,
) -> String {
    if let Some(serde_json::Value::Object(inc_map)) = incoming_meta
        && !inc_map.is_empty()
    {
        let mut cur_obj = serde_json::from_str::<serde_json::Value>(existing_json)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let mut saw_found_in = false;
        let mut saw_user_edited_feed_settings = false;
        for (k, v) in inc_map {
            if k == ENTRY_EDITED_HLC_META_KEY {
                let inc_val = v.as_str().map(str::trim).filter(|s| !s.is_empty());
                let cur_val = cur_obj
                    .get(ENTRY_EDITED_HLC_META_KEY)
                    .and_then(serde_json::Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                if let Some(inc_s) = inc_val
                    && cur_val.is_none_or(|cur_s| compare_hlc(inc_s, cur_s).is_gt())
                {
                    cur_obj.insert(k.clone(), serde_json::Value::String(inc_s.to_owned()));
                }
                continue;
            }
            if k == ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY {
                saw_user_edited_feed_settings = true;
                let ex_arr = cur_obj
                    .get(k)
                    .and_then(serde_json::Value::as_array)
                    .map_or(&[][..], Vec::as_slice);
                let inc_arr = v.as_array().map_or(&[][..], Vec::as_slice);
                let union = merge_user_edited_feed_settings_arrays(ex_arr, inc_arr);
                if union.is_empty() {
                    cur_obj.remove(k);
                } else {
                    cur_obj.insert(k.clone(), serde_json::Value::Array(union));
                }
                continue;
            }
            if k == "discussions"
                && let serde_json::Value::Array(inc_arr) = v
            {
                let ex_arr = cur_obj
                    .get("discussions")
                    .and_then(serde_json::Value::as_array)
                    .map_or(&[][..], Vec::as_slice);
                let union = merge_discussions_json_arrays(ex_arr, inc_arr);
                if !union.is_empty() || !cur_obj.contains_key(k) {
                    cur_obj.insert(k.clone(), serde_json::Value::Array(union));
                }
                continue;
            }
            if k == ENTRY_FOUND_IN_META_KEY {
                saw_found_in = true;
                let ex_arr = cur_obj
                    .get(k)
                    .and_then(serde_json::Value::as_array)
                    .map_or(&[][..], Vec::as_slice);
                let inc_arr = v.as_array().map_or(&[][..], Vec::as_slice);
                let union = merge_found_in_json_arrays(ex_arr, inc_arr);
                if union.is_empty() {
                    cur_obj.remove(k);
                } else {
                    cur_obj.insert(k.clone(), serde_json::Value::Array(union));
                }
                continue;
            }
            if k == ENTRY_EPUB_POSITION_META_KEY {
                merge_epub_position_field(&mut cur_obj, v);
                continue;
            }
            if k == crate::fetch_error::ENTRY_FETCH_ERROR_META_KEY {
                if inc_newer {
                    if v.is_null() {
                        cur_obj.remove(k);
                    } else {
                        cur_obj.insert(k.clone(), v.clone());
                    }
                }
                continue;
            }
            if inc_newer || !cur_obj.contains_key(k) {
                cur_obj.insert(k.clone(), v.clone());
            }
        }
        let mut merged = serde_json::Value::Object(cur_obj);
        crate::feeds::sanitize_entry_metadata_podcast_fields(&mut merged);
        crate::fetch_error::sanitize_entry_metadata_fetch_error(&mut merged);
        sanitize_entry_metadata_epub_position(&mut merged);
        if !saw_found_in {
            sanitize_entry_metadata_found_in(&mut merged);
        }
        if !saw_user_edited_feed_settings {
            sanitize_entry_metadata_user_edited_feed_settings(&mut merged);
        }
        merged.to_string()
    } else {
        existing_json.to_owned()
    }
}

/// Like [`merge_entry_metadata_json`], accepting optional raw JSON text for `incoming_json`
/// and normalizing blank `existing_json` to `"{}"`.
#[must_use]
pub fn merge_entry_metadata_json_str(
    existing_json: &str,
    incoming_json: Option<&str>,
    inc_newer: bool,
) -> String {
    let fallback = match existing_json.trim() {
        "" => "{}",
        trimmed => trimmed,
    };
    let incoming_val = incoming_json
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|s| serde_json::from_str::<serde_json::Value>(s).ok());
    merge_entry_metadata_json(fallback, incoming_val.as_ref(), inc_newer)
}

/// Picks the longer non-blank string between `existing` and `incoming`.
#[must_use]
pub fn pick_richer_text<'a>(
    existing: Option<&'a str>,
    incoming: Option<&'a str>,
) -> Option<&'a str> {
    match (
        existing.map(str::trim).filter(|s| !s.is_empty()),
        incoming.map(str::trim).filter(|s| !s.is_empty()),
    ) {
        (Some(ex), Some(inc)) => {
            if inc.len() > ex.len() {
                incoming
            } else {
                existing
            }
        }
        (Some(_), None) => existing,
        (None, Some(_)) => incoming,
        (None, None) => None,
    }
}

/// Rewrites a comparison ordering after merging `duplicate_id` into `canonical_id`, preserving the
/// first occurrence of each distinct entry ID and dropping emptied tie groups.
#[must_use]
pub fn rewrite_ordering_after_merge(
    ordering: &[Vec<String>],
    duplicate_id: &str,
    canonical_id: &str,
) -> Vec<Vec<String>> {
    let mut seen = HashSet::new();
    let mut out = Vec::with_capacity(ordering.len());
    for group in ordering {
        let mut new_group = Vec::new();
        for id in group {
            let mapped = if id == duplicate_id { canonical_id } else { id.as_str() };
            if seen.insert(mapped.to_owned()) {
                new_group.push(mapped.to_owned());
            }
        }
        if !new_group.is_empty() {
            out.push(new_group);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use jiff::SignedDuration;

    use super::*;

    fn ymd_hms(year: i32, month: u32, day: u32, hour: u32, min: u32, sec: u32) -> UtcDateTime {
        UtcDateTime::from_ymd_hms(year, month, day, hour, min, sec).expect("valid test date")
    }

    #[test]
    fn test_equal_hlc_entry_state_merge_is_commutative_and_clamped() {
        let t1 = ymd_hms(2026, 6, 1, 10, 0, 0);
        let t2 = ymd_hms(2026, 6, 1, 11, 0, 0);
        let now = ymd_hms(2026, 6, 1, 12, 0, 0);
        let hlc = "001780315200000-0001-peer-a".to_owned();

        let a = EntryStateSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.75,
            interaction_updated_at: Some(t1),
            hlc: hlc.clone(),
        };
        let b = EntryStateSnapshot {
            inbox_state: InboxState::Dismissed,
            read_at: Some(t2),
            progress: 1.8,
            interaction_updated_at: Some(t2),
            hlc,
        };

        let ab = resolve_merged_entry_state(&a, &b, now);
        let ba = resolve_merged_entry_state(&b, &a, now);
        assert_eq!(ab, ba);
        assert_eq!(ab.inbox_state, InboxState::Dismissed);
        assert_eq!(ab.read_at, Some(t2));
        assert!((ab.progress - 1.0).abs() <= f64::EPSILON);
    }

    #[test]
    fn test_rewrite_ordering_after_merge_dedups_canonical() {
        let ord = vec![
            vec!["dup".to_owned(), "other".to_owned()],
            vec!["canon".to_owned()],
            vec!["third".to_owned()],
        ];
        assert_eq!(
            rewrite_ordering_after_merge(&ord, "dup", "canon"),
            vec![vec!["canon".to_owned(), "other".to_owned()], vec!["third".to_owned()]]
        );
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_merge_entry_metadata_json_unions_discussions_regardless_of_hlc_order() {
        let existing = serde_json::json!({
            "want_notes": "existing note",
            "discussions": [
                {
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=101",
                    "external_id": "101",
                    "label": ""
                }
            ]
        })
        .to_string();
        let incoming = serde_json::json!({
            "want_notes": "older incoming note",
            "discussions": [
                {
                    "source": "hacker_news",
                    "url": "HTTPS://NEWS.YCOMBINATOR.COM:443/item?id=101",
                    "external_id": "101",
                    "label": "Hacker News"
                },
                {
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=202",
                    "external_id": "202",
                    "label": "Hacker News"
                }
            ]
        });

        // Even with `inc_newer = false`, discussions perform a deduplicated set-union and enrich blank label
        let merged_str = merge_entry_metadata_json(&existing, Some(&incoming), false);
        let merged: serde_json::Value = serde_json::from_str(&merged_str).unwrap();
        assert_eq!(merged["want_notes"], "existing note");
        let discs = merged["discussions"].as_array().unwrap();
        assert_eq!(discs.len(), 2);
        assert_eq!(discs[0]["url"], "https://news.ycombinator.com/item?id=101");
        assert_eq!(discs[0]["label"], "Hacker News");
        assert_eq!(discs[1]["url"], "https://news.ycombinator.com/item?id=202");
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_found_in_crdt_union_idempotency_and_preservation() {
        let existing = serde_json::json!({
            "discussions": [
                {
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=101"
                }
            ],
            "chapters": [
                { "start_ms": 0, "title": "Intro" }
            ],
            "fetch_error": {
                "kind": "bot_challenge",
                "message": "Blocked by Cloudflare.",
                "status": 403
            },
            "edited_hlc": "001780316000000-0000-peer-b",
            "found_in": [
                {
                    "title": "Why Software Takes So Long",
                    "url": "https://example.com/software",
                    "source_name": "Hacker News",
                    "saved_at": "2026-12-28T16:25:00Z"
                },
                {
                    "entry_id": "local-pdf-1",
                    "title": "Offline PDF",
                    "url": "localpdf://doc-99",
                    "saved_at": "2026-12-28T16:30:00Z"
                }
            ]
        })
        .to_string();

        let incoming = serde_json::json!({
            "edited_hlc": "001780315000000-0000-peer-a",
            "found_in": [
                {
                    "entry_id": "entry-software",
                    "title": "Why Software Takes So Long",
                    "url": "HTTPS://EXAMPLE.COM:443/software",
                    "saved_at": "2026-12-28T16:20:00Z"
                },
                {
                    "entry_id": "entry-other",
                    "title": "Another Source",
                    "url": "https://blog.example.org/post",
                    "source_name": "Blog",
                    "saved_at": "2026-12-28T16:10:00Z"
                },
                {
                    "title": "Unsafe Only",
                    "url": "http://127.0.0.1/private"
                }
            ]
        });

        // Grow-only union runs regardless of `inc_newer` (false or true), preserves unrelated keys,
        // coalesces url-only + entry_id, keeps earliest saved_at, and strips unsafe URLs.
        let merged_older = merge_entry_metadata_json(&existing, Some(&incoming), false);
        let merged_val: serde_json::Value = serde_json::from_str(&merged_older).unwrap();
        assert_eq!(merged_val["discussions"].as_array().unwrap().len(), 1);
        assert_eq!(merged_val["chapters"].as_array().unwrap().len(), 1);
        assert_eq!(merged_val["fetch_error"]["kind"], "bot_challenge");
        assert_eq!(merged_val["edited_hlc"], "001780316000000-0000-peer-b");

        let found_in = merged_val["found_in"].as_array().unwrap();
        assert_eq!(found_in.len(), 3);
        assert_eq!(found_in[0]["entry_id"], "entry-other");
        assert_eq!(found_in[0]["saved_at"], "2026-12-28T16:10:00Z");
        assert_eq!(found_in[1]["entry_id"], "entry-software");
        assert_eq!(found_in[1]["source_name"], "Hacker News");
        assert_eq!(found_in[1]["saved_at"], "2026-12-28T16:20:00Z");
        assert_eq!(found_in[2]["entry_id"], "local-pdf-1");
        assert!(found_in[2].get("url").is_none(), "localpdf:// must be stripped");

        // Idempotency
        let re_merged = merge_entry_metadata_json(&merged_older, Some(&incoming), false);
        assert_eq!(re_merged, merged_older);

        // Malformed/null incoming found_in must NOT wipe existing provenance even with inc_newer = true.
        let incoming_null = serde_json::json!({ "found_in": null });
        let after_null = merge_entry_metadata_json(&merged_older, Some(&incoming_null), true);
        let after_null_val: serde_json::Value = serde_json::from_str(&after_null).unwrap();
        assert_eq!(after_null_val["found_in"], merged_val["found_in"]);
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_found_in_crdt_metadata_edge_cases() {
        let base = serde_json::json!({
            "want_notes": "keep",
            "found_in": [
                {
                    "entry_id": "src-1",
                    "title": "Valid Source",
                    "url": "https://example.com/src-1",
                    "saved_at": "2026-12-28T16:20:00Z"
                }
            ]
        })
        .to_string();
        let base_found_in =
            serde_json::from_str::<serde_json::Value>(&base).unwrap()["found_in"].clone();

        // Empty array and non-array bogus values never wipe existing found_in even when inc_newer = true.
        for incoming in
            [serde_json::json!({ "found_in": [] }), serde_json::json!({ "found_in": "bogus" })]
        {
            let merged = merge_entry_metadata_json(&base, Some(&incoming), true);
            let parsed: serde_json::Value = serde_json::from_str(&merged).unwrap();
            assert_eq!(parsed["found_in"], base_found_in);
            assert_eq!(parsed["want_notes"], "keep");
        }

        // Omitted found_in with inc_newer = true preserves and sanitizes existing found_in.
        let dirty_existing = serde_json::json!({
            "want_notes": "old",
            "found_in": [
                {
                    "entry_id": "pdf-1",
                    "title": "  Local\nPDF  ",
                    "url": "localpdf://doc-1",
                    "saved_at": "2026-12-28T16:20:00+00:00"
                },
                { "title": "Bad", "url": "http://127.0.0.1/x" }
            ]
        })
        .to_string();
        let incoming_other = serde_json::json!({ "want_notes": "new" });
        let after_omit = merge_entry_metadata_json(&dirty_existing, Some(&incoming_other), true);
        let after_omit_val: serde_json::Value = serde_json::from_str(&after_omit).unwrap();
        assert_eq!(after_omit_val["want_notes"], "new");
        let sanitized = after_omit_val["found_in"].as_array().unwrap();
        assert_eq!(sanitized.len(), 1);
        assert_eq!(sanitized[0]["entry_id"], "pdf-1");
        assert_eq!(sanitized[0]["title"], "Local PDF");
        assert!(sanitized[0].get("url").is_none());
        assert_eq!(sanitized[0]["saved_at"], "2026-12-28T16:20:00Z");

        // None or empty {} incoming leaves existing_json untouched.
        assert_eq!(merge_entry_metadata_json(&base, None, true), base);
        let empty_obj = serde_json::json!({});
        assert_eq!(merge_entry_metadata_json(&base, Some(&empty_obj), true), base);

        // Malformed existing_json recovers cleanly when incoming supplies valid found_in.
        let incoming_valid = serde_json::json!({
            "found_in": [
                {
                    "entry_id": "src-2",
                    "title": "Recovered",
                    "url": "https://example.com/recovered",
                    "saved_at": "2026-12-28T17:00:00Z"
                }
            ]
        });
        let recovered = merge_entry_metadata_json("{bad json", Some(&incoming_valid), false);
        let recovered_val: serde_json::Value = serde_json::from_str(&recovered).unwrap();
        assert_eq!(recovered_val["found_in"].as_array().unwrap().len(), 1);
        assert_eq!(recovered_val["found_in"][0]["entry_id"], "src-2");
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_found_in_crdt_cap_and_pure_inbox_record() {
        assert!(is_pure_inbox_record(EntryKind::Article, None, &["found_in"], &["url"]));
        assert!(is_pure_inbox_record(
            EntryKind::Article,
            None,
            &["chapters", "discussions", "fetch_error", "found_in"],
            &["url", "arxiv"],
        ));
        assert!(!is_pure_inbox_record(
            EntryKind::Article,
            None,
            &["found_in", "want_notes"],
            &["url"],
        ));
        assert!(!is_pure_inbox_record(
            EntryKind::Article,
            None,
            &["found_in", "edited_hlc"],
            &["url"],
        ));

        // Capped at MAX_FOUND_IN_SOURCES (20) deterministically regardless of merge order.
        let mk_sources = |range: std::ops::Range<usize>| -> serde_json::Value {
            serde_json::json!({
                "found_in": range.map(|i| serde_json::json!({
                    "entry_id": format!("src-{i:02}"),
                    "title": format!("Title {i:02}"),
                    "url": format!("https://example.com/{i:02}"),
                    "saved_at": format!("2026-12-01T00:{i:02}:00Z")
                })).collect::<Vec<_>>()
            })
        };
        let peer_a = mk_sources(0..15);
        let peer_b = mk_sources(10..26);
        let ab = merge_entry_metadata_json(&peer_a.to_string(), Some(&peer_b), false);
        let ba = merge_entry_metadata_json(&peer_b.to_string(), Some(&peer_a), true);
        assert_eq!(ab, ba);
        let ab_val: serde_json::Value = serde_json::from_str(&ab).unwrap();
        let arr = ab_val["found_in"].as_array().unwrap();
        assert_eq!(arr.len(), crate::found_in::MAX_FOUND_IN_SOURCES);
        assert_eq!(arr[0]["entry_id"], "src-00");
        assert_eq!(arr[19]["entry_id"], "src-19");
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_fetch_error_crdt_lww_no_revival_and_pure_inbox_record() {
        assert!(is_pure_inbox_record(EntryKind::Article, None, &["fetch_error"], &["url"],));
        assert!(!is_pure_inbox_record(
            EntryKind::Article,
            None,
            &["fetch_error", "want_notes"],
            &["url"],
        ));

        let incoming_err = serde_json::json!({
            "fetch_error": {
                "kind": "bot_challenge",
                "message": "Blocked by Cloudflare anti-bot challenge.",
                "status": 403,
                "provider": "Cloudflare"
            }
        });
        // Older peer (inc_newer = false) must NOT revive fetch_error on an entry without one.
        let no_revive =
            merge_entry_metadata_json(r#"{"want_notes":"keep"}"#, Some(&incoming_err), false);
        let no_revive_val: serde_json::Value = serde_json::from_str(&no_revive).unwrap();
        assert!(no_revive_val.get("fetch_error").is_none());
        assert_eq!(no_revive_val["want_notes"], "keep");

        // Newer peer (inc_newer = true) writes fetch_error.
        let applied =
            merge_entry_metadata_json(r#"{"want_notes":"keep"}"#, Some(&incoming_err), true);
        let applied_val: serde_json::Value = serde_json::from_str(&applied).unwrap();
        assert_eq!(applied_val["fetch_error"]["kind"], "bot_challenge");

        // Explicit null with inc_newer = true clears fetch_error; with inc_newer = false preserves it.
        let clear_val = serde_json::json!({ "fetch_error": null });
        let preserved = merge_entry_metadata_json(&applied, Some(&clear_val), false);
        assert!(
            serde_json::from_str::<serde_json::Value>(&preserved)
                .unwrap()
                .get("fetch_error")
                .is_some()
        );
        let cleared = merge_entry_metadata_json(&applied, Some(&clear_val), true);
        let cleared_val: serde_json::Value = serde_json::from_str(&cleared).unwrap();
        assert!(cleared_val.get("fetch_error").is_none());
        assert_eq!(cleared_val["want_notes"], "keep");
    }

    #[test]
    fn test_resolve_merged_board_item_state_lww_and_commutative_equal_hlc_join() {
        let t1 = ymd_hms(2026, 6, 1, 10, 0, 0);
        let t2 = ymd_hms(2026, 6, 1, 11, 0, 0);
        let t3 = ymd_hms(2026, 6, 1, 11, 30, 0);
        let now = ymd_hms(2026, 6, 1, 12, 0, 0);

        let same_hlc = "001780315200000-0001-peer-a".to_owned();
        let a = BoardItemStateSnapshot {
            seen_at: Some(t1),
            dismissed_at: None,
            last_seen_in_snapshot_at: t2,
            updated_at: t1,
            hlc: same_hlc.clone(),
        };
        let b = BoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(t2),
            last_seen_in_snapshot_at: t1,
            updated_at: t2,
            hlc: same_hlc,
        };
        let ab = resolve_merged_board_item_state(&a, &b, now);
        let ba = resolve_merged_board_item_state(&b, &a, now);
        assert_eq!(ab, ba);
        assert_eq!(ab.seen_at, Some(t1));
        assert_eq!(ab.dismissed_at, Some(t2));
        assert_eq!(ab.last_seen_in_snapshot_at, t2);
        assert_eq!(ab.updated_at, t2);

        // Higher HLC undismiss wins dismissed_at = None while keeping max(last_seen_in_snapshot_at)
        let undismiss = BoardItemStateSnapshot {
            seen_at: Some(t1),
            dismissed_at: None,
            last_seen_in_snapshot_at: t1,
            updated_at: t3,
            hlc: "001780317000000-0000-peer-b".to_owned(),
        };
        let res = resolve_merged_board_item_state(&ab, &undismiss, now);
        assert_eq!(res.dismissed_at, None);
        assert_eq!(res.last_seen_in_snapshot_at, t2);
        assert_eq!(res.hlc, undismiss.hlc);

        // Lower HLC still advances last_seen_in_snapshot_at without overwriting dismissed_at
        let older_with_fresh_snap = BoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(t1),
            last_seen_in_snapshot_at: t3,
            updated_at: t1,
            hlc: "001780310000000-0000-peer-c".to_owned(),
        };
        let res2 = resolve_merged_board_item_state(&res, &older_with_fresh_snap, now);
        assert_eq!(res2.dismissed_at, None);
        assert_eq!(res2.last_seen_in_snapshot_at, t3);
        assert_eq!(res2.hlc, res.hlc);

        // Fresh incoming board item state clamps future/pre-epoch timestamps via normalize_incoming_board_item_state
        let future = ymd_hms(2099, 1, 1, 0, 0, 0);
        let max_clamped = ymd_hms(2026, 6, 1, 13, 0, 0);
        let fresh = BoardItemStateSnapshot {
            seen_at: Some(future),
            dismissed_at: None,
            last_seen_in_snapshot_at: future,
            updated_at: future,
            hlc: "001780317000000-0000-peer-d".to_owned(),
        };
        let norm = normalize_incoming_board_item_state(&fresh, now);
        assert_eq!(norm.seen_at, Some(max_clamped));
        assert_eq!(norm.dismissed_at, None);
        assert_eq!(norm.last_seen_in_snapshot_at, max_clamped);
        assert_eq!(norm.updated_at, max_clamped);
        assert_eq!(norm.hlc, fresh.hlc);
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_edited_hlc_stamp_and_commutative_max_merge() {
        let h1 = "001780315200000-0001-peer-a";
        let h2 = "001780316000000-0000-peer-b";
        let stamped_a = stamp_entry_edited_hlc(r#"{"want_notes":"note"}"#, h1);
        assert_eq!(extract_entry_edited_hlc(&stamped_a).as_deref(), Some(h1));
        assert!(is_entry_user_edited(&stamped_a));

        let stamped_b = stamp_entry_edited_hlc("{}", h2);
        let inc_b: serde_json::Value = serde_json::from_str(&stamped_b).unwrap();
        let inc_a: serde_json::Value = serde_json::from_str(&stamped_a).unwrap();

        // Even with inc_newer = false, higher edited_hlc wins
        let merged_ab = merge_entry_metadata_json(&stamped_a, Some(&inc_b), false);
        assert_eq!(extract_entry_edited_hlc(&merged_ab).as_deref(), Some(h2));

        // Even with inc_newer = true, lower edited_hlc does NOT overwrite higher edited_hlc
        let merged_ba = merge_entry_metadata_json(&stamped_b, Some(&inc_a), true);
        assert_eq!(extract_entry_edited_hlc(&merged_ba).as_deref(), Some(h2));
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_merge_entry_metadata_json_str_handles_valid_blank_malformed_and_non_object() {
        let merged = merge_entry_metadata_json_str(
            "   ",
            Some(r#"{"want_notes":"read next","video_url":"http://127.0.0.1/ssrf.mp4"}"#),
            false,
        );
        let parsed: serde_json::Value = serde_json::from_str(&merged).unwrap();
        assert_eq!(parsed["want_notes"], "read next");
        assert!(parsed.get("video_url").is_none());

        assert_eq!(merge_entry_metadata_json_str("   ", None, true), "{}");
        assert_eq!(merge_entry_metadata_json_str("   ", Some("   "), true), "{}");
        assert_eq!(
            merge_entry_metadata_json_str(r#"{"a":1}"#, Some("{bad json"), true),
            r#"{"a":1}"#
        );
        assert_eq!(merge_entry_metadata_json_str(r#"{"a":1}"#, Some("[1,2]"), true), r#"{"a":1}"#);
        assert_eq!(merge_entry_metadata_json_str(r#"{"a":1}"#, Some("null"), true), r#"{"a":1}"#);
    }

    #[test]
    fn test_lww_incoming_wins_and_tombstone_beats_record() {
        let older = "001780315200000-0000-peer-a";
        let newer = "001780315200000-0001-peer-a";
        assert!(lww_incoming_wins(newer, older));
        assert!(!lww_incoming_wins(older, newer));
        assert!(!lww_incoming_wins(older, older));

        // Tombstones win on ties (delete-biased) and strictly higher HLCs, losing only to strictly
        // newer records.
        assert!(tombstone_beats_record(newer, older));
        assert!(tombstone_beats_record(older, older));
        assert!(!tombstone_beats_record(older, newer));

        assert!(should_incoming_win_hlc(older, None, true));
        assert!(should_incoming_win_hlc(older, Some(""), true));
        assert!(should_incoming_win_hlc(newer, Some(older), true));
        assert!(!should_incoming_win_hlc(older, Some(older), true));
        assert!(should_incoming_win_hlc(older, Some(older), false));
        assert!(!should_incoming_win_hlc(older, Some(newer), false));
    }

    #[test]
    fn test_equal_hlc_entry_state_submillisecond_commutativity_and_idempotency() {
        let base = ymd_hms(2026, 6, 15, 11, 50, 0);
        let t_micros_a = base + SignedDuration::from_micros(123_456);
        let t_micros_b = base + SignedDuration::from_micros(123_789);
        let t_millis = base + SignedDuration::from_millis(123);
        let now = ymd_hms(2026, 6, 15, 12, 0, 0);
        let hlc = "001781524200000-0001-peer-a".to_owned();

        let a = EntryStateSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.4,
            interaction_updated_at: Some(t_micros_a),
            hlc: hlc.clone(),
        };
        let b = EntryStateSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.4,
            interaction_updated_at: Some(t_micros_b),
            hlc: hlc.clone(),
        };

        let ab = resolve_merged_entry_state(&a, &b, now);
        let ba = resolve_merged_entry_state(&b, &a, now);
        assert_eq!(ab, ba);
        assert_eq!(ab.interaction_updated_at, Some(t_millis));
        assert_eq!(resolve_merged_entry_state(&ab, &a, now), ab);
        assert_eq!(resolve_merged_entry_state(&ab, &b, now), ab);
        assert_eq!(normalize_incoming_entry_state(&a, now), ab);

        let dismissed_without_read_at = EntryStateSnapshot {
            inbox_state: InboxState::Dismissed,
            read_at: None,
            progress: 1.5,
            interaction_updated_at: Some(t_micros_a),
            hlc,
        };
        let norm_dismissed = normalize_incoming_entry_state(&dismissed_without_read_at, now);
        assert_eq!(norm_dismissed.read_at, Some(t_millis));
        assert!((norm_dismissed.progress - 1.0).abs() <= f64::EPSILON);
    }

    #[test]
    fn test_resolve_edit_merge_authority_and_bibliographic_fields() {
        let h1 = "001780315200000-0001-peer-a";
        let h2 = "001780316000000-0000-peer-b";
        let now = ymd_hms(2026, 6, 15, 12, 0, 0);
        let pub1 = ymd_hms(2025, 1, 10, 0, 0, 0);

        assert_eq!(resolve_edit_merge_authority(None, None), EditMergeAuthority::Unedited);
        assert_eq!(resolve_edit_merge_authority(None, Some(h1)), EditMergeAuthority::IncomingEdit);
        assert_eq!(resolve_edit_merge_authority(Some(h1), None), EditMergeAuthority::ExistingEdit);
        assert_eq!(
            resolve_edit_merge_authority(Some(h1), Some(h2)),
            EditMergeAuthority::IncomingEdit
        );
        assert_eq!(
            resolve_edit_merge_authority(Some(h2), Some(h1)),
            EditMergeAuthority::ExistingEdit
        );
        assert_eq!(
            resolve_edit_merge_authority(Some(h1), Some(h1)),
            EditMergeAuthority::ExistingEdit
        );
        // Valid HLC strictly dominates corrupt/malformed string via compare_hlc (not raw &str!)
        assert_eq!(
            resolve_edit_merge_authority(Some("zzz-corrupt"), Some(h1)),
            EditMergeAuthority::IncomingEdit
        );

        // Blank creators in incoming must never wipe existing creators
        let ex_album = EntryBibliographicSnapshot {
            kind: EntryKind::Album,
            title: "OK Computer (Deluxe Edition)".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            url: Some("https://example.com/ok".to_owned()),
            published_at: Some(pub1),
            release_year: Some(1997),
            summary: Some("Classic album".to_owned()),
            thumbnail_url: Some("https://cdn.example.com/ok.jpg".to_owned()),
            edited_hlc: None,
            hlc: h2.to_owned(),
        };
        let inc_album = EntryBibliographicSnapshot {
            kind: EntryKind::Article,
            title: "OK Computer".to_owned(),
            creators: vec!["   ".to_owned(), String::new()],
            url: None,
            published_at: None,
            release_year: None,
            summary: Some("Short".to_owned()),
            thumbnail_url: None,
            edited_hlc: None,
            hlc: h1.to_owned(),
        };
        let merged = resolve_merged_entry_fields(&ex_album, &inc_album, now, true);
        assert_eq!(merged.authority, EditMergeAuthority::Unedited);
        assert_eq!(merged.kind, EntryKind::Album);
        assert_eq!(merged.title, "OK Computer");
        assert_eq!(merged.creators, vec!["Radiohead"]);
        assert_eq!(merged.summary.as_deref(), Some("Classic album"));
        assert_eq!(merged.published_at, Some(pub1));
        assert_eq!(merged.thumbnail_url.as_deref(), Some("https://cdn.example.com/ok.jpg"));

        // Collection never mutates kind and uses LWW summary when incoming wins
        let ex_col = EntryBibliographicSnapshot {
            kind: EntryKind::Collection,
            title: "Old List".to_owned(),
            creators: Vec::new(),
            url: None,
            published_at: None,
            release_year: None,
            summary: Some("A very long original description of the list".to_owned()),
            thumbnail_url: None,
            edited_hlc: None,
            hlc: h1.to_owned(),
        };
        let inc_col = EntryBibliographicSnapshot {
            kind: EntryKind::Article,
            title: "Renamed List".to_owned(),
            creators: Vec::new(),
            url: None,
            published_at: None,
            release_year: None,
            summary: Some("Concise".to_owned()),
            thumbnail_url: None,
            edited_hlc: None,
            hlc: h2.to_owned(),
        };
        let merged_col = resolve_merged_entry_fields(&ex_col, &inc_col, now, true);
        assert_eq!(merged_col.kind, EntryKind::Collection);
        assert_eq!(merged_col.title, "Renamed List");
        assert_eq!(merged_col.summary.as_deref(), Some("Concise"));
        assert!(merged_col.metadata_incoming_wins);
        assert!(merged_col.content_incoming_wins);
    }

    #[test]
    fn test_resolve_merged_poll_telemetry_clamping_tie_break_url_change_and_unarchive() {
        let t1 = ymd_hms(2026, 6, 1, 10, 0, 0);
        let now = ymd_hms(2026, 6, 1, 12, 0, 0);
        let far_future = ymd_hms(2099, 1, 1, 0, 0, 0);
        let max_clamped = ymd_hms(2026, 6, 1, 13, 0, 0);

        let ex = PollTelemetrySnapshot {
            last_polled_at: Some(t1),
            last_polled_by: Some("server".to_owned()),
            last_error: Some("HTTP 500".to_owned()),
            last_error_by: Some("server".to_owned()),
            consecutive_failures: 3,
        };
        let eq_inc = PollTelemetrySnapshot {
            last_polled_at: Some(t1),
            last_polled_by: Some("android".to_owned()),
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };

        // Equal last_polled_at keeps existing even when config_wins = true (and not unarchived)
        assert_eq!(resolve_merged_poll_telemetry(&ex, &eq_inc, now, true, false, false), ex);

        // Remote unarchive clears stale errors while preserving last_polled_at / last_polled_by
        let unarchived = resolve_merged_poll_telemetry(&ex, &eq_inc, now, true, false, true);
        assert_eq!(unarchived.last_polled_at, Some(t1));
        assert_eq!(unarchived.last_polled_by.as_deref(), Some("server"));
        assert_eq!(unarchived.last_error, None);
        assert_eq!(unarchived.last_error_by, None);
        assert_eq!(unarchived.consecutive_failures, 0);

        // URL change without incoming poll resets everything
        let reset = resolve_merged_poll_telemetry(
            &ex,
            &PollTelemetrySnapshot::default(),
            now,
            true,
            true,
            false,
        );
        assert_eq!(reset, PollTelemetrySnapshot::default());

        // Far-future incoming poll timestamp is clamped to now + 1h
        let future_inc = PollTelemetrySnapshot {
            last_polled_at: Some(far_future),
            last_polled_by: Some("android".to_owned()),
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };
        let clamped = resolve_merged_poll_telemetry(&ex, &future_inc, now, false, false, false);
        assert_eq!(clamped.last_polled_at, Some(max_clamped));
        assert_eq!(clamped.last_polled_by.as_deref(), Some("android"));
    }

    #[test]
    fn test_feed_title_healing_log_id_canonicalization_ordering_and_schemes() {
        let yt_url = "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw";
        let healed = resolve_merged_feed_source_title(&FeedTitleMergeInput {
            existing_feed_title: Some("youtube.com".to_owned()),
            existing_entry_title: Some("youtube.com".to_owned()),
            existing_feed_url: yt_url.to_owned(),
            incoming_feed_title: Some("3Blue1Brown".to_owned()),
            incoming_entry_title: Some("3Blue1Brown".to_owned()),
            incoming_feed_url: yt_url.to_owned(),
            target_feed_url: yt_url.to_owned(),
            config_wins: false,
            url_changed: false,
            deferred_url_collision: false,
        });
        assert_eq!(healed.feed_title.as_deref(), Some("3Blue1Brown"));
        assert_eq!(healed.title, "3Blue1Brown");
        assert!(healed.needs_heal_hlc_bump);

        // Newer incoming "Share link" placeholder MUST NOT clobber a real local feed title,
        // and an older incoming real title MUST heal a local "Share link" placeholder.
        let pod_url = "https://oxfordacademic.blubrry.net/feed/podcast/";
        let kept_real = resolve_merged_feed_source_title(&FeedTitleMergeInput {
            existing_feed_title: Some("Very Short Introductions Podcast".to_owned()),
            existing_entry_title: Some("Very Short Introductions Podcast".to_owned()),
            existing_feed_url: pod_url.to_owned(),
            incoming_feed_title: Some("Share link".to_owned()),
            incoming_entry_title: Some("Share link".to_owned()),
            incoming_feed_url: pod_url.to_owned(),
            target_feed_url: pod_url.to_owned(),
            config_wins: true,
            url_changed: false,
            deferred_url_collision: false,
        });
        assert_eq!(kept_real.feed_title.as_deref(), Some("Very Short Introductions Podcast"));
        assert_eq!(kept_real.title, "Very Short Introductions Podcast");
        assert!(kept_real.needs_heal_hlc_bump);

        let healed_share = resolve_merged_feed_source_title(&FeedTitleMergeInput {
            existing_feed_title: Some("Share link".to_owned()),
            existing_entry_title: Some("Share link".to_owned()),
            existing_feed_url: pod_url.to_owned(),
            incoming_feed_title: Some("Very Short Introductions Podcast".to_owned()),
            incoming_entry_title: Some("Very Short Introductions Podcast".to_owned()),
            incoming_feed_url: pod_url.to_owned(),
            target_feed_url: pod_url.to_owned(),
            config_wins: false,
            url_changed: false,
            deferred_url_collision: false,
        });
        assert_eq!(healed_share.feed_title.as_deref(), Some("Very Short Introductions Podcast"));
        assert_eq!(healed_share.title, "Very Short Introductions Podcast");
        assert!(healed_share.needs_heal_hlc_bump);

        let raw_auto = deterministic_auto_consumption_log_id("dup-1");
        let canon_auto = deterministic_auto_consumption_log_id("canon-1");
        let resolved_log = resolve_incoming_consumption_log_id(
            &raw_auto,
            "dup-1",
            "canon-1",
            1_748_772_300_000,
            "consumed",
        );
        assert_eq!(resolved_log.log_id, canon_auto);
        assert_eq!(resolved_log.auto_log_id, canon_auto);
        assert!(resolved_log.is_auto_log);
        assert_eq!(resolved_log.tombstone_keys, vec![canon_auto, raw_auto]);

        // Unconditional trimming & dedup even with empty redirects
        let ord = vec![
            vec![" a ".to_owned(), "  ".to_owned(), "b".to_owned()],
            vec!["a".to_owned()],
            vec!["c".to_owned(), "b".to_owned()],
        ];
        assert_eq!(
            canonicalize_comparison_ordering(&ord, &HashMap::new()),
            vec![vec!["a".to_owned(), "b".to_owned()], vec!["c".to_owned()]]
        );

        assert!(is_reserved_sync_ident_scheme("  FEED-URL "));
        assert!(is_reserved_sync_ident_scheme("Slug"));
        assert!(!is_reserved_sync_ident_scheme("doi"));
        assert!(is_editable_ident_scheme(" DOI "));
        assert!(is_editable_ident_scheme("url"));
        assert!(!is_editable_ident_scheme("spotify"));
        assert!(is_pure_inbox_record(
            EntryKind::Article,
            None,
            &["chapters", "discussions"],
            &["URL", "Feed-Guid"]
        ));
        assert!(!is_pure_inbox_record(EntryKind::Article, Some(2024), &["discussions"], &["url"]));
        assert!(!is_pure_inbox_record(EntryKind::Book, None, &["discussions"], &["url"]));
        assert!(!is_pure_inbox_record(EntryKind::Article, None, &["edited_hlc"], &["url"]));
        assert!(!is_pure_inbox_record(EntryKind::Article, None, &[] as &[&str], &["doi"]));
    }

    #[test]
    fn test_generator_and_collection_entry_merge_commutativity_and_clamping() {
        let t1 = ymd_hms(2026, 6, 1, 10, 0, 0);
        let t2 = ymd_hms(2026, 6, 1, 11, 0, 0);
        let now = ymd_hms(2026, 6, 1, 12, 0, 0);
        let h1 = "001780315200000-0001-peer-a".to_owned();
        let h2 = "001780316000000-0000-peer-b".to_owned();

        let g_a = GeneratorMergeSnapshot {
            enabled: true,
            current_entry_id: None,
            drawn_at: None,
            updated_at: t1,
            hlc: h1.clone(),
        };
        let g_b = GeneratorMergeSnapshot {
            enabled: true,
            current_entry_id: Some("book-1".to_owned()),
            drawn_at: Some(t2),
            updated_at: t2,
            hlc: h1.clone(),
        };
        let ab = resolve_winning_generator_state(Some(&g_a), &g_b, now);
        let ba = resolve_winning_generator_state(Some(&g_b), &g_a, now);
        assert_eq!(ab.state, ba.state);
        assert_eq!(ab.state.current_entry_id.as_deref(), Some("book-1"));

        let g_stale = GeneratorMergeSnapshot {
            enabled: true,
            current_entry_id: Some("book-2".to_owned()),
            drawn_at: Some(t1),
            updated_at: t1,
            hlc: h1.clone(),
        };
        let g_newer = GeneratorMergeSnapshot {
            enabled: true,
            current_entry_id: Some("book-1".to_owned()),
            drawn_at: Some(t2),
            updated_at: t2,
            hlc: h2.clone(),
        };
        let conflict = resolve_winning_generator_state(Some(&g_newer), &g_stale, now);
        assert!(!conflict.incoming_won);
        assert!(conflict.local_won_conflict);
        assert_eq!(conflict.state.current_entry_id.as_deref(), Some("book-1"));

        let ce_ex = CollectionEntryMergeSnapshot { position: None, added_at: t1, hlc: h1.clone() };
        let ce_eq_pos = CollectionEntryMergeSnapshot { position: Some(2.5), added_at: t2, hlc: h1 };
        let ce_backfill = resolve_merged_collection_entry(Some(&ce_ex), &ce_eq_pos, now);
        assert!(ce_backfill.changed);
        assert_eq!(ce_backfill.state.position, Some(2.5));

        let ce_nan =
            CollectionEntryMergeSnapshot { position: Some(f64::NAN), added_at: t2, hlc: h2 };
        let ce_after_nan = resolve_merged_collection_entry(Some(&ce_backfill.state), &ce_nan, now);
        assert!(ce_after_nan.changed);
        assert_eq!(ce_after_nan.state.position, Some(2.5));

        // Equal-HLC collection entry merge is commutative across both position and added_at,
        // and normalizes -0.0 to +0.0.
        let ce_neg_zero = CollectionEntryMergeSnapshot {
            position: Some(-0.0),
            added_at: t2,
            hlc: "001780315200000-0001-peer-a".to_owned(),
        };
        let ce_pos_zero = CollectionEntryMergeSnapshot {
            position: Some(0.0),
            added_at: t1,
            hlc: "001780315200000-0001-peer-a".to_owned(),
        };
        let ce_ab = resolve_merged_collection_entry(Some(&ce_neg_zero), &ce_pos_zero, now);
        let ce_ba = resolve_merged_collection_entry(Some(&ce_pos_zero), &ce_neg_zero, now);
        assert_eq!(ce_ab.state.added_at, t1);
        assert_eq!(ce_ba.state.added_at, t1);
        assert!(opt_f64_eq(ce_ab.state.position, Some(0.0)));
        assert!(opt_f64_eq(ce_ba.state.position, Some(0.0)));
        assert!(ce_ab.changed);
        assert!(!ce_ba.changed);

        // Equal-HLC generator join sets incoming_won whenever ANY field changes.
        let g_disabled = GeneratorMergeSnapshot {
            enabled: false,
            current_entry_id: Some("book-1".to_owned()),
            drawn_at: Some(t1),
            updated_at: t1,
            hlc: "001780315200000-0001-peer-a".to_owned(),
        };
        let g_enabled = GeneratorMergeSnapshot { enabled: true, ..g_disabled.clone() };
        let enabled_join = resolve_winning_generator_state(Some(&g_disabled), &g_enabled, now);
        assert!(enabled_join.incoming_won);
        assert!(enabled_join.state.enabled);
        let echo_join = resolve_winning_generator_state(Some(&g_enabled), &g_enabled, now);
        assert!(!echo_join.incoming_won);
    }

    #[test]
    fn test_competing_placeholders_untrimmed_album_and_edited_thumbnail_commutativity() {
        let now = ymd_hms(2026, 6, 15, 12, 0, 0);
        let url = Some("https://example.org/subnlogn.pdf");

        // Two competing placeholders must converge via LWW instead of oscillating.
        let ph_a = "subnlogn.pdf";
        let ph_b = "https://example.org/subnlogn.pdf";
        assert_eq!(compute_merged_entry_title(ph_a, url, url, EntryKind::Paper, ph_b, true), ph_b);
        assert_eq!(compute_merged_entry_title(ph_b, url, url, EntryKind::Paper, ph_a, false), ph_b);

        // Untrimmed album titles still detect edition suffixes cleanly.
        assert_eq!(
            compute_merged_entry_title(
                "  OK Computer (Deluxe Edition)  ",
                None,
                None,
                EntryKind::Album,
                "  OK Computer  ",
                false,
            ),
            "OK Computer"
        );
        assert_eq!(
            compute_merged_entry_title("   ", None, None, EntryKind::Article, "  Real  ", false),
            "Real"
        );

        // ExistingEdit backfills missing thumbnail from incoming so IncomingEdit/ExistingEdit are
        // commutative on thumbnail_url.
        let edited_no_thumb = EntryBibliographicSnapshot {
            kind: EntryKind::Book,
            title: "Edited Title".to_owned(),
            creators: vec!["Author".to_owned()],
            url: None,
            published_at: None,
            release_year: Some(2020),
            summary: Some("Edited".to_owned()),
            thumbnail_url: None,
            edited_hlc: Some("001780316000000-0000-peer-b".to_owned()),
            hlc: "001780316000000-0000-peer-b".to_owned(),
        };
        let unedited_with_thumb = EntryBibliographicSnapshot {
            kind: EntryKind::Book,
            title: "Old Title".to_owned(),
            creators: vec!["Old".to_owned()],
            url: Some("https://example.org/b".to_owned()),
            published_at: None,
            release_year: Some(2019),
            summary: Some("Old".to_owned()),
            thumbnail_url: Some("https://cdn.example.org/cover.jpg".to_owned()),
            edited_hlc: None,
            hlc: "001780315200000-0000-peer-a".to_owned(),
        };
        let ab = resolve_merged_entry_fields(&edited_no_thumb, &unedited_with_thumb, now, true);
        let ba = resolve_merged_entry_fields(&unedited_with_thumb, &edited_no_thumb, now, true);
        assert_eq!(ab.thumbnail_url.as_deref(), Some("https://cdn.example.org/cover.jpg"));
        assert_eq!(ba.thumbnail_url, ab.thumbnail_url);
        assert_eq!(ab.title, ba.title);
        assert_eq!(ab.summary, ba.summary);
        assert_eq!(ab.edited_hlc, ba.edited_hlc);

        // Unedited thumbnail repair: usable artwork strictly dominates unusable favicon/http URL
        // regardless of HLC order, and newer usable artwork propagates via LWW (force_refresh).
        let unedited_favicon = EntryBibliographicSnapshot {
            kind: EntryKind::Album,
            title: "Kind of Blue".to_owned(),
            creators: vec!["Miles Davis".to_owned()],
            url: None,
            published_at: None,
            release_year: Some(1959),
            summary: None,
            thumbnail_url: Some("https://example.com/favicon.ico".to_owned()),
            edited_hlc: None,
            hlc: "001780316000000-0000-peer-b".to_owned(),
        };
        let unedited_repaired = EntryBibliographicSnapshot {
            thumbnail_url: Some("https://is1-ssl.mzstatic.com/kob.jpg".to_owned()),
            hlc: "001780315200000-0000-peer-a".to_owned(),
            ..unedited_favicon.clone()
        };
        let repaired_ab =
            resolve_merged_entry_fields(&unedited_favicon, &unedited_repaired, now, true);
        let repaired_ba =
            resolve_merged_entry_fields(&unedited_repaired, &unedited_favicon, now, true);
        assert_eq!(
            repaired_ab.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/kob.jpg")
        );
        assert_eq!(repaired_ba.thumbnail_url, repaired_ab.thumbnail_url);

        let unedited_refreshed = EntryBibliographicSnapshot {
            thumbnail_url: Some("https://is1-ssl.mzstatic.com/kob-hires.jpg".to_owned()),
            hlc: "001780317000000-0000-peer-c".to_owned(),
            ..unedited_repaired.clone()
        };
        let refreshed_ab =
            resolve_merged_entry_fields(&unedited_repaired, &unedited_refreshed, now, true);
        let refreshed_ba =
            resolve_merged_entry_fields(&unedited_refreshed, &unedited_repaired, now, true);
        assert_eq!(
            refreshed_ab.thumbnail_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/kob-hires.jpg")
        );
        assert_eq!(refreshed_ba.thumbnail_url, refreshed_ab.thumbnail_url);
    }

    #[test]
    fn test_truncate_utf8_bytes_respects_char_boundaries() {
        assert_eq!(truncate_utf8_bytes("hello", 10), "hello");
        assert_eq!(truncate_utf8_bytes("hello", 5), "hello");
        assert_eq!(truncate_utf8_bytes("hello", 2), "he");
        assert_eq!(truncate_utf8_bytes("a🦀b", 0), "");
        assert_eq!(truncate_utf8_bytes("a🦀b", 1), "a");
        assert_eq!(truncate_utf8_bytes("a🦀b", 4), "a");
        assert_eq!(truncate_utf8_bytes("a🦀b", 5), "a🦀");
        assert_eq!(truncate_utf8_bytes("a🦀b", 6), "a🦀b");
    }

    #[test]
    fn test_user_edited_feed_settings_stamp_sanitize_and_commutative_union() {
        // Stamping ignores unknown keys, deduplicates, sorts canonically, and omits empty arrays.
        let (unchanged, did_change) =
            stamp_user_edited_feed_settings_changed("{}", &["unknown_key", ""]);
        assert!(!did_change);
        assert_eq!(unchanged, "{}");

        let (stamped_a, changed_a) = stamp_user_edited_feed_settings_changed(
            r#"{"keep":1}"#,
            &["skip_intro_secs", "auto_download_episodes", "skip_intro_secs", "bogus"],
        );
        assert!(changed_a);
        assert_eq!(
            extract_user_edited_feed_settings(&stamped_a),
            vec!["auto_download_episodes", "skip_intro_secs"]
        );

        // Re-stamping already-present keys is a strict no-op (changed == false).
        let (stamped_again, changed_again) =
            stamp_user_edited_feed_settings_changed(&stamped_a, &["auto_download_episodes"]);
        assert!(!changed_again);
        assert_eq!(stamped_again, stamped_a);

        // Commutative grow-only set-union across peer sync regardless of `inc_newer`.
        let peer_b = serde_json::json!({
            "user_edited_feed_settings": ["volume_boost", "custom_playback_speed", "evil_key"]
        });
        let ab_older = merge_entry_metadata_json(&stamped_a, Some(&peer_b), false);
        let ab_newer = merge_entry_metadata_json(&stamped_a, Some(&peer_b), true);
        let peer_a_val: serde_json::Value =
            serde_json::from_str(&stamped_a).expect("valid stamped metadata json");
        let ba_older = merge_entry_metadata_json(&peer_b.to_string(), Some(&peer_a_val), false);
        let ba_newer = merge_entry_metadata_json(&peer_b.to_string(), Some(&peer_a_val), true);
        let expected = vec![
            "auto_download_episodes",
            "custom_playback_speed",
            "skip_intro_secs",
            "volume_boost",
        ];
        for merged in [&ab_older, &ab_newer, &ba_older, &ba_newer] {
            assert_eq!(extract_user_edited_feed_settings(merged), expected);
        }

        // Empty or all-invalid arrays are removed cleanly (never persisted as `[]`).
        let invalid_existing = r#"{"user_edited_feed_settings":["not_allowed"]}"#;
        let other_inc = serde_json::json!({"want_notes": "hi"});
        let sanitized = merge_entry_metadata_json(invalid_existing, Some(&other_inc), true);
        let parsed: serde_json::Value =
            serde_json::from_str(&sanitized).expect("valid sanitized metadata json");
        assert!(parsed.get(ENTRY_USER_EDITED_FEED_SETTINGS_META_KEY).is_none());
    }

    #[test]
    fn test_epub_reading_position_hlc_merge_commutativity_and_sanitization() {
        let older = EpubReadingPosition {
            spine_index: 2,
            chapter_progress: 0.25,
            fragment: Some("#sec-1".to_owned()),
            updated_hlc: Some("001780315200000-0001-peer-a".to_owned()),
        };
        let newer = EpubReadingPosition {
            spine_index: 5,
            chapter_progress: 0.75,
            fragment: Some("prose-ch5".to_owned()),
            updated_hlc: Some("001780315300000-0001-peer-b".to_owned()),
        };
        let json_a =
            write_epub_position_into_metadata_json("{}", &older, "001780315200000-0001-peer-a")
                .expect("valid older position");
        let val_a: serde_json::Value = serde_json::from_str(&json_a).expect("valid json");
        let json_b =
            write_epub_position_into_metadata_json("{}", &newer, "001780315300000-0001-peer-b")
                .expect("valid newer position");
        let val_b: serde_json::Value = serde_json::from_str(&json_b).expect("valid json");

        // Newer HLC wins regardless of `inc_newer` or merge order (commutative & idempotent).
        for merged in [
            merge_entry_metadata_json(&json_a, Some(&val_b), false),
            merge_entry_metadata_json(&json_a, Some(&val_b), true),
            merge_entry_metadata_json(&json_b, Some(&val_a), false),
            merge_entry_metadata_json(&json_b, Some(&val_a), true),
        ] {
            let parsed: serde_json::Value = serde_json::from_str(&merged).expect("valid json");
            let pos = extract_epub_position_from_value(Some(&parsed)).expect("epub_position");
            assert_eq!(pos.spine_index, 5);
            assert!((pos.chapter_progress - 0.75).abs() < f64::EPSILON);
            assert_eq!(pos.fragment.as_deref(), Some("prose-ch5"));
        }

        // Invalid spine_index / NaN progress is rejected, and out-of-range progress clamps cleanly.
        assert!(
            EpubReadingPosition {
                spine_index: 9999,
                chapter_progress: 0.5,
                fragment: None,
                updated_hlc: None,
            }
            .sanitized()
            .is_none()
        );
        assert!(
            EpubReadingPosition {
                spine_index: 0,
                chapter_progress: f64::NAN,
                fragment: None,
                updated_hlc: None,
            }
            .sanitized()
            .is_none()
        );
        let clamped = EpubReadingPosition {
            spine_index: 1,
            chapter_progress: 1.5,
            fragment: Some("fn1".to_owned()),
            updated_hlc: Some("bad\nctrl".to_owned()),
        }
        .sanitized()
        .expect("sanitized");
        assert!((clamped.chapter_progress - 1.0).abs() < f64::EPSILON);
        assert_eq!(clamped.fragment.as_deref(), Some("prose-fn1"));
        assert_eq!(clamped.updated_hlc, None);
    }

    #[test]
    fn test_epub_position_idempotency_clamping_and_article_to_book_transition() {
        let older = EpubReadingPosition {
            spine_index: 2,
            chapter_progress: 0.25,
            fragment: Some("#sec-1".to_owned()),
            updated_hlc: Some("001780315200000-0001-peer-a".to_owned()),
        };
        let newer = EpubReadingPosition {
            spine_index: 5,
            chapter_progress: 0.75,
            fragment: Some("prose-ch5".to_owned()),
            updated_hlc: Some("001780315300000-0001-peer-b".to_owned()),
        };
        let json_b =
            write_epub_position_into_metadata_json("{}", &newer, "001780315300000-0001-peer-b")
                .expect("valid newer position");

        // Idempotency for 123..=128-byte fragments (bare and already `prose-`-prefixed).
        let long_frag = "a".repeat(125);
        let once = EpubReadingPosition {
            spine_index: 3,
            chapter_progress: 0.5,
            fragment: Some(long_frag.clone()),
            updated_hlc: Some("001780315200000-0001-peer-a".to_owned()),
        }
        .sanitized()
        .expect("first sanitize");
        assert_eq!(once.fragment.as_deref(), Some(format!("prose-{long_frag}").as_str()));
        let twice = once.sanitized().expect("second sanitize");
        assert_eq!(twice, once, "sanitized() must be idempotent for 123..=128-byte fragments");

        // No-op re-save and HLC regression return `None` to avoid spurious `sync_seq` churn.
        assert!(
            write_epub_position_into_metadata_json(&json_b, &newer, "001780315400000-0001-peer-b")
                .is_none(),
            "identical position save should be a no-op"
        );
        assert!(
            write_epub_position_into_metadata_json(&json_b, &older, "001780315200000-0001-peer-a")
                .is_none(),
            "stale HLC write should be rejected as None"
        );

        // Future-skewed peer `epub_position.updated_hlc` is drift-clamped to `now + MAX_CLOCK_DRIFT_MS`.
        let now = UtcDateTime::from_unix_secs(1_780_315_200).expect("valid ts");
        let rogue_meta = serde_json::json!({
            "epub_position": {
                "spine_index": 1,
                "chapter_progress": 0.4,
                "updated_hlc": "999999999999999-ffff-rogue"
            }
        });
        let clamped_meta = clamp_entry_metadata_epub_position_hlc(
            Some(&rogue_meta),
            "001780315200000-0001-peer-a",
            now,
            "rogue",
        )
        .expect("clamped meta");
        let clamped_pos = extract_epub_position_from_value(Some(clamped_meta.as_ref()))
            .expect("clamped epub_position");
        let parsed_hlc = crate::hlc::HlcTimestamp::parse(
            clamped_pos.updated_hlc.as_deref().expect("clamped hlc"),
        )
        .expect("valid hlc");
        assert_eq!(parsed_hlc.wall_ms, now.timestamp_millis() + crate::hlc::MAX_CLOCK_DRIFT_MS);
        assert_eq!(parsed_hlc.counter, 0);

        // Unedited Article <-> Book resolution is commutative regardless of HLC ordering.
        for (article_hlc, book_hlc) in [
            ("001780315200000-0001-peer-a", "001780315300000-0001-peer-b"),
            ("001780315400000-0001-peer-a", "001780315300000-0001-peer-b"),
        ] {
            let article_snap = EntryBibliographicSnapshot {
                kind: EntryKind::Article,
                title: "https://books.example.org/download-book/84".to_owned(),
                creators: Vec::new(),
                url: Some("https://books.example.org/download-book/84".to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                edited_hlc: None,
                hlc: article_hlc.to_owned(),
            };
            let book_snap = EntryBibliographicSnapshot {
                kind: EntryKind::Book,
                title: "Frankenstein".to_owned(),
                creators: vec!["Mary Shelley".to_owned()],
                url: Some("https://books.example.org/download-book/84".to_owned()),
                published_at: None,
                release_year: Some(1818),
                summary: None,
                thumbnail_url: None,
                edited_hlc: None,
                hlc: book_hlc.to_owned(),
            };
            let ab = resolve_merged_entry_fields(&article_snap, &book_snap, now, true);
            let ba = resolve_merged_entry_fields(&book_snap, &article_snap, now, true);
            assert_eq!(ab.kind, EntryKind::Book);
            assert_eq!(ba.kind, EntryKind::Book);
            assert_eq!(ab.title, "Frankenstein");
            assert_eq!(ba.title, "Frankenstein");
        }
    }
}
