use std::{
    cmp::Reverse,
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    future::Future,
    pin::Pin,
    time::Duration,
};

use roche_core::identity_norm::{
    normalize_identifier_scheme, normalize_isrc, normalize_musicbrainz_id,
};
use serde::Serialize;

use super::CatalogService;
use crate::{
    content::SafeHttpClient,
    db::{
        EntryIdentifier, SongDedupApplyPlan, SongDedupIdentifierOp, SongDedupMergeOp,
        SongDedupMetadataOp, SongDedupSnapshot,
    },
    service::{
        AppError,
        enrich::musicbrainz::{
            CanonicalFetchError, CanonicalJsonFetcher, CanonicalSongResolver,
            MUSICBRAINZ_USER_AGENT, SongLookupQuery, durations_compatible,
            has_benign_edition_suffix, has_song_remaster_suffix, normalize_exact_song_key,
            normalize_song_candidate_key, song_version_markers,
        },
    },
};

const DEDUP_HTTP_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_MERGE_CHAIN_HOPS: usize = 64;

/// Options controlling [`CatalogService::deduplicate_songs`].
#[derive(Debug, Clone, Default)]
pub struct SongDeduplicationOptions {
    /// Plan and report canonical merge groups without modifying the database.
    pub dry_run: bool,
    /// Skip all network lookups and only merge songs sharing stored canonical identifiers.
    pub offline: bool,
    /// Optional cap on the number of candidate duplicate groups processed in one run.
    pub limit: Option<usize>,
    /// Number of candidate duplicate groups to skip before processing (for batched runs).
    pub offset: usize,
}

/// Outcome of processing one candidate duplicate song group.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SongDedupGroupOutcome {
    Merged {
        reasons: Vec<SongMatchReason>,
        groups_merged: usize,
        duplicates_folded: usize,
        unresolved_remaining: usize,
    },
    DistinctVersions,
    AlreadyMerged,
    Unresolved,
}

/// Progress update emitted while scanning and resolving candidate duplicate song groups.
#[derive(Debug, Clone)]
pub struct SongDedupProgress {
    pub songs_scanned: usize,
    pub groups_found: usize,
    pub offset: usize,
    pub groups_total: usize,
    pub groups_done: usize,
    pub current_label: Option<String>,
    pub outcome: Option<SongDedupGroupOutcome>,
}

/// Canonical proof explaining why a group of songs was unified.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum SongMatchReason {
    MusicbrainzRecording,
    MusicbrainzRemaster,
    Isrc,
    ExactTitleDuration,
}

impl SongMatchReason {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::MusicbrainzRecording => "musicbrainz_recording",
            Self::MusicbrainzRemaster => "musicbrainz_remaster",
            Self::Isrc => "isrc",
            Self::ExactTitleDuration => "exact_title_duration",
        }
    }
}

/// Summary of a single song entry inside a deduplication report.
#[derive(Debug, Clone, Serialize)]
pub struct SongDedupMemberSummary {
    pub id: String,
    pub title: String,
    pub artists: Vec<String>,
    pub release_year: Option<i32>,
    pub duration_ms: Option<u64>,
    pub spotify_uris: Vec<String>,
    pub canonical_mbid: Option<String>,
    pub isrcs: Vec<String>,
}

/// One confirmed canonical merge group.
#[derive(Debug, Clone, Serialize)]
pub struct SongMergedGroupReport {
    pub match_reason: SongMatchReason,
    pub canonical_mbid: Option<String>,
    pub shared_isrcs: Vec<String>,
    pub preferred_spotify_uri: Option<String>,
    pub survivor: SongDedupMemberSummary,
    pub duplicates: Vec<SongDedupMemberSummary>,
}

/// Candidate duplicate group that was NOT merged because strict canonical confirmation was absent.
#[derive(Debug, Clone, Serialize)]
pub struct SongUnresolvedGroupReport {
    pub members: Vec<SongDedupMemberSummary>,
}

/// Full structured report returned by song deduplication.
#[derive(Debug, Clone, Serialize)]
pub struct SongDeduplicationReport {
    pub dry_run: bool,
    pub offline: bool,
    pub songs_scanned: usize,
    pub offset: usize,
    pub candidate_groups_found: usize,
    pub candidate_groups_processed: usize,
    pub groups_merged: usize,
    pub duplicates_folded: usize,
    pub identifiers_persisted: usize,
    pub metadata_updated: usize,
    pub lookup_errors: usize,
    pub unresolved_candidate_groups: usize,
    pub merged_groups: Vec<SongMergedGroupReport>,
    pub unresolved_groups: Vec<SongUnresolvedGroupReport>,
}

struct PreparedSong {
    snapshot: SongDedupSnapshot,
    persisted_duration_ms: Option<u64>,
    persisted_release_year: Option<i32>,
    stored_mbids: BTreeSet<String>,
    stored_isrcs: BTreeSet<String>,
    spotify_uris: Vec<String>,
    version_markers: BTreeSet<&'static str>,
}

impl PreparedSong {
    fn primary_spotify_uri(&self) -> Option<&str> {
        self.snapshot
            .preferred_spotify_uri
            .as_deref()
            .filter(|pref| self.spotify_uris.iter().any(|u| u == pref))
            .or_else(|| self.spotify_uris.first().map(String::as_str))
    }
}

struct ResolvedSongState {
    canonical_mbid: Option<String>,
    all_mbids: BTreeSet<String>,
    all_isrcs: BTreeSet<String>,
    used_remaster_hop: bool,
}

struct SpotifyBackfillDelta {
    idx: usize,
    duration_ms: Option<u64>,
    release_year: Option<i32>,
}

#[derive(Default)]
struct DedupRunState {
    merged_idx_to_survivor: HashMap<usize, usize>,
    merged_id_to_survivor: HashMap<String, String>,
    groups_merged: usize,
    duplicates_folded: usize,
    identifiers_persisted: usize,
    metadata_updated: usize,
    merged_groups: Vec<SongMergedGroupReport>,
    unresolved_group_indices: Vec<Vec<usize>>,
}

struct ConfirmedMergesOutput {
    merged_groups: Vec<SongMergedGroupReport>,
    merge_ops: Vec<SongDedupMergeOp>,
    merged_idx_to_survivor: HashMap<usize, usize>,
    merged_id_to_survivor: HashMap<String, String>,
}

struct DisjointSet {
    parent: Vec<usize>,
}

impl DisjointSet {
    fn new(n: usize) -> Self {
        Self { parent: (0..n).collect() }
    }

    fn find(&mut self, mut x: usize) -> usize {
        while self.parent[x] != x {
            let p = self.parent[x];
            self.parent[x] = self.parent[p];
            x = p;
        }
        x
    }

    fn union(&mut self, a: usize, b: usize) {
        let ra = self.find(a);
        let rb = self.find(b);
        if ra != rb {
            if ra < rb {
                self.parent[rb] = ra;
            } else {
                self.parent[ra] = rb;
            }
        }
    }
}

impl CatalogService<'_> {
    /// Finds and canonically deduplicates live song recordings using Deezer ISRC lookup and
    /// `MusicBrainz` recording IDs / `remaster` relationships.
    pub async fn deduplicate_songs<P: FnMut(SongDedupProgress)>(
        &self,
        options: &SongDeduplicationOptions,
        on_progress: &mut P,
    ) -> Result<SongDeduplicationReport, AppError> {
        if options.offline {
            return self
                .deduplicate_songs_with_resolver::<NoopFetcher, P>(options, None, on_progress)
                .await;
        }
        let client = SafeHttpClient::new_json_api(DEDUP_HTTP_TIMEOUT, MUSICBRAINZ_USER_AGENT)
            .map_err(|e| {
                AppError::Internal(anyhow::anyhow!("Failed to initialize HTTP client: {e}"))
            })?;
        let mut resolver = CanonicalSongResolver::new(client);
        self.deduplicate_songs_with_resolver(options, Some(&mut resolver), on_progress).await
    }

    /// Testable entry point accepting an optional injected [`CanonicalSongResolver`] and progress
    /// callback.
    pub async fn deduplicate_songs_with_resolver<
        F: CanonicalJsonFetcher,
        P: FnMut(SongDedupProgress),
    >(
        &self,
        options: &SongDeduplicationOptions,
        mut resolver: Option<&mut CanonicalSongResolver<F>>,
        on_progress: &mut P,
    ) -> Result<SongDeduplicationReport, AppError> {
        let snapshots = self.repo.load_live_songs_for_dedup().await?;
        let songs_scanned = snapshots.len();
        let mut prepared: Vec<PreparedSong> = snapshots.into_iter().map(prepare_song).collect();
        let id_to_idx: HashMap<String, usize> =
            prepared.iter().enumerate().map(|(i, s)| (s.snapshot.id.clone(), i)).collect();

        let candidate_groups = build_candidate_groups(&prepared);
        let candidate_groups_found = candidate_groups.len();
        let after_offset = candidate_groups.into_iter().skip(options.offset);
        let selected_groups: Vec<Vec<usize>> = match options.limit {
            Some(cap) => after_offset.take(cap).collect(),
            None => after_offset.collect(),
        };
        let candidate_groups_processed = selected_groups.len();

        on_progress(SongDedupProgress {
            songs_scanned,
            groups_found: candidate_groups_found,
            offset: options.offset,
            groups_total: candidate_groups_processed,
            groups_done: 0,
            current_label: None,
            outcome: None,
        });

        let mut state = DedupRunState::default();
        for (group_num, raw_group) in selected_groups.iter().enumerate() {
            let live_group = resolve_live_group(raw_group, &state.merged_idx_to_survivor);
            let outcome = self
                .process_candidate_group(
                    &mut prepared,
                    &id_to_idx,
                    &live_group,
                    options,
                    resolver.as_deref_mut(),
                    &mut state,
                )
                .await?;

            let post_group = resolve_live_group(raw_group, &state.merged_idx_to_survivor);
            let label = best_group_label(&prepared, &post_group);

            on_progress(SongDedupProgress {
                songs_scanned,
                groups_found: candidate_groups_found,
                offset: options.offset,
                groups_total: candidate_groups_processed,
                groups_done: group_num + 1,
                current_label: label,
                outcome: Some(outcome),
            });
        }

        let lookup_errors = resolver.as_ref().map_or(0, |r| r.lookup_errors());
        sort_merged_groups(&mut state.merged_groups);
        let unresolved_groups = build_final_unresolved_groups(
            &prepared,
            &state.unresolved_group_indices,
            &state.merged_idx_to_survivor,
        );

        Ok(SongDeduplicationReport {
            dry_run: options.dry_run,
            offline: options.offline,
            songs_scanned,
            offset: options.offset,
            candidate_groups_found,
            candidate_groups_processed,
            groups_merged: state.groups_merged,
            duplicates_folded: state.duplicates_folded,
            identifiers_persisted: state.identifiers_persisted,
            metadata_updated: state.metadata_updated,
            lookup_errors,
            unresolved_candidate_groups: unresolved_groups.len(),
            merged_groups: state.merged_groups,
            unresolved_groups,
        })
    }

    async fn process_candidate_group<F: CanonicalJsonFetcher>(
        &self,
        prepared: &mut [PreparedSong],
        id_to_idx: &HashMap<String, usize>,
        live_group: &[usize],
        options: &SongDeduplicationOptions,
        mut resolver: Option<&mut CanonicalSongResolver<F>>,
        state: &mut DedupRunState,
    ) -> Result<SongDedupGroupOutcome, AppError> {
        if live_group.len() < 2 {
            return Ok(SongDedupGroupOutcome::AlreadyMerged);
        }

        let mut resolved_map = init_resolved_map(prepared, live_group);
        let mut raw_new_idents: Vec<SongDedupIdentifierOp> = Vec::new();
        let backfill_deltas = if !options.offline
            && let Some(res) = resolver.as_deref_mut()
        {
            backfill_group_spotify_meta(prepared, live_group, res).await
        } else {
            Vec::new()
        };

        if !group_has_compatible_pair(prepared, live_group) {
            let metadata_updates =
                build_group_metadata_updates(prepared, &backfill_deltas, &HashMap::new());
            let group_plan = SongDedupApplyPlan {
                merges: Vec::new(),
                canonical_identifiers: Vec::new(),
                metadata_updates,
            };
            self.apply_or_count_group_plan(&group_plan, options.dry_run, state).await?;
            apply_group_commit_to_memory(prepared, id_to_idx, state, &group_plan);
            return Ok(SongDedupGroupOutcome::DistinctVersions);
        }

        if !options.offline
            && let Some(res) = resolver
        {
            resolve_group_canonical_ids_online(
                prepared,
                live_group,
                res,
                &mut resolved_map,
                &mut raw_new_idents,
            )
            .await;
        }

        let confirmation_indices = expand_with_existing_canonical_owners(
            prepared,
            live_group,
            &state.merged_idx_to_survivor,
            &mut resolved_map,
        );
        let confirmed = build_confirmed_merges(
            prepared,
            &confirmation_indices,
            live_group,
            &resolved_map,
            !options.offline,
        );
        let canonical_identifiers = canonicalize_new_identifiers(
            prepared,
            &state.merged_idx_to_survivor,
            raw_new_idents,
            &confirmed.merged_id_to_survivor,
        );
        let metadata_updates = build_group_metadata_updates(
            prepared,
            &backfill_deltas,
            &confirmed.merged_idx_to_survivor,
        );

        let group_plan = SongDedupApplyPlan {
            merges: confirmed.merge_ops,
            canonical_identifiers,
            metadata_updates,
        };
        self.apply_or_count_group_plan(&group_plan, options.dry_run, state).await?;
        apply_group_commit_to_memory(prepared, id_to_idx, state, &group_plan);

        let remaining_live = resolve_live_group(live_group, &state.merged_idx_to_survivor);
        let unresolved_remaining =
            if remaining_live.len() >= 2 && group_has_compatible_pair(prepared, &remaining_live) {
                let count = remaining_live.len();
                state.unresolved_group_indices.push(remaining_live);
                count
            } else {
                0
            };

        if let Some(outcome) = build_merged_outcome(&confirmed.merged_groups, unresolved_remaining)
        {
            state.merged_groups.extend(confirmed.merged_groups);
            Ok(outcome)
        } else {
            Ok(SongDedupGroupOutcome::Unresolved)
        }
    }

    async fn apply_or_count_group_plan(
        &self,
        plan: &SongDedupApplyPlan,
        dry_run: bool,
        state: &mut DedupRunState,
    ) -> Result<(), AppError> {
        if dry_run {
            let dups: usize = plan.merges.iter().map(|m| m.duplicate_ids.len()).sum();
            state.groups_merged += plan.merges.len();
            state.duplicates_folded += dups;
            state.identifiers_persisted += plan.canonical_identifiers.len();
            state.metadata_updated += plan.metadata_updates.len();
        } else {
            let applied = self.repo.apply_song_dedup_plan(plan).await?;
            state.groups_merged += applied.groups_merged;
            state.duplicates_folded += applied.duplicates_folded;
            state.identifiers_persisted += applied.identifiers_persisted;
            state.metadata_updated += applied.metadata_updated;
        }
        Ok(())
    }
}

struct NoopFetcher;

impl CanonicalJsonFetcher for NoopFetcher {
    fn fetch_json_text<'a>(
        &'a self,
        _url: &'a url::Url,
        _max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>> {
        Box::pin(async { Err(CanonicalFetchError::NotFound) })
    }
}

fn follow_idx(merged_idx_to_survivor: &HashMap<usize, usize>, mut idx: usize) -> usize {
    for _ in 0..MAX_MERGE_CHAIN_HOPS {
        let Some(&next) = merged_idx_to_survivor.get(&idx) else {
            break;
        };
        if next == idx {
            break;
        }
        idx = next;
    }
    idx
}

fn follow_id<'a>(merged_id_to_survivor: &'a HashMap<String, String>, mut id: &'a str) -> &'a str {
    for _ in 0..MAX_MERGE_CHAIN_HOPS {
        let Some(next) = merged_id_to_survivor.get(id) else {
            break;
        };
        if next == id {
            break;
        }
        id = next.as_str();
    }
    id
}

fn resolve_live_group(
    group: &[usize],
    merged_idx_to_survivor: &HashMap<usize, usize>,
) -> Vec<usize> {
    let mut seen: HashSet<usize> = HashSet::new();
    let mut live: Vec<usize> = Vec::new();
    for &idx in group {
        let rep = follow_idx(merged_idx_to_survivor, idx);
        if seen.insert(rep) {
            live.push(rep);
        }
    }
    live
}

fn format_group_label(song: &PreparedSong) -> String {
    let s = &song.snapshot;
    s.creators
        .first()
        .map(|a| a.trim())
        .filter(|a| !a.is_empty())
        .map_or_else(|| s.title.clone(), |artist| format!("{artist} — {}", s.title))
}

fn best_group_label(prepared: &[PreparedSong], indices: &[usize]) -> Option<String> {
    indices
        .iter()
        .copied()
        .min_by(|&a, &b| survivor_sort_key(&prepared[a]).cmp(&survivor_sort_key(&prepared[b])))
        .map(|idx| format_group_label(&prepared[idx]))
}

fn build_merged_outcome(
    merged_groups: &[SongMergedGroupReport],
    unresolved_remaining: usize,
) -> Option<SongDedupGroupOutcome> {
    if merged_groups.is_empty() {
        return None;
    }
    let mut reasons: Vec<SongMatchReason> = Vec::new();
    let mut duplicates_folded = 0usize;
    for group in merged_groups {
        if !reasons.contains(&group.match_reason) {
            reasons.push(group.match_reason);
        }
        duplicates_folded += group.duplicates.len();
    }
    Some(SongDedupGroupOutcome::Merged {
        reasons,
        groups_merged: merged_groups.len(),
        duplicates_folded,
        unresolved_remaining,
    })
}

fn build_final_unresolved_groups(
    prepared: &[PreparedSong],
    unresolved_group_indices: &[Vec<usize>],
    merged_idx_to_survivor: &HashMap<usize, usize>,
) -> Vec<SongUnresolvedGroupReport> {
    let mut seen_groups: HashSet<Vec<usize>> = HashSet::new();
    let mut reports: Vec<SongUnresolvedGroupReport> = Vec::new();
    for group in unresolved_group_indices {
        let live = resolve_live_group(group, merged_idx_to_survivor);
        if live.len() < 2 || !group_has_compatible_pair(prepared, &live) {
            continue;
        }
        let mut dedup_key = live.clone();
        dedup_key.sort_unstable();
        if !seen_groups.insert(dedup_key) {
            continue;
        }
        reports.push(SongUnresolvedGroupReport {
            members: live.into_iter().map(|idx| summarize_member(&prepared[idx], None)).collect(),
        });
    }
    reports
}

fn init_resolved_map(
    prepared: &[PreparedSong],
    live_group: &[usize],
) -> HashMap<usize, ResolvedSongState> {
    live_group
        .iter()
        .map(|&idx| {
            let song = &prepared[idx];
            (
                idx,
                ResolvedSongState {
                    canonical_mbid: song.stored_mbids.iter().next().cloned(),
                    all_mbids: song.stored_mbids.clone(),
                    all_isrcs: song.stored_isrcs.clone(),
                    used_remaster_hop: false,
                },
            )
        })
        .collect()
}

fn sort_merged_groups(merged_groups: &mut [SongMergedGroupReport]) {
    merged_groups.sort_by(|a, b| {
        let ka = (
            a.survivor.artists.first().map_or_default(|s| s.to_lowercase()),
            a.survivor.title.to_lowercase(),
            a.survivor.id.as_str(),
        );
        let kb = (
            b.survivor.artists.first().map_or_default(|s| s.to_lowercase()),
            b.survivor.title.to_lowercase(),
            b.survivor.id.as_str(),
        );
        ka.cmp(&kb)
    });
}

async fn backfill_group_spotify_meta<F: CanonicalJsonFetcher>(
    prepared: &mut [PreparedSong],
    group: &[usize],
    resolver: &mut CanonicalSongResolver<F>,
) -> Vec<SpotifyBackfillDelta> {
    let mut deltas = Vec::new();
    for &idx in group {
        let needs_meta = prepared[idx].snapshot.duration_ms.is_none()
            || prepared[idx].snapshot.release_year.is_none();
        let chosen_uri = prepared[idx].primary_spotify_uri().map(ToOwned::to_owned);
        if needs_meta
            && let Some(uri) = chosen_uri
            && let Some(meta) = resolver.fetch_spotify_track_meta(&uri).await
        {
            let mut newly_filled_duration_ms = None;
            let mut newly_filled_release_year = None;
            if prepared[idx].snapshot.duration_ms.is_none()
                && let Some(ms) = meta.duration_ms.filter(|&ms| ms > 0)
            {
                prepared[idx].snapshot.duration_ms = Some(ms);
                newly_filled_duration_ms = Some(ms);
            }
            if prepared[idx].snapshot.release_year.is_none()
                && let Some(yr) = meta.release_year.filter(|yr| (1900..=2100).contains(yr))
            {
                prepared[idx].snapshot.release_year = Some(yr);
                newly_filled_release_year = Some(yr);
            }
            if newly_filled_duration_ms.is_some() || newly_filled_release_year.is_some() {
                deltas.push(SpotifyBackfillDelta {
                    idx,
                    duration_ms: newly_filled_duration_ms,
                    release_year: newly_filled_release_year,
                });
            }
        }
    }
    deltas
}

async fn resolve_group_canonical_ids_online<F: CanonicalJsonFetcher>(
    prepared: &[PreparedSong],
    group: &[usize],
    resolver: &mut CanonicalSongResolver<F>,
    resolved_map: &mut HashMap<usize, ResolvedSongState>,
    new_ident_ops: &mut Vec<SongDedupIdentifierOp>,
) {
    // Fast pass: check if all members already share a stored canonical MBID or ISRC.
    if group_already_unified_by_canonical_id(group, resolved_map) {
        return;
    }

    // Phase 1 (fast, ~0.3s, cached per group): Deezer ISRC lookup for members without stored IDs.
    let mut deezer_confirmed: HashMap<usize, String> = HashMap::new();
    let mut deezer_candidates: HashMap<usize, Vec<String>> = HashMap::new();
    for &idx in group {
        let song = &prepared[idx];
        if !song.stored_mbids.is_empty() || !song.stored_isrcs.is_empty() {
            continue;
        }
        let existing_mbids: Vec<String> = song.stored_mbids.iter().cloned().collect();
        let existing_isrcs: Vec<String> = song.stored_isrcs.iter().cloned().collect();
        let query = SongLookupQuery {
            title: &song.snapshot.title,
            primary_artist: song.snapshot.creators.first().map(String::as_str),
            album_titles: &song.snapshot.album_titles,
            duration_ms: song.snapshot.duration_ms,
            existing_mbids: &existing_mbids,
            existing_isrcs: &existing_isrcs,
        };
        let dz = resolver.resolve_deezer(&query).await;
        if let Some(isrc) = dz.confirmed_isrc {
            if let Some(state) = resolved_map.get_mut(&idx) {
                state.all_isrcs.insert(isrc.clone());
            }
            new_ident_ops.push(SongDedupIdentifierOp {
                entry_id: song.snapshot.id.clone(),
                scheme: "isrc".to_owned(),
                value: isrc.clone(),
            });
            deezer_confirmed.insert(idx, isrc);
        } else if !dz.candidate_isrcs.is_empty() {
            deezer_candidates.insert(idx, dz.candidate_isrcs);
        }
    }

    // If fast Deezer ISRCs already unified the entire candidate group, skip slow MusicBrainz calls!
    if group_already_unified_by_canonical_id(group, resolved_map) {
        return;
    }

    // Phase 2 (MusicBrainz WS/2, 1 req/sec): only invoked for groups with differing remaster ISRCs,
    // ambiguous Deezer releases (e.g. standard + deluxe), or missing Deezer hits.
    for &idx in group {
        let song = &prepared[idx];
        let existing_mbids: Vec<String> = song.stored_mbids.iter().cloned().collect();
        let existing_isrcs: Vec<String> = song.stored_isrcs.iter().cloned().collect();
        let confirmed_extra: Vec<String> =
            deezer_confirmed.get(&idx).cloned().into_iter().collect();
        let ambiguous_extra: &[String] = deezer_candidates.get(&idx).map_or(&[], Vec::as_slice);
        let query = SongLookupQuery {
            title: &song.snapshot.title,
            primary_artist: song.snapshot.creators.first().map(String::as_str),
            album_titles: &song.snapshot.album_titles,
            duration_ms: song.snapshot.duration_ms,
            existing_mbids: &existing_mbids,
            existing_isrcs: &existing_isrcs,
        };
        if let Some(resolved) =
            resolver.resolve_via_musicbrainz(&query, &confirmed_extra, ambiguous_extra).await
            && let Some(state) = resolved_map.get_mut(&idx)
        {
            if resolved.remaster_hop_count > 0 {
                state.used_remaster_hop = true;
            }
            if let Some(mbid) = resolved.canonical_mbid {
                new_ident_ops.push(SongDedupIdentifierOp {
                    entry_id: song.snapshot.id.clone(),
                    scheme: "musicbrainz_recording".to_owned(),
                    value: mbid.clone(),
                });
                state.all_mbids.insert(mbid.clone());
                state.canonical_mbid = Some(mbid);
            }
            for isrc in resolved.isrcs {
                new_ident_ops.push(SongDedupIdentifierOp {
                    entry_id: song.snapshot.id.clone(),
                    scheme: "isrc".to_owned(),
                    value: isrc.clone(),
                });
                state.all_isrcs.insert(isrc);
            }
            if group_already_unified_by_canonical_id(group, resolved_map) {
                break;
            }
        }
    }
}

/// Returns `true` when every member of `group` already shares at least one common canonical MBID
/// or ISRC (allowing us to skip unnecessary 1 req/sec `MusicBrainz` calls).
fn group_already_unified_by_canonical_id(
    group: &[usize],
    resolved_map: &HashMap<usize, ResolvedSongState>,
) -> bool {
    let Some((&first_idx, rest)) = group.split_first() else {
        return true;
    };
    let Some(first) = resolved_map.get(&first_idx) else {
        return false;
    };
    let mut common_mbids: BTreeSet<&str> = first.all_mbids.iter().map(String::as_str).collect();
    let mut common_isrcs: BTreeSet<&str> = first.all_isrcs.iter().map(String::as_str).collect();
    for &idx in rest {
        let Some(state) = resolved_map.get(&idx) else {
            return false;
        };
        common_mbids.retain(|id| state.all_mbids.contains(*id));
        common_isrcs.retain(|id| state.all_isrcs.contains(*id));
        if common_mbids.is_empty() && common_isrcs.is_empty() {
            return false;
        }
    }
    !common_mbids.is_empty() || !common_isrcs.is_empty()
}

fn expand_with_existing_canonical_owners(
    prepared: &[PreparedSong],
    candidate_indices: &[usize],
    merged_idx_to_survivor: &HashMap<usize, usize>,
    resolved_map: &mut HashMap<usize, ResolvedSongState>,
) -> Vec<usize> {
    let mut mbid_owners: HashMap<&str, Vec<usize>> = HashMap::new();
    let mut isrc_owners: HashMap<&str, Vec<usize>> = HashMap::new();
    for (idx, song) in prepared.iter().enumerate() {
        if merged_idx_to_survivor.contains_key(&idx) {
            continue;
        }
        for mbid in &song.stored_mbids {
            mbid_owners.entry(mbid.as_str()).or_default().push(idx);
        }
        for isrc in &song.stored_isrcs {
            isrc_owners.entry(isrc.as_str()).or_default().push(idx);
        }
    }

    let mut all_indices: BTreeSet<usize> = candidate_indices.iter().copied().collect();
    let mut extras: Vec<usize> = Vec::new();
    for &idx in candidate_indices {
        let Some(state) = resolved_map.get(&idx) else {
            continue;
        };
        for mbid in &state.all_mbids {
            if let Some(owners) = mbid_owners.get(mbid.as_str()) {
                for &owner in owners {
                    if all_indices.insert(owner) {
                        extras.push(owner);
                    }
                }
            }
        }
        for isrc in &state.all_isrcs {
            if let Some(owners) = isrc_owners.get(isrc.as_str()) {
                for &owner in owners {
                    if all_indices.insert(owner) {
                        extras.push(owner);
                    }
                }
            }
        }
    }

    for extra_idx in extras {
        let song = &prepared[extra_idx];
        resolved_map.insert(
            extra_idx,
            ResolvedSongState {
                canonical_mbid: song.stored_mbids.iter().next().cloned(),
                all_mbids: song.stored_mbids.clone(),
                all_isrcs: song.stored_isrcs.clone(),
                used_remaster_hop: false,
            },
        );
    }

    all_indices.into_iter().collect()
}

fn canonicalize_new_identifiers(
    prepared: &[PreparedSong],
    prior_merged_idx_to_survivor: &HashMap<usize, usize>,
    raw_ops: Vec<SongDedupIdentifierOp>,
    group_merged_id_to_survivor: &HashMap<String, String>,
) -> Vec<SongDedupIdentifierOp> {
    let mut existing_owners: HashSet<(String, String)> = HashSet::new();
    for (idx, song) in prepared.iter().enumerate() {
        if prior_merged_idx_to_survivor.contains_key(&idx) {
            continue;
        }
        for ident in &song.snapshot.identifiers {
            existing_owners.insert((ident.scheme.clone(), ident.value.clone()));
        }
    }

    let mut planned_claims: HashSet<(String, String)> = HashSet::new();
    let mut deduped: Vec<SongDedupIdentifierOp> = Vec::new();
    for op in raw_ops {
        let target_id =
            group_merged_id_to_survivor.get(&op.entry_id).unwrap_or(&op.entry_id).clone();
        let key = (op.scheme.clone(), op.value.clone());
        if existing_owners.contains(&key) || !planned_claims.insert(key) {
            continue;
        }
        deduped.push(SongDedupIdentifierOp {
            entry_id: target_id,
            scheme: op.scheme,
            value: op.value,
        });
    }
    deduped
}

fn build_group_metadata_updates(
    prepared: &[PreparedSong],
    deltas: &[SpotifyBackfillDelta],
    merged_idx_to_survivor: &HashMap<usize, usize>,
) -> Vec<SongDedupMetadataOp> {
    let mut order: Vec<usize> = Vec::new();
    let mut by_idx: HashMap<usize, (Option<u64>, Option<i32>)> = HashMap::new();

    for delta in deltas {
        if merged_idx_to_survivor.contains_key(&delta.idx) {
            continue;
        }
        let song = &prepared[delta.idx];
        let duration_ms =
            delta.duration_ms.filter(|&ms| ms > 0 && song.persisted_duration_ms.is_none());
        let release_year = delta
            .release_year
            .filter(|yr| (1900..=2100).contains(yr) && song.persisted_release_year.is_none());
        if duration_ms.is_none() && release_year.is_none() {
            continue;
        }
        let entry = by_idx.entry(delta.idx).or_insert_with(|| {
            order.push(delta.idx);
            (None, None)
        });
        if entry.0.is_none() {
            entry.0 = duration_ms;
        }
        if entry.1.is_none() {
            entry.1 = release_year;
        }
    }

    for delta in deltas {
        let Some(&survivor_idx) = merged_idx_to_survivor.get(&delta.idx) else {
            continue;
        };
        let Some(dup_duration_ms) = delta.duration_ms.filter(|&ms| ms > 0) else {
            continue;
        };
        if prepared[survivor_idx].persisted_duration_ms.is_some() {
            continue;
        }
        let entry = by_idx.entry(survivor_idx).or_insert_with(|| {
            order.push(survivor_idx);
            (None, None)
        });
        if entry.0.is_none() {
            entry.0 = Some(dup_duration_ms);
        }
    }

    order
        .into_iter()
        .filter_map(|idx| {
            let (duration_ms, release_year) = by_idx.remove(&idx)?;
            (duration_ms.is_some() || release_year.is_some()).then(|| SongDedupMetadataOp {
                entry_id: prepared[idx].snapshot.id.clone(),
                duration_ms,
                release_year,
            })
        })
        .collect()
}

fn apply_group_commit_to_memory(
    prepared: &mut [PreparedSong],
    id_to_idx: &HashMap<String, usize>,
    state: &mut DedupRunState,
    plan: &SongDedupApplyPlan,
) {
    for meta in &plan.metadata_updates {
        let target_id = follow_id(&state.merged_id_to_survivor, &meta.entry_id);
        let Some(&target_idx) = id_to_idx.get(target_id) else {
            continue;
        };
        let target = &mut prepared[target_idx];
        if target.persisted_duration_ms.is_none()
            && let Some(ms) = meta.duration_ms.filter(|&ms| ms > 0)
        {
            target.persisted_duration_ms = Some(ms);
            if target.snapshot.duration_ms.is_none() {
                target.snapshot.duration_ms = Some(ms);
            }
        }
        if target.persisted_release_year.is_none()
            && let Some(yr) = meta.release_year.filter(|yr| (1900..=2100).contains(yr))
        {
            target.persisted_release_year = Some(yr);
            if target.snapshot.release_year.is_none() {
                target.snapshot.release_year = Some(yr);
            }
        }
    }

    for op in &plan.merges {
        let Some(&survivor_idx) = id_to_idx.get(&op.canonical_id) else {
            continue;
        };
        for dup_id in &op.duplicate_ids {
            let Some(&dup_idx) = id_to_idx.get(dup_id) else {
                continue;
            };
            if dup_idx == survivor_idx {
                continue;
            }
            state.merged_idx_to_survivor.insert(dup_idx, survivor_idx);
            state.merged_id_to_survivor.insert(dup_id.clone(), op.canonical_id.clone());
            fold_prepared_duplicate_in_memory(prepared, dup_idx, survivor_idx);
        }
        if let Some(ref pref) = op.preferred_spotify_uri {
            prepared[survivor_idx].snapshot.preferred_spotify_uri = Some(pref.clone());
        }
    }

    for ident in &plan.canonical_identifiers {
        let target_id = follow_id(&state.merged_id_to_survivor, &ident.entry_id);
        let Some(&target_idx) = id_to_idx.get(target_id) else {
            continue;
        };
        let target = &mut prepared[target_idx];
        if !target
            .snapshot
            .identifiers
            .iter()
            .any(|e| e.scheme == ident.scheme && e.value == ident.value)
        {
            target
                .snapshot
                .identifiers
                .push(EntryIdentifier { scheme: ident.scheme.clone(), value: ident.value.clone() });
        }
        match ident.scheme.as_str() {
            "musicbrainz_recording" => {
                if let Some(norm) = normalize_musicbrainz_id(&ident.value, "recording") {
                    target.stored_mbids.insert(norm);
                }
            }
            "isrc" => {
                if let Some(norm) = normalize_isrc(&ident.value) {
                    target.stored_isrcs.insert(norm);
                }
            }
            _ => {}
        }
    }
}

fn fold_prepared_duplicate_in_memory(
    prepared: &mut [PreparedSong],
    dup_idx: usize,
    survivor_idx: usize,
) {
    let dup_mbids = prepared[dup_idx].stored_mbids.clone();
    let dup_isrcs = prepared[dup_idx].stored_isrcs.clone();
    let dup_spotify_uris = prepared[dup_idx].spotify_uris.clone();
    let dup_album_titles = prepared[dup_idx].snapshot.album_titles.clone();
    let dup_identifiers = prepared[dup_idx].snapshot.identifiers.clone();
    let dup_play_count = prepared[dup_idx].snapshot.play_count;
    let dup_activity_count = prepared[dup_idx].snapshot.activity_count;
    let dup_persisted_duration_ms = prepared[dup_idx].persisted_duration_ms;
    let dup_persisted_release_year = prepared[dup_idx].persisted_release_year;

    let survivor = &mut prepared[survivor_idx];
    survivor.stored_mbids.extend(dup_mbids);
    survivor.stored_isrcs.extend(dup_isrcs);
    survivor.spotify_uris.extend(dup_spotify_uris);
    survivor.spotify_uris.sort();
    survivor.spotify_uris.dedup();
    survivor.snapshot.album_titles.extend(dup_album_titles);
    survivor.snapshot.album_titles.sort();
    survivor.snapshot.album_titles.dedup();
    for ident in dup_identifiers {
        if !survivor
            .snapshot
            .identifiers
            .iter()
            .any(|e| e.scheme == ident.scheme && e.value == ident.value)
        {
            survivor.snapshot.identifiers.push(ident);
        }
    }
    survivor.snapshot.play_count = survivor.snapshot.play_count.saturating_add(dup_play_count);
    survivor.snapshot.activity_count =
        survivor.snapshot.activity_count.saturating_add(dup_activity_count);
    if survivor.persisted_duration_ms.is_none() {
        survivor.persisted_duration_ms = dup_persisted_duration_ms;
    }
    if survivor.snapshot.duration_ms.is_none() {
        survivor.snapshot.duration_ms = dup_persisted_duration_ms;
    }
    if survivor.persisted_release_year.is_none() {
        survivor.persisted_release_year = dup_persisted_release_year;
    }
    if survivor.snapshot.release_year.is_none() {
        survivor.snapshot.release_year = dup_persisted_release_year;
    }
}

fn prepare_song(snapshot: SongDedupSnapshot) -> PreparedSong {
    let mut stored_mbids = BTreeSet::new();
    let mut stored_isrcs = BTreeSet::new();
    let mut spotify_uris = Vec::new();

    for ident in &snapshot.identifiers {
        let scheme = normalize_identifier_scheme(&ident.scheme);
        match scheme.as_str() {
            "musicbrainz_recording" => {
                if let Some(norm) = normalize_musicbrainz_id(&ident.value, "recording") {
                    stored_mbids.insert(norm);
                }
            }
            "isrc" => {
                if let Some(norm) = normalize_isrc(&ident.value) {
                    stored_isrcs.insert(norm);
                }
            }
            "spotify" => {
                spotify_uris.push(ident.value.clone());
            }
            _ => {}
        }
    }
    spotify_uris.sort();
    spotify_uris.dedup();
    let version_markers = song_version_markers(&snapshot.title, None);
    let persisted_duration_ms = snapshot.duration_ms;
    let persisted_release_year = snapshot.release_year;

    PreparedSong {
        snapshot,
        persisted_duration_ms,
        persisted_release_year,
        stored_mbids,
        stored_isrcs,
        spotify_uris,
        version_markers,
    }
}

fn build_candidate_groups(songs: &[PreparedSong]) -> Vec<Vec<usize>> {
    let mut dsu = DisjointSet::new(songs.len());
    let mut by_mbid: HashMap<&str, usize> = HashMap::new();
    let mut by_isrc: HashMap<&str, usize> = HashMap::new();
    let mut by_artist_title: HashMap<(String, String), usize> = HashMap::new();

    for (idx, song) in songs.iter().enumerate() {
        for mbid in &song.stored_mbids {
            if let Some(&first) = by_mbid.get(mbid.as_str()) {
                dsu.union(first, idx);
            } else {
                by_mbid.insert(mbid.as_str(), idx);
            }
        }
        for isrc in &song.stored_isrcs {
            if let Some(&first) = by_isrc.get(isrc.as_str()) {
                dsu.union(first, idx);
            } else {
                by_isrc.insert(isrc.as_str(), idx);
            }
        }
        if let Some(primary_artist) = song.snapshot.creators.first()
            && let Some(key) = normalize_song_candidate_key(primary_artist, &song.snapshot.title)
        {
            if let Some(&first) = by_artist_title.get(&key) {
                dsu.union(first, idx);
            } else {
                by_artist_title.insert(key, idx);
            }
        }
    }

    let mut grouped: BTreeMap<usize, Vec<usize>> = BTreeMap::new();
    for idx in 0..songs.len() {
        let root = dsu.find(idx);
        grouped.entry(root).or_default().push(idx);
    }

    let mut multi: Vec<Vec<usize>> = grouped
        .into_values()
        .filter(|members| members.len() >= 2 && group_has_compatible_pair(songs, members))
        .collect();
    multi.sort_by(|a, b| {
        let sa = &songs[a[0]].snapshot;
        let sb = &songs[b[0]].snapshot;
        let ka = (
            sa.creators.first().map_or_default(|s| s.to_lowercase()),
            sa.title.to_lowercase(),
            sa.id.as_str(),
        );
        let kb = (
            sb.creators.first().map_or_default(|s| s.to_lowercase()),
            sb.title.to_lowercase(),
            sb.id.as_str(),
        );
        ka.cmp(&kb)
    });
    multi
}

fn group_has_compatible_pair(songs: &[PreparedSong], members: &[usize]) -> bool {
    for i in 0..members.len() {
        for j in (i + 1)..members.len() {
            let a = &songs[members[i]];
            let b = &songs[members[j]];
            if a.version_markers == b.version_markers
                && durations_compatible(a.snapshot.duration_ms, b.snapshot.duration_ms)
            {
                return true;
            }
        }
    }
    false
}

fn build_confirmed_merges(
    songs: &[PreparedSong],
    confirmation_indices: &[usize],
    selected_indices: &[usize],
    resolved_map: &HashMap<usize, ResolvedSongState>,
    allow_exact_title_duration_fallback: bool,
) -> ConfirmedMergesOutput {
    let mut index_to_pos: HashMap<usize, usize> =
        HashMap::with_capacity(confirmation_indices.len());
    for (pos, &song_idx) in confirmation_indices.iter().enumerate() {
        index_to_pos.insert(song_idx, pos);
    }

    let mut dsu = DisjointSet::new(confirmation_indices.len());
    let mut component_members: HashMap<usize, Vec<usize>> =
        (0..confirmation_indices.len()).map(|pos| (pos, vec![confirmation_indices[pos]])).collect();

    union_canonical_id_buckets(
        songs,
        confirmation_indices,
        resolved_map,
        &index_to_pos,
        &mut dsu,
        &mut component_members,
    );

    if allow_exact_title_duration_fallback {
        union_exact_title_duration_buckets(
            songs,
            selected_indices,
            resolved_map,
            &index_to_pos,
            &mut dsu,
            &mut component_members,
        );
    }

    let mut components: BTreeMap<usize, Vec<usize>> = BTreeMap::new();
    for (pos, &song_idx) in confirmation_indices.iter().enumerate() {
        let root = dsu.find(pos);
        components.entry(root).or_default().push(song_idx);
    }

    let mut merged_groups: Vec<SongMergedGroupReport> = Vec::new();
    let mut merge_ops: Vec<SongDedupMergeOp> = Vec::new();
    let mut idx_to_survivor: HashMap<usize, usize> = HashMap::new();
    let mut entry_id_to_survivor: HashMap<String, String> = HashMap::new();

    for mut members in components.into_values() {
        if members.len() < 2 {
            continue;
        }
        members.sort_by(|&a, &b| survivor_sort_key(&songs[a]).cmp(&survivor_sort_key(&songs[b])));
        let survivor_idx = members[0];
        let dup_indices = &members[1..];
        let survivor_id = songs[survivor_idx].snapshot.id.clone();

        let (match_reason, canonical_mbid, shared_isrcs) =
            classify_group_match(&members, songs, resolved_map);
        let preferred_spotify_uri = pick_most_played_spotify_uri(&members, survivor_idx, songs);

        for &idx in dup_indices {
            idx_to_survivor.insert(idx, survivor_idx);
            entry_id_to_survivor.insert(songs[idx].snapshot.id.clone(), survivor_id.clone());
        }

        merge_ops.push(SongDedupMergeOp {
            canonical_id: survivor_id,
            duplicate_ids: dup_indices.iter().map(|&i| songs[i].snapshot.id.clone()).collect(),
            preferred_spotify_uri: preferred_spotify_uri.clone(),
        });

        merged_groups.push(SongMergedGroupReport {
            match_reason,
            canonical_mbid,
            shared_isrcs,
            preferred_spotify_uri,
            survivor: summarize_member(&songs[survivor_idx], resolved_map.get(&survivor_idx)),
            duplicates: dup_indices
                .iter()
                .map(|&i| summarize_member(&songs[i], resolved_map.get(&i)))
                .collect(),
        });
    }

    ConfirmedMergesOutput {
        merged_groups,
        merge_ops,
        merged_idx_to_survivor: idx_to_survivor,
        merged_id_to_survivor: entry_id_to_survivor,
    }
}

fn union_canonical_id_buckets(
    songs: &[PreparedSong],
    confirmation_indices: &[usize],
    resolved_map: &HashMap<usize, ResolvedSongState>,
    index_to_pos: &HashMap<usize, usize>,
    dsu: &mut DisjointSet,
    component_members: &mut HashMap<usize, Vec<usize>>,
) {
    let mut by_mbid: BTreeMap<&str, Vec<usize>> = BTreeMap::new();
    let mut by_isrc: BTreeMap<&str, Vec<usize>> = BTreeMap::new();
    for &song_idx in confirmation_indices {
        let Some(state) = resolved_map.get(&song_idx) else {
            continue;
        };
        for mbid in &state.all_mbids {
            by_mbid.entry(mbid.as_str()).or_default().push(song_idx);
        }
        for isrc in &state.all_isrcs {
            by_isrc.entry(isrc.as_str()).or_default().push(song_idx);
        }
    }
    for bucket in by_mbid.values().chain(by_isrc.values()) {
        if bucket.len() < 2 {
            continue;
        }
        for i in 0..bucket.len() {
            for j in (i + 1)..bucket.len() {
                try_union_if_compatible(
                    songs,
                    index_to_pos,
                    dsu,
                    component_members,
                    bucket[i],
                    bucket[j],
                    None,
                );
            }
        }
    }
}

fn union_exact_title_duration_buckets(
    songs: &[PreparedSong],
    selected_indices: &[usize],
    resolved_map: &HashMap<usize, ResolvedSongState>,
    index_to_pos: &HashMap<usize, usize>,
    dsu: &mut DisjointSet,
    component_members: &mut HashMap<usize, Vec<usize>>,
) {
    let mut by_exact_title_duration: BTreeMap<(Vec<String>, String, u64), Vec<usize>> =
        BTreeMap::new();
    for &song_idx in selected_indices {
        let song = &songs[song_idx];
        if let Some(duration_ms) = song.snapshot.duration_ms.filter(|&ms| ms > 0)
            && let Some((creators, title)) =
                normalize_exact_song_key(&song.snapshot.creators, &song.snapshot.title)
        {
            by_exact_title_duration
                .entry((creators, title, duration_ms))
                .or_default()
                .push(song_idx);
        }
    }
    for bucket in by_exact_title_duration.values() {
        if bucket.len() < 2
            || bucket_has_canonical_contradiction(
                bucket,
                index_to_pos,
                dsu,
                component_members,
                resolved_map,
            )
        {
            continue;
        }
        for i in 0..bucket.len() {
            for j in (i + 1)..bucket.len() {
                try_union_if_compatible(
                    songs,
                    index_to_pos,
                    dsu,
                    component_members,
                    bucket[i],
                    bucket[j],
                    Some(resolved_map),
                );
            }
        }
    }
}

fn bucket_has_canonical_contradiction(
    bucket: &[usize],
    index_to_pos: &HashMap<usize, usize>,
    dsu: &mut DisjointSet,
    component_members: &HashMap<usize, Vec<usize>>,
    resolved_map: &HashMap<usize, ResolvedSongState>,
) -> bool {
    let mut roots: Vec<usize> = Vec::new();
    for &song_idx in bucket {
        if let Some(&pos) = index_to_pos.get(&song_idx) {
            let root = dsu.find(pos);
            if !roots.contains(&root) {
                roots.push(root);
            }
        }
    }
    for i in 0..roots.len() {
        for j in (i + 1)..roots.len() {
            if let (Some(members_a), Some(members_b)) =
                (component_members.get(&roots[i]), component_members.get(&roots[j]))
                && components_canonically_contradict(members_a, members_b, resolved_map)
            {
                return true;
            }
        }
    }
    false
}

fn components_canonically_contradict(
    members_a: &[usize],
    members_b: &[usize],
    resolved_map: &HashMap<usize, ResolvedSongState>,
) -> bool {
    let mut mbids_a: HashSet<&str> = HashSet::new();
    let mut isrcs_a: HashSet<&str> = HashSet::new();
    for &idx in members_a {
        if let Some(state) = resolved_map.get(&idx) {
            mbids_a.extend(state.all_mbids.iter().map(String::as_str));
            isrcs_a.extend(state.all_isrcs.iter().map(String::as_str));
        }
    }
    let mut mbids_b: HashSet<&str> = HashSet::new();
    let mut isrcs_b: HashSet<&str> = HashSet::new();
    for &idx in members_b {
        if let Some(state) = resolved_map.get(&idx) {
            mbids_b.extend(state.all_mbids.iter().map(String::as_str));
            isrcs_b.extend(state.all_isrcs.iter().map(String::as_str));
        }
    }
    let mbid_conflict = !mbids_a.is_empty() && !mbids_b.is_empty() && mbids_a.is_disjoint(&mbids_b);
    let isrc_conflict = !isrcs_a.is_empty() && !isrcs_b.is_empty() && isrcs_a.is_disjoint(&isrcs_b);
    mbid_conflict || isrc_conflict
}

fn try_union_if_compatible(
    songs: &[PreparedSong],
    index_to_pos: &HashMap<usize, usize>,
    dsu: &mut DisjointSet,
    component_members: &mut HashMap<usize, Vec<usize>>,
    a_idx: usize,
    b_idx: usize,
    reject_contradicting_canonical: Option<&HashMap<usize, ResolvedSongState>>,
) {
    let (Some(&pos_a), Some(&pos_b)) = (index_to_pos.get(&a_idx), index_to_pos.get(&b_idx)) else {
        return;
    };
    let root_a = dsu.find(pos_a);
    let root_b = dsu.find(pos_b);
    if root_a == root_b {
        return;
    }
    let (Some(members_a), Some(members_b)) =
        (component_members.get(&root_a), component_members.get(&root_b))
    else {
        return;
    };
    if let Some(resolved_map) = reject_contradicting_canonical
        && components_canonically_contradict(members_a, members_b, resolved_map)
    {
        return;
    }
    for &ma in members_a {
        for &mb in members_b {
            if songs[ma].version_markers != songs[mb].version_markers
                || !durations_compatible(
                    songs[ma].snapshot.duration_ms,
                    songs[mb].snapshot.duration_ms,
                )
            {
                return;
            }
        }
    }
    dsu.union(root_a, root_b);
    let new_root = dsu.find(root_a);
    let old_root = if new_root == root_a { root_b } else { root_a };
    if let Some(moved) = component_members.remove(&old_root)
        && let Some(target) = component_members.get_mut(&new_root)
    {
        target.extend(moved);
    }
}

fn classify_group_match(
    members: &[usize],
    songs: &[PreparedSong],
    resolved_map: &HashMap<usize, ResolvedSongState>,
) -> (SongMatchReason, Option<String>, Vec<String>) {
    let mut mbid_counts: BTreeMap<&str, usize> = BTreeMap::new();
    let mut isrc_counts: BTreeMap<&str, usize> = BTreeMap::new();
    let mut any_remaster_hop = false;
    let mut any_remaster_title = false;

    for &idx in members {
        if has_song_remaster_suffix(&songs[idx].snapshot.title) {
            any_remaster_title = true;
        }
        if let Some(state) = resolved_map.get(&idx) {
            if state.used_remaster_hop {
                any_remaster_hop = true;
            }
            for mbid in &state.all_mbids {
                *mbid_counts.entry(mbid.as_str()).or_insert(0) += 1;
            }
            for isrc in &state.all_isrcs {
                *isrc_counts.entry(isrc.as_str()).or_insert(0) += 1;
            }
        }
    }

    let shared_mbid = mbid_counts
        .into_iter()
        .filter(|&(_, count)| count >= 2)
        .max_by(|(a_id, a_cnt), (b_id, b_cnt)| a_cnt.cmp(b_cnt).then_with(|| b_id.cmp(a_id)))
        .map(|(id, _)| id.to_owned());

    let shared_isrcs: Vec<String> = isrc_counts
        .into_iter()
        .filter(|&(_, count)| count >= 2)
        .map(|(isrc, _)| isrc.to_owned())
        .collect();

    let reason = if shared_mbid.is_some() {
        if any_remaster_hop || any_remaster_title {
            SongMatchReason::MusicbrainzRemaster
        } else {
            SongMatchReason::MusicbrainzRecording
        }
    } else if !shared_isrcs.is_empty() {
        SongMatchReason::Isrc
    } else {
        SongMatchReason::ExactTitleDuration
    };

    (reason, shared_mbid, shared_isrcs)
}

fn pick_most_played_spotify_uri(
    members: &[usize],
    survivor_idx: usize,
    songs: &[PreparedSong],
) -> Option<String> {
    members
        .iter()
        .filter_map(|&idx| {
            let song = &songs[idx];
            let uri = song.primary_spotify_uri()?;
            Some((
                Reverse(song.snapshot.play_count),
                Reverse(song.snapshot.activity_count),
                idx != survivor_idx,
                uri,
            ))
        })
        .min()
        .map(|(_, _, _, uri)| uri.to_owned())
}

fn survivor_sort_key(
    song: &PreparedSong,
) -> (bool, i32, bool, bool, Reverse<usize>, Reverse<usize>, &str) {
    (
        has_song_remaster_suffix(&song.snapshot.title),
        song.snapshot.release_year.unwrap_or(i32::MAX),
        has_benign_edition_suffix(&song.snapshot.title),
        song.snapshot.album_titles.is_empty(),
        Reverse(song.snapshot.activity_count),
        Reverse(song.snapshot.play_count),
        song.snapshot.id.as_str(),
    )
}

fn summarize_member(
    song: &PreparedSong,
    resolved: Option<&ResolvedSongState>,
) -> SongDedupMemberSummary {
    let canonical_mbid = resolved
        .and_then(|r| r.canonical_mbid.clone())
        .or_else(|| song.stored_mbids.iter().next().cloned());
    let isrcs: Vec<String> = resolved.map_or_else(
        || song.stored_isrcs.iter().cloned().collect(),
        |r| r.all_isrcs.iter().cloned().collect(),
    );
    SongDedupMemberSummary {
        id: song.snapshot.id.clone(),
        title: song.snapshot.title.clone(),
        artists: song.snapshot.creators.clone(),
        release_year: song.snapshot.release_year,
        duration_ms: song.snapshot.duration_ms,
        spotify_uris: song.spotify_uris.clone(),
        canonical_mbid,
        isrcs,
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use serde_json::json;
    use url::Url;

    use super::*;
    use crate::{
        db::{Db, EntryIdentifier, UpsertEntryInput},
        domain::EntryKind,
    };

    struct MockFetcher {
        responses: HashMap<String, String>,
    }

    impl CanonicalJsonFetcher for MockFetcher {
        fn fetch_json_text<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>>
        {
            let res =
                self.responses.get(url.as_str()).cloned().ok_or(CanonicalFetchError::NotFound);
            Box::pin(async move { res })
        }
    }

    struct TrackingFetcher {
        responses: HashMap<String, String>,
        requested: std::sync::Arc<std::sync::Mutex<Vec<String>>>,
    }

    impl CanonicalJsonFetcher for TrackingFetcher {
        fn fetch_json_text<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>>
        {
            self.requested.lock().expect("lock").push(url.as_str().to_owned());
            let res =
                self.responses.get(url.as_str()).cloned().ok_or(CanonicalFetchError::NotFound);
            Box::pin(async move { res })
        }
    }

    fn spotify_embed_html(duration_ms: u64, release_iso: &str) -> String {
        format!(
            r#"<script id="__NEXT_DATA__">{{"props":{{"pageProps":{{"state":{{"data":{{"entity":{{"duration":{duration_ms},"releaseDate":{{"isoString":"{release_iso}"}}}}}}}}}}}}}}</script>"#
        )
    }

    fn deezer_search_url(query: &str) -> String {
        let mut url = Url::parse("https://api.deezer.com/search").expect("deezer url");
        url.query_pairs_mut().append_pair("q", query).append_pair("limit", "15");
        url.into()
    }

    async fn insert_song(
        db: &Db,
        title: &str,
        artist: &str,
        year: Option<i32>,
        duration_ms: Option<u64>,
        identifiers: Vec<EntryIdentifier>,
    ) -> String {
        let metadata = duration_ms.map(|ms| json!({ "duration_ms": ms }));
        db.catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: title.to_owned(),
                creators: vec![artist.to_owned()],
                release_year: year,
                identifiers,
                metadata,
                ..Default::default()
            })
            .await
            .expect("insert song")
            .id
    }

    fn beatles_mock_responses(orig_mbid: &str, remaster_mbid: &str) -> HashMap<String, String> {
        let mut responses = HashMap::new();
        responses.insert(
            "https://api.deezer.com/search?q=The+Beatles+Come+Together&limit=15".to_owned(),
            r#"{"data":[
                {"title":"Come Together","isrc":"GBAYE6900522","duration":259,"artist":{"name":"The Beatles"},"album":{"title":"Abbey Road"}},
                {"title":"Come Together (Remastered 2009)","isrc":"GBAYE0601690","duration":260,"artist":{"name":"The Beatles"},"album":{"title":"Abbey Road (Remastered 2009)"}}
            ]}"#.to_owned(),
        );
        responses.insert(
            "https://musicbrainz.org/ws/2/isrc/GBAYE6900522?inc=recording-rels+isrcs+artist-credits&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{orig_mbid}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"original studio mix","length":259000,"isrcs":["GBAYE6900522"],"relations":[]}}]}}"#
            ),
        );
        responses.insert(
            "https://musicbrainz.org/ws/2/isrc/GBAYE0601690?inc=recording-rels+isrcs+artist-credits&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{remaster_mbid}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"2009 remaster","length":260000,"isrcs":["GBAYE0601690"],"relations":[{{"type":"remaster","direction":"forward","recording":{{"id":"{orig_mbid}","title":"Come Together"}}}}]}}]}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{orig_mbid}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{orig_mbid}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"original studio mix","length":259000,"isrcs":["GBAYE6900522"],"relations":[]}}"#
            ),
        );
        responses
    }

    fn spotify_ident(uri: &str) -> Vec<EntryIdentifier> {
        vec![EntryIdentifier { scheme: "spotify".to_owned(), value: uri.to_owned() }]
    }

    async fn seed_beatles_and_indie_catalog(db: &Db) -> (String, String, String, String, String) {
        let album_id = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Abbey Road".to_owned(),
                creators: vec!["The Beatles".to_owned()],
                release_year: Some(1969),
                ..Default::default()
            })
            .await
            .expect("insert album")
            .id;
        let orig = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Come Together".to_owned(),
                creators: vec!["The Beatles".to_owned()],
                release_year: Some(1969),
                identifiers: spotify_ident("spotify:track:origtrack001"),
                metadata: Some(json!({ "duration_ms": 259_000 })),
                parent_collection_id: Some(album_id),
                ..Default::default()
            })
            .await
            .expect("insert orig song")
            .id;

        let remaster = insert_song(
            db,
            "Come Together - Remastered 2009",
            "The Beatles",
            Some(2009),
            Some(260_000),
            spotify_ident("spotify:track:remastertrack002"),
        )
        .await;
        let live = insert_song(
            db,
            "Come Together (Live)",
            "The Beatles",
            Some(1972),
            Some(262_000),
            spotify_ident("spotify:track:livetrack003"),
        )
        .await;
        let indie_a = insert_song(
            db,
            "Obscure Local Track",
            "Indie Band",
            Some(2023),
            Some(180_000),
            spotify_ident("spotify:track:indie001"),
        )
        .await;
        let indie_b = insert_song(
            db,
            "Obscure Local Track - 2024 Remaster",
            "Indie Band",
            Some(2024),
            Some(180_500),
            spotify_ident("spotify:track:indie002"),
        )
        .await;
        (orig, remaster, live, indie_a, indie_b)
    }

    #[tokio::test]
    async fn deduplicates_remaster_via_deezer_and_musicbrainz_with_exact_dry_run_counts() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let orig_mbid = "11111111-1111-1111-1111-111111111111";
        let remaster_mbid = "22222222-2222-2222-2222-222222222222";

        let (orig_song_id, remaster_song_id, live_song_id, unindexed_a, unindexed_b) =
            seed_beatles_and_indie_catalog(&db).await;

        let responses = beatles_mock_responses(orig_mbid, remaster_mbid);
        let svc = CatalogService::new(&db);
        let mut progress_events = Vec::new();

        let mut dry_resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses: responses.clone() },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let dry_report = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions { dry_run: true, ..Default::default() },
                Some(&mut dry_resolver),
                &mut |p| progress_events.push(p),
            )
            .await
            .expect("dry run");
        assert!(dry_report.dry_run);
        assert_eq!(dry_report.songs_scanned, 5);
        assert_eq!(dry_report.groups_merged, 1);
        assert_eq!(dry_report.duplicates_folded, 1);
        assert_eq!(dry_report.unresolved_candidate_groups, 1);
        assert_eq!(dry_report.merged_groups[0].match_reason, SongMatchReason::MusicbrainzRemaster);
        assert_eq!(dry_report.merged_groups[0].survivor.id, orig_song_id);
        assert_eq!(progress_events.len(), 3); // initial + 2 groups
        assert_eq!(db.catalog().load_live_songs_for_dedup().await.expect("live").len(), 5);

        let mut live_resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let report = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut live_resolver),
                &mut |_| {},
            )
            .await
            .expect("live run");
        assert_eq!(dry_report.identifiers_persisted, 3);
        assert_eq!(report.identifiers_persisted, dry_report.identifiers_persisted);
        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.duplicates_folded, 1);

        let survivor = db.catalog().get_entry(&orig_song_id).await.expect("get").expect("exists");
        assert!(survivor.identifiers.iter().any(|i| i.value == "spotify:track:origtrack001"));
        assert!(survivor.identifiers.iter().any(|i| i.value == "spotify:track:remastertrack002"));
        assert!(
            survivor
                .identifiers
                .iter()
                .any(|i| i.scheme == "musicbrainz_recording" && i.value == orig_mbid)
        );
        assert!(
            survivor.identifiers.iter().any(|i| i.scheme == "isrc" && i.value == "GBAYE6900522")
        );
        assert!(
            survivor.identifiers.iter().any(|i| i.scheme == "isrc" && i.value == "GBAYE0601690")
        );
        assert_eq!(
            db.catalog().get_entry(&remaster_song_id).await.expect("get").expect("exists").id,
            orig_song_id
        );

        let remaining_ids: HashSet<String> = db
            .catalog()
            .load_live_songs_for_dedup()
            .await
            .expect("live")
            .into_iter()
            .map(|s| s.id)
            .collect();
        assert_eq!(remaining_ids.len(), 4);
        assert!(remaining_ids.contains(&live_song_id));
        assert!(remaining_ids.contains(&unindexed_a));
        assert!(remaining_ids.contains(&unindexed_b));
    }

    #[tokio::test]
    async fn deezer_fast_path_unifies_shared_isrc_without_hitting_musicbrainz() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let a = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            Some(1977),
            Some(257_000),
            spotify_ident("spotify:track:dreams_orig"),
        )
        .await;
        let b = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            Some(1988),
            Some(257_500),
            spotify_ident("spotify:track:dreams_gh"),
        )
        .await;

        // Only Deezer mock is provided (no MusicBrainz mock at all!) — proves zero MB calls.
        let mut responses = HashMap::new();
        responses.insert(
            "https://api.deezer.com/search?q=Fleetwood+Mac+Dreams&limit=15".to_owned(),
            r#"{"data":[
                {"title":"Dreams (2004 Remaster)","isrc":"USWB10400046","duration":257,"artist":{"name":"Fleetwood Mac"},"album":{"title":"Rumours"}},
                {"title":"Dreams","isrc":"USWB10400046","duration":257,"artist":{"name":"Fleetwood Mac"},"album":{"title":"Greatest Hits"}}
            ]}"#.to_owned(),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |_| {},
            )
            .await
            .expect("fast path dedup");
        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.duplicates_folded, 1);
        assert_eq!(report.merged_groups[0].match_reason, SongMatchReason::Isrc);
        assert_eq!(report.merged_groups[0].survivor.id, a);
        assert_eq!(db.catalog().get_entry(&b).await.expect("get").expect("exists").id, a);
    }

    #[tokio::test]
    async fn offline_mode_merges_shared_isrc_uses_comparison_tiebreak_and_handles_incompatible_first_member()
     {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let edit_id = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            Some(1977),
            Some(150_000),
            spotify_ident("spotify:track:dreams_edit"),
        )
        .await;
        let studio_a = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            Some(1977),
            Some(257_000),
            spotify_ident("spotify:track:dreams_a"),
        )
        .await;
        let studio_b = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            Some(1977),
            Some(257_500),
            spotify_ident("spotify:track:dreams_b"),
        )
        .await;

        let other_song = insert_song(
            &db,
            "Go Your Own Way",
            "Fleetwood Mac",
            Some(1977),
            Some(223_000),
            spotify_ident("spotify:track:gyow"),
        )
        .await;
        db.catalog()
            .append_comparison(None, &[vec![studio_b.clone()], vec![other_song]], None)
            .await
            .expect("append comparison");

        for (val, eid) in [
            ("USRE10400888", &edit_id),
            ("us-re1-04-00888", &studio_a),
            ("urn:isrc:US-RE1-04-00888", &studio_b),
        ] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert legacy isrc");
        }

        let svc = CatalogService::new(&db);
        let report = svc
            .deduplicate_songs(
                &SongDeduplicationOptions { offline: true, ..Default::default() },
                &mut |_| {},
            )
            .await
            .expect("offline dedup");

        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.duplicates_folded, 1);
        assert_eq!(report.merged_groups[0].match_reason, SongMatchReason::Isrc);
        assert_eq!(report.merged_groups[0].survivor.id, studio_b);
        assert_eq!(report.merged_groups[0].duplicates[0].id, studio_a);
        // `edit_id` (150s) is duration-incompatible with merged `studio_b` (257.5s), so it is not
        // reported as an unresolved candidate duplicate.
        assert_eq!(report.unresolved_candidate_groups, 0);
        assert_eq!(
            db.catalog().get_entry(&studio_a).await.expect("get").expect("exists").id,
            studio_b
        );
        assert_eq!(
            db.catalog().get_entry(&edit_id).await.expect("get").expect("exists").id,
            edit_id
        );
    }

    #[tokio::test]
    async fn offset_and_limit_batch_candidate_groups_and_skip_duration_incompatible_pairs() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        // Group 1 (sorted first: Alpha Artist)
        insert_song(
            &db,
            "Song A",
            "Alpha Artist",
            Some(2000),
            Some(200_000),
            spotify_ident("spotify:track:a1"),
        )
        .await;
        insert_song(
            &db,
            "Song A - 2010 Remaster",
            "Alpha Artist",
            Some(2010),
            Some(200_500),
            spotify_ident("spotify:track:a2"),
        )
        .await;
        // Group 2 (sorted second: Beta Artist)
        insert_song(
            &db,
            "Song B",
            "Beta Artist",
            Some(2001),
            Some(210_000),
            spotify_ident("spotify:track:b1"),
        )
        .await;
        insert_song(
            &db,
            "Song B - 2011 Remaster",
            "Beta Artist",
            Some(2011),
            Some(210_500),
            spotify_ident("spotify:track:b2"),
        )
        .await;
        // Incompatible duration pair (must NOT appear as a candidate group at all)
        insert_song(
            &db,
            "Song C",
            "Gamma Artist",
            Some(2002),
            Some(120_000),
            spotify_ident("spotify:track:c1"),
        )
        .await;
        insert_song(
            &db,
            "Song C",
            "Gamma Artist",
            Some(2002),
            Some(300_000),
            spotify_ident("spotify:track:c2"),
        )
        .await;

        let svc = CatalogService::new(&db);
        let batch_1 = svc
            .deduplicate_songs(
                &SongDeduplicationOptions {
                    dry_run: true,
                    offline: true,
                    limit: Some(1),
                    offset: 0,
                },
                &mut |_| {},
            )
            .await
            .expect("batch 1");
        assert_eq!(batch_1.candidate_groups_found, 2);
        assert_eq!(batch_1.candidate_groups_processed, 1);
        assert_eq!(batch_1.unresolved_groups[0].members[0].artists[0], "Alpha Artist");

        let batch_2 = svc
            .deduplicate_songs(
                &SongDeduplicationOptions {
                    dry_run: true,
                    offline: true,
                    limit: Some(1),
                    offset: 1,
                },
                &mut |_| {},
            )
            .await
            .expect("batch 2");
        assert_eq!(batch_2.candidate_groups_found, 2);
        assert_eq!(batch_2.candidate_groups_processed, 1);
        assert_eq!(batch_2.offset, 1);
        assert_eq!(batch_2.unresolved_groups[0].members[0].artists[0], "Beta Artist");
    }

    #[tokio::test]
    async fn picks_most_played_spotify_uri_for_playback_while_keeping_clean_survivor() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        // Alphabetically smaller Spotify URI + Spotify `entries.url` on 1969 clean original (1 play)
        let orig = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Come Together".to_owned(),
                creators: vec!["The Beatles".to_owned()],
                release_year: Some(1969),
                url: Some("https://open.spotify.com/track/0000original".to_owned()),
                identifiers: spotify_ident("spotify:track:0000original"),
                metadata: Some(json!({ "duration_ms": 259_000 })),
                ..Default::default()
            })
            .await
            .expect("insert orig")
            .id;
        // Alphabetically larger Spotify URI on 2009 remaster (3 plays -> most played!)
        let remaster = insert_song(
            &db,
            "Come Together - Remastered 2009",
            "The Beatles",
            Some(2009),
            Some(260_000),
            spotify_ident("spotify:track:zzzzremaster"),
        )
        .await;

        db.catalog()
            .log_consumption(&orig, crate::domain::ConsumptionStatus::Consumed, None, None)
            .await
            .expect("log orig play");
        for sec in 1..=3 {
            let ts = chrono::DateTime::from_timestamp(1_700_000_000 + sec, 0);
            db.catalog()
                .log_consumption(&remaster, crate::domain::ConsumptionStatus::Consumed, None, ts)
                .await
                .expect("log remaster play");
        }

        // Shared legacy ISRC variants so offline mode merges them canonically
        sqlx::query("INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', 'GBAYE0601690', ?)")
            .bind(&orig)
            .execute(db.pool())
            .await
            .expect("isrc orig");
        sqlx::query("INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', 'gb-aye-06-01690', ?)")
            .bind(&remaster)
            .execute(db.pool())
            .await
            .expect("isrc remaster");

        let report = CatalogService::new(&db)
            .deduplicate_songs(
                &SongDeduplicationOptions { offline: true, ..Default::default() },
                &mut |_| {},
            )
            .await
            .expect("dedup");
        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.merged_groups[0].survivor.id, orig);
        assert_eq!(
            report.merged_groups[0].preferred_spotify_uri.as_deref(),
            Some("spotify:track:zzzzremaster")
        );

        let survivor = db.catalog().get_entry(&orig).await.expect("get").expect("exists");
        // Both Spotify URIs are retained for dedup, while playback & Spotify `entries.url`
        // resolve to the most-played URI across CLI/TUI, Web, and Android
        assert_eq!(survivor.identifier("spotify"), Some("spotify:track:zzzzremaster"));
        assert_eq!(survivor.url.as_deref(), Some("https://open.spotify.com/track/zzzzremaster"));
        assert_eq!(
            survivor.primary_open_url().as_deref(),
            Some("https://open.spotify.com/track/zzzzremaster")
        );
        let web_links = crate::web::links::collect_web_external_links(&survivor, None);
        assert_eq!(web_links.len(), 1);
        assert_eq!(web_links[0].href, "https://open.spotify.com/track/zzzzremaster");
    }

    #[tokio::test]
    async fn spotify_embed_backfill_disqualifies_unmarked_radio_edit_and_skips_unresolved() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        insert_song(
            &db,
            "Midnight City",
            "M83",
            None,
            None,
            spotify_ident("spotify:track:albumcut0001"),
        )
        .await;
        insert_song(
            &db,
            "Midnight City",
            "M83",
            None,
            None,
            spotify_ident("spotify:track:radioedit002"),
        )
        .await;

        let mut responses = HashMap::new();
        responses.insert(
            "https://open.spotify.com/embed/track/albumcut0001".to_owned(),
            r#"<script id="__NEXT_DATA__">{"props":{"pageProps":{"state":{"data":{"entity":{"duration":243000,"releaseDate":{"isoString":"2011-10-18T00:00:00Z"}}}}}}}</script>"#.to_owned(),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/radioedit002".to_owned(),
            r#"<script id="__NEXT_DATA__">{"props":{"pageProps":{"state":{"data":{"entity":{"duration":155000,"releaseDate":{"isoString":"2011-10-18T00:00:00Z"}}}}}}}</script>"#.to_owned(),
        );
        let requested_urls = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let fetcher =
            TrackingFetcher { responses, requested: std::sync::Arc::clone(&requested_urls) };

        let mut resolver = CanonicalSongResolver::with_timing(
            fetcher,
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |_| {},
            )
            .await
            .expect("dedup");
        assert_eq!(report.groups_merged, 0);
        assert_eq!(report.unresolved_candidate_groups, 0);
        assert_eq!(report.lookup_errors, 0);
        let urls = requested_urls.lock().expect("lock").clone();
        assert_eq!(urls.len(), 2);
        assert!(urls.iter().all(|u| u.starts_with("https://open.spotify.com/embed/track/")));
    }

    #[tokio::test]
    async fn exact_title_and_spotify_duration_fallback_merges_unindexed_pair() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let unindexed_a = insert_song(
            &db,
            "Only Gonna Let You Down",
            "33.3",
            None,
            None,
            spotify_ident("spotify:track:track333a0001"),
        )
        .await;
        let unindexed_b = insert_song(
            &db,
            "Only Gonna Let You Down",
            "33.3",
            None,
            None,
            spotify_ident("spotify:track:track333b0002"),
        )
        .await;

        let mut responses = HashMap::new();
        let embed_html = r#"<script id="__NEXT_DATA__">{"props":{"pageProps":{"state":{"data":{"entity":{"duration":186188,"releaseDate":{"isoString":"2023-05-12T00:00:00Z"}}}}}}}</script>"#;
        responses.insert(
            "https://open.spotify.com/embed/track/track333a0001".to_owned(),
            embed_html.to_owned(),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/track333b0002".to_owned(),
            embed_html.to_owned(),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |_| {},
            )
            .await
            .expect("online dedup");

        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.duplicates_folded, 1);
        assert_eq!(report.unresolved_candidate_groups, 0);
        assert_eq!(report.merged_groups[0].match_reason, SongMatchReason::ExactTitleDuration);
        assert_eq!(report.merged_groups[0].survivor.id, unindexed_a);
        assert_eq!(report.merged_groups[0].survivor.duration_ms, Some(186_188));
        assert_eq!(
            db.catalog().get_entry(&unindexed_b).await.expect("get").expect("exists").id,
            unindexed_a
        );
    }

    async fn seed_exact_duration_guard_catalog(db: &Db) -> [String; 3] {
        // 1. Ambiguous 3-member bucket `[A(ISRC1), B(ISRC2), C(no ID)]` with exact title + duration
        let ambig_a = insert_song(
            db,
            "Conflicting Cut",
            "Test Artist",
            Some(2020),
            Some(200_123),
            vec![
                EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:track:conflicta0001".to_owned(),
                },
                EntryIdentifier { scheme: "isrc".to_owned(), value: "USAA12000001".to_owned() },
            ],
        )
        .await;
        let ambig_b = insert_song(
            db,
            "Conflicting Cut",
            "Test Artist",
            Some(2020),
            Some(200_123),
            vec![
                EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:track:conflictb0002".to_owned(),
                },
                EntryIdentifier { scheme: "isrc".to_owned(), value: "USAA12000002".to_owned() },
            ],
        )
        .await;
        let ambig_c = insert_song(
            db,
            "Conflicting Cut",
            "Test Artist",
            Some(2020),
            Some(200_123),
            spotify_ident("spotify:track:conflictc0003"),
        )
        .await;
        // 2. Remaster title suffix with exact same millisecond duration
        insert_song(
            db,
            "Unindexed Track",
            "Remaster Artist",
            Some(1999),
            Some(210_456),
            spotify_ident("spotify:track:remorig000001"),
        )
        .await;
        insert_song(
            db,
            "Unindexed Track - Remastered 2009",
            "Remaster Artist",
            Some(2009),
            Some(210_456),
            spotify_ident("spotify:track:rem2009000002"),
        )
        .await;
        // 3. Pair differing by 1ms
        insert_song(
            db,
            "Almost Same Length",
            "Near Artist",
            Some(2021),
            Some(186_188),
            spotify_ident("spotify:track:neara00000001"),
        )
        .await;
        insert_song(
            db,
            "Almost Same Length",
            "Near Artist",
            Some(2021),
            Some(186_189),
            spotify_ident("spotify:track:nearb00000002"),
        )
        .await;
        // 4. Identical stored pair (must NOT merge offline, DOES merge online)
        insert_song(
            db,
            "Offline Pair",
            "Offline Artist",
            Some(2022),
            Some(195_555),
            spotify_ident("spotify:track:offa000000001"),
        )
        .await;
        insert_song(
            db,
            "Offline Pair",
            "Offline Artist",
            Some(2022),
            Some(195_555),
            spotify_ident("spotify:track:offb000000002"),
        )
        .await;
        [ambig_a, ambig_b, ambig_c]
    }

    #[tokio::test]
    async fn exact_title_duration_fallback_respects_contradictions_remasters_offline_and_ms() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let ambig_ids = seed_exact_duration_guard_catalog(&db).await;

        let offline_report = CatalogService::new(&db)
            .deduplicate_songs(
                &SongDeduplicationOptions { dry_run: true, offline: true, ..Default::default() },
                &mut |_| {},
            )
            .await
            .expect("offline dedup");
        assert_eq!(offline_report.groups_merged, 0);

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses: HashMap::new() },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let online_report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |_| {},
            )
            .await
            .expect("online dedup");

        assert_eq!(online_report.groups_merged, 1);
        assert_eq!(online_report.merged_groups[0].survivor.title, "Offline Pair");
        assert_eq!(online_report.unresolved_candidate_groups, 3);
        for id in &ambig_ids {
            assert_eq!(db.catalog().get_entry(id).await.expect("get").expect("exists").id, *id);
        }
    }

    async fn seed_incremental_commit_catalog(
        db: &Db,
    ) -> ((String, String), (String, String), HashMap<String, String>) {
        let a_orig = insert_song(
            db,
            "First Song",
            "Alpha Band",
            Some(2005),
            None,
            spotify_ident("spotify:track:inca00000001"),
        )
        .await;
        let a_dup = insert_song(
            db,
            "First Song - Remastered 2015",
            "Alpha Band",
            Some(2015),
            None,
            spotify_ident("spotify:track:inca00000002"),
        )
        .await;
        let b_orig = insert_song(
            db,
            "Second Song",
            "Beta Band",
            Some(2006),
            Some(210_000),
            spotify_ident("spotify:track:incb00000001"),
        )
        .await;
        let b_dup = insert_song(
            db,
            "Second Song - 2016 Remaster",
            "Beta Band",
            Some(2016),
            Some(210_000),
            spotify_ident("spotify:track:incb00000002"),
        )
        .await;
        let mut responses = HashMap::new();
        responses.insert(
            "https://open.spotify.com/embed/track/inca00000001".to_owned(),
            spotify_embed_html(200_000, "2005-03-01T00:00:00Z"),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/inca00000002".to_owned(),
            spotify_embed_html(200_000, "2015-03-01T00:00:00Z"),
        );
        responses.insert(
            deezer_search_url("Alpha Band First Song"),
            r#"{"data":[{"title":"First Song","isrc":"USINC0500001","duration":200,"artist":{"name":"Alpha Band"},"album":{"title":"Alpha"}}]}"#.to_owned(),
        );
        responses.insert(
            deezer_search_url("Beta Band Second Song"),
            r#"{"data":[{"title":"Second Song","isrc":"USINC0600002","duration":210,"artist":{"name":"Beta Band"},"album":{"title":"Beta"}}]}"#.to_owned(),
        );
        ((a_orig, a_dup), (b_orig, b_dup), responses)
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn incremental_per_group_commit_persists_before_next_group_and_matches_dry_run() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let ((a_orig, a_dup), (b_orig, b_dup), responses) =
            seed_incremental_commit_catalog(&db).await;

        let svc = CatalogService::new(&db);
        let mut dry_resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses: responses.clone() },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let dry_report = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions { dry_run: true, ..Default::default() },
                Some(&mut dry_resolver),
                &mut |_| {},
            )
            .await
            .expect("dry run");
        assert_eq!(dry_report.groups_merged, 2);
        assert_eq!(dry_report.duplicates_folded, 2);
        assert_eq!(dry_report.identifiers_persisted, 2);
        assert_eq!(dry_report.metadata_updated, 1);
        assert_eq!(db.catalog().load_live_songs_for_dedup().await.expect("live").len(), 4);

        let mut live_resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let mut verified_after_group_1 = false;
        let handle = tokio::runtime::Handle::current();
        let live_report = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut live_resolver),
                &mut |progress| {
                    if progress.groups_done == 1 {
                        let (a_resolved, b_resolved, live_cnt) =
                            tokio::task::block_in_place(|| {
                                handle.block_on(async {
                                    let a_res = db
                                        .catalog()
                                        .get_entry(&a_dup)
                                        .await
                                        .expect("get a")
                                        .expect("a")
                                        .id;
                                    let b_res = db
                                        .catalog()
                                        .get_entry(&b_dup)
                                        .await
                                        .expect("get b")
                                        .expect("b")
                                        .id;
                                    let cnt = db
                                        .catalog()
                                        .load_live_songs_for_dedup()
                                        .await
                                        .expect("live")
                                        .len();
                                    (a_res, b_res, cnt)
                                })
                            });
                        // Group 1 must ALREADY be committed in SQLite before Group 2 runs!
                        assert_eq!(a_resolved, a_orig);
                        assert_eq!(b_resolved, b_dup);
                        assert_eq!(live_cnt, 3);
                        verified_after_group_1 = true;
                    }
                },
            )
            .await
            .expect("live run");

        assert!(verified_after_group_1);
        assert_eq!(live_report.groups_merged, dry_report.groups_merged);
        assert_eq!(live_report.duplicates_folded, dry_report.duplicates_folded);
        assert_eq!(live_report.identifiers_persisted, dry_report.identifiers_persisted);
        assert_eq!(live_report.metadata_updated, dry_report.metadata_updated);
        assert_eq!(db.catalog().get_entry(&b_dup).await.expect("get b").expect("b").id, b_orig);
    }

    async fn seed_spotify_metadata_persistence_catalog(
        db: &Db,
    ) -> ([String; 4], HashMap<String, String>) {
        let merged_a = insert_song(
            db,
            "Golden Hour",
            "Alpha Duo",
            None,
            None,
            spotify_ident("spotify:track:metamergea01"),
        )
        .await;
        let merged_b = insert_song(
            db,
            "Golden Hour - 2020 Remaster",
            "Alpha Duo",
            None,
            None,
            spotify_ident("spotify:track:metamergeb02"),
        )
        .await;
        let album_cut = insert_song(
            db,
            "Midnight City",
            "M83",
            None,
            None,
            spotify_ident("spotify:track:metaalbumc01"),
        )
        .await;
        let radio_edit = insert_song(
            db,
            "Midnight City",
            "M83",
            None,
            None,
            spotify_ident("spotify:track:metaradioe02"),
        )
        .await;
        let mut responses = HashMap::new();
        responses.insert(
            "https://open.spotify.com/embed/track/metamergea01".to_owned(),
            spotify_embed_html(240_000, "2015-06-01T00:00:00Z"),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/metamergeb02".to_owned(),
            spotify_embed_html(240_000, "2020-06-01T00:00:00Z"),
        );
        responses.insert(
            deezer_search_url("Alpha Duo Golden Hour"),
            r#"{"data":[{"title":"Golden Hour","isrc":"USMET1500001","duration":240,"artist":{"name":"Alpha Duo"},"album":{"title":"Sunset"}}]}"#.to_owned(),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/metaalbumc01".to_owned(),
            spotify_embed_html(243_000, "2011-10-18T00:00:00Z"),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/metaradioe02".to_owned(),
            spotify_embed_html(155_000, "2011-10-18T00:00:00Z"),
        );
        ([merged_a, merged_b, album_cut, radio_edit], responses)
    }

    #[tokio::test]
    async fn persisted_spotify_metadata_eliminates_refetches_on_second_pass() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let ([merged_a, merged_b, album_cut, radio_edit], responses) =
            seed_spotify_metadata_persistence_catalog(&db).await;

        let run1_urls = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let mut resolver1 = CanonicalSongResolver::with_timing(
            TrackingFetcher {
                responses: responses.clone(),
                requested: std::sync::Arc::clone(&run1_urls),
            },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let svc = CatalogService::new(&db);
        let run1 = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver1),
                &mut |_| {},
            )
            .await
            .expect("run 1");
        assert_eq!(run1.groups_merged, 1);
        assert_eq!(run1.duplicates_folded, 1);
        assert_eq!(run1.metadata_updated, 3);
        assert_eq!(run1.unresolved_candidate_groups, 0);
        assert!(!run1_urls.lock().expect("lock").is_empty());

        let snapshots = db.catalog().load_live_songs_for_dedup().await.expect("live snapshots");
        let by_id: HashMap<&str, &SongDedupSnapshot> =
            snapshots.iter().map(|s| (s.id.as_str(), s)).collect();
        assert_eq!(by_id.len(), 3);
        assert!(!by_id.contains_key(merged_b.as_str()));
        assert_eq!(by_id[merged_a.as_str()].duration_ms, Some(240_000));
        assert_eq!(by_id[merged_a.as_str()].release_year, Some(2015));
        assert_eq!(by_id[album_cut.as_str()].duration_ms, Some(243_000));
        assert_eq!(by_id[album_cut.as_str()].release_year, Some(2011));
        assert_eq!(by_id[radio_edit.as_str()].duration_ms, Some(155_000));
        assert_eq!(by_id[radio_edit.as_str()].release_year, Some(2011));

        // Second pass must pre-filter the radio edit and make 0 HTTP requests!
        let run2_urls = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let mut resolver2 = CanonicalSongResolver::with_timing(
            TrackingFetcher { responses, requested: std::sync::Arc::clone(&run2_urls) },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let run2 = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver2),
                &mut |_| {},
            )
            .await
            .expect("run 2");
        assert_eq!(run2.candidate_groups_found, 0);
        assert_eq!(run2.groups_merged, 0);
        assert_eq!(run2.metadata_updated, 0);
        assert!(run2_urls.lock().expect("lock").is_empty());
    }

    async fn seed_inline_progress_catalog(db: &Db) -> HashMap<String, String> {
        let rows = [
            ("Merged Track", "Alpha Artist", Some(2010), Some(200_000), "spotify:track:prog_a1"),
            ("Merged Track", "Alpha Artist", Some(2011), Some(200_200), "spotify:track:prog_a2"),
            ("Edited Track", "Beta Artist", None, None, "spotify:track:progb0000001"),
            ("Edited Track", "Beta Artist", None, None, "spotify:track:progb0000002"),
            (
                "Mystery Track",
                "Gamma Artist",
                Some(2020),
                Some(190_000),
                "spotify:track:progc0000001",
            ),
            (
                "Mystery Track",
                "Gamma Artist",
                Some(2020),
                Some(190_500),
                "spotify:track:progc0000002",
            ),
        ];
        for (title, artist, year, dur, sp) in rows {
            insert_song(db, title, artist, year, dur, spotify_ident(sp)).await;
        }
        let mut responses = HashMap::new();
        responses.insert(
            deezer_search_url("Alpha Artist Merged Track"),
            r#"{"data":[{"title":"Merged Track","isrc":"USPRG1000001","duration":200,"artist":{"name":"Alpha Artist"},"album":{"title":"Alpha"}}]}"#.to_owned(),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/progb0000001".to_owned(),
            spotify_embed_html(260_000, "2012-01-01T00:00:00Z"),
        );
        responses.insert(
            "https://open.spotify.com/embed/track/progb0000002".to_owned(),
            spotify_embed_html(170_000, "2012-01-01T00:00:00Z"),
        );
        responses
    }

    #[tokio::test]
    async fn inline_progress_emits_merged_distinct_versions_and_unresolved_outcomes() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let responses = seed_inline_progress_catalog(&db).await;

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let mut events = Vec::new();
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |p| events.push(p),
            )
            .await
            .expect("dedup");

        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.unresolved_candidate_groups, 1);
        assert_eq!(events.len(), 4);
        assert_eq!(events[0].groups_done, 0);
        assert_eq!(events[0].groups_found, 3);
        assert_eq!(events[0].offset, 0);
        assert_eq!(events[0].outcome, None);
        assert_eq!(
            events[1].outcome,
            Some(SongDedupGroupOutcome::Merged {
                reasons: vec![SongMatchReason::Isrc],
                groups_merged: 1,
                duplicates_folded: 1,
                unresolved_remaining: 0,
            })
        );
        assert_eq!(events[2].outcome, Some(SongDedupGroupOutcome::DistinctVersions));
        assert_eq!(events[3].outcome, Some(SongDedupGroupOutcome::Unresolved));
    }

    #[tokio::test]
    async fn same_year_survivor_tiebreak_prefers_album_linked_and_clean_titles() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let album_id = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Same Year Album".to_owned(),
                creators: vec!["Tiebreak Artist".to_owned()],
                release_year: Some(2018),
                ..Default::default()
            })
            .await
            .expect("insert album")
            .id;

        // Pair 1: orphan single vs album-linked track of the same year (2018)
        let orphan_single = insert_song(
            &db,
            "Skyline",
            "Tiebreak Artist",
            Some(2018),
            Some(205_000),
            spotify_ident("spotify:track:0000_orphan"),
        )
        .await;
        let album_track = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Skyline".to_owned(),
                creators: vec!["Tiebreak Artist".to_owned()],
                release_year: Some(2018),
                identifiers: spotify_ident("spotify:track:zzzz_album"),
                metadata: Some(json!({ "duration_ms": 205_000 })),
                parent_collection_id: Some(album_id),
                ..Default::default()
            })
            .await
            .expect("insert album track")
            .id;

        // Pair 2: clean title vs `(Album Version)` of the same year (2018)
        let edition_track = insert_song(
            &db,
            "Starlight (Album Version)",
            "Tiebreak Artist",
            Some(2018),
            Some(215_000),
            spotify_ident("spotify:track:0000_edition"),
        )
        .await;
        let clean_track = insert_song(
            &db,
            "Starlight",
            "Tiebreak Artist",
            Some(2018),
            Some(215_000),
            spotify_ident("spotify:track:zzzz_clean"),
        )
        .await;

        for (val, eid) in [
            ("USTIE1800001", &orphan_single),
            ("us-tie-18-00001", &album_track),
            ("USTIE1800002", &edition_track),
            ("us-tie-18-00002", &clean_track),
        ] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }

        let report = CatalogService::new(&db)
            .deduplicate_songs(
                &SongDeduplicationOptions { offline: true, ..Default::default() },
                &mut |_| {},
            )
            .await
            .expect("offline dedup");

        assert_eq!(report.groups_merged, 2);
        let survivors: HashMap<&str, &str> = report
            .merged_groups
            .iter()
            .map(|g| (g.survivor.title.as_str(), g.survivor.id.as_str()))
            .collect();
        assert_eq!(survivors.get("Skyline"), Some(&album_track.as_str()));
        assert_eq!(survivors.get("Starlight"), Some(&clean_track.as_str()));
    }

    #[tokio::test]
    async fn widened_candidate_grouping_merges_featured_and_diacritic_pairs_via_isrc() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let lucky_clean = insert_song(
            &db,
            "Get Lucky",
            "Daft Punk",
            Some(2013),
            Some(369_000),
            spotify_ident("spotify:track:lucky_clean"),
        )
        .await;
        let lucky_feat = insert_song(
            &db,
            "Get Lucky (feat. Pharrell Williams)",
            "Daft Punk",
            Some(2013),
            Some(369_600),
            spotify_ident("spotify:track:lucky_feat"),
        )
        .await;
        let deja_accent = insert_song(
            &db,
            "Déjà Vu",
            "Beyoncé",
            Some(2006),
            Some(240_000),
            spotify_ident("spotify:track:deja_accent"),
        )
        .await;
        let deja_ascii = insert_song(
            &db,
            "Deja Vu",
            "Beyonce",
            Some(2006),
            Some(240_300),
            spotify_ident("spotify:track:deja_ascii"),
        )
        .await;

        let mut responses = HashMap::new();
        responses.insert(
            deezer_search_url("Daft Punk Get Lucky"),
            r#"{"data":[{"title":"Get Lucky (feat. Pharrell Williams)","isrc":"USQX91300108","duration":369,"artist":{"name":"Daft Punk"},"album":{"title":"Random Access Memories"}}]}"#.to_owned(),
        );
        let deja_body = r#"{"data":[{"title":"Déjà Vu","isrc":"USSM10602460","duration":240,"artist":{"name":"Beyoncé"},"album":{"title":"B'Day"}}]}"#.to_owned();
        responses.insert(deezer_search_url("Beyoncé Déjà Vu"), deja_body.clone());
        responses.insert(deezer_search_url("Beyonce Deja Vu"), deja_body);

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |_| {},
            )
            .await
            .expect("widened dedup");

        assert_eq!(report.candidate_groups_found, 2);
        assert_eq!(report.groups_merged, 2);
        assert_eq!(report.duplicates_folded, 2);
        assert!(report.merged_groups.iter().all(|g| g.match_reason == SongMatchReason::Isrc));
        assert_eq!(
            db.catalog().get_entry(&lucky_clean).await.expect("get").expect("exists").id,
            db.catalog().get_entry(&lucky_feat).await.expect("get").expect("exists").id
        );
        assert_eq!(
            db.catalog().get_entry(&deja_accent).await.expect("get").expect("exists").id,
            db.catalog().get_entry(&deja_ascii).await.expect("get").expect("exists").id
        );
    }

    async fn seed_cross_group_fold_catalog(db: &Db) -> ([String; 5], HashMap<String, String>) {
        let alpha_a = insert_song(
            db,
            "Crossfold Track",
            "Alpha Act",
            Some(2001),
            Some(200_000),
            spotify_ident("spotify:track:cross_a1"),
        )
        .await;
        insert_song(
            db,
            "Crossfold Track - 2021 Remaster",
            "Alpha Act",
            Some(2021),
            Some(200_200),
            spotify_ident("spotify:track:cross_a2"),
        )
        .await;
        let beta_a = insert_song(
            db,
            "Alternate Title",
            "Beta Act",
            Some(2005),
            Some(200_100),
            spotify_ident("spotify:track:cross_b1"),
        )
        .await;
        let beta_b = insert_song(
            db,
            "Alternate Title - Remaster",
            "Beta Act",
            Some(2015),
            Some(200_300),
            spotify_ident("spotify:track:cross_b2"),
        )
        .await;
        for (val, eid) in [("USCRS0100001", &beta_a), ("us-crs-01-00001", &beta_b)] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }
        let gamma_a = insert_song(
            db,
            "Stale Candidate",
            "Gamma Act",
            Some(2012),
            Some(210_000),
            vec![
                EntryIdentifier {
                    scheme: "spotify".to_owned(),
                    value: "spotify:track:cross_g1".to_owned(),
                },
                EntryIdentifier { scheme: "isrc".to_owned(), value: "USGAM1200001".to_owned() },
            ],
        )
        .await;
        let gamma_b = insert_song(
            db,
            "Stale Candidate",
            "Gamma Act",
            Some(2013),
            Some(210_400),
            spotify_ident("spotify:track:cross_g2"),
        )
        .await;
        let delta_a = insert_song(
            db,
            "Original Single",
            "Delta Act",
            Some(2008),
            Some(210_000),
            spotify_ident("spotify:track:cross_d1"),
        )
        .await;
        insert_song(
            db,
            "Original Single - Remaster",
            "Delta Act",
            Some(2018),
            Some(210_100),
            spotify_ident("spotify:track:cross_d2"),
        )
        .await;

        let mut responses = HashMap::new();
        responses.insert(
            deezer_search_url("Alpha Act Crossfold Track"),
            r#"{"data":[{"title":"Crossfold Track","isrc":"USCRS0100001","duration":200,"artist":{"name":"Alpha Act"},"album":{"title":"Alpha"}}]}"#.to_owned(),
        );
        responses.insert(
            deezer_search_url("Delta Act Original Single"),
            r#"{"data":[{"title":"Original Single","isrc":"USGAM1200001","duration":210,"artist":{"name":"Delta Act"},"album":{"title":"Delta"}}]}"#.to_owned(),
        );
        ([alpha_a, beta_a, gamma_a, gamma_b, delta_a], responses)
    }

    #[tokio::test]
    async fn already_merged_outcome_and_rebuilt_unresolved_groups_on_cross_group_fold() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let ([alpha_a, beta_a, gamma_a, gamma_b, delta_a], responses) =
            seed_cross_group_fold_catalog(&db).await;

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let mut events = Vec::new();
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |p| events.push(p),
            )
            .await
            .expect("cross-group dedup");

        assert_eq!(report.groups_merged, 2);
        assert_eq!(events.len(), 5);
        assert_eq!(events[2].outcome, Some(SongDedupGroupOutcome::AlreadyMerged));
        assert_eq!(events[1].current_label.as_deref(), Some("Alpha Act — Crossfold Track"));
        assert_eq!(
            db.catalog().get_entry(&beta_a).await.expect("get").expect("exists").id,
            alpha_a
        );
        assert_eq!(
            db.catalog().get_entry(&gamma_a).await.expect("get").expect("exists").id,
            delta_a
        );
        // Unresolved group 3 must reference live survivor `delta_a` (not merged duplicate `gamma_a`)
        assert_eq!(report.unresolved_candidate_groups, 1);
        let unresolved_ids: HashSet<&str> =
            report.unresolved_groups[0].members.iter().map(|m| m.id.as_str()).collect();
        assert_eq!(unresolved_ids, HashSet::from([delta_a.as_str(), gamma_b.as_str()]));
    }

    #[tokio::test]
    async fn partial_merge_reports_unresolved_remaining_and_preserves_unresolved_group() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let a = insert_song(
            &db,
            "Partial Song",
            "  Trimmed Artist  ",
            Some(2010),
            Some(200_000),
            spotify_ident("spotify:track:part_a"),
        )
        .await;
        let b = insert_song(
            &db,
            "Partial Song - 2020 Remaster",
            "  Trimmed Artist  ",
            Some(2020),
            Some(200_200),
            spotify_ident("spotify:track:part_b"),
        )
        .await;
        let c = insert_song(
            &db,
            "Partial Song",
            "  Trimmed Artist  ",
            Some(2015),
            Some(200_500),
            spotify_ident("spotify:track:part_c"),
        )
        .await;
        for (val, eid) in [("USPRT1000001", &a), ("us-prt-10-00001", &b)] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }

        let mut events = Vec::new();
        let report = CatalogService::new(&db)
            .deduplicate_songs(
                &SongDeduplicationOptions { offline: true, ..Default::default() },
                &mut |p| events.push(p),
            )
            .await
            .expect("partial dedup");

        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.duplicates_folded, 1);
        assert_eq!(report.unresolved_candidate_groups, 1);
        assert_eq!(report.unresolved_groups[0].members.len(), 2);
        let unresolved_ids: HashSet<&str> =
            report.unresolved_groups[0].members.iter().map(|m| m.id.as_str()).collect();
        assert_eq!(unresolved_ids, HashSet::from([a.as_str(), c.as_str()]));
        assert_eq!(events.len(), 2);
        assert_eq!(events[1].current_label.as_deref(), Some("Trimmed Artist — Partial Song"));
        assert_eq!(
            events[1].outcome,
            Some(SongDedupGroupOutcome::Merged {
                reasons: vec![SongMatchReason::Isrc],
                groups_merged: 1,
                duplicates_folded: 1,
                unresolved_remaining: 2,
            })
        );
    }

    #[tokio::test]
    async fn multi_sub_merge_candidate_group_reports_mixed_reasons_and_group_count() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let studio_a = insert_song(
            &db,
            "Echoes",
            "Multi Band",
            Some(2000),
            Some(200_000),
            spotify_ident("spotify:track:multi_s1"),
        )
        .await;
        let studio_b = insert_song(
            &db,
            "Echoes - 2020 Remaster",
            "Multi Band",
            Some(2020),
            Some(200_200),
            spotify_ident("spotify:track:multi_s2"),
        )
        .await;
        for (val, eid) in [("USMLT0000001", &studio_a), ("us-mlt-00-00001", &studio_b)] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }
        insert_song(
            &db,
            "Echoes",
            "Multi Band",
            Some(2002),
            Some(300_123),
            spotify_ident("spotify:track:multi_l1"),
        )
        .await;
        insert_song(
            &db,
            "Echoes",
            "Multi Band",
            Some(2003),
            Some(300_123),
            spotify_ident("spotify:track:multi_l2"),
        )
        .await;

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses: HashMap::new() },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let mut events = Vec::new();
        let report = CatalogService::new(&db)
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut resolver),
                &mut |p| events.push(p),
            )
            .await
            .expect("multi sub-merge");

        assert_eq!(report.candidate_groups_found, 1);
        assert_eq!(report.groups_merged, 2);
        assert_eq!(report.duplicates_folded, 2);
        assert_eq!(report.unresolved_candidate_groups, 0);
        assert_eq!(events.len(), 2);
        match &events[1].outcome {
            Some(SongDedupGroupOutcome::Merged {
                reasons,
                groups_merged,
                duplicates_folded,
                unresolved_remaining,
            }) => {
                assert_eq!(*groups_merged, 2);
                assert_eq!(*duplicates_folded, 2);
                assert_eq!(*unresolved_remaining, 0);
                assert_eq!(reasons.len(), 2);
                assert!(reasons.contains(&SongMatchReason::Isrc));
                assert!(reasons.contains(&SongMatchReason::ExactTitleDuration));
            }
            other => panic!("expected multi-sub-merge Merged outcome, got {other:?}"),
        }
    }

    #[tokio::test]
    async fn earlier_album_version_beats_later_bare_compilation_while_same_year_prefers_clean() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let orig_1975 = insert_song(
            &db,
            "Bohemian Rhapsody (Album Version)",
            "Queen",
            Some(1975),
            Some(354_000),
            spotify_ident("spotify:track:queen_1975"),
        )
        .await;
        let comp_1981 = insert_song(
            &db,
            "Bohemian Rhapsody",
            "Queen",
            Some(1981),
            Some(354_200),
            spotify_ident("spotify:track:queen_1981"),
        )
        .await;
        for (val, eid) in [("GBUM71029604", &orig_1975), ("gb-um7-10-29604", &comp_1981)] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }

        let report = CatalogService::new(&db)
            .deduplicate_songs(
                &SongDeduplicationOptions { offline: true, ..Default::default() },
                &mut |_| {},
            )
            .await
            .expect("dedup");
        assert_eq!(report.groups_merged, 1);
        assert_eq!(report.merged_groups[0].survivor.id, orig_1975);
        assert_eq!(report.merged_groups[0].survivor.release_year, Some(1975));
        assert_eq!(report.merged_groups[0].duplicates[0].id, comp_1981);
    }

    #[tokio::test]
    async fn survivor_spotify_backfill_beats_duplicate_db_year_with_exact_dry_run_parity() {
        let db = Db::connect("sqlite::memory:").await.expect("memory db");
        let orig = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            None,
            Some(257_000),
            spotify_ident("spotify:track:dreamsorig77"),
        )
        .await;
        let reissue = insert_song(
            &db,
            "Dreams",
            "Fleetwood Mac",
            Some(2017),
            Some(257_000),
            spotify_ident("spotify:track:dreamsre0017"),
        )
        .await;
        for (val, eid) in [("USWB10400046", &orig), ("us-wb1-04-00046", &reissue)] {
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('isrc', ?, ?)",
            )
            .bind(val)
            .bind(eid)
            .execute(db.pool())
            .await
            .expect("insert isrc");
        }

        let mut responses = HashMap::new();
        responses.insert(
            "https://open.spotify.com/embed/track/dreamsorig77".to_owned(),
            spotify_embed_html(257_000, "1977-02-04T00:00:00Z"),
        );

        let svc = CatalogService::new(&db);
        let mut dry_resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses: responses.clone() },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let dry_report = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions { dry_run: true, ..Default::default() },
                Some(&mut dry_resolver),
                &mut |_| {},
            )
            .await
            .expect("dry run");
        assert_eq!(dry_report.groups_merged, 1);
        assert_eq!(dry_report.metadata_updated, 1);
        assert_eq!(dry_report.merged_groups[0].survivor.id, orig);
        assert_eq!(dry_report.merged_groups[0].survivor.release_year, Some(1977));

        let mut live_resolver = CanonicalSongResolver::with_timing(
            MockFetcher { responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let live_report = svc
            .deduplicate_songs_with_resolver(
                &SongDeduplicationOptions::default(),
                Some(&mut live_resolver),
                &mut |_| {},
            )
            .await
            .expect("live run");
        assert_eq!(live_report.groups_merged, dry_report.groups_merged);
        assert_eq!(live_report.duplicates_folded, dry_report.duplicates_folded);
        assert_eq!(live_report.metadata_updated, dry_report.metadata_updated);
        assert_eq!(live_report.merged_groups[0].survivor.id, orig);
        let persisted = db.catalog().get_entry(&orig).await.expect("get").expect("exists");
        assert_eq!(persisted.release_year, Some(1977));
    }
}
