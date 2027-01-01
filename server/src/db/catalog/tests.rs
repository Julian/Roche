use roche_core::identity::{deterministic_auto_consumption_log_id, deterministic_catalog_entry_id};
use url::Url;

use super::*;
use crate::{
    db::{Db, DbError, FeedType, MediaType},
    domain::{CollectionRole, ConsumptionStatus, EntryKind},
};

#[test]
fn test_strip_album_edition_suffix_and_spotify_normalization() {
    assert_eq!(strip_album_edition_suffix("Abbey Road (Remastered)"), "Abbey Road");
    assert_eq!(
        strip_album_edition_suffix("OK Computer (20th Anniversary Edition) [2017 Remaster]"),
        "OK Computer"
    );
    assert_eq!(strip_album_edition_suffix("Stop Making Sense (Live)"), "Stop Making Sense (Live)");
    assert_eq!(
        strip_album_edition_suffix("MTV Unplugged in New York (Live)"),
        "MTV Unplugged in New York (Live)"
    );
    // Whole-word guard: "Cleaning" / "Subversion" / "Expedition" must NOT be stripped as "clean"/"version"/"edition"
    assert_eq!(strip_album_edition_suffix("Spring (Cleaning)"), "Spring (Cleaning)");
    assert_eq!(strip_album_edition_suffix("Northern (Expedition)"), "Northern (Expedition)");

    let expected_uri = "spotify:album:3GmwKB1tgPZgXeRJZSm9WX";
    assert_eq!(
        normalize_identifier_value(EntryKind::Album, "spotify", "3GmwKB1tgPZgXeRJZSm9WX"),
        expected_uri
    );
    assert_eq!(
        normalize_identifier_value(
            EntryKind::Album,
            "spotify",
            "https://open.spotify.com/album/3GmwKB1tgPZgXeRJZSm9WX?si=123"
        ),
        expected_uri
    );
    assert_eq!(
        normalize_identifier_value(
            EntryKind::Album,
            "spotify",
            "https://open.spotify.com/intl-de/album/3GmwKB1tgPZgXeRJZSm9WX"
        ),
        expected_uri
    );
    assert_eq!(
        normalize_identifier_value(
            EntryKind::Collection,
            "spotify",
            "spotify:user:spotifycharts:playlist:37i9dQZEVXbMDoHDwVN2tF"
        ),
        "spotify:playlist:37i9dQZEVXbMDoHDwVN2tF"
    );
    assert_eq!(
        deterministic_catalog_entry_id("album", "spotify", expected_uri),
        "83f8410d-71bc-5ea4-911e-06869fe1b039"
    );
}

#[tokio::test]
async fn test_upfront_dedup_edition_merging_artist_synthesis_and_song_vs_album_rule() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // 1. Seed two album entries in a manual pool and verify logging a Deluxe Edition resolves to the exact canonical album
    let pool = catalog
        .create_manual_collection(
            "Jazz Canon",
            Some("jazz_canon"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let sinatra_orig = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "In The Wee Small Hours".to_owned(),
            creators: vec!["Frank Sinatra".to_owned()],
            parent_collection_id: Some(pool.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let newport = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Ellington at Newport".to_owned(),
            creators: vec!["Duke Ellington".to_owned()],
            parent_collection_id: Some(pool.id.clone()),
            parent_position: Some(2.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let sinatra_remaster = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "In The Wee Small Hours (Deluxe Remastered Edition)".to_owned(),
            creators: vec!["Frank Sinatra".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert_eq!(sinatra_remaster.id, sinatra_orig.id);
    assert_eq!(sinatra_remaster.title, "In The Wee Small Hours");

    // 2. Consuming a single `song` on an unheard album engages `artist` ("Duke Ellington"),
    //    implies the parent `album` ("Ellington at Newport") is started, and NEVER marks the
    //    parent album as consumed!
    let track = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Diminuendo and Crescendo in Blue".to_owned(),
            creators: vec!["Duke Ellington".to_owned()],
            parent_collection_id: Some(newport.id.clone()),
            parent_position: Some(4.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.log_consumption(&track.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    let catalog_svc = crate::service::CatalogService::new(&db);
    let artists_ranked = catalog_svc.get_ranked_collection("artists", false).await.unwrap();
    assert!(
        artists_ranked.rows.iter().any(|r| r.entry.title == "Duke Ellington"),
        "Consuming a song must engage its synthesized Artist entry"
    );
    let albums_consumed = catalog_svc
        .get_ranked_collection_page(
            "albums",
            false,
            &crate::service::RankedCollectionFilter {
                status: Some(roche_core::domain::ListStatusFilter::Consumed),
                ..Default::default()
            },
            0,
            50,
        )
        .await
        .unwrap();
    assert!(
        albums_consumed.view.rows.is_empty(),
        "Consuming a single song must NEVER mark its parent album as consumed"
    );
    let albums_default = catalog_svc.get_ranked_collection("albums", false).await.unwrap();
    assert!(
        albums_default.rows.iter().any(|r| r.entry.id == newport.id),
        "Consuming a track must imply its parent album is started in the default Albums list"
    );
    let gen_state = catalog.get_collection_generator(&pool.id).await.unwrap();
    assert_eq!(gen_state.consumed_count, 0);
    assert_eq!(gen_state.remaining_count, 2);
}

#[tokio::test]
async fn test_collection_mode_and_cycle_enforcement_on_add_and_upsert() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let movie = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            release_year: Some(1979),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Dynamic collection (`movies`) rejects manual add & upsert parent_collection_id
    let dyn_col = catalog.get_collection_summary("movies").await.unwrap();
    let dyn_err = catalog.add_collection_entry("movies", &movie.id, None).await.unwrap_err();
    assert!(matches!(dyn_err, DbError::ImmutableCollection { reason: "dynamic", .. }));
    let upsert_dyn_err = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Mirror".to_owned(),
            parent_collection_id: Some(dyn_col.id),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap_err();
    assert!(matches!(upsert_dyn_err, DbError::ImmutableCollection { reason: "dynamic", .. }));

    // Feed collection rejects manual add & upsert parent_collection_id
    let feed_url = Url::parse("https://example.com/feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Test Blog"), None).await.unwrap();
    let feed_err = catalog.add_collection_entry(&feed.id, &movie.id, None).await.unwrap_err();
    assert!(matches!(feed_err, DbError::ImmutableCollection { reason: "feed", .. }));

    // Cycle check: Col A -> Col B -> Col A must fail
    let col_a = catalog
        .create_manual_collection("Outer List", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let col_b = catalog
        .create_manual_collection("Inner List", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    catalog.add_collection_entry(&col_a.id, &col_b.id, None).await.unwrap();
    let cycle_err = catalog.add_collection_entry(&col_b.id, &col_a.id, None).await.unwrap_err();
    assert!(matches!(cycle_err, DbError::InvalidInput(_)));

    // Custom manual collection allows heterogeneous entries (Movie + Book) and global quality bleed
    let custom = catalog
        .create_manual_collection(
            "Desert Island Picks",
            None,
            CollectionRole::List,
            Some("Cross-medium favorites"),
            None,
        )
        .await
        .unwrap();
    let book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Roadside Picnic".to_owned(),
            creators: vec!["Arkady Strugatsky".to_owned(), "Boris Strugatsky".to_owned()],
            release_year: Some(1972),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    catalog.add_collection_entry(&custom.id, &movie.id, Some(1.0)).await.unwrap();
    catalog.add_collection_entry(&custom.id, &book.id, Some(2.0)).await.unwrap();

    // Want queue + local priority vs global quality isolation + auto-promotion on consume
    let (want_movies, _) = catalog
        .want_entry(
            &UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Solaris".to_owned(),
                release_year: Some(1972),
                ..UpsertEntryInput::default()
            },
            None,
        )
        .await
        .unwrap();
    let solaris = catalog.resolve_entry("Solaris", Some(EntryKind::Movie), None).await.unwrap();
    catalog.add_collection_entry(&want_movies.id, &movie.id, None).await.unwrap();

    // Local priority comparison: Solaris > Stalker inside `want:movies`
    catalog
        .append_comparison(
            Some(&want_movies.id),
            &[vec![solaris.id.clone()], vec![movie.id.clone()]],
            None,
        )
        .await
        .unwrap();
    let catalog_svc = crate::service::CatalogService::new(&db);
    let want_view = catalog_svc.get_ranked_collection("movies", true).await.unwrap();
    assert!(want_view.is_priority_scope);
    assert_eq!(want_view.rows[0].entry.id, solaris.id);
    assert_eq!(want_view.rows[0].tier, None, "Priority queues must not emit S-D quality tiers");

    // Global quality comparison: Stalker > Book (bleeds into heterogeneous `custom` list, unaffected by want priority)
    catalog
        .append_comparison(None, &[vec![movie.id.clone()], vec![book.id.clone()]], None)
        .await
        .unwrap();
    let custom_view =
        catalog_svc.get_ranked_collection(&custom.slug.unwrap(), false).await.unwrap();
    assert!(!custom_view.is_priority_scope);
    assert_eq!(custom_view.rows[0].entry.id, movie.id);
    assert_eq!(custom_view.rows[0].tier, Some('S'));
    assert_eq!(custom_view.rows[1].entry.id, book.id);
    assert_eq!(custom_view.rows[1].tier, Some('D'));

    // Consuming Solaris auto-removes it from `want:movies` and places it on `movies`
    catalog
        .log_consumption(&solaris.id, ConsumptionStatus::Consumed, Some("Masterpiece"), None)
        .await
        .unwrap();
    let want_after = catalog_svc.get_ranked_collection("movies", true).await.unwrap();
    assert_eq!(want_after.rows.len(), 1);
    assert_eq!(want_after.rows[0].entry.id, movie.id);
}

#[tokio::test]
async fn test_post_hoc_merge_folds_identifiers_media_logs_and_comparisons_and_guards_system() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // Protected system collection cannot be merged away
    let movies_sys = catalog.get_collection_summary("movies").await.unwrap();
    let books_sys = catalog.get_collection_summary("books").await.unwrap();
    let sys_merge_err = catalog.merge_entries(&movies_sys.id, &books_sys.id).await.unwrap_err();
    assert!(matches!(sys_merge_err, DbError::InvalidInput(_)));

    let a = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Original Episode".to_owned(),
            url: Some("https://author.example.com/ep1".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Mirror Episode Copy".to_owned(),
            url: Some("https://mirror.example.com/ep1".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let c = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Other Episode".to_owned(),
            url: Some("https://author.example.com/ep2".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Attach media to `b` and verify merge migrates it onto `a`
    db.media()
        .create(&b.id, MediaType::Audio, "audio/ep1.mp3", Some(4096), Some(1800))
        .await
        .unwrap();

    catalog.log_consumption(&a.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    catalog
        .log_consumption(&b.id, ConsumptionStatus::Consumed, Some("Re-listen"), None)
        .await
        .unwrap();
    catalog.log_consumption(&c.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // Comparison 1: B > C (must be re-keyed to new deterministic comparison ID for A > C!)
    let old_comp = catalog
        .append_comparison(None, &[vec![b.id.clone()], vec![c.id.clone()]], None)
        .await
        .unwrap();
    // Comparison 2: A > B (becomes trivial 1-item after merge and is dropped)
    catalog.append_comparison(None, &[vec![a.id.clone()], vec![b.id.clone()]], None).await.unwrap();

    let merged = catalog.merge_entries(&b.id, &a.id).await.unwrap();
    assert_eq!(merged.id, a.id);
    assert_eq!(merged.identifiers.len(), 2);

    let migrated_media = db.media().list_for_item(&a.id).await.unwrap();
    assert_eq!(migrated_media.len(), 1);
    assert_eq!(migrated_media[0].path, "audio/ep1.mp3");

    let comp_ids = sqlx::query_scalar!(r#"SELECT id as "id!" FROM comparisons"#)
        .fetch_all(db.pool())
        .await
        .unwrap();
    assert_eq!(comp_ids.len(), 1);
    assert_ne!(
        comp_ids[0], old_comp.id,
        "Merged comparison must get a fresh deterministic ID so additive peer sync converges"
    );

    // Merged artist alias must resolve cleanly when later albums credit the alias
    let alias_artist = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Artist),
            title: "MF DOOM".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let canon_artist = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Artist),
            title: "Viktor Vaughn / MF DOOM".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.merge_entries(&alias_artist.id, &canon_artist.id).await.unwrap();

    let album_under_alias = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "MM..FOOD".to_owned(),
            creators: vec!["MF DOOM".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let detail = catalog.get_entry_detail(&album_under_alias.id).await.unwrap().unwrap();
    assert!(
        detail.parents.iter().any(|p| p.id == canon_artist.id),
        "Subsequent albums crediting a merged artist alias must link to the canonical artist, not the tombstone"
    );
}

#[tokio::test]
async fn test_diary_jan_1st_space_timestamp_and_auto_consumption_idempotency() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "New Year's Day Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Insert space-delimited Jan 1st UTC timestamp directly (as sqlx / legacy SQLite rows do)
    let auto_id = deterministic_auto_consumption_log_id(&book.id);
    sqlx::query!(
        "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at)
         VALUES (?, ?, '2026-01-01 08:30:00+00:00', 'consumed', 'Morning read', '2026-01-01 08:30:00+00:00')",
        &auto_id,
        &book.id,
    )
    .execute(db.pool())
    .await
    .unwrap();

    let diary_2026 =
        catalog.list_diary(DiaryQuery { year: Some(2026), ..DiaryQuery::default() }).await.unwrap();
    assert_eq!(diary_2026.len(), 1, "Jan 1st space-formatted timestamp must appear in 2026 diary");
    assert_eq!(diary_2026[0].entry.id, book.id);

    // Replaying auto-completion at a different timestamp must NOT duplicate the Diary entry
    let mut tx = db.begin_write().await.unwrap();
    let now = roche_core::UtcDateTime::now();
    let returned_id =
        CatalogRepo::ensure_auto_consumed_with_parents_in_tx(&mut tx, &book.id, None, now, now)
            .await
            .unwrap()
            .unwrap();
    tx.commit().await.unwrap();
    assert_eq!(returned_id, auto_id);

    let diary_after =
        catalog.list_diary(DiaryQuery { year: Some(2026), ..DiaryQuery::default() }).await.unwrap();
    assert_eq!(diary_after.len(), 1);
}

#[tokio::test]
async fn test_generic_collection_generator_never_auto_rotates_and_advances_on_finish_or_abandon() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let pool = catalog
        .create_manual_collection(
            "Reading Pile",
            Some("reading_pile"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    for (pos, title) in [(1.0, "Dune"), (2.0, "Solaris"), (3.0, "Roadside Picnic")] {
        catalog
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: title.to_owned(),
                parent_collection_id: Some(pool.id.clone()),
                parent_position: Some(pos),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
    }

    let initial = catalog.get_collection_generator("reading_pile").await.unwrap();
    assert!(!initial.enabled);
    assert!(initial.current_entry.is_none());
    assert_eq!(initial.total_pool, 3);

    // Enabling draws one work
    let enabled1 = catalog.set_collection_generator_enabled("reading_pile", true).await.unwrap();
    assert!(enabled1.enabled);
    let draw1 = enabled1.current_entry.unwrap();

    // Calling enable again or pause -> enable MUST preserve the exact same active draw (never auto-rotates!)
    let enabled_again =
        catalog.set_collection_generator_enabled("reading_pile", true).await.unwrap();
    assert_eq!(enabled_again.current_entry.unwrap().id, draw1.id);
    catalog.set_collection_generator_enabled("reading_pile", false).await.unwrap();
    let reenabled = catalog.set_collection_generator_enabled("reading_pile", true).await.unwrap();
    assert_eq!(reenabled.current_entry.unwrap().id, draw1.id);

    // Finishing logs `consumed` and draws next
    let (finished, after_finish) =
        catalog.finish_active_generator_entry("reading_pile", Some("Great ending")).await.unwrap();
    assert_eq!(finished.id, draw1.id);
    assert_eq!(after_finish.consumed_count, 1);
    assert_eq!(after_finish.abandoned_count, 0);
    assert_eq!(after_finish.remaining_count, 2);
    let draw2 = after_finish.current_entry.unwrap();
    assert_ne!(draw2.id, draw1.id);

    // Abandoning logs `abandoned` and draws the remaining work
    let (abandoned, after_abandon) =
        catalog.abandon_active_generator_entry("reading_pile", Some("Not for me")).await.unwrap();
    assert_eq!(abandoned.id, draw2.id);
    assert_eq!(after_abandon.consumed_count, 1);
    assert_eq!(after_abandon.abandoned_count, 1);
    assert_eq!(after_abandon.remaining_count, 1);
    assert_ne!(after_abandon.current_entry.unwrap().id, draw2.id);
}

#[tokio::test]
async fn test_merge_entries_rejects_collection_target_and_indirect_cycles() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let movie = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            release_year: Some(1979),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let list_x = catalog
        .create_manual_collection("Tarkovsky Watch", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    // Merging a non-collection entry into a manual collection must be rejected
    assert!(catalog.merge_entries(&movie.id, &list_x.id).await.is_err());

    // Indirect cycle via reparenting: A contains B, C contains A -> merging B into C would create A -> C -> A!
    let col_a = catalog
        .create_manual_collection("Outer Group A", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let col_b = catalog
        .create_manual_collection("Dup Group B", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let col_c = catalog
        .create_manual_collection("Canon Group C", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    catalog.add_collection_entry(&col_a.id, &col_b.id, None).await.unwrap();
    catalog.add_collection_entry(&col_c.id, &col_a.id, None).await.unwrap();
    assert!(
        catalog.merge_entries(&col_b.id, &col_c.id).await.is_err(),
        "merge_entries must reject indirect collection cycles"
    );

    // arXiv URL extraction on catalog upsert
    let paper = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "Attention Is All You Need".to_owned(),
            url: Some("https://arxiv.org/abs/1706.03762v7".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert!(
        paper.identifiers.iter().any(|i| i.scheme == "arxiv" && i.value == "1706.03762v7"),
        "CatalogRepo::upsert_entry must extract normalized arxiv identifier from arXiv URL"
    );
}

#[tokio::test]
async fn test_remove_collection_entry_advances_or_clears_generator() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let col = catalog
        .create_manual_collection(
            "Removal Pool",
            Some("removal-pool"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let book1 = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book 1".to_owned(),
            parent_collection_id: Some(col.id.clone()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let book2 = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book 2".to_owned(),
            parent_collection_id: Some(col.id.clone()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    catalog.update_collection_generator(&col.id, Some(true), Some(&book1.id), None).await.unwrap();

    // Removing the currently drawn entry must redraw the remaining entry
    assert!(catalog.remove_collection_entry(&col.id, &book1.id).await.unwrap());
    let after_first = catalog.get_collection_generator(&col.id).await.unwrap();
    assert_eq!(after_first.current_entry.as_ref().map(|e| e.id.as_str()), Some(book2.id.as_str()));

    // Removing the last entry must clear current_entry_id to None
    assert!(catalog.remove_collection_entry(&col.id, &book2.id).await.unwrap());
    let after_second = catalog.get_collection_generator(&col.id).await.unwrap();
    assert!(after_second.current_entry.is_none());
    assert!(after_second.drawn_at.is_none());

    // Disabled generator holding an entry must also clear on removal
    let book3 = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book 3".to_owned(),
            parent_collection_id: Some(col.id.clone()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.update_collection_generator(&col.id, Some(false), Some(&book3.id), None).await.unwrap();
    assert!(catalog.remove_collection_entry(&col.id, &book3.id).await.unwrap());
    let after_disabled = catalog.get_collection_generator(&col.id).await.unwrap();
    assert!(after_disabled.current_entry.is_none());
}

#[tokio::test]
async fn test_merge_manual_collections_migrates_or_tombstones_generators() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // Case 1: duplicate has generator, canonical has none -> migrate generator to canonical
    let dup1 = catalog
        .create_manual_collection(
            "Dup List 1",
            Some("dup-list-1"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let canon1 = catalog
        .create_manual_collection(
            "Canon List 1",
            Some("canon-list-1"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let book1 = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Migrated Book".to_owned(),
            parent_collection_id: Some(dup1.id.clone()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.update_collection_generator(&dup1.id, Some(true), Some(&book1.id), None).await.unwrap();

    catalog.merge_entries(&dup1.id, &canon1.id).await.unwrap();

    let dup1_gen_row: Option<i64> =
        sqlx::query_scalar("SELECT 1 FROM collection_generators WHERE collection_id = ?")
            .bind(&dup1.id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert!(dup1_gen_row.is_none(), "duplicate generator row must not remain orphaned");
    let canon1_gen = catalog.get_collection_generator(&canon1.id).await.unwrap();
    assert!(canon1_gen.enabled);
    assert_eq!(canon1_gen.current_entry.as_ref().map(|e| e.id.as_str()), Some(book1.id.as_str()));

    // Case 2: both duplicate and canonical have generators -> delete dup generator + record tombstone
    let dup2 = catalog
        .create_manual_collection(
            "Dup List 2",
            Some("dup-list-2"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    catalog.set_collection_generator_enabled(&dup2.id, true).await.unwrap();
    catalog.merge_entries(&dup2.id, &canon1.id).await.unwrap();

    let dup2_gen_row: Option<i64> =
        sqlx::query_scalar("SELECT 1 FROM collection_generators WHERE collection_id = ?")
            .bind(&dup2.id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert!(dup2_gen_row.is_none());
    let dup2_tomb_hlc: Option<String> = sqlx::query_scalar(
        "SELECT hlc FROM sync_tombstones
         WHERE entity_type = 'collection_generator' AND natural_key = ?",
    )
    .bind(&dup2.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    let dup2_tomb_hlc = dup2_tomb_hlc.expect("expected CollectionGenerator tombstone for dup2");
    let canon1_hlc: String =
        sqlx::query_scalar("SELECT hlc FROM collection_generators WHERE collection_id = ?")
            .bind(&canon1.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        canon1_hlc > dup2_tomb_hlc,
        "canonical generator HLC must exceed duplicate tombstone HLC"
    );

    // Case 3: merging into ineligible `STARRED` deletes dup generator + records tombstone
    let dup3 = catalog
        .create_manual_collection(
            "Dup List 3",
            Some("dup-list-3"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    catalog.set_collection_generator_enabled(&dup3.id, true).await.unwrap();
    catalog.merge_entries(&dup3.id, roche_core::identity::STARRED_COLLECTION_ID).await.unwrap();

    let dup3_gen_row: Option<i64> =
        sqlx::query_scalar("SELECT 1 FROM collection_generators WHERE collection_id = ?")
            .bind(&dup3.id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert!(dup3_gen_row.is_none());
    let starred_gen_row: Option<i64> =
        sqlx::query_scalar("SELECT 1 FROM collection_generators WHERE collection_id = ?")
            .bind(roche_core::identity::STARRED_COLLECTION_ID)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert!(starred_gen_row.is_none());
    let dup3_tomb: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones
         WHERE entity_type = 'collection_generator' AND natural_key = ?",
    )
    .bind(&dup3.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(dup3_tomb.is_some());
}

#[tokio::test]
async fn test_local_consumption_log_clears_stale_tombstone() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();
    let book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Re-logged Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let event_ts = crate::util::clock::now_utc();
    let log_id = roche_core::identity::deterministic_consumption_log_id(
        &book.id,
        event_ts.timestamp_millis(),
        ConsumptionStatus::Consumed.as_str(),
    );
    let mut tx = db.begin_write().await.unwrap();
    crate::db::SyncRepo::record_tombstone(
        &mut tx,
        crate::db::ActivityEntityType::ConsumptionLog,
        &log_id,
        event_ts,
    )
    .await
    .unwrap();
    tx.commit().await.unwrap();

    catalog
        .log_consumption(&book.id, ConsumptionStatus::Consumed, None, Some(event_ts))
        .await
        .unwrap();

    let tomb: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'consumption_log' AND natural_key = ?",
    )
    .bind(&log_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(
        tomb.is_none(),
        "local consumption log write must clear stale ConsumptionLog tombstone"
    );
}

#[tokio::test]
async fn test_merge_entries_escapes_like_wildcards_in_comparisons() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    for (id, title) in [
        ("work_a", "Work A Dup"),
        ("work_canon", "Work Canon"),
        ("workXa", "Work Lookalike"),
        ("other_b", "Other B"),
    ] {
        catalog
            .upsert_entry(&UpsertEntryInput {
                id: Some(id.to_owned()),
                kind: Some(EntryKind::Book),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
    }

    let comp_ts = roche_core::UtcDateTime::now() - jiff::SignedDuration::from_hours(2);
    let unrelated_comp = catalog
        .append_comparison(
            None,
            &[vec!["workXa".to_owned()], vec!["other_b".to_owned()]],
            Some(comp_ts),
        )
        .await
        .unwrap();
    let related_comp = catalog
        .append_comparison(
            None,
            &[vec!["work_a".to_owned()], vec!["other_b".to_owned()]],
            Some(comp_ts),
        )
        .await
        .unwrap();

    // Stamp an old `created_at` on the unrelated comparison so we can prove it isn't rewritten
    let old_created = comp_ts;
    sqlx::query("UPDATE comparisons SET created_at = ? WHERE id = ?")
        .bind(old_created)
        .bind(&unrelated_comp.id)
        .execute(db.pool())
        .await
        .unwrap();

    catalog.merge_entries("work_a", "work_canon").await.unwrap();

    // Unrelated comparison containing "workXa" must be completely untouched
    let unrelated_created: Option<roche_core::UtcDateTime> =
        sqlx::query_scalar("SELECT created_at FROM comparisons WHERE id = ?")
            .bind(&unrelated_comp.id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert_eq!(unrelated_created, Some(old_created));

    // Related comparison containing "work_a" must be replaced with "work_canon"
    let old_related: Option<i64> = sqlx::query_scalar("SELECT 1 FROM comparisons WHERE id = ?")
        .bind(&related_comp.id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(old_related.is_none());
    let rewritten_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparisons WHERE ordering_json LIKE '%\"work_canon\"%'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(rewritten_count, 1);
}

#[tokio::test]
async fn test_collection_hex_color_validation_normalization_and_tolerant_read() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // Valid colors are accepted and normalized consistently with Tag.color (lowercase #rrggbb)
    let blue = catalog
        .create_manual_collection(
            "Blue List",
            Some("blue_list"),
            CollectionRole::List,
            None,
            Some("#3b82f6"),
        )
        .await
        .unwrap();
    let expected_blue = crate::db::HexColor::parse("#3b82f6").unwrap();
    assert_eq!(blue.color, Some(expected_blue.clone()));
    let tag = db.tags().create("blue-tag", Some(&expected_blue)).await.unwrap();
    assert_eq!(blue.color, tag.color);

    let upper = catalog
        .create_manual_collection(
            "Upper Hex List",
            Some("upper_hex_list"),
            CollectionRole::List,
            None,
            Some("  #ABCDEF  "),
        )
        .await
        .unwrap();
    assert_eq!(upper.color, Some(crate::db::HexColor::parse("#abcdef").unwrap()));

    // Empty / whitespace-only colors normalize to None
    let blank = catalog
        .create_manual_collection(
            "Blank Color List",
            Some("blank_color_list"),
            CollectionRole::List,
            None,
            Some("   "),
        )
        .await
        .unwrap();
    assert_eq!(blank.color, None);

    // Invalid colors are rejected with DbError::InvalidInput
    for invalid in ["not-a-color", "javascript:alert(1)", "#12345", "#gggggg", "3b82f6"] {
        let err = catalog
            .create_manual_collection(
                "Invalid Color List",
                Some("invalid_color_list"),
                CollectionRole::List,
                None,
                Some(invalid),
            )
            .await
            .unwrap_err();
        assert!(
            matches!(err, DbError::InvalidInput(_)),
            "expected InvalidInput for '{invalid}', got {err:?}"
        );
    }

    // Batch collection creation enforces the exact same HexColor rules
    let valid_batch = CatalogBatchInput {
        collections: vec![
            BatchCollectionInput {
                ref_key: None,
                id: None,
                title: "Batch Colored".to_owned(),
                slug: Some("batch_colored".to_owned()),
                role: CollectionRole::List,
                summary: None,
                color: Some("#10B981".to_owned()),
                members: Vec::new(),
                replace_members: false,
            },
            BatchCollectionInput {
                ref_key: None,
                id: None,
                title: "Batch Blank Color".to_owned(),
                slug: Some("batch_blank_color".to_owned()),
                role: CollectionRole::List,
                summary: None,
                color: Some("  \t ".to_owned()),
                members: Vec::new(),
                replace_members: false,
            },
        ],
        ..CatalogBatchInput::default()
    };
    catalog.apply_batch(&valid_batch).await.unwrap();
    let batch_colored = catalog.get_collection_summary("batch_colored").await.unwrap();
    assert_eq!(batch_colored.color, Some(crate::db::HexColor::parse("#10b981").unwrap()));
    let batch_blank = catalog.get_collection_summary("batch_blank_color").await.unwrap();
    assert_eq!(batch_blank.color, None);

    let bad_batch = CatalogBatchInput {
        collections: vec![BatchCollectionInput {
            ref_key: None,
            id: None,
            title: "Bad Batch Color".to_owned(),
            slug: Some("bad_batch_color".to_owned()),
            role: CollectionRole::List,
            summary: None,
            color: Some("javascript:alert(1)".to_owned()),
            members: Vec::new(),
            replace_members: false,
        }],
        ..CatalogBatchInput::default()
    };
    let batch_err = catalog.apply_batch(&bad_batch).await.unwrap_err();
    assert!(matches!(batch_err, DbError::InvalidInput(_)));
    assert!(catalog.get_collection_summary("bad_batch_color").await.is_err());

    // Legacy / malformed rows in collection_specs.color remain readable tolerantly
    sqlx::query("UPDATE collection_specs SET color = 'not-a-color' WHERE collection_id = ?")
        .bind(&blue.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE collection_specs SET color = ' #AA11BB ' WHERE collection_id = ?")
        .bind(&upper.id)
        .execute(db.pool())
        .await
        .unwrap();

    let blue_legacy = catalog.get_collection_summary(&blue.id).await.unwrap();
    assert_eq!(blue_legacy.color, None);
    let upper_legacy = catalog.get_collection_summary(&upper.id).await.unwrap();
    assert_eq!(upper_legacy.color, Some(crate::db::HexColor::parse("#aa11bb").unwrap()));
}

#[tokio::test]
async fn test_load_collection_preview_thumbnails_honors_dynamic_creator_filter() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let b1 = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            creators: vec!["Frank Herbert".to_owned()],
            thumbnail_url: Some("https://example.com/dune.jpg".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b2 = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Solaris".to_owned(),
            creators: vec!["Stanislaw Lem".to_owned()],
            thumbnail_url: Some("https://example.com/solaris.jpg".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.log_consumption(&b1.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    catalog.log_consumption(&b2.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // Seed a dynamic collection filtered by creator = "Herbert"
    let dyn_id = "dyn-herbert-books";
    sqlx::query("INSERT INTO entries (id, kind, title) VALUES (?, 'collection', 'Herbert Books')")
        .bind(dyn_id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES (?, 'herbert_books', 'list', '{\"kind\":\"book\",\"consumed\":true,\"creator\":\"herbert\"}')",
    )
    .bind(dyn_id)
    .execute(db.pool())
    .await
    .unwrap();

    let cols = catalog.list_collections(false, false).await.unwrap();
    let herbert = cols.iter().find(|c| c.id == dyn_id).unwrap();
    assert_eq!(herbert.member_count, 1);

    let previews =
        catalog.load_collection_preview_thumbnails(std::slice::from_ref(herbert), 4).await.unwrap();
    let thumbs = previews.get(dyn_id).unwrap();
    assert_eq!(thumbs, &vec![("Dune".to_owned(), "https://example.com/dune.jpg".to_owned())]);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_internal_schemes_batch_caps_diary_crud_and_fts_search() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // 1. Internal identifier schemes (`slug`, `tag`, `feed_url`) are rejected in external upserts
    for bad_scheme in ["slug", "tag", "feed_url"] {
        let err = catalog
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Reserved Scheme Book".to_owned(),
                identifiers: vec![EntryIdentifier {
                    scheme: bad_scheme.to_owned(),
                    value: "movies".to_owned(),
                }],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap_err();
        assert!(matches!(err, DbError::InvalidInput(_)), "must reject scheme '{bad_scheme}'");
    }

    // 2. Protected system collections cannot be mutated via upsert_entry or batch
    let sys_err = catalog
        .upsert_entry(&UpsertEntryInput {
            id: Some(roche_core::identity::STARRED_COLLECTION_ID.to_owned()),
            kind: Some(EntryKind::Movie),
            title: "Overwrite Starred".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap_err();
    assert!(matches!(sys_err, DbError::Conflict(_)));

    // 3. Batch limits reject oversized entry arrays cleanly
    let oversized = CatalogBatchInput {
        entries: (0..5_001)
            .map(|i| BatchEntryInput {
                ref_key: None,
                entry: UpsertEntryInput {
                    kind: Some(EntryKind::Book),
                    title: format!("Book {i}"),
                    ..UpsertEntryInput::default()
                },
            })
            .collect(),
        ..CatalogBatchInput::default()
    };
    assert!(matches!(catalog.apply_batch(&oversized).await, Err(DbError::InvalidInput(_))));

    // 4. Invalid diary year returns InvalidInput instead of panicking on i32::MAX + 1
    assert!(matches!(
        catalog
            .list_diary(DiaryQuery { year: Some(i32::MAX), limit: 20, ..DiaryQuery::default() })
            .await,
        Err(DbError::InvalidInput(_))
    ));
    assert!(matches!(
        catalog.list_diary(DiaryQuery { year: Some(0), limit: 20, ..DiaryQuery::default() }).await,
        Err(DbError::InvalidInput(_))
    ));

    // 5. Diary year counts, edit note, delete log (with tombstone), and FTS search
    let book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "The Left Hand of Darkness".to_owned(),
            creators: vec!["Ursula K. Le Guin".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let ts_2024 = roche_core::UtcDateTime::parse_rfc3339("2024-06-15T12:00:00Z").unwrap();
    let log = catalog
        .log_consumption(&book.id, ConsumptionStatus::Started, Some("Chapter one"), Some(ts_2024))
        .await
        .unwrap();
    assert_eq!(
        catalog.list_diary_year_counts(DiaryQuery::default()).await.unwrap(),
        vec![(2024, 1)]
    );

    let updated = catalog
        .update_consumption_log(
            &log.id,
            Some(ConsumptionStatus::Consumed),
            crate::util::Patch::Set("Masterpiece sci-fi"),
            None,
        )
        .await
        .unwrap();
    assert_eq!(updated.status, ConsumptionStatus::Consumed);
    assert_eq!(updated.notes.as_deref(), Some("Masterpiece sci-fi"));

    // FTS search matches title/creator and returns empty cleanly on punctuation-only queries
    assert_eq!(catalog.search_entries(Some("Guin"), None, 10).await.unwrap().len(), 1);
    assert_eq!(
        catalog.search_entries(Some("!!! --- ???"), None, 10).await.unwrap(),
        Vec::<CatalogEntry>::new()
    );
    assert_eq!(catalog.search_diary_logs("Masterpiece", 10).await.unwrap().len(), 1);

    // Deleting log removes row and records sync tombstone
    assert!(catalog.delete_consumption_log(&log.id).await.unwrap());
    assert_eq!(
        catalog.list_diary_year_counts(DiaryQuery::default()).await.unwrap(),
        Vec::<(i32, i64)>::new()
    );
    let tomb_found: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'consumption_log' AND natural_key = ?",
    )
    .bind(&log.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(tomb_found.is_some());

    // 6. Headless `EntryKind::Collection` rejected in `upsert_entry`
    let col_err = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Collection),
            title: "Headless Collection".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap_err();
    assert!(matches!(col_err, DbError::InvalidInput(_)));

    // 7. Fail-closed recursive CTE collection cycle detection (direct + transitive)
    let col_a = catalog
        .create_manual_collection("Cycle A", Some("cycle-a"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let col_b = catalog
        .create_manual_collection("Cycle B", Some("cycle-b"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let col_c = catalog
        .create_manual_collection("Cycle C", Some("cycle-c"), CollectionRole::List, None, None)
        .await
        .unwrap();
    catalog.add_collection_entry(&col_a.id, &col_b.id, None).await.unwrap();
    catalog.add_collection_entry(&col_b.id, &col_c.id, None).await.unwrap();
    assert!(matches!(
        catalog.add_collection_entry(&col_c.id, &col_a.id, None).await,
        Err(DbError::InvalidInput(_))
    ));
    assert!(matches!(
        catalog.add_collection_entry(&col_a.id, &col_a.id, None).await,
        Err(DbError::InvalidInput(_))
    ));

    // 8. Star updates via `ItemRepo::update_with_source` work on unhydrated Want-to-Read reader
    //    items (3rd branch of IS_LIVE_ITEM_SQL)
    let want_article = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Unhydrated Want Article".to_owned(),
            url: Some("https://example.com/unhydrated-want".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog
        .add_collection_entry(
            roche_core::identity::WANT_TO_READ_COLLECTION_ID,
            &want_article.id,
            None,
        )
        .await
        .unwrap();
    assert!(
        db.items()
            .update_with_source(
                &want_article.id,
                None,
                Some(true),
                None,
                crate::domain::ReadAtPatch::Unchanged,
                None,
            )
            .await
            .unwrap()
    );
    assert!(db.items().get(&want_article.id).await.unwrap().unwrap().is_favorite);
    assert!(
        db.items()
            .update_with_source(
                &want_article.id,
                None,
                Some(false),
                None,
                crate::domain::ReadAtPatch::Unchanged,
                None,
            )
            .await
            .unwrap()
    );
    assert!(!db.items().get(&want_article.id).await.unwrap().unwrap().is_favorite);
}

#[tokio::test]
async fn test_update_entry_edits_metadata_harmonizes_dates_identifiers_and_protects_collections() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let paper = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "subnlogn.pdf".to_owned(),
            url: Some(
                "https://web.maths.unsw.edu.au/~davidharvey/research/subnlogn.pdf".to_owned(),
            ),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let pub_dt = roche_core::UtcDateTime::parse_rfc3339("2026-10-20T12:00:00Z").unwrap();
    let edited = catalog
        .update_entry(
            &paper.id,
            &crate::db::UpdateEntryInput {
                title: Some("Integer multiplication in time O(n log n)".to_owned()),
                creators: Some(vec!["David Harvey".to_owned(), "Joris van der Hoeven".to_owned()]),
                published_at: crate::util::Patch::Set(pub_dt),
                summary: crate::util::Patch::Set(
                    "Fast integer multiplication algorithm.".to_owned(),
                ),
                identifier_updates: vec![
                    (
                        "doi".to_owned(),
                        Some("https://doi.org/10.4007/annals.2021.193.2.4".to_owned()),
                    ),
                    ("arxiv".to_owned(), Some("https://arxiv.org/abs/1903.00001".to_owned())),
                    ("isbn".to_owned(), Some("ISBN-13: 978-0-262-03384-8".to_owned())),
                ],
                ..crate::db::UpdateEntryInput::default()
            },
        )
        .await
        .unwrap();

    assert_eq!(edited.entry.title, "Integer multiplication in time O(n log n)");
    assert_eq!(edited.entry.creators, vec!["David Harvey", "Joris van der Hoeven"]);
    assert_eq!(edited.entry.published_at, Some(pub_dt));
    assert_eq!(edited.entry.release_year, Some(2026));
    assert_eq!(edited.entry.identifier("doi"), Some("10.4007/annals.2021.193.2.4"));
    assert_eq!(edited.entry.identifier("arxiv"), Some("1903.00001"));
    assert_eq!(edited.entry.identifier("isbn"), Some("9780262033848"));
    assert!(roche_core::crdt::is_entry_user_edited(
        &serde_json::to_string(&edited.entry.metadata).unwrap()
    ));

    // Updating release_year to a conflicting year clears stale published_at
    let reyear = catalog
        .update_entry(
            &paper.id,
            &crate::db::UpdateEntryInput {
                release_year: crate::util::Patch::Set(2021),
                ..crate::db::UpdateEntryInput::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(reyear.entry.published_at, None);
    assert_eq!(reyear.entry.release_year, Some(2021));

    // Clearing creators, summary, DOI, and changing kind works cleanly
    let cleared = catalog
        .update_entry(
            &paper.id,
            &crate::db::UpdateEntryInput {
                kind: Some(EntryKind::Article),
                creators: Some(Vec::new()),
                summary: crate::util::Patch::Clear,
                thumbnail_url: crate::util::Patch::Set(
                    "https://cdn.example.com/paper-cover.webp".to_owned(),
                ),
                identifier_updates: vec![("doi".to_owned(), None)],
                ..crate::db::UpdateEntryInput::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(cleared.entry.kind, EntryKind::Article);
    assert_eq!(cleared.entry.creators, Vec::<String>::new());
    assert_eq!(cleared.entry.summary, None);
    assert_eq!(
        cleared.entry.thumbnail_url.as_deref(),
        Some("https://cdn.example.com/paper-cover.webp")
    );
    assert_eq!(cleared.entry.identifier("doi"), None);

    // Invalid / SSRF / oversized / non-thumbnail URLs are rejected when editing thumbnail_url
    let oversized_thumb = format!(
        "https://cdn.example.com/{}.jpg",
        "a".repeat(roche_core::url_guard::MAX_SYNC_URL_LEN)
    );
    for bad_thumb in [
        "http://127.0.0.1/secret.jpg",
        "https://user:pass@cdn.example.com/a.jpg",
        "https://cdn.example.com/icon.svg",
        "https://cdn.example.com/favicon.ico",
        "https://cdn.example.com/pixel.gif",
        "javascript:alert(1)",
        oversized_thumb.as_str(),
    ] {
        let err = catalog
            .update_entry(
                &paper.id,
                &crate::db::UpdateEntryInput {
                    thumbnail_url: crate::util::Patch::Set(bad_thumb.to_owned()),
                    ..crate::db::UpdateEntryInput::default()
                },
            )
            .await;
        assert!(
            matches!(err, Err(DbError::InvalidInput(_))),
            "expected InvalidInput for thumbnail_url={bad_thumb}, got {err:?}"
        );
    }
    let cleared_thumb = catalog
        .update_entry(
            &paper.id,
            &crate::db::UpdateEntryInput {
                thumbnail_url: crate::util::Patch::Clear,
                ..crate::db::UpdateEntryInput::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(cleared_thumb.entry.thumbnail_url, None);

    // Duplicate DOI owned by another entry is rejected
    let other = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "Other Paper".to_owned(),
            identifiers: vec![EntryIdentifier {
                scheme: "doi".to_owned(),
                value: "10.1000/taken".to_owned(),
            }],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert_eq!(other.identifier("doi"), Some("10.1000/taken"));
    let conflict = catalog
        .update_entry(
            &paper.id,
            &crate::db::UpdateEntryInput {
                identifier_updates: vec![("doi".to_owned(), Some("10.1000/taken".to_owned()))],
                ..crate::db::UpdateEntryInput::default()
            },
        )
        .await;
    assert!(matches!(conflict, Err(DbError::Conflict(_))));

    // System collections and manual lists cannot be edited via update_entry
    let sys_err = catalog
        .update_entry(
            roche_core::identity::STARRED_COLLECTION_ID,
            &crate::db::UpdateEntryInput {
                title: Some("Hacked".to_owned()),
                ..crate::db::UpdateEntryInput::default()
            },
        )
        .await;
    assert!(matches!(sys_err, Err(DbError::Conflict(_))));
}

#[tokio::test]
async fn test_list_active_started_entries_tie_breakers_and_rereads() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let ts = |s: &str| roche_core::UtcDateTime::parse_rfc3339(s).unwrap();

    let active_book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Active Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let finished_book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Finished Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let skipped_game = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Game),
            title: "Skipped Game".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let same_day_movie = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Same-Day Movie".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let reread_book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Re-read Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // 1. Plain started -> active
    catalog
        .log_consumption(
            &active_book.id,
            ConsumptionStatus::Started,
            Some("Chapter 2"),
            Some(ts("2026-11-20T10:00:00Z")),
        )
        .await
        .unwrap();

    // 2. Started then later finished -> excluded
    catalog
        .log_consumption(
            &finished_book.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-11-10T10:00:00Z")),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &finished_book.id,
            ConsumptionStatus::Consumed,
            None,
            Some(ts("2026-11-15T10:00:00Z")),
        )
        .await
        .unwrap();

    // 3. Started then later skipped -> excluded
    catalog
        .log_consumption(
            &skipped_game.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-11-11T10:00:00Z")),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &skipped_game.id,
            ConsumptionStatus::Abandoned,
            None,
            Some(ts("2026-11-12T10:00:00Z")),
        )
        .await
        .unwrap();

    // 4. Started and finished at the exact same timestamp -> terminal wins, excluded
    catalog
        .log_consumption(
            &same_day_movie.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-11-18T12:00:00Z")),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &same_day_movie.id,
            ConsumptionStatus::Consumed,
            None,
            Some(ts("2026-11-18T12:00:00Z")),
        )
        .await
        .unwrap();

    // 5. Finished in 2024, then re-started in 2026 -> active and ordered ahead of 2026-11-20
    catalog
        .log_consumption(
            &reread_book.id,
            ConsumptionStatus::Consumed,
            None,
            Some(ts("2024-05-01T12:00:00Z")),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &reread_book.id,
            ConsumptionStatus::Started,
            Some("Re-read"),
            Some(ts("2026-11-22T12:00:00Z")),
        )
        .await
        .unwrap();

    let active = catalog.list_active_started_entries(None).await.unwrap();
    let active_ids: Vec<&str> = active.iter().map(|a| a.entry.id.as_str()).collect();
    assert_eq!(active_ids, vec![reread_book.id.as_str(), active_book.id.as_str()]);
    assert_eq!(active[0].notes.as_deref(), Some("Re-read"));
    assert_eq!(active[1].notes.as_deref(), Some("Chapter 2"));
}

#[tokio::test]
async fn test_list_active_started_entries_edge_cases_and_want_entry_ids_in() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let ts = |s: &str| roche_core::UtcDateTime::parse_rfc3339(s).unwrap();

    // 1. Duplicate `started` rows on the same entry (including identical `ts`) collapse to 1 row
    let dup_started = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Duplicate Started Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    for (log_id, note) in [("dup-log-a", "First"), ("dup-log-b", "Second")] {
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at)
             VALUES (?, ?, '2026-11-20T10:00:00Z', 'started', ?, '2026-11-20T10:00:00Z')",
        )
        .bind(log_id)
        .bind(&dup_started.id)
        .bind(note)
        .execute(db.pool())
        .await
        .unwrap();
    }

    // 2. Mixed timezone offsets: 12:00+02:00 == 10:00Z < 11:00Z consumed -> excluded
    let tz_finished = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "TZ Offset Finished".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, ts, status, created_at)
         VALUES ('tz-s', ?, '2026-11-20T12:00:00+02:00', 'started', '2026-11-20T10:00:00Z'),
                ('tz-c', ?, '2026-11-20T11:00:00Z', 'consumed', '2026-11-20T11:00:00Z')",
    )
    .bind(&tz_finished.id)
    .bind(&tz_finished.id)
    .execute(db.pool())
    .await
    .unwrap();

    // 3. Same-timestamp `started` + `abandoned` -> terminal wins, excluded
    let same_ts_skipped = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Game),
            title: "Same TS Skipped".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let tie_ts = ts("2026-11-19T12:00:00Z");
    catalog
        .log_consumption(&same_ts_skipped.id, ConsumptionStatus::Started, None, Some(tie_ts))
        .await
        .unwrap();
    catalog
        .log_consumption(&same_ts_skipped.id, ConsumptionStatus::Abandoned, None, Some(tie_ts))
        .await
        .unwrap();

    // 4. Merged entry and non-diary-visible kinds (artist / podcast) -> excluded
    let merged_dup = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Merged Dup".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let merge_target = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Merge Target".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&merge_target.id)
        .bind(&merged_dup.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, ts, status, created_at)
         VALUES ('merged-s', ?, '2026-11-21T10:00:00Z', 'started', '2026-11-21T10:00:00Z')",
    )
    .bind(&merged_dup.id)
    .execute(db.pool())
    .await
    .unwrap();

    for (kind, title) in [(EntryKind::Artist, "Miles Davis"), (EntryKind::Podcast, "Oxide")] {
        let non_diary = catalog
            .upsert_entry(&UpsertEntryInput {
                kind: Some(kind),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, ts, status, created_at)
             VALUES (?, ?, '2026-11-21T11:00:00Z', 'started', '2026-11-21T11:00:00Z')",
        )
        .bind(format!("nd-{}", non_diary.id))
        .bind(&non_diary.id)
        .execute(db.pool())
        .await
        .unwrap();
    }

    // 5. Reader item dismissal vs re-start timestamp ordering (both feed and non-feed saved URLs):
    //    (a) Feed item started at T1 then dismissed at T2 >= T1 -> excluded
    let dismissed_article = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Dismissed Started Article".to_owned(),
            url: Some("https://example.com/dismissed-started".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog
        .log_consumption(
            &dismissed_article.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-11-21T12:00:00Z")),
        )
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at)
         VALUES (?, 'dismissed', 0.4, '2026-11-21T13:00:00Z')",
    )
    .bind(&dismissed_article.id)
    .execute(db.pool())
    .await
    .unwrap();

    //    (b) Feed item dismissed/finished at T1 then re-started at T2 > T1 -> ACTIVE
    let restarted_feed = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Re-started Feed Article".to_owned(),
            url: Some("https://example.com/restarted-feed".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, read_at, interaction_updated_at, updated_at)
         VALUES (?, 'dismissed', 1.0, '2026-11-10T10:00:00Z', '2026-11-10T10:00:00Z', '2026-11-10T10:00:00Z')",
    )
    .bind(&restarted_feed.id)
    .execute(db.pool())
    .await
    .unwrap();
    catalog
        .log_consumption(
            &restarted_feed.id,
            ConsumptionStatus::Consumed,
            None,
            Some(ts("2026-11-10T10:00:00Z")),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &restarted_feed.id,
            ConsumptionStatus::Started,
            Some("Re-reading"),
            Some(ts("2026-11-22T10:00:00Z")),
        )
        .await
        .unwrap();

    //    (c) Non-feed saved article started at T1 then dismissed (inbox_state='none', read_at=T2) -> excluded
    let dismissed_saved = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Dismissed Saved URL".to_owned(),
            url: Some("https://example.com/dismissed-saved".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog
        .log_consumption(
            &dismissed_saved.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-11-21T12:00:00Z")),
        )
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress, read_at, interaction_updated_at, updated_at)
         VALUES (?, 'none', 0.3, '2026-11-21T14:00:00Z', '2026-11-21T14:00:00Z', '2026-11-21T14:00:00Z')",
    )
    .bind(&dismissed_saved.id)
    .execute(db.pool())
    .await
    .unwrap();

    let active = catalog.list_active_started_entries(None).await.unwrap();
    let active_ids: Vec<&str> = active.iter().map(|a| a.entry.id.as_str()).collect();
    assert_eq!(active_ids, vec![restarted_feed.id.as_str(), dup_started.id.as_str()]);

    // 6. `want_entry_ids_in` returns matches in visible Want queues while ignoring `up_next`
    catalog
        .add_collection_entry(
            roche_core::identity::WANT_TO_READ_COLLECTION_ID,
            &dup_started.id,
            None,
        )
        .await
        .unwrap();
    catalog
        .add_collection_entry(roche_core::identity::UP_NEXT_COLLECTION_ID, &tz_finished.id, None)
        .await
        .unwrap();
    let matched = catalog
        .want_entry_ids_in(&[
            dup_started.id.clone(),
            tz_finished.id.clone(),
            same_ts_skipped.id.clone(),
        ])
        .await
        .unwrap();
    assert!(matched.contains(&dup_started.id));
    assert!(!matched.contains(&tz_finished.id), "up_next must not count as a visible Want queue");
    assert!(!matched.contains(&same_ts_skipped.id));
}

#[tokio::test]
async fn test_diary_month_counts_for_year_filters_kinds_status_and_validates_year() {
    use roche_core::UtcDateTime;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let movie = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let book = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Roadside Picnic".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let song = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Track One".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let artist = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Artist),
            title: "Non-Diary Artist".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Jan 2026 consumed movie + Mar 2026 consumed book + Mar 2026 started book
    catalog
        .log_consumption(
            &movie.id,
            ConsumptionStatus::Consumed,
            None,
            Some(UtcDateTime::from_ymd_hms(2026, 1, 15, 12, 0, 0).unwrap()),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &book.id,
            ConsumptionStatus::Consumed,
            None,
            Some(UtcDateTime::from_ymd_hms(2026, 3, 10, 12, 0, 0).unwrap()),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &book.id,
            ConsumptionStatus::Started,
            None,
            Some(UtcDateTime::from_ymd_hms(2026, 3, 2, 12, 0, 0).unwrap()),
        )
        .await
        .unwrap();
    // Feb 2026 consumed song + Mar 2026 consumed non-diary artist + Dec 2025 movie (prior year)
    catalog
        .log_consumption(
            &song.id,
            ConsumptionStatus::Consumed,
            None,
            Some(UtcDateTime::from_ymd_hms(2026, 2, 20, 12, 0, 0).unwrap()),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &artist.id,
            ConsumptionStatus::Consumed,
            None,
            Some(UtcDateTime::from_ymd_hms(2026, 3, 22, 12, 0, 0).unwrap()),
        )
        .await
        .unwrap();
    catalog
        .log_consumption(
            &movie.id,
            ConsumptionStatus::Consumed,
            None,
            Some(UtcDateTime::from_ymd_hms(2025, 12, 31, 23, 59, 59).unwrap()),
        )
        .await
        .unwrap();

    // DefaultNonSong excludes Song & non-diary Artist
    assert_eq!(
        catalog
            .diary_month_counts_for_year(
                2026,
                DiaryQuery {
                    status: Some(ConsumptionStatus::Consumed),
                    kind_filter: DiaryKindFilter::DefaultNonSong,
                    ..DiaryQuery::default()
                },
            )
            .await
            .unwrap(),
        vec![(1, 1), (3, 1)]
    );
    // Status = None includes Started in March
    assert_eq!(
        catalog.diary_month_counts_for_year(2026, DiaryQuery::default()).await.unwrap(),
        vec![(1, 1), (3, 2)]
    );
    // Only(Song) drives from consumption_log and sees Feb only
    assert_eq!(
        catalog
            .diary_month_counts_for_year(
                2026,
                DiaryQuery {
                    status: Some(ConsumptionStatus::Consumed),
                    kind_filter: DiaryKindFilter::Only(EntryKind::Song),
                    ..DiaryQuery::default()
                },
            )
            .await
            .unwrap(),
        vec![(2, 1)]
    );
    // All includes Song + Movie + Book but still excludes non-diary Artist
    assert_eq!(
        catalog
            .diary_month_counts_for_year(
                2026,
                DiaryQuery {
                    status: Some(ConsumptionStatus::Consumed),
                    kind_filter: DiaryKindFilter::All,
                    ..DiaryQuery::default()
                },
            )
            .await
            .unwrap(),
        vec![(1, 1), (2, 1), (3, 1)]
    );
    // Invalid years rejected cleanly
    assert!(matches!(
        catalog.diary_month_counts_for_year(0, DiaryQuery::default()).await.unwrap_err(),
        DbError::InvalidInput(_)
    ));
    assert!(matches!(
        catalog.diary_month_counts_for_year(9999, DiaryQuery::default()).await.unwrap_err(),
        DbError::InvalidInput(_)
    ));
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_dynamic_creator_collection_sql_filtering_ascii_unicode_escaping_and_pagination() {
    use std::collections::HashSet;

    async fn seed_dyn(db: &Db, id: &str, slug: &str, rule_json: &str) {
        sqlx::query("INSERT INTO entries (id, kind, title) VALUES (?, 'collection', ?)")
            .bind(id)
            .bind(id)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
             VALUES (?, ?, 'list', ?)",
        )
        .bind(id)
        .bind(slug)
        .bind(rule_json)
        .execute(db.pool())
        .await
        .unwrap();
    }

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let nolan = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Inception".to_owned(),
            creators: vec!["Christopher Nolan".to_owned()],
            thumbnail_url: Some("https://example.org/inception.jpg".to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let piaf = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "La Vie en Rose".to_owned(),
            creators: vec!["Édith Piaf".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let bjork = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Homogenic".to_owned(),
            creators: vec!["BJÖRK".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let alvaro = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Multi-Diacritic Mixed Case".to_owned(),
            creators: vec!["Álvaro García".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let tolstoy = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "War and Peace".to_owned(),
            creators: vec!["Лев Толстой".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let plato = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Republic".to_owned(),
            creators: vec!["Πλάτων".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let glob_meta = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Unicode Glob Literal".to_owned(),
            creators: vec!["Édith*?[1]".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let wildcard = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Literal Percent".to_owned(),
            creators: vec!["100% Pure_Author".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Seed a corrupted non-JSON creators_json row to confirm json_valid guard prevents query failure.
    sqlx::query("INSERT INTO entries (id, kind, title, creators_json) VALUES ('bad-json', 'book', 'Corrupt', '{broken')")
        .execute(db.pool())
        .await
        .unwrap();

    // 1. ASCII case-insensitive match + zero-band pagination & preview thumbnails
    let load_zero_ids = |col_id: &'static str| async move {
        let empty = HashSet::new();
        let query = super::CollectionBandQuery::ZeroBand {
            status: roche_core::domain::ListStatusFilter::All,
            engaged_compared_ids: &[],
            kind_filter: None,
            search: None,
            exclude_ids: &empty,
        };
        catalog
            .load_collection_band_slice_with_added_at(col_id, false, &query, 10, 0)
            .await
            .unwrap()
            .into_iter()
            .map(|(e, _)| e.id)
            .collect::<Vec<_>>()
    };

    seed_dyn(&db, "dyn-nolan", "nolan-works", r#"{"creator":"nolan"}"#).await;
    assert_eq!(catalog.count_rankable_members("dyn-nolan", false).await.unwrap(), 1);
    let page_meta = catalog
        .load_collection_page_meta("dyn-nolan", false, &[], &[nolan.id.clone(), piaf.id.clone()])
        .await
        .unwrap();
    assert_eq!(page_meta.total_count, 1);
    assert!(page_meta.present_member_ids.contains(&nolan.id));
    assert!(!page_meta.present_member_ids.contains(&piaf.id));
    assert_eq!(load_zero_ids("dyn-nolan").await, vec![nolan.id.clone()]);

    // 2. Non-ASCII mixed-case variants: multi-diacritic Latin, Cyrillic, Greek, all-caps, & GLOB metachars
    seed_dyn(&db, "dyn-piaf", "piaf-works", r#"{"creator":"édith piaf"}"#).await;
    assert_eq!(catalog.count_rankable_members("dyn-piaf", false).await.unwrap(), 1);

    seed_dyn(&db, "dyn-bjork", "bjork-works", r#"{"creator":"björk"}"#).await;
    assert_eq!(load_zero_ids("dyn-bjork").await, vec![bjork.id.clone()]);

    seed_dyn(&db, "dyn-alvaro", "alvaro-works", r#"{"creator":"álvaro garcía"}"#).await;
    assert_eq!(load_zero_ids("dyn-alvaro").await, vec![alvaro.id.clone()]);

    seed_dyn(&db, "dyn-tolstoy", "tolstoy-works", r#"{"creator":"толстой"}"#).await;
    assert_eq!(load_zero_ids("dyn-tolstoy").await, vec![tolstoy.id.clone()]);

    seed_dyn(&db, "dyn-plato", "plato-works", r#"{"creator":"πλάτων"}"#).await;
    assert_eq!(load_zero_ids("dyn-plato").await, vec![plato.id.clone()]);

    seed_dyn(&db, "dyn-glob-meta", "glob-meta-works", r#"{"creator":"édith*?[1]"}"#).await;
    assert_eq!(load_zero_ids("dyn-glob-meta").await, vec![glob_meta.id.clone()]);

    // Verify `list_collections` member_count agrees with SQL filtering across all dynamic collections.
    let all_cols = catalog.list_collections(false, false).await.unwrap();
    for cid in [
        "dyn-nolan",
        "dyn-piaf",
        "dyn-bjork",
        "dyn-alvaro",
        "dyn-tolstoy",
        "dyn-plato",
        "dyn-glob-meta",
    ] {
        let summary = all_cols.iter().find(|c| c.id == cid).unwrap();
        assert_eq!(summary.member_count, 1, "list_collections member_count mismatch for {cid}");
    }
    let nolan_summary = all_cols.into_iter().find(|c| c.id == "dyn-nolan").unwrap();
    let thumbs = catalog.load_collection_preview_thumbnails(&[nolan_summary], 3).await.unwrap();
    assert_eq!(thumbs.get("dyn-nolan").map(Vec::len), Some(1));

    // 3. JSON punctuation must NOT match creators_json syntax, and LIKE wildcards must be escaped
    seed_dyn(&db, "dyn-punct", "punct-works", r#"{"creator":"[\""}"#).await;
    assert_eq!(catalog.count_rankable_members("dyn-punct", false).await.unwrap(), 0);

    seed_dyn(&db, "dyn-pct", "percent-works", r#"{"creator":"100% Pure_"}"#).await;
    assert_eq!(load_zero_ids("dyn-pct").await, vec![wildcard.id.clone()]);
}

#[tokio::test]
async fn test_add_collection_entry_multibyte_utf8_slug_returns_not_found_without_panicking() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();
    let entry = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Unicode Test".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let err = catalog.add_collection_entry("日本語リスト", &entry.id, None).await.unwrap_err();
    assert!(matches!(err, DbError::NotFound(_)), "expected NotFound, got {err:?}");
}

#[tokio::test]
async fn test_merge_entries_preserves_video_media_and_duration_without_audio_corruption() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();
    let video_url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";
    let canon = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Video),
            title: "Canonical Talk".to_owned(),
            url: Some(video_url.to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let dup = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Video),
            title: "Duplicate Talk".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    db.media().upsert_video_metadata(&dup.id, Some(video_url), 742).await.unwrap();

    catalog.merge_entries(&dup.id, &canon.id).await.unwrap();

    let canon_rows: Vec<(String, Option<String>, Option<i64>)> = sqlx::query_as(
        "SELECT media_type, remote_url, duration FROM entry_media WHERE entry_id = ?",
    )
    .bind(&canon.id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(canon_rows, vec![("video".to_owned(), Some(video_url.to_owned()), Some(742))]);

    let dup_count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM entry_media WHERE entry_id = ?")
        .bind(&dup.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(dup_count, 0);
}

#[tokio::test]
async fn test_get_entry_reader_meta_fields_tie_breaking_parents_and_merges() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // Missing entry -> None
    assert!(catalog.get_entry_reader_meta("nonexistent-entry-id").await.unwrap().is_none());

    // Entry with release_year, multiple arXiv identifiers (unordered + mixed case scheme),
    // and non-arxiv identifiers -> lowest ascending arXiv value wins, has_parent_collection = false
    let paper = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "Attention Is All You Need".to_owned(),
            release_year: Some(2017),
            identifiers: vec![
                EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.48550/arXiv.1706.03762".to_owned(),
                },
                EntryIdentifier { scheme: "arxiv".to_owned(), value: "2402.00002".to_owned() },
            ],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('ArXiv', '1706.03762', ?)",
    )
    .bind(&paper.id)
    .execute(db.pool())
    .await
    .unwrap();

    // System collection (`up_next`), tags (`collection_role = 'tag'`), and non-collection parents
    // (`artist`) must NOT count as rankable parent collections.
    catalog
        .add_collection_entry(roche_core::identity::UP_NEXT_COLLECTION_ID, &paper.id, None)
        .await
        .unwrap();
    db.tags().add_named_to_item(&paper.id, "ml-papers").await.unwrap();
    let artist = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Artist),
            title: "Research Group".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    sqlx::query("INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, ?)")
        .bind(&artist.id)
        .bind(&paper.id)
        .execute(db.pool())
        .await
        .unwrap();

    let meta_before = catalog.get_entry_reader_meta(&paper.id).await.unwrap().unwrap();
    assert_eq!(meta_before.release_year, Some(2017));
    assert_eq!(meta_before.arxiv_id.as_deref(), Some("1706.03762"));
    assert!(!meta_before.has_parent_collection);

    // Adding a user-created manual list flips `has_parent_collection` to true.
    let list = catalog
        .create_manual_collection("Foundational Papers", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    catalog.add_collection_entry(&list.id, &paper.id, None).await.unwrap();

    let meta_with_list = catalog.get_entry_reader_meta(&paper.id).await.unwrap().unwrap();
    assert!(meta_with_list.has_parent_collection);

    // Merged duplicate returns None, while canonical survivor remains queryable.
    let dup = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "Duplicate Attention Paper".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let dup_before = catalog.get_entry_reader_meta(&dup.id).await.unwrap().unwrap();
    assert_eq!(dup_before.release_year, None);
    assert_eq!(dup_before.arxiv_id, None);
    assert!(!dup_before.has_parent_collection);

    catalog.merge_entries(&dup.id, &paper.id).await.unwrap();
    assert!(catalog.get_entry_reader_meta(&dup.id).await.unwrap().is_none());
    assert!(catalog.get_entry_reader_meta(&paper.id).await.unwrap().is_some());
}

#[tokio::test]
async fn test_merge_entries_and_url_update_clear_stale_fetch_error() {
    use roche_core::fetch_error::{
        ArticleFetchError, ArticleFetchErrorKind, extract_fetch_error_from_value,
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();
    let items = db.items();

    let err = ArticleFetchError {
        kind: ArticleFetchErrorKind::BotChallenge,
        message: "Blocked by Cloudflare anti-bot challenge.".to_owned(),
        status: Some(403),
        provider: Some("Cloudflare".to_owned()),
        at: None,
    };

    // 1. Merging a duplicate that has HTML into a canonical entry with `fetch_error` clears it.
    let canon_url = Url::parse("https://example.com/canon-article").unwrap();
    let (canon, _) = items.save_manual_with_tags(&canon_url, "Canon Article", &[]).await.unwrap();
    assert!(items.record_fetch_error(&canon.id, &err).await.unwrap());

    let dup_url = Url::parse("https://example.com/dup-article").unwrap();
    let (dup, _) = items
        .save_manual_input_with_tags(&crate::db::ManualItemInput {
            url: &dup_url,
            title: "Duplicate With Body",
            summary: None,
            content_html: Some("<p>Duplicate brings readable article body.</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: crate::db::ContentType::Article,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();

    let merged = catalog.merge_entries(&dup.id, &canon.id).await.unwrap();
    assert!(
        extract_fetch_error_from_value(Some(&merged.metadata)).is_none(),
        "merging duplicate HTML onto canonical entry must clear canonical fetch_error"
    );

    // 2. Updating an entry's URL clears a stale `fetch_error` tied to the old URL.
    let old_url = Url::parse("https://example.com/old-blocked-url").unwrap();
    let (editable, _) =
        items.save_manual_with_tags(&old_url, "Editable Article", &[]).await.unwrap();
    assert!(items.record_fetch_error(&editable.id, &err).await.unwrap());
    let before_edit = catalog.get_entry(&editable.id).await.unwrap().unwrap();
    assert!(extract_fetch_error_from_value(Some(&before_edit.metadata)).is_some());

    let updated = catalog
        .update_entry(
            &editable.id,
            &UpdateEntryInput {
                url: crate::util::Patch::Set("https://example.com/new-canonical-url".to_owned()),
                ..UpdateEntryInput::default()
            },
        )
        .await
        .unwrap();
    assert!(
        extract_fetch_error_from_value(Some(&updated.entry.metadata)).is_none(),
        "changing an entry's URL must clear stale fetch_error"
    );
}

#[tokio::test]
async fn test_append_comparison_preserves_rapid_live_calls_and_explicit_ts_idempotency() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let a = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Rapid Book A".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b = catalog
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Rapid Book B".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let ordering = vec![vec![a.id.clone()], vec![b.id.clone()]];

    // Rapid live calls (`ts == None`) with the same ordering must never silently collapse when
    // multiple writes land in the same millisecond, and each ID must still match its `ts`.
    let mut seen_ids = std::collections::HashSet::new();
    for _ in 0..8 {
        let rec = catalog.append_comparison(None, &ordering, None).await.unwrap();
        assert_eq!(
            rec.id,
            roche_core::identity::deterministic_comparison_id(
                None,
                rec.ts.timestamp_millis(),
                &rec.ordering,
            )
        );
        assert!(seen_ids.insert(rec.id), "live append_comparison must produce distinct IDs");
    }
    let live_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM comparisons").fetch_one(db.pool()).await.unwrap();
    assert_eq!(live_count, 8);

    // Explicit `ts == Some(...)` remains strictly idempotent for replay/import deduplication.
    let explicit_ts = roche_core::UtcDateTime::from_unix_millis(1_700_000_000_000).unwrap();
    let first = catalog.append_comparison(None, &ordering, Some(explicit_ts)).await.unwrap();
    let second = catalog.append_comparison(None, &ordering, Some(explicit_ts)).await.unwrap();
    assert_eq!(first.id, second.id);
    assert_eq!(first.ts, explicit_ts);
    let total_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM comparisons").fetch_one(db.pool()).await.unwrap();
    assert_eq!(total_count, 9);
}
