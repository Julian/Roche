use std::{
    cmp::Reverse,
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    future::Future,
    pin::Pin,
    time::Duration,
};

use roche_core::identity_norm::{normalize_isrc, normalize_musicbrainz_id};
use serde::Serialize;

use super::CatalogService;
use crate::{
    content::SafeHttpClient,
    db::{SongDedupApplyPlan, SongDedupIdentifierOp, SongDedupMergeOp, SongDedupSnapshot},
    service::{
        AppError,
        enrich::musicbrainz::{
            CanonicalFetchError, CanonicalJsonFetcher, CanonicalSongResolver,
            MUSICBRAINZ_USER_AGENT, SongLookupQuery, durations_compatible,
            has_song_remaster_suffix, normalize_exact_song_key, normalize_song_candidate_key,
            song_version_markers,
        },
    },
};

const DEDUP_HTTP_TIMEOUT: Duration = Duration::from_secs(10);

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

/// Progress update emitted while scanning and resolving candidate duplicate song groups.
#[derive(Debug, Clone)]
pub struct SongDedupProgress {
    pub songs_scanned: usize,
    pub groups_total: usize,
    pub groups_done: usize,
    pub current_label: Option<String>,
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
    pub lookup_errors: usize,
    pub unresolved_candidate_groups: usize,
    pub merged_groups: Vec<SongMergedGroupReport>,
    pub unresolved_groups: Vec<SongUnresolvedGroupReport>,
}

struct PreparedSong {
    snapshot: SongDedupSnapshot,
    stored_mbids: BTreeSet<String>,
    stored_isrcs: BTreeSet<String>,
    spotify_uris: Vec<String>,
    version_markers: BTreeSet<&'static str>,
}

struct ResolvedSongState {
    canonical_mbid: Option<String>,
    all_mbids: BTreeSet<String>,
    all_isrcs: BTreeSet<String>,
    used_remaster_hop: bool,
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
            groups_total: candidate_groups_processed,
            groups_done: 0,
            current_label: None,
        });

        let mut candidate_indices: Vec<usize> =
            selected_groups.iter().flat_map(|g| g.iter().copied()).collect();
        candidate_indices.sort_unstable();
        candidate_indices.dedup();

        // Resolve candidate groups one by one (Spotify duration backfill when missing, Deezer fast
        // pass first, MusicBrainz only when needed).
        let (mut resolved_map, raw_new_idents) = resolve_candidate_groups(
            &mut prepared,
            &selected_groups,
            songs_scanned,
            options.offline,
            resolver.as_deref_mut(),
            on_progress,
        )
        .await;
        let lookup_errors = resolver.as_ref().map_or(0, |r| r.lookup_errors());

        // Also pull in any live song outside `candidate_indices` that already owns a resolved
        // MBID or ISRC so cross-group/limit matches merge cleanly instead of silently colliding.
        let confirmation_indices =
            expand_with_existing_canonical_owners(&prepared, &candidate_indices, &mut resolved_map);

        // Confirm merges across resolved candidate songs via canonical MBID/ISRC first, then
        // (when online) fall back to exact artist + exact title + exact millisecond duration when
        // upstream APIs neither confirmed nor contradicted the pair.
        let confirmed = build_confirmed_merges(
            &prepared,
            &confirmation_indices,
            &candidate_indices,
            &resolved_map,
            !options.offline,
        );

        let canonical_identifiers = canonicalize_new_identifiers(
            &prepared,
            raw_new_idents,
            &confirmed.merged_id_to_survivor,
        );

        let unresolved_groups = build_unresolved_groups(
            &prepared,
            &selected_groups,
            &confirmed.merged_idx_to_survivor,
            &resolved_map,
        );

        let plan = SongDedupApplyPlan { merges: confirmed.merge_ops, canonical_identifiers };
        let (groups_merged, duplicates_folded, identifiers_persisted) = if options.dry_run {
            let dups: usize = plan.merges.iter().map(|m| m.duplicate_ids.len()).sum();
            (plan.merges.len(), dups, plan.canonical_identifiers.len())
        } else {
            let applied = self.repo.apply_song_dedup_plan(&plan).await?;
            (applied.groups_merged, applied.duplicates_folded, applied.identifiers_persisted)
        };

        Ok(SongDeduplicationReport {
            dry_run: options.dry_run,
            offline: options.offline,
            songs_scanned,
            offset: options.offset,
            candidate_groups_found,
            candidate_groups_processed,
            groups_merged,
            duplicates_folded,
            identifiers_persisted,
            lookup_errors,
            unresolved_candidate_groups: unresolved_groups.len(),
            merged_groups: confirmed.merged_groups,
            unresolved_groups,
        })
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

async fn resolve_candidate_groups<F: CanonicalJsonFetcher, P: FnMut(SongDedupProgress)>(
    prepared: &mut [PreparedSong],
    selected_groups: &[Vec<usize>],
    songs_scanned: usize,
    offline: bool,
    mut resolver: Option<&mut CanonicalSongResolver<F>>,
    on_progress: &mut P,
) -> (HashMap<usize, ResolvedSongState>, Vec<SongDedupIdentifierOp>) {
    let mut resolved_map: HashMap<usize, ResolvedSongState> = HashMap::new();
    let mut new_ident_ops: Vec<SongDedupIdentifierOp> = Vec::new();
    let groups_total = selected_groups.len();

    for (group_num, group) in selected_groups.iter().enumerate() {
        for &idx in group {
            resolved_map.entry(idx).or_insert_with(|| {
                let song = &prepared[idx];
                ResolvedSongState {
                    canonical_mbid: song.stored_mbids.iter().next().cloned(),
                    all_mbids: song.stored_mbids.clone(),
                    all_isrcs: song.stored_isrcs.clone(),
                    used_remaster_hop: false,
                }
            });
        }

        if !offline && let Some(res) = resolver.as_deref_mut() {
            resolve_one_group_online(prepared, group, res, &mut resolved_map, &mut new_ident_ops)
                .await;
        }

        let label = group.first().map(|&idx| {
            let s = &prepared[idx].snapshot;
            match s.creators.first() {
                Some(artist) if !artist.is_empty() => format!("{artist} — {}", s.title),
                _ => s.title.clone(),
            }
        });
        on_progress(SongDedupProgress {
            songs_scanned,
            groups_total,
            groups_done: group_num + 1,
            current_label: label,
        });
    }

    (resolved_map, new_ident_ops)
}

async fn backfill_group_spotify_meta<F: CanonicalJsonFetcher>(
    prepared: &mut [PreparedSong],
    group: &[usize],
    resolver: &mut CanonicalSongResolver<F>,
) {
    for &idx in group {
        let needs_meta = prepared[idx].snapshot.duration_ms.is_none()
            || prepared[idx].snapshot.release_year.is_none();
        let chosen_uri = prepared[idx]
            .snapshot
            .preferred_spotify_uri
            .as_deref()
            .filter(|pref| prepared[idx].spotify_uris.iter().any(|u| u == pref))
            .or_else(|| prepared[idx].spotify_uris.first().map(String::as_str))
            .map(ToOwned::to_owned);
        if needs_meta
            && let Some(uri) = chosen_uri
            && let Some(meta) = resolver.fetch_spotify_track_meta(&uri).await
        {
            if prepared[idx].snapshot.duration_ms.is_none() {
                prepared[idx].snapshot.duration_ms = meta.duration_ms;
            }
            if prepared[idx].snapshot.release_year.is_none() {
                prepared[idx].snapshot.release_year = meta.release_year;
            }
        }
    }
}

async fn resolve_one_group_online<F: CanonicalJsonFetcher>(
    prepared: &mut [PreparedSong],
    group: &[usize],
    resolver: &mut CanonicalSongResolver<F>,
    resolved_map: &mut HashMap<usize, ResolvedSongState>,
    new_ident_ops: &mut Vec<SongDedupIdentifierOp>,
) {
    backfill_group_spotify_meta(prepared, group, resolver).await;
    if !group_has_compatible_pair(prepared, group) {
        return;
    }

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
    resolved_map: &mut HashMap<usize, ResolvedSongState>,
) -> Vec<usize> {
    let mut mbid_owners: HashMap<&str, Vec<usize>> = HashMap::new();
    let mut isrc_owners: HashMap<&str, Vec<usize>> = HashMap::new();
    for (idx, song) in prepared.iter().enumerate() {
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
    raw_ops: Vec<SongDedupIdentifierOp>,
    merged_id_to_survivor: &HashMap<String, String>,
) -> Vec<SongDedupIdentifierOp> {
    let mut existing_owners: HashMap<(String, String), String> = HashMap::new();
    for song in prepared {
        let live_owner =
            merged_id_to_survivor.get(&song.snapshot.id).unwrap_or(&song.snapshot.id).clone();
        for ident in &song.snapshot.identifiers {
            existing_owners
                .entry((ident.scheme.clone(), ident.value.clone()))
                .or_insert_with(|| live_owner.clone());
        }
    }

    let mut planned_claims: HashMap<(String, String), String> = HashMap::new();
    let mut deduped: Vec<SongDedupIdentifierOp> = Vec::new();
    for op in raw_ops {
        let target_id = merged_id_to_survivor.get(&op.entry_id).unwrap_or(&op.entry_id).clone();
        let key = (op.scheme.clone(), op.value.clone());
        if existing_owners.contains_key(&key) {
            continue;
        }
        if planned_claims.contains_key(&key) {
            continue;
        }
        planned_claims.insert(key, target_id.clone());
        deduped.push(SongDedupIdentifierOp {
            entry_id: target_id,
            scheme: op.scheme,
            value: op.value,
        });
    }
    deduped
}

fn build_unresolved_groups(
    prepared: &[PreparedSong],
    selected_groups: &[Vec<usize>],
    merged_idx_to_survivor: &HashMap<usize, usize>,
    resolved_map: &HashMap<usize, ResolvedSongState>,
) -> Vec<SongUnresolvedGroupReport> {
    let mut unresolved_groups: Vec<SongUnresolvedGroupReport> = Vec::new();
    for group in selected_groups {
        let mut seen_reps: HashSet<usize> = HashSet::new();
        let mut live_reps: Vec<usize> = Vec::new();
        for &idx in group {
            let rep = merged_idx_to_survivor.get(&idx).copied().unwrap_or(idx);
            if seen_reps.insert(rep) {
                live_reps.push(rep);
            }
        }
        if live_reps.len() >= 2 && group_has_compatible_pair(prepared, &live_reps) {
            unresolved_groups.push(SongUnresolvedGroupReport {
                members: live_reps
                    .into_iter()
                    .map(|idx| summarize_member(&prepared[idx], resolved_map.get(&idx)))
                    .collect(),
            });
        }
    }
    unresolved_groups
}

fn prepare_song(snapshot: SongDedupSnapshot) -> PreparedSong {
    let mut stored_mbids = BTreeSet::new();
    let mut stored_isrcs = BTreeSet::new();
    let mut spotify_uris = Vec::new();

    for ident in &snapshot.identifiers {
        let scheme = ident.scheme.trim().to_ascii_lowercase().replace('-', "_");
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

    PreparedSong { snapshot, stored_mbids, stored_isrcs, spotify_uris, version_markers }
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

        for &idx in &members {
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
            let uri = song
                .snapshot
                .preferred_spotify_uri
                .as_deref()
                .filter(|pref| song.spotify_uris.iter().any(|u| u == pref))
                .or_else(|| song.spotify_uris.first().map(String::as_str))?;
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

fn survivor_sort_key(song: &PreparedSong) -> (bool, i32, Reverse<usize>, &str) {
    (
        has_song_remaster_suffix(&song.snapshot.title),
        song.snapshot.release_year.unwrap_or(i32::MAX),
        Reverse(song.snapshot.activity_count),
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
}
