use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};

use super::{
    error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
    http_auth::RequestSecurityContext,
    simulcast::{LinkCandidateItem, LinkCandidatesQuery, LinkCandidatesResponse},
    views::{ReaderRebroadcastInfo, build_reader_rebroadcast_info},
};
use crate::service::{RebroadcastScanOptions, RebroadcastScanSummary, RocheService};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct LinkRebroadcastRequest {
    target_entry_id: String,
    #[serde(default)]
    has_updates: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct EntryRebroadcastResponse {
    entry_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    rebroadcast: Option<ReaderRebroadcastInfo>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct RebroadcastScanRequest {
    #[serde(default)]
    dry_run: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    feed_id: Option<String>,
    #[serde(default)]
    all_feeds: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    min_confidence: Option<f64>,
}

async fn build_entry_rebroadcast_response(
    service: &RocheService,
    entry_id: &str,
) -> Result<EntryRebroadcastResponse, ApiError> {
    let chain = service.db().rebroadcast().get_edition_chain(entry_id).await?;
    let rebroadcast =
        chain.as_ref().map(|c| build_reader_rebroadcast_info(c, entry_id, entry_id, false, None));
    Ok(EntryRebroadcastResponse { entry_id: entry_id.to_owned(), rebroadcast })
}

pub(super) async fn rebroadcast_scan_post(
    State(service): State<Arc<RocheService>>,
    OptionalProblemJson(req): OptionalProblemJson<RebroadcastScanRequest>,
) -> Result<Json<RebroadcastScanSummary>, ApiError> {
    let report = service
        .rebroadcast()
        .scan(RebroadcastScanOptions {
            dry_run: req.dry_run,
            feed_id: req.feed_id,
            all_feeds: req.all_feeds,
            min_confidence: req.min_confidence,
            include_standalone: true,
        })
        .await?;
    Ok(Json(report.to_summary()))
}

pub(super) async fn entry_rebroadcasts_create(
    State(service): State<Arc<RocheService>>,
    ProblemPath(entry_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<LinkRebroadcastRequest>,
) -> Result<Json<EntryRebroadcastResponse>, ApiError> {
    let _link = service
        .rebroadcast()
        .link_entries(&entry_id, &req.target_entry_id, req.has_updates)
        .await?;
    let resolved_id =
        service.db().rebroadcast().resolve_canonical_entry_id(&entry_id).await?.unwrap_or(entry_id);
    Ok(Json(build_entry_rebroadcast_response(&service, &resolved_id).await?))
}

pub(super) async fn entry_rebroadcasts_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath((entry_id, target_id)): ProblemPath<(String, String)>,
) -> Result<Json<EntryRebroadcastResponse>, ApiError> {
    let (resolved_id, _) = service.rebroadcast().unlink_pair(&entry_id, &target_id).await?;
    Ok(Json(build_entry_rebroadcast_response(&service, &resolved_id).await?))
}

pub(super) async fn entry_rebroadcasts_unlink_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(entry_id): ProblemPath<String>,
) -> Result<Json<EntryRebroadcastResponse>, ApiError> {
    let (resolved_id, _) = service.rebroadcast().unlink_entry(&entry_id).await?;
    Ok(Json(build_entry_rebroadcast_response(&service, &resolved_id).await?))
}

pub(super) async fn entry_rebroadcast_cue_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath(entry_id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    let _ = service.rebroadcast().dismiss_standalone_cue(&entry_id).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn entry_rebroadcast_candidates_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(entry_id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<LinkCandidatesQuery>,
) -> Result<Json<LinkCandidatesResponse>, ApiError> {
    let rows = service.rebroadcast().search_candidates(&entry_id, q.q.as_deref(), q.limit).await?;
    let candidates =
        rows.into_iter().map(|row| LinkCandidateItem::from_row(row, sec.forwarded_https)).collect();
    Ok(Json(LinkCandidatesResponse { candidates }))
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode},
    };
    use roche_core::{
        UtcDateTime,
        domain::{AudioQueuePlacement, ContentType, FeedType, ItemStatusFilter},
    };
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::ApiRoutes,
        db::{Db, ItemFilter, NewItem, ReadAtPatch},
        domain::ConsumptionStatus,
        ingest::OfflineFeedFetcher,
        service::{auto_detect_rebroadcasts_after_feed_poll, create_device_token},
    };

    fn utc(s: &str) -> UtcDateTime {
        UtcDateTime::parse_rfc3339(s).unwrap()
    }

    async fn call_json(
        app: &axum::Router,
        method: &str,
        uri: &str,
        auth: &str,
        body: Option<&str>,
    ) -> (StatusCode, serde_json::Value) {
        let builder = Request::builder()
            .method(method)
            .uri(uri)
            .header("authorization", format!("Bearer {auth}"));
        let (builder, req_body) = match body {
            Some(b) => {
                (builder.header("content-type", "application/json"), Body::from(b.to_owned()))
            }
            None => (builder, Body::empty()),
        };
        let resp = app.clone().oneshot(builder.body(req_body).unwrap()).await.unwrap();
        let status = resp.status();
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.unwrap();
        let json = if bytes.is_empty() {
            serde_json::Value::Null
        } else {
            serde_json::from_slice(&bytes).unwrap()
        };
        (status, json)
    }

    #[tokio::test]
    async fn reader_canonical_latest_diary_exact_hint_sparse_prose_and_unlink_roundtrip() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "rebroadcast-api-test", 32).await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        let feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/show.xml").unwrap(),
                Some("Deep Dive"),
                None,
            )
            .await
            .unwrap();

        let v1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "How Bridges Survive Earthquakes",
                url: &Url::parse("https://feeds.example.org/ep/10").unwrap(),
                author: None,
                published_at: Some(utc("2022-05-10T12:00:00Z")),
                summary: Some("Detailed engineering notes."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        // Give v1 rich show notes (> 300 chars) and give v2 sparse notes (< 300 chars) to test fallback!
        let rich_notes = format!(
            "<p>{}</p>",
            "Suspension bridges rely on tuned mass dampers and base isolation bearings to absorb seismic waves safely. ".repeat(6)
        );
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'audio')
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(&v1.id)
        .bind(&rich_notes)
        .execute(db.pool())
        .await
        .unwrap();

        let v2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "How Bridges Survive Earthquakes (Update)",
                url: &Url::parse("https://feeds.example.org/ep/99").unwrap(),
                author: None,
                published_at: Some(utc("2026-08-21T12:00:00Z")),
                summary: Some(
                    "Updated with 2026 earthquake retrofits. Originally aired May 10, 2022.",
                ),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'audio')
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(&v2.id)
        .bind("<p>Short update note.</p>")
        .execute(db.pool())
        .await
        .unwrap();

        // 1. Scan & apply via REST API.
        let (st, scan_res) = call_json(
            &app,
            "POST",
            "/api/v1/rebroadcast/scan",
            &token,
            Some(r#"{"dry_run":false}"#),
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(scan_res["links_created"], 1);

        // 2. Unread Inbox collapses v1 in favor of v2 (`is_updated_rebroadcast = true`).
        let inbox = db
            .items()
            .list_filtered_page(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                inbox_only: Some(true),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(inbox.items.len(), 1);
        assert_eq!(inbox.items[0].id, v2.id);
        assert!(inbox.items[0].is_rebroadcast);
        assert!(inbox.items[0].is_updated_rebroadcast);
        assert_eq!(inbox.items[0].rebroadcast_edition_count, 2);

        // 3. Opening older v1 in Reader without `edition=exact` resolves to canonical latest v2
        //    AND falls back to v1's richer show notes!
        let (st, reader_v1) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", v1.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(reader_v1["detail"]["id"], v2.id);
        assert_eq!(reader_v1["rebroadcast"]["redirected_to_latest"], true);
        assert_eq!(reader_v1["rebroadcast"]["requested_entry_id"], v1.id);
        assert_eq!(reader_v1["rebroadcast"]["resolved_entry_id"], v2.id);
        assert!(
            reader_v1["content_html"].as_str().unwrap().contains("tuned mass dampers"),
            "sparse latest notes should fall back to richer earlier edition notes"
        );
        assert!(reader_v1["rebroadcast"]["newer_unconsumed_edition"].is_null());

        // 4. Consume v1 (Diary) and open v1 with `?edition=exact` -> stays on v1 AND hints about
        //    unconsumed updated v2!
        db.catalog()
            .log_consumption(&v1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let (st, diary_reader) = call_json(
            &app,
            "GET",
            &format!("/api/v1/items/{}/reader?edition=exact", v1.id),
            &token,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(diary_reader["detail"]["id"], v1.id);
        assert_eq!(diary_reader["rebroadcast"]["redirected_to_latest"], false);
        assert_eq!(diary_reader["rebroadcast"]["newer_unconsumed_edition"]["entry_id"], v2.id);
        assert_eq!(diary_reader["rebroadcast"]["newer_unconsumed_edition"]["has_updates"], true);

        // 5. After consuming v2 as well, opening v1 with `?edition=exact` no longer shows the hint!
        db.catalog()
            .log_consumption(&v2.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let (st, diary_after) = call_json(
            &app,
            "GET",
            &format!("/api/v1/items/{}/reader?edition=exact", v1.id),
            &token,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert!(diary_after["rebroadcast"]["newer_unconsumed_edition"].is_null());

        // 6. Unlinking v2 marks the pair rejected; subsequent scan does not re-link it!
        let (st, unlink_res) = call_json(
            &app,
            "POST",
            &format!("/api/v1/entries/{}/rebroadcasts/unlink", v2.id),
            &token,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert!(unlink_res["rebroadcast"].is_null());

        let (st, rescan) = call_json(
            &app,
            "POST",
            "/api/v1/rebroadcast/scan",
            &token,
            Some(r#"{"dry_run":false}"#),
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(rescan["links_created"], 0);
    }

    #[tokio::test]
    async fn post_poll_swaps_queued_unread_in_place_and_prunes_consumed_updated_from_up_next() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "rebroadcast-queue-test", 32).await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        let feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/queue-pod.xml").unwrap(),
                Some("Queue Pod"),
                None,
            )
            .await
            .unwrap();

        let anchor = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Anchor Episode",
                url: &Url::parse("https://feeds.example.org/ep/anchor").unwrap(),
                author: None,
                published_at: Some(utc("2024-01-01T12:00:00Z")),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let u1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "The History of Concrete",
                url: &Url::parse("https://feeds.example.org/ep/concrete-1").unwrap(),
                author: None,
                published_at: Some(utc("2023-02-01T12:00:00Z")),
                summary: Some("Roman pozzolana and modern Portland cement."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let c1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "The Economics of Salt",
                url: &Url::parse("https://feeds.example.org/ep/salt-1").unwrap(),
                author: None,
                published_at: Some(utc("2023-03-01T12:00:00Z")),
                summary: Some("How salt trade routes shaped empires."),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        for (eid, audio) in [
            (&anchor.id, "https://cdn.example.org/anchor.mp3"),
            (&u1.id, "https://cdn.example.org/concrete1.mp3"),
            (&c1.id, "https://cdn.example.org/salt1.mp3"),
        ] {
            sqlx::query(
                "INSERT INTO entry_media (id, entry_id, media_type, remote_url) VALUES (?, ?, 'audio', ?)",
            )
            .bind(format!("enclosure:{eid}"))
            .bind(eid)
            .bind(audio)
            .execute(db.pool())
            .await
            .unwrap();
        }

        // Queue [anchor, u1], consume c1, and save mid-episode progress on u1.
        db.audio_queue()
            .add_to_audio_queue(&anchor.id, AudioQueuePlacement::End, None)
            .await
            .unwrap();
        db.audio_queue().add_to_audio_queue(&u1.id, AudioQueuePlacement::End, None).await.unwrap();
        db.items().update(&u1.id, None, None, Some(0.45), ReadAtPatch::Unchanged).await.unwrap();
        db.catalog()
            .log_consumption(&c1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        // Simulate poll inserting u2 (un-updated rerun of u1) and c2 (UPDATED rerun of consumed c1),
        // both auto-enqueued at bottom of Up Next by feed poll!
        let u2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "The History of Concrete (Encore)",
                url: &Url::parse("https://feeds.example.org/ep/concrete-2").unwrap(),
                author: None,
                published_at: Some(utc("2026-02-01T12:00:00Z")),
                summary: Some(
                    "Originally aired Feb 1, 2023. Roman pozzolana and modern Portland cement.",
                ),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let c2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "The Economics of Salt (Update)",
                url: &Url::parse("https://feeds.example.org/ep/salt-2").unwrap(),
                author: None,
                published_at: Some(utc("2026-03-01T12:00:00Z")),
                summary: Some(
                    "Originally aired March 1, 2023. How salt trade routes shaped empires.",
                ),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        for (eid, audio) in [
            (&u2.id, "https://cdn.example.org/concrete2.mp3"),
            (&c2.id, "https://cdn.example.org/salt2.mp3"),
        ] {
            sqlx::query(
                "INSERT INTO entry_media (id, entry_id, media_type, remote_url) VALUES (?, ?, 'audio', ?)",
            )
            .bind(format!("enclosure:{eid}"))
            .bind(eid)
            .bind(audio)
            .execute(db.pool())
            .await
            .unwrap();
            db.audio_queue().add_to_audio_queue(eid, AudioQueuePlacement::End, None).await.unwrap();
        }

        // Run post-poll rebroadcast hook!
        auto_detect_rebroadcasts_after_feed_poll(&db, &feed.id, &[u2.id.clone(), c2.id.clone()])
            .await;

        // 1. Up Next should have swapped u1 -> u2 in-place (preserving slot 1 after anchor) AND
        //    pruned c2 (updated rebroadcast of consumed c1 goes to Inbox only!), AND carried over
        //    u1's 45% progress directly into Up Next's `read_progress`.
        let queue = db.audio_queue().list_audio_queue().await.unwrap();
        let q_ids: Vec<&str> = queue.iter().map(|i| i.id.as_str()).collect();
        assert_eq!(q_ids, vec![anchor.id.as_str(), u2.id.as_str()]);
        assert!((queue[1].read_progress - 0.45).abs() < 0.01);

        // 2. c2 is still unread in Inbox (with is_updated_rebroadcast = true).
        let inbox = db
            .items()
            .list_filtered_page(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                inbox_only: Some(true),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(inbox.items.iter().any(|i| i.id == c2.id && i.is_updated_rebroadcast));

        // 3. Playback progress carried over from u1 (0.45) to un-updated u2, NOT from c1 to updated c2.
        let (st, reader_unupdated) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", u2.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert!((reader_unupdated["group_progress"].as_f64().unwrap() - 0.45).abs() < 0.01);
        assert!(
            (reader_unupdated["audio_source"]["read_progress"].as_f64().unwrap() - 0.45).abs()
                < 0.01
        );

        let (st, reader_updated) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", c2.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert!((reader_updated["group_progress"].as_f64().unwrap()).abs() < 0.01);
    }

    #[tokio::test]
    async fn test_three_edition_rescan_manual_closure_same_feed_and_simulcast_composition() {
        use crate::db::{AutoRebroadcastCueInput, AutoRebroadcastEdgeInput};
        use roche_core::rebroadcast_match::RebroadcastTier;

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "rebroadcast-comp-test", 32).await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        let pod_feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/pod-comp.xml").unwrap(),
                Some("Pod Comp"),
                None,
            )
            .await
            .unwrap();
        let yt_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCtest123")
                    .unwrap(),
                Some("YT Comp"),
                None,
            )
            .await
            .unwrap();

        let v1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Deep Dive",
                url: &Url::parse("https://feeds.example.org/deep/1").unwrap(),
                author: None,
                published_at: Some(utc("2022-01-01T12:00:00Z")),
                summary: Some("First release"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let v2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Deep Dive (Update)",
                url: &Url::parse("https://feeds.example.org/deep/2").unwrap(),
                author: None,
                published_at: Some(utc("2024-01-01T12:00:00Z")),
                summary: Some("Updated release"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let v3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Deep Dive (Rerun)",
                url: &Url::parse("https://feeds.example.org/deep/3").unwrap(),
                author: None,
                published_at: Some(utc("2026-01-01T12:00:00Z")),
                summary: Some("Un-updated rerun of v2"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let yt1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Deep Dive YT 2",
                url: &Url::parse("https://www.youtube.com/watch?v=aaaaaaaaaaa").unwrap(),
                author: None,
                published_at: Some(utc("2024-01-01T12:00:00Z")),
                summary: Some("Video for v2"),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let yt2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Deep Dive YT 3",
                url: &Url::parse("https://www.youtube.com/watch?v=bbbbbbbbbbb").unwrap(),
                author: None,
                published_at: Some(utc("2026-01-01T12:00:00Z")),
                summary: Some("Video for v3"),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // 1. Cross-feed manual rebroadcast link is rejected.
        let cross_err = db.rebroadcast().link_entries_manual(&v1.id, &yt1.id, false).await;
        assert!(cross_err.is_err(), "cross-feed manual rebroadcast link must be rejected");

        // 2. Scan 1 + Scan 2 on [v1 -> v2(updated) -> v3(un-updated)] must NOT poison (v2, v3).has_updates!
        let edges = vec![
            AutoRebroadcastEdgeInput {
                original_entry_id: v1.id.clone(),
                rebroadcast_entry_id: v2.id.clone(),
                confidence: 0.99,
                match_tier: RebroadcastTier::TitleAndStructure,
                reasons: vec!["exact_core_title".to_owned()],
                has_updates: true,
                update_reasons: vec!["title_update_tag:update".to_owned()],
            },
            AutoRebroadcastEdgeInput {
                original_entry_id: v2.id.clone(),
                rebroadcast_entry_id: v3.id.clone(),
                confidence: 0.99,
                match_tier: RebroadcastTier::TitleAndStructure,
                reasons: vec!["exact_core_title".to_owned()],
                has_updates: false,
                update_reasons: vec![],
            },
        ];
        // Also seed a stale standalone cue with has_updates=true on v3 before scan.
        let _ = db
            .rebroadcast()
            .apply_feed_scan_results(
                &[],
                &[AutoRebroadcastCueInput {
                    entry_id: v3.id.clone(),
                    cues: vec!["title_tag:rerun".to_owned()],
                    has_updates: true,
                    update_reasons: vec!["stale_cue".to_owned()],
                    original_air_hint: Some("2024".to_owned()),
                }],
                None,
            )
            .await
            .unwrap();
        let _ = db.rebroadcast().apply_feed_scan_results(&edges, &[], None).await.unwrap();
        let _ = db.rebroadcast().apply_feed_scan_results(&edges, &[], None).await.unwrap();

        let chain = db.rebroadcast().get_edition_chain(&v3.id).await.unwrap().unwrap();
        assert!(chain.editions[1].has_updates, "v2 must keep has_updates=true");
        assert!(!chain.editions[2].has_updates, "rescan must NOT corrupt v3 to has_updates=true");

        // 2b. Stale rebroadcast_cues row with has_updates=true must NOT leak into Inbox once linked
        //     with has_updates=false, and must be rejected when unlinking the entry.
        let s1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Stale Cue Test",
                url: &Url::parse("https://feeds.example.org/stale/1").unwrap(),
                author: None,
                published_at: Some(utc("2022-05-01T12:00:00Z")),
                summary: Some("Original"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let s2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Stale Cue Test (Rerun)",
                url: &Url::parse("https://feeds.example.org/stale/2").unwrap(),
                author: None,
                published_at: Some(utc("2025-05-01T12:00:00Z")),
                summary: Some("Un-updated rerun"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _ = db
            .rebroadcast()
            .apply_feed_scan_results(
                &[],
                &[AutoRebroadcastCueInput {
                    entry_id: s2.id.clone(),
                    cues: vec!["title_tag:rerun".to_owned()],
                    has_updates: true,
                    update_reasons: vec!["stale_cue".to_owned()],
                    original_air_hint: Some("2022".to_owned()),
                }],
                None,
            )
            .await
            .unwrap();
        let _ = db.rebroadcast().link_entries_manual(&s1.id, &s2.id, false).await.unwrap();
        let s2_item = db.items().get(&s2.id).await.unwrap().unwrap();
        assert!(
            !s2_item.is_updated_rebroadcast,
            "stale rebroadcast_cues row must not leak is_updated_rebroadcast once linked"
        );
        let _ = db.rebroadcast().unlink_entry_from_chain(&s2.id).await.unwrap();
        let (st, stale_reader) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", s2.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert!(stale_reader["standalone_rebroadcast"].is_null());

        // 3. Cross-feed simulcast + rebroadcast composition:
        //    v2 <-> yt1, v3 <-> yt2, and v2 -> v3 (has_updates = false).
        //    Consuming yt1 must mark yt2 finished too!
        let _ = db
            .simulcast()
            .link_entries(&v2.id, &yt1.id, roche_core::simulcast::EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        let _ = db
            .simulcast()
            .link_entries(&v3.id, &yt2.id, roche_core::simulcast::EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        let _ = db
            .catalog()
            .log_consumption(&yt1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let yt2_after = db.items().get(&yt2.id).await.unwrap().unwrap();
        assert!(yt2_after.is_finished, "consuming yt1 must satisfy v3's simulcast sibling yt2");

        // 4. Unlinking v3 also rejects its stale standalone cue so Reader doesn't show standalone badge.
        let _ = db.rebroadcast().unlink_entry_from_chain(&v3.id).await.unwrap();
        let (st, unlinked_reader) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", v3.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert!(unlinked_reader["standalone_rebroadcast"].is_null());

        // 5. Manual linking v3 back to v2 with has_updates=false preserves transitive (v1, v3).has_updates=true!
        let _ = db.rebroadcast().link_entries_manual(&v2.id, &v3.id, false).await.unwrap();
        let chain2 = db.rebroadcast().get_edition_chain(&v1.id).await.unwrap().unwrap();
        assert_eq!(chain2.editions.len(), 3);
        assert!(chain2.editions[1].has_updates);
        assert!(!chain2.editions[2].has_updates);
        assert!(
            !chain2.can_carry_playback_progress(&v1.id, &v3.id),
            "transitive (v1, v3) must have has_updates=true via (v1, v2)"
        );

        // 6. Inserting an intermediate edition `m2` between previously-adjacent `[m1, m3 (updated)]`
        //    must preserve `(m1, m3).has_updates == true` on both manual link and auto scan.
        let m1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Intermediate Ep",
                url: &Url::parse("https://feeds.example.org/mid/1").unwrap(),
                author: None,
                published_at: Some(utc("2021-01-01T12:00:00Z")),
                summary: Some("First"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let m2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Intermediate Ep (Rerun)",
                url: &Url::parse("https://feeds.example.org/mid/2").unwrap(),
                author: None,
                published_at: Some(utc("2023-01-01T12:00:00Z")),
                summary: Some("Middle un-updated"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let m3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Intermediate Ep (Update)",
                url: &Url::parse("https://feeds.example.org/mid/3").unwrap(),
                author: None,
                published_at: Some(utc("2025-01-01T12:00:00Z")),
                summary: Some("Latest updated"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _ = db.rebroadcast().link_entries_manual(&m1.id, &m3.id, true).await.unwrap();
        let _ = db.rebroadcast().link_entries_manual(&m1.id, &m2.id, false).await.unwrap();
        let mid_chain = db.rebroadcast().get_edition_chain(&m3.id).await.unwrap().unwrap();
        assert_eq!(mid_chain.editions.len(), 3);
        assert!(!mid_chain.editions[1].has_updates, "m2 should remain un-updated relative to m1");
        assert!(mid_chain.editions[2].has_updates, "m3 must preserve has_updates=true");
        assert!(
            !mid_chain.can_carry_playback_progress(&m1.id, &m3.id),
            "(m1, m3) must keep has_updates=true after inserting intermediate m2"
        );
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn rebroadcast_review_regressions_up_next_progress_reader_and_filtering() {
        use crate::db::{AutoRebroadcastCueInput, AutoRebroadcastEdgeInput};
        use crate::domain::{ArchiveBatchOptions, ArchiveBatchScope, ItemStatus};
        use crate::service::{RebroadcastScanOptions, scan_rebroadcasts};
        use roche_core::rebroadcast_match::RebroadcastTier;

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "rebroadcast-reg-test", 32).await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        let pod_feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/reg.xml").unwrap(),
                Some("Regression Cast"),
                None,
            )
            .await
            .unwrap();

        // 1. Unplayable latest edition must NOT delete a playable queued earlier edition in Up Next.
        let rich_summary = "Long rich show notes ".repeat(25);
        let p1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Playable Original",
                url: &Url::parse("https://feeds.example.org/p1").unwrap(),
                author: None,
                published_at: Some(utc("2022-01-01T12:00:00Z")),
                summary: Some(rich_summary.as_str()),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'audio')
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(&p1.id)
        .bind(format!("<p>{rich_summary}</p>"))
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url) VALUES (?, ?, 'audio', ?)",
        )
        .bind("media-p1-audio")
        .bind(&p1.id)
        .bind("https://cdn.example.org/p1.mp3")
        .execute(db.pool())
        .await
        .unwrap();
        let p2_unplayable = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Playable Original (Rerun)",
                url: &Url::parse("https://feeds.example.org/p2").unwrap(),
                author: None,
                published_at: Some(utc("2026-01-01T12:00:00Z")),
                summary: Some("Short"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        // Deliberately NO audio enclosure on p2_unplayable.
        let _ = db
            .audio_queue()
            .add_to_audio_queue(&p1.id, AudioQueuePlacement::default(), None)
            .await
            .unwrap();
        let _ =
            db.rebroadcast().link_entries_manual(&p1.id, &p2_unplayable.id, false).await.unwrap();
        assert!(
            db.audio_queue().is_entry_in_audio_queue(&p1.id).await.unwrap(),
            "playable queued p1 must be preserved when canonical latest p2 has no playable audio"
        );

        // 2. Sparse show-notes fallback populates `notes_fallback_entry_id` & `notes_fallback_published_at`.
        let (st, r_json) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", p1.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(r_json["detail"]["id"], p2_unplayable.id);
        assert_eq!(r_json["rebroadcast"]["notes_fallback_entry_id"], p1.id);
        assert!(r_json["rebroadcast"]["notes_fallback_published_at"].is_string());

        // 3. Auto-scan union-find must NEVER bridge components across a user-rejected edge.
        let u1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "UF Ep 1",
                url: &Url::parse("https://feeds.example.org/uf1").unwrap(),
                author: None,
                published_at: Some(utc("2021-01-01T12:00:00Z")),
                summary: Some("A"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let u2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "UF Ep 2",
                url: &Url::parse("https://feeds.example.org/uf2").unwrap(),
                author: None,
                published_at: Some(utc("2023-01-01T12:00:00Z")),
                summary: Some("B"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let u3 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "UF Ep 3",
                url: &Url::parse("https://feeds.example.org/uf3").unwrap(),
                author: None,
                published_at: Some(utc("2025-01-01T12:00:00Z")),
                summary: Some("C"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _ = db.rebroadcast().link_entries_manual(&u1.id, &u2.id, false).await.unwrap();
        let _ = db.rebroadcast().unlink_pair(&u1.id, &u2.id).await.unwrap();
        let _ = db
            .rebroadcast()
            .apply_feed_scan_results(
                &[
                    AutoRebroadcastEdgeInput {
                        original_entry_id: u1.id.clone(),
                        rebroadcast_entry_id: u3.id.clone(),
                        confidence: 0.96,
                        match_tier: RebroadcastTier::TitleAndStructure,
                        reasons: vec!["exact_core_title".to_owned()],
                        has_updates: false,
                        update_reasons: Vec::new(),
                    },
                    AutoRebroadcastEdgeInput {
                        original_entry_id: u2.id.clone(),
                        rebroadcast_entry_id: u3.id.clone(),
                        confidence: 0.90,
                        match_tier: RebroadcastTier::TitleAndStructure,
                        reasons: vec!["exact_core_title".to_owned()],
                        has_updates: false,
                        update_reasons: Vec::new(),
                    },
                ],
                &[],
                None,
            )
            .await
            .unwrap();
        let u1_chain = db.rebroadcast().get_edition_chain(&u1.id).await.unwrap().unwrap();
        assert!(
            !u1_chain.editions.iter().any(|e| e.entry_id == u2.id),
            "rejected u2 must not be bridged into u1's chain via u3"
        );
        assert!(
            db.rebroadcast().get_edition_chain(&u2.id).await.unwrap().is_none(),
            "lower-confidence rejected peer u2 must remain unlinked"
        );

        // 4. Recency-based progress carry-over, Batch Dismiss protection, and Tag-scoped shadowing.
        let r1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Progress Original",
                url: &Url::parse("https://feeds.example.org/r1").unwrap(),
                author: None,
                published_at: Some(utc("2022-03-01T12:00:00Z")),
                summary: Some("Notes"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let r2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Progress Original (Rerun)",
                url: &Url::parse("https://feeds.example.org/r2").unwrap(),
                author: None,
                published_at: Some(utc("2026-03-01T12:00:00Z")),
                summary: Some("Notes"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _ = db.rebroadcast().link_entries_manual(&r1.id, &r2.id, false).await.unwrap();

        // Tag only r1: r1 must stay visible in that tag's Unread list and tag unread_count.
        let tag = db.tags().add_named_to_item(&r1.id, "deep-dive").await.unwrap();
        let tag_items = db
            .items()
            .list_filtered_page(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                tag_id: Some(tag.id.clone()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            tag_items.items.iter().any(|it| it.id == r1.id),
            "singly-tagged older edition r1 must NOT be hidden when r2 lacks the tag"
        );
        let tags_after = db.tags().list().await.unwrap();
        assert_eq!(tags_after.iter().find(|t| t.id == tag.id).unwrap().unread_count, 1);

        // Set r1 progress = 0.45 at T1; r2 carries over 0.45 in Inbox/In-Progress & is protected from batch dismiss!
        sqlx::query(
            "UPDATE entry_state SET progress = 0.45, interaction_updated_at = '2026-04-01T10:00:00Z' WHERE entry_id = ?",
        )
        .bind(&r1.id)
        .execute(db.pool())
        .await
        .unwrap();
        assert!((db.items().get(&r2.id).await.unwrap().unwrap().read_progress - 0.45).abs() < 1e-6);
        let in_prog = db
            .items()
            .list_filtered_page(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                in_progress_only: Some(true),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(in_prog.items.iter().any(|it| it.id == r2.id));
        assert!(!in_prog.items.iter().any(|it| it.id == r1.id));
        let batch_out = db
            .items()
            .archive_batch(
                &ArchiveBatchScope::Items { item_ids: vec![r2.id.clone()], feed_id: None },
                ArchiveBatchOptions::default(),
            )
            .await
            .unwrap();
        assert!(
            batch_out.archived_ids.is_empty(),
            "r2 carrying over r1's 45% progress must be protected from batch dismiss"
        );

        // Seeking r2 backwards to 0.10 at T2 > T1 must win over r1's stale 0.45 @ T1!
        sqlx::query(
            "UPDATE entry_state SET progress = 0.10, interaction_updated_at = '2026-04-02T10:00:00Z' WHERE entry_id = ?",
        )
        .bind(&r2.id)
        .execute(db.pool())
        .await
        .unwrap();
        assert!((db.items().get(&r2.id).await.unwrap().unwrap().read_progress - 0.10).abs() < 1e-6);
        let (st, r2_reader) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", r2.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert!(
            (r2_reader["group_progress"].as_f64().unwrap() - 0.10).abs() < 1e-6,
            "reader group_progress must respect newer backward seek (0.10) over older 0.45"
        );

        // 5. Reader ranking on inherited rebroadcast consumption + dismiss guard + deleted latest no 404.
        // Log two consumed podcast episodes (`u1` and `r1`) so the default `podcast_episodes`
        // list meets the `>= 2` rankable-items threshold.
        let _ = db
            .catalog()
            .log_consumption(&u1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let _ = db
            .catalog()
            .log_consumption(&r1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let (st, r2_rank_reader) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", r2.id), &token, None).await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(r2_rank_reader["is_consumed"], true);
        assert_eq!(r2_rank_reader["can_rank"], true);
        assert_eq!(r2_rank_reader["rank_slug"], "podcast_episodes");
        assert_eq!(r2_rank_reader["rank_entry_id"], r1.id);
        assert!(
            db.items().dismiss(&r2.id).await.is_err(),
            "dismissing an edition whose finished state is inherited from r1 must be guarded"
        );

        // Soft-delete r2 while keeping catalog history stub: opening live r1 must NOT 404!
        let _ = db
            .catalog()
            .log_consumption(&r2.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let _ = db.items().delete(&r2.id).await.unwrap();
        let (st, r1_after_del) =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", r1.id), &token, None).await;
        assert_eq!(
            st,
            StatusCode::OK,
            "opening live r1 must succeed even when newer r2 was deleted keeping catalog history"
        );
        assert_eq!(r1_after_del["detail"]["id"], r1.id);

        // 6. POST /entries/{a}/rebroadcasts anchors response to `a`, and unlink_pair rejects stale cues.
        let c1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Anchor Orig",
                url: &Url::parse("https://feeds.example.org/c1").unwrap(),
                author: None,
                published_at: Some(utc("2022-06-01T12:00:00Z")),
                summary: Some("A"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let c2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Anchor Rerun",
                url: &Url::parse("https://feeds.example.org/c2").unwrap(),
                author: None,
                published_at: Some(utc("2025-06-01T12:00:00Z")),
                summary: Some("B"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _ = db
            .rebroadcast()
            .apply_feed_scan_results(
                &[],
                &[AutoRebroadcastCueInput {
                    entry_id: c2.id.clone(),
                    cues: vec!["title_tag:rerun".to_owned()],
                    has_updates: false,
                    update_reasons: Vec::new(),
                    original_air_hint: Some("2022".to_owned()),
                }],
                None,
            )
            .await
            .unwrap();
        let (st, link_resp) = call_json(
            &app,
            "POST",
            &format!("/api/v1/entries/{}/rebroadcasts", c1.id),
            &token,
            Some(&format!(r#"{{"target_entry_id":"{}","has_updates":false}}"#, c2.id)),
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(link_resp["entry_id"], c1.id, "POST response must anchor to requested entry c1");

        // Archiving c2 via PATCH update_with_source prunes satisfied c1 from Up Next.
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url) VALUES (?, ?, 'audio', ?)",
        )
        .bind("media-c1-audio")
        .bind(&c1.id)
        .bind("https://cdn.example.org/c1.mp3")
        .execute(db.pool())
        .await
        .unwrap();
        let _ = db
            .audio_queue()
            .add_to_audio_queue(&c1.id, AudioQueuePlacement::default(), None)
            .await
            .unwrap();
        let _ = db
            .items()
            .update(&c2.id, Some(ItemStatus::Archived), None, None, ReadAtPatch::Unchanged)
            .await
            .unwrap();
        assert!(!db.audio_queue().is_entry_in_audio_queue(&c1.id).await.unwrap());

        // unlink_pair must also reject stale detected cue on c2, and scan_rebroadcasts must not report rejected cues.
        let _ = db.rebroadcast().unlink_pair(&c1.id, &c2.id).await.unwrap();
        assert!(db.rebroadcast().get_standalone_cue(&c2.id).await.unwrap().is_none());
        let dry_report = scan_rebroadcasts(
            &db,
            RebroadcastScanOptions {
                dry_run: true,
                feed_id: Some(pod_feed.id.clone()),
                all_feeds: true,
                ..Default::default()
            },
        )
        .await
        .unwrap();
        assert!(
            !dry_report.standalone.iter().any(|s| s.entry.id == c2.id),
            "rejected cue on c2 must not inflate dry-run standalone report"
        );
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn rebroadcast_round2_batch_dismiss_updated_and_rejected_reverse_manual_rescan() {
        use crate::db::AutoRebroadcastEdgeInput;
        use crate::domain::{ArchiveBatchOptions, ArchiveBatchScope};
        use roche_core::rebroadcast_match::RebroadcastTier;

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let pod_feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://feeds.example.org/r2.xml").unwrap(),
                Some("Round 2 Cast"),
                None,
            )
            .await
            .unwrap();

        // 1. Updated (has_updates = true) newer rebroadcast must stay protected from batch dismiss
        // while an older non-dismissed edition is actively in progress, then become dismissible
        // once the older edition is dismissed.
        let m1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "In-Progress Orig",
                url: &Url::parse("https://feeds.example.org/m1").unwrap(),
                author: None,
                published_at: Some(utc("2022-01-01T12:00:00Z")),
                summary: Some("A"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let m2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "In-Progress Orig (Updated)",
                url: &Url::parse("https://feeds.example.org/m2").unwrap(),
                author: None,
                published_at: Some(utc("2026-01-01T12:00:00Z")),
                summary: Some("B"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _ = db.rebroadcast().link_entries_manual(&m1.id, &m2.id, true).await.unwrap();
        sqlx::query(
            "UPDATE entry_state SET progress = 0.45, interaction_updated_at = '2026-05-01T10:00:00Z' WHERE entry_id = ?",
        )
        .bind(&m1.id)
        .execute(db.pool())
        .await
        .unwrap();
        let blocked = db
            .items()
            .archive_batch(
                &ArchiveBatchScope::Items { item_ids: vec![m2.id.clone()], feed_id: None },
                ArchiveBatchOptions::default(),
            )
            .await
            .unwrap();
        assert!(
            blocked.archived_ids.is_empty(),
            "updated rebroadcast m2 must be protected while older unread m1 is in progress"
        );
        // Once m1 is explicitly dismissed, stale partial progress on dismissed m1 must not block m2.
        let _ = db.items().dismiss(&m1.id).await.unwrap();
        let allowed = db
            .items()
            .archive_batch(
                &ArchiveBatchScope::Items { item_ids: vec![m2.id.clone()], feed_id: None },
                ArchiveBatchOptions::default(),
            )
            .await
            .unwrap();
        assert_eq!(allowed.archived_ids, vec![m2.id.clone()]);

        // 2. A 2-cycle-rejected Manual reverse edge must NOT block rescan updates on the winning
        // active AutoMatch forward edge.
        let a = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Cycle Orig",
                url: &Url::parse("https://feeds.example.org/cyc-a").unwrap(),
                author: None,
                published_at: Some(utc("2021-06-01T12:00:00Z")),
                summary: Some("A"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let b = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Cycle Rebroadcast",
                url: &Url::parse("https://feeds.example.org/cyc-b").unwrap(),
                author: None,
                published_at: Some(utc("2025-06-01T12:00:00Z")),
                summary: Some("B"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO rebroadcast_links
                (original_entry_id, rebroadcast_entry_id, status, origin, confidence, match_tier, reasons_json, has_updates, update_reasons_json, created_at, updated_at, hlc)
             VALUES
                (?, ?, 'linked', 'auto_match', 0.90, 'title_and_structure', '[\"exact_core_title\"]', 0, '[]', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', '0000000000002-0001-srv'),
                (?, ?, 'rejected', 'manual', NULL, NULL, '[]', 0, '[]', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', '0000000000002-0001-srv')",
        )
        .bind(&a.id)
        .bind(&b.id)
        .bind(&b.id)
        .bind(&a.id)
        .execute(db.pool())
        .await
        .unwrap();

        let _ = db
            .rebroadcast()
            .apply_feed_scan_results(
                &[AutoRebroadcastEdgeInput {
                    original_entry_id: a.id.clone(),
                    rebroadcast_entry_id: b.id.clone(),
                    confidence: 0.97,
                    match_tier: RebroadcastTier::TitleAndStructure,
                    reasons: vec!["exact_core_title".to_owned(), "update_cue".to_owned()],
                    has_updates: true,
                    update_reasons: vec!["title_update_tag:update".to_owned()],
                }],
                &[],
                None,
            )
            .await
            .unwrap();

        let chain = db.rebroadcast().get_edition_chain(&b.id).await.unwrap().unwrap();
        let b_ed = chain.editions.iter().find(|e| e.entry_id == b.id).unwrap();
        assert!(
            b_ed.has_updates,
            "rescan must update active AutoMatch forward edge despite rejected Manual reverse edge"
        );
    }
}
