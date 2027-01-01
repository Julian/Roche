use std::collections::{HashMap, HashSet};

use roche_core::{
    UtcDateTime,
    crdt::opt_f64_bits_eq,
    hlc::{clamp_incoming_timestamp, resolve_or_synthesize_hlc},
    rebroadcast::{
        RebroadcastCueMergeSnapshot, RebroadcastCueStatus, RebroadcastLinkMergeSnapshot,
        RebroadcastLinkOrigin, canonical_directed_rebroadcast_pair,
        is_forward_rebroadcast_cycle_winner, resolve_merged_rebroadcast_cue,
        resolve_merged_rebroadcast_link, sanitize_original_air_hint,
        sanitize_rebroadcast_reason_json,
    },
    rebroadcast_match::RebroadcastTier,
    simulcast::{LinkStatus, sanitize_link_confidence},
};
use sqlx::SqliteConnection;

use super::{
    super::{
        SyncRepo,
        models::{SyncRebroadcastCueRecord, SyncRebroadcastLinkRecord},
    },
    MergeContext,
};
use crate::db::{DbResult as Result, EntryKind, RebroadcastRepo, query_util::fetch_chunked_by_ids};

#[derive(Clone)]
struct CachedRow<S> {
    snapshot: S,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct ExistingRebroadcastLinkRow {
    status: LinkStatus,
    origin: RebroadcastLinkOrigin,
    confidence: Option<f64>,
    match_tier: Option<RebroadcastTier>,
    reasons_json: String,
    has_updates: bool,
    update_reasons_json: String,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

impl From<ExistingRebroadcastLinkRow> for CachedRow<RebroadcastLinkMergeSnapshot> {
    fn from(r: ExistingRebroadcastLinkRow) -> Self {
        Self {
            snapshot: RebroadcastLinkMergeSnapshot {
                status: r.status,
                origin: r.origin,
                confidence: r.confidence,
                match_tier: r.match_tier,
                reasons_json: r.reasons_json,
                has_updates: r.has_updates,
                update_reasons_json: r.update_reasons_json,
                updated_at: r.updated_at,
                hlc: r.hlc,
            },
            sync_seq: r.sync_seq,
        }
    }
}

#[derive(sqlx::FromRow)]
struct ExistingRebroadcastCueRow {
    status: RebroadcastCueStatus,
    cues_json: String,
    has_updates: bool,
    update_reasons_json: String,
    original_air_hint: Option<String>,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

impl From<ExistingRebroadcastCueRow> for CachedRow<RebroadcastCueMergeSnapshot> {
    fn from(r: ExistingRebroadcastCueRow) -> Self {
        Self {
            snapshot: RebroadcastCueMergeSnapshot {
                status: r.status,
                cues_json: r.cues_json,
                has_updates: r.has_updates,
                update_reasons_json: r.update_reasons_json,
                original_air_hint: r.original_air_hint,
                updated_at: r.updated_at,
                hlc: r.hlc,
            },
            sync_seq: r.sync_seq,
        }
    }
}

async fn resolve_valid_openable_ids_in_tx(
    conn: &mut SqliteConnection,
    raw_ids: &[String],
    ctx: &mut MergeContext<'_>,
) -> Result<HashSet<String>> {
    ctx.id_resolver.prefetch_live_ids_in_tx(conn, raw_ids).await?;
    let mut resolved_ids: Vec<String> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    for raw_id in raw_ids {
        if let Some(live_id) = ctx.id_resolver.resolve_live_in_tx(conn, raw_id).await?
            && seen.insert(live_id.clone())
        {
            resolved_ids.push(live_id);
        }
    }
    if resolved_ids.is_empty() {
        return Ok(HashSet::new());
    }
    Ok(fetch_chunked_by_ids::<(String, EntryKind), _>(
        conn,
        &resolved_ids,
        "SELECT id, kind FROM entries WHERE merged_into_id IS NULL AND id IN (",
        ")",
    )
    .await?
    .into_iter()
    .filter_map(|(id, kind)| kind.is_reader_openable().then_some(id))
    .collect())
}

fn prepare_incoming_link_snapshot(
    rec: &SyncRebroadcastLinkRecord,
    key: &(String, String),
    ctx: &MergeContext<'_>,
) -> (RebroadcastLinkMergeSnapshot, UtcDateTime, bool) {
    let safe_created = clamp_incoming_timestamp(rec.created_at, ctx.now);
    let safe_updated = clamp_incoming_timestamp(rec.updated_at, ctx.now);
    let resolved_hlc =
        resolve_or_synthesize_hlc(&rec.hlc, Some(safe_updated), ctx.now, ctx.peer_id);
    let clean_conf = sanitize_link_confidence(rec.confidence);
    let clean_reasons = sanitize_rebroadcast_reason_json(&rec.reasons_json);
    let clean_updates = sanitize_rebroadcast_reason_json(&rec.update_reasons_json);
    let input_exact = rec.original_entry_id == key.0
        && rec.rebroadcast_entry_id == key.1
        && safe_created == rec.created_at
        && safe_updated == rec.updated_at
        && !rec.hlc.trim().is_empty()
        && resolved_hlc == rec.hlc.trim()
        && opt_f64_bits_eq(rec.confidence, clean_conf)
        && rec.reasons_json == clean_reasons
        && rec.update_reasons_json == clean_updates;

    let snap = RebroadcastLinkMergeSnapshot {
        status: rec.status,
        origin: rec.origin,
        confidence: clean_conf,
        match_tier: rec.match_tier,
        reasons_json: clean_reasons,
        has_updates: rec.has_updates,
        update_reasons_json: clean_updates,
        updated_at: safe_updated,
        hlc: resolved_hlc,
    };
    (snap, safe_created, input_exact)
}

async fn resolve_reverse_link_cycle_in_tx(
    conn: &mut SqliteConnection,
    key: &(String, String),
    existing: Option<&CachedRow<RebroadcastLinkMergeSnapshot>>,
    outcome: &mut roche_core::rebroadcast::RebroadcastLinkMergeOutcome,
    cache: &mut HashMap<(String, String), Option<CachedRow<RebroadcastLinkMergeSnapshot>>>,
    ctx: &mut MergeContext<'_>,
) -> Result<bool> {
    if outcome.state.status != LinkStatus::Linked {
        return Ok(false);
    }
    let rev_key = (key.1.clone(), key.0.clone());
    if !cache.contains_key(&rev_key) {
        let rev_row: Option<ExistingRebroadcastLinkRow> = sqlx::query_as(
            "SELECT status, origin, confidence, match_tier, reasons_json,
                    has_updates, update_reasons_json, updated_at, hlc, sync_seq
             FROM rebroadcast_links
             WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
        )
        .bind(&rev_key.0)
        .bind(&rev_key.1)
        .fetch_optional(&mut *conn)
        .await?;
        cache.insert(rev_key.clone(), rev_row.map(Into::into));
    }
    let Some(rev_ex) = cache.get(&rev_key).and_then(Option::as_ref).cloned() else {
        return Ok(false);
    };
    if rev_ex.snapshot.status != LinkStatus::Linked {
        return Ok(false);
    }
    let fwd_wins = is_forward_rebroadcast_cycle_winner(
        &outcome.state.hlc,
        &key.0,
        &key.1,
        &rev_ex.snapshot.hlc,
        &rev_key.0,
        &rev_key.1,
    );
    if fwd_wins {
        let rev_rejected = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Rejected,
            updated_at: outcome.state.updated_at.max(rev_ex.snapshot.updated_at),
            hlc: outcome.state.hlc.clone(),
            ..rev_ex.snapshot
        };
        RebroadcastRepo::write_link_row_in_tx(conn, (&rev_key.0, &rev_key.1), None, &rev_rejected)
            .await?;
        ctx.echo(|s| s.rebroadcast_links.taint(rev_key.clone()));
        cache.insert(
            rev_key,
            Some(CachedRow { snapshot: rev_rejected, sync_seq: ctx.since_seq.saturating_add(1) }),
        );
        return Ok(false);
    }
    outcome.state.status = LinkStatus::Rejected;
    outcome.state.hlc = rev_ex.snapshot.hlc;
    outcome.state.updated_at = outcome.state.updated_at.max(rev_ex.snapshot.updated_at);
    outcome.changed = existing.is_none_or(|ex| ex.snapshot != outcome.state);
    Ok(true)
}

impl SyncRepo<'_> {
    #[expect(clippy::too_many_lines)]
    pub(super) async fn merge_incoming_rebroadcast_links_in_tx(
        conn: &mut SqliteConnection,
        links: &[SyncRebroadcastLinkRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if links.is_empty() {
            return Ok(());
        }
        let mut raw_ids: Vec<String> = Vec::with_capacity(links.len() * 2);
        for rec in links {
            raw_ids.push(rec.original_entry_id.clone());
            raw_ids.push(rec.rebroadcast_entry_id.clone());
        }
        let valid_entry_ids = resolve_valid_openable_ids_in_tx(conn, &raw_ids, ctx).await?;
        if valid_entry_ids.is_empty() {
            return Ok(());
        }

        let mut cache: HashMap<(String, String), Option<CachedRow<RebroadcastLinkMergeSnapshot>>> =
            HashMap::new();
        let mut newly_linked_endpoints: HashSet<String> = HashSet::new();
        for rec in links {
            let Some(resolved_orig) =
                ctx.id_resolver.resolve_live_in_tx(conn, &rec.original_entry_id).await?
            else {
                continue;
            };
            let Some(resolved_reb) =
                ctx.id_resolver.resolve_live_in_tx(conn, &rec.rebroadcast_entry_id).await?
            else {
                continue;
            };
            if !valid_entry_ids.contains(&resolved_orig) || !valid_entry_ids.contains(&resolved_reb)
            {
                continue;
            }
            let Some(key) = canonical_directed_rebroadcast_pair(&resolved_orig, &resolved_reb)
            else {
                continue;
            };
            let (inc_snap, safe_created, input_exact) =
                prepare_incoming_link_snapshot(rec, &key, ctx);

            if !cache.contains_key(&key) {
                let row: Option<ExistingRebroadcastLinkRow> = sqlx::query_as(
                    "SELECT status, origin, confidence, match_tier, reasons_json,
                            has_updates, update_reasons_json, updated_at, hlc, sync_seq
                     FROM rebroadcast_links
                     WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
                )
                .bind(&key.0)
                .bind(&key.1)
                .fetch_optional(&mut *conn)
                .await?;
                cache.insert(key.clone(), row.map(Into::into));
            }

            let existing = cache.get(&key).and_then(Option::as_ref).cloned();
            let existing_seq = existing.as_ref().map(|ex| ex.sync_seq);
            let mut outcome = resolve_merged_rebroadcast_link(
                existing.as_ref().map(|ex| &ex.snapshot),
                &inc_snap,
                ctx.now,
                true,
            );
            let forced_cycle_rejection = resolve_reverse_link_cycle_in_tx(
                conn,
                &key,
                existing.as_ref(),
                &mut outcome,
                &mut cache,
                ctx,
            )
            .await?;
            let write_created = match existing_seq {
                None => Some(safe_created),
                Some(_) if outcome.changed => None,
                Some(seq) => {
                    if seq > ctx.since_seq
                        || !outcome.state_matches_incoming
                        || !input_exact
                        || forced_cycle_rejection
                    {
                        ctx.echo(|s| s.rebroadcast_links.taint(key));
                    }
                    continue;
                }
            };

            RebroadcastRepo::write_link_row_in_tx(
                conn,
                (&key.0, &key.1),
                write_created,
                &outcome.state,
            )
            .await?;
            if outcome.state.status == LinkStatus::Linked {
                newly_linked_endpoints.insert(key.0.clone());
                newly_linked_endpoints.insert(key.1.clone());
            }

            let is_clean = !forced_cycle_rejection
                && input_exact
                && outcome.state_matches_incoming
                && outcome.state == inc_snap;
            ctx.echo(|s| s.rebroadcast_links.record(key.clone(), is_clean));
            cache.insert(
                key,
                Some(CachedRow {
                    snapshot: outcome.state,
                    sync_seq: ctx.since_seq.saturating_add(1),
                }),
            );
        }
        if !newly_linked_endpoints.is_empty() {
            prune_queues_for_newly_linked_consumed_rebroadcasts_in_tx(
                conn,
                &newly_linked_endpoints,
            )
            .await?;
        }
        Ok(())
    }

    pub(super) async fn merge_incoming_rebroadcast_cues_in_tx(
        conn: &mut SqliteConnection,
        cues: &[SyncRebroadcastCueRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if cues.is_empty() {
            return Ok(());
        }
        let raw_ids: Vec<String> = cues.iter().map(|c| c.entry_id.clone()).collect();
        let valid_entry_ids = resolve_valid_openable_ids_in_tx(conn, &raw_ids, ctx).await?;
        if valid_entry_ids.is_empty() {
            return Ok(());
        }

        let mut cache: HashMap<String, Option<CachedRow<RebroadcastCueMergeSnapshot>>> =
            HashMap::new();
        for rec in cues {
            let Some(key) = ctx.id_resolver.resolve_live_in_tx(conn, &rec.entry_id).await? else {
                continue;
            };
            if !valid_entry_ids.contains(&key) {
                continue;
            }
            let safe_created = clamp_incoming_timestamp(rec.created_at, ctx.now);
            let safe_updated = clamp_incoming_timestamp(rec.updated_at, ctx.now);
            let resolved_hlc =
                resolve_or_synthesize_hlc(&rec.hlc, Some(safe_updated), ctx.now, ctx.peer_id);
            let clean_cues = sanitize_rebroadcast_reason_json(&rec.cues_json);
            let clean_updates = sanitize_rebroadcast_reason_json(&rec.update_reasons_json);
            let clean_hint = sanitize_original_air_hint(rec.original_air_hint.as_deref());
            let input_exact = rec.entry_id == key
                && safe_created == rec.created_at
                && safe_updated == rec.updated_at
                && !rec.hlc.trim().is_empty()
                && resolved_hlc == rec.hlc.trim()
                && rec.cues_json == clean_cues
                && rec.update_reasons_json == clean_updates
                && rec.original_air_hint == clean_hint;

            let inc_snap = RebroadcastCueMergeSnapshot {
                status: rec.status,
                cues_json: clean_cues,
                has_updates: rec.has_updates,
                update_reasons_json: clean_updates,
                original_air_hint: clean_hint,
                updated_at: safe_updated,
                hlc: resolved_hlc,
            };

            if !cache.contains_key(&key) {
                let row: Option<ExistingRebroadcastCueRow> = sqlx::query_as(
                    "SELECT status, cues_json, has_updates, update_reasons_json,
                            original_air_hint, updated_at, hlc, sync_seq
                     FROM rebroadcast_cues
                     WHERE entry_id = ?",
                )
                .bind(&key)
                .fetch_optional(&mut *conn)
                .await?;
                cache.insert(key.clone(), row.map(Into::into));
            }

            let existing = cache.get(&key).and_then(Option::as_ref);
            let existing_seq = existing.map(|ex| ex.sync_seq);
            let outcome = resolve_merged_rebroadcast_cue(
                existing.map(|ex| &ex.snapshot),
                &inc_snap,
                ctx.now,
                true,
            );
            let write_created = match existing_seq {
                None => Some(safe_created),
                Some(_) if outcome.changed => None,
                Some(seq) => {
                    if seq > ctx.since_seq || !outcome.state_matches_incoming || !input_exact {
                        ctx.echo(|s| s.rebroadcast_cues.taint(key));
                    }
                    continue;
                }
            };

            RebroadcastRepo::write_cue_row_in_tx(conn, &key, write_created, &outcome.state).await?;

            let is_clean =
                input_exact && outcome.state_matches_incoming && outcome.state == inc_snap;
            ctx.echo(|s| s.rebroadcast_cues.record(key.clone(), is_clean));
            cache.insert(
                key,
                Some(CachedRow {
                    snapshot: outcome.state,
                    sync_seq: ctx.since_seq.saturating_add(1),
                }),
            );
        }
        Ok(())
    }
}

/// Tombstone-free, HLC-guarded Want & Audio Up Next prune when newly synced active
/// `rebroadcast_links` connect an already-consumed edition (or its simulcast sibling) to a
/// satisfied edition in a later sync batch, matching `CatalogRepo::detach_want_and_audio_queues_for_consumed_in_tx`
/// and Android `PeerSyncInRebroadcast`.
async fn prune_queues_for_newly_linked_consumed_rebroadcasts_in_tx(
    conn: &mut SqliteConnection,
    endpoints: &HashSet<String>,
) -> Result<()> {
    let mut expanded: HashSet<String> = endpoints.clone();
    for id in endpoints {
        let sibs = crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(conn, id).await?;
        expanded.extend(sibs);
    }
    let check_ids: Vec<String> = expanded.into_iter().collect();
    if check_ids.is_empty() {
        return Ok(());
    }
    let consumed_rows: Vec<(String, String)> = fetch_chunked_by_ids(
        conn,
        &check_ids,
        "SELECT entry_id, hlc
         FROM consumption_log
         WHERE status = 'consumed'
           AND TRIM(COALESCE(hlc, '')) != ''
           AND entry_id IN (",
        ")",
    )
    .await?;
    if consumed_rows.is_empty() {
        return Ok(());
    }
    let mut max_hlc_by_consumed: HashMap<String, String> = HashMap::new();
    for (entry_id, hlc) in consumed_rows {
        let trimmed = hlc.trim();
        if trimmed.is_empty() {
            continue;
        }
        match max_hlc_by_consumed.get(&entry_id) {
            Some(prev) if roche_core::hlc::compare_hlc(trimmed, prev).is_le() => {}
            _ => {
                max_hlc_by_consumed.insert(entry_id, trimmed.to_owned());
            }
        }
    }
    for (consumed_id, max_hlc) in max_hlc_by_consumed {
        let satisfied_ids =
            RebroadcastRepo::list_satisfied_rebroadcast_ids_in_tx(conn, &consumed_id).await?;
        for target_id in satisfied_ids {
            let _ = crate::db::catalog::prune_entry_from_want_queues_if_older_in_tx(
                conn, &target_id, &max_hlc,
            )
            .await?;
            let _ =
                crate::db::prune_entry_from_audio_queue_if_older_in_tx(conn, &target_id, &max_hlc)
                    .await?;
        }
    }
    Ok(())
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use jiff::SignedDuration;
    use roche_core::{
        UtcDateTime,
        domain::{ContentType, FeedType},
        hlc::HlcTimestamp,
        rebroadcast::{RebroadcastCueStatus, RebroadcastLinkOrigin},
        rebroadcast_match::RebroadcastTier,
        simulcast::LinkStatus,
    };
    use url::Url;

    use crate::db::{
        AutoRebroadcastCueInput, AutoRebroadcastEdgeInput, ConsumptionStatus, Db, NewItem,
        PeerSyncRequest, SyncConsumptionLogRecord, SyncRebroadcastCueRecord,
        SyncRebroadcastLinkRecord,
    };

    #[tokio::test]
    async fn peer_sync_roundtrip_rebroadcast_links_cues_lww_and_same_batch_pruning() {
        let server_a = Db::connect("sqlite::memory:").await.unwrap();
        let server_b = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();

        let pod_feed = server_a
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/pod.xml").unwrap(),
                Some("Pod"),
                None,
            )
            .await
            .unwrap();
        let v1 = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Episode 100",
                url: &Url::parse("https://feeds.example.org/ep100").unwrap(),
                author: None,
                published_at: Some(now - SignedDuration::from_hours(24 * 365)),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let v2 = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Episode 100 (Rebroadcast)",
                url: &Url::parse("https://feeds.example.org/ep100-reb").unwrap(),
                author: None,
                published_at: Some(now - SignedDuration::from_hours(24)),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let solo = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Classic: Ancient Episode",
                url: &Url::parse("https://feeds.example.org/classic-ancient").unwrap(),
                author: None,
                published_at: Some(now - SignedDuration::from_hours(12)),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();

        let out = server_a
            .rebroadcast()
            .apply_feed_scan_results(
                &[AutoRebroadcastEdgeInput {
                    original_entry_id: v1.id.clone(),
                    rebroadcast_entry_id: v2.id.clone(),
                    confidence: 0.96,
                    match_tier: RebroadcastTier::TitleAndStructure,
                    reasons: vec!["exact_core_title".to_owned(), "rebroadcast_cue".to_owned()],
                    has_updates: false,
                    update_reasons: Vec::new(),
                }],
                &[AutoRebroadcastCueInput {
                    entry_id: solo.id.clone(),
                    cues: vec!["title_prefix:classic".to_owned()],
                    has_updates: false,
                    update_reasons: Vec::new(),
                    original_air_hint: Some("2015".to_owned()),
                }],
                None,
            )
            .await
            .unwrap();
        assert_eq!(out.links_created, 1);
        assert_eq!(out.cues_created, 1);

        // Pull everything from server_a and push into server_b.
        let pull_a = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: 0,
                ..Default::default()
            })
            .await
            .unwrap()
            .0;
        assert_eq!(pull_a.rebroadcast_links.len(), 1);
        assert_eq!(pull_a.rebroadcast_cues.len(), 1);
        assert_eq!(pull_a.rebroadcast_links[0].original_entry_id, v1.id);
        assert_eq!(pull_a.rebroadcast_links[0].rebroadcast_entry_id, v2.id);

        let _ = server_b
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-a".to_owned(),
                since_seq: 0,
                entries: pull_a.entries,
                collection_entries: pull_a.collection_entries,
                rebroadcast_links: pull_a.rebroadcast_links,
                rebroadcast_cues: pull_a.rebroadcast_cues,
                ..Default::default()
            })
            .await
            .unwrap();

        let chain_b = server_b.rebroadcast().get_edition_chain(&v1.id).await.unwrap().unwrap();
        assert_eq!(chain_b.canonical_latest_id, v2.id);
        assert_eq!(chain_b.editions.len(), 2);
        let cue_b = server_b.rebroadcast().get_standalone_cue(&solo.id).await.unwrap().unwrap();
        assert_eq!(cue_b.original_air_hint.as_deref(), Some("2015"));

        // Push a newer HLC rejection + cue dismissal back to server_a (with omit_unchanged_echo).
        let newer_hlc = HlcTimestamp::new(now.timestamp_millis() + 60_000, 1, "peer-b").encode();
        let reject_resp = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: pull_a.sync_seq,
                omit_unchanged_echo: true,
                rebroadcast_links: vec![SyncRebroadcastLinkRecord {
                    original_entry_id: v1.id.clone(),
                    rebroadcast_entry_id: v2.id.clone(),
                    status: LinkStatus::Rejected,
                    origin: RebroadcastLinkOrigin::Manual,
                    confidence: Some(0.96),
                    match_tier: Some(RebroadcastTier::TitleAndStructure),
                    reasons_json: r#"["exact_core_title","rebroadcast_cue"]"#.to_owned(),
                    has_updates: false,
                    update_reasons_json: "[]".to_owned(),
                    created_at: now,
                    updated_at: now,
                    hlc: newer_hlc.clone(),
                }],
                rebroadcast_cues: vec![SyncRebroadcastCueRecord {
                    entry_id: solo.id.clone(),
                    status: RebroadcastCueStatus::Rejected,
                    cues_json: r#"["title_prefix:classic"]"#.to_owned(),
                    has_updates: false,
                    update_reasons_json: "[]".to_owned(),
                    original_air_hint: Some("2015".to_owned()),
                    created_at: now,
                    updated_at: now,
                    hlc: newer_hlc.clone(),
                }],
                ..Default::default()
            })
            .await
            .unwrap()
            .0;
        assert!(reject_resp.rebroadcast_links.is_empty(), "clean link write must not echo");
        assert!(reject_resp.rebroadcast_cues.is_empty(), "clean cue write must not echo");
        assert!(server_a.rebroadcast().get_edition_chain(&v1.id).await.unwrap().is_none());
        assert!(server_a.rebroadcast().get_standalone_cue(&solo.id).await.unwrap().is_none());

        // Same-batch `{rebroadcast_links (re-linked), consumption_log (v2 consumed)}` prunes v1
        // from Audio Up Next cleanly!
        let _ = server_a
            .audio_queue()
            .add_to_audio_queue(&v1.id, roche_core::domain::AudioQueuePlacement::default(), None)
            .await;
        let relink_hlc = HlcTimestamp::new(now.timestamp_millis() + 120_000, 1, "peer-b").encode();
        let _ = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: reject_resp.sync_seq,
                rebroadcast_links: vec![SyncRebroadcastLinkRecord {
                    original_entry_id: v1.id.clone(),
                    rebroadcast_entry_id: v2.id.clone(),
                    status: LinkStatus::Linked,
                    origin: RebroadcastLinkOrigin::Manual,
                    confidence: Some(1.0),
                    match_tier: None,
                    reasons_json: r#"["manual"]"#.to_owned(),
                    has_updates: true,
                    update_reasons_json: "[]".to_owned(),
                    created_at: now,
                    updated_at: now,
                    hlc: relink_hlc.clone(),
                }],
                consumption_log: vec![SyncConsumptionLogRecord {
                    id: "log-v2-consumed".to_owned(),
                    entry_id: v2.id.clone(),
                    status: ConsumptionStatus::Consumed,
                    notes: None,
                    ts: now,
                    created_at: Some(now),
                    hlc: relink_hlc,
                }],
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            !server_a.audio_queue().is_entry_in_audio_queue(&v1.id).await.unwrap(),
            "same-batch rebroadcast_links + consumption_log on v2 must prune older v1 from Up Next"
        );

        // Separate-batch arrival: v1 is already consumed locally, then an un-updated rebroadcast
        // link (v1 -> v3) arrives later while v3 is in Up Next -> must prune v3 without tombstones!
        let v3 = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Synced Ep (Second Rerun)",
                url: &Url::parse("https://feeds.example.org/sync/3").unwrap(),
                author: None,
                published_at: Some(now),
                summary: Some("Pure rerun"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url) VALUES (?, ?, 'audio', ?)",
        )
        .bind("media-sync-v3")
        .bind(&v3.id)
        .bind("https://cdn.example.org/sync-v3.mp3")
        .execute(server_a.pool())
        .await
        .unwrap();
        let _ = server_a
            .audio_queue()
            .add_to_audio_queue(&v3.id, roche_core::domain::AudioQueuePlacement::default(), None)
            .await;
        assert!(server_a.audio_queue().is_entry_in_audio_queue(&v3.id).await.unwrap());
        let _ = server_a
            .catalog()
            .log_consumption(&v1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let later_hlc = HlcTimestamp::new(now.timestamp_millis() + 180_000, 1, "peer-b").encode();
        let _ = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: reject_resp.sync_seq,
                rebroadcast_links: vec![SyncRebroadcastLinkRecord {
                    original_entry_id: v1.id.clone(),
                    rebroadcast_entry_id: v3.id.clone(),
                    status: LinkStatus::Linked,
                    origin: RebroadcastLinkOrigin::Manual,
                    confidence: Some(1.0),
                    match_tier: None,
                    reasons_json: r#"["manual"]"#.to_owned(),
                    has_updates: false,
                    update_reasons_json: "[]".to_owned(),
                    created_at: now,
                    updated_at: now,
                    hlc: later_hlc,
                }],
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            !server_a.audio_queue().is_entry_in_audio_queue(&v3.id).await.unwrap(),
            "late-arriving un-updated rebroadcast link must prune newly satisfied v3 from Up Next"
        );
    }
}
