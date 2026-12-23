use std::collections::{HashMap, HashSet};

use roche_core::{
    UtcDateTime,
    crdt::opt_f64_bits_eq,
    hlc::{clamp_incoming_timestamp, resolve_or_synthesize_hlc},
    simulcast::{
        EntryLinkMergeSnapshot, EntryLinkOrigin, FeedLinkMergeSnapshot, FeedLinkOrigin, LinkStatus,
        canonical_link_pair, resolve_merged_entry_link, resolve_merged_feed_link,
        sanitize_link_confidence, sanitize_static_video_feed_id,
    },
};
use sqlx::SqliteConnection;

use super::{
    super::{
        SyncRepo,
        models::{SyncEntryLinkRecord, SyncFeedLinkRecord},
    },
    MergeContext,
};
use crate::db::{
    DbResult as Result, EntryKind,
    query_util::{fetch_chunked_by_ids, fetch_chunked_scalar_by_ids},
};

#[derive(sqlx::FromRow)]
struct ExistingFeedLinkRow {
    status: LinkStatus,
    origin: FeedLinkOrigin,
    static_video_feed_id: Option<String>,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct ExistingEntryLinkRow {
    status: LinkStatus,
    origin: EntryLinkOrigin,
    confidence: Option<f64>,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

impl SyncRepo<'_> {
    #[allow(clippy::too_many_lines)]
    pub(super) async fn merge_incoming_feed_links_in_tx(
        conn: &mut SqliteConnection,
        feed_links: &[SyncFeedLinkRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if feed_links.is_empty() {
            return Ok(());
        }

        let mut raw_ids: Vec<String> = Vec::with_capacity(feed_links.len() * 3);
        for rec in feed_links {
            raw_ids.push(rec.feed_a_id.clone());
            raw_ids.push(rec.feed_b_id.clone());
            if let Some(ref sv) = rec.static_video_feed_id {
                raw_ids.push(sv.clone());
            }
        }
        ctx.id_resolver.prefetch_live_ids_in_tx(conn, &raw_ids).await?;

        let mut resolved_feed_ids: Vec<String> = Vec::new();
        let mut seen_feed_ids: HashSet<String> = HashSet::new();
        for rec in feed_links {
            if let Some(a) = ctx.id_resolver.resolve_live_in_tx(conn, &rec.feed_a_id).await?
                && seen_feed_ids.insert(a.clone())
            {
                resolved_feed_ids.push(a);
            }
            if let Some(b) = ctx.id_resolver.resolve_live_in_tx(conn, &rec.feed_b_id).await?
                && seen_feed_ids.insert(b.clone())
            {
                resolved_feed_ids.push(b);
            }
        }
        let valid_feed_ids: HashSet<String> = if resolved_feed_ids.is_empty() {
            HashSet::new()
        } else {
            fetch_chunked_scalar_by_ids::<String, _>(
                conn,
                &resolved_feed_ids,
                "SELECT collection_id FROM feed_sources WHERE collection_id IN (",
                ")",
            )
            .await?
            .into_iter()
            .collect()
        };

        let mut existing_cache: HashMap<(String, String), Option<ExistingFeedLinkRow>> =
            HashMap::new();

        for rec in feed_links {
            let Some(resolved_first) =
                ctx.id_resolver.resolve_live_in_tx(conn, &rec.feed_a_id).await?
            else {
                continue;
            };
            let Some(resolved_second) =
                ctx.id_resolver.resolve_live_in_tx(conn, &rec.feed_b_id).await?
            else {
                continue;
            };
            if !valid_feed_ids.contains(&resolved_first)
                || !valid_feed_ids.contains(&resolved_second)
            {
                continue;
            }
            let Some((first_id, second_id)) =
                canonical_link_pair(&resolved_first, &resolved_second)
            else {
                continue;
            };

            let resolved_static = match rec.static_video_feed_id.as_deref() {
                Some(raw_sv) if !raw_sv.trim().is_empty() => {
                    ctx.id_resolver.resolve_live_in_tx(conn, raw_sv).await?
                }
                _ => None,
            };
            let clean_static =
                sanitize_static_video_feed_id(resolved_static.as_deref(), &first_id, &second_id);
            let safe_created = clamp_incoming_timestamp(rec.created_at, ctx.now);
            let safe_updated = clamp_incoming_timestamp(rec.updated_at, ctx.now);
            let resolved_hlc =
                resolve_or_synthesize_hlc(&rec.hlc, Some(safe_updated), ctx.now, ctx.peer_id);

            let input_exact = rec.feed_a_id == first_id
                && rec.feed_b_id == second_id
                && rec.static_video_feed_id == clean_static
                && safe_created == rec.created_at
                && safe_updated == rec.updated_at
                && !rec.hlc.trim().is_empty()
                && resolved_hlc == rec.hlc.trim();

            let key = (first_id.clone(), second_id.clone());
            if !existing_cache.contains_key(&key) {
                let row: Option<ExistingFeedLinkRow> = sqlx::query_as(
                    "SELECT status, origin, static_video_feed_id, updated_at, hlc, sync_seq
                     FROM feed_links
                     WHERE feed_a_id = ? AND feed_b_id = ?",
                )
                .bind(&first_id)
                .bind(&second_id)
                .fetch_optional(&mut *conn)
                .await?;
                existing_cache.insert(key.clone(), row);
            }

            let inc_snap = FeedLinkMergeSnapshot {
                status: rec.status,
                origin: rec.origin,
                static_video_feed_id: clean_static,
                updated_at: safe_updated,
                hlc: resolved_hlc,
            };

            let existing_opt = existing_cache.get(&key).and_then(Option::as_ref);
            let existing_snap = existing_opt.map(|ex| FeedLinkMergeSnapshot {
                status: ex.status,
                origin: ex.origin,
                static_video_feed_id: ex.static_video_feed_id.clone(),
                updated_at: ex.updated_at,
                hlc: ex.hlc.clone(),
            });
            let existing_sync_seq = existing_opt.map_or(0, |ex| ex.sync_seq);

            let outcome = resolve_merged_feed_link(
                existing_snap.as_ref(),
                &inc_snap,
                &first_id,
                &second_id,
                ctx.now,
                true,
            );

            match existing_snap {
                None => {
                    sqlx::query(
                        "INSERT INTO feed_links
                         (feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    )
                    .bind(&first_id)
                    .bind(&second_id)
                    .bind(outcome.state.status)
                    .bind(outcome.state.origin)
                    .bind(outcome.state.static_video_feed_id.as_deref())
                    .bind(safe_created)
                    .bind(outcome.state.updated_at)
                    .bind(&outcome.state.hlc)
                    .execute(&mut *conn)
                    .await?;

                    let is_clean = input_exact && outcome.state == inc_snap;
                    ctx.echo(|s| {
                        s.feed_links.record((first_id.clone(), second_id.clone()), is_clean);
                    });
                    existing_cache.insert(
                        key,
                        Some(ExistingFeedLinkRow {
                            status: outcome.state.status,
                            origin: outcome.state.origin,
                            static_video_feed_id: outcome.state.static_video_feed_id,
                            updated_at: outcome.state.updated_at,
                            hlc: outcome.state.hlc,
                            sync_seq: ctx.since_seq.saturating_add(1),
                        }),
                    );
                }
                Some(_) => {
                    if outcome.changed {
                        sqlx::query(
                            "UPDATE feed_links
                             SET status = ?, origin = ?, static_video_feed_id = ?, updated_at = ?, hlc = ?
                             WHERE feed_a_id = ? AND feed_b_id = ?",
                        )
                        .bind(outcome.state.status)
                        .bind(outcome.state.origin)
                        .bind(outcome.state.static_video_feed_id.as_deref())
                        .bind(outcome.state.updated_at)
                        .bind(&outcome.state.hlc)
                        .bind(&first_id)
                        .bind(&second_id)
                        .execute(&mut *conn)
                        .await?;

                        let is_clean =
                            input_exact && outcome.incoming_won && outcome.state == inc_snap;
                        ctx.echo(|s| {
                            s.feed_links.record((first_id.clone(), second_id.clone()), is_clean);
                        });
                        existing_cache.insert(
                            key,
                            Some(ExistingFeedLinkRow {
                                status: outcome.state.status,
                                origin: outcome.state.origin,
                                static_video_feed_id: outcome.state.static_video_feed_id,
                                updated_at: outcome.state.updated_at,
                                hlc: outcome.state.hlc,
                                sync_seq: ctx.since_seq.saturating_add(1),
                            }),
                        );
                    } else if existing_sync_seq > ctx.since_seq || !outcome.incoming_won {
                        ctx.echo(|s| s.feed_links.taint((first_id.clone(), second_id.clone())));
                    }
                }
            }
        }

        Ok(())
    }

    #[allow(clippy::too_many_lines)]
    pub(super) async fn merge_incoming_entry_links_in_tx(
        conn: &mut SqliteConnection,
        entry_links: &[SyncEntryLinkRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if entry_links.is_empty() {
            return Ok(());
        }

        let mut raw_ids: Vec<String> = Vec::with_capacity(entry_links.len() * 2);
        for rec in entry_links {
            raw_ids.push(rec.entry_a_id.clone());
            raw_ids.push(rec.entry_b_id.clone());
        }
        ctx.id_resolver.prefetch_live_ids_in_tx(conn, &raw_ids).await?;

        let mut resolved_entry_ids: Vec<String> = Vec::new();
        let mut seen_entry_ids: HashSet<String> = HashSet::new();
        for rec in entry_links {
            if let Some(a) = ctx.id_resolver.resolve_live_in_tx(conn, &rec.entry_a_id).await?
                && seen_entry_ids.insert(a.clone())
            {
                resolved_entry_ids.push(a);
            }
            if let Some(b) = ctx.id_resolver.resolve_live_in_tx(conn, &rec.entry_b_id).await?
                && seen_entry_ids.insert(b.clone())
            {
                resolved_entry_ids.push(b);
            }
        }
        let valid_reader_entry_ids: HashSet<String> = if resolved_entry_ids.is_empty() {
            HashSet::new()
        } else {
            fetch_chunked_by_ids::<(String, EntryKind), _>(
                conn,
                &resolved_entry_ids,
                "SELECT id, kind FROM entries WHERE merged_into_id IS NULL AND id IN (",
                ")",
            )
            .await?
            .into_iter()
            .filter_map(|(id, kind)| kind.is_reader_openable().then_some(id))
            .collect()
        };

        let mut existing_cache: HashMap<(String, String), Option<ExistingEntryLinkRow>> =
            HashMap::new();

        for rec in entry_links {
            let Some(resolved_first) =
                ctx.id_resolver.resolve_live_in_tx(conn, &rec.entry_a_id).await?
            else {
                continue;
            };
            let Some(resolved_second) =
                ctx.id_resolver.resolve_live_in_tx(conn, &rec.entry_b_id).await?
            else {
                continue;
            };
            if !valid_reader_entry_ids.contains(&resolved_first)
                || !valid_reader_entry_ids.contains(&resolved_second)
            {
                continue;
            }
            let Some((first_id, second_id)) =
                canonical_link_pair(&resolved_first, &resolved_second)
            else {
                continue;
            };

            let clean_conf = sanitize_link_confidence(rec.confidence);
            let safe_created = clamp_incoming_timestamp(rec.created_at, ctx.now);
            let safe_updated = clamp_incoming_timestamp(rec.updated_at, ctx.now);
            let resolved_hlc =
                resolve_or_synthesize_hlc(&rec.hlc, Some(safe_updated), ctx.now, ctx.peer_id);

            let input_exact = rec.entry_a_id == first_id
                && rec.entry_b_id == second_id
                && opt_f64_bits_eq(rec.confidence, clean_conf)
                && safe_created == rec.created_at
                && safe_updated == rec.updated_at
                && !rec.hlc.trim().is_empty()
                && resolved_hlc == rec.hlc.trim();

            let key = (first_id.clone(), second_id.clone());
            if !existing_cache.contains_key(&key) {
                let row: Option<ExistingEntryLinkRow> = sqlx::query_as(
                    "SELECT status, origin, confidence, updated_at, hlc, sync_seq
                     FROM entry_links
                     WHERE entry_a_id = ? AND entry_b_id = ?",
                )
                .bind(&first_id)
                .bind(&second_id)
                .fetch_optional(&mut *conn)
                .await?;
                existing_cache.insert(key.clone(), row);
            }

            let inc_snap = EntryLinkMergeSnapshot {
                status: rec.status,
                origin: rec.origin,
                confidence: clean_conf,
                updated_at: safe_updated,
                hlc: resolved_hlc,
            };

            let existing_opt = existing_cache.get(&key).and_then(Option::as_ref);
            let existing_snap = existing_opt.map(|ex| EntryLinkMergeSnapshot {
                status: ex.status,
                origin: ex.origin,
                confidence: ex.confidence,
                updated_at: ex.updated_at,
                hlc: ex.hlc.clone(),
            });
            let existing_sync_seq = existing_opt.map_or(0, |ex| ex.sync_seq);

            let outcome =
                resolve_merged_entry_link(existing_snap.as_ref(), &inc_snap, ctx.now, true);

            match existing_snap {
                None => {
                    sqlx::query(
                        "INSERT INTO entry_links
                         (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    )
                    .bind(&first_id)
                    .bind(&second_id)
                    .bind(outcome.state.status)
                    .bind(outcome.state.origin)
                    .bind(outcome.state.confidence)
                    .bind(safe_created)
                    .bind(outcome.state.updated_at)
                    .bind(&outcome.state.hlc)
                    .execute(&mut *conn)
                    .await?;

                    let is_clean = input_exact && outcome.state == inc_snap;
                    ctx.echo(|s| {
                        s.entry_links.record((first_id.clone(), second_id.clone()), is_clean);
                    });
                    existing_cache.insert(
                        key,
                        Some(ExistingEntryLinkRow {
                            status: outcome.state.status,
                            origin: outcome.state.origin,
                            confidence: outcome.state.confidence,
                            updated_at: outcome.state.updated_at,
                            hlc: outcome.state.hlc,
                            sync_seq: ctx.since_seq.saturating_add(1),
                        }),
                    );
                }
                Some(_) => {
                    if outcome.changed {
                        sqlx::query(
                            "UPDATE entry_links
                             SET status = ?, origin = ?, confidence = ?, updated_at = ?, hlc = ?
                             WHERE entry_a_id = ? AND entry_b_id = ?",
                        )
                        .bind(outcome.state.status)
                        .bind(outcome.state.origin)
                        .bind(outcome.state.confidence)
                        .bind(outcome.state.updated_at)
                        .bind(&outcome.state.hlc)
                        .bind(&first_id)
                        .bind(&second_id)
                        .execute(&mut *conn)
                        .await?;

                        let is_clean =
                            input_exact && outcome.incoming_won && outcome.state == inc_snap;
                        ctx.echo(|s| {
                            s.entry_links.record((first_id.clone(), second_id.clone()), is_clean);
                        });
                        existing_cache.insert(
                            key,
                            Some(ExistingEntryLinkRow {
                                status: outcome.state.status,
                                origin: outcome.state.origin,
                                confidence: outcome.state.confidence,
                                updated_at: outcome.state.updated_at,
                                hlc: outcome.state.hlc,
                                sync_seq: ctx.since_seq.saturating_add(1),
                            }),
                        );
                    } else if existing_sync_seq > ctx.since_seq || !outcome.incoming_won {
                        ctx.echo(|s| s.entry_links.taint((first_id.clone(), second_id.clone())));
                    }
                }
            }
        }

        Ok(())
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use jiff::SignedDuration;
    use roche_core::{
        UtcDateTime,
        domain::{ContentType, FeedType},
        hlc::HlcTimestamp,
        simulcast::{EntryLinkOrigin, FeedLinkOrigin, LinkStatus, canonical_link_pair},
    };
    use url::Url;

    use crate::db::{Db, NewItem, PeerSyncRequest, SyncEntryLinkRecord, SyncFeedLinkRecord};

    #[tokio::test]
    async fn peer_sync_roundtrip_feed_links_entry_links_lww_and_merge_repointing() {
        let server_a = Db::connect("sqlite::memory:").await.unwrap();
        let server_b = Db::connect("sqlite::memory:").await.unwrap();

        // 1. Seed two feeds + two items on Server A and link both feeds and entries
        let pod_feed = server_a
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://syncpod.example.com/feed.xml").unwrap(),
                Some("Sync Pod"),
                None,
            )
            .await
            .unwrap();
        let yt_feed = server_a
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC6234567890123456789012",
                )
                .unwrap(),
                Some("Sync YT"),
                None,
            )
            .await
            .unwrap();
        let pod_item = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Sync Ep 1",
                url: &Url::parse("https://syncpod.example.com/ep1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let yt_item = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Sync Ep 1 Video",
                url: &Url::parse("https://www.youtube.com/watch?v=aqz-KE-bpKQ").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        server_a
            .simulcast()
            .link_feeds(&pod_feed.id, &yt_feed.id, FeedLinkOrigin::Manual, Some(&yt_feed.id))
            .await
            .unwrap();
        server_a
            .simulcast()
            .link_entries(&pod_item.id, &yt_item.id, EntryLinkOrigin::AutoMatch, Some(0.88))
            .await
            .unwrap();

        // 2. Pull full state from Server A and apply to Server B
        let pull_a = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: 0,
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap()
            .0;
        assert_eq!(pull_a.feed_links.len(), 1);
        assert_eq!(pull_a.entry_links.len(), 1);
        assert_eq!(pull_a.feed_links[0].status, LinkStatus::Linked);
        assert_eq!(pull_a.feed_links[0].static_video_feed_id.as_deref(), Some(yt_feed.id.as_str()));
        assert_eq!(pull_a.entry_links[0].status, LinkStatus::Linked);
        assert_eq!(pull_a.entry_links[0].confidence, Some(0.88));

        let _ = server_b
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-a".to_owned(),
                entries: pull_a.entries,
                collection_entries: pull_a.collection_entries,
                feed_links: pull_a.feed_links,
                entry_links: pull_a.entry_links,
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();

        // Verify Server B now has both active links
        assert_eq!(server_b.simulcast().list_feed_links().await.unwrap().len(), 1);
        assert_eq!(server_b.simulcast().list_linked_entries(&pod_item.id).await.unwrap().len(), 1);

        // 3. Server B splits the entry link and unlinks the feed pair (`linked -> rejected`)
        //    and pushes delta back to Server A with `omit_unchanged_echo = true`.
        let b_seq_before = pull_a.sync_seq;
        let now = UtcDateTime::now();
        let reject_hlc = HlcTimestamp::new(now.timestamp_millis() + 5_000, 1, "peer-b").encode();
        let (fa, fb) = canonical_link_pair(&pod_feed.id, &yt_feed.id).unwrap();
        let (ea, eb) = canonical_link_pair(&pod_item.id, &yt_item.id).unwrap();

        let reject_resp = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: b_seq_before,
                omit_unchanged_echo: true,
                feed_links: vec![SyncFeedLinkRecord {
                    feed_a_id: fa.clone(),
                    feed_b_id: fb.clone(),
                    status: LinkStatus::Rejected,
                    origin: FeedLinkOrigin::Manual,
                    static_video_feed_id: None,
                    created_at: now,
                    updated_at: now,
                    hlc: reject_hlc.clone(),
                }],
                entry_links: vec![SyncEntryLinkRecord {
                    entry_a_id: ea.clone(),
                    entry_b_id: eb.clone(),
                    status: LinkStatus::Rejected,
                    origin: EntryLinkOrigin::Manual,
                    confidence: None,
                    created_at: now,
                    updated_at: now,
                    hlc: reject_hlc.clone(),
                }],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap()
            .0;

        // Clean push with omit_unchanged_echo=true must NOT echo back!
        assert!(reject_resp.feed_links.is_empty(), "clean feed_link must not echo");
        assert!(reject_resp.entry_links.is_empty(), "clean entry_link must not echo");
        assert_eq!(server_a.simulcast().list_feed_links().await.unwrap(), Vec::new());
        assert!(server_a.simulcast().list_linked_entries(&pod_item.id).await.unwrap().is_empty());

        // 4. Stale older `linked` update from peer-c must lose to newer `rejected`!
        let stale_ts = now - SignedDuration::from_mins(30);
        let stale_hlc = HlcTimestamp::new(stale_ts.timestamp_millis(), 1, "peer-c").encode();
        let _ = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-c".to_owned(),
                since_seq: reject_resp.sync_seq,
                entry_links: vec![SyncEntryLinkRecord {
                    entry_a_id: ea.clone(),
                    entry_b_id: eb.clone(),
                    status: LinkStatus::Linked,
                    origin: EntryLinkOrigin::AutoMatch,
                    confidence: Some(0.95),
                    created_at: stale_ts,
                    updated_at: stale_ts,
                    hlc: stale_hlc,
                }],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();
        assert!(
            server_a.simulcast().list_linked_entries(&pod_item.id).await.unwrap().is_empty(),
            "stale linked record must not override newer rejected record"
        );

        // 5. Newer `rejected -> linked` transition wins AND sanitizes bogus confidence/static_video_feed_id
        let relink_hlc = HlcTimestamp::new(now.timestamp_millis() + 10_000, 1, "peer-b").encode();
        let relink_resp = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: reject_resp.sync_seq,
                omit_unchanged_echo: true,
                feed_links: vec![SyncFeedLinkRecord {
                    feed_a_id: fa.clone(),
                    feed_b_id: fb.clone(),
                    status: LinkStatus::Linked,
                    origin: FeedLinkOrigin::Manual,
                    static_video_feed_id: Some("bogus-feed-id".to_owned()),
                    created_at: now,
                    updated_at: now,
                    hlc: relink_hlc.clone(),
                }],
                entry_links: vec![SyncEntryLinkRecord {
                    entry_a_id: ea.clone(),
                    entry_b_id: eb.clone(),
                    status: LinkStatus::Linked,
                    origin: EntryLinkOrigin::Manual,
                    confidence: Some(2.5),
                    created_at: now,
                    updated_at: now,
                    hlc: relink_hlc,
                }],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap()
            .0;

        // Sanitized records MUST be echoed back even with omit_unchanged_echo=true!
        assert_eq!(relink_resp.feed_links.len(), 1);
        assert_eq!(relink_resp.feed_links[0].static_video_feed_id, None);
        assert_eq!(relink_resp.entry_links.len(), 1);
        assert_eq!(relink_resp.entry_links[0].confidence, Some(1.0));
        assert_eq!(server_a.simulcast().list_feed_links().await.unwrap().len(), 1);
        assert_eq!(server_a.simulcast().list_linked_entries(&pod_item.id).await.unwrap().len(), 1);

        // 6. Incoming entry_link referencing a `merged_into_id` duplicate re-points cleanly onto canonical!
        let dup_item = server_a
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Merged Dup",
                url: &Url::parse("https://sync.example.com/dup").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let other_item = server_a
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Other Target",
                url: &Url::parse("https://sync.example.com/other").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        server_a.catalog().merge_entries(&dup_item.id, &pod_item.id).await.unwrap();

        let redirect_hlc = HlcTimestamp::new(now.timestamp_millis() + 15_000, 1, "peer-b").encode();
        let _ = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                entry_links: vec![
                    // Should re-point `dup_item` -> `pod_item` and link `(pod_item, other_item)`
                    SyncEntryLinkRecord {
                        entry_a_id: dup_item.id.clone(),
                        entry_b_id: other_item.id.clone(),
                        status: LinkStatus::Linked,
                        origin: EntryLinkOrigin::Manual,
                        confidence: None,
                        created_at: now,
                        updated_at: now,
                        hlc: redirect_hlc.clone(),
                    },
                    // Self-loop after redirect (`dup_item` -> `pod_item`) must be ignored!
                    SyncEntryLinkRecord {
                        entry_a_id: dup_item.id.clone(),
                        entry_b_id: pod_item.id.clone(),
                        status: LinkStatus::Linked,
                        origin: EntryLinkOrigin::Manual,
                        confidence: None,
                        created_at: now,
                        updated_at: now,
                        hlc: redirect_hlc,
                    },
                ],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();

        let pod_linked: Vec<String> = server_a
            .simulcast()
            .list_linked_entries(&pod_item.id)
            .await
            .unwrap()
            .into_iter()
            .map(|s| s.entry_id)
            .collect();
        assert!(pod_linked.contains(&other_item.id));
        assert!(!pod_linked.contains(&dup_item.id));
        assert!(!pod_linked.contains(&pod_item.id));

        // 7. M3: Incoming `entry_links` referencing a non-reader Book entry are ignored.
        let book = server_a
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(crate::db::EntryKind::Book),
                title: "Neuromancer".to_owned(),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let bad_hlc = HlcTimestamp::new(now.timestamp_millis() + 20_000, 1, "peer-b").encode();
        let _ = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                entry_links: vec![SyncEntryLinkRecord {
                    entry_a_id: pod_item.id.clone(),
                    entry_b_id: book.id.clone(),
                    status: LinkStatus::Linked,
                    origin: EntryLinkOrigin::Manual,
                    confidence: None,
                    created_at: now,
                    updated_at: now,
                    hlc: bad_hlc,
                }],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();
        assert!(
            server_a
                .simulcast()
                .list_linked_entries(&pod_item.id)
                .await
                .unwrap()
                .iter()
                .all(|s| s.entry_id != book.id)
        );
    }

    #[tokio::test]
    async fn m1_private_feed_entry_links_are_not_exported_or_pulled_as_stubs() {
        let server_a = Db::connect("sqlite::memory:").await.unwrap();

        let pub_feed = server_a
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://public.example.com/rss.xml").unwrap(),
                Some("Public Blog"),
                None,
            )
            .await
            .unwrap();
        let pub_item = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pub_feed.id),
                title: "Public Post",
                url: &Url::parse("https://public.example.com/post-1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        // Private/LAN feed (`http://192.168.1.10/rss.xml`) with a pure private-feed item.
        let priv_feed = server_a
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("http://192.168.1.10/rss.xml").unwrap(),
                Some("LAN Intranet"),
                None,
            )
            .await
            .unwrap();
        let priv_item = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&priv_feed.id),
                title: "Internal Memo",
                url: &Url::parse("http://192.168.1.10/memo-1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        server_a
            .simulcast()
            .link_entries(&pub_item.id, &priv_item.id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        server_a
            .simulcast()
            .link_feeds(&pub_feed.id, &priv_feed.id, FeedLinkOrigin::Manual, None)
            .await
            .unwrap();

        let (resp, _) = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: 0,
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();

        assert!(
            resp.entries.iter().all(|e| e.id != priv_item.id && e.id != priv_feed.id),
            "pure private-feed entry must never leak into outgoing sync entries (even as a stub)"
        );
        assert!(
            resp.entry_links.is_empty(),
            "entry_links referencing pure private-feed items must not be exported"
        );
        assert!(
            resp.feed_links.is_empty(),
            "feed_links referencing private/LAN feeds must not be exported"
        );
    }

    #[tokio::test]
    async fn major3_same_batch_entry_links_and_consumption_log_prunes_older_sibling_queues() {
        let server_a = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();

        let pod_feed = server_a
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://pod-m3.example.com/feed.xml").unwrap(),
                Some("Pod M3"),
                None,
            )
            .await
            .unwrap();
        let pod_item = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Ep M3",
                url: &Url::parse("https://pod-m3.example.com/ep1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:m3', ?, 'audio', 'https://cdn.example.com/m3.mp3', 1200)",
        )
        .bind(&pod_item.id)
        .execute(server_a.pool())
        .await
        .unwrap();

        let yt_feed = server_a
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC1034567890123456789012",
                )
                .unwrap(),
                Some("YT M3"),
                None,
            )
            .await
            .unwrap();
        let yt_item = server_a
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Ep M3 Video",
                url: &Url::parse("https://www.youtube.com/watch?v=9bZkp7q19f0").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // Seed older Want & Audio Up Next memberships on the Podcast sibling (entries are NOT linked yet!).
        server_a
            .audio_queue()
            .add_to_audio_queue(&pod_item.id, roche_core::domain::AudioQueuePlacement::End, None)
            .await
            .unwrap();
        server_a
            .catalog()
            .add_collection_entry(
                roche_core::identity::WANT_TO_READ_COLLECTION_ID,
                &pod_item.id,
                None,
            )
            .await
            .unwrap();

        let (ea, eb) = canonical_link_pair(&pod_item.id, &yt_item.id).unwrap();
        let link_hlc = HlcTimestamp::new(now.timestamp_millis() + 5_000, 1, "peer-b").encode();
        let log_hlc = HlcTimestamp::new(now.timestamp_millis() + 6_000, 1, "peer-b").encode();

        // Push BOTH `entry_links` and `consumption_log` (Consumed on YouTube) in ONE PeerSyncRequest!
        let _ = server_a
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                entry_links: vec![SyncEntryLinkRecord {
                    entry_a_id: ea,
                    entry_b_id: eb,
                    status: LinkStatus::Linked,
                    origin: EntryLinkOrigin::Manual,
                    confidence: None,
                    created_at: now,
                    updated_at: now,
                    hlc: link_hlc,
                }],
                consumption_log: vec![crate::db::SyncConsumptionLogRecord {
                    id: roche_core::identity::deterministic_auto_consumption_log_id(&yt_item.id),
                    entry_id: yt_item.id.clone(),
                    ts: now,
                    status: crate::db::ConsumptionStatus::Consumed,
                    notes: None,
                    created_at: Some(now),
                    hlc: log_hlc,
                }],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();

        let remaining_pod_queues: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM collection_entries
             WHERE entry_id = ? AND collection_id IN (?, ?)",
        )
        .bind(&pod_item.id)
        .bind(roche_core::identity::UP_NEXT_COLLECTION_ID)
        .bind(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
        .fetch_one(server_a.pool())
        .await
        .unwrap();
        assert_eq!(
            remaining_pod_queues, 0,
            "same-batch entry_links + consumption_log must prune older Want & Audio Up Next memberships on linked sibling"
        );
    }
}
