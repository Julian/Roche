use std::{
    collections::{HashMap, HashSet},
    sync::LazyLock,
};

use roche_core::{
    UtcDateTime,
    feeds::extract_podcast_metadata_from_json_str,
    identity::canonicalize_url_match_key,
    math::strip_inline_math_delimiters,
    rebroadcast_match::{
        OriginalAirDateHint, REBROADCAST_DEFAULT_MIN_CONFIDENCE, RebroadcastEntryCandidate,
        RebroadcastMatchConfig, RebroadcastTier, detect_feed_rebroadcasts,
    },
};
use serde::Serialize;
use tokio::sync::Semaphore;

use crate::db::{
    AutoRebroadcastCueInput, AutoRebroadcastEdgeInput, Db, DbError, DbResult, FeedType, InboxState,
    RebroadcastScanEntryRow,
};

/// Concurrency cap for background post-poll incremental rebroadcast detection so bursty feed
/// refreshes never spawn unbounded CPU/SQLite scans concurrently.
static POST_POLL_REBROADCAST_SEMAPHORE: LazyLock<Semaphore> = LazyLock::new(|| Semaphore::new(2));

/// Options controlling [`scan_rebroadcasts`].
#[derive(Debug, Clone)]
pub struct RebroadcastScanOptions {
    /// Preview findings without mutating the database when `true`.
    pub dry_run: bool,
    /// Restrict the scan to a specific feed (UUID or exact title, scanned regardless of feed type).
    pub feed_id: Option<String>,
    /// Scan all feed types (RSS, `YouTube`, arXiv, podcasts) instead of podcast feeds only.
    pub all_feeds: bool,
    /// Minimum match confidence threshold (`None` uses [`REBROADCAST_DEFAULT_MIN_CONFIDENCE`]).
    pub min_confidence: Option<f64>,
    /// Include standalone self-declared reruns whose original entry is not present in the DB.
    pub include_standalone: bool,
}

impl Default for RebroadcastScanOptions {
    fn default() -> Self {
        Self {
            dry_run: true,
            feed_id: None,
            all_feeds: false,
            min_confidence: None,
            include_standalone: true,
        }
    }
}

/// Preview of the inbox/Reader policy action Roche would apply for a detected rebroadcast.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ProposedRebroadcastAction {
    /// A newer edition is already consumed/dismissed, or an earlier edition in the chain was
    /// already consumed/dismissed with no subsequent updates -> skip inbox / auto-queue, while
    /// still resolving to the newest edition if opened.
    AutoDismiss,
    /// An earlier edition in the chain was already consumed/dismissed, and this rebroadcast (or an
    /// intervening edition after the latest consumed/dismissed edition) carries update signals ->
    /// surface in inbox as an updated rebroadcast.
    SurfaceUpdatedRebroadcast,
    /// No other edition in the chain has been consumed or dismissed -> collapse duplicate in favor
    /// of the newest edition (preferring newest when opening any edition).
    PreferLatestEdition,
}

impl ProposedRebroadcastAction {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::AutoDismiss => "auto_dismiss",
            Self::SurfaceUpdatedRebroadcast => "surface_updated_rebroadcast",
            Self::PreferLatestEdition => "prefer_latest_edition",
        }
    }
}

/// Compact entry summary included in [`DiscoveredRebroadcastMatchView`],
/// [`RebroadcastEditionChainView`], and [`StandaloneRebroadcastView`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct RebroadcastEntrySummary {
    pub id: String,
    pub title: String,
    pub published_at: Option<UtcDateTime>,
    pub duration: Option<i64>,
    pub inbox_state: Option<InboxState>,
    pub is_consumed: bool,
    pub is_consumed_via_simulcast: bool,
    pub is_dismissed: bool,
    pub linked_simulcast_count: i64,
}

/// Hydrated same-feed rebroadcast pair returned by [`scan_rebroadcasts`].
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct DiscoveredRebroadcastMatchView {
    pub feed_id: String,
    pub feed_title: String,
    pub feed_type: FeedType,
    pub rebroadcast: RebroadcastEntrySummary,
    pub original: RebroadcastEntrySummary,
    pub root_original_id: String,
    pub canonical_latest_id: String,
    pub tier: RebroadcastTier,
    pub confidence: f64,
    pub reasons: Vec<String>,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
    pub days_apart: i64,
    pub duration_delta_secs: Option<i64>,
    pub original_air_hint: Option<OriginalAirDateHint>,
    pub proposed_action: ProposedRebroadcastAction,
}

/// Hydrated chronological edition chain (`[oldest, ..., newest]`) for a rebroadcasted episode.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct RebroadcastEditionChainView {
    pub feed_id: String,
    pub feed_title: String,
    pub root_original_id: String,
    pub canonical_latest_id: String,
    pub has_updates: bool,
    pub editions: Vec<RebroadcastEntrySummary>,
}

/// Hydrated standalone rebroadcast cue (original episode not present in the feed's DB).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct StandaloneRebroadcastView {
    pub feed_id: String,
    pub feed_title: String,
    pub feed_type: FeedType,
    pub entry: RebroadcastEntrySummary,
    pub cues: Vec<String>,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
    pub original_air_hint: Option<OriginalAirDateHint>,
}

/// Complete report returned by `roche rebroadcast scan`.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct RebroadcastScanReport {
    pub dry_run: bool,
    pub min_confidence: f64,
    pub feeds_scanned: usize,
    pub entries_scanned: usize,
    pub feeds_with_findings: usize,
    pub links_created: usize,
    pub links_updated: usize,
    pub cues_created: usize,
    pub queue_swapped: usize,
    pub queue_pruned: usize,
    pub matches: Vec<DiscoveredRebroadcastMatchView>,
    pub chains: Vec<RebroadcastEditionChainView>,
    pub standalone: Vec<StandaloneRebroadcastView>,
}

/// Compact summary returned by `POST /api/v1/rebroadcast/scan` for Web/Android UI feedback.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct RebroadcastScanSummary {
    pub dry_run: bool,
    pub feeds_scanned: usize,
    pub entries_scanned: usize,
    pub feeds_with_findings: usize,
    pub matches_found: usize,
    pub chains_found: usize,
    pub standalone_found: usize,
    pub links_created: usize,
    pub links_updated: usize,
    pub cues_created: usize,
    pub queue_swapped: usize,
    pub queue_pruned: usize,
}

impl RebroadcastScanReport {
    #[must_use]
    pub const fn to_summary(&self) -> RebroadcastScanSummary {
        RebroadcastScanSummary {
            dry_run: self.dry_run,
            feeds_scanned: self.feeds_scanned,
            entries_scanned: self.entries_scanned,
            feeds_with_findings: self.feeds_with_findings,
            matches_found: self.matches.len(),
            chains_found: self.chains.len(),
            standalone_found: self.standalone.len(),
            links_created: self.links_created,
            links_updated: self.links_updated,
            cues_created: self.cues_created,
            queue_swapped: self.queue_swapped,
            queue_pruned: self.queue_pruned,
        }
    }
}

struct ScanFeedInfo {
    id: String,
    title: String,
    source_type: FeedType,
    feed_url: String,
    site_url: Option<String>,
}

fn plain_title(raw: &str) -> String {
    strip_inline_math_delimiters(raw)
}

fn resolve_target_feed_id(feeds: &[ScanFeedInfo], raw_ref: &str) -> DbResult<String> {
    let trimmed = raw_ref.trim();
    if trimmed.is_empty() {
        return Err(DbError::InvalidInput("Feed filter must be non-empty".to_owned()));
    }
    if let Some(exact_id) = feeds.iter().find(|f| f.id == trimmed) {
        return Ok(exact_id.id.clone());
    }
    let lowered = trimmed.to_lowercase();
    let title_matches: Vec<&ScanFeedInfo> =
        feeds.iter().filter(|f| f.title.trim().to_lowercase() == lowered).collect();
    match title_matches.as_slice() {
        [single] => Ok(single.id.clone()),
        [] => Err(DbError::NotFound(format!("Feed '{trimmed}'"))),
        _ => Err(DbError::AmbiguousLookup {
            query: trimmed.to_owned(),
            candidates: title_matches
                .iter()
                .map(|f| format!("'{}' (type={}, id={})", f.title, f.source_type.as_str(), f.id))
                .collect(),
        }),
    }
}

fn to_entry_summary(row: &RebroadcastScanEntryRow) -> RebroadcastEntrySummary {
    RebroadcastEntrySummary {
        id: row.id.clone(),
        title: plain_title(&row.title),
        published_at: row.published_at,
        duration: row.duration,
        inbox_state: row.inbox_state,
        is_consumed: row.is_group_consumed,
        is_consumed_via_simulcast: row.is_group_consumed && !row.is_directly_consumed,
        is_dismissed: row.is_group_dismissed,
        linked_simulcast_count: row.linked_simulcast_count,
    }
}

fn to_match_candidate(
    row: RebroadcastScanEntryRow,
    feed_title: String,
) -> RebroadcastEntryCandidate {
    let pod_meta = extract_podcast_metadata_from_json_str(&row.metadata_json);
    let chapter_titles = pod_meta.chapters.into_iter().map(|c| c.title).collect();
    RebroadcastEntryCandidate {
        id: row.id,
        title: row.title,
        summary: row.summary,
        content_html: row.content_html,
        url: row.url,
        url_match_key: row.url_match_key,
        audio_url: row.audio_url,
        duration_secs: row.duration,
        transcript_url: pod_meta.podcastindex_transcript_url,
        chapter_titles,
        published_at_secs: row.published_at.map(UtcDateTime::timestamp_secs),
        created_at_secs: row.created_at.timestamp_secs(),
        feed_title,
    }
}

fn classify_proposed_action(
    original: &RebroadcastEntrySummary,
    match_has_updates: bool,
    chain_editions: Option<&[String]>,
    chain_pos: Option<usize>,
    summary_by_id: &HashMap<String, RebroadcastEntrySummary>,
    updates_by_rebroadcast_id: &HashMap<String, bool>,
) -> ProposedRebroadcastAction {
    if let (Some(editions), Some(pos_k)) = (chain_editions, chain_pos) {
        let is_satisfied =
            |id: &str| summary_by_id.get(id).is_some_and(|s| s.is_consumed || s.is_dismissed);

        // Directional rule: finishing or dismissing a strictly newer edition satisfies older ones.
        if editions[(pos_k + 1)..].iter().any(|id| is_satisfied(id)) {
            return ProposedRebroadcastAction::AutoDismiss;
        }

        // Otherwise inspect strictly earlier editions in chronological order `[0..pos_k)`.
        let latest_satisfied_idx = editions[..pos_k].iter().rposition(|id| is_satisfied(id));
        return latest_satisfied_idx.map_or(ProposedRebroadcastAction::PreferLatestEdition, |c| {
            let has_intervening_update = match_has_updates
                || editions[(c + 1)..=pos_k]
                    .iter()
                    .any(|id| updates_by_rebroadcast_id.get(id.as_str()).copied().unwrap_or(false));
            if has_intervening_update {
                ProposedRebroadcastAction::SurfaceUpdatedRebroadcast
            } else {
                ProposedRebroadcastAction::AutoDismiss
            }
        });
    }

    if original.is_consumed || original.is_dismissed {
        if match_has_updates {
            ProposedRebroadcastAction::SurfaceUpdatedRebroadcast
        } else {
            ProposedRebroadcastAction::AutoDismiss
        }
    } else {
        ProposedRebroadcastAction::PreferLatestEdition
    }
}

/// Runs a rebroadcast discovery scan across subscribed feeds (podcast feeds by default, or all
/// feeds / a specific feed via [`RebroadcastScanOptions`]), persisting newly discovered links and
/// standalone cues unless `opts.dry_run` is `true`.
#[allow(clippy::too_many_lines)]
pub async fn scan_rebroadcasts(
    db: &Db,
    opts: RebroadcastScanOptions,
) -> DbResult<RebroadcastScanReport> {
    let min_confidence = opts.min_confidence.unwrap_or(REBROADCAST_DEFAULT_MIN_CONFIDENCE);
    if !min_confidence.is_finite() || !(0.0..=1.0).contains(&min_confidence) {
        return Err(DbError::InvalidInput(
            "min_confidence must be a finite number between 0.0 and 1.0".to_owned(),
        ));
    }

    let raw_feeds = db.simulcast().list_scan_feeds().await?;
    let all_feeds: Vec<ScanFeedInfo> = raw_feeds
        .into_iter()
        .map(|f| ScanFeedInfo {
            id: f.id,
            title: plain_title(&f.title),
            source_type: f.source_type,
            feed_url: f.feed_url,
            site_url: f.site_url,
        })
        .collect();

    let target_feed_id = match opts.feed_id.as_deref() {
        Some(raw) => Some(resolve_target_feed_id(&all_feeds, raw)?),
        None => None,
    };

    let selected_feeds: Vec<&ScanFeedInfo> = all_feeds
        .iter()
        .filter(|f| {
            if let Some(ref tfid) = target_feed_id {
                &f.id == tfid
            } else {
                opts.all_feeds || f.source_type == FeedType::Podcast
            }
        })
        .collect();

    let config = RebroadcastMatchConfig { min_confidence };
    let mut entries_scanned = 0usize;
    let mut feeds_with_findings = 0usize;
    let mut links_created = 0usize;
    let mut links_updated = 0usize;
    let mut cues_created = 0usize;
    let mut queue_swapped = 0usize;
    let mut queue_pruned = 0usize;
    let mut matches: Vec<DiscoveredRebroadcastMatchView> = Vec::new();
    let mut chains: Vec<RebroadcastEditionChainView> = Vec::new();
    let mut standalone: Vec<StandaloneRebroadcastView> = Vec::new();

    for feed in &selected_feeds {
        let rows = db.rebroadcast().list_scan_entries_for_feed(&feed.id).await?;
        if rows.is_empty() {
            continue;
        }
        entries_scanned += rows.len();

        let (existing_pairs, active_pairs) =
            db.rebroadcast().list_existing_link_pairs_for_feed(&feed.id).await?;
        let rejected_pairs: HashSet<(String, String)> =
            existing_pairs.difference(&active_pairs).cloned().collect();
        let rejected_cue_ids =
            db.rebroadcast().list_rejected_cue_entry_ids_for_feed(&feed.id).await?;
        let mut active_linked_entry_ids: HashSet<String> =
            HashSet::with_capacity(active_pairs.len() * 2);
        for (o, r) in &active_pairs {
            active_linked_entry_ids.insert(o.clone());
            active_linked_entry_ids.insert(r.clone());
        }

        let mut blocked_keys: HashSet<String> = HashSet::new();
        if let Some(k) = canonicalize_url_match_key(&feed.feed_url) {
            blocked_keys.insert(k);
        }
        if let Some(ref su) = feed.site_url
            && let Some(k) = canonicalize_url_match_key(su)
        {
            blocked_keys.insert(k);
        }

        let mut summary_by_id: HashMap<String, RebroadcastEntrySummary> =
            HashMap::with_capacity(rows.len());
        let mut candidates: Vec<RebroadcastEntryCandidate> = Vec::with_capacity(rows.len());
        for row in rows {
            summary_by_id.insert(row.id.clone(), to_entry_summary(&row));
            candidates.push(to_match_candidate(row, feed.title.clone()));
        }

        let detection = tokio::task::spawn_blocking(move || {
            detect_feed_rebroadcasts(&candidates, &blocked_keys, config)
        })
        .await
        .map_err(|err| DbError::Internal(format!("Rebroadcast matching task failed: {err}")))?;

        let accepted_matches: Vec<_> = detection
            .matches
            .into_iter()
            .filter(|m| {
                let fwd = (m.original_id.clone(), m.rebroadcast_id.clone());
                let rev = (m.rebroadcast_id.clone(), m.original_id.clone());
                if rejected_pairs.contains(&fwd) {
                    return false;
                }
                // Only suppress on a reverse-direction `rejected` edge when the forward pair is
                // not already active (a resolved 2-cycle leaves forward=linked, reverse=rejected).
                !rejected_pairs.contains(&rev) || active_pairs.contains(&fwd)
            })
            .collect();
        for m in &accepted_matches {
            active_linked_entry_ids.insert(m.original_id.clone());
            active_linked_entry_ids.insert(m.rebroadcast_id.clone());
        }
        let accepted_standalone: Vec<_> = detection
            .standalone
            .into_iter()
            .filter(|c| {
                !rejected_cue_ids.contains(&c.entry_id)
                    && !active_linked_entry_ids.contains(&c.entry_id)
            })
            .collect();

        if !opts.dry_run && (!accepted_matches.is_empty() || !accepted_standalone.is_empty()) {
            let edge_inputs: Vec<AutoRebroadcastEdgeInput> = accepted_matches
                .iter()
                .map(|m| AutoRebroadcastEdgeInput {
                    original_entry_id: m.original_id.clone(),
                    rebroadcast_entry_id: m.rebroadcast_id.clone(),
                    confidence: m.confidence,
                    match_tier: m.tier,
                    reasons: m.reasons.clone(),
                    has_updates: m.has_updates,
                    update_reasons: m.update_reasons.clone(),
                })
                .collect();
            let cue_inputs: Vec<AutoRebroadcastCueInput> = if opts.include_standalone {
                accepted_standalone
                    .iter()
                    .map(|c| AutoRebroadcastCueInput {
                        entry_id: c.entry_id.clone(),
                        cues: c.cues.clone(),
                        has_updates: c.has_updates,
                        update_reasons: c.update_reasons.clone(),
                        original_air_hint: c
                            .original_air_hint
                            .map(OriginalAirDateHint::format_short),
                    })
                    .collect()
            } else {
                Vec::new()
            };
            let applied =
                db.rebroadcast().apply_feed_scan_results(&edge_inputs, &cue_inputs, None).await?;
            links_created += applied.links_created;
            links_updated += applied.links_updated;
            cues_created += applied.cues_created;
            queue_swapped += applied.queue_swapped;
            queue_pruned += applied.queue_pruned;
        }

        let feed_found = !accepted_matches.is_empty()
            || (opts.include_standalone && !accepted_standalone.is_empty());
        if feed_found {
            feeds_with_findings += 1;
        }

        let accepted_member_ids: HashSet<&str> = accepted_matches
            .iter()
            .flat_map(|m| [m.original_id.as_str(), m.rebroadcast_id.as_str()])
            .collect();
        let filtered_chains: Vec<_> = detection
            .chains
            .into_iter()
            .filter_map(|mut chain| {
                chain.edition_ids.retain(|id| accepted_member_ids.contains(id.as_str()));
                if chain.edition_ids.len() < 2 {
                    return None;
                }
                chain.root_original_id = chain.edition_ids[0].clone();
                chain.canonical_latest_id = chain.edition_ids[chain.edition_ids.len() - 1].clone();
                Some(chain)
            })
            .collect();

        let updates_by_rebroadcast_id: HashMap<String, bool> =
            accepted_matches.iter().map(|m| (m.rebroadcast_id.clone(), m.has_updates)).collect();
        let mut chain_pos_by_id: HashMap<&str, (usize, usize)> = HashMap::new();
        for (chain_idx, chain) in filtered_chains.iter().enumerate() {
            for (pos, ed_id) in chain.edition_ids.iter().enumerate() {
                chain_pos_by_id.insert(ed_id.as_str(), (chain_idx, pos));
            }
        }

        for m in accepted_matches {
            let (Some(reb), Some(orig)) =
                (summary_by_id.get(&m.rebroadcast_id), summary_by_id.get(&m.original_id))
            else {
                continue;
            };
            let (chain_editions, chain_pos) = chain_pos_by_id
                .get(m.rebroadcast_id.as_str())
                .map_or((None, None), |&(ci, pos)| {
                    (Some(filtered_chains[ci].edition_ids.as_slice()), Some(pos))
                });
            let proposed_action = classify_proposed_action(
                orig,
                m.has_updates,
                chain_editions,
                chain_pos,
                &summary_by_id,
                &updates_by_rebroadcast_id,
            );
            matches.push(DiscoveredRebroadcastMatchView {
                feed_id: feed.id.clone(),
                feed_title: feed.title.clone(),
                feed_type: feed.source_type,
                rebroadcast: reb.clone(),
                original: orig.clone(),
                root_original_id: m.root_original_id,
                canonical_latest_id: m.canonical_latest_id,
                tier: m.tier,
                confidence: m.confidence,
                reasons: m.reasons,
                has_updates: m.has_updates,
                update_reasons: m.update_reasons,
                days_apart: m.days_apart,
                duration_delta_secs: m.duration_delta_secs,
                original_air_hint: m.original_air_hint,
                proposed_action,
            });
        }

        for chain in filtered_chains {
            let editions: Vec<RebroadcastEntrySummary> =
                chain.edition_ids.iter().filter_map(|id| summary_by_id.get(id).cloned()).collect();
            if editions.len() >= 2 {
                chains.push(RebroadcastEditionChainView {
                    feed_id: feed.id.clone(),
                    feed_title: feed.title.clone(),
                    root_original_id: chain.root_original_id,
                    canonical_latest_id: chain.canonical_latest_id,
                    has_updates: chain.has_updates,
                    editions,
                });
            }
        }

        if opts.include_standalone {
            for cue in accepted_standalone {
                if let Some(entry) = summary_by_id.get(&cue.entry_id) {
                    standalone.push(StandaloneRebroadcastView {
                        feed_id: feed.id.clone(),
                        feed_title: feed.title.clone(),
                        feed_type: feed.source_type,
                        entry: entry.clone(),
                        cues: cue.cues,
                        has_updates: cue.has_updates,
                        update_reasons: cue.update_reasons,
                        original_air_hint: cue.original_air_hint,
                    });
                }
            }
        }
    }

    matches.sort_by(|a, b| {
        b.confidence
            .total_cmp(&a.confidence)
            .then_with(|| a.feed_title.cmp(&b.feed_title))
            .then_with(|| a.rebroadcast.id.as_bytes().cmp(b.rebroadcast.id.as_bytes()))
    });
    chains.sort_by(|a, b| {
        b.editions
            .len()
            .cmp(&a.editions.len())
            .then_with(|| a.feed_title.cmp(&b.feed_title))
            .then_with(|| a.canonical_latest_id.as_bytes().cmp(b.canonical_latest_id.as_bytes()))
    });
    standalone.sort_by(|a, b| {
        b.entry
            .published_at
            .cmp(&a.entry.published_at)
            .then_with(|| a.feed_title.cmp(&b.feed_title))
            .then_with(|| a.entry.id.as_bytes().cmp(b.entry.id.as_bytes()))
    });

    Ok(RebroadcastScanReport {
        dry_run: opts.dry_run,
        min_confidence,
        feeds_scanned: selected_feeds.len(),
        entries_scanned,
        feeds_with_findings,
        links_created,
        links_updated,
        cues_created,
        queue_swapped,
        queue_pruned,
        matches,
        chains,
        standalone,
    })
}

/// Runs incremental same-feed rebroadcast detection for newly polled podcast episodes.
///
/// Persists any detected rebroadcast links (with transitive chain closure) and standalone cues
/// involving `inserted_entry_ids`, swaps unread queued older editions in Audio `Up Next` in-place
/// for the newest edition, and prunes newly polled rebroadcasts of already-consumed/dismissed
/// episodes from Audio `Up Next` (so pure reruns are auto-dismissed and updated rebroadcasts
/// surface in Inbox only).
///
/// Non-fatal: logs warnings on unexpected DB errors so feed polling never fails.
pub async fn auto_detect_rebroadcasts_after_feed_poll(
    db: &Db,
    feed_id: &str,
    inserted_entry_ids: &[String],
) {
    if inserted_entry_ids.is_empty() {
        return;
    }
    let Ok(_permit) = POST_POLL_REBROADCAST_SEMAPHORE.acquire().await else {
        return;
    };
    if let Err(err) =
        auto_detect_rebroadcasts_after_feed_poll_inner(db, feed_id, inserted_entry_ids).await
    {
        tracing::warn!(
            feed_id,
            inserted_count = inserted_entry_ids.len(),
            error = %err,
            "Incremental post-poll rebroadcast detection failed"
        );
    }
}

async fn auto_detect_rebroadcasts_after_feed_poll_inner(
    db: &Db,
    feed_id: &str,
    inserted_entry_ids: &[String],
) -> DbResult<()> {
    let Some(feed) = db.feeds().get(feed_id).await? else {
        return Ok(());
    };
    if feed.feed_type != FeedType::Podcast {
        return Ok(());
    }

    let rows = db.rebroadcast().list_scan_entries_for_feed(feed_id).await?;
    if rows.is_empty() {
        return Ok(());
    }

    let mut blocked_keys: HashSet<String> = HashSet::new();
    if let Some(k) = canonicalize_url_match_key(feed.url.as_str()) {
        blocked_keys.insert(k);
    }
    if let Some(ref su) = feed.site_url
        && let Some(k) = canonicalize_url_match_key(su)
    {
        blocked_keys.insert(k);
    }

    let feed_title = plain_title(feed.title.as_deref().unwrap_or(feed.url.as_str()));
    let candidates: Vec<RebroadcastEntryCandidate> =
        rows.into_iter().map(|row| to_match_candidate(row, feed_title.clone())).collect();
    let detection = tokio::task::spawn_blocking(move || {
        detect_feed_rebroadcasts(&candidates, &blocked_keys, RebroadcastMatchConfig::default())
    })
    .await
    .map_err(|err| DbError::Internal(format!("Rebroadcast matching task failed: {err}")))?;

    let inserted_set: HashSet<String> = inserted_entry_ids.iter().cloned().collect();
    let edge_inputs: Vec<AutoRebroadcastEdgeInput> = detection
        .matches
        .into_iter()
        .filter(|m| {
            inserted_set.contains(&m.rebroadcast_id) || inserted_set.contains(&m.original_id)
        })
        .map(|m| AutoRebroadcastEdgeInput {
            original_entry_id: m.original_id,
            rebroadcast_entry_id: m.rebroadcast_id,
            confidence: m.confidence,
            match_tier: m.tier,
            reasons: m.reasons,
            has_updates: m.has_updates,
            update_reasons: m.update_reasons,
        })
        .collect();
    let cue_inputs: Vec<AutoRebroadcastCueInput> = detection
        .standalone
        .into_iter()
        .filter(|c| inserted_set.contains(&c.entry_id))
        .map(|c| AutoRebroadcastCueInput {
            entry_id: c.entry_id,
            cues: c.cues,
            has_updates: c.has_updates,
            update_reasons: c.update_reasons,
            original_air_hint: c.original_air_hint.map(OriginalAirDateHint::format_short),
        })
        .collect();

    if !edge_inputs.is_empty() || !cue_inputs.is_empty() {
        let _ = db
            .rebroadcast()
            .apply_feed_scan_results(&edge_inputs, &cue_inputs, Some(&inserted_set))
            .await?;
    }
    Ok(())
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use roche_core::simulcast::EntryLinkOrigin;
    use url::Url;

    use super::*;
    use crate::{
        db::{ContentType, CreateFeedParams, NewItem},
        domain::ConsumptionStatus,
    };

    fn utc(s: &str) -> UtcDateTime {
        UtcDateTime::parse_rfc3339(s).unwrap()
    }

    #[tokio::test]
    async fn scan_rebroadcasts_classifies_simulcast_consumed_updated_chains_and_standalone() {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        let pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/curious.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Curious Minds"),
                    site_url: Some("https://curious.example.org/"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let yt_feed = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC9999999999999999999999",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Curious Minds"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let rss_feed = db
            .feeds()
            .create_with_params(
                FeedType::Rss,
                &Url::parse("https://blog.example.org/feed.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Curious Blog"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        // 1. Original podcast ep linked to YouTube video where USER CONSUMED THE YOUTUBE VIDEO.
        let orig_sim = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "101 - Quantum Error Correction Explained",
                url: &Url::parse("https://curious.example.org/ep/101").unwrap(),
                author: None,
                published_at: Some(utc("2023-03-10T12:00:00Z")),
                summary: Some("How surface codes protect fragile qubits from decoherence."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let yt_sim = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Quantum Error Correction Explained | Curious Minds #101",
                url: &Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
                author: None,
                published_at: Some(utc("2023-03-10T12:00:00Z")),
                summary: Some("Video version."),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        db.simulcast()
            .link_entries(&orig_sim.id, &yt_sim.id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        db.catalog()
            .log_consumption(&yt_sim.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        let pure_rerun = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Encore: Quantum Error Correction Explained",
                url: &Url::parse("https://curious.example.org/ep/301-encore").unwrap(),
                author: None,
                published_at: Some(utc("2025-12-20T12:00:00Z")),
                summary: Some("Originally aired March 10, 2023. How surface codes protect fragile qubits from decoherence."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        // 2. Consumed original followed by an UPDATED rebroadcast -> SurfaceUpdatedRebroadcast.
        let orig_upd = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "115 - Deep Sea Hydrothermal Vents",
                url: &Url::parse("https://curious.example.org/ep/115").unwrap(),
                author: None,
                published_at: Some(utc("2023-06-01T12:00:00Z")),
                summary: Some("Exploring chemosynthetic ecosystems on the ocean floor."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        db.catalog()
            .log_consumption(&orig_upd.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let updated_rerun = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Rebroadcast: Deep Sea Hydrothermal Vents (Updated)",
                url: &Url::parse("https://curious.example.org/ep/315-updated").unwrap(),
                author: None,
                published_at: Some(utc("2026-01-15T12:00:00Z")),
                summary: Some("We check back in with a new interview on the 2025 expedition."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        // 3. Unread 3-edition chain -> PreferLatestEdition with newest as canonical_latest_id.
        let v1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "The History of Concrete",
                url: &Url::parse("https://curious.example.org/ep/concrete-1").unwrap(),
                author: None,
                published_at: Some(utc("2022-01-10T12:00:00Z")),
                summary: Some("Roman pozzolana and modern Portland cement."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let v2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Classic: The History of Concrete",
                url: &Url::parse("https://curious.example.org/ep/concrete-2").unwrap(),
                author: None,
                published_at: Some(utc("2024-02-10T12:00:00Z")),
                summary: Some("Roman pozzolana and modern Portland cement."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let v3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "From the Vault: The History of Concrete",
                url: &Url::parse("https://curious.example.org/ep/concrete-3").unwrap(),
                author: None,
                published_at: Some(utc("2026-03-10T12:00:00Z")),
                summary: Some("Roman pozzolana and modern Portland cement."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        // 4. Standalone rerun whose original is not in DB.
        let standalone_ep = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "From the Archive: Lost Languages of the Bronze Age",
                url: &Url::parse("https://curious.example.org/ep/bronze-archive").unwrap(),
                author: None,
                published_at: Some(utc("2026-04-01T12:00:00Z")),
                summary: Some("Originally aired in October 2018."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        // 5. RSS feed duplicate (excluded by default, included with all_feeds=true).
        let _rss_v1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&rss_feed.id),
                title: "Writing Reliable SQLite Migrations",
                url: &Url::parse("https://blog.example.org/sqlite-2023").unwrap(),
                author: None,
                published_at: Some(utc("2023-05-01T12:00:00Z")),
                summary: Some("Lessons learned from schema evolution."),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let _rss_v2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&rss_feed.id),
                title: "Repost: Writing Reliable SQLite Migrations",
                url: &Url::parse("https://blog.example.org/sqlite-2026").unwrap(),
                author: None,
                published_at: Some(utc("2026-05-01T12:00:00Z")),
                summary: Some("Lessons learned from schema evolution."),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        // Default scan: podcast feeds only.
        let report = scan_rebroadcasts(&db, RebroadcastScanOptions::default()).await.unwrap();
        assert!(report.dry_run);
        assert_eq!(report.feeds_scanned, 1);
        assert_eq!(report.feeds_with_findings, 1);
        assert_eq!(report.matches.len(), 4);

        let sim_match = report
            .matches
            .iter()
            .find(|m| m.rebroadcast.id == pure_rerun.id)
            .expect("simulcast-consumed rerun matched");
        assert_eq!(sim_match.original.id, orig_sim.id);
        assert!(sim_match.original.is_consumed);
        assert!(sim_match.original.is_consumed_via_simulcast);
        assert_eq!(sim_match.original.linked_simulcast_count, 1);
        assert_eq!(sim_match.proposed_action, ProposedRebroadcastAction::AutoDismiss);

        let upd_match = report
            .matches
            .iter()
            .find(|m| m.rebroadcast.id == updated_rerun.id)
            .expect("updated rerun matched");
        assert_eq!(upd_match.original.id, orig_upd.id);
        assert!(upd_match.has_updates);
        assert_eq!(upd_match.proposed_action, ProposedRebroadcastAction::SurfaceUpdatedRebroadcast);

        let concrete_chain = report
            .chains
            .iter()
            .find(|c| c.root_original_id == v1.id)
            .expect("3-edition chain resolved");
        assert_eq!(concrete_chain.editions.len(), 3);
        assert_eq!(concrete_chain.canonical_latest_id, v3.id);
        assert!(
            report
                .matches
                .iter()
                .filter(|m| m.rebroadcast.id == v2.id || m.rebroadcast.id == v3.id)
                .all(|m| {
                    m.canonical_latest_id == v3.id
                        && m.proposed_action == ProposedRebroadcastAction::PreferLatestEdition
                })
        );

        assert_eq!(report.standalone.len(), 1);
        assert_eq!(report.standalone[0].entry.id, standalone_ep.id);

        // `include_standalone = false` hides standalone cues.
        let no_solo = scan_rebroadcasts(
            &db,
            RebroadcastScanOptions { include_standalone: false, ..Default::default() },
        )
        .await
        .unwrap();
        assert_eq!(no_solo.standalone, Vec::new());

        // `all_feeds = true` includes RSS feed too.
        let all_report = scan_rebroadcasts(
            &db,
            RebroadcastScanOptions { all_feeds: true, ..Default::default() },
        )
        .await
        .unwrap();
        assert_eq!(all_report.feeds_scanned, 3);
        assert_eq!(all_report.matches.len(), 5);

        // Targeting an RSS feed explicitly by title works without `--all-feeds`.
        let rss_only = scan_rebroadcasts(
            &db,
            RebroadcastScanOptions {
                feed_id: Some("Curious Blog".to_owned()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
        assert_eq!(rss_only.feeds_scanned, 1);
        assert_eq!(rss_only.matches.len(), 1);

        // Invalid confidence rejected.
        let bad = scan_rebroadcasts(
            &db,
            RebroadcastScanOptions { min_confidence: Some(1.5), ..Default::default() },
        )
        .await;
        assert!(matches!(bad, Err(DbError::InvalidInput(_))));
    }

    #[tokio::test]
    async fn scan_rebroadcasts_handles_entries_with_content_and_no_entry_state_row() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/stateless.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Stateless Pod"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let yt_feed = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC8888888888888888888888",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Stateless Video"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        let orig = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "The Secret Life of Lichens",
                url: &Url::parse("https://stateless.example.org/ep/lichens").unwrap(),
                author: None,
                published_at: Some(utc("2023-05-01T12:00:00Z")),
                summary: Some("Symbiotic partnerships between fungi and algae."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let rerun = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Encore: The Secret Life of Lichens",
                url: &Url::parse("https://stateless.example.org/ep/lichens-encore").unwrap(),
                author: None,
                published_at: Some(utc("2025-05-01T12:00:00Z")),
                summary: Some("Symbiotic partnerships between fungi and algae."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        // Second stateless entry linked to a dismissed YouTube simulcast sibling.
        let orig_sim_dismissed = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Magnetic Reversals of Planet Earth",
                url: &Url::parse("https://stateless.example.org/ep/magnetics").unwrap(),
                author: None,
                published_at: Some(utc("2023-08-01T12:00:00Z")),
                summary: Some("Paleomagnetism preserved in mid-ocean ridge basalt."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let yt_dismissed = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Magnetic Reversals of Planet Earth",
                url: &Url::parse("https://www.youtube.com/watch?v=9bZkp7q19f0").unwrap(),
                author: None,
                published_at: Some(utc("2023-08-01T12:00:00Z")),
                summary: Some("Video version."),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        db.simulcast()
            .link_entries(&orig_sim_dismissed.id, &yt_dismissed.id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        db.items().dismiss(&yt_dismissed.id).await.unwrap();

        let rerun_sim = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Rebroadcast: Magnetic Reversals of Planet Earth",
                url: &Url::parse("https://stateless.example.org/ep/magnetics-rerun").unwrap(),
                author: None,
                published_at: Some(utc("2025-08-01T12:00:00Z")),
                summary: Some("Paleomagnetism preserved in mid-ocean ridge basalt."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        // Remove `entry_state` rows while keeping `entry_content` rows so `IS_LIVE_ITEM_SQL`
        // admits both originals with `es.inbox_state IS NULL`.
        sqlx::query("DELETE FROM entry_state WHERE entry_id IN (?, ?)")
            .bind(&orig.id)
            .bind(&orig_sim_dismissed.id)
            .execute(db.pool())
            .await
            .unwrap();

        let report = scan_rebroadcasts(&db, RebroadcastScanOptions::default()).await.unwrap();
        assert_eq!(report.matches.len(), 2);

        let m_lichen =
            report.matches.iter().find(|m| m.rebroadcast.id == rerun.id).expect("lichen matched");
        assert_eq!(m_lichen.original.inbox_state, None);
        assert!(!m_lichen.original.is_dismissed);
        assert_eq!(m_lichen.proposed_action, ProposedRebroadcastAction::PreferLatestEdition);

        let m_mag = report
            .matches
            .iter()
            .find(|m| m.rebroadcast.id == rerun_sim.id)
            .expect("magnetics matched");
        assert_eq!(m_mag.original.inbox_state, None);
        assert!(m_mag.original.is_dismissed);
        assert_eq!(m_mag.proposed_action, ProposedRebroadcastAction::AutoDismiss);
    }

    #[tokio::test]
    async fn scan_rebroadcasts_classifies_multi_edition_chain_actions_across_all_editions() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/chains.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Chain Pod"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        let attach_audio = |entry_id: String, url: String| {
            let pool = db.pool().clone();
            async move {
                sqlx::query(
                    "INSERT INTO entry_media (id, entry_id, media_type, remote_url, created_at)
                     VALUES (?, ?, 'audio', ?, '2026-01-01T00:00:00Z')",
                )
                .bind(format!("enclosure:{entry_id}"))
                .bind(&entry_id)
                .bind(&url)
                .execute(&pool)
                .await
                .unwrap();
            }
        };

        // Chain A: v1 unread, v2 consumed, v3 pure rerun (even if v3 matches v1 on tie-breaker)
        // -> v3 MUST be AutoDismiss because v2 was already consumed.
        let a1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Cartography of Ancient Trade Routes",
                url: &Url::parse("https://chains.example.org/a1").unwrap(),
                author: None,
                published_at: Some(utc("2022-01-10T12:00:00Z")),
                summary: Some("Silk Road maps and early navigational atlases."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let a2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Encore: Cartography of Ancient Trade Routes",
                url: &Url::parse("https://chains.example.org/a2").unwrap(),
                author: None,
                published_at: Some(utc("2024-01-10T12:00:00Z")),
                summary: Some("Silk Road maps and early navigational atlases."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let a3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Classic: Cartography of Ancient Trade Routes",
                url: &Url::parse("https://chains.example.org/a3").unwrap(),
                author: None,
                published_at: Some(utc("2026-01-10T12:00:00Z")),
                summary: Some("Silk Road maps and early navigational atlases."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        db.catalog()
            .log_consumption(&a2.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        // Chain B: v1 consumed, v2 unread, v3 matches v2 via v2's reused audio URL -> AutoDismiss.
        let b1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Economics of Urban Transit Networks",
                url: &Url::parse("https://chains.example.org/b1").unwrap(),
                author: None,
                published_at: Some(utc("2022-03-10T12:00:00Z")),
                summary: Some("Farebox recovery ratios and rail infrastructure costs."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let b2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Rebroadcast: Economics of Urban Transit Networks",
                url: &Url::parse("https://chains.example.org/b2").unwrap(),
                author: None,
                published_at: Some(utc("2024-03-10T12:00:00Z")),
                summary: Some("Farebox recovery ratios and rail infrastructure costs."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let b3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "From the Vault: Economics of Urban Transit Networks",
                url: &Url::parse("https://chains.example.org/b3").unwrap(),
                author: None,
                published_at: Some(utc("2026-03-10T12:00:00Z")),
                summary: Some("Farebox recovery ratios and rail infrastructure costs."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        attach_audio(b2.id.clone(), "https://cdn.chains.example.org/b2-master.mp3".to_owned())
            .await;
        attach_audio(b3.id.clone(), "https://cdn.chains.example.org/b2-master.mp3".to_owned())
            .await;
        db.catalog()
            .log_consumption(&b1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        // Chain C: v1 consumed, v2 updated (unread), v3 exact rerun of v2 (same audio URL as v2,
        // no additional update cues vs v2) -> SurfaceUpdatedRebroadcast relative to consumed v1!
        let c1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Bioluminescence in Abyssal Trenches",
                url: &Url::parse("https://chains.example.org/c1").unwrap(),
                author: None,
                published_at: Some(utc("2022-05-10T12:00:00Z")),
                summary: Some("Luciferin chemistry in deep-ocean anglerfish and squid."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let c2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Bioluminescence in Abyssal Trenches (Updated)",
                url: &Url::parse("https://chains.example.org/c2").unwrap(),
                author: None,
                published_at: Some(utc("2024-05-10T12:00:00Z")),
                summary: Some("Luciferin chemistry in deep-ocean anglerfish and squid."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let c3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Encore: Bioluminescence in Abyssal Trenches",
                url: &Url::parse("https://chains.example.org/c3").unwrap(),
                author: None,
                published_at: Some(utc("2026-05-10T12:00:00Z")),
                summary: Some("Luciferin chemistry in deep-ocean anglerfish and squid."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        attach_audio(c2.id.clone(), "https://cdn.chains.example.org/c2-updated.mp3".to_owned())
            .await;
        attach_audio(c3.id.clone(), "https://cdn.chains.example.org/c2-updated.mp3".to_owned())
            .await;
        db.catalog()
            .log_consumption(&c1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        // Chain D: v1 unread, v2 unread, v3 consumed -> directional rule satisfies older v2.
        let _d1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Acoustic Engineering of Concert Halls",
                url: &Url::parse("https://chains.example.org/d1").unwrap(),
                author: None,
                published_at: Some(utc("2022-07-10T12:00:00Z")),
                summary: Some("Reverberation decay times and wooden diffuser geometry."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let d2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Encore: Acoustic Engineering of Concert Halls",
                url: &Url::parse("https://chains.example.org/d2").unwrap(),
                author: None,
                published_at: Some(utc("2024-07-10T12:00:00Z")),
                summary: Some("Reverberation decay times and wooden diffuser geometry."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let d3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Classic: Acoustic Engineering of Concert Halls",
                url: &Url::parse("https://chains.example.org/d3").unwrap(),
                author: None,
                published_at: Some(utc("2026-07-10T12:00:00Z")),
                summary: Some("Reverberation decay times and wooden diffuser geometry."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        db.catalog()
            .log_consumption(&d3.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        let report = scan_rebroadcasts(&db, RebroadcastScanOptions::default()).await.unwrap();
        let action_for = |id: &str| {
            report
                .matches
                .iter()
                .find(|m| m.rebroadcast.id == id)
                .unwrap_or_else(|| panic!("expected match for {id}"))
                .proposed_action
        };

        assert_eq!(
            report.matches.iter().find(|m| m.rebroadcast.id == a3.id).unwrap().root_original_id,
            a1.id
        );
        assert_eq!(action_for(&a3.id), ProposedRebroadcastAction::AutoDismiss);

        assert_eq!(
            report.matches.iter().find(|m| m.rebroadcast.id == b3.id).unwrap().original.id,
            b2.id
        );
        assert_eq!(action_for(&b3.id), ProposedRebroadcastAction::AutoDismiss);

        let c3_match = report.matches.iter().find(|m| m.rebroadcast.id == c3.id).unwrap();
        assert_eq!(c3_match.original.id, c2.id);
        assert!(!c3_match.has_updates);
        assert_eq!(c3_match.proposed_action, ProposedRebroadcastAction::SurfaceUpdatedRebroadcast);

        assert_eq!(action_for(&d2.id), ProposedRebroadcastAction::AutoDismiss);

        // Once the user also consumes updated c2, c3 becomes AutoDismiss (no newer updates after c2).
        db.catalog()
            .log_consumption(&c2.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let report_after = scan_rebroadcasts(&db, RebroadcastScanOptions::default()).await.unwrap();
        let c3_after = report_after.matches.iter().find(|m| m.rebroadcast.id == c3.id).unwrap();
        assert_eq!(c3_after.proposed_action, ProposedRebroadcastAction::AutoDismiss);
    }
}
