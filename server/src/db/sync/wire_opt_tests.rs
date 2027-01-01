#![expect(clippy::unwrap_used, clippy::too_many_lines)]

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    boards::{BoardSourceSpec, HackerNewsSection},
    hlc::HlcTimestamp,
    hrw::NetworkTier,
    identity::{
        canonicalize_sync_url, collection_entry_natural_key, deterministic_auto_consumption_log_id,
        deterministic_board_id, deterministic_comparison_id, deterministic_enclosure_media_id,
        deterministic_feed_id, deterministic_tag_id,
    },
};
use serde_json::json;
use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
use tempfile::tempdir;
use url::Url;

use super::{
    MAX_REPAIR_GENERATORS, MAX_REPAIR_PAIRS, PeerSyncRequest, PreparedSyncEntry,
    SyncBoardItemRecord, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
    SyncCollectionGeneratorRecord, SyncCollectionSpec, SyncComparisonRecord,
    SyncConsumptionLogRecord, SyncEntryContent, SyncEntryRecord, SyncEntryState, SyncFeedSource,
    SyncMembershipRepairPair, SyncMembershipRepairRequest, SyncRepo, SyncTombstone,
    merge_in::{CleanEchoSkipSet, EchoSkipFilter},
    merge_out::{
        OutgoingSyncOptions, PROBE_OUTGOING_CANDIDATES_SQL, bind_probe_outgoing_candidates,
    },
};
use crate::{
    db::{
        ActivityEntityType, BoardPollBatch, BoardPollCandidate, CollectionRole, ConsumptionStatus,
        ContentType, Db, DbError, EntryIdentifier, EntryKind, FeedType, InboxState,
        UpdateFeedParams, UpsertEntryInput,
    },
    domain::{AudioQueuePlacement, NewEpisodesAction},
};

fn hlc(wall_ms: i64, counter: u16, node: &str) -> String {
    HlcTimestamp::new(wall_ms, counter, node).encode()
}

fn base_entry(
    id: &str,
    kind: EntryKind,
    title: &str,
    created_at: UtcDateTime,
    entry_hlc: &str,
) -> SyncEntryRecord {
    SyncEntryRecord {
        id: id.to_owned(),
        kind,
        title: title.to_owned(),
        creators: Vec::new(),
        url: None,
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: Some(created_at),
        updated_at: Some(created_at),
        hlc: entry_hlc.to_owned(),
        content: None,
        state: None,
        collection_spec: None,
        feed_source: None,
    }
}

async fn current_seq(db: &Db) -> i64 {
    sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap()
}

#[tokio::test]
async fn test_decoupled_content_sync_seq_delta_omits_unchanged_and_tracks_content_and_media() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now() - SignedDuration::from_secs(10);
    let now_ms = now.timestamp_millis();

    let large_html = format!("<p>{}</p>", "x".repeat(12_000));
    let entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Decoupled Content Article".to_owned(),
            url: Some("https://example.org/decoupled-content".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, ?, ?)",
    )
    .bind(&entry.id)
    .bind(&large_html)
    .bind(ContentType::Article)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'unread', 0.0, ?, ?)",
    )
    .bind(&entry.id)
    .bind(now)
    .bind(hlc(now_ms, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // 1. Initial sync (since_seq = 0) includes full content.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let init_entry = init_resp.entries.iter().find(|e| e.id == entry.id).unwrap();
    assert_eq!(
        init_entry.content.as_ref().and_then(|c| c.content_html.as_deref()),
        Some(large_html.as_str())
    );
    let seq1 = init_resp.sync_seq;

    let (sync_seq_before, content_seq_before): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
            .bind(&entry.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(content_seq_before > 0);
    assert!(sync_seq_before >= content_seq_before);

    // 2. State-only update advances `entries.sync_seq` without bumping `content_sync_seq`.
    sqlx::query(
        "UPDATE entry_state
         SET inbox_state = 'dismissed', read_at = ?, progress = 0.75, hlc = ?
         WHERE entry_id = ?",
    )
    .bind(now + SignedDuration::from_secs(1))
    .bind(hlc(now_ms + 1_000, 1, "server"))
    .bind(&entry.id)
    .execute(db.pool())
    .await
    .unwrap();

    let (sync_seq_after_state, content_seq_after_state): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
            .bind(&entry.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(sync_seq_after_state > seq1);
    assert_eq!(content_seq_after_state, content_seq_before);

    // Probe byte estimate excludes unchanged `content_html` on delta pull vs includes it on initial.
    let delta_probe: Vec<(i64, i64)> = bind_probe_outgoing_candidates(
        sqlx::query_as(PROBE_OUTGOING_CANDIDATES_SQL),
        seq1,
        seq1,
        100,
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    let delta_est = delta_probe
        .iter()
        .find(|(seq, _)| *seq == sync_seq_after_state)
        .map(|(_, bytes)| *bytes)
        .unwrap();
    assert!(delta_est < 1_000, "delta probe should exclude unchanged 12 KiB HTML: {delta_est}");

    let init_probe: Vec<(i64, i64)> =
        bind_probe_outgoing_candidates(sqlx::query_as(PROBE_OUTGOING_CANDIDATES_SQL), 0, 0, 100)
            .fetch_all(db.pool())
            .await
            .unwrap();
    let init_est = init_probe
        .iter()
        .find(|(seq, _)| *seq == sync_seq_after_state)
        .map(|(_, bytes)| *bytes)
        .unwrap();
    assert!(init_est > 12_000, "initial probe must include 12 KiB HTML: {init_est}");

    // Delta pull returns updated state with `content == None`.
    let (state_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: seq1,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let e_state = state_delta.entries.iter().find(|e| e.id == entry.id).unwrap();
    assert_eq!(e_state.state.as_ref().unwrap().inbox_state, InboxState::Dismissed);
    assert!(e_state.content.is_none(), "state-only delta must omit unchanged content");
    let seq2 = state_delta.sync_seq;

    // 3. Title-only update on `entries` also leaves `content_sync_seq` unchanged -> omits content.
    sqlx::query("UPDATE entries SET title = 'Renamed Article', hlc = ? WHERE id = ?")
        .bind(hlc(now_ms + 2_000, 1, "server"))
        .bind(&entry.id)
        .execute(db.pool())
        .await
        .unwrap();
    let (title_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: seq2,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let e_title = title_delta.entries.iter().find(|e| e.id == entry.id).unwrap();
    assert_eq!(e_title.title, "Renamed Article");
    assert!(e_title.content.is_none(), "title-only delta must omit unchanged content");
    let seq3 = title_delta.sync_seq;

    // 4. Updating `content_html` bumps `content_sync_seq` -> delta includes content.
    sqlx::query("UPDATE entry_content SET content_html = '<p>Updated HTML</p>' WHERE entry_id = ?")
        .bind(&entry.id)
        .execute(db.pool())
        .await
        .unwrap();
    let (html_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: seq3,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let e_html = html_delta.entries.iter().find(|e| e.id == entry.id).unwrap();
    assert_eq!(
        e_html.content.as_ref().and_then(|c| c.content_html.as_deref()),
        Some("<p>Updated HTML</p>")
    );
    let seq4 = html_delta.sync_seq;

    // 5. Inserting, updating, and deleting `entry_media` with remote_url/duration bumps `content_sync_seq`.
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
         VALUES ('enclosure:audio-1', ?, 'audio', 'https://cdn.example.org/ep.mp3', 600, ?)",
    )
    .bind(&entry.id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    let (media_ins_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: seq4,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let e_media_ins = media_ins_delta.entries.iter().find(|e| e.id == entry.id).unwrap();
    assert_eq!(
        e_media_ins.content.as_ref().and_then(|c| c.audio_url.as_deref()),
        Some("https://cdn.example.org/ep.mp3")
    );
    assert_eq!(e_media_ins.content.as_ref().and_then(|c| c.duration), Some(600));
    let seq5 = media_ins_delta.sync_seq;

    sqlx::query("UPDATE entry_media SET duration = 900 WHERE id = 'enclosure:audio-1'")
        .execute(db.pool())
        .await
        .unwrap();
    let (media_upd_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: seq5,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let e_media_upd = media_upd_delta.entries.iter().find(|e| e.id == entry.id).unwrap();
    assert_eq!(e_media_upd.content.as_ref().and_then(|c| c.duration), Some(900));
    let seq6 = media_upd_delta.sync_seq;

    sqlx::query("DELETE FROM entry_media WHERE id = 'enclosure:audio-1'")
        .execute(db.pool())
        .await
        .unwrap();
    let (media_del_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-content".to_owned(),
            since_seq: seq6,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let e_media_del = media_del_delta.entries.iter().find(|e| e.id == entry.id).unwrap();
    let del_content = e_media_del.content.as_ref().expect("media deletion must include content");
    assert!(del_content.audio_url.is_none());
    assert!(del_content.duration.is_none());
}

#[tokio::test]
async fn test_decoupled_content_sync_seq_promoted_private_feed_entry_and_multipage_sync() {
    let temp_dir = tempdir().unwrap();
    let db = Db::connect(&temp_dir.path().join("multipage-content.db")).await.unwrap();
    let now = UtcDateTime::now() - SignedDuration::from_secs(10);
    let now_ms = now.timestamp_millis();

    // Part A: Pure private-feed entry promoted to a public list after peer's since_seq must still
    // deliver its full `content` even though `content_sync_seq <= since_seq`.
    let priv_feed_url = Url::parse("http://127.0.0.1/private-feed.xml").unwrap();
    let priv_feed = db
        .feeds()
        .create(FeedType::Rss, &priv_feed_url, Some("Local Private"), None)
        .await
        .unwrap();
    let priv_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Private Feed Post".to_owned(),
            url: Some("https://example.org/priv-promoted".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Promoted private body</p>', 'article')",
    )
    .bind(&priv_entry.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&priv_feed.id)
    .bind(&priv_entry.id)
    .bind(now)
    .bind(hlc(now_ms, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-priv-promo".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        !init_resp.entries.iter().any(|e| e.id == priv_entry.id),
        "pure private-feed entry must not be sent initially"
    );
    let peer_seq = init_resp.sync_seq;

    let pub_list = db
        .catalog()
        .create_manual_collection("Saved", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    db.catalog().add_collection_entry(&pub_list.id, &priv_entry.id, None).await.unwrap();
    // Touch entry_state so `priv_entry` enters the outgoing delta window while `content_sync_seq`
    // stays <= `peer_seq`.
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'dismissed', 0.2, ?, ?)",
    )
    .bind(&priv_entry.id)
    .bind(now)
    .bind(hlc(now_ms + 500, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    let (promo_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-priv-promo".to_owned(),
            since_seq: peer_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let promoted = promo_delta
        .entries
        .iter()
        .find(|e| e.id == priv_entry.id)
        .expect("promoted entry must be delivered");
    assert_eq!(
        promoted.content.as_ref().and_then(|c| c.content_html.as_deref()),
        Some("<p>Promoted private body</p>")
    );

    // Part B: Multi-page initial sync must never lose `content` on Page 2+ when an earlier entry's
    // state bumped its `sync_seq` past Page 1's cutoff while `content_sync_seq <= cutoff`.
    let mut ids = Vec::new();
    for idx in 1..=4 {
        let e = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: format!("MultiPage {idx}"),
                url: Some(format!("https://example.org/mp-{idx}")),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'article')",
        )
        .bind(&e.id)
        .bind(format!("<p>Body {idx}</p>"))
        .execute(db.pool())
        .await
        .unwrap();
        ids.push(e.id);
    }
    // Bump entry #1's `sync_seq` past all other entries via `entry_state` (keeping `content_sync_seq` old).
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'dismissed', 0.5, ?, ?)",
    )
    .bind(&ids[0])
    .bind(now)
    .bind(hlc(now_ms + 2_000, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    let mut since = 0_i64;
    let mut seen_content = std::collections::HashMap::new();
    let mut pages = 0usize;
    let mut last_server_hlc: Option<String> = None;
    loop {
        pages += 1;
        // Hold a write lock on Page 2+ to confirm multi-page initial continuation stays lock-free!
        let held_write = if pages >= 2 { Some(db.begin_write().await.unwrap()) } else { None };
        let (resp, _) = tokio::time::timeout(
            std::time::Duration::from_secs(2),
            db.sync().merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "mp-peer".to_owned(),
                    device_name: Some("MP Device".to_owned()),
                    network_tier: NetworkTier::Wifi,
                    weight: Some(1.0),
                    since_seq: since,
                    client_hlc: last_server_hlc.clone(),
                    ..PeerSyncRequest::default()
                },
                2,
            ),
        )
        .await
        .expect("Page 2+ of multi-page initial sync must remain lock-free")
        .unwrap();
        if let Some(tx) = held_write {
            tx.commit().await.unwrap();
        }
        for e in &resp.entries {
            if let Some(html) = e.content.as_ref().and_then(|c| c.content_html.clone()) {
                seen_content.insert(e.id.clone(), html);
            }
        }
        since = resp.sync_seq;
        last_server_hlc = Some(resp.server_hlc);
        if !resp.has_more {
            break;
        }
        assert!(pages < 30, "pagination did not converge");
    }
    assert!(pages >= 2);
    assert_eq!(seen_content.get(&ids[0]).map(String::as_str), Some("<p>Body 1</p>"));

    // Part C: Multi-page incremental catchup also preserves `content` across page boundaries.
    let mut inc_ids = Vec::new();
    for idx in 1..=3 {
        let e = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: format!("IncMultiPage {idx}"),
                url: Some(format!("https://example.org/inc-mp-{idx}")),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'article')",
        )
        .bind(&e.id)
        .bind(format!("<p>Inc Body {idx}</p>"))
        .execute(db.pool())
        .await
        .unwrap();
        inc_ids.push(e.id);
    }
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'dismissed', 0.9, ?, ?)",
    )
    .bind(&inc_ids[0])
    .bind(now)
    .bind(hlc(now_ms + 3_000, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    let mut inc_seen = std::collections::HashMap::new();
    let mut inc_pages = 0usize;
    loop {
        inc_pages += 1;
        let (resp, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "mp-peer".to_owned(),
                    device_name: Some("MP Device".to_owned()),
                    network_tier: NetworkTier::Wifi,
                    weight: Some(1.0),
                    since_seq: since,
                    ..PeerSyncRequest::default()
                },
                1,
            )
            .await
            .unwrap();
        for e in &resp.entries {
            if let Some(html) = e.content.as_ref().and_then(|c| c.content_html.clone()) {
                inc_seen.insert(e.id.clone(), html);
            }
        }
        since = resp.sync_seq;
        if !resp.has_more {
            break;
        }
        assert!(inc_pages < 20, "incremental pagination did not converge");
    }
    assert!(inc_pages >= 2);
    assert_eq!(inc_seen.get(&inc_ids[0]).map(String::as_str), Some("<p>Inc Body 1</p>"));
}

#[tokio::test]
async fn test_decoupled_snapshot_sync_seq_boards_delta_probe_and_multipage() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now() - SignedDuration::from_secs(10);
    let now_ms = now.timestamp_millis();

    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db.boards().create(&spec, Some("HN Top"), None, 30).await.unwrap();
    let big_self_text = format!("<p>{}</p>", "b".repeat(12_000));
    db.boards()
        .record_poll_batch(
            &board.id,
            &BoardPollBatch {
                items: vec![
                    BoardPollCandidate {
                        external_id: "101".to_owned(),
                        rank: 1,
                        title: "Story One".to_owned(),
                        url: "https://example.org/story-1".to_owned(),
                        discussion_url: Some("https://news.ycombinator.com/item?id=101".to_owned()),
                        author: Some("alice".to_owned()),
                        domain: Some("example.org".to_owned()),
                        published_at: Some(now),
                        score: Some(200),
                        comment_count: Some(50),
                        summary: Some("Summary 1".to_owned()),
                        self_text_html: Some(big_self_text),
                        metadata_json: "{}".to_owned(),
                    },
                    BoardPollCandidate {
                        external_id: "102".to_owned(),
                        rank: 2,
                        title: "Story Two".to_owned(),
                        url: "https://example.org/story-2".to_owned(),
                        discussion_url: None,
                        author: None,
                        domain: Some("example.org".to_owned()),
                        published_at: Some(now),
                        score: Some(150),
                        comment_count: Some(25),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    },
                ],
            },
        )
        .await
        .unwrap();

    // 1. Initial sync includes `snapshot_items`.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-board".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_init = init_resp.boards.iter().find(|b| b.id == board.id).unwrap();
    assert_eq!(b_init.snapshot_items.as_ref().map(Vec::len), Some(2));
    let seq1 = init_resp.sync_seq;

    let (_, snap_seq_before): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, snapshot_sync_seq FROM boards WHERE id = ?")
            .bind(&board.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(snap_seq_before > 0);

    // 2. Poll telemetry + title/interval update does NOT bump `snapshot_sync_seq`.
    sqlx::query(
        "UPDATE boards
         SET title = 'HN Renamed', poll_interval = 45, last_polled_at = ?, last_error = 'timeout',
             consecutive_failures = 1, hlc = ?
         WHERE id = ?",
    )
    .bind(now + SignedDuration::from_secs(2))
    .bind(hlc(now_ms + 2_000, 1, "server"))
    .bind(&board.id)
    .execute(db.pool())
    .await
    .unwrap();

    let (board_seq_after, snap_seq_after): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, snapshot_sync_seq FROM boards WHERE id = ?")
            .bind(&board.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(board_seq_after > seq1);
    assert_eq!(snap_seq_after, snap_seq_before);

    // Probe excludes `board_items` bytes on delta pull.
    let delta_probe: Vec<(i64, i64)> = bind_probe_outgoing_candidates(
        sqlx::query_as(PROBE_OUTGOING_CANDIDATES_SQL),
        seq1,
        seq1,
        100,
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    let delta_est = delta_probe
        .iter()
        .find(|(seq, _)| *seq == board_seq_after)
        .map(|(_, bytes)| *bytes)
        .unwrap();
    assert_eq!(delta_est, 512, "delta probe must exclude unchanged board_items bytes");

    let init_probe: Vec<(i64, i64)> =
        bind_probe_outgoing_candidates(sqlx::query_as(PROBE_OUTGOING_CANDIDATES_SQL), 0, 0, 100)
            .fetch_all(db.pool())
            .await
            .unwrap();
    let init_est = init_probe
        .iter()
        .find(|(seq, _)| *seq == board_seq_after)
        .map(|(_, bytes)| *bytes)
        .unwrap();
    assert!(init_est > 12_000, "initial probe must include board_items bytes: {init_est}");

    // Delta pull omits `snapshot_items`.
    let (meta_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-board".to_owned(),
            since_seq: seq1,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_meta = meta_delta.boards.iter().find(|b| b.id == board.id).unwrap();
    assert_eq!(b_meta.title, "HN Renamed");
    assert!(b_meta.snapshot_items.is_none(), "metadata/telemetry delta must omit snapshot_items");
    let seq2 = meta_delta.sync_seq;

    // 3. Advancing `snapshot_hlc` bumps `snapshot_sync_seq` -> delta includes `snapshot_items`.
    sqlx::query("UPDATE boards SET snapshot_hlc = ? WHERE id = ?")
        .bind(hlc(now_ms + 3_000, 1, "server"))
        .bind(&board.id)
        .execute(db.pool())
        .await
        .unwrap();
    let (snap_delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-board".to_owned(),
            since_seq: seq2,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_snap = snap_delta.boards.iter().find(|b| b.id == board.id).unwrap();
    assert_eq!(b_snap.snapshot_items.as_ref().map(Vec::len), Some(2));

    // 4. Multi-page initial sync for a brand-new peer still includes `snapshot_items` on Page 2+
    // even after another telemetry-only bump places the board on the last page.
    let _extra = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Ordering Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query("UPDATE boards SET consecutive_failures = 2 WHERE id = ?")
        .bind(&board.id)
        .execute(db.pool())
        .await
        .unwrap();

    let mut since = 0_i64;
    let mut got_snapshot_len = None;
    let mut pages = 0usize;
    loop {
        pages += 1;
        let (resp, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "board-mp-peer".to_owned(),
                    since_seq: since,
                    ..PeerSyncRequest::default()
                },
                1,
            )
            .await
            .unwrap();
        if let Some(b) = resp.boards.iter().find(|b| b.id == board.id)
            && let Some(items) = &b.snapshot_items
        {
            got_snapshot_len = Some(items.len());
        }
        since = resp.sync_seq;
        if !resp.has_more {
            break;
        }
        assert!(pages < 30, "board pagination did not converge");
    }
    assert!(pages >= 2);
    assert_eq!(got_snapshot_len, Some(2));
}

#[tokio::test]
async fn test_omit_unchanged_echo_clean_push_all_tables_and_legacy_false() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    // Establish peer cursor > 0.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-clean".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let mut cursor = init_resp.sync_seq;

    // 1. Default `omit_unchanged_echo = false` echoes clean upload back.
    let legacy_id = "aaaaaaaa-1111-4111-8111-111111111111";
    let (legacy_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-clean".to_owned(),
            since_seq: cursor,
            omit_unchanged_echo: false,
            entries: vec![base_entry(
                legacy_id,
                EntryKind::Book,
                "Legacy Echo Book",
                now,
                &hlc(now_ms, 1, "peer-clean"),
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(legacy_resp.entries.iter().any(|e| e.id == legacy_id));
    cursor = legacy_resp.sync_seq;

    // 2. Clean push across ALL 8 sync tables with `omit_unchanged_echo = true`.
    let book_id = "bbbbbbbb-2222-4222-8222-222222222222";
    let list_id = "cccccccc-3333-4333-8333-333333333333";
    let tag_name = "Rust";
    let tag_id = deterministic_tag_id(tag_name);
    let feed_url = "https://blog.example.org/rss.xml";
    let feed_id = deterministic_feed_id(feed_url);
    let log_id = "dddddddd-4444-4444-8444-444444444444";
    let comp_ordering = vec![vec![book_id.to_owned()], vec![legacy_id.to_owned()]];
    let comp_id = deterministic_comparison_id(None, now_ms, &comp_ordering);
    let board_spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::New);
    let board_id = deterministic_board_id(board_spec.adapter_type.as_str(), &board_spec.source_key);
    let board_url = canonicalize_sync_url(&board_spec.source_url);

    let mut list_rec = base_entry(
        list_id,
        EntryKind::Collection,
        "Clean Reading List",
        now,
        &hlc(now_ms, 2, "peer-clean"),
    );
    list_rec.collection_spec = Some(SyncCollectionSpec {
        slug: Some("clean-reading-list".to_owned()),
        role: CollectionRole::List,
        rule_json: None,
        color: Some("#336699".to_owned()),
    });

    let mut tag_rec =
        base_entry(&tag_id, EntryKind::Collection, tag_name, now, &hlc(now_ms, 3, "peer-clean"));
    tag_rec.collection_spec = Some(SyncCollectionSpec {
        slug: Some("tag:rust".to_owned()),
        role: CollectionRole::Tag,
        rule_json: None,
        color: Some("#aa5500".to_owned()),
    });

    let mut feed_rec = base_entry(
        &feed_id,
        EntryKind::Publication,
        "Example Blog",
        now,
        &hlc(now_ms, 4, "peer-clean"),
    );
    feed_rec.feed_source = Some(SyncFeedSource {
        feed_url: feed_url.to_owned(),
        source_type: FeedType::Rss,
        feed_title: Some("Example Blog".to_owned()),
        site_url: Some("https://blog.example.org/".to_owned()),
        language: Some("en".to_owned()),
        poll_interval: 60,
        is_active: true,
        include_shorts: false,
        fetch_full_content: false,
        show_in_inbox: Some(true),
        auto_download_episodes: Some(false),
        custom_playback_speed: None,
        skip_intro_secs: Some(0),
        skip_ending_secs: Some(0),
        skip_silence: None,
        volume_boost: Some("default".to_owned()),
        new_episodes_action: Some(NewEpisodesAction::default()),
        include_filter: Some(String::new()),
        exclude_filter: Some(String::new()),
        min_duration_secs: None,
        last_polled_at: None,
        last_polled_by: None,
        last_error: None,
        last_error_by: None,
        consecutive_failures: 0,
        hlc: hlc(now_ms, 4, "peer-clean"),
    });

    let mut book_rec =
        base_entry(book_id, EntryKind::Book, "Clean Book", now, &hlc(now_ms, 5, "peer-clean"));
    book_rec.state = Some(SyncEntryState {
        inbox_state: InboxState::Unread,
        read_at: None,
        progress: 0.0,
        interaction_updated_at: Some(now),
        hlc: hlc(now_ms, 5, "peer-clean"),
    });

    let board_rec = SyncBoardRecord {
        id: board_id.clone(),
        adapter_type: board_spec.adapter_type,
        source_key: board_spec.source_key,
        source_url: board_url,
        source_config_json: board_spec.source_config_json,
        title: "HN New".to_owned(),
        order_mode: board_spec.default_order_mode,
        poll_interval: 30,
        is_active: true,
        last_polled_at: None,
        last_polled_by: None,
        last_error: None,
        last_error_by: None,
        consecutive_failures: 0,
        snapshot_fetched_at: Some(now),
        snapshot_hlc: hlc(now_ms, 6, "peer-clean"),
        created_at: now,
        updated_at: now,
        hlc: hlc(now_ms, 6, "peer-clean"),
        snapshot_items: Some(vec![SyncBoardItemRecord {
            external_id: "hn-900".to_owned(),
            rank: 1,
            title: "Clean Board Story".to_owned(),
            url: "https://example.org/board-story".to_owned(),
            discussion_url: Some("https://news.ycombinator.com/item?id=900".to_owned()),
            author: Some("alice".to_owned()),
            domain: Some("example.org".to_owned()),
            published_at: Some(now),
            score: Some(42),
            comment_count: Some(7),
            summary: Some("Short excerpt".to_owned()),
            self_text_html: None,
            metadata_json: "{}".to_owned(),
            fetched_at: now,
        }]),
    };

    let (clean_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-clean".to_owned(),
            since_seq: cursor,
            omit_unchanged_echo: true,
            entries: vec![list_rec, tag_rec, feed_rec, book_rec.clone()],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: list_id.to_owned(),
                entry_id: book_id.to_owned(),
                position: Some(1.0),
                added_at: now,
                hlc: hlc(now_ms, 7, "peer-clean"),
            }],
            collection_generators: vec![SyncCollectionGeneratorRecord {
                collection_id: list_id.to_owned(),
                enabled: true,
                current_entry_id: Some(book_id.to_owned()),
                drawn_at: Some(now),
                updated_at: now,
                hlc: hlc(now_ms, 8, "peer-clean"),
            }],
            consumption_log: vec![SyncConsumptionLogRecord {
                id: log_id.to_owned(),
                entry_id: book_id.to_owned(),
                ts: now,
                status: ConsumptionStatus::Started,
                notes: Some("Chapter 1".to_owned()),
                created_at: Some(now),
                hlc: hlc(now_ms, 9, "peer-clean"),
            }],
            comparisons: vec![SyncComparisonRecord {
                id: comp_id,
                ts: now,
                scope_collection_id: None,
                ordering: comp_ordering,
                created_at: Some(now),
                hlc: hlc(now_ms, 10, "peer-clean"),
            }],
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Comparison,
                natural_key: "comp-deleted-elsewhere".to_owned(),
                deleted_at: now,
                hlc: hlc(now_ms, 11, "peer-clean"),
            }],
            boards: vec![board_rec],
            board_item_states: vec![SyncBoardItemStateRecord {
                board_id: board_id.clone(),
                external_id: "hn-900".to_owned(),
                seen_at: Some(now),
                dismissed_at: None,
                last_seen_in_snapshot_at: now,
                updated_at: now,
                hlc: hlc(now_ms, 12, "peer-clean"),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(clean_resp.entries.is_empty(), "entries echoed: {:?}", clean_resp.entries);
    assert!(clean_resp.collection_entries.is_empty());
    assert!(clean_resp.collection_generators.is_empty());
    assert!(clean_resp.consumption_log.is_empty());
    assert!(clean_resp.comparisons.is_empty());
    assert_eq!(clean_resp.tombstones, Vec::<SyncTombstone>::new());
    assert!(clean_resp.boards.is_empty());
    assert!(clean_resp.board_item_states.is_empty());
    assert!(!clean_resp.has_more);
    assert_eq!(clean_resp.sync_seq, current_seq(&db).await);
    assert!(clean_resp.collection_memberships_digest.is_some());
    cursor = clean_resp.sync_seq;

    // 3. State-only update on already-synced entry with `omit_unchanged_echo = true` returns empty delta.
    let mut book_state_update = book_rec;
    book_state_update.state = Some(SyncEntryState {
        inbox_state: InboxState::Dismissed,
        read_at: Some(now + SignedDuration::from_secs(2)),
        progress: 1.0,
        interaction_updated_at: Some(now + SignedDuration::from_secs(2)),
        hlc: hlc(now_ms + 2_000, 1, "peer-clean"),
    });
    let (state_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-clean".to_owned(),
            since_seq: cursor,
            omit_unchanged_echo: true,
            entries: vec![book_state_update],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(state_resp.entries.is_empty());
    assert!(!state_resp.has_more);
    assert_eq!(state_resp.sync_seq, current_seq(&db).await);
    cursor = state_resp.sync_seq;

    // 4. Large clean push exceeding `max_page_changes = 2` advances past all clean pages in 1 response.
    let bulk_entries: Vec<SyncEntryRecord> = (1..=5)
        .map(|i| {
            base_entry(
                &format!("eeeeeeee-5555-4555-8555-55555555550{i}"),
                EntryKind::Book,
                &format!("Bulk Clean Book {i}"),
                now,
                &hlc(now_ms + 3_000, i, "peer-clean"),
            )
        })
        .collect();
    let (bulk_resp, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "peer-clean".to_owned(),
                since_seq: cursor,
                omit_unchanged_echo: true,
                entries: bulk_entries,
                ..PeerSyncRequest::default()
            },
            2,
        )
        .await
        .unwrap();
    assert!(bulk_resp.entries.is_empty());
    assert!(!bulk_resp.has_more);
    assert_eq!(bulk_resp.sync_seq, current_seq(&db).await);
    assert!(bulk_resp.collection_memberships_digest.is_some());
}

#[tokio::test]
async fn test_omit_unchanged_echo_never_drops_conflicts_remaps_side_effects_or_concurrent_writes() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(30)).trunc_millis();
    let now_ms = now.timestamp_millis();

    // Seed baseline entries for conflict, metadata merge, ID remap, tombstone, parent auto-log,
    // generator auto-advance, and concurrent peer writes.
    let e_conflict = "10000000-0000-4000-8000-000000000001";
    let e_meta = "10000000-0000-4000-8000-000000000002";
    let e_doi = "10000000-0000-4000-8000-000000000003";
    let e_shared = "10000000-0000-4000-8000-000000000004";
    let e_tomb = "10000000-0000-4000-8000-000000000005";
    let e_pod = "10000000-0000-4000-8000-000000000006";
    let e_ep = "10000000-0000-4000-8000-000000000007";
    let e_gen_list = "10000000-0000-4000-8000-000000000008";
    let e_gen_a = "10000000-0000-4000-8000-000000000009";
    let e_gen_b = "10000000-0000-4000-8000-000000000010";
    let e_merge_dup = "10000000-0000-4000-8000-000000000011";
    let e_merge_canon = "10000000-0000-4000-8000-000000000012";

    {
        let mut tx = db.begin_write().await.unwrap();
        for (id, kind, title, meta_json, entry_hlc) in [
            (e_conflict, "book", "Server Winning Title", "{}", hlc(now_ms + 10_000, 1, "server")),
            (
                e_meta,
                "article",
                "Discussion Article",
                r#"{"discussions":[{"url":"https://a.example/1","source":"hn"}]}"#,
                hlc(now_ms, 1, "server"),
            ),
            (e_doi, "paper", "Canonical DOI Paper", "{}", hlc(now_ms, 1, "server")),
            (e_shared, "article", "Shared Article", "{}", hlc(now_ms, 1, "server")),
            (e_pod, "podcast", "Parent Podcast", "{}", hlc(now_ms, 1, "server")),
            (e_ep, "podcast_episode", "Episode One", "{}", hlc(now_ms, 1, "server")),
            (e_gen_list, "collection", "Gen List", "{}", hlc(now_ms, 1, "server")),
            (e_gen_a, "book", "Gen Book A", "{}", hlc(now_ms, 1, "server")),
            (e_gen_b, "book", "Gen Book B", "{}", hlc(now_ms, 1, "server")),
            (e_merge_dup, "book", "Dup Book", "{}", hlc(now_ms, 1, "server")),
            (e_merge_canon, "book", "Canon Book", "{}", hlc(now_ms, 1, "server")),
        ] {
            sqlx::query(
                "INSERT INTO entries (id, kind, title, metadata_json, created_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?, ?)",
            )
            .bind(id)
            .bind(kind)
            .bind(title)
            .bind(meta_json)
            .bind(now)
            .bind(now)
            .bind(entry_hlc)
            .execute(tx.conn())
            .await
            .unwrap();
        }
        sqlx::query(
            "INSERT INTO entry_identifiers (entry_id, scheme, value) VALUES (?, 'doi', '10.1000/xyz')",
        )
        .bind(e_doi)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES (?, 'gen-list', 'list')",
        )
        .bind(e_gen_list)
        .execute(tx.conn())
        .await
        .unwrap();
        for (cid, eid) in [(e_pod, e_ep), (e_gen_list, e_gen_a), (e_gen_list, e_gen_b)] {
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
                 VALUES (?, ?, ?, ?)",
            )
            .bind(cid)
            .bind(eid)
            .bind(now)
            .bind(hlc(now_ms, 1, "server"))
            .execute(tx.conn())
            .await
            .unwrap();
        }
        sqlx::query(
            "INSERT INTO collection_generators (collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc)
             VALUES (?, 1, ?, ?, ?, ?)",
        )
        .bind(e_gen_list)
        .bind(e_gen_a)
        .bind(now)
        .bind(now)
        .bind(hlc(now_ms, 1, "server"))
        .execute(tx.conn())
        .await
        .unwrap();
        SyncRepo::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::Entry,
            e_tomb,
            now,
            &hlc(now_ms + 10_000, 1, "server"),
        )
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    // Peer A catches up to baseline.
    let (init_a, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let peer_a_seq = init_a.sync_seq;

    // Concurrent Peer B writes BEFORE Peer A's push:
    //  1) Creates brand-new `e_other`
    //  2) Updates `entry_state` on `e_shared` (bumping `e_shared.sync_seq > peer_a_seq`)
    let e_other = "20000000-0000-4000-8000-000000000001";
    let (peer_b_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: peer_a_seq,
            entries: vec![
                base_entry(
                    e_other,
                    EntryKind::Book,
                    "Other Peer Book",
                    now,
                    &hlc(now_ms + 1_000, 1, "peer-b"),
                ),
                SyncEntryRecord {
                    state: Some(SyncEntryState {
                        inbox_state: InboxState::Dismissed,
                        read_at: Some(now + SignedDuration::from_secs(1)),
                        progress: 0.8,
                        interaction_updated_at: Some(now + SignedDuration::from_secs(1)),
                        hlc: hlc(now_ms + 1_000, 2, "peer-b"),
                    }),
                    ..base_entry(
                        e_shared,
                        EntryKind::Article,
                        "Shared Article",
                        now,
                        &hlc(now_ms, 1, "server"),
                    )
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(peer_b_resp.sync_seq > peer_a_seq);

    // Now Peer A pushes from `since_seq = peer_a_seq` with `omit_unchanged_echo = true`:
    let e_clean_a = "30000000-0000-4000-8000-000000000001";
    let e_sanitized = "30000000-0000-4000-8000-000000000002";
    let e_doi_alias = "30000000-0000-4000-8000-000000000003";

    let mut meta_inc = base_entry(
        e_meta,
        EntryKind::Article,
        "Discussion Article",
        now,
        &hlc(now_ms + 2_000, 1, "peer-a"),
    );
    meta_inc.metadata = Some(json!({
        "discussions": [{"url": "https://b.example/2", "source": "lobsters"}]
    }));

    let mut doi_inc = base_entry(
        e_doi_alias,
        EntryKind::Paper,
        "Canonical DOI Paper",
        now,
        &hlc(now_ms + 2_000, 2, "peer-a"),
    );
    doi_inc.identifiers =
        vec![EntryIdentifier { scheme: "doi".to_owned(), value: "10.1000/xyz".to_owned() }];

    let mut merge_rec = base_entry(
        e_merge_dup,
        EntryKind::Book,
        "Dup Book",
        now,
        &hlc(now_ms + 2_000, 3, "peer-a"),
    );
    merge_rec.merged_into_id = Some(e_merge_canon.to_owned());

    let mut prepared_entries = vec![
        // Clean brand-new entry -> SHOULD be suppressed!
        PreparedSyncEntry::from_pre_cleaned_record(base_entry(
            e_clean_a,
            EntryKind::Book,
            "Peer A Clean Book",
            now,
            &hlc(now_ms + 2_000, 4, "peer-a"),
        )),
        // Server LWW win (older HLC than server's +10_000) + triggers state write so sync_seq bumps
        PreparedSyncEntry::from_pre_cleaned_record(SyncEntryRecord {
            state: Some(SyncEntryState {
                inbox_state: InboxState::Unread,
                read_at: None,
                progress: 0.1,
                interaction_updated_at: Some(now),
                hlc: hlc(now_ms + 2_000, 5, "peer-a"),
            }),
            ..base_entry(
                e_conflict,
                EntryKind::Book,
                "Peer Stale Title",
                now,
                &hlc(now_ms + 1_000, 1, "peer-a"),
            )
        }),
        // Metadata discussion merge -> differs from incoming -> MUST be echoed!
        PreparedSyncEntry::from_pre_cleaned_record(meta_inc),
        // ID remap via DOI -> remaps onto `e_doi` -> MUST be echoed!
        PreparedSyncEntry::from_pre_cleaned_record(doi_inc),
        // Shared entry concurrently updated by Peer B -> Peer A updates title without `state` ->
        // MUST be echoed so Peer A receives Peer B's `entry_state`!
        PreparedSyncEntry::from_pre_cleaned_record(base_entry(
            e_shared,
            EntryKind::Article,
            "Shared Article Renamed By A",
            now,
            &hlc(now_ms + 2_000, 6, "peer-a"),
        )),
        // Tombstone-suppressed entry -> must NOT resurrect!
        PreparedSyncEntry::from_pre_cleaned_record(base_entry(
            e_tomb,
            EntryKind::Book,
            "Resurrected Tomb",
            now,
            &hlc(now_ms + 1_000, 1, "peer-a"),
        )),
        // Pass 2 merge redirect -> MUST be echoed!
        PreparedSyncEntry::from_pre_cleaned_record(merge_rec),
    ];
    // Server-modified prepared entry -> MUST be echoed!
    let mut prep_sanitized = PreparedSyncEntry::from_pre_cleaned_record(base_entry(
        e_sanitized,
        EntryKind::Book,
        "Sanitized Book",
        now,
        &hlc(now_ms + 2_000, 7, "peer-a"),
    ));
    prep_sanitized.server_modified = true;
    prepared_entries.push(prep_sanitized);

    let (resp, _) = db
        .sync()
        .merge_peer_state_prepared(
            &PeerSyncRequest {
                peer_id: "peer-a".to_owned(),
                since_seq: peer_a_seq,
                omit_unchanged_echo: true,
                consumption_log: vec![
                    // Consuming episode engages parent podcast -> synthesizes parent auto-log!
                    SyncConsumptionLogRecord {
                        id: "log-ep-consume".to_owned(),
                        entry_id: e_ep.to_owned(),
                        ts: now + SignedDuration::from_secs(2),
                        status: ConsumptionStatus::Consumed,
                        notes: None,
                        created_at: Some(now + SignedDuration::from_secs(2)),
                        hlc: hlc(now_ms + 2_000, 8, "peer-a"),
                    },
                    // Consuming `e_gen_a` triggers server auto-advance of `e_gen_list` generator!
                    SyncConsumptionLogRecord {
                        id: "log-gen-consume".to_owned(),
                        entry_id: e_gen_a.to_owned(),
                        ts: now + SignedDuration::from_secs(2),
                        status: ConsumptionStatus::Consumed,
                        notes: None,
                        created_at: Some(now + SignedDuration::from_secs(2)),
                        hlc: hlc(now_ms + 2_000, 9, "peer-a"),
                    },
                ],
                ..PeerSyncRequest::default()
            },
            &prepared_entries,
            &[],
        )
        .await
        .unwrap();

    let returned_entry_ids: std::collections::HashSet<&str> =
        resp.entries.iter().map(|e| e.id.as_str()).collect();
    assert!(!returned_entry_ids.contains(e_clean_a), "clean brand-new entry should be suppressed");
    assert!(returned_entry_ids.contains(e_other), "concurrent peer-b entry must be returned");
    assert!(returned_entry_ids.contains(e_conflict), "LWW server-winning entry must be echoed");
    assert!(returned_entry_ids.contains(e_meta), "merged discussions entry must be echoed");
    assert!(returned_entry_ids.contains(e_doi), "DOI-remapped entry must be echoed");
    assert!(
        returned_entry_ids.contains(e_shared),
        "concurrently-updated shared entry must be echoed"
    );
    let shared_out = resp.entries.iter().find(|e| e.id == e_shared).unwrap();
    assert_eq!(shared_out.state.as_ref().unwrap().inbox_state, InboxState::Dismissed);
    assert!(returned_entry_ids.contains(e_merge_dup), "merge redirect must be echoed");
    assert!(returned_entry_ids.contains(e_sanitized), "server_modified entry must be echoed");
    assert!(!returned_entry_ids.contains(e_tomb), "tombstoned entry must remain suppressed");

    let parent_auto_id = deterministic_auto_consumption_log_id(e_pod);
    assert!(
        resp.consumption_log.iter().any(|l| l.id == parent_auto_id),
        "server-synthesized parent auto-log must be returned"
    );
    assert!(
        resp.collection_generators.iter().any(
            |g| g.collection_id == e_gen_list && g.current_entry_id.as_deref() == Some(e_gen_b)
        ),
        "server auto-advanced generator must be returned"
    );
}

#[tokio::test]
async fn test_repair_collection_memberships_targeted_lock_free_merges_tombstones_and_security() {
    let temp_dir = tempdir().unwrap();
    let db = Db::connect(&temp_dir.path().join("repair-test.db")).await.unwrap();
    let now = UtcDateTime::now() - SignedDuration::from_secs(10);
    let now_ms = now.timestamp_millis();

    let list1 = db
        .catalog()
        .create_manual_collection("Repair List 1", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let list2 = db
        .catalog()
        .create_manual_collection("Repair List 2", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    let e1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Live Member".to_owned(),
            url: Some("https://example.org/live-member".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Live member body</p>', 'article')",
    )
    .bind(&e1.id)
    .execute(db.pool())
    .await
    .unwrap();
    db.catalog().add_collection_entry(&list1.id, &e1.id, Some(1.0)).await.unwrap();

    // Active generator on `list1` drawing `e1`, plus tombstoned generator on `list2`.
    sqlx::query(
        "INSERT INTO collection_generators (collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc)
         VALUES (?, 1, ?, ?, ?, ?)",
    )
    .bind(&list1.id)
    .bind(&e1.id)
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();
    {
        let mut tx = db.begin_write().await.unwrap();
        SyncRepo::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::CollectionGenerator,
            &list2.id,
            now,
            &hlc(now_ms, 2, "server"),
        )
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    // Merged duplicate `e_dup -> e_canon` with full content on `e_canon`.
    let e_canon = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Canonical Work".to_owned(),
            url: Some("https://example.org/canon-work".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Canonical body</p>', 'article')",
    )
    .bind(&e_canon.id)
    .execute(db.pool())
    .await
    .unwrap();
    let e_dup = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Duplicate Work".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().merge_entries(&e_dup.id, &e_canon.id).await.unwrap();

    // Tombstoned membership and tombstoned entry.
    let e_removed = "removed-entry-id";
    let e_deleted = "deleted-entry-id";
    {
        let mut tx = db.begin_write().await.unwrap();
        SyncRepo::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::CollectionEntry,
            &collection_entry_natural_key(&list1.id, e_removed),
            now,
            &hlc(now_ms, 3, "server"),
        )
        .await
        .unwrap();
        SyncRepo::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::Entry,
            e_deleted,
            now,
            &hlc(now_ms, 4, "server"),
        )
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    // Private feed & pure-private-feed entry (must NEVER leak via repair).
    let priv_url = Url::parse("http://127.0.0.1/repair-private.xml").unwrap();
    let priv_feed =
        db.feeds().create(FeedType::Rss, &priv_url, Some("Private Feed"), None).await.unwrap();
    let priv_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Secret Private Entry".to_owned(),
            url: Some("https://example.org/secret-private".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&priv_feed.id)
    .bind(&priv_entry.id)
    .bind(now)
    .bind(hlc(now_ms, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // Dynamic collection (must NEVER leak via repair).
    let dyn_col_id = "dyn-repair-col";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'collection', 'Dynamic Col', ?, ?, ?)",
    )
    .bind(dyn_col_id)
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 5, "server"))
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES (?, 'dyn-repair', 'list', '{\"kind\":\"article\"}')",
    )
    .bind(dyn_col_id)
    .execute(db.pool())
    .await
    .unwrap();

    // Execute repair WHILE holding an active WriteTx to prove lock-free ReadTx execution!
    let held_write = db.begin_write().await.unwrap();
    let resp = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        db.sync().repair_collection_memberships(&SyncMembershipRepairRequest {
            pairs: vec![
                SyncMembershipRepairPair {
                    collection_id: list1.id.clone(),
                    entry_id: e1.id.clone(),
                },
                SyncMembershipRepairPair {
                    collection_id: list1.id.clone(),
                    entry_id: e_dup.id.clone(),
                },
                SyncMembershipRepairPair {
                    collection_id: list1.id.clone(),
                    entry_id: e_removed.to_owned(),
                },
                SyncMembershipRepairPair {
                    collection_id: list1.id.clone(),
                    entry_id: e_deleted.to_owned(),
                },
                SyncMembershipRepairPair {
                    collection_id: priv_feed.id.clone(),
                    entry_id: priv_entry.id.clone(),
                },
                SyncMembershipRepairPair {
                    collection_id: list1.id.clone(),
                    entry_id: priv_entry.id.clone(),
                },
                SyncMembershipRepairPair {
                    collection_id: dyn_col_id.to_owned(),
                    entry_id: e1.id.clone(),
                },
            ],
            generator_collection_ids: vec![
                list1.id.clone(),
                list2.id.clone(),
                priv_feed.id.clone(),
            ],
        }),
    )
    .await
    .expect("repair_collection_memberships must execute lock-free")
    .unwrap();
    held_write.commit().await.unwrap();

    // Live membership + full content
    assert_eq!(resp.collection_entries.len(), 1);
    assert_eq!(resp.collection_entries[0].collection_id, list1.id);
    assert_eq!(resp.collection_entries[0].entry_id, e1.id);
    let out_e1 = resp.entries.iter().find(|e| e.id == e1.id).unwrap();
    assert_eq!(
        out_e1.content.as_ref().and_then(|c| c.content_html.as_deref()),
        Some("<p>Live member body</p>")
    );

    // Merge chain ordered targets-first with full content on canonical target
    let canon_pos = resp.entries.iter().position(|e| e.id == e_canon.id).unwrap();
    let dup_pos = resp.entries.iter().position(|e| e.id == e_dup.id).unwrap();
    assert!(canon_pos < dup_pos, "merge target must precede duplicate");
    assert_eq!(
        resp.entries[canon_pos].content.as_ref().and_then(|c| c.content_html.as_deref()),
        Some("<p>Canonical body</p>")
    );

    // Live generator
    assert_eq!(resp.collection_generators.len(), 1);
    assert_eq!(resp.collection_generators[0].collection_id, list1.id);
    assert_eq!(resp.collection_generators[0].current_entry_id.as_deref(), Some(e1.id.as_str()));

    // Tombstones
    assert!(resp.tombstones.iter().any(|t| {
        t.entity_type == ActivityEntityType::CollectionEntry
            && t.natural_key == collection_entry_natural_key(&list1.id, e_removed)
    }));
    assert!(
        resp.tombstones
            .iter()
            .any(|t| t.entity_type == ActivityEntityType::Entry && t.natural_key == e_deleted)
    );
    assert!(resp.tombstones.iter().any(|t| {
        t.entity_type == ActivityEntityType::CollectionGenerator && t.natural_key == list2.id
    }));

    // Security: private feed, pure-private entry, and dynamic collection excluded
    assert!(!resp.entries.iter().any(|e| e.id == priv_feed.id));
    assert!(!resp.entries.iter().any(|e| e.id == priv_entry.id));
    assert!(!resp.entries.iter().any(|e| e.id == dyn_col_id));

    // Bounds checks
    let over_pairs = db
        .sync()
        .repair_collection_memberships(&SyncMembershipRepairRequest {
            pairs: (0..=MAX_REPAIR_PAIRS)
                .map(|i| SyncMembershipRepairPair {
                    collection_id: format!("c-{i}"),
                    entry_id: format!("e-{i}"),
                })
                .collect(),
            generator_collection_ids: Vec::new(),
        })
        .await;
    assert!(matches!(over_pairs, Err(DbError::InvalidInput(_))));

    let over_gens = db
        .sync()
        .repair_collection_memberships(&SyncMembershipRepairRequest {
            pairs: Vec::new(),
            generator_collection_ids: (0..=MAX_REPAIR_GENERATORS)
                .map(|i| format!("g-{i}"))
                .collect(),
        })
        .await;
    assert!(matches!(over_gens, Err(DbError::InvalidInput(_))));
}

#[tokio::test]
async fn test_migration_038_backfill_from_037_preserves_content_and_snapshot_seq() {
    let tmp = tempdir().unwrap();
    let db_path = tmp.path().join("mig038_backfill.db");
    let opts =
        SqliteConnectOptions::new().filename(&db_path).create_if_missing(true).foreign_keys(true);
    let pre_pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();

    // Apply migrations 001..=037 only.
    let mut migrator_pre38 = sqlx::migrate!("./migrations");
    migrator_pre38.migrations = std::borrow::Cow::Owned(
        migrator_pre38.migrations.iter().filter(|m| m.version <= 37).cloned().collect(),
    );
    migrator_pre38.run(&pre_pool).await.unwrap();

    let now = UtcDateTime::now() - SignedDuration::from_secs(10);
    let now_ms = now.timestamp_millis();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES ('e-with-html', 'article', 'With HTML', ?, ?, ?),
                ('e-with-media', 'podcast_episode', 'With Media', ?, ?, ?),
                ('e-no-content', 'book', 'No Content', ?, ?, ?)",
    )
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 1, "server"))
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 2, "server"))
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 3, "server"))
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('e-with-html', '<p>Seeded</p>', 'article')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
         VALUES ('enclosure:m1', 'e-with-media', 'audio', 'https://cdn.example.org/a.mp3', 120, ?)",
    )
    .bind(now)
    .execute(&pre_pool)
    .await
    .unwrap();

    sqlx::query(
        "INSERT INTO boards
         (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
          poll_interval, is_active, snapshot_hlc, created_at, updated_at, hlc)
         VALUES
         ('b-with-snap', 'hacker_news', 'top', 'https://news.ycombinator.com/news', '{}', 'Top', 'ranked', 30, 1, ?, ?, ?, ?),
         ('b-no-snap', 'hacker_news', 'new', 'https://news.ycombinator.com/newest', '{}', 'New', 'ranked', 30, 1, '', ?, ?, ?)",
    )
    .bind(hlc(now_ms, 4, "server"))
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 4, "server"))
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 5, "server"))
    .execute(&pre_pool)
    .await
    .unwrap();

    sqlx::query(
        "INSERT INTO peer_nodes (peer_id, device_name, network_tier, weight, last_seen_at)
         VALUES ('pre38-peer', 'Old Phone', 'wifi', 1.0, ?)",
    )
    .bind(now)
    .execute(&pre_pool)
    .await
    .unwrap();

    let seq_before_38: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(&pre_pool)
        .await
        .unwrap();
    pre_pool.close().await;

    // Now run full migrations including 038 via `Db::connect`.
    let db = Db::connect(&db_path).await.unwrap();
    let seq_after_38 = current_seq(&db).await;
    assert_eq!(seq_after_38, seq_before_38, "migration 038 backfill must not advance sync_clock");

    let (html_entry_seq, html_content_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = 'e-with-html'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(html_content_seq, html_entry_seq);
    assert!(html_content_seq > 0);

    let (media_entry_seq, media_content_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = 'e-with-media'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(media_content_seq, media_entry_seq);
    assert!(media_content_seq > 0);

    let (_, no_content_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = 'e-no-content'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(no_content_seq, 0);

    let (board_row_seq, board_snapshot_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, snapshot_sync_seq FROM boards WHERE id = 'b-with-snap'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(board_snapshot_seq, board_row_seq);
    assert!(board_snapshot_seq > 0);

    let (_, board_no_snap_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, snapshot_sync_seq FROM boards WHERE id = 'b-no-snap'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(board_no_snap_seq, 0);

    let (floor, target): (i64, i64) = sqlx::query_as(
        "SELECT paging_floor_seq, paging_target_seq FROM peer_nodes WHERE peer_id = 'pre38-peer'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!((floor, target), (0, 0));
}

#[tokio::test]
async fn test_private_feed_promotion_after_feed_deletion_and_private_to_public_url_update() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    let pub_list = db
        .catalog()
        .create_manual_collection("Promoted List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    // 1. Private feed deleted while member entry survives via catalog membership:
    //    `delete_feed_preserving_history_at_hlc_in_tx` must bump `sync_seq` + `content_sync_seq`.
    let del_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/del-priv.xml").unwrap(),
            Some("Del Priv"),
            None,
        )
        .await
        .unwrap();
    let del_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Saved Before Private Delete".to_owned(),
            url: Some("https://example.org/saved-before-priv-del".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Saved before delete</p>', 'article')",
    )
    .bind(&del_entry.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&del_feed.id)
    .bind(&del_entry.id)
    .bind(now)
    .bind(hlc(now_ms, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // 2. Private feed URL changed to public via `FeedRepo::update`.
    let upd_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/upd-priv.xml").unwrap(),
            Some("Upd Priv"),
            None,
        )
        .await
        .unwrap();
    let upd_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Made Public By Feed Update".to_owned(),
            url: Some("https://example.org/made-public-update".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Now public feed body</p>', 'article')",
    )
    .bind(&upd_entry.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&upd_feed.id)
    .bind(&upd_entry.id)
    .bind(now)
    .bind(hlc(now_ms, 2, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // 3. Private feed URL changed to public via incoming peer sync (`update_existing_feed_in_tx`).
    let sync_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/sync-priv.xml").unwrap(),
            Some("Sync Priv"),
            None,
        )
        .await
        .unwrap();
    let sync_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Made Public By Sync Update".to_owned(),
            url: Some("https://example.org/made-public-sync".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Synced public feed body</p>', 'article')",
    )
    .bind(&sync_entry.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&sync_feed.id)
    .bind(&sync_entry.id)
    .bind(now)
    .bind(hlc(now_ms, 3, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // 4. Private feed member promoted via `CatalogRepo::add_collection_entry` (no `entry_state` touch).
    let promo_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/promo-priv.xml").unwrap(),
            Some("Promo Priv"),
            None,
        )
        .await
        .unwrap();
    let promo_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Promoted Without State Touch".to_owned(),
            url: Some("https://example.org/promoted-no-state".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Promoted directly</p>', 'article')",
    )
    .bind(&promo_entry.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&promo_feed.id)
    .bind(&promo_entry.id)
    .bind(now)
    .bind(hlc(now_ms, 4, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // Peer syncs initially: none of the 4 pure private-feed entries are visible.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-priv-vis".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    for hidden_id in [&del_entry.id, &upd_entry.id, &sync_entry.id, &promo_entry.id] {
        assert!(
            !init_resp.entries.iter().any(|e| &e.id == hidden_id),
            "pure private entry {hidden_id} must be hidden initially"
        );
    }

    // Attach `del_entry` to `pub_list` via raw SQL (simulating pre-038 catalog link whose
    // `content_sync_seq` is still <= peer cursor), then advance peer cursor before feed deletion.
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&pub_list.id)
    .bind(&del_entry.id)
    .bind(now)
    .bind(hlc(now_ms + 500, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();
    let cursor = current_seq(&db).await;

    // Trigger all 4 visibility transitions:
    // (1) Delete `del_feed`
    assert!(db.feeds().delete(&del_feed.id).await.unwrap());
    // (2) Update `upd_feed` URL to public via `FeedRepo::update_with_options`
    let public_upd_url = Url::parse("https://public.example.org/now-public.xml").unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &upd_feed.id,
                UpdateFeedParams { url: Some(&public_upd_url), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    // (3) Update `sync_feed` URL to public via peer sync (`update_existing_feed_in_tx`).
    // Use an HLC strictly ahead of `db.feeds().create`'s `now_utc()` HLC so LWW applies the URL change.
    let sync_edit_hlc = hlc(UtcDateTime::now().timestamp_millis() + 5_000, 1, "peer-editor");
    let mut sync_feed_rec = base_entry(
        &sync_feed.id,
        EntryKind::Publication,
        "Synced Public Feed",
        now,
        &sync_edit_hlc,
    );
    sync_feed_rec.feed_source = Some(SyncFeedSource {
        feed_url: "https://public.example.org/synced-public.xml".to_owned(),
        source_type: FeedType::Rss,
        feed_title: Some("Synced Public Feed".to_owned()),
        hlc: sync_edit_hlc,
        ..SyncFeedSource::default()
    });
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-editor".to_owned(),
            since_seq: cursor,
            entries: vec![sync_feed_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    // (4) Promote `promo_entry` via `CatalogRepo::add_collection_entry` (no `entry_state` touch)
    db.catalog().add_collection_entry(&pub_list.id, &promo_entry.id, None).await.unwrap();

    // Delta pull from `cursor` must deliver ALL 4 entries WITH full `content_html`!
    let (delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-priv-vis".to_owned(),
            since_seq: cursor,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    for (expected_id, expected_html) in [
        (&del_entry.id, "<p>Saved before delete</p>"),
        (&upd_entry.id, "<p>Now public feed body</p>"),
        (&sync_entry.id, "<p>Synced public feed body</p>"),
        (&promo_entry.id, "<p>Promoted directly</p>"),
    ] {
        let got = delta
            .entries
            .iter()
            .find(|e| &e.id == expected_id)
            .unwrap_or_else(|| panic!("expected entry {expected_id} in delta"));
        assert_eq!(
            got.content.as_ref().and_then(|c| c.content_html.as_deref()),
            Some(expected_html),
            "entry {expected_id} lost content_html on visibility promotion"
        );
    }
}

#[tokio::test]
async fn test_omit_unchanged_echo_adversarial_negative_cases() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(30)).trunc_millis();
    let now_ms = now.timestamp_millis();

    // Seed baseline rows for adversarial checks:
    // - `owner_entry` owns DOI `10.1000/owned`
    // - `target_entry` exists without that DOI
    // - `audio_entry` has existing audio media with `duration = 600`
    // - `feed_existing` exists for telemetry normalization check
    // - `deleted_feed_id` survives in `entries` (deleted from `feed_sources`)
    // - `board_existing` exists with `snapshot_hlc = H_snap`
    // - `priv_entry` belongs to a non-public feed and has `entry_content`
    let owner_entry = "40000000-0000-4000-8000-000000000001";
    let target_entry = "40000000-0000-4000-8000-000000000002";
    let audio_entry = "40000000-0000-4000-8000-000000000003";
    let deleted_feed_url = "https://resub.example.org/feed.xml";
    let deleted_feed_id = deterministic_feed_id(deleted_feed_url);
    let existing_feed_url = "https://telemetry.example.org/feed.xml";
    let existing_feed_id = deterministic_feed_id(existing_feed_url);
    let board_spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Ask);
    let board_id = deterministic_board_id(board_spec.adapter_type.as_str(), &board_spec.source_key);
    let board_snap_hlc = hlc(now_ms, 10, "server");

    let priv_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/echo-priv.xml").unwrap(),
            Some("Echo Priv"),
            None,
        )
        .await
        .unwrap();
    let priv_entry = "40000000-0000-4000-8000-000000000004";
    let pub_list = db
        .catalog()
        .create_manual_collection("Echo Priv List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    {
        let mut tx = db.begin_write().await.unwrap();
        for (id, kind, title) in [
            (owner_entry, "paper", "DOI Owner"),
            (target_entry, "paper", "DOI Target"),
            (audio_entry, "podcast_episode", "Audio Episode"),
            (deleted_feed_id.as_str(), "publication", "Surviving Feed Entry"),
            (priv_entry, "article", "Private Collide Entry"),
        ] {
            sqlx::query(
                "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(id)
            .bind(kind)
            .bind(title)
            .bind(now)
            .bind(now)
            .bind(hlc(now_ms, 1, "server"))
            .execute(tx.conn())
            .await
            .unwrap();
        }
        sqlx::query(
            "INSERT INTO entry_identifiers (entry_id, scheme, value) VALUES (?, 'doi', '10.1000/owned')",
        )
        .bind(owner_entry)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p>Show notes</p>', 'audio'),
                    (?, '<p>Private server content</p>', 'article')",
        )
        .bind(audio_entry)
        .bind(priv_entry)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
             VALUES (?, ?, 'audio', 'https://cdn.example.org/ep1.mp3', 600, ?)",
        )
        .bind(deterministic_enclosure_media_id(audio_entry))
        .bind(audio_entry)
        .bind(now)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?), (?, ?, ?, ?)",
        )
        .bind(&priv_feed.id)
        .bind(priv_entry)
        .bind(now)
        .bind(hlc(now_ms, 2, "server"))
        .bind(&pub_list.id)
        .bind(priv_entry)
        .bind(now)
        .bind(hlc(now_ms, 3, "server"))
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO boards
             (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
              poll_interval, is_active, snapshot_fetched_at, snapshot_hlc, created_at, updated_at, hlc)
             VALUES (?, ?, ?, ?, ?, 'HN Ask', ?, 30, 1, ?, ?, ?, ?, ?)",
        )
        .bind(&board_id)
        .bind(board_spec.adapter_type)
        .bind(&board_spec.source_key)
        .bind(canonicalize_sync_url(&board_spec.source_url))
        .bind(&board_spec.source_config_json)
        .bind(board_spec.default_order_mode)
        .bind(now)
        .bind(&board_snap_hlc)
        .bind(now)
        .bind(now)
        .bind(hlc(now_ms, 10, "server"))
        .execute(tx.conn())
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }
    let _ = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse(existing_feed_url).unwrap(),
            Some("Telemetry Feed"),
            None,
        )
        .await
        .unwrap();

    // Peer catches up to baseline.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-neg".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let cursor = init_resp.sync_seq;

    // Build adversarial batch with `omit_unchanged_echo = true`:
    // (a1) Identifier collision owned by `owner_entry` pushed onto `target_entry`
    let mut rec_ident_collision = base_entry(
        target_entry,
        EntryKind::Paper,
        "DOI Target Updated",
        now,
        &hlc(now_ms + 2_000, 1, "peer-neg"),
    );
    rec_ident_collision.identifiers =
        vec![EntryIdentifier { scheme: "doi".to_owned(), value: "10.1000/owned".to_owned() }];

    // (a2) Unnormalized identifier scheme/value on brand-new entry
    let unnorm_ident_id = "40000000-0000-4000-8000-000000000005";
    let mut rec_unnorm_ident = base_entry(
        unnorm_ident_id,
        EntryKind::Paper,
        "Unnormalized Ident Paper",
        now,
        &hlc(now_ms + 2_000, 2, "peer-neg"),
    );
    rec_unnorm_ident.identifiers =
        vec![EntryIdentifier { scheme: "DOI".to_owned(), value: " 10.1000/UPPER ".to_owned() }];

    // (b1) Existing audio entry updated with `duration: None` (server COALESCE preserves 600!)
    let mut rec_audio_coalesce = base_entry(
        audio_entry,
        EntryKind::PodcastEpisode,
        "Audio Episode Updated",
        now,
        &hlc(now_ms + 2_000, 3, "peer-neg"),
    );
    rec_audio_coalesce.content = Some(SyncEntryContent {
        content_type: ContentType::Audio,
        content_html: Some("<p>Show notes</p>".to_owned()),
        audio_url: Some("https://cdn.example.org/ep2.mp3".to_owned()),
        video_url: None,
        duration: None,
    });

    // (b2) Brand-new Article with `duration: Some(300)` (dropped because not audio/video!)
    let article_dur_id = "40000000-0000-4000-8000-000000000006";
    let mut rec_article_dur = base_entry(
        article_dur_id,
        EntryKind::Article,
        "Article With Dropped Duration",
        now,
        &hlc(now_ms + 2_000, 4, "peer-neg"),
    );
    rec_article_dur.content = Some(SyncEntryContent {
        content_type: ContentType::Article,
        content_html: Some("<p>Body</p>".to_owned()),
        audio_url: None,
        video_url: None,
        duration: Some(300),
    });

    // (c) Feed update with raw telemetry normalization (`consecutive_failures: 3, last_error: None`).
    // Use an HLC strictly ahead of `db.feeds().create`'s `now_utc()` HLC so LWW wins cleanly and
    // only the raw telemetry normalization forces an echo back to the peer.
    let feed_telem_hlc = hlc(UtcDateTime::now().timestamp_millis() + 5_000, 5, "peer-neg");
    let mut rec_feed_telem = base_entry(
        &existing_feed_id,
        EntryKind::Publication,
        "Telemetry Feed",
        now,
        &feed_telem_hlc,
    );
    rec_feed_telem.feed_source = Some(SyncFeedSource {
        feed_url: existing_feed_url.to_owned(),
        source_type: FeedType::Rss,
        feed_title: Some("Telemetry Feed".to_owned()),
        poll_interval: 60,
        is_active: true,
        show_in_inbox: Some(true),
        auto_download_episodes: Some(false),
        skip_intro_secs: Some(0),
        skip_ending_secs: Some(0),
        volume_boost: Some("default".to_owned()),
        new_episodes_action: Some(NewEpisodesAction::default()),
        include_filter: Some(String::new()),
        exclude_filter: Some(String::new()),
        last_error: None,
        consecutive_failures: 3,
        hlc: feed_telem_hlc,
        ..SyncFeedSource::default()
    });

    // (d) Feed re-subscribe hitting surviving `entries` row (`deleted_feed_id`)
    let mut rec_feed_resub = base_entry(
        &deleted_feed_id,
        EntryKind::Publication,
        "Resubscribed Feed",
        now,
        &hlc(now_ms + 2_000, 6, "peer-neg"),
    );
    rec_feed_resub.feed_source = Some(SyncFeedSource {
        feed_url: deleted_feed_url.to_owned(),
        source_type: FeedType::Rss,
        feed_title: Some("Resubscribed Feed".to_owned()),
        poll_interval: 60,
        is_active: true,
        show_in_inbox: Some(true),
        auto_download_episodes: Some(false),
        skip_intro_secs: Some(0),
        skip_ending_secs: Some(0),
        volume_boost: Some("default".to_owned()),
        new_episodes_action: Some(NewEpisodesAction::default()),
        include_filter: Some(String::new()),
        exclude_filter: Some(String::new()),
        hlc: hlc(now_ms + 2_000, 6, "peer-neg"),
        ..SyncFeedSource::default()
    });

    // (e) Board with `snapshot_items: None` and mismatched `snapshot_hlc`
    let board_mismatch = SyncBoardRecord {
        id: board_id.clone(),
        adapter_type: board_spec.adapter_type,
        source_key: board_spec.source_key,
        source_url: canonicalize_sync_url(&board_spec.source_url),
        source_config_json: board_spec.source_config_json,
        title: "HN Ask Renamed".to_owned(),
        order_mode: board_spec.default_order_mode,
        poll_interval: 30,
        is_active: true,
        last_polled_at: None,
        last_polled_by: None,
        last_error: None,
        last_error_by: None,
        consecutive_failures: 0,
        snapshot_fetched_at: None,
        snapshot_hlc: String::new(),
        created_at: now,
        updated_at: now + SignedDuration::from_secs(2),
        hlc: hlc(now_ms + 2_000, 7, "peer-neg"),
        snapshot_items: None,
    };

    // (f) Duplicate PK in the same batch
    let dup_batch_id = "40000000-0000-4000-8000-000000000007";
    let rec_dup_1 = base_entry(
        dup_batch_id,
        EntryKind::Book,
        "Dup Batch 1",
        now,
        &hlc(now_ms + 2_000, 8, "peer-neg"),
    );
    let rec_dup_2 = base_entry(
        dup_batch_id,
        EntryKind::Book,
        "Dup Batch 2",
        now,
        &hlc(now_ms + 2_000, 9, "peer-neg"),
    );

    // (g) Private-feed collision without content payload
    let rec_priv_collide = base_entry(
        priv_entry,
        EntryKind::Article,
        "Private Collide Renamed",
        now,
        &hlc(now_ms + 2_000, 10, "peer-neg"),
    );

    // (h) Comparison with whitespace-only `scope_collection_id` normalized to `None`
    let blank_scope_ord = vec![vec![owner_entry.to_owned()], vec![target_entry.to_owned()]];
    let blank_scope_comp_id = deterministic_comparison_id(None, now_ms, &blank_scope_ord);
    let rec_blank_scope_comp = SyncComparisonRecord {
        id: blank_scope_comp_id.clone(),
        ts: now,
        scope_collection_id: Some("   ".to_owned()),
        ordering: blank_scope_ord,
        created_at: Some(now),
        hlc: hlc(now_ms + 2_000, 11, "peer-neg"),
    };

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-neg".to_owned(),
            since_seq: cursor,
            omit_unchanged_echo: true,
            entries: vec![
                rec_ident_collision,
                rec_unnorm_ident,
                rec_audio_coalesce,
                rec_article_dur,
                rec_feed_telem,
                rec_feed_resub,
                rec_dup_1,
                rec_dup_2,
                rec_priv_collide,
            ],
            comparisons: vec![rec_blank_scope_comp],
            boards: vec![board_mismatch],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let returned_ids: std::collections::HashSet<&str> =
        resp.entries.iter().map(|e| e.id.as_str()).collect();
    assert!(returned_ids.contains(target_entry), "identifier collision must be echoed");
    assert!(returned_ids.contains(unnorm_ident_id), "unnormalized identifier must be echoed");
    assert!(returned_ids.contains(audio_entry), "COALESCE duration preservation must be echoed");
    assert!(returned_ids.contains(article_dur_id), "dropped article duration must be echoed");
    assert!(
        returned_ids.contains(existing_feed_id.as_str()),
        "normalized feed telemetry must be echoed"
    );
    let echoed_feed = resp.entries.iter().find(|e| e.id == existing_feed_id).unwrap();
    assert_eq!(echoed_feed.feed_source.as_ref().unwrap().consecutive_failures, 0);
    assert!(
        returned_ids.contains(deleted_feed_id.as_str()),
        "feed re-subscribe hitting surviving entries row must be echoed"
    );
    assert!(returned_ids.contains(dup_batch_id), "duplicate PK in same batch must be echoed");
    assert!(returned_ids.contains(priv_entry), "private-feed collision must be echoed");
    let echoed_priv = resp.entries.iter().find(|e| e.id == priv_entry).unwrap();
    assert_eq!(
        echoed_priv.content.as_ref().and_then(|c| c.content_html.as_deref()),
        Some("<p>Private server content</p>")
    );
    assert!(
        resp.boards.iter().any(|b| b.id == board_id),
        "board with snapshot_items=None and mismatched snapshot_hlc must be echoed"
    );
    assert!(
        resp.comparisons.iter().any(|c| c.id == blank_scope_comp_id),
        "comparison with whitespace scope_collection_id normalized to None must be echoed"
    );

    // (i) Exact `cutoff_seq == filter.post_merge_seq` with concurrent write at `post_merge_seq + 1`
    // must advance past the empty clean page in a single response (Major 7 off-by-one regression).
    let pre_seq = current_seq(&db).await;
    let c1 = "40000000-0000-4000-8000-000000000021";
    let c2 = "40000000-0000-4000-8000-000000000022";
    let c3 = "40000000-0000-4000-8000-000000000023";
    for (idx, id) in [(1_u16, c1), (2, c2)] {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'book', 'Clean Window Book', ?, ?, ?)",
        )
        .bind(id)
        .bind(now)
        .bind(now)
        .bind(hlc(now_ms + 3_000, idx, "peer-neg"))
        .execute(db.pool())
        .await
        .unwrap();
    }
    let post_merge_seq = current_seq(&db).await;
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'book', 'Concurrent After Commit', ?, ?, ?)",
    )
    .bind(c3)
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms + 3_000, 3, "peer-other"))
    .execute(db.pool())
    .await
    .unwrap();
    let head_seq = current_seq(&db).await;
    assert_eq!(head_seq, post_merge_seq + 1);

    let mut clean = CleanEchoSkipSet::default();
    clean.insert_clean_entry(c1.to_owned());
    clean.insert_clean_entry(c2.to_owned());
    let filter = EchoSkipFilter { pre_merge_seq: pre_seq, post_merge_seq, clean };
    let boundary_resp = db
        .sync()
        .collect_peer_sync_response_with_options(OutgoingSyncOptions {
            requested_since_seq: pre_seq,
            max_page_changes: 2,
            page_budget: usize::MAX,
            server_hlc: hlc(now_ms + 4_000, 1, "server"),
            now,
            forced_reset_reason: None,
            peer_resync_min_retained_seq: 0,
            peer_paging_floor_seq: 0,
            peer_paging_target_seq: 0,
            echo_filter: Some(&filter),
        })
        .await
        .unwrap();
    assert!(!boundary_resp.has_more);
    assert_eq!(boundary_resp.sync_seq, head_seq);
    assert_eq!(boundary_resp.entries.len(), 1);
    assert_eq!(boundary_resp.entries[0].id, c3);
}

#[tokio::test]
async fn test_entry_media_reparent_and_equal_hlc_empty_board_snapshot_bumps() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    // (a) `entry_media` `entry_id` reparenting bumps `content_sync_seq` on BOTH entries.
    let src_ep = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Source Episode".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let dst_ep = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Target Episode".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Src</p>', 'audio'), (?, '<p>Dst</p>', 'audio')",
    )
    .bind(&src_ep.id)
    .bind(&dst_ep.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
         VALUES ('enclosure:reparent-1', ?, 'audio', 'https://cdn.example.org/reparent.mp3', 420, ?)",
    )
    .bind(&src_ep.id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();

    // (b) Equal-HLC empty-snapshot board hydration: board has `snapshot_hlc` & `snapshot_fetched_at`
    //     but 0 `board_items`.
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Show);
    let board_id = deterministic_board_id(spec.adapter_type.as_str(), &spec.source_key);
    let snap_hlc = hlc(now_ms, 5, "peer-hydrator");
    sqlx::query(
        "INSERT INTO boards
         (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
          poll_interval, is_active, snapshot_fetched_at, snapshot_hlc, created_at, updated_at, hlc)
         VALUES (?, ?, ?, ?, ?, 'HN Show', ?, 30, 1, ?, ?, ?, ?, ?)",
    )
    .bind(&board_id)
    .bind(spec.adapter_type)
    .bind(&spec.source_key)
    .bind(canonicalize_sync_url(&spec.source_url))
    .bind(&spec.source_config_json)
    .bind(spec.default_order_mode)
    .bind(now)
    .bind(&snap_hlc)
    .bind(now)
    .bind(now)
    .bind(hlc(now_ms, 5, "peer-hydrator"))
    .execute(db.pool())
    .await
    .unwrap();

    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-observer".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let cursor = init_resp.sync_seq;

    // Reparent `entry_media` from `src_ep` to `dst_ep`.
    sqlx::query("UPDATE entry_media SET entry_id = ? WHERE id = 'enclosure:reparent-1'")
        .bind(&dst_ep.id)
        .execute(db.pool())
        .await
        .unwrap();

    let (src_sync_seq, src_content_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
            .bind(&src_ep.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    let (dst_sync_seq, dst_content_seq): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
            .bind(&dst_ep.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(src_sync_seq > cursor && src_content_seq > cursor);
    assert!(dst_sync_seq > cursor && dst_content_seq > cursor);

    // Hydrate the empty board snapshot with the EXACT SAME `snapshot_hlc` and `snapshot_fetched_at`.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-hydrator".to_owned(),
            since_seq: cursor,
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: spec.adapter_type,
                source_key: spec.source_key,
                source_url: canonicalize_sync_url(&spec.source_url),
                source_config_json: spec.source_config_json,
                title: "HN Show".to_owned(),
                order_mode: spec.default_order_mode,
                poll_interval: 30,
                is_active: true,
                last_polled_at: None,
                last_polled_by: None,
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: Some(now),
                snapshot_hlc: snap_hlc,
                created_at: now,
                updated_at: now,
                hlc: hlc(now_ms, 5, "peer-hydrator"),
                snapshot_items: Some(vec![SyncBoardItemRecord {
                    external_id: "show-1".to_owned(),
                    rank: 1,
                    title: "Hydrated Show Item".to_owned(),
                    url: "https://example.org/show-1".to_owned(),
                    discussion_url: None,
                    author: None,
                    domain: Some("example.org".to_owned()),
                    published_at: Some(now),
                    score: Some(10),
                    comment_count: Some(2),
                    summary: None,
                    self_text_html: None,
                    metadata_json: "{}".to_owned(),
                    fetched_at: now,
                }]),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let (board_seq_after, board_snap_seq_after): (i64, i64) =
        sqlx::query_as("SELECT sync_seq, snapshot_sync_seq FROM boards WHERE id = ?")
            .bind(&board_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(board_seq_after > cursor);
    assert!(board_snap_seq_after > cursor);

    // Observer's delta pull receives BOTH reparented media AND hydrated board snapshot items!
    let (delta, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-observer".to_owned(),
            since_seq: cursor,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let dst_out = delta.entries.iter().find(|e| e.id == dst_ep.id).unwrap();
    assert_eq!(
        dst_out.content.as_ref().and_then(|c| c.audio_url.as_deref()),
        Some("https://cdn.example.org/reparent.mp3")
    );
    assert_eq!(dst_out.content.as_ref().and_then(|c| c.duration), Some(420));

    let board_out = delta.boards.iter().find(|b| b.id == board_id).unwrap();
    assert_eq!(board_out.snapshot_items.as_ref().map(Vec::len), Some(1));
}

#[tokio::test]
async fn test_pure_pull_multipage_paging_bounds_no_rehydration_and_reset_resets_floor() {
    let temp_dir = tempdir().unwrap();
    let db = Db::connect(&temp_dir.path().join("pure-pull-mp.db")).await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    // Seed a baseline entry before the peer's initial sync so `baseline_seq > 0`.
    let _baseline_entry = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Baseline Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Register peer cleanly at baseline.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-pure-mp".to_owned(),
            device_name: Some("Pure Phone".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(1.0),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let baseline_seq = init_resp.sync_seq;
    assert!(baseline_seq > 0, "baseline_seq must be > 0 to verify non-zero -> 0 reset transition");

    // Seed 3 new entries with content, then touch `entry_state` on #1 so its `sync_seq` lands on a
    // later page while its `content_sync_seq` sits before Page 1's cutoff.
    let mut new_ids = Vec::new();
    for idx in 1..=3 {
        let e = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: format!("Pure MP {idx}"),
                url: Some(format!("https://example.org/pure-mp-{idx}")),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'article')",
        )
        .bind(&e.id)
        .bind(format!("<p>Pure body {idx}</p>"))
        .execute(db.pool())
        .await
        .unwrap();
        new_ids.push(e.id);
    }
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'dismissed', 0.4, ?, ?)",
    )
    .bind(&new_ids[0])
    .bind(now)
    .bind(hlc(now_ms + 1_000, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    let head_seq = current_seq(&db).await;
    let stored_hlc: String = sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    // Page 1 via pure-pull fast path (`client_hlc == stored_hlc`, matching peer metadata):
    // Persists `(paging_floor_seq = baseline_seq, paging_target_seq = head_seq)` in place without
    // discarding/re-hydrating Page 1!
    let (page1, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "peer-pure-mp".to_owned(),
                device_name: Some("Pure Phone".to_owned()),
                network_tier: NetworkTier::Wifi,
                weight: Some(1.0),
                since_seq: baseline_seq,
                client_hlc: Some(stored_hlc.clone()),
                ..PeerSyncRequest::default()
            },
            1,
        )
        .await
        .unwrap();
    assert!(page1.has_more);
    assert_eq!(
        page1.server_hlc, stored_hlc,
        "Page 1 must stay on pure-pull path (no WriteTx HLC tick)"
    );
    let (p_floor, p_target): (i64, i64) = sqlx::query_as(
        "SELECT paging_floor_seq, paging_target_seq FROM peer_nodes WHERE peer_id = 'peer-pure-mp'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!((p_floor, p_target), (baseline_seq, head_seq));

    // Continuation pages execute lock-free (while holding an active WriteTx!) and preserve content.
    let mut since = page1.sync_seq;
    let mut seen_html = std::collections::HashMap::new();
    for e in &page1.entries {
        if let Some(h) = e.content.as_ref().and_then(|c| c.content_html.clone()) {
            seen_html.insert(e.id.clone(), h);
        }
    }
    let held_write = db.begin_write().await.unwrap();
    loop {
        let (resp, _) = tokio::time::timeout(
            std::time::Duration::from_secs(2),
            db.sync().merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "peer-pure-mp".to_owned(),
                    device_name: Some("Pure Phone".to_owned()),
                    network_tier: NetworkTier::Wifi,
                    weight: Some(1.0),
                    since_seq: since,
                    client_hlc: Some(stored_hlc.clone()),
                    ..PeerSyncRequest::default()
                },
                1,
            ),
        )
        .await
        .expect("continuation page must remain lock-free")
        .unwrap();
        for e in &resp.entries {
            if let Some(h) = e.content.as_ref().and_then(|c| c.content_html.clone()) {
                seen_html.insert(e.id.clone(), h);
            }
        }
        since = resp.sync_seq;
        if !resp.has_more {
            break;
        }
    }
    held_write.commit().await.unwrap();
    assert_eq!(seen_html.get(&new_ids[0]).map(String::as_str), Some("<p>Pure body 1</p>"));

    // Now simulate a `restore_epoch` bump (`reset_required = true`) while peer has `paging_floor_seq > 0`:
    // Page 1 must reset `paging_floor_seq` back to `0` so multi-page reset delivers all content!
    sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
        .execute(db.pool())
        .await
        .unwrap();
    let (reset_p1, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "peer-pure-mp".to_owned(),
                device_name: Some("Pure Phone".to_owned()),
                network_tier: NetworkTier::Wifi,
                weight: Some(1.0),
                since_seq: since,
                client_hlc: Some(stored_hlc),
                ..PeerSyncRequest::default()
            },
            1,
        )
        .await
        .unwrap();
    assert!(reset_p1.reset_required);
    assert!(reset_p1.has_more);
    let (reset_floor, reset_target): (i64, i64) = sqlx::query_as(
        "SELECT paging_floor_seq, paging_target_seq FROM peer_nodes WHERE peer_id = 'peer-pure-mp'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(reset_floor, 0, "reset_required multi-page sync must reset paging_floor_seq to 0");
    assert_eq!(reset_target, head_seq);
}

#[tokio::test]
async fn test_repair_html_budget_cap_cyclic_merges_and_dangling_merge_targets() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    let list = db
        .catalog()
        .create_manual_collection("Cap Repair List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    // 1. HTML budget cap: 3 entries each with 4 KiB HTML, plus audio enclosure on the 3rd.
    let mut entry_ids = Vec::new();
    let chunk_html = format!("<p>{}</p>", "h".repeat(4_096));
    for idx in 1..=3 {
        let e = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::PodcastEpisode),
                title: format!("Capped Entry {idx}"),
                url: Some(format!("https://example.org/cap-{idx}")),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'audio')",
        )
        .bind(&e.id)
        .bind(&chunk_html)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
             VALUES (?, ?, 'audio', ?, 300, ?)",
        )
        .bind(format!("enclosure:cap-{idx}"))
        .bind(&e.id)
        .bind(format!("https://cdn.example.org/cap-{idx}.mp3"))
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();
        db.catalog().add_collection_entry(&list.id, &e.id, None).await.unwrap();
        entry_ids.push(e.id);
    }

    let capped = db
        .sync()
        .repair_collection_memberships_with_html_cap(
            &SyncMembershipRepairRequest {
                pairs: entry_ids
                    .iter()
                    .map(|eid| SyncMembershipRepairPair {
                        collection_id: list.id.clone(),
                        entry_id: eid.clone(),
                    })
                    .collect(),
                generator_collection_ids: Vec::new(),
            },
            6 * 1024,
        )
        .await
        .unwrap();
    assert_eq!(capped.collection_entries.len(), 3);
    let total_html_bytes: usize = capped
        .entries
        .iter()
        .filter_map(|e| e.content.as_ref()?.content_html.as_ref().map(String::len))
        .sum();
    assert!(total_html_bytes > 0 && total_html_bytes <= 6 * 1024);
    let with_html = capped
        .entries
        .iter()
        .filter(|e| e.content.as_ref().is_some_and(|c| c.content_html.is_some()))
        .count();
    assert_eq!(with_html, 1, "only 1 of 3 4 KiB bodies fits within 6 KiB cap");
    // Every repaired episode retains its audio enclosure & duration even when `content_html` is capped!
    for eid in &entry_ids {
        let e = capped.entries.iter().find(|r| &r.id == eid).unwrap();
        let ct = e.content.as_ref().expect("content record retained");
        assert!(ct.audio_url.is_some(), "audio_url must be preserved under HTML cap");
        assert_eq!(ct.duration, Some(300), "duration must be preserved under HTML cap");
    }

    // 2. Cyclic `merged_into_id` chain (`cyc-a -> cyc-b -> cyc-a`) + dangling target
    //    (`dangling-dup -> missing-target`) must terminate cleanly without error.
    {
        let mut conn = db.pool().acquire().await.unwrap();
        sqlx::query("PRAGMA foreign_keys = OFF").execute(&mut *conn).await.unwrap();
        sqlx::query(
            "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
             VALUES ('cyc-a', 'book', 'Cycle A', 'cyc-b', ?, ?, ?),
                    ('cyc-b', 'book', 'Cycle B', 'cyc-a', ?, ?, ?),
                    ('dangling-dup', 'book', 'Dangling Dup', 'nonexistent-target', ?, ?, ?)",
        )
        .bind(now)
        .bind(now)
        .bind(hlc(now_ms, 1, "server"))
        .bind(now)
        .bind(now)
        .bind(hlc(now_ms, 2, "server"))
        .bind(now)
        .bind(now)
        .bind(hlc(now_ms, 3, "server"))
        .execute(&mut *conn)
        .await
        .unwrap();
        sqlx::query("PRAGMA foreign_keys = ON").execute(&mut *conn).await.unwrap();
    }

    let edge_resp = db
        .sync()
        .repair_collection_memberships(&SyncMembershipRepairRequest {
            pairs: vec![
                SyncMembershipRepairPair {
                    collection_id: list.id.clone(),
                    entry_id: "cyc-a".to_owned(),
                },
                SyncMembershipRepairPair {
                    collection_id: list.id.clone(),
                    entry_id: "dangling-dup".to_owned(),
                },
            ],
            generator_collection_ids: Vec::new(),
        })
        .await
        .unwrap();
    let edge_ids: std::collections::HashSet<&str> =
        edge_resp.entries.iter().map(|e| e.id.as_str()).collect();
    assert!(edge_ids.contains("cyc-a"));
    assert!(edge_ids.contains("cyc-b"));
    assert!(edge_ids.contains("dangling-dup"));
}

#[tokio::test]
async fn test_private_feed_bulk_promotion_distinct_sync_seq_and_multipage_pagination() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    let keep_list = db
        .catalog()
        .create_manual_collection("Bulk Keep List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    // 1. Private feed to be transitioned to public with 5 full-text entries (> max_page_changes = 2).
    let upd_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/bulk-upd.xml").unwrap(),
            Some("Bulk Upd Priv"),
            None,
        )
        .await
        .unwrap();
    let mut upd_ids = Vec::new();
    for idx in 1..=5 {
        let entry = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: format!("Bulk Public Article {idx}"),
                url: Some(format!("https://example.org/bulk-pub-{idx}")),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'article')",
        )
        .bind(&entry.id)
        .bind(format!("<p>Bulk pub body {idx}</p>"))
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(&upd_feed.id)
        .bind(&entry.id)
        .bind(now)
        .bind(hlc(now_ms, u16::try_from(idx).unwrap(), "server"))
        .execute(db.pool())
        .await
        .unwrap();
        upd_ids.push(entry.id);
    }

    // 2. Private feed to be deleted preserving 4 catalog-linked full-text entries.
    let del_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("http://127.0.0.1/bulk-del.xml").unwrap(),
            Some("Bulk Del Priv"),
            None,
        )
        .await
        .unwrap();
    let mut del_ids = Vec::new();
    for idx in 1..=4 {
        let entry = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: format!("Bulk Surviving Article {idx}"),
                url: Some(format!("https://example.org/bulk-del-{idx}")),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'article')",
        )
        .bind(&entry.id)
        .bind(format!("<p>Bulk del body {idx}</p>"))
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?), (?, ?, ?, ?)",
        )
        .bind(&del_feed.id)
        .bind(&entry.id)
        .bind(now)
        .bind(hlc(now_ms, u16::try_from(10 + idx).unwrap(), "server"))
        .bind(&keep_list.id)
        .bind(&entry.id)
        .bind(now)
        .bind(hlc(now_ms, u16::try_from(20 + idx).unwrap(), "server"))
        .execute(db.pool())
        .await
        .unwrap();
        del_ids.push(entry.id);
    }

    // 3. Private podcast episode to be promoted via audio queue (`UP_NEXT_COLLECTION_ID`).
    let pod_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("http://127.0.0.1/bulk-pod.xml").unwrap(),
            Some("Bulk Priv Pod"),
            None,
        )
        .await
        .unwrap();
    let pod_ep = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Queued Private Episode".to_owned(),
            url: Some("https://example.org/bulk-pod-ep".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Queued private episode notes</p>', 'audio')",
    )
    .bind(&pod_ep.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
         VALUES (?, ?, 'audio', 'https://cdn.example.org/priv-pod.mp3', 600, ?)",
    )
    .bind(deterministic_enclosure_media_id(&pod_ep.id))
    .bind(&pod_ep.id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&pod_feed.id)
    .bind(&pod_ep.id)
    .bind(now)
    .bind(hlc(now_ms, 30, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // Initial sync establishes peer cursor before transitions.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-bulk-priv".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let cursor = init_resp.sync_seq;

    // Trigger all 3 bulk/queue transitions.
    let public_url = Url::parse("https://public.example.org/bulk-upd.xml").unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &upd_feed.id,
                UpdateFeedParams { url: Some(&public_url), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    assert!(db.feeds().delete(&del_feed.id).await.unwrap());
    let _ = db
        .audio_queue()
        .add_to_audio_queue(&pod_ep.id, AudioQueuePlacement::End, None)
        .await
        .unwrap();

    // Every bumped entry must have a strictly distinct `sync_seq > cursor` and matching `content_sync_seq`.
    let mut all_seqs = std::collections::HashSet::new();
    for id in upd_ids.iter().chain(del_ids.iter()).chain(std::iter::once(&pod_ep.id)) {
        let (entry_seq, entry_content_seq): (i64, i64) =
            sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
                .bind(id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(entry_seq > cursor, "entry {id} sync_seq must exceed cursor");
        assert_eq!(entry_content_seq, entry_seq, "entry {id} content_sync_seq must match sync_seq");
        assert!(
            all_seqs.insert(entry_seq),
            "entry {id} shared duplicate sync_seq {entry_seq} with another promoted entry"
        );
    }

    // Delta sync with `max_page_changes = 2` must paginate across multiple bounded pages and deliver
    // all 10 entries with complete `content_html`.
    let mut since = cursor;
    let mut pages = 0usize;
    let mut delivered_html = std::collections::HashMap::new();
    loop {
        let (resp, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "peer-bulk-priv".to_owned(),
                    since_seq: since,
                    ..PeerSyncRequest::default()
                },
                2,
            )
            .await
            .unwrap();
        pages += 1;
        assert!(
            resp.entries.len() <= 2,
            "page {pages} exceeded max_page_changes=2 with {} entries",
            resp.entries.len()
        );
        for e in resp.entries {
            if let Some(html) = e.content.and_then(|c| c.content_html) {
                delivered_html.insert(e.id, html);
            }
        }
        since = resp.sync_seq;
        if !resp.has_more {
            break;
        }
        assert!(pages < 32, "pagination failed to converge");
    }
    assert!(pages >= 5, "expected at least 5 pages for 10+ changes at limit=2, got {pages}");
    for (idx, id) in upd_ids.iter().enumerate() {
        assert_eq!(
            delivered_html.get(id).map(String::as_str),
            Some(format!("<p>Bulk pub body {}</p>", idx + 1).as_str())
        );
    }
    for (idx, id) in del_ids.iter().enumerate() {
        assert_eq!(
            delivered_html.get(id).map(String::as_str),
            Some(format!("<p>Bulk del body {}</p>", idx + 1).as_str())
        );
    }
    assert_eq!(
        delivered_html.get(&pod_ep.id).map(String::as_str),
        Some("<p>Queued private episode notes</p>")
    );
}

#[tokio::test]
async fn test_single_page_reset_required_resets_stale_high_paging_target_seq() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = (UtcDateTime::now() - SignedDuration::from_secs(20)).trunc_millis();
    let now_ms = now.timestamp_millis();

    let article = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Post Restore Article".to_owned(),
            url: Some("https://example.org/post-restore".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Large post-restore body</p>', 'article')",
    )
    .bind(&article.id)
    .execute(db.pool())
    .await
    .unwrap();

    // Register two peers: one for pure-pull reset, one for write-path reset.
    for (peer_id, name) in [("peer-reset-pure", "Pure Reset"), ("peer-reset-write", "Write Reset")]
    {
        let _ = db
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: peer_id.to_owned(),
                device_name: Some(name.to_owned()),
                network_tier: NetworkTier::Wifi,
                weight: Some(1.0),
                since_seq: 0,
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();
        // Simulate stale high watermark from before a backup restore (head_seq << 500).
        sqlx::query(
            "UPDATE peer_nodes
             SET paging_floor_seq = 100, paging_target_seq = 500
             WHERE peer_id = ?",
        )
        .bind(peer_id)
        .execute(db.pool())
        .await
        .unwrap();
    }
    let head_seq = current_seq(&db).await;
    assert!(head_seq < 500);
    let stored_hlc: String = sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    // (A) Pure-pull 1-page `reset_required` (`since_seq = 500 > head_seq`, `has_more = false`).
    let (pure_reset, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-reset-pure".to_owned(),
            device_name: Some("Pure Reset".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(1.0),
            since_seq: 500,
            client_hlc: Some(stored_hlc.clone()),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(pure_reset.reset_required);
    assert!(!pure_reset.has_more);
    assert_eq!(pure_reset.sync_seq, head_seq);
    assert_eq!(pure_reset.server_hlc, stored_hlc, "1-page reset stayed on pure-pull path");
    let (pure_floor, pure_target): (i64, i64) = sqlx::query_as(
        "SELECT paging_floor_seq, paging_target_seq FROM peer_nodes WHERE peer_id = 'peer-reset-pure'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!((pure_floor, pure_target), (0, head_seq));

    // (B) Write-path 1-page `reset_required` (changed `device_name` forces `WriteTx`).
    let (write_reset, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-reset-write".to_owned(),
            device_name: Some("Write Reset Renamed".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(1.0),
            since_seq: 500,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(write_reset.reset_required);
    assert!(!write_reset.has_more);
    assert_eq!(write_reset.sync_seq, head_seq);
    let (write_floor, write_target): (i64, i64) = sqlx::query_as(
        "SELECT paging_floor_seq, paging_target_seq FROM peer_nodes WHERE peer_id = 'peer-reset-write'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!((write_floor, write_target), (0, head_seq));

    // Perform a state-only mutation on `article` right after `head_seq`.
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'dismissed', 0.75, ?, ?)",
    )
    .bind(&article.id)
    .bind(now)
    .bind(hlc(now_ms + 1_000, 1, "server"))
    .execute(db.pool())
    .await
    .unwrap();

    // Very next delta sync (`since_seq = head_seq`) must immediately omit unchanged `content`
    // rather than staying stuck under the stale `paging_target_seq = 500` watermark!
    let (delta_pure, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-reset-pure".to_owned(),
            device_name: Some("Pure Reset".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(1.0),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!delta_pure.reset_required);
    let got_article = delta_pure.entries.iter().find(|e| e.id == article.id).unwrap();
    assert!(
        got_article.content.is_none(),
        "decoupled content omission must work immediately after a 1-page reset_required"
    );
}
