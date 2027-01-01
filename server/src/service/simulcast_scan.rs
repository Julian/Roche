use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use roche_core::{
    UtcDateTime,
    feeds::{resolve_and_validate_favicon_url, resolve_favicon_candidates},
    identity::canonicalize_url_match_key,
    math::strip_inline_math_delimiters,
    simulcast::{EntryLinkOrigin, FeedLinkOrigin, canonical_link_pair},
    simulcast_match::{
        DiscoveredFeedLink, EntryMatchCandidate, FeedMatchCandidate, FeedMatchReason,
        TIER1_MAX_CROSS_LINKS_PER_ENTRY, TIER1_MAX_DATE_DIFF_SECS, TIER2_EXTENDED_DATE_DIFF_SECS,
        discover_feed_links, extract_cross_link_urls, is_feed_pair_tier1_eligible,
        match_linked_feed_entries, validate_tier1_cross_link_pair,
    },
};
use serde::{Deserialize, Serialize};
use tokio::sync::Semaphore;

use crate::{
    db::{Db, DbError, DbResult, FeedType, ScanEntryRow, query_util::SQLITE_BIND_CHUNK},
    util::clock::now_utc,
};

/// Maximum concurrent post-poll incremental simulcast hooks across scheduled + foreground refreshes.
static POST_POLL_SIMULCAST_SEMAPHORE: Semaphore = Semaphore::const_new(2);

/// Skip incoming-referrer HTML scan on pure historical backfills (all newly inserted items older
/// than 30 days).
const INCOMING_REFERRER_MAX_AGE_SECS: i64 = 30 * 86_400;

/// Options controlling [`scan_simulcasts`].
#[derive(Debug, Default, Clone, Deserialize)]
pub struct SimulcastScanOptions {
    pub dry_run: bool,
    pub feed_id: Option<String>,
}

/// Discovered or suggested cross-feed simulcast pair returned in [`SimulcastScanReport`] and
/// `GET /api/v1/feed-links`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct FeedLinkSuggestionView {
    pub feed_a_id: String,
    pub feed_a_title: String,
    pub feed_a_type: FeedType,
    #[serde(default)]
    pub feed_a_thumbnail_url: Option<String>,
    #[serde(skip)]
    pub(crate) feed_a_url: String,
    #[serde(skip)]
    pub(crate) feed_a_site_url: Option<String>,
    #[serde(default)]
    pub feed_a_favicon_candidates: Vec<String>,
    pub feed_b_id: String,
    pub feed_b_title: String,
    pub feed_b_type: FeedType,
    #[serde(default)]
    pub feed_b_thumbnail_url: Option<String>,
    #[serde(skip)]
    pub(crate) feed_b_url: String,
    #[serde(skip)]
    pub(crate) feed_b_site_url: Option<String>,
    #[serde(default)]
    pub feed_b_favicon_candidates: Vec<String>,
    pub reason: FeedMatchReason,
    pub confidence: f64,
    pub observed_cross_links: u32,
}

/// Proposed or created cross-feed entry link returned in [`SimulcastScanReport`].
#[derive(Debug, Clone, PartialEq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct DiscoveredEntryLinkView {
    pub entry_a_id: String,
    pub entry_a_title: String,
    pub entry_a_feed_id: String,
    pub entry_a_feed_title: String,
    pub entry_a_duration: Option<i64>,
    pub entry_b_id: String,
    pub entry_b_title: String,
    pub entry_b_feed_id: String,
    pub entry_b_feed_title: String,
    pub entry_b_duration: Option<i64>,
    pub origin: EntryLinkOrigin,
    pub confidence: f64,
    pub reason: String,
}

/// Complete report returned by `POST /api/v1/simulcast/scan` and `roche simulcast scan`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct SimulcastScanReport {
    pub dry_run: bool,
    pub feeds_scanned: usize,
    pub feed_links_created: usize,
    pub entry_links_created: usize,
    pub proposed_feed_links: Vec<FeedLinkSuggestionView>,
    pub suggested_feed_links: Vec<FeedLinkSuggestionView>,
    pub proposed_entry_links: Vec<DiscoveredEntryLinkView>,
}

#[derive(Clone)]
struct HydratedScanEntry {
    candidate: EntryMatchCandidate,
    url: Option<String>,
    url_match_key: Option<String>,
    has_link_source: bool,
}

async fn spawn_cpu<F, R>(f: F) -> DbResult<R>
where
    F: FnOnce() -> R + Send + 'static,
    R: Send + 'static,
{
    tokio::task::spawn_blocking(f)
        .await
        .map_err(|err| DbError::Internal(format!("Simulcast matching task failed: {err}")))
}

pub(super) fn plain_title(raw: &str) -> String {
    strip_inline_math_delimiters(raw)
}

fn hydrate_scan_entry(
    row: ScanEntryRow,
    feed: &FeedMatchCandidate,
    force_has_link_source: Option<bool>,
) -> HydratedScanEntry {
    let effective_ts = row.published_at.unwrap_or(row.created_at);
    // Preserve `entries.url_match_key` verbatim WITHOUT falling back to `row.url`: shared-URL
    // podcast feeds intentionally set `url_match_key = NULL` (`skip_url_match_key = true`) to
    // prevent cross-episode homepage collisions.
    HydratedScanEntry {
        candidate: EntryMatchCandidate {
            id: row.id,
            kind: row.kind,
            title: row.title,
            summary: row.summary,
            published_at_secs: Some(effective_ts.timestamp_secs()),
            duration_secs: row.duration,
            feed_id: feed.id.clone(),
            feed_title: feed.title.clone(),
            feed_type: feed.source_type,
        },
        url: row.url,
        url_match_key: row.url_match_key,
        has_link_source: force_has_link_source.unwrap_or(row.has_link_source),
    }
}

/// Tracks active `'linked'` adjacency and per-entry feed memberships so Tier-2 1-to-1 assignment
/// never re-pairs an entry that ALREADY has an active linked sibling in the partner feed (while
/// still allowing 3-way Website+Podcast+YouTube groups across distinct feeds and allowing entries
/// with `'rejected'` edges to match their real partner).
#[derive(Default)]
struct ActiveLinkTracker {
    neighbors: HashMap<String, HashSet<String>>,
    entry_feeds: HashMap<String, HashSet<String>>,
}

impl ActiveLinkTracker {
    fn record_entry_feed(&mut self, entry_id: &str, feed_id: &str) {
        self.entry_feeds.entry(entry_id.to_owned()).or_default().insert(feed_id.to_owned());
    }

    fn record_active_link(&mut self, first_id: &str, second_id: &str) {
        self.neighbors.entry(first_id.to_owned()).or_default().insert(second_id.to_owned());
        self.neighbors.entry(second_id.to_owned()).or_default().insert(first_id.to_owned());
    }

    fn has_active_partner_in_feed(&self, entry_id: &str, partner_feed_id: &str) -> bool {
        let Some(adj) = self.neighbors.get(entry_id) else {
            return false;
        };
        adj.iter().any(|neighbor_id| {
            self.entry_feeds.get(neighbor_id).is_some_and(|feeds| feeds.contains(partner_feed_id))
        })
    }
}

fn compute_entry_ts_bounds(entries: &[HydratedScanEntry]) -> (i64, i64) {
    let fallback = now_utc().timestamp_secs();
    let min_sec =
        entries.iter().filter_map(|e| e.candidate.published_at_secs).min().unwrap_or(fallback);
    let max_sec =
        entries.iter().filter_map(|e| e.candidate.published_at_secs).max().unwrap_or(fallback);
    (min_sec, max_sec)
}

fn compute_padded_date_window(
    min_sec: i64,
    max_sec: i64,
    pad_secs: i64,
) -> (Option<UtcDateTime>, Option<UtcDateTime>) {
    let start =
        UtcDateTime::from_unix_millis(min_sec.saturating_sub(pad_secs).saturating_mul(1_000));
    let end = UtcDateTime::from_unix_millis(max_sec.saturating_add(pad_secs).saturating_mul(1_000));
    (start, end)
}

struct LoadedScanFeeds {
    candidates: Vec<FeedMatchCandidate>,
    thumbnails: HashMap<String, Option<String>>,
}

async fn load_feed_candidates_with_thumbs(db: &Db) -> DbResult<LoadedScanFeeds> {
    let rows = db.simulcast().list_scan_feeds().await?;
    let mut candidates = Vec::with_capacity(rows.len());
    let mut thumbnails = HashMap::with_capacity(rows.len());
    for r in rows {
        thumbnails.insert(r.id.clone(), r.thumbnail_url);
        candidates.push(FeedMatchCandidate {
            id: r.id,
            title: plain_title(&r.title),
            source_type: r.source_type,
            feed_url: r.feed_url,
            site_url: r.site_url,
        });
    }
    Ok(LoadedScanFeeds { candidates, thumbnails })
}

pub(super) async fn load_feed_candidates(db: &Db) -> DbResult<Vec<FeedMatchCandidate>> {
    Ok(load_feed_candidates_with_thumbs(db).await?.candidates)
}

pub(super) fn resolve_target_feed_id(
    feeds: &[FeedMatchCandidate],
    raw_ref: &str,
) -> DbResult<String> {
    let trimmed = raw_ref.trim();
    if trimmed.is_empty() {
        return Err(DbError::InvalidInput("Feed filter must be non-empty".to_owned()));
    }
    if let Some(exact_id) = feeds.iter().find(|f| f.id == trimmed) {
        return Ok(exact_id.id.clone());
    }
    let lowered = trimmed.to_lowercase();
    let title_matches: Vec<&FeedMatchCandidate> =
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

fn build_blocked_feed_url_keys(feeds: &[FeedMatchCandidate]) -> HashSet<String> {
    let mut blocked = HashSet::with_capacity(feeds.len() * 2);
    for feed in feeds {
        if let Some(k) = canonicalize_url_match_key(&feed.feed_url) {
            blocked.insert(k);
        }
        if let Some(ref site) = feed.site_url
            && let Some(k) = canonicalize_url_match_key(site)
        {
            blocked.insert(k);
        }
    }
    blocked
}

async fn load_existing_feed_links(
    db: &Db,
) -> DbResult<(HashSet<(String, String)>, HashSet<(String, String)>)> {
    db.simulcast().list_existing_feed_link_pairs().await
}

async fn load_existing_entry_link_pairs(
    db: &Db,
) -> DbResult<(HashSet<(String, String)>, HashSet<(String, String)>)> {
    db.simulcast().list_existing_entry_link_pairs().await
}

async fn load_existing_cross_feed_entry_link_counts(
    db: &Db,
) -> DbResult<HashMap<(String, String), usize>> {
    db.simulcast().count_existing_cross_feed_entry_links().await
}

fn to_feed_link_suggestion_view(
    link: &DiscoveredFeedLink,
    feed_by_id: &HashMap<String, &FeedMatchCandidate>,
    thumbnails: &HashMap<String, Option<String>>,
) -> Option<FeedLinkSuggestionView> {
    let first = feed_by_id.get(&link.feed_a_id)?;
    let second = feed_by_id.get(&link.feed_b_id)?;
    let first_raw_thumb = thumbnails.get(&first.id).and_then(Option::as_deref);
    let second_raw_thumb = thumbnails.get(&second.id).and_then(Option::as_deref);
    let first_thumbnail_url = first_raw_thumb.and_then(|raw| {
        resolve_and_validate_favicon_url(
            raw,
            first.site_url.as_deref().or(Some(first.feed_url.as_str())),
        )
    });
    let second_thumbnail_url = second_raw_thumb.and_then(|raw| {
        resolve_and_validate_favicon_url(
            raw,
            second.site_url.as_deref().or(Some(second.feed_url.as_str())),
        )
    });
    let first_favicon_candidates = resolve_favicon_candidates(
        first_thumbnail_url.as_deref(),
        first.site_url.as_deref(),
        Some(first.feed_url.as_str()),
        None,
        false,
        true,
    );
    let second_favicon_candidates = resolve_favicon_candidates(
        second_thumbnail_url.as_deref(),
        second.site_url.as_deref(),
        Some(second.feed_url.as_str()),
        None,
        false,
        true,
    );
    Some(FeedLinkSuggestionView {
        feed_a_id: first.id.clone(),
        feed_a_title: first.title.clone(),
        feed_a_type: first.source_type,
        feed_a_thumbnail_url: first_thumbnail_url,
        feed_a_url: first.feed_url.clone(),
        feed_a_site_url: first.site_url.clone(),
        feed_a_favicon_candidates: first_favicon_candidates,
        feed_b_id: second.id.clone(),
        feed_b_title: second.title.clone(),
        feed_b_type: second.source_type,
        feed_b_thumbnail_url: second_thumbnail_url,
        feed_b_url: second.feed_url.clone(),
        feed_b_site_url: second.site_url.clone(),
        feed_b_favicon_candidates: second_favicon_candidates,
        reason: link.reason,
        confidence: link.confidence,
        observed_cross_links: link.observed_cross_links,
    })
}

fn build_discovered_entry_link_view(
    first: &EntryMatchCandidate,
    second: &EntryMatchCandidate,
    origin: EntryLinkOrigin,
    confidence: f64,
    reason: String,
) -> Option<DiscoveredEntryLinkView> {
    let (min_id, _) = canonical_link_pair(&first.id, &second.id)?;
    let (ordered_first, ordered_second) =
        if first.id == min_id { (first, second) } else { (second, first) };
    Some(DiscoveredEntryLinkView {
        entry_a_id: ordered_first.id.clone(),
        entry_a_title: plain_title(&ordered_first.title),
        entry_a_feed_id: ordered_first.feed_id.clone(),
        entry_a_feed_title: ordered_first.feed_title.clone(),
        entry_a_duration: ordered_first.duration_secs,
        entry_b_id: ordered_second.id.clone(),
        entry_b_title: plain_title(&ordered_second.title),
        entry_b_feed_id: ordered_second.feed_id.clone(),
        entry_b_feed_title: ordered_second.feed_title.clone(),
        entry_b_duration: ordered_second.duration_secs,
        origin,
        confidence,
        reason,
    })
}

async fn load_scan_entries_for_feeds(
    db: &Db,
    feed_by_id: &HashMap<String, &FeedMatchCandidate>,
    restrict_feed_ids: Option<&[String]>,
    min_published: Option<UtcDateTime>,
    max_published: Option<UtcDateTime>,
) -> DbResult<Vec<HydratedScanEntry>> {
    let raw_rows = db
        .simulcast()
        .list_scan_entries_for_feeds(restrict_feed_ids, min_published, max_published)
        .await?;

    // Deduplicate per `(feed_id, entry_id)` so an entry attached to multiple subscribed feeds
    // (e.g. a Quanta podcast episode also present in Quanta's main RSS feed) participates in
    // Tier-2 matching for every feed it belongs to.
    let mut seen_feed_entry: HashSet<(String, String)> = HashSet::with_capacity(raw_rows.len());
    let mut out = Vec::with_capacity(raw_rows.len());
    for row in raw_rows {
        if !seen_feed_entry.insert((row.feed_id.clone(), row.id.clone())) {
            continue;
        }
        let Some(feed) = feed_by_id.get(&row.feed_id) else {
            continue;
        };
        out.push(hydrate_scan_entry(row, feed, None));
    }
    Ok(out)
}

async fn load_content_html_chunk(
    db: &Db,
    entry_ids: &[String],
) -> DbResult<HashMap<String, Option<String>>> {
    db.simulcast().load_scan_content_html_map(entry_ids).await
}

struct Tier1ScanOutput {
    observed_feed_cross_links: HashMap<(String, String), usize>,
    proposed_links: Vec<DiscoveredEntryLinkView>,
}

struct CrossLinkExtractInput {
    idx: usize,
    html: Option<String>,
    summary: Option<String>,
    self_url: Option<String>,
}

async fn extract_cross_link_urls_batch(
    entries: &[HydratedScanEntry],
    indices: &[usize],
    html_map: &HashMap<String, Option<String>>,
    blocked_exact_keys: &Arc<HashSet<String>>,
    required_key_filter: Option<HashSet<String>>,
) -> DbResult<Vec<(usize, Vec<String>)>> {
    let inputs: Vec<CrossLinkExtractInput> = indices
        .iter()
        .map(|&idx| {
            let entry = &entries[idx];
            CrossLinkExtractInput {
                idx,
                html: html_map.get(&entry.candidate.id).and_then(Clone::clone),
                summary: entry.candidate.summary.clone(),
                self_url: entry.url.clone(),
            }
        })
        .collect();
    let blocked = Arc::clone(blocked_exact_keys);
    spawn_cpu(move || {
        inputs
            .into_iter()
            .filter_map(|item| {
                let keys = extract_cross_link_urls(
                    item.html.as_deref(),
                    item.summary.as_deref(),
                    item.self_url.as_deref(),
                    &blocked,
                );
                if keys.is_empty() {
                    return None;
                }
                if let Some(ref filter) = required_key_filter
                    && !keys.iter().any(|k| filter.contains(k))
                {
                    return None;
                }
                Some((item.idx, keys))
            })
            .collect()
    })
    .await
}

/// Resolves extracted canonical URL keys into deduplicated cross-feed target entry indices,
/// returning an empty `Vec` if no targets match or if the source references more than
/// [`TIER1_MAX_CROSS_LINKS_PER_ENTRY`] distinct targets (roundup / newsletter linkdump guardrail).
fn collect_matched_targets_within_hub_cap(
    src: &EntryMatchCandidate,
    extracted_keys: &[String],
    target_entries: &[HydratedScanEntry],
    url_key_to_targets: &HashMap<String, Vec<usize>>,
) -> Vec<usize> {
    let mut matched_targets: Vec<usize> = Vec::new();
    let mut distinct_target_ids: HashSet<&str> = HashSet::new();
    let mut seen_feed_target: HashSet<(&str, &str)> = HashSet::new();
    for key in extracted_keys {
        if let Some(target_indices) = url_key_to_targets.get(key) {
            for &tgt_idx in target_indices {
                let tgt_cand = &target_entries[tgt_idx].candidate;
                if tgt_cand.id != src.id
                    && tgt_cand.feed_id != src.feed_id
                    && seen_feed_target.insert((tgt_cand.feed_id.as_str(), tgt_cand.id.as_str()))
                {
                    distinct_target_ids.insert(tgt_cand.id.as_str());
                    if distinct_target_ids.len() > TIER1_MAX_CROSS_LINKS_PER_ENTRY {
                        return Vec::new();
                    }
                    matched_targets.push(tgt_idx);
                }
            }
        }
    }

    matched_targets
}

async fn run_tier1_cross_link_scan(
    db: &Db,
    entries: &[HydratedScanEntry],
    url_key_to_entries: &HashMap<String, Vec<usize>>,
    blocked_exact_keys: &Arc<HashSet<String>>,
    existing_entry_pairs: &HashSet<(String, String)>,
    rejected_entry_pairs: &HashSet<(String, String)>,
    target_feed_id: Option<&str>,
) -> DbResult<Tier1ScanOutput> {
    let mut seen_sources: HashSet<&str> = HashSet::new();
    let source_indices: Vec<usize> = entries
        .iter()
        .enumerate()
        .filter_map(|(idx, e)| {
            (e.has_link_source && seen_sources.insert(e.candidate.id.as_str())).then_some(idx)
        })
        .collect();

    let mut observed_entry_pairs: HashSet<(String, String)> = HashSet::new();
    let mut observed_feed_cross_links: HashMap<(String, String), usize> = HashMap::new();
    let mut proposed_pairs: HashSet<(String, String)> = HashSet::new();
    let mut proposed_links: Vec<DiscoveredEntryLinkView> = Vec::new();

    for chunk in source_indices.chunks(SQLITE_BIND_CHUNK) {
        let chunk_ids: Vec<String> =
            chunk.iter().map(|&i| entries[i].candidate.id.clone()).collect();
        let html_map = load_content_html_chunk(db, &chunk_ids).await?;
        let extracted_batch =
            extract_cross_link_urls_batch(entries, chunk, &html_map, blocked_exact_keys, None)
                .await?;

        for (src_idx, extracted_keys) in extracted_batch {
            let src = &entries[src_idx];
            let matched_targets = collect_matched_targets_within_hub_cap(
                &src.candidate,
                &extracted_keys,
                entries,
                url_key_to_entries,
            );

            for tgt_idx in matched_targets {
                let tgt = &entries[tgt_idx];
                let Some(confidence) =
                    validate_tier1_cross_link_pair(&src.candidate, &tgt.candidate)
                else {
                    continue;
                };
                let Some(entry_pair) = canonical_link_pair(&src.candidate.id, &tgt.candidate.id)
                else {
                    continue;
                };
                // Never count explicitly rejected entry pairs toward `observed_feed_cross_links`.
                if !rejected_entry_pairs.contains(&entry_pair)
                    && observed_entry_pairs.insert(entry_pair.clone())
                    && let Some(feed_pair) =
                        canonical_link_pair(&src.candidate.feed_id, &tgt.candidate.feed_id)
                {
                    *observed_feed_cross_links.entry(feed_pair).or_insert(0) += 1;
                }
                if existing_entry_pairs.contains(&entry_pair) {
                    continue;
                }
                if let Some(tfid) = target_feed_id
                    && src.candidate.feed_id != tfid
                    && tgt.candidate.feed_id != tfid
                {
                    continue;
                }
                if proposed_pairs.insert(entry_pair)
                    && let Some(view) = build_discovered_entry_link_view(
                        &src.candidate,
                        &tgt.candidate,
                        EntryLinkOrigin::AutoUrl,
                        confidence,
                        "explicit_cross_link".to_owned(),
                    )
                {
                    proposed_links.push(view);
                }
            }
        }
    }

    Ok(Tier1ScanOutput { observed_feed_cross_links, proposed_links })
}

/// Runs a complete (or single-feed-scoped) simulcast discovery & matching scan across subscribed
/// feeds.
///
/// - When `opts.dry_run` is `true`, performs ZERO database writes while still previewing Tier-2
///   entry matches that would be created under the newly auto-discovered feed links.
/// - Never overrides existing `'linked'` or `'rejected'` rows in `feed_links` or `entry_links`.
#[expect(clippy::too_many_lines)]
pub async fn scan_simulcasts(db: &Db, opts: SimulcastScanOptions) -> DbResult<SimulcastScanReport> {
    let loaded = load_feed_candidates_with_thumbs(db).await?;
    let feeds = loaded.candidates;
    let feed_thumbnails = loaded.thumbnails;
    let target_feed_id = match opts.feed_id.as_deref() {
        Some(raw) => Some(resolve_target_feed_id(&feeds, raw)?),
        None => None,
    };
    let feed_by_id: HashMap<String, &FeedMatchCandidate> =
        feeds.iter().map(|f| (f.id.clone(), f)).collect();
    let blocked_exact_keys = Arc::new(build_blocked_feed_url_keys(&feeds));

    let (existing_feed_pairs, active_feed_links) = load_existing_feed_links(db).await?;
    let rejected_feed_pairs: HashSet<(String, String)> =
        existing_feed_pairs.difference(&active_feed_links).cloned().collect();
    let (existing_entry_pairs, active_entry_pairs) = load_existing_entry_link_pairs(db).await?;
    let rejected_entry_pairs: HashSet<(String, String)> =
        existing_entry_pairs.difference(&active_entry_pairs).cloned().collect();

    let entries = load_scan_entries_for_feeds(db, &feed_by_id, None, None, None).await?;
    let mut url_key_to_entries: HashMap<String, Vec<usize>> = HashMap::with_capacity(entries.len());
    let mut entries_by_feed: HashMap<String, Vec<EntryMatchCandidate>> = HashMap::new();
    let mut active_tracker = ActiveLinkTracker::default();
    for (idx, entry) in entries.iter().enumerate() {
        if let Some(ref key) = entry.url_match_key {
            url_key_to_entries.entry(key.clone()).or_default().push(idx);
        }
        active_tracker.record_entry_feed(&entry.candidate.id, &entry.candidate.feed_id);
        entries_by_feed
            .entry(entry.candidate.feed_id.clone())
            .or_default()
            .push(entry.candidate.clone());
    }
    for (first_id, second_id) in &active_entry_pairs {
        active_tracker.record_active_link(first_id, second_id);
    }

    // 1. Tier 1 explicit cross-link scan
    let tier1 = run_tier1_cross_link_scan(
        db,
        &entries,
        &url_key_to_entries,
        &blocked_exact_keys,
        &existing_entry_pairs,
        &rejected_entry_pairs,
        target_feed_id.as_deref(),
    )
    .await?;

    // Merge existing cross-feed entry_link counts with newly observed Tier-1 cross-links so
    // already-linked episodes still count toward `ObservedCrossLinks` feed discovery.
    let mut observed_cross_links = load_existing_cross_feed_entry_link_counts(db).await?;
    for (pair, count) in &tier1.observed_feed_cross_links {
        let entry = observed_cross_links.entry(pair.clone()).or_insert(0);
        *entry = (*entry).max(*count);
    }

    // 2. Feed-pair discovery
    let discovery = discover_feed_links(&feeds, &observed_cross_links, &existing_feed_pairs);
    let matches_target =
        |fa: &str, fb: &str| target_feed_id.as_deref().is_none_or(|tfid| fa == tfid || fb == tfid);

    let auto_feed_links: Vec<DiscoveredFeedLink> = discovery
        .auto_links
        .into_iter()
        .filter(|l| matches_target(&l.feed_a_id, &l.feed_b_id))
        .collect();
    let suggested_feed_links: Vec<FeedLinkSuggestionView> = discovery
        .suggestions
        .into_iter()
        .filter(|l| matches_target(&l.feed_a_id, &l.feed_b_id))
        .filter_map(|l| to_feed_link_suggestion_view(&l, &feed_by_id, &feed_thumbnails))
        .collect();
    let proposed_feed_links: Vec<FeedLinkSuggestionView> = auto_feed_links
        .iter()
        .filter_map(|l| to_feed_link_suggestion_view(l, &feed_by_id, &feed_thumbnails))
        .collect();

    let mut feed_links_created = 0usize;
    let mut effective_active_feed_links = active_feed_links;
    for link in &auto_feed_links {
        if opts.dry_run {
            effective_active_feed_links.insert((link.feed_a_id.clone(), link.feed_b_id.clone()));
        } else {
            match db
                .simulcast()
                .link_feeds(&link.feed_a_id, &link.feed_b_id, FeedLinkOrigin::Auto, None)
                .await
            {
                Ok(_) => {
                    feed_links_created += 1;
                    effective_active_feed_links
                        .insert((link.feed_a_id.clone(), link.feed_b_id.clone()));
                }
                Err(DbError::Conflict(_) | DbError::InvalidInput(_)) => {}
                Err(err) => return Err(err),
            }
        }
    }

    // 3. Tier 1 filtering + Tier 2 structured matching across all active (plus newly
    //    auto-discovered) feed pairs (offloaded to blocking pool).
    let mut blocked_entry_pairs = existing_entry_pairs;
    let mut proposed_entry_links: Vec<DiscoveredEntryLinkView> = Vec::new();
    for view in tier1.proposed_links {
        let Some(feed_pair) = canonical_link_pair(&view.entry_a_feed_id, &view.entry_b_feed_id)
        else {
            continue;
        };
        let (Some(&feed_a), Some(&feed_b)) =
            (feed_by_id.get(&view.entry_a_feed_id), feed_by_id.get(&view.entry_b_feed_id))
        else {
            continue;
        };
        let observed_count = observed_cross_links.get(&feed_pair).copied().unwrap_or(0);
        if is_feed_pair_tier1_eligible(
            feed_a,
            feed_b,
            effective_active_feed_links.contains(&feed_pair),
            rejected_feed_pairs.contains(&feed_pair),
            observed_count,
        ) {
            if let Some(entry_pair) = canonical_link_pair(&view.entry_a_id, &view.entry_b_id) {
                blocked_entry_pairs.insert(entry_pair);
            }
            active_tracker.record_active_link(&view.entry_a_id, &view.entry_b_id);
            proposed_entry_links.push(view);
        }
    }

    let mut sorted_active_pairs: Vec<(String, String)> =
        effective_active_feed_links.into_iter().filter(|(fa, fb)| matches_target(fa, fb)).collect();
    sorted_active_pairs.sort();

    let tier2_views = spawn_cpu(move || {
        let mut out = Vec::new();
        for (fa, fb) in sorted_active_pairs {
            let (Some(first_list), Some(second_list)) =
                (entries_by_feed.get(&fa), entries_by_feed.get(&fb))
            else {
                continue;
            };
            // Exclude entries that ALREADY have an active `'linked'` partner in the opposite feed
            // so recurring-title episodes stay strictly 1-to-1 across re-scans & Tier-1/Tier-2 passes.
            let unpaired_first: Vec<EntryMatchCandidate> = first_list
                .iter()
                .filter(|e| !active_tracker.has_active_partner_in_feed(&e.id, &fb))
                .cloned()
                .collect();
            let unpaired_second: Vec<EntryMatchCandidate> = second_list
                .iter()
                .filter(|e| !active_tracker.has_active_partner_in_feed(&e.id, &fa))
                .cloned()
                .collect();
            if unpaired_first.is_empty() || unpaired_second.is_empty() {
                continue;
            }

            let first_by_id: HashMap<&str, &EntryMatchCandidate> =
                unpaired_first.iter().map(|e| (e.id.as_str(), e)).collect();
            let second_by_id: HashMap<&str, &EntryMatchCandidate> =
                unpaired_second.iter().map(|e| (e.id.as_str(), e)).collect();

            let matches =
                match_linked_feed_entries(&unpaired_first, &unpaired_second, &blocked_entry_pairs);
            for m in matches {
                let pair = (m.entry_a_id.clone(), m.entry_b_id.clone());
                if !blocked_entry_pairs.insert(pair) {
                    continue;
                }
                active_tracker.record_active_link(&m.entry_a_id, &m.entry_b_id);
                let first_entry = first_by_id
                    .get(m.entry_a_id.as_str())
                    .or_else(|| second_by_id.get(m.entry_a_id.as_str()));
                let second_entry = second_by_id
                    .get(m.entry_b_id.as_str())
                    .or_else(|| first_by_id.get(m.entry_b_id.as_str()));
                if let (Some(&e1), Some(&e2)) = (first_entry, second_entry)
                    && let Some(view) =
                        build_discovered_entry_link_view(e1, e2, m.origin, m.confidence, m.reason)
                {
                    out.push(view);
                }
            }
        }
        out
    })
    .await?;
    proposed_entry_links.extend(tier2_views);

    proposed_entry_links.sort_by(|a, b| {
        b.confidence
            .total_cmp(&a.confidence)
            .then_with(|| a.entry_a_id.as_bytes().cmp(b.entry_a_id.as_bytes()))
            .then_with(|| a.entry_b_id.as_bytes().cmp(b.entry_b_id.as_bytes()))
    });

    // 4. Persist entry links unless dry_run
    let mut entry_links_created = 0usize;
    if !opts.dry_run {
        for link in &proposed_entry_links {
            match db
                .simulcast()
                .link_entries(
                    &link.entry_a_id,
                    &link.entry_b_id,
                    link.origin,
                    Some(link.confidence),
                )
                .await
            {
                Ok(_) => entry_links_created += 1,
                Err(DbError::Conflict(_) | DbError::InvalidInput(_)) => {}
                Err(err) => return Err(err),
            }
        }
    }

    let feeds_scanned = if target_feed_id.is_some() { 1 } else { feeds.len() };
    Ok(SimulcastScanReport {
        dry_run: opts.dry_run,
        feeds_scanned,
        feed_links_created,
        entry_links_created,
        proposed_feed_links,
        suggested_feed_links,
        proposed_entry_links,
    })
}

/// Fast, lightweight feed-link suggestion query for `GET /api/v1/feed-links` (no HTML scanning).
///
/// Surfaces both un-applied high-confidence `auto_links` and lower-confidence `suggestions`,
/// excluding all pairs already `'linked'` or `'rejected'`.
pub async fn list_feed_link_suggestions(db: &Db) -> DbResult<Vec<FeedLinkSuggestionView>> {
    let loaded = load_feed_candidates_with_thumbs(db).await?;
    let feeds = loaded.candidates;
    if feeds.len() < 2 {
        return Ok(Vec::new());
    }
    let feed_by_id: HashMap<String, &FeedMatchCandidate> =
        feeds.iter().map(|f| (f.id.clone(), f)).collect();
    let (existing_feed_pairs, _) = load_existing_feed_links(db).await?;
    let observed = load_existing_cross_feed_entry_link_counts(db).await?;

    let discovery = discover_feed_links(&feeds, &observed, &existing_feed_pairs);
    let mut out: Vec<FeedLinkSuggestionView> = discovery
        .auto_links
        .into_iter()
        .chain(discovery.suggestions)
        .filter_map(|link| to_feed_link_suggestion_view(&link, &feed_by_id, &loaded.thumbnails))
        .collect();
    out.sort_by(|a, b| {
        b.confidence
            .total_cmp(&a.confidence)
            .then_with(|| b.observed_cross_links.cmp(&a.observed_cross_links))
            .then_with(|| a.feed_a_id.as_bytes().cmp(b.feed_a_id.as_bytes()))
            .then_with(|| a.feed_b_id.as_bytes().cmp(b.feed_b_id.as_bytes()))
    });
    Ok(out)
}

/// Runs scoped Tier-2 matching immediately for a newly linked feed pair (`POST /api/v1/feed-links`)
/// and returns the number of new `entry_links` created.
pub async fn match_entries_for_feed_pair(
    db: &Db,
    first_feed_id: &str,
    second_feed_id: &str,
) -> DbResult<usize> {
    let Some((min_feed, max_feed)) = canonical_link_pair(first_feed_id, second_feed_id) else {
        return Ok(0);
    };
    let feeds = load_feed_candidates(db).await?;
    let feed_by_id: HashMap<String, &FeedMatchCandidate> =
        feeds.iter().map(|f| (f.id.clone(), f)).collect();
    let pair_ids = [min_feed.clone(), max_feed.clone()];
    let entries = load_scan_entries_for_feeds(db, &feed_by_id, Some(&pair_ids), None, None).await?;
    let (paired_first, paired_second) =
        db.simulcast().list_entry_ids_with_active_partner_in_feed(&min_feed, &max_feed).await?;

    let mut first_entries = Vec::new();
    let mut second_entries = Vec::new();
    for entry in entries {
        if entry.candidate.feed_id == min_feed && !paired_first.contains(&entry.candidate.id) {
            first_entries.push(entry.candidate);
        } else if entry.candidate.feed_id == max_feed
            && !paired_second.contains(&entry.candidate.id)
        {
            second_entries.push(entry.candidate);
        }
    }
    if first_entries.is_empty() || second_entries.is_empty() {
        return Ok(0);
    }

    let (existing_entry_pairs, _) = load_existing_entry_link_pairs(db).await?;
    let matches = spawn_cpu(move || {
        match_linked_feed_entries(&first_entries, &second_entries, &existing_entry_pairs)
    })
    .await?;

    let mut created = 0usize;
    for m in matches {
        match db
            .simulcast()
            .link_entries(&m.entry_a_id, &m.entry_b_id, m.origin, Some(m.confidence))
            .await
        {
            Ok(_) => created += 1,
            Err(DbError::Conflict(_) | DbError::InvalidInput(_)) => {}
            Err(err) => return Err(err),
        }
    }
    Ok(created)
}

/// Fast incremental post-poll hook executed whenever a feed poll inserts `>= 1` new entries.
///
/// Bounded by [`POST_POLL_SIMULCAST_SEMAPHORE`] so bulk refreshes never storm SQLite or CPU.
///
/// 1. Runs bidirectional Tier-1 cross-link matching for the newly inserted entries.
/// 2. Persists any newly qualified automatic `feed_links` involving `feed_id` (respecting `'rejected'`).
/// 3. Runs Tier-2 structured matching for the newly inserted entries against every active `'linked'`
///    partner feed within the publish-date window (excluding entries already actively paired).
///
/// Non-fatal: logs warnings on unexpected DB errors so feed polling never fails.
pub async fn auto_link_after_feed_poll(db: &Db, feed_id: &str, inserted_entry_ids: &[String]) {
    if inserted_entry_ids.is_empty() {
        return;
    }
    let Ok(_permit) = POST_POLL_SIMULCAST_SEMAPHORE.acquire().await else {
        return;
    };
    if let Err(err) = auto_link_after_feed_poll_inner(db, feed_id, inserted_entry_ids).await {
        tracing::warn!(
            feed_id,
            inserted_count = inserted_entry_ids.len(),
            error = %err,
            "Incremental post-poll simulcast auto-linking failed"
        );
    }
}

struct Tier1LinkCandidate {
    src_id: String,
    tgt_id: String,
    src_feed_id: String,
    tgt_feed_id: String,
    confidence: f64,
}

/// Validates, canonicalizes, and deduplicates incremental Tier-1 cross-link candidates while
/// tallying per-feed-pair observed cross-link counts.
struct Tier1CandidateCollector<'a> {
    existing_entry_pairs: &'a HashSet<(String, String)>,
    seen_candidate_pairs: HashSet<(String, String)>,
    observed_cross_links: HashMap<(String, String), usize>,
    candidates: Vec<Tier1LinkCandidate>,
}

impl<'a> Tier1CandidateCollector<'a> {
    fn new(
        existing_entry_pairs: &'a HashSet<(String, String)>,
        observed_cross_links: HashMap<(String, String), usize>,
    ) -> Self {
        Self {
            existing_entry_pairs,
            seen_candidate_pairs: HashSet::new(),
            observed_cross_links,
            candidates: Vec::new(),
        }
    }

    fn record_if_valid(&mut self, src: &EntryMatchCandidate, tgt: &EntryMatchCandidate) {
        if let Some(confidence) = validate_tier1_cross_link_pair(src, tgt)
            && let Some(ep) = canonical_link_pair(&src.id, &tgt.id)
            && !self.existing_entry_pairs.contains(&ep)
            && self.seen_candidate_pairs.insert(ep)
        {
            if let Some(fp) = canonical_link_pair(&src.feed_id, &tgt.feed_id) {
                *self.observed_cross_links.entry(fp).or_insert(0) += 1;
            }
            self.candidates.push(Tier1LinkCandidate {
                src_id: src.id.clone(),
                tgt_id: tgt.id.clone(),
                src_feed_id: src.feed_id.clone(),
                tgt_feed_id: tgt.feed_id.clone(),
                confidence,
            });
        }
    }
}

async fn auto_link_after_feed_poll_inner(
    db: &Db,
    feed_id: &str,
    inserted_entry_ids: &[String],
) -> DbResult<()> {
    let feeds = load_feed_candidates(db).await?;
    let feed_by_id: HashMap<String, &FeedMatchCandidate> =
        feeds.iter().map(|f| (f.id.clone(), f)).collect();
    let Some(&polled_feed) = feed_by_id.get(feed_id) else {
        return Ok(());
    };
    let blocked_exact_keys = Arc::new(build_blocked_feed_url_keys(&feeds));
    let (existing_feed_pairs, mut active_feed_links) = load_existing_feed_links(db).await?;
    let rejected_feed_pairs: HashSet<(String, String)> =
        existing_feed_pairs.difference(&active_feed_links).cloned().collect();
    let (mut existing_entry_pairs, _) = load_existing_entry_link_pairs(db).await?;
    let initial_observed = load_existing_cross_feed_entry_link_counts(db).await?;

    // Load metadata for the newly inserted entries only.
    let new_entries = load_entries_by_ids(db, inserted_entry_ids, feed_id, polled_feed).await?;
    if new_entries.is_empty() {
        return Ok(());
    }

    // 1. Collect validated Tier-1 candidates (outgoing + incoming) before checking feed eligibility.
    let (observed_cross_links, tier1_candidates) = {
        let mut collector = Tier1CandidateCollector::new(&existing_entry_pairs, initial_observed);
        collect_outgoing_tier1_links(
            db,
            &new_entries,
            feed_id,
            &feed_by_id,
            &blocked_exact_keys,
            &mut collector,
        )
        .await?;
        collect_recent_referrers_to_new_entries(
            db,
            &new_entries,
            polled_feed,
            &feed_by_id,
            &blocked_exact_keys,
            &mut collector,
        )
        .await?;
        (collector.observed_cross_links, collector.candidates)
    };

    // 2. Discover & persist any newly qualified auto `feed_links` involving `feed_id`.
    let discovery = discover_feed_links(&feeds, &observed_cross_links, &existing_feed_pairs);
    for link in discovery.auto_links {
        if link.feed_a_id != feed_id && link.feed_b_id != feed_id {
            continue;
        }
        if db
            .simulcast()
            .link_feeds(&link.feed_a_id, &link.feed_b_id, FeedLinkOrigin::Auto, None)
            .await
            .is_ok()
        {
            active_feed_links.insert((link.feed_a_id, link.feed_b_id));
        }
    }

    // 2b. Commit eligible Tier-1 entry links (respecting rejected feed pairs & corroboration).
    for cand in tier1_candidates {
        let Some(fp) = canonical_link_pair(&cand.src_feed_id, &cand.tgt_feed_id) else {
            continue;
        };
        let (Some(&fa), Some(&fb)) =
            (feed_by_id.get(&cand.src_feed_id), feed_by_id.get(&cand.tgt_feed_id))
        else {
            continue;
        };
        let obs = observed_cross_links.get(&fp).copied().unwrap_or(0);
        if is_feed_pair_tier1_eligible(
            fa,
            fb,
            active_feed_links.contains(&fp),
            rejected_feed_pairs.contains(&fp),
            obs,
        ) && db
            .simulcast()
            .link_entries(
                &cand.src_id,
                &cand.tgt_id,
                EntryLinkOrigin::AutoUrl,
                Some(cand.confidence),
            )
            .await
            .is_ok()
            && let Some(ep) = canonical_link_pair(&cand.src_id, &cand.tgt_id)
        {
            existing_entry_pairs.insert(ep);
        }
    }

    // 3. Tier-2 structured matching against every active linked partner feed within publish window.
    match_polled_entries_tier2(
        db,
        feed_id,
        new_entries,
        active_feed_links,
        &feed_by_id,
        &mut existing_entry_pairs,
    )
    .await
}

async fn collect_outgoing_tier1_links(
    db: &Db,
    new_entries: &[HydratedScanEntry],
    feed_id: &str,
    feed_by_id: &HashMap<String, &FeedMatchCandidate>,
    blocked_exact_keys: &Arc<HashSet<String>>,
    collector: &mut Tier1CandidateCollector<'_>,
) -> DbResult<()> {
    let new_ids: Vec<String> = new_entries.iter().map(|e| e.candidate.id.clone()).collect();
    let html_map = load_content_html_chunk(db, &new_ids).await?;
    let all_new_indices: Vec<usize> = (0..new_entries.len()).collect();
    let per_entry_keys = extract_cross_link_urls_batch(
        new_entries,
        &all_new_indices,
        &html_map,
        blocked_exact_keys,
        None,
    )
    .await?;

    let mut all_extracted_keys: HashSet<String> = HashSet::new();
    for (_, keys) in &per_entry_keys {
        for k in keys {
            all_extracted_keys.insert(k.clone());
        }
    }
    if all_extracted_keys.is_empty() {
        return Ok(());
    }

    let key_list: Vec<String> = all_extracted_keys.into_iter().collect();
    let target_rows = load_entries_by_url_match_keys(db, &key_list, feed_id, feed_by_id).await?;
    let mut by_key: HashMap<String, Vec<usize>> = HashMap::new();
    for (idx, tgt) in target_rows.iter().enumerate() {
        if let Some(ref k) = tgt.url_match_key {
            by_key.entry(k.clone()).or_default().push(idx);
        }
    }

    for (src_idx, keys) in per_entry_keys {
        let src = &new_entries[src_idx];
        let matched =
            collect_matched_targets_within_hub_cap(&src.candidate, &keys, &target_rows, &by_key);
        for tidx in matched {
            collector.record_if_valid(&src.candidate, &target_rows[tidx].candidate);
        }
    }
    Ok(())
}

async fn match_polled_entries_tier2(
    db: &Db,
    feed_id: &str,
    new_entries: Vec<HydratedScanEntry>,
    active_feed_links: HashSet<(String, String)>,
    feed_by_id: &HashMap<String, &FeedMatchCandidate>,
    existing_entry_pairs: &mut HashSet<(String, String)>,
) -> DbResult<()> {
    let mut partner_ids: Vec<String> = active_feed_links
        .into_iter()
        .filter_map(|(fa, fb)| {
            if fa == feed_id {
                Some(fb)
            } else if fb == feed_id {
                Some(fa)
            } else {
                None
            }
        })
        .collect();
    if partner_ids.is_empty() {
        return Ok(());
    }
    partner_ids.sort();

    let (min_sec, max_sec) = compute_entry_ts_bounds(&new_entries);
    let (window_start, window_end) =
        compute_padded_date_window(min_sec, max_sec, TIER2_EXTENDED_DATE_DIFF_SECS);

    let partner_entries =
        load_scan_entries_for_feeds(db, feed_by_id, Some(&partner_ids), window_start, window_end)
            .await?;
    if partner_entries.is_empty() {
        return Ok(());
    }

    let new_candidates: Vec<EntryMatchCandidate> =
        new_entries.into_iter().map(|e| e.candidate).collect();
    let mut partner_by_feed: HashMap<String, Vec<EntryMatchCandidate>> = HashMap::new();
    for entry in partner_entries {
        partner_by_feed.entry(entry.candidate.feed_id.clone()).or_default().push(entry.candidate);
    }

    for partner_id in partner_ids {
        let Some(p_entries) = partner_by_feed.get(&partner_id) else {
            continue;
        };
        // Query DB for entries ALREADY actively paired between `feed_id` and `partner_id` (even if
        // their existing partner lies outside the date window!).
        let (paired_polled, paired_partner) =
            db.simulcast().list_entry_ids_with_active_partner_in_feed(feed_id, &partner_id).await?;
        let unpaired_new: Vec<EntryMatchCandidate> =
            new_candidates.iter().filter(|e| !paired_polled.contains(&e.id)).cloned().collect();
        let unpaired_partner: Vec<EntryMatchCandidate> =
            p_entries.iter().filter(|e| !paired_partner.contains(&e.id)).cloned().collect();
        if unpaired_new.is_empty() || unpaired_partner.is_empty() {
            continue;
        }

        let blocked_for_pair = existing_entry_pairs.clone();
        let matches = spawn_cpu(move || {
            match_linked_feed_entries(&unpaired_new, &unpaired_partner, &blocked_for_pair)
        })
        .await?;

        for m in matches {
            if db
                .simulcast()
                .link_entries(&m.entry_a_id, &m.entry_b_id, m.origin, Some(m.confidence))
                .await
                .is_ok()
                && let Some(ep) = canonical_link_pair(&m.entry_a_id, &m.entry_b_id)
            {
                existing_entry_pairs.insert(ep);
            }
        }
    }

    Ok(())
}

async fn load_entries_by_ids(
    db: &Db,
    entry_ids: &[String],
    feed_id: &str,
    feed: &FeedMatchCandidate,
) -> DbResult<Vec<HydratedScanEntry>> {
    let rows = db.simulcast().list_scan_entries_by_ids(entry_ids, feed_id).await?;
    Ok(rows.into_iter().map(|row| hydrate_scan_entry(row, feed, Some(true))).collect())
}

async fn load_entries_by_url_match_keys(
    db: &Db,
    keys: &[String],
    exclude_feed_id: &str,
    feed_by_id: &HashMap<String, &FeedMatchCandidate>,
) -> DbResult<Vec<HydratedScanEntry>> {
    let rows = db.simulcast().list_scan_entries_by_url_match_keys(keys, exclude_feed_id).await?;
    let mut seen: HashSet<(String, String)> = HashSet::new();
    let mut out = Vec::with_capacity(rows.len());
    for row in rows {
        if !seen.insert((row.feed_id.clone(), row.id.clone())) {
            continue;
        }
        let Some(feed) = feed_by_id.get(&row.feed_id) else {
            continue;
        };
        out.push(hydrate_scan_entry(row, feed, Some(false)));
    }
    Ok(out)
}

fn compute_clamped_incoming_window(
    new_entries: &[HydratedScanEntry],
) -> Option<(UtcDateTime, UtcDateTime)> {
    let now_secs = now_utc().timestamp_secs();
    let (min_sec, max_sec) = compute_entry_ts_bounds(new_entries);
    // Skip incoming referrer HTML scan on pure historical backfills (>30 days old).
    if max_sec < now_secs.saturating_sub(INCOMING_REFERRER_MAX_AGE_SECS) {
        return None;
    }
    // Clamp window to `now ± 21d` intersected with the newly inserted entries' padded span so
    // backfills never scan arbitrary historical HTML.
    let clamped_min = min_sec
        .saturating_sub(TIER1_MAX_DATE_DIFF_SECS)
        .max(now_secs.saturating_sub(TIER1_MAX_DATE_DIFF_SECS));
    let clamped_max = max_sec
        .saturating_add(TIER1_MAX_DATE_DIFF_SECS)
        .min(now_secs.saturating_add(TIER1_MAX_DATE_DIFF_SECS));
    let win_start = UtcDateTime::from_unix_millis(clamped_min.saturating_mul(1_000))?;
    let win_end = UtcDateTime::from_unix_millis(clamped_max.saturating_mul(1_000))?;
    Some((win_start, win_end))
}

async fn collect_recent_referrers_to_new_entries(
    db: &Db,
    new_entries: &[HydratedScanEntry],
    polled_feed: &FeedMatchCandidate,
    feed_by_id: &HashMap<String, &FeedMatchCandidate>,
    blocked_exact_keys: &Arc<HashSet<String>>,
    collector: &mut Tier1CandidateCollector<'_>,
) -> DbResult<()> {
    let mut new_by_key: HashMap<String, usize> = HashMap::new();
    for (idx, entry) in new_entries.iter().enumerate() {
        if let Some(ref key) = entry.url_match_key {
            new_by_key.insert(key.clone(), idx);
        }
    }
    if new_by_key.is_empty() {
        return Ok(());
    }

    let Some((win_start, win_end)) = compute_clamped_incoming_window(new_entries) else {
        return Ok(());
    };

    // Bounded window scan of recent cross-type entries in other feeds containing any HTTP link.
    let recent_rows = db
        .simulcast()
        .list_recent_link_source_entries(
            &polled_feed.id,
            polled_feed.source_type,
            win_start,
            win_end,
            500,
        )
        .await?;
    if recent_rows.is_empty() {
        return Ok(());
    }

    let mut seen_src: HashSet<(String, String)> = HashSet::new();
    let mut recent_entries = Vec::with_capacity(recent_rows.len());
    let mut distinct_src_ids: Vec<String> = Vec::new();
    let mut seen_src_ids: HashSet<String> = HashSet::new();
    for row in recent_rows {
        if !seen_src.insert((row.feed_id.clone(), row.id.clone())) {
            continue;
        }
        let Some(feed) = feed_by_id.get(&row.feed_id) else {
            continue;
        };
        if seen_src_ids.insert(row.id.clone()) {
            distinct_src_ids.push(row.id.clone());
        }
        recent_entries.push(hydrate_scan_entry(row, feed, Some(true)));
    }

    let html_map = load_content_html_chunk(db, &distinct_src_ids).await?;

    // Single-pass O(H) URL extraction offloaded to blocking pool — returns ONLY referrers whose
    // extracted canonical keys intersect `new_by_key`, eliminating O(R*N*H) and N+1 DB queries!
    let target_key_set: HashSet<String> = new_by_key.keys().cloned().collect();
    let recent_indices: Vec<usize> = (0..recent_entries.len()).collect();
    let matching_referrers = extract_cross_link_urls_batch(
        &recent_entries,
        &recent_indices,
        &html_map,
        blocked_exact_keys,
        Some(target_key_set),
    )
    .await?;

    for (src_idx, keys) in matching_referrers {
        let src = &recent_entries[src_idx];
        // Check total distinct cross-feed targets referenced by `src` so hub posts obey >3 veto.
        let all_targets =
            load_entries_by_url_match_keys(db, &keys, &src.candidate.feed_id, feed_by_id).await?;
        let distinct_targets: HashSet<&str> = all_targets
            .iter()
            .filter(|t| t.candidate.id != src.candidate.id)
            .map(|t| t.candidate.id.as_str())
            .collect();
        if distinct_targets.len() > TIER1_MAX_CROSS_LINKS_PER_ENTRY {
            continue;
        }
        for key in &keys {
            if let Some(&new_idx) = new_by_key.get(key) {
                collector.record_if_valid(&src.candidate, &new_entries[new_idx].candidate);
            }
        }
    }

    Ok(())
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use url::Url;

    use super::*;
    use crate::db::{ContentType, CreateFeedParams, NewItem};

    #[tokio::test]
    async fn full_scan_dry_run_apply_idempotency_rejection_respect_and_post_poll() {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        // 1. Seed `aboutlogic` Podcast (site_url = youtube.com/@aboutlogic) + YouTube
        let al_pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/aboutlogic.xml").unwrap(),
                CreateFeedParams {
                    title: Some("aboutlogic"),
                    site_url: Some("https://www.youtube.com/@aboutlogic"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let al_yt_feed = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("aboutlogic"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        let al_pod_ep = db
            .items()
            .create(&NewItem {
                feed_id: Some(&al_pod_feed.id),
                title: "al#27 | What Is Intuitionistic Logic?",
                url: &Url::parse("https://aboutlogic.org/ep27").unwrap(),
                author: None,
                published_at: None,
                summary: Some("Logic episode"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let al_yt_vid = db
            .items()
            .create(&NewItem {
                feed_id: Some(&al_yt_feed.id),
                title: "What Is Intuitionistic Logic? | aboutlogic #27",
                url: &Url::parse("https://www.youtube.com/watch?v=9bZkp7q19f0").unwrap(),
                author: None,
                published_at: None,
                summary: Some("Logic video"),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // 2. Seed Sean Carroll's Mindscape + Sean Carroll YT linked via 2 Tier-1 cross-links
        let sc_pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://feeds.simplecast.com/sean").unwrap(),
                CreateFeedParams {
                    title: Some("Sean Carroll's Mindscape"),
                    site_url: Some("https://www.preposterousuniverse.com/podcast/"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let sc_yt_feed = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC2234567890123456789012",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Sean Carroll"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let sc_pod_1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&sc_pod_feed.id),
                title: "375 | Quantum Foundations",
                url: &Url::parse("https://preposterousuniverse.com/podcast/375").unwrap(),
                author: None,
                published_at: None,
                summary: Some("Watch on YouTube: https://youtu.be/dQw4w9WgXcQ"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let sc_yt_1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&sc_yt_feed.id),
                title: "Quantum Foundations | Mindscape 375",
                url: &Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let sc_pod_2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&sc_pod_feed.id),
                title: "376 | Slavoj Žižek on Reality",
                url: &Url::parse("https://preposterousuniverse.com/podcast/376").unwrap(),
                author: None,
                published_at: None,
                summary: Some("Video: https://www.youtube.com/watch?v=M7lc1UVf-VE"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let sc_yt_2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&sc_yt_feed.id),
                title: "Slavoj Zizek on Reality | Mindscape 376",
                url: &Url::parse("https://www.youtube.com/watch?v=M7lc1UVf-VE").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // 3. Dry-run scan: previews 2 auto feed links + 3 entry links WITHOUT modifying DB!
        let dry = scan_simulcasts(&db, SimulcastScanOptions { dry_run: true, feed_id: None })
            .await
            .unwrap();
        assert!(dry.dry_run);
        assert_eq!(dry.feeds_scanned, 4);
        assert_eq!(dry.feed_links_created, 0);
        assert_eq!(dry.entry_links_created, 0);
        assert_eq!(dry.proposed_feed_links.len(), 2);
        assert_eq!(dry.proposed_entry_links.len(), 3);
        assert_eq!(db.simulcast().list_feed_links().await.unwrap(), Vec::new());
        assert!(db.simulcast().list_linked_entries(&al_pod_ep.id).await.unwrap().is_empty());

        // 4. Apply scan: creates both feed links & all 3 entry links!
        let applied = scan_simulcasts(&db, SimulcastScanOptions { dry_run: false, feed_id: None })
            .await
            .unwrap();
        assert!(!applied.dry_run);
        assert_eq!(applied.feed_links_created, 2);
        assert_eq!(applied.entry_links_created, 3);
        assert_eq!(db.simulcast().list_feed_links().await.unwrap().len(), 2);
        assert_eq!(db.simulcast().list_linked_entries(&al_pod_ep.id).await.unwrap().len(), 1);
        assert_eq!(db.simulcast().list_linked_entries(&sc_pod_1.id).await.unwrap().len(), 1);
        assert_eq!(db.simulcast().list_linked_entries(&sc_pod_2.id).await.unwrap().len(), 1);

        // 5. Idempotency: second scan creates 0 new links!
        let second = scan_simulcasts(&db, SimulcastScanOptions { dry_run: false, feed_id: None })
            .await
            .unwrap();
        assert_eq!(second.feed_links_created, 0);
        assert_eq!(second.entry_links_created, 0);
        assert_eq!(second.proposed_feed_links.len(), 0);
        assert_eq!(second.proposed_entry_links.len(), 0);

        // 6. Rejected edges MUST NEVER be re-linked by scan!
        db.simulcast().unlink_entry_pair(&al_pod_ep.id, &al_yt_vid.id).await.unwrap();
        db.simulcast().unlink_feeds(&sc_pod_feed.id, &sc_yt_feed.id).await.unwrap();
        let after_reject =
            scan_simulcasts(&db, SimulcastScanOptions { dry_run: false, feed_id: None })
                .await
                .unwrap();
        assert_eq!(after_reject.feed_links_created, 0);
        assert_eq!(after_reject.entry_links_created, 0);
        assert!(db.simulcast().list_linked_entries(&al_pod_ep.id).await.unwrap().is_empty());
        assert_eq!(db.simulcast().list_feed_links().await.unwrap().len(), 1);

        // 7. Incremental post-poll hook links a newly polled episode automatically!
        let al_pod_28 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&al_pod_feed.id),
                title: "al#28 | Modal Logic Primer",
                url: &Url::parse("https://aboutlogic.org/ep28").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let al_yt_28 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&al_yt_feed.id),
                title: "Modal Logic Primer | aboutlogic #28",
                url: &Url::parse("https://www.youtube.com/watch?v=jNQXAC9IVRw").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        auto_link_after_feed_poll(&db, &al_yt_feed.id, std::slice::from_ref(&al_yt_28.id)).await;
        let linked_28 = db.simulcast().list_linked_entries(&al_pod_28.id).await.unwrap();
        assert_eq!(linked_28.len(), 1);
        assert_eq!(linked_28[0].entry_id, al_yt_28.id);

        // 8. Incoming Tier-1 post-poll hook respects rejected feed pairs first, then links
        //    automatically once the feed pair is active (Podcast published first with YouTube URL,
        //    YouTube video arrives in a later poll)!
        let _sc_pod_3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&sc_pod_feed.id),
                title: "377 | Cosmology Special",
                url: &Url::parse("https://preposterousuniverse.com/podcast/377").unwrap(),
                author: None,
                published_at: None,
                summary: Some("Watch full talk at https://www.youtube.com/watch?v=aqz-KE-bpKQ"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let sc_yt_3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&sc_yt_feed.id),
                title: "Cosmology Special | Mindscape 377",
                url: &Url::parse("https://www.youtube.com/watch?v=aqz-KE-bpKQ").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        // While `sc_pod_feed <-> sc_yt_feed` is `'rejected'`, auto post-poll must NOT link `sc_yt_3`.
        auto_link_after_feed_poll(&db, &sc_yt_feed.id, std::slice::from_ref(&sc_yt_3.id)).await;
        assert_eq!(db.simulcast().list_linked_entries(&sc_yt_3.id).await.unwrap().len(), 0);

        // Once the feed link is restored, incoming Tier-1 post-poll links `sc_yt_3` automatically!
        db.simulcast()
            .link_feeds(&sc_pod_feed.id, &sc_yt_feed.id, FeedLinkOrigin::Manual, None)
            .await
            .unwrap();
        auto_link_after_feed_poll(&db, &sc_yt_feed.id, std::slice::from_ref(&sc_yt_3.id)).await;
        assert_eq!(db.simulcast().list_linked_entries(&sc_yt_3.id).await.unwrap().len(), 1);
        // Existing `sc_yt_1` and `sc_yt_2` remain linked too.
        assert_eq!(db.simulcast().list_linked_entries(&sc_yt_1.id).await.unwrap().len(), 1);
        assert_eq!(db.simulcast().list_linked_entries(&sc_yt_2.id).await.unwrap().len(), 1);
    }

    #[tokio::test]
    async fn b2_one_to_one_recurring_titles_tier1_tier2_post_poll_and_rejected_edges() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let day7 = now + jiff::SignedDuration::from_hours(7 * 24);
        let day14 = now + jiff::SignedDuration::from_hours(14 * 24);

        let pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://qa.example.com/pod.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Weekly QA Show"),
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
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC4444444444444444444444",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Weekly QA Show"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        // Day 0 & Day 7 recurring identical title `"Weekly Q&A Discussion"`
        let p1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Weekly Q&A Discussion",
                url: &Url::parse("https://qa.example.com/p1").unwrap(),
                author: None,
                published_at: Some(now),
                summary: Some("Watch at https://www.youtube.com/watch?v=11111111111"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let y1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Weekly Q&A Discussion",
                url: &Url::parse("https://www.youtube.com/watch?v=11111111111").unwrap(),
                author: None,
                published_at: Some(now),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let p2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Weekly Q&A Discussion",
                url: &Url::parse("https://qa.example.com/p2").unwrap(),
                author: None,
                published_at: Some(day7),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let y2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Weekly Q&A Discussion",
                url: &Url::parse("https://www.youtube.com/watch?v=22222222222").unwrap(),
                author: None,
                published_at: Some(day7),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // Scan 1: Tier 1 links (p1, y1), Tier 2 links ONLY (p2, y2) — NOT cross-linking p1<->y2!
        let scan1 = scan_simulcasts(&db, SimulcastScanOptions { dry_run: false, feed_id: None })
            .await
            .unwrap();
        assert_eq!(scan1.entry_links_created, 2);
        let p1_links = db.simulcast().list_linked_entries(&p1.id).await.unwrap();
        assert_eq!(p1_links.len(), 1);
        assert_eq!(p1_links[0].entry_id, y1.id);
        let p2_links = db.simulcast().list_linked_entries(&p2.id).await.unwrap();
        assert_eq!(p2_links.len(), 1);
        assert_eq!(p2_links[0].entry_id, y2.id);

        // Scan 2: strictly idempotent (0 proposed, 0 created — MUST NOT cross-link p1<->y2 or p2<->y1!)
        let scan2 = scan_simulcasts(&db, SimulcastScanOptions { dry_run: false, feed_id: None })
            .await
            .unwrap();
        assert_eq!(scan2.proposed_entry_links.len(), 0);
        assert_eq!(scan2.entry_links_created, 0);

        // Incremental post-poll: Y3 arrives on Day 14 BEFORE P3 -> MUST NOT steal already-paired P2!
        let y3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Weekly Q&A Discussion",
                url: &Url::parse("https://www.youtube.com/watch?v=33333333333").unwrap(),
                author: None,
                published_at: Some(day14),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        auto_link_after_feed_poll(&db, &yt_feed.id, std::slice::from_ref(&y3.id)).await;
        assert_eq!(db.simulcast().list_linked_entries(&y3.id).await.unwrap().len(), 0);
        assert_eq!(db.simulcast().list_linked_entries(&p2.id).await.unwrap().len(), 1);

        // Once P3 arrives on Day 14, P3 pairs cleanly with Y3!
        let p3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Weekly Q&A Discussion",
                url: &Url::parse("https://qa.example.com/p3").unwrap(),
                author: None,
                published_at: Some(day14),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        auto_link_after_feed_poll(&db, &pod_feed.id, std::slice::from_ref(&p3.id)).await;
        let p3_links = db.simulcast().list_linked_entries(&p3.id).await.unwrap();
        assert_eq!(p3_links.len(), 1);
        assert_eq!(p3_links[0].entry_id, y3.id);

        // Rejected false edge `(p4, y_wrong)` MUST NOT prevent `p4` from matching real partner `y_real`!
        let p4 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Deep Dive Into Type Systems",
                url: &Url::parse("https://qa.example.com/p4").unwrap(),
                author: None,
                published_at: Some(day14),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let y_wrong = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Unrelated Bonus Video",
                url: &Url::parse("https://www.youtube.com/watch?v=44444444444").unwrap(),
                author: None,
                published_at: Some(day14),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let y_real = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Deep Dive Into Type Systems",
                url: &Url::parse("https://www.youtube.com/watch?v=55555555555").unwrap(),
                author: None,
                published_at: Some(day14),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        db.simulcast().unlink_entry_pair(&p4.id, &y_wrong.id).await.unwrap();
        let scan3 = scan_simulcasts(&db, SimulcastScanOptions { dry_run: false, feed_id: None })
            .await
            .unwrap();
        assert_eq!(scan3.entry_links_created, 1);
        let p4_links = db.simulcast().list_linked_entries(&p4.id).await.unwrap();
        assert_eq!(p4_links.len(), 1);
        assert_eq!(p4_links[0].entry_id, y_real.id);
    }

    #[tokio::test]
    async fn m1_m2_m3_m8_auto_overwrite_protection_rejected_xlinks_null_key_and_feed_filter_errors()
    {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();

        let pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://sc.example.com/pod.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Sean Carroll's Mindscape"),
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
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC5555555555555555555555",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Sean Carroll"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();

        // M2: Two rejected Tier-1 entry pairs MUST NOT count toward `observed_feed_cross_links`!
        let p1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "375 | Quantum Foundations",
                url: &Url::parse("https://sc.example.com/375").unwrap(),
                author: None,
                published_at: Some(now),
                summary: Some("https://www.youtube.com/watch?v=aaaaaaaaaaa"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let y1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Quantum Foundations | Mindscape 375",
                url: &Url::parse("https://www.youtube.com/watch?v=aaaaaaaaaaa").unwrap(),
                author: None,
                published_at: Some(now),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let p2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "376 | Dark Matter",
                url: &Url::parse("https://sc.example.com/376").unwrap(),
                author: None,
                published_at: Some(now),
                summary: Some("https://www.youtube.com/watch?v=bbbbbbbbbbb"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let y2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Dark Matter | Mindscape 376",
                url: &Url::parse("https://www.youtube.com/watch?v=bbbbbbbbbbb").unwrap(),
                author: None,
                published_at: Some(now),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        db.simulcast().unlink_entry_pair(&p1.id, &y1.id).await.unwrap();
        db.simulcast().unlink_entry_pair(&p2.id, &y2.id).await.unwrap();

        let dry = scan_simulcasts(&db, SimulcastScanOptions { dry_run: true, feed_id: None })
            .await
            .unwrap();
        assert_eq!(
            dry.proposed_feed_links.len(),
            0,
            "Rejected entry pairs must not trigger ObservedCrossLinks auto-link"
        );

        // M3: Entry with `url_match_key = NULL` (shared-URL podcast protection) MUST NOT match
        // via `row.url` fallback in Tier-1!
        let p3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "377 | Spacetime Geometry",
                url: &Url::parse("https://sc.example.com/shared-home").unwrap(),
                author: None,
                published_at: Some(now),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET url_match_key = NULL WHERE id = ?")
            .bind(&p3.id)
            .execute(db.pool())
            .await
            .unwrap();
        let _y3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Spacetime Geometry | Mindscape 377",
                url: &Url::parse("https://www.youtube.com/watch?v=ccccccccccc").unwrap(),
                author: None,
                published_at: Some(now),
                summary: Some("Audio at https://sc.example.com/shared-home"),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let dry_m3 = scan_simulcasts(&db, SimulcastScanOptions { dry_run: true, feed_id: None })
            .await
            .unwrap();
        assert_eq!(
            dry_m3.proposed_entry_links.len(),
            0,
            "url_match_key = NULL must not fall back to row.url in Tier-1"
        );

        // M1: Manual feed link with `static_video_feed_id` MUST NOT be overwritten by Auto,
        // and Manual entry link MUST NOT be overwritten by AutoMatch!
        let manual_feed_link = db
            .simulcast()
            .link_feeds(&pod_feed.id, &yt_feed.id, FeedLinkOrigin::Manual, Some(&yt_feed.id))
            .await
            .unwrap();
        assert_eq!(manual_feed_link.static_video_feed_id.as_deref(), Some(yt_feed.id.as_str()));
        let auto_feed_err = db
            .simulcast()
            .link_feeds(&pod_feed.id, &yt_feed.id, FeedLinkOrigin::Auto, None)
            .await
            .unwrap_err();
        assert!(matches!(auto_feed_err, DbError::Conflict(_)));
        let links_after = db.simulcast().list_feed_links().await.unwrap();
        assert_eq!(links_after[0].origin, FeedLinkOrigin::Manual);
        assert_eq!(links_after[0].static_video_feed_id.as_deref(), Some(yt_feed.id.as_str()));

        let manual_entry_link = db
            .simulcast()
            .link_entries(&p1.id, &y1.id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        assert_eq!(manual_entry_link.link.origin, EntryLinkOrigin::Manual);
        let auto_entry_err = db
            .simulcast()
            .link_entries(&p1.id, &y1.id, EntryLinkOrigin::AutoMatch, Some(0.95))
            .await
            .unwrap_err();
        assert!(matches!(auto_entry_err, DbError::Conflict(_)));

        // M8: Blank `feed_id` returns `InvalidInput`; ambiguous title returns `AmbiguousLookup`
        // with formatted candidate list!
        let blank_err = scan_simulcasts(
            &db,
            SimulcastScanOptions { dry_run: true, feed_id: Some("   ".to_owned()) },
        )
        .await
        .unwrap_err();
        assert!(matches!(blank_err, DbError::InvalidInput(_)));

        let _dup1 = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://dup.example.com/pod.xml").unwrap(),
                CreateFeedParams {
                    title: Some("aboutlogic"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let _dup2 = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC6666666666666666666666",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("aboutlogic"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let ambig_err = scan_simulcasts(
            &db,
            SimulcastScanOptions { dry_run: true, feed_id: Some("aboutlogic".to_owned()) },
        )
        .await
        .unwrap_err();
        match ambig_err {
            DbError::AmbiguousLookup { query, candidates } => {
                assert_eq!(query, "aboutlogic");
                assert_eq!(candidates.len(), 2);
                assert!(candidates.iter().any(|c| c.contains("type=podcast")));
                assert!(candidates.iter().any(|c| c.contains("type=youtube")));
            }
            other => panic!("expected AmbiguousLookup, got {other:?}"),
        }
    }
}
