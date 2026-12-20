use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    boards::{BOARD_STATE_GRACE_HOURS, BoardOrderMode, BoardSourceSpec, HackerNewsSection},
    identity::{board_natural_key, deterministic_board_id, deterministic_item_id},
};
use url::Url;

use super::*;
use crate::db::{
    CollectionRole, ContentType, Db, InboxState, NewItem, entries_core::resolve_dedup_entry_id,
};

fn sample_candidate(
    external_id: &str,
    rank: i64,
    title: &str,
    url: &str,
    published_ts: i64,
) -> BoardPollCandidate {
    BoardPollCandidate {
        external_id: external_id.to_owned(),
        rank,
        title: title.to_owned(),
        url: url.to_owned(),
        discussion_url: Some(format!("https://news.ycombinator.com/item?id={external_id}")),
        author: Some("pg".to_owned()),
        domain: Some("example.com".to_owned()),
        published_at: Some(UtcDateTime::from_unix_secs(published_ts).unwrap()),
        score: Some(120),
        comment_count: Some(45),
        summary: None,
        self_text_html: None,
        metadata_json: "{}".to_owned(),
    }
}

#[tokio::test]
async fn test_board_crud_archive_reactivate_and_delete_tombstone() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);

    let board = db.boards().create(&spec, None, None, 30).await.unwrap();
    assert_eq!(board.id, deterministic_board_id("hacker_news", "top"));
    assert_eq!(board.title, "Hacker News");
    assert!(board.is_active);
    assert_eq!(db.boards().list().await.unwrap().len(), 1);

    // Duplicate active creation conflicts
    let dup_err = db.boards().create(&spec, None, None, 30).await.unwrap_err();
    assert!(matches!(dup_err, crate::db::DbError::Conflict(_)));

    // Update + archive + reactivate via create
    assert!(
        db.boards()
            .update(
                &board.id,
                Some("HN Front"),
                Some(BoardOrderMode::Chronological),
                Some(15),
                None
            )
            .await
            .unwrap()
    );
    let updated = db.boards().get(&board.id).await.unwrap().unwrap();
    assert_eq!(updated.title, "HN Front");
    assert_eq!(updated.order_mode, BoardOrderMode::Chronological);
    assert_eq!(updated.poll_interval, 15);

    assert!(db.boards().archive(&board.id).await.unwrap());
    assert!(!db.boards().get(&board.id).await.unwrap().unwrap().is_active);

    let reactivated = db.boards().create(&spec, Some("HN Restored"), None, 20).await.unwrap();
    assert_eq!(reactivated.id, board.id);
    assert!(reactivated.is_active);
    assert_eq!(reactivated.title, "HN Restored");

    // Delete records `'board'` tombstone with natural_key
    assert!(db.boards().delete(&board.id).await.unwrap());
    assert!(db.boards().get(&board.id).await.unwrap().is_none());
    let tomb_exists: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'board' AND natural_key = ?",
    )
    .bind(board_natural_key("hacker_news", "top"))
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(tomb_exists.is_some());
}

#[tokio::test]
async fn test_snapshot_replace_isolation_dismiss_backfill_and_48h_pruning() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();

    let batch1 = BoardPollBatch {
        items: vec![
            sample_candidate("101", 1, "Story One", "https://example.com/1", 1_700_000_100),
            sample_candidate("102", 2, "Story Two", "https://example.com/2", 1_700_000_300),
            sample_candidate("103", 3, "Story Three", "https://example.com/3", 1_700_000_200),
        ],
    };
    let inserted = db.boards().record_poll_batch(&board.id, &batch1).await.unwrap();
    assert_eq!(inserted, 3);

    // Strict isolation: board items NEVER pollute entries, entries_fts, or unread_items_count
    let entry_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries WHERE url LIKE 'https://example.com/%'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let fts_hits: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Story'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(entry_count, 0);
    assert_eq!(fts_hits, 0);
    assert_eq!(db.items().count_unread().await.unwrap(), 0);

    // Ranked vs Chronological ordering
    let ranked =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(
        ranked.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
        vec!["101", "102", "103"]
    );
    let chronological = db
        .boards()
        .list_items_view(&board.id, BoardOrderMode::Chronological, false, 0, 10)
        .await
        .unwrap();
    assert_eq!(
        chronological.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
        vec!["102", "103", "101"]
    );

    // Mark seen + dismiss + undismiss
    let seen = db.boards().mark_seen(&board.id, "101").await.unwrap();
    assert!(seen.seen_at.is_some());
    let dismissed = db.boards().dismiss_item(&board.id, "102").await.unwrap();
    assert!(dismissed.dismissed_at.is_some());
    let visible =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(
        visible.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
        vec!["101", "103"]
    );
    let undismissed = db.boards().undismiss_item(&board.id, "102").await.unwrap();
    assert!(undismissed.dismissed_at.is_none());

    // Atomic snapshot replace removes "103", keeps "101" and adds "104"
    let _ = db.boards().dismiss_item(&board.id, "103").await.unwrap();
    let batch2 = BoardPollBatch {
        items: vec![
            sample_candidate("101", 1, "Story One", "https://example.com/1", 1_700_000_100),
            sample_candidate("104", 2, "Story Four", "https://example.com/4", 1_700_000_400),
        ],
    };
    db.boards().record_poll_batch(&board.id, &batch2).await.unwrap();
    let after_replace =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, true, 0, 10).await.unwrap();
    assert_eq!(
        after_replace.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
        vec!["101", "104"]
    );

    // Age "103" (absent from snapshot) and "101" (still in snapshot) beyond 48h
    let old_ts = UtcDateTime::now() - SignedDuration::from_hours(BOARD_STATE_GRACE_HOURS + 5);
    sqlx::query(
        "UPDATE board_item_states SET last_seen_in_snapshot_at = ?, updated_at = ?
         WHERE board_id = ? AND external_id IN ('101', '103')",
    )
    .bind(old_ts)
    .bind(old_ts)
    .bind(&board.id)
    .execute(db.pool())
    .await
    .unwrap();

    let pruned = db.boards().prune_expired_item_states(BOARD_STATE_GRACE_HOURS).await.unwrap();
    assert_eq!(pruned, 1, "only absent >48h state '103' should be pruned");

    let remaining_ids: Vec<String> = sqlx::query_scalar(
        "SELECT external_id FROM board_item_states WHERE board_id = ? ORDER BY external_id ASC",
    )
    .bind(&board.id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(remaining_ids, vec!["101", "102"]);
    let state_tombs: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM sync_tombstones WHERE natural_key LIKE '%103%'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(state_tombs, 0, "pruning board_item_states must never record tombstones");
}

#[tokio::test]
async fn test_dedup_and_promotion_all_actions_and_discussions_projection() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();

    // Pre-seed an existing arXiv paper entry so canonical arXiv dedup triggers
    let existing_paper_url = Url::parse("https://arxiv.org/abs/2301.07041").unwrap();
    let existing_paper = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Existing Paper",
            url: &existing_paper_url,
            author: Some("Researcher"),
            published_at: None,
            summary: Some("Paper abstract"),
            content_type: ContentType::Paper,
        })
        .await
        .unwrap();
    sqlx::query("INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id) VALUES ('arxiv', '2301.07041', ?)")
        .bind(&existing_paper.id)
        .execute(db.pool())
        .await
        .unwrap();

    let batch = BoardPollBatch {
        items: vec![
            sample_candidate(
                "201",
                1,
                "HN Paper Link",
                "https://arxiv.org/abs/2301.07041",
                1_700_000_100,
            ),
            sample_candidate("202", 2, "Fresh Article", "https://example.com/fresh", 1_700_000_200),
            sample_candidate("203", 3, "Star Article", "https://example.com/star", 1_700_000_300),
            sample_candidate("204", 4, "Tag Article", "https://example.com/tag", 1_700_000_400),
            sample_candidate("205", 5, "List Article", "https://example.com/list", 1_700_000_500),
        ],
    };
    db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

    // Board list view shows canonical dedup link to existing paper immediately
    let views =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(views.items[0].linked_entry_id.as_deref(), Some(existing_paper.id.as_str()));

    // 1. Promote existing paper via Queue -> reuses existing canonical entry, attaches HN identifier & discussions!
    let item_201 = db.boards().get_item(&board.id, "201").await.unwrap().unwrap();
    let promo_paper = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_201,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Queue,
        )
        .await
        .unwrap();
    assert!(!promo_paper.created_new);
    assert_eq!(promo_paper.entry_id, existing_paper.id);
    assert!(promo_paper.item.in_want_to_read);
    assert_eq!(promo_paper.item.discussions.len(), 1);
    assert_eq!(promo_paper.item.discussions[0].source, "hacker_news");
    assert_eq!(promo_paper.item.discussions[0].url, "https://news.ycombinator.com/item?id=201");

    // 2. Promote fresh item via Queue -> inbox_state stays 'none' (NEVER Feed Inbox!)
    let item_202 = db.boards().get_item(&board.id, "202").await.unwrap().unwrap();
    let promo_queue = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_202,
            &BoardPromoteContent {
                title: None,
                authors: vec!["Author A".to_owned()],
                published_at: None,
                release_year: None,
                content_html: Some("<p>Cached reader HTML</p>".to_owned()),
                summary: Some("Cached summary".to_owned()),
                thumbnail_url: None,
            },
            &BoardPromoteAction::Queue,
        )
        .await
        .unwrap();
    assert!(promo_queue.created_new);
    assert!(!promo_queue.needs_html_enrichment);
    assert_eq!(promo_queue.item.inbox_state, InboxState::None);
    assert!(promo_queue.item.in_want_to_read);
    assert_eq!(promo_queue.item.content_html.as_deref(), Some("<p>Cached reader HTML</p>"));
    assert_eq!(promo_queue.item.discussions.len(), 1);

    // 3. Promote same item via Finish -> logs 'consumed', progress=1.0, removes from Queue, idempotent on repeat
    let promo_finish = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_202,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    assert!(!promo_finish.created_new);
    assert!(promo_finish.item.is_finished);
    assert!(!promo_finish.item.in_want_to_read);
    assert!((promo_finish.item.read_progress - 1.0).abs() < f64::EPSILON);

    let _ = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_202,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    let consumed_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
    )
    .bind(&promo_finish.entry_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(consumed_count, 1, "repeated auto-finish without notes must be idempotent");

    // 4. Promote via Star
    let item_203 = db.boards().get_item(&board.id, "203").await.unwrap().unwrap();
    let promo_star = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_203,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Star,
        )
        .await
        .unwrap();
    assert!(promo_star.item.is_favorite);
    assert_eq!(promo_star.item.inbox_state, InboxState::None);

    // 5. Promote via Tag
    let item_204 = db.boards().get_item(&board.id, "204").await.unwrap().unwrap();
    let promo_tag = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_204,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Tag { tag_id: None, tag_name: Some("systems".to_owned()) },
        )
        .await
        .unwrap();
    assert_eq!(promo_tag.item.tag_names.0, vec!["systems"]);

    // 6. Promote via List
    let custom_list = db
        .catalog()
        .create_manual_collection("Weekend Reads", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let item_205 = db.boards().get_item(&board.id, "205").await.unwrap().unwrap();
    let promo_list = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_205,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::List { list_slug_or_id: custom_list.id.clone() },
        )
        .await
        .unwrap();
    let in_list: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(&custom_list.id)
    .bind(&promo_list.entry_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(in_list.is_some());

    // Board list now reflects inline status badges for all promoted items!
    let views_after =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert!(views_after.items[0].in_want_to_read);
    assert!(views_after.items[1].is_finished);
    assert!(views_after.items[2].is_favorite);
}

#[tokio::test]
async fn test_board_feed_matching_coupled_dismiss_finish_and_live_discussions() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
        .await
        .unwrap();

    // Feed entry uses http + www + trailing slash + utm tracking param.
    let feed_item_url =
        Url::parse("http://www.blog.example.com/posts/deep-dive/?utm_source=rss").unwrap();
    let feed_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Deep Dive Post",
            url: &feed_item_url,
            author: Some("Alice"),
            published_at: None,
            summary: Some("Feed summary"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    // Set partial reading progress on the feed entry.
    db.items()
        .update_with_source(
            &feed_item.id,
            None,
            None,
            Some(0.42),
            crate::db::ReadAtPatch::Unchanged,
            None,
        )
        .await
        .unwrap();

    let finished_feed_url = Url::parse("https://blog.example.com/posts/already-read").unwrap();
    let finished_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Already Read Post",
            url: &finished_feed_url,
            author: Some("Alice"),
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let _ = db.items().finish_reader_item(&finished_item.id, None).await.unwrap().unwrap();

    // HN board has clean https/non-www/no-tracking URLs for both stories.
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();
    let mut c1 = sample_candidate(
        "9001",
        1,
        "Deep Dive Post (HN)",
        "https://blog.example.com/posts/deep-dive",
        1_700_000_500,
    );
    c1.comment_count = Some(142);
    let mut c2 = sample_candidate(
        "9002",
        2,
        "Already Read Post (HN)",
        "https://www.blog.example.com/posts/already-read/",
        1_700_000_400,
    );
    c2.comment_count = Some(12);
    db.boards()
        .record_poll_batch(&board.id, &BoardPollBatch { items: vec![c1, c2] })
        .await
        .unwrap();

    // 1. Loose URL matching populates feed badge, read progress, and finished status (WITHOUT hiding finished item!).
    let slice =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(slice.items.len(), 2);
    assert_eq!(slice.total_buffered, 2);
    let b_meta = db.boards().get(&board.id).await.unwrap().unwrap();
    assert_eq!(b_meta.visible_count, 2);

    let v1 = &slice.items[0];
    assert_eq!(v1.linked_entry_id.as_deref(), Some(feed_item.id.as_str()));
    assert_eq!(v1.linked_feed_id.as_deref(), Some(feed.id.as_str()));
    assert_eq!(v1.linked_feed_title.as_deref(), Some("Example Blog"));
    assert_eq!(v1.linked_inbox_state, Some(InboxState::Unread));
    assert!((v1.linked_read_progress - 0.42).abs() < 1e-6);
    assert!(!v1.is_finished);
    assert!(!v1.is_dismissed);
    assert!(!v1.dismissed_in_feed);

    let v2 = &slice.items[1];
    assert_eq!(v2.linked_entry_id.as_deref(), Some(finished_item.id.as_str()));
    assert_eq!(v2.linked_feed_id.as_deref(), Some(feed.id.as_str()));
    assert!(v2.is_finished);
    assert!(!v2.is_dismissed, "finishing a feed item must NOT dismiss it on the board");
    assert!(!v2.dismissed_in_feed);

    // 2. Dismissing feed_item in Feed Inbox hides it from Board active list & shows in dismissed_only.
    assert!(db.items().dismiss(&feed_item.id).await.unwrap());
    let active_after_feed_dismiss =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(active_after_feed_dismiss.items.len(), 1);
    assert_eq!(active_after_feed_dismiss.items[0].external_id, "9002");
    assert_eq!(db.boards().get(&board.id).await.unwrap().unwrap().visible_count, 1);

    let dismissed_slice = db
        .boards()
        .list_items_view_filtered(&board.id, BoardOrderMode::Ranked, false, true, 0, 10)
        .await
        .unwrap();
    assert_eq!(dismissed_slice.items.len(), 1);
    assert_eq!(dismissed_slice.items[0].external_id, "9001");
    assert!(dismissed_slice.items[0].dismissed_in_feed);
    assert!(dismissed_slice.items[0].is_dismissed);

    // 3. Undismissing from Board restores the feed entry back to Unread in Feed Inbox!
    let _ = db.boards().undismiss_item(&board.id, "9001").await.unwrap();
    let restored_feed_item = db.items().get(&feed_item.id).await.unwrap().unwrap();
    assert_eq!(restored_feed_item.inbox_state, InboxState::Unread);
    assert!((restored_feed_item.read_progress - 0.42).abs() < 1e-6);

    // 4. Dismissing from Board also dismisses the linked Unread feed entry, and unarchiving
    //    in Feed Inbox clears board_item_states.dismissed_at so it reappears on the Board!
    let _ = db.boards().dismiss_item(&board.id, "9001").await.unwrap();
    let after_board_dismiss = db.items().get(&feed_item.id).await.unwrap().unwrap();
    assert_eq!(after_board_dismiss.inbox_state, InboxState::Dismissed);
    assert!(!after_board_dismiss.is_finished);

    assert!(db.items().unarchive(&feed_item.id).await.unwrap());
    let reappeared =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(reappeared.items.len(), 2);
    assert!(!reappeared.items[0].is_dismissed);
    assert!(reappeared.items[0].dismissed_at.is_none());

    // 5. Dismissing an ALREADY-FINISHED feed story on Board hides it on Board WITHOUT
    //    deleting its consumption_log!
    let _ = db.boards().dismiss_item(&board.id, "9002").await.unwrap();
    let still_finished = db.items().get(&finished_item.id).await.unwrap().unwrap();
    assert!(
        still_finished.is_finished,
        "dismissing an already-finished board story must never delete consumption_log"
    );

    // 6. Live board discussions are discovered for pure RSS feed entries without promotion!
    let live_discs = db
        .boards()
        .find_live_discussions_for_entry(&feed_item.id, Some(feed_item.url.as_str()))
        .await
        .unwrap();
    assert_eq!(live_discs.len(), 1);
    assert_eq!(live_discs[0].external_id, "9001");
    assert_eq!(live_discs[0].comment_count, Some(142));
    assert_eq!(live_discs[0].discussion_url, "https://news.ycombinator.com/item?id=9001");
}

#[tokio::test]
async fn test_live_paged_board_dismissal_couples_via_fallback_url() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
        .await
        .unwrap();

    let live_url = Url::parse("https://blog.example.com/live-page-post").unwrap();
    let live_feed_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Live Page Post",
            url: &live_url,
            author: Some("Alice"),
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    assert_eq!(live_feed_item.inbox_state, InboxState::Unread);

    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db
        .boards()
        .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
        .await
        .unwrap();

    let _ = db
        .boards()
        .dismiss_item_with_backfill(
            &board.id,
            "99901",
            29,
            Some("https://www.blog.example.com/live-page-post/?utm_source=hn"),
        )
        .await
        .unwrap()
        .unwrap();
    let after_dismiss = db.items().get(&live_feed_item.id).await.unwrap().unwrap();
    assert_eq!(after_dismiss.inbox_state, InboxState::Dismissed);

    let _ = db
        .boards()
        .undismiss_item_with_url(
            &board.id,
            "99901",
            Some("https://www.blog.example.com/live-page-post/?utm_source=hn"),
        )
        .await
        .unwrap();
    let after_undismiss = db.items().get(&live_feed_item.id).await.unwrap().unwrap();
    assert_eq!(after_undismiss.inbox_state, InboxState::Unread);
}

#[tokio::test]
async fn test_mixed_duplicate_finished_standalone_beats_dismissed_feed() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
        .await
        .unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db
        .boards()
        .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
        .await
        .unwrap();

    let mixed_url = "https://blog.example.com/mixed-dup";
    let standalone_id = "standalone-finished-dup";
    let feed_dup_id = "feed-dismissed-dup";
    let now = UtcDateTime::now();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
         VALUES (?, 'article', 'Standalone Finished', ?, ?, ?, ?, '1-0001-t'),
                (?, 'article', 'Feed Dismissed', ?, ?, ?, ?, '1-0002-t')",
    )
    .bind(standalone_id)
    .bind(mixed_url)
    .bind(mixed_url)
    .bind(now)
    .bind(now)
    .bind(feed_dup_id)
    .bind("https://www.blog.example.com/mixed-dup/?utm_source=rss")
    .bind(mixed_url)
    .bind(now)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, '1-0003-t')",
    )
    .bind(&feed.id)
    .bind(feed_dup_id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'none', 1.0, ?, '1-0004-t'),
                (?, 'dismissed', 0.0, ?, '1-0005-t')",
    )
    .bind(standalone_id)
    .bind(now)
    .bind(feed_dup_id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, status, ts, created_at, hlc)
         VALUES ('cl-mixed-1', ?, 'consumed', ?, ?, '1-0006-t')",
    )
    .bind(standalone_id)
    .bind(now)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();

    let _ = db
        .boards()
        .record_poll_batch(
            &board.id,
            &BoardPollBatch {
                items: vec![BoardPollCandidate {
                    external_id: "99902".to_owned(),
                    rank: 1,
                    title: "Mixed Dup Story".to_owned(),
                    url: mixed_url.to_owned(),
                    discussion_url: Some("https://news.ycombinator.com/item?id=99902".to_owned()),
                    author: Some("alice".to_owned()),
                    domain: Some("blog.example.com".to_owned()),
                    published_at: None,
                    score: Some(90),
                    comment_count: Some(12),
                    summary: None,
                    self_text_html: None,
                    metadata_json: "{}".to_owned(),
                }],
            },
        )
        .await
        .unwrap();

    let visible =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(visible.items.len(), 1);
    assert_eq!(visible.items[0].linked_entry_id.as_deref(), Some(standalone_id));
    assert!(visible.items[0].is_finished);
    assert!(!visible.items[0].dismissed_in_feed);
    assert!(!visible.items[0].is_dismissed);
    assert_eq!(db.boards().get(&board.id).await.unwrap().unwrap().visible_count, 1);
}

#[tokio::test]
async fn test_dedup_ranking_prefers_subscribed_feed_over_standalone() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
        .await
        .unwrap();
    let now = UtcDateTime::now();
    let dual_url = "https://blog.example.com/dual-rank";
    let standalone_unread_id = deterministic_item_id(None, dual_url);
    let feed_unread_id = "feed-unread-winner";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
         VALUES (?, 'article', 'Standalone Copy', ?, ?, ?, ?, '1-0007-t'),
                (?, 'article', 'Feed Copy', ?, ?, ?, ?, '1-0008-t')",
    )
    .bind(&standalone_unread_id)
    .bind(dual_url)
    .bind(dual_url)
    .bind(now)
    .bind(now)
    .bind(feed_unread_id)
    .bind("https://www.blog.example.com/dual-rank/")
    .bind(dual_url)
    .bind(now)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, '1-0009-t')",
    )
    .bind(&feed.id)
    .bind(feed_unread_id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
         VALUES (?, 'none', 0.0, ?, '1-0010-t'),
                (?, 'unread', 0.0, ?, '1-0011-t')",
    )
    .bind(&standalone_unread_id)
    .bind(now)
    .bind(feed_unread_id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();

    let mut conn = db.pool().acquire().await.unwrap();
    let resolved =
        resolve_dedup_entry_id(&mut conn, &standalone_unread_id, dual_url, None).await.unwrap();
    assert_eq!(resolved.as_deref(), Some(feed_unread_id));
}

#[tokio::test]
async fn test_promote_never_stores_board_submitter_as_creator_and_preserves_multi_authors() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();

    let mut self_post = sample_candidate(
        "303",
        3,
        "Ask HN: Favorite systems papers?",
        "https://news.ycombinator.com/item?id=303",
        1_700_000_300,
    );
    self_post.discussion_url = Some("https://news.ycombinator.com/item?id=303".to_owned());
    self_post.self_text_html = Some("<p>Share recommendations</p>".to_owned());

    let batch = BoardPollBatch {
        items: vec![
            sample_candidate(
                "301",
                1,
                "Uncached External Essay",
                "https://blog.example.org/uncached-essay",
                1_700_000_100,
            ),
            sample_candidate(
                "302",
                2,
                "HN Title For Cached Paper",
                "https://blog.example.org/cached-paper",
                1_700_000_200,
            ),
            self_post,
        ],
    };
    db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

    // 1. External HN item with `author = Some("pg")` and no cached extract stores `creators = []`
    //    and `published_at = None`, allowing document enrichment to fill real article metadata.
    let item_301 = db.boards().get_item(&board.id, "301").await.unwrap().unwrap();
    assert_eq!(item_301.author.as_deref(), Some("pg"));
    let promo_301 = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_301,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    assert!(promo_301.created_new);
    assert!(promo_301.needs_html_enrichment);
    assert!(promo_301.item.is_finished);

    let entry_301 = db.catalog().get_entry_detail(&promo_301.entry_id).await.unwrap().unwrap();
    assert!(
        entry_301.entry.creators.is_empty(),
        "board submitter username must never be stored in entries.creators_json"
    );
    assert!(
        entry_301.entry.published_at.is_none() && entry_301.entry.release_year.is_none(),
        "HN submission timestamp must not be stored as external article publication date"
    );

    let enriched_pub = UtcDateTime::from_ymd_hms(2023, 8, 14, 0, 0, 0).unwrap();
    let doc_meta = roche_core::document_meta::ExtractedDocumentMetadata {
        title: Some("Real Essay Title".to_owned()),
        authors: vec!["Jane Doe".to_owned(), "John Smith".to_owned()],
        published_at: Some(enriched_pub),
        release_year: Some(2023),
        summary: Some("Enriched essay summary".to_owned()),
        ..Default::default()
    };
    assert!(
        db.items()
            .apply_document_enrichment(
                &promo_301.entry_id,
                &doc_meta,
                None,
                Some("<p>Full body</p>"),
                false,
            )
            .await
            .unwrap()
    );
    let after_enrich = db.catalog().get_entry_detail(&promo_301.entry_id).await.unwrap().unwrap();
    assert_eq!(after_enrich.entry.creators, vec!["Jane Doe", "John Smith"]);
    assert_eq!(after_enrich.entry.published_at, Some(enriched_pub));
    assert_eq!(after_enrich.entry.release_year, Some(2023));
    assert!(after_enrich.has_consumed_log, "enrichment must preserve consumption_log");

    // 2. Cached multi-author extract stores distinct deduped authors, real title, and real year,
    //    ignoring `item.author` ("pg").
    let item_302 = db.boards().get_item(&board.id, "302").await.unwrap().unwrap();
    let cached_pub = UtcDateTime::from_ymd_hms(2021, 5, 10, 0, 0, 0).unwrap();
    let promo_302 = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_302,
            &BoardPromoteContent {
                title: Some("Real Cached Paper Title".to_owned()),
                authors: vec![
                    " Ada Lovelace ".to_owned(),
                    "Alan Turing".to_owned(),
                    "ada lovelace".to_owned(),
                    "   ".to_owned(),
                ],
                published_at: Some(cached_pub),
                release_year: None,
                content_html: Some("<p>Cached body</p>".to_owned()),
                summary: Some("Cached summary".to_owned()),
                thumbnail_url: None,
            },
            &BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    let entry_302 = db.catalog().get_entry_detail(&promo_302.entry_id).await.unwrap().unwrap();
    assert_eq!(entry_302.entry.title, "Real Cached Paper Title");
    assert_eq!(entry_302.entry.creators, vec!["Ada Lovelace", "Alan Turing"]);
    assert_eq!(entry_302.entry.published_at, Some(cached_pub));
    assert_eq!(entry_302.entry.release_year, Some(2021));

    // 3. Self-post retains its own submission timestamp while still not storing `item.author`.
    let item_303 = db.boards().get_item(&board.id, "303").await.unwrap().unwrap();
    let promo_303 = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_303,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    let entry_303 = db.catalog().get_entry_detail(&promo_303.entry_id).await.unwrap().unwrap();
    assert_eq!(entry_303.entry.creators, Vec::<String>::new());
    assert_eq!(entry_303.entry.published_at, item_303.published_at);
}

#[tokio::test]
async fn test_board_promote_video_queues_into_want_videos_and_finish_clears_it() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();

    let batch = BoardPollBatch {
        items: vec![sample_candidate(
            "yt901",
            1,
            "Great Systems Talk",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            1_700_000_901,
        )],
    };
    db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

    let item = db.boards().get_item(&board.id, "yt901").await.unwrap().unwrap();
    let queued = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Queue,
        )
        .await
        .unwrap();
    assert!(queued.item.in_want_to_read);
    assert_eq!(db.catalog().get_collection_summary("want:videos").await.unwrap().member_count, 1);
    assert_eq!(
        db.catalog()
            .get_collection_summary(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
            .await
            .unwrap()
            .member_count,
        0
    );

    let views_queued = db
        .boards()
        .list_items_view(&board.id, BoardOrderMode::default(), false, 0, 10)
        .await
        .unwrap();
    assert!(views_queued.items[0].in_want_to_read);

    let finished = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item,
            &BoardPromoteContent::default(),
            &BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    assert!(!finished.item.in_want_to_read);
    assert_eq!(db.catalog().get_collection_summary("want:videos").await.unwrap().member_count, 0);
    let views_finished = db
        .boards()
        .list_items_view(&board.id, BoardOrderMode::default(), false, 0, 10)
        .await
        .unwrap();
    assert!(!views_finished.items[0].in_want_to_read);
}

#[tokio::test]
async fn test_hydrate_item_views_tiebreaks_by_created_at_asc_then_id_asc() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board = db
        .boards()
        .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
        .await
        .unwrap();

    let t_older = UtcDateTime::from_unix_secs(1_700_000_000).unwrap();
    let t_newer = UtcDateTime::from_unix_secs(1_700_000_600).unwrap();

    // Case 1: Same priority tier (standalone unfinished), different created_at.
    // Newer entry matches via url_match_key (pushed first in raw_candidates),
    // older entry matches via hacker_news identifier (pushed later).
    // Older created_at must win, matching DEDUP_CANDIDATE_ORDER_SQL.
    let url_case1 = "https://blog.example.com/tie-created-at";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
         VALUES ('aaa-newer', 'article', 'Newer Copy', ?, ?, ?, ?, '1-0001-t'),
                ('zzz-older', 'article', 'Older Copy', NULL, NULL, ?, ?, '1-0002-t')",
    )
    .bind(url_case1)
    .bind(url_case1)
    .bind(t_newer)
    .bind(t_newer)
    .bind(t_older)
    .bind(t_older)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_identifiers (scheme, value, entry_id)
         VALUES ('hacker_news', '88001', 'zzz-older')",
    )
    .execute(db.pool())
    .await
    .unwrap();

    // Case 2: Same priority tier AND identical created_at, different id.
    // Lexicographically larger id matches url_match_key first, smaller id matches hacker_news later.
    // Smaller id ('aaa-first') must win.
    let url_case2 = "https://blog.example.com/tie-id";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
         VALUES ('zzz-second', 'article', 'Second ID', ?, ?, ?, ?, '1-0004-t'),
                ('aaa-first', 'article', 'First ID', NULL, NULL, ?, ?, '1-0005-t')",
    )
    .bind(url_case2)
    .bind(url_case2)
    .bind(t_older)
    .bind(t_older)
    .bind(t_older)
    .bind(t_older)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_identifiers (scheme, value, entry_id)
         VALUES ('hacker_news', '88002', 'aaa-first')",
    )
    .execute(db.pool())
    .await
    .unwrap();

    let _ = db
        .boards()
        .record_poll_batch(
            &board.id,
            &BoardPollBatch {
                items: vec![
                    sample_candidate("88001", 1, "Tie Created At", url_case1, 1_700_000_100),
                    sample_candidate("88002", 2, "Tie ID", url_case2, 1_700_000_200),
                ],
            },
        )
        .await
        .unwrap();

    let page =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(page.items.len(), 2);
    assert_eq!(page.items[0].linked_entry_id.as_deref(), Some("zzz-older"));
    assert_eq!(page.items[1].linked_entry_id.as_deref(), Some("aaa-first"));
}

#[tokio::test]
async fn test_board_item_view_db_layer_leaves_title_html_empty() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board =
        db.boards().create(&spec, Some("HN Top"), Some(BoardOrderMode::Ranked), 30).await.unwrap();
    let raw_title = r#"Review in <i class="j">Nature</i> of $x^2$ and Vec<T>"#;
    let _ = db
        .boards()
        .record_poll_batch(
            &board.id,
            &BoardPollBatch {
                items: vec![sample_candidate(
                    "99001",
                    1,
                    raw_title,
                    "https://nature.example.com/99001",
                    1_700_000_300,
                )],
            },
        )
        .await
        .unwrap();

    let page =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(page.items.len(), 1);
    assert_eq!(page.items[0].title, raw_title);
    assert!(
        page.items[0].title_html.is_empty(),
        "DB persistence layer must not perform presentation HTML rendering"
    );
}

#[tokio::test]
async fn test_board_item_view_hydrates_linked_feed_site_url_and_thumbnail_url() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://feeds.feedburner.com/systemsblog").unwrap();
    let feed = db
        .feeds()
        .create_with_params(
            crate::domain::FeedType::Rss,
            &feed_url,
            crate::db::CreateFeedParams {
                site_url: Some("https://systemsblog.example.com/"),
                title: Some("Systems Blog"),
                description: None,
                poll_interval: 30,
                include_shorts: false,
                fetch_full_content: false,
                show_in_inbox: None,
                thumbnail_url: Some("https://systemsblog.example.com/favicon.ico"),
                podcast_settings: None,
            },
        )
        .await
        .unwrap();

    let post_url = Url::parse("https://systemsblog.example.com/posts/wal").unwrap();
    let _ = db
        .items()
        .create(&crate::db::NewItem {
            feed_id: Some(&feed.id),
            title: "SQLite WAL Internals",
            url: &post_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
    let board =
        db.boards().create(&spec, Some("HN Top"), Some(BoardOrderMode::Ranked), 30).await.unwrap();
    let _ = db
        .boards()
        .record_poll_batch(
            &board.id,
            &BoardPollBatch {
                items: vec![sample_candidate(
                    "99501",
                    1,
                    "SQLite WAL Internals",
                    post_url.as_str(),
                    1_700_000_400,
                )],
            },
        )
        .await
        .unwrap();

    let page =
        db.boards().list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10).await.unwrap();
    assert_eq!(page.items.len(), 1);
    assert_eq!(page.items[0].linked_feed_id.as_deref(), Some(feed.id.as_str()));
    assert_eq!(
        page.items[0].linked_feed_site_url.as_deref(),
        Some("https://systemsblog.example.com/")
    );
    assert_eq!(
        page.items[0].linked_feed_thumbnail_url.as_deref(),
        Some("https://systemsblog.example.com/favicon.ico")
    );
}
