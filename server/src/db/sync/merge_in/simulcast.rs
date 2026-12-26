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
use sqlx::{Encode, Sqlite, SqliteConnection, Type};

use super::{
    super::{
        SyncRepo,
        models::{SyncEntryLinkRecord, SyncFeedLinkRecord},
    },
    CleanEchoSkipSet, EchoKeySet, MergeContext,
};
use crate::db::{
    DbResult as Result, EntryKind,
    query_util::{fetch_chunked_by_ids, fetch_chunked_scalar_by_ids},
};

struct CachedLink<S> {
    snapshot: S,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct ExistingFeedLinkRow {
    status: LinkStatus,
    origin: FeedLinkOrigin,
    static_video_feed_id: Option<String>,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

impl From<ExistingFeedLinkRow> for CachedLink<FeedLinkMergeSnapshot> {
    fn from(r: ExistingFeedLinkRow) -> Self {
        let snapshot = FeedLinkMergeSnapshot {
            status: r.status,
            origin: r.origin,
            static_video_feed_id: r.static_video_feed_id,
            updated_at: r.updated_at,
            hlc: r.hlc,
        };
        Self { snapshot, sync_seq: r.sync_seq }
    }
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

impl From<ExistingEntryLinkRow> for CachedLink<EntryLinkMergeSnapshot> {
    fn from(r: ExistingEntryLinkRow) -> Self {
        let snapshot = EntryLinkMergeSnapshot {
            status: r.status,
            origin: r.origin,
            confidence: r.confidence,
            updated_at: r.updated_at,
            hlc: r.hlc,
        };
        Self { snapshot, sync_seq: r.sync_seq }
    }
}

struct PreparedLinkMeta {
    key: (String, String),
    safe_created: UtcDateTime,
    safe_updated: UtcDateTime,
    resolved_hlc: String,
    base_exact: bool,
}

type ResolveLinkFn<S> = fn(Option<&S>, &S, (&str, &str), UtcDateTime) -> (S, bool, bool);

struct LinkTableOps<S, O, E> {
    select_sql: &'static str,
    insert_sql: &'static str,
    update_sql: &'static str,
    echo: fn(&mut CleanEchoSkipSet) -> &mut EchoKeySet<(String, String)>,
    fields: for<'s> fn(&'s S) -> (LinkStatus, O, &'s E, UtcDateTime, &'s str),
    resolve: ResolveLinkFn<S>,
}

const FEED_LINK_OPS: LinkTableOps<FeedLinkMergeSnapshot, FeedLinkOrigin, Option<String>> =
    LinkTableOps {
        select_sql: "SELECT status, origin, static_video_feed_id, updated_at, hlc, sync_seq
                     FROM feed_links WHERE feed_a_id = ? AND feed_b_id = ?",
        insert_sql: "INSERT INTO feed_links
                     (feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        update_sql: "UPDATE feed_links
                     SET status = ?, origin = ?, static_video_feed_id = ?, updated_at = ?, hlc = ?
                     WHERE feed_a_id = ? AND feed_b_id = ?",
        echo: |s| &mut s.feed_links,
        fields: |st| (st.status, st.origin, &st.static_video_feed_id, st.updated_at, &st.hlc),
        resolve: |ex, inc, (a, b), now| {
            let o = resolve_merged_feed_link(ex, inc, a, b, now, true);
            (o.state, o.changed, o.incoming_won)
        },
    };

const ENTRY_LINK_OPS: LinkTableOps<EntryLinkMergeSnapshot, EntryLinkOrigin, Option<f64>> =
    LinkTableOps {
        select_sql: "SELECT status, origin, confidence, updated_at, hlc, sync_seq
                     FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ?",
        insert_sql: "INSERT INTO entry_links
                     (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        update_sql: "UPDATE entry_links
                     SET status = ?, origin = ?, confidence = ?, updated_at = ?, hlc = ?
                     WHERE entry_a_id = ? AND entry_b_id = ?",
        echo: |s| &mut s.entry_links,
        fields: |st| (st.status, st.origin, &st.confidence, st.updated_at, &st.hlc),
        resolve: |ex, inc, _, now| {
            let o = resolve_merged_entry_link(ex, inc, now, true);
            (o.state, o.changed, o.incoming_won)
        },
    };

struct IncomingLink<S> {
    key: (String, String),
    safe_created: UtcDateTime,
    input_exact: bool,
    inc_snap: S,
}

async fn resolve_live_endpoint_ids_in_tx<'a>(
    conn: &mut SqliteConnection,
    ctx: &mut MergeContext<'_>,
    endpoints: impl Iterator<Item = [&'a str; 2]> + Clone + Send,
    extra_ids: impl Iterator<Item = &'a str>,
) -> Result<Vec<String>> {
    let (pair_min, _) = endpoints.size_hint();
    let (extra_min, extra_max) = extra_ids.size_hint();
    let mut raw_ids: Vec<String> =
        Vec::with_capacity(pair_min * 2 + extra_max.unwrap_or(extra_min));
    for pair in endpoints.clone() {
        raw_ids.push(pair[0].to_owned());
        raw_ids.push(pair[1].to_owned());
    }
    for extra in extra_ids {
        raw_ids.push(extra.to_owned());
    }
    ctx.id_resolver.prefetch_live_ids_in_tx(conn, &raw_ids).await?;

    let mut resolved_ids: Vec<String> = Vec::new();
    let mut seen_ids: HashSet<String> = HashSet::new();
    for pair in endpoints {
        for raw_id in pair {
            if let Some(live_id) = ctx.id_resolver.resolve_live_in_tx(conn, raw_id).await?
                && seen_ids.insert(live_id.clone())
            {
                resolved_ids.push(live_id);
            }
        }
    }
    Ok(resolved_ids)
}

async fn prepare_incoming_link_meta_in_tx(
    conn: &mut SqliteConnection,
    ctx: &mut MergeContext<'_>,
    valid_ids: &HashSet<String>,
    raw_pair: (&str, &str),
    timestamps: (UtcDateTime, UtcDateTime),
    raw_hlc: &str,
) -> Result<Option<PreparedLinkMeta>> {
    let Some(resolved_first) = ctx.id_resolver.resolve_live_in_tx(conn, raw_pair.0).await? else {
        return Ok(None);
    };
    let Some(resolved_second) = ctx.id_resolver.resolve_live_in_tx(conn, raw_pair.1).await? else {
        return Ok(None);
    };
    if !valid_ids.contains(&resolved_first) || !valid_ids.contains(&resolved_second) {
        return Ok(None);
    }
    let Some(key) = canonical_link_pair(&resolved_first, &resolved_second) else {
        return Ok(None);
    };

    let (raw_created, raw_updated) = timestamps;
    let safe_created = clamp_incoming_timestamp(raw_created, ctx.now);
    let safe_updated = clamp_incoming_timestamp(raw_updated, ctx.now);
    let resolved_hlc = resolve_or_synthesize_hlc(raw_hlc, Some(safe_updated), ctx.now, ctx.peer_id);
    let base_exact = raw_pair.0 == key.0
        && raw_pair.1 == key.1
        && safe_created == raw_created
        && safe_updated == raw_updated
        && !raw_hlc.trim().is_empty()
        && resolved_hlc == raw_hlc.trim();

    Ok(Some(PreparedLinkMeta { key, safe_created, safe_updated, resolved_hlc, base_exact }))
}

async fn merge_link_record_in_tx<R, S, O, E>(
    conn: &mut SqliteConnection,
    ctx: &mut MergeContext<'_>,
    cache: &mut HashMap<(String, String), Option<CachedLink<S>>>,
    ops: &LinkTableOps<S, O, E>,
    incoming: IncomingLink<S>,
) -> Result<()>
where
    R: for<'r> sqlx::FromRow<'r, sqlx::sqlite::SqliteRow> + Into<CachedLink<S>> + Send + Unpin,
    S: PartialEq + Send + Sync,
    O: Send + Sync + Type<Sqlite> + for<'q> Encode<'q, Sqlite>,
    E: Send + Sync + Type<Sqlite> + for<'q> Encode<'q, Sqlite>,
{
    if !cache.contains_key(&incoming.key) {
        let row: Option<R> = sqlx::query_as(ops.select_sql)
            .bind(&incoming.key.0)
            .bind(&incoming.key.1)
            .fetch_optional(&mut *conn)
            .await?;
        cache.insert(incoming.key.clone(), row.map(Into::into));
    }

    let existing = cache.get(&incoming.key).and_then(Option::as_ref);
    let existing_seq = existing.map(|ex| ex.sync_seq);
    let (state, changed, incoming_won) = (ops.resolve)(
        existing.map(|ex| &ex.snapshot),
        &incoming.inc_snap,
        (&incoming.key.0, &incoming.key.1),
        ctx.now,
    );
    let write_created = match existing_seq {
        None => Some(incoming.safe_created),
        Some(_) if changed => None,
        Some(seq) => {
            if seq > ctx.since_seq || !incoming_won {
                ctx.echo(|s| (ops.echo)(s).taint(incoming.key));
            }
            return Ok(());
        }
    };

    let (status, origin, extra, updated_at, hlc) = (ops.fields)(&state);
    if let Some(created_at) = write_created {
        sqlx::query(ops.insert_sql)
            .bind(&incoming.key.0)
            .bind(&incoming.key.1)
            .bind(status)
            .bind(origin)
            .bind(extra)
            .bind(created_at)
            .bind(updated_at)
            .bind(hlc)
            .execute(&mut *conn)
            .await?;
    } else {
        sqlx::query(ops.update_sql)
            .bind(status)
            .bind(origin)
            .bind(extra)
            .bind(updated_at)
            .bind(hlc)
            .bind(&incoming.key.0)
            .bind(&incoming.key.1)
            .execute(&mut *conn)
            .await?;
    }

    let is_clean = incoming.input_exact
        && (write_created.is_some() || incoming_won)
        && state == incoming.inc_snap;
    ctx.echo(|s| (ops.echo)(s).record(incoming.key.clone(), is_clean));
    cache.insert(
        incoming.key,
        Some(CachedLink { snapshot: state, sync_seq: ctx.since_seq.saturating_add(1) }),
    );
    Ok(())
}

impl SyncRepo<'_> {
    pub(super) async fn merge_incoming_feed_links_in_tx(
        conn: &mut SqliteConnection,
        feed_links: &[SyncFeedLinkRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if feed_links.is_empty() {
            return Ok(());
        }
        let resolved_ids = resolve_live_endpoint_ids_in_tx(
            conn,
            ctx,
            feed_links.iter().map(|r| [r.feed_a_id.as_str(), r.feed_b_id.as_str()]),
            feed_links.iter().filter_map(|r| r.static_video_feed_id.as_deref()),
        )
        .await?;
        if resolved_ids.is_empty() {
            return Ok(());
        }
        let valid_feed_ids: HashSet<String> = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &resolved_ids,
            "SELECT collection_id FROM feed_sources WHERE collection_id IN (",
            ")",
        )
        .await?
        .into_iter()
        .collect();

        let mut cache = HashMap::new();
        for rec in feed_links {
            let Some(meta) = prepare_incoming_link_meta_in_tx(
                conn,
                ctx,
                &valid_feed_ids,
                (&rec.feed_a_id, &rec.feed_b_id),
                (rec.created_at, rec.updated_at),
                &rec.hlc,
            )
            .await?
            else {
                continue;
            };
            let resolved_static = match rec.static_video_feed_id.as_deref() {
                Some(raw) if !raw.trim().is_empty() => {
                    ctx.id_resolver.resolve_live_in_tx(conn, raw).await?
                }
                _ => None,
            };
            let clean_static =
                sanitize_static_video_feed_id(resolved_static.as_deref(), &meta.key.0, &meta.key.1);
            let input_exact = meta.base_exact && rec.static_video_feed_id == clean_static;
            let inc_snap = FeedLinkMergeSnapshot {
                status: rec.status,
                origin: rec.origin,
                static_video_feed_id: clean_static,
                updated_at: meta.safe_updated,
                hlc: meta.resolved_hlc,
            };
            merge_link_record_in_tx::<ExistingFeedLinkRow, _, _, _>(
                conn,
                ctx,
                &mut cache,
                &FEED_LINK_OPS,
                IncomingLink {
                    key: meta.key,
                    safe_created: meta.safe_created,
                    input_exact,
                    inc_snap,
                },
            )
            .await?;
        }
        Ok(())
    }

    pub(super) async fn merge_incoming_entry_links_in_tx(
        conn: &mut SqliteConnection,
        entry_links: &[SyncEntryLinkRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if entry_links.is_empty() {
            return Ok(());
        }
        let resolved_ids = resolve_live_endpoint_ids_in_tx(
            conn,
            ctx,
            entry_links.iter().map(|r| [r.entry_a_id.as_str(), r.entry_b_id.as_str()]),
            std::iter::empty(),
        )
        .await?;
        if resolved_ids.is_empty() {
            return Ok(());
        }
        let valid_entry_ids: HashSet<String> = fetch_chunked_by_ids::<(String, EntryKind), _>(
            conn,
            &resolved_ids,
            "SELECT id, kind FROM entries WHERE merged_into_id IS NULL AND id IN (",
            ")",
        )
        .await?
        .into_iter()
        .filter_map(|(id, kind)| kind.is_reader_openable().then_some(id))
        .collect();

        let mut cache = HashMap::new();
        for rec in entry_links {
            let Some(meta) = prepare_incoming_link_meta_in_tx(
                conn,
                ctx,
                &valid_entry_ids,
                (&rec.entry_a_id, &rec.entry_b_id),
                (rec.created_at, rec.updated_at),
                &rec.hlc,
            )
            .await?
            else {
                continue;
            };
            let clean_conf = sanitize_link_confidence(rec.confidence);
            let input_exact = meta.base_exact && opt_f64_bits_eq(rec.confidence, clean_conf);
            let inc_snap = EntryLinkMergeSnapshot {
                status: rec.status,
                origin: rec.origin,
                confidence: clean_conf,
                updated_at: meta.safe_updated,
                hlc: meta.resolved_hlc,
            };
            merge_link_record_in_tx::<ExistingEntryLinkRow, _, _, _>(
                conn,
                ctx,
                &mut cache,
                &ENTRY_LINK_OPS,
                IncomingLink {
                    key: meta.key,
                    safe_created: meta.safe_created,
                    input_exact,
                    inc_snap,
                },
            )
            .await?;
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
