#![allow(clippy::unwrap_used)]

use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use super::{
    ep_cache::{
        ComponentClaim, MAX_CACHED_EP_COMPONENTS, build_scope_snapshot, run_solve_ep_components,
    },
    ranking::{cmp_entry_title_id_ascii, split_compared_bands_around_zero},
    *,
};
use crate::{
    db::{Db, DiaryKindFilter, DiaryQuery, EntryIdentifier},
    ranking::{Score, sort_by_score_with_ties},
};

#[tokio::test]
async fn test_rank_target_after_consumption_requires_at_least_two_items() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let m1 = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            release_year: Some(1979),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&m1.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // First movie ever logged: cannot rank against itself!
    assert_eq!(svc.rank_target_after_consumption(&m1).await.unwrap(), None);

    let m2 = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Solaris".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            release_year: Some(1972),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&m2.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // Second movie logged: ranking is now eligible!
    assert_eq!(svc.rank_target_after_consumption(&m2).await.unwrap(), Some("movies".to_owned()));
}

#[tokio::test]
async fn test_want_resolved_or_upsert_reuses_existing_entry_and_stores_notes() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let existing = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Blade Runner".to_owned(),
            creators: vec!["Ridley Scott".to_owned()],
            release_year: Some(1982),
            identifiers: vec![EntryIdentifier {
                scheme: "imdb".to_owned(),
                value: "tt0083658".to_owned(),
            }],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let bare_want_input = UpsertEntryInput {
        kind: Some(EntryKind::Movie),
        title: "tt0083658".to_owned(),
        ..UpsertEntryInput::default()
    };

    let (_, queued) = svc
        .want_resolved_or_upsert(&bare_want_input, Some("Watch Final Cut in 4K"), None)
        .await
        .unwrap();
    assert_eq!(queued.id, existing.id);
    assert_eq!(queued.title, "Blade Runner");
    assert_eq!(
        queued.metadata.get("want_notes").and_then(|v| v.as_str()),
        Some("Watch Final Cut in 4K")
    );
}

#[tokio::test]
async fn test_load_entry_ranked_appearances_matches_per_list_ranking_in_single_pass() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let stalker = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            release_year: Some(1979),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let solaris = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Solaris".to_owned(),
            release_year: Some(1972),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let dune = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            release_year: Some(1965),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    svc.repo().log_consumption(&stalker.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.repo().log_consumption(&solaris.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.repo().log_consumption(&dune.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    let sci_fi = svc
        .repo()
        .create_manual_collection("Sci-Fi Canon", Some("sci-fi"), CollectionRole::List, None, None)
        .await
        .unwrap();
    svc.repo().add_collection_entry(&sci_fi.id, &stalker.id, None).await.unwrap();
    svc.repo().add_collection_entry(&sci_fi.id, &dune.id, None).await.unwrap();

    svc.append_comparison(
        None,
        &[vec![stalker.id.clone()], vec![solaris.id.clone()], vec![dune.id.clone()]],
        None,
    )
    .await
    .unwrap();

    let detail = svc.repo().get_entry_detail(&stalker.id).await.unwrap().unwrap();
    let appearances = svc.load_entry_ranked_appearances(&detail).await;
    assert_eq!(appearances.len(), 2);

    let movies_view = svc.get_ranked_collection("movies", false).await.unwrap();
    let scifi_view = svc.get_ranked_collection("sci-fi", false).await.unwrap();

    let movies_row = movies_view.rows.iter().find(|r| r.entry.id == stalker.id).unwrap();
    let scifi_row = scifi_view.rows.iter().find(|r| r.entry.id == stalker.id).unwrap();

    assert_eq!(appearances[0].slug, "movies");
    assert_eq!(appearances[0].rank, Some(movies_row.rank));
    assert_eq!(appearances[0].total, movies_view.rows.len());
    assert_eq!(appearances[0].tier, movies_row.tier);

    assert_eq!(appearances[1].slug, "sci_fi");
    assert_eq!(appearances[1].rank, Some(scifi_row.rank));
    assert_eq!(appearances[1].total, scifi_view.rows.len());
    assert_eq!(appearances[1].tier, scifi_row.tier);
}

#[tokio::test]
async fn test_ep_score_cache_reuses_and_invalidates_and_filtered_collection_counts() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);

    let a = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Solaris".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&a.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.repo().log_consumption(&b.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.append_comparison(None, &[vec![a.id.clone()], vec![b.id.clone()]], None).await.unwrap();

    let first = svc
        .get_ranked_collection_page(
            "movies",
            false,
            &RankedCollectionFilter { status: None, tier: Some('S'), kind: None, query: None },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(first.full_total, 2);
    assert_eq!(first.full_tier_counts.iter().sum::<usize>(), 2);
    assert_eq!(first.view.rows.len(), 1);
    assert_eq!(first.view.rows[0].entry.id, a.id);

    // Cached hit produces consistent tiers via load_tiers_for_entries
    let tiers = svc.load_tiers_for_entries(&[a.clone(), b.clone()]).await;
    assert_eq!(tiers.get(&a.id), Some(&'S'));

    // Appending a new comparison invalidates the cache immediately
    svc.append_comparison(None, &[vec![b.id.clone()], vec![a.id.clone()]], None).await.unwrap();
    svc.append_comparison(None, &[vec![b.id.clone()], vec![a.id.clone()]], None).await.unwrap();
    let after = svc.get_ranked_collection("movies", false).await.unwrap();
    assert_eq!(after.rows[0].entry.id, b.id);
}

#[tokio::test]
async fn test_focused_cluster_at_k2_retries_covered_opponents_and_respects_excluded_ids() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut ids = Vec::new();
    for idx in 0..6 {
        let entry = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: format!("Film {idx}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo()
            .log_consumption(&entry.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        ids.push(entry.id);
    }

    let focus = ids[0].clone();
    let opp1 = ids[1].clone();
    let opp2 = ids[2].clone();
    // Tie `focus` with `opp1` so `opp1` stays highly confusable with `focus`.
    svc.append_comparison(None, &[vec![focus.clone(), opp1.clone()]], None).await.unwrap();

    let ranked = svc.get_ranked_collection("movies", false).await.unwrap();
    let covered_pair: HashSet<String> = [focus.clone(), opp1.clone()].into_iter().collect();
    let filter = ClusterSelectFilter {
        max_k: 2,
        iteration: 1,
        focus_ids: vec![focus.clone()],
        excluded_ids: vec![opp2.clone()],
        ..ClusterSelectFilter::default()
    };
    let picked = svc
        .select_uncovered_cluster_prioritized_from_ranked_view(&ranked, &filter, |cand| {
            cand.iter().all(|c| covered_pair.contains(&c.id))
        })
        .await
        .unwrap();
    assert_eq!(picked.entries.len(), 2);
    assert_eq!(picked.priority_ids[0], focus);
    assert!(picked.entries.iter().any(|e| e.id == focus));
    assert!(picked.entries.iter().all(|e| e.id != opp1));
    assert!(picked.entries.iter().all(|e| e.id != opp2));

    // When excluded_ids omits every remaining opponent, falls back cleanly instead of stalling.
    let all_others: Vec<String> = ids[1..].to_vec();
    let fallback_filter = ClusterSelectFilter {
        max_k: 2,
        iteration: 2,
        focus_ids: vec![focus.clone()],
        excluded_ids: all_others,
        ..ClusterSelectFilter::default()
    };
    let fallback = svc
        .select_uncovered_cluster_prioritized_from_ranked_view(&ranked, &fallback_filter, |cand| {
            cand.iter().all(|c| covered_pair.contains(&c.id))
        })
        .await
        .unwrap();
    assert_eq!(fallback.entries.len(), 2);
    assert!(fallback.entries.iter().any(|e| e.id == focus));
    assert!(fallback.entries.iter().all(|e| e.id != opp1));
}

#[tokio::test]
async fn test_ranked_collection_page_matches_full_ranking_with_kind_and_tier_filters() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut song_ids = Vec::new();
    for i in 1..=12 {
        let s = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: format!("Track {i:02}"),
                creators: vec!["The Band".to_owned()],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&s.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        svc.repo()
            .add_collection_entry(roche_core::identity::STARRED_COLLECTION_ID, &s.id, None)
            .await
            .unwrap();
        song_ids.push(s.id);
    }
    let book = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            creators: vec!["Frank Herbert".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&book.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.repo()
        .add_collection_entry(roche_core::identity::STARRED_COLLECTION_ID, &book.id, None)
        .await
        .unwrap();

    // Compare two songs so one sits in above-zero, one in below-zero, and 10 in zero-band.
    svc.append_comparison(None, &[vec![song_ids[10].clone()], vec![song_ids[1].clone()]], None)
        .await
        .unwrap();

    let full = svc.get_ranked_collection("songs", false).await.unwrap();
    let mut collected_ids = Vec::new();
    for p in 1..=3 {
        let page = svc
            .get_ranked_collection_page(
                "songs",
                false,
                &RankedCollectionFilter::default(),
                p,
                5,
                true,
            )
            .await
            .unwrap();
        assert_eq!(page.full_total, 12);
        assert_eq!(page.total_matching, 12);
        assert_eq!(page.total_pages, 3);
        for row in &page.view.rows {
            let full_row = full.rows.iter().find(|r| r.entry.id == row.entry.id).unwrap();
            assert_eq!(row.rank, full_row.rank);
            assert_eq!(row.tier, full_row.tier);
            collected_ids.push(row.entry.id.clone());
        }
    }
    let full_ids: Vec<String> = full.rows.iter().map(|r| r.entry.id.clone()).collect();
    assert_eq!(collected_ids, full_ids);

    // Starred has mixed kinds (12 songs + 1 book); kind filter isolates Book cleanly.
    let starred_books = svc
        .get_ranked_collection_page(
            "starred",
            false,
            &RankedCollectionFilter {
                status: None,
                tier: None,
                kind: Some(EntryKind::Book),
                query: None,
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(starred_books.full_total, 13);
    assert_eq!(starred_books.total_matching, 1);
    assert_eq!(starred_books.view.rows[0].entry.id, book.id);
    assert_eq!(starred_books.kind_counts.len(), 2);
}

#[tokio::test]
async fn test_diary_kind_filter_hides_songs_by_default_and_supports_all_and_specific_kinds() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let song = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Paranoid Android".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let book = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Solaris".to_owned(),
            creators: vec!["Stanislaw Lem".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&song.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.repo().log_consumption(&book.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // Default diary excludes individual song plays.
    let default_rows = svc.repo().list_diary(DiaryQuery::default()).await.unwrap();
    assert_eq!(default_rows.len(), 1);
    assert_eq!(default_rows[0].entry.id, book.id);

    // Songs filter returns only song plays.
    let song_rows = svc
        .repo()
        .list_diary(DiaryQuery {
            kind_filter: DiaryKindFilter::Only(EntryKind::Song),
            ..DiaryQuery::default()
        })
        .await
        .unwrap();
    assert_eq!(song_rows.len(), 1);
    assert_eq!(song_rows[0].entry.id, song.id);

    // All filter returns both.
    let all_rows = svc
        .repo()
        .list_diary(DiaryQuery { kind_filter: DiaryKindFilter::All, ..DiaryQuery::default() })
        .await
        .unwrap();
    assert_eq!(all_rows.len(), 2);

    // Kind summary reports non-song counts + has_songs=true.
    let (non_song_counts, has_songs) =
        svc.repo().list_diary_kind_summary(DiaryQuery::default()).await.unwrap();
    assert_eq!(non_song_counts, vec![(EntryKind::Book, 1)]);
    assert!(has_songs);
}

#[tokio::test]
async fn test_find_artist_ids_by_names_resolves_ascii_and_unicode_artists() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let ascii = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Artist),
            title: "Radiohead".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let unicode = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Artist),
            title: "Édith Piaf".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let custom_unicode = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            id: Some("custom-non-det-artist-id".to_owned()),
            kind: Some(EntryKind::Artist),
            title: "Ólafur Arnalds".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let found = svc
        .repo()
        .find_artist_ids_by_names(&[
            "radiohead".to_owned(),
            "édith piaf".to_owned(),
            "ólafur arnalds".to_owned(),
        ])
        .await
        .unwrap();
    assert_eq!(found.get("radiohead"), Some(&ascii.id));
    assert_eq!(found.get("édith piaf"), Some(&unicode.id));
    assert_eq!(found.get("ólafur arnalds"), Some(&custom_unicode.id));
}

#[tokio::test]
async fn test_entry_detail_caps_log_history_while_preserving_exact_total_log_count() {
    use jiff::SignedDuration;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let song = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Repeat Track".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let base = UtcDateTime::from_ymd_hms(2026, 1, 1, 0, 0, 0).unwrap();
    for i in 0..120 {
        let ts = base + SignedDuration::from_mins(i);
        svc.repo()
            .log_consumption(&song.id, ConsumptionStatus::Consumed, None, Some(ts))
            .await
            .unwrap();
    }
    let detail = svc.repo().get_entry_detail(&song.id).await.unwrap().unwrap();
    assert_eq!(detail.total_log_count, 120);
    assert_eq!(detail.log_history.len(), 100);
}

#[tokio::test]
async fn test_load_tiers_for_entries_excludes_unconsumed_entries() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let a1 = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kid A".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a2 = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "OK Computer".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let unconsumed = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Pablo Honey".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&a1.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.repo().log_consumption(&a2.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.append_comparison(None, &[vec![a2.id.clone()], vec![a1.id.clone()]], None).await.unwrap();

    let tiers = svc.load_tiers_for_entries(&[a1.clone(), a2.clone(), unconsumed.clone()]).await;
    assert!(tiers.contains_key(&a1.id));
    assert!(tiers.contains_key(&a2.id));
    assert!(!tiers.contains_key(&unconsumed.id));
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_ranked_collection_page_filtering_json_creators_monotonic_ranks_and_unclamped_page() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut ids = Vec::new();
    for (idx, (title, creator)) in [
        ("Alpha", "Frank Herbert"),
        ("Beta", "Ursula K. Le Guin"),
        ("Gamma", "Frank Herbert"),
        ("Delta", "Frank Herbert"),
        ("Epsilon", "Stanislaw Lem"),
    ]
    .into_iter()
    .enumerate()
    {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: title.to_owned(),
                creators: vec![creator.to_owned()],
                release_year: Some(1960 + i32::try_from(idx).unwrap()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ids.push(e.id);
    }
    // Alpha > Epsilon puts Alpha in above-band, Beta/Gamma/Delta in zero-band, Epsilon in below-band.
    svc.append_comparison(None, &[vec![ids[0].clone()], vec![ids[4].clone()]], None).await.unwrap();

    // Searching raw JSON punctuation must NOT match creators_json syntax.
    let bracket_search = svc
        .get_ranked_collection_page(
            "books",
            false,
            &RankedCollectionFilter { status: None, tier: None, kind: None, query: Some("[") },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(bracket_search.total_matching, 0);
    assert!(bracket_search.view.rows.is_empty());

    let quote_search = svc
        .get_ranked_collection_page(
            "books",
            false,
            &RankedCollectionFilter { status: None, tier: None, kind: None, query: Some("\"") },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(quote_search.total_matching, 0);

    // Filtered query spanning above + zero bands produces strictly monotonic ordinal ranks 1..=3.
    let herbert = svc
        .get_ranked_collection_page(
            "books",
            false,
            &RankedCollectionFilter {
                status: None,
                tier: None,
                kind: None,
                query: Some("herbert"),
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(herbert.total_matching, 3);
    let ranks: Vec<usize> = herbert.view.rows.iter().map(|r| r.rank).collect();
    assert_eq!(ranks, vec![1, 2, 3]);

    // Unclamped pagination (REST API mode) returns empty rows for out-of-range page numbers.
    let past_end = svc
        .get_ranked_collection_page(
            "books",
            false,
            &RankedCollectionFilter::default(),
            99,
            2,
            false,
        )
        .await
        .unwrap();
    assert_eq!(past_end.page_num, 99);
    assert_eq!(past_end.total_pages, 3);
    assert!(past_end.view.rows.is_empty());

    // Large exclusion set (>450 IDs) exercises the `json_each` SQL exclusion path cleanly.
    let mut large_exclude: HashSet<String> = (0..500).map(|i| format!("dummy-{i:04}")).collect();
    large_exclude.insert(ids[0].clone());
    large_exclude.insert(ids[4].clone());
    let repo = db.catalog();
    let band_query = crate::db::CollectionBandQuery::ZeroBand {
        status: crate::domain::ListStatusFilter::Engaged,
        engaged_compared_ids: &[],
        kind_filter: None,
        search: None,
        exclude_ids: &large_exclude,
    };
    let cnt = repo.count_collection_band_filtered("books", false, &band_query).await.unwrap();
    assert_eq!(cnt, 3);
    let slice = repo
        .load_collection_band_slice_with_added_at("books", false, &band_query, 10, 0)
        .await
        .unwrap();
    assert_eq!(slice.len(), 3);
}

#[tokio::test]
async fn test_diary_validation_search_union_and_log_history_cap() {
    use jiff::SignedDuration;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    // L5: container kinds rejected in DiaryKindFilter.
    assert!(DiaryKindFilter::parse_optional(Some("artist")).is_err());
    assert!(DiaryKindFilter::parse_optional(Some("podcast")).is_err());

    // H5: i32::MAX year returns InvalidInput rather than overflowing.
    let overflow_q = DiaryQuery { year: Some(i32::MAX), limit: 10, ..DiaryQuery::default() };
    assert!(svc.repo().list_diary_kind_summary(overflow_q).await.is_err());
    assert!(svc.repo().list_diary(overflow_q).await.is_err());

    let book = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Solaris".to_owned(),
            creators: vec!["Stanislaw Lem".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let ts_2025 = UtcDateTime::from_ymd_hms(2025, 6, 1, 12, 0, 0).unwrap();
    svc.repo()
        .log_consumption(&book.id, ConsumptionStatus::Consumed, Some("oceanic"), Some(ts_2025))
        .await
        .unwrap();

    // C1: year + status filter works cleanly.
    let q_2025 = DiaryQuery {
        year: Some(2025),
        status: Some(ConsumptionStatus::Consumed),
        limit: 10,
        ..DiaryQuery::default()
    };
    let filtered = svc.repo().list_diary(q_2025).await.unwrap();
    assert_eq!(filtered.len(), 1);
    let (counts, has_songs) = svc.repo().list_diary_kind_summary(q_2025).await.unwrap();
    assert_eq!(counts, vec![(EntryKind::Book, 1)]);
    assert!(!has_songs);

    // H4: search_diary_logs matches both title (FTS) and notes (partial index UNION).
    let by_title = svc.repo().search_diary_logs("Solaris", 10).await.unwrap();
    assert_eq!(by_title.len(), 1);
    let by_note = svc.repo().search_diary_logs("oceanic", 10).await.unwrap();
    assert_eq!(by_note.len(), 1);

    // L6: log_history is capped at 100 while total_log_count reports full count.
    for i in 1..=105 {
        let ts = ts_2025 + SignedDuration::from_hours(i);
        svc.repo()
            .log_consumption(&book.id, ConsumptionStatus::Started, None, Some(ts))
            .await
            .unwrap();
    }
    let detail = svc.repo().get_entry_detail(&book.id).await.unwrap().unwrap();
    assert_eq!(detail.total_log_count, 106);
    assert_eq!(detail.log_history.len(), 100);
    assert!(detail.log_history.iter().all(|l| l.status == ConsumptionStatus::Started));
}

#[test]
fn test_split_compared_bands_matches_sort_by_score_with_ties_on_tie_chain_edges() {
    let make_entry = |id: &str, title: &str| CatalogEntry {
        id: id.to_owned(),
        kind: EntryKind::Book,
        title: title.to_owned(),
        creators: Vec::new(),
        url: None,
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: serde_json::json!({}),
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: UtcDateTime::now(),
        updated_at: UtcDateTime::now(),
    };

    // Case 1: (+1.4e-5, +0.8e-5) tie together strictly ABOVE uncompared (0.0).
    let entry_a = make_entry("a", "Zeta");
    let entry_b = make_entry("b", "Alpha");
    let uncomp_1 = make_entry("u", "Middle");
    let mut scores = HashMap::new();
    scores.insert("a".to_owned(), Score { mean: 1.4e-5, variance: 1.0 });
    scores.insert("b".to_owned(), Score { mean: 0.8e-5, variance: 1.0 });

    let mut full = vec![entry_a.clone(), entry_b.clone(), uncomp_1.clone()];
    sort_by_score_with_ties(&mut full, &scores, |e| e.id.as_str(), cmp_entry_title_id_ascii);

    let bands = split_compared_bands_around_zero(vec![entry_a, entry_b], &scores, true);
    let mut zero_band = bands.zero_compared;
    zero_band.push(uncomp_1);
    zero_band.sort_by(cmp_entry_title_id_ascii);
    let reconstructed: Vec<String> =
        bands.above.into_iter().chain(zero_band).chain(bands.below).map(|e| e.id).collect();
    let full_ids: Vec<String> = full.into_iter().map(|e| e.id).collect();
    assert_eq!(reconstructed, full_ids);

    // Case 2: (+0.6e-5, 0.0, -0.6e-5) puts +0.6e-5 in zero-band and -0.6e-5 strictly BELOW.
    let pos_entry = make_entry("p", "Zebra");
    let neg_entry = make_entry("n", "Aardvark");
    let uncomp_2 = make_entry("u2", "Mango");
    let mut scores2 = HashMap::new();
    scores2.insert("p".to_owned(), Score { mean: 0.6e-5, variance: 1.0 });
    scores2.insert("n".to_owned(), Score { mean: -0.6e-5, variance: 1.0 });

    let mut full2 = vec![pos_entry.clone(), neg_entry.clone(), uncomp_2.clone()];
    sort_by_score_with_ties(&mut full2, &scores2, |e| e.id.as_str(), cmp_entry_title_id_ascii);

    let bands2 = split_compared_bands_around_zero(vec![pos_entry, neg_entry], &scores2, true);
    assert_eq!(bands2.above.len(), 0);
    assert_eq!(bands2.below.len(), 1);
    assert_eq!(bands2.below[0].id, "n");
    let mut zero_band2 = bands2.zero_compared;
    zero_band2.push(uncomp_2);
    zero_band2.sort_by(cmp_entry_title_id_ascii);
    let reconstructed2: Vec<String> =
        bands2.above.into_iter().chain(zero_band2).chain(bands2.below).map(|e| e.id).collect();
    let full_ids2: Vec<String> = full2.into_iter().map(|e| e.id).collect();
    assert_eq!(reconstructed2, full_ids2);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_ep_component_cache_isolates_artists_from_albums_and_reuses_on_undo() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);

    let mut album_ids = Vec::new();
    for title in ["Album One", "Album Two", "Album Three"] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: title.to_owned(),
                creators: vec!["Some Band".to_owned()],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        album_ids.push(e.id);
    }
    let mut artist_ids = Vec::new();
    for title in ["Artist Alpha", "Artist Beta", "Artist Gamma", "Artist Delta"] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        artist_ids.push(e.id);
    }

    // Seed an album comparison and an artist comparison in the shared global scope.
    svc.append_comparison(
        None,
        &[vec![album_ids[0].clone()], vec![album_ids[1].clone()], vec![album_ids[2].clone()]],
        None,
    )
    .await
    .unwrap();
    svc.append_comparison(None, &[vec![artist_ids[0].clone()], vec![artist_ids[1].clone()]], None)
        .await
        .unwrap();

    // 1. Loading `albums` solves ONLY the album component (1 solve).
    let albums_before = svc.get_ranked_collection("albums", false).await.unwrap();
    assert_eq!(albums_before.rows[0].entry.id, album_ids[0]);
    assert_eq!(cache.component_solve_count(), 1);

    // 2. Preparing an `artists` rank session solves ONLY the artist component (2 total solves).
    let sess1 = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "artists",
                max_rounds: 5,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(sess1.comparison_count, 1);
    assert!(sess1.cluster.entries.len() >= 2);
    assert_eq!(cache.component_solve_count(), 2);

    // 3. Submitting a new artist comparison solves ONLY the new artist component (3 total),
    //    and NEVER re-solves the untouched album component!
    let new_comp = svc
        .append_comparison(None, &[vec![artist_ids[2].clone()], vec![artist_ids[3].clone()]], None)
        .await
        .unwrap();
    let sess2 = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "artists",
                max_rounds: 5,
                round: 1,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(sess2.comparison_count, 2);
    assert_eq!(cache.component_solve_count(), 3);

    // 4. Reloading `albums` after the artist comparison hits the cached album component (0 solves!).
    let albums_after = svc.get_ranked_collection("albums", false).await.unwrap();
    assert_eq!(albums_after.rows[0].entry.id, album_ids[0]);
    assert_eq!(cache.component_solve_count(), 3);

    // 5. Undoing the artist comparison immediately hits the cached prior artist component (0 solves!).
    assert!(svc.repo().delete_comparison(&new_comp.id).await.unwrap());
    let sess3 = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "artists",
                max_rounds: 5,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(sess3.comparison_count, 1);
    assert_eq!(cache.component_solve_count(), 3);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_prepare_rank_session_focus_row_matches_full_ranked_collection() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);

    let mut ids = Vec::new();
    for title in ["Alpha", "Beta", "Gamma", "Delta", "Epsilon"] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ids.push(e.id);
    }
    // Alpha > Epsilon puts Alpha above-zero, Beta/Gamma/Delta in zero-band, Epsilon below-zero.
    svc.append_comparison(None, &[vec![ids[0].clone()], vec![ids[4].clone()]], None).await.unwrap();

    let full = svc.get_ranked_collection("books", false).await.unwrap();

    for expected_row in &full.rows {
        let sess = svc
            .prepare_rank_session(
                &RankSessionRequest {
                    slug_or_id: "books",
                    focus_id: Some(&expected_row.entry.id),
                    max_rounds: 5,
                    effective_k: 5,
                    ..RankSessionRequest::default()
                },
                |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
                |_| false,
            )
            .await
            .unwrap();
        assert!(!sess.focus_missing);
        assert_eq!(sess.total_rows, full.rows.len());
        assert_eq!(sess.comparison_count, full.comparison_count);
        let actual_row = sess.focus_row.unwrap();
        assert_eq!(actual_row.entry.id, expected_row.entry.id);
        assert_eq!(actual_row.rank, expected_row.rank);
        assert_eq!(actual_row.tier, expected_row.tier);
        assert!((actual_row.score.mean - expected_row.score.mean).abs() <= 1e-12);
        assert!((actual_row.score.variance - expected_row.score.variance).abs() <= 1e-12);
        assert!((actual_row.bar_pct - expected_row.bar_pct).abs() <= 1e-9);
    }

    // Missing focus ID reports `focus_missing = true` and yields an empty settled cluster.
    let missing = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "books",
                focus_id: Some("nonexistent-entry-id"),
                max_rounds: 5,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
            |_| false,
        )
        .await
        .unwrap();
    assert!(missing.focus_missing);
    assert!(missing.focus_row.is_none());
    assert_eq!(missing.cluster.entries.len(), 0);

    // Large `skip` in random mode saturates safely without overflowing.
    let random_max_skip = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "books",
                random: true,
                max_rounds: 5,
                skip_count: usize::MAX,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
            |_| false,
        )
        .await
        .unwrap();
    assert!(random_max_skip.cluster.entries.len() >= 2);

    // `done=true` without focus skips EP inference completely on a fresh cache.
    let fresh_cache = EpScoreCache::new();
    let fresh_svc = CatalogService::with_cache(&db, &fresh_cache);
    let done_sess = fresh_svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "books",
                done: true,
                max_rounds: 5,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |id| id.char_indices().nth(8).map_or(id, |(idx, _)| &id[..idx]),
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(done_sess.cluster.entries.len(), 0);
    assert_eq!(fresh_cache.component_solve_count(), 0);
}

#[tokio::test]
async fn test_ep_component_cache_coalesces_concurrent_misses() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);

    let mut ids = Vec::new();
    for i in 0..8 {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: format!("Album {i}"),
                creators: vec!["Band".to_owned()],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ids.push(e.id);
    }
    for w in ids.windows(2) {
        svc.append_comparison(None, &[vec![w[0].clone()], vec![w[1].clone()]], None).await.unwrap();
    }

    // Launch 8 concurrent requests against the same cold component; coalescing ensures EP
    // runs once rather than 4x across all semaphore permits.
    let mut join_set = tokio::task::JoinSet::new();
    for _ in 0..8 {
        let db_c = db.clone();
        let cache_c = cache.clone();
        join_set.spawn(async move {
            let s = CatalogService::with_cache(&db_c, &cache_c);
            s.get_ranked_collection("albums", false).await.unwrap()
        });
    }
    let mut results = Vec::with_capacity(8);
    while let Some(res) = join_set.join_next().await {
        results.push(res.unwrap());
    }
    assert_eq!(results.len(), 8);
    for view in &results {
        assert_eq!(view.rows[0].entry.id, ids[0]);
    }
    assert_eq!(cache.component_solve_count(), 1);

    // Verify `load_entries_by_ids` deduplicates across >400-ID chunks without dropping
    // hydrated identifiers.
    let with_ident = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Chunk Dup Book".to_owned(),
            identifiers: vec![EntryIdentifier {
                scheme: "isbn".to_owned(),
                value: "9780140449136".to_owned(),
            }],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let mut dup_ids = vec![with_ident.id.clone()];
    for i in 0..410 {
        dup_ids.push(format!("missing-placeholder-{i}"));
    }
    dup_ids.push(with_ident.id.clone());
    let loaded = db.catalog().load_entries_by_ids(&dup_ids).await.unwrap();
    assert_eq!(loaded[&with_ident.id].identifiers.len(), 1);
}

#[tokio::test]
async fn test_ep_component_cache_watch_delivers_directly_past_lru_cap() {
    // Deterministically stage a leader and waiter over `MAX_CACHED_EP_COMPONENTS + 16`
    // disjoint 2-item components. Because `InFlightGuard::finish` delivers each solved
    // `ComponentScoresArc` directly over the `watch` channel, LRU eviction of 16 entries
    // during batch insertion must NOT cause the waiting task to re-solve them.
    let total_comps = MAX_CACHED_EP_COMPONENTS + 16;
    let mut orderings = Vec::with_capacity(total_comps);
    let mut target_ids = Vec::with_capacity(total_comps * 2);
    for i in 0..total_comps {
        let w = format!("w_{i:04}");
        let l = format!("l_{i:04}");
        orderings.push(vec![vec![w.clone()], vec![l.clone()]]);
        target_ids.push(w);
        target_ids.push(l);
    }
    let snapshot = build_scope_snapshot(orderings);
    assert_eq!(snapshot.components.len(), total_comps);

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let snap_arc = Arc::new(snapshot);
    let targets_arc = Arc::new(target_ids);

    // 1. Leader claims all `total_comps` components before the waiter runs.
    let mut guards = Vec::with_capacity(total_comps);
    for comp in snap_arc.components.iter() {
        let ComponentClaim::Leader(guard) = cache.claim_or_wait_component(comp.digest) else {
            panic!("expected leader claim for cold component");
        };
        guards.push(guard);
    }

    // 2. Spawn the waiter and yield until it has attached to all 528 watch channels
    //    (1 receiver lives in `in_flight`, so count >= 2 means the waiter cloned it).
    let waiter = {
        let db_c = db.clone();
        let cache_c = cache.clone();
        let snap_c = Arc::clone(&snap_arc);
        let targets_c = Arc::clone(&targets_arc);
        tokio::spawn(async move {
            let s = CatalogService::with_cache(&db_c, &cache_c);
            s.infer_scores_for_targets(&snap_c, &targets_c).await.unwrap()
        })
    };
    while guards.last().unwrap().tx.as_ref().unwrap().receiver_count() < 2 {
        tokio::task::yield_now().await;
    }

    // 3. Solve and insert all 528 entries into the 512-cap LRU *before* notifying the waiter,
    //    proving 16 entries are genuinely evicted before watch delivery.
    let solved = run_solve_ep_components(snap_arc.components.as_ref().clone()).await.unwrap();
    let mut results = Vec::with_capacity(total_comps);
    for (indexed, scores_opt) in solved {
        let scores_arc = Arc::new(scores_opt);
        cache.insert_component(indexed.digest, Arc::clone(&scores_arc));
        results.push(scores_arc);
    }
    let evicted_count =
        snap_arc.components.iter().filter(|c| cache.get_component(c.digest).is_none()).count();
    assert_eq!(evicted_count, total_comps - MAX_CACHED_EP_COMPONENTS);

    for (guard, scores_arc) in guards.into_iter().zip(results) {
        guard.finish(scores_arc);
    }

    // 4. Waiter receives all 528 solved components directly over `watch` with zero re-solves.
    let scores = waiter.await.unwrap();
    assert_eq!(scores.len(), total_comps * 2);
    assert!(scores["w_0000"].mean > scores["l_0000"].mean);
    assert_eq!(cache.component_solve_count(), 0);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_load_want_queues_overview_matches_get_ranked_collection_page() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);

    let watch_q = svc.repo().get_or_create_want_collection("watch").await.unwrap();
    let read_q = svc.repo().get_or_create_want_collection("read").await.unwrap();
    // Empty queue should be omitted from overview results.
    let _empty_q = svc.repo().get_or_create_want_collection("play").await.unwrap();

    let mut watch_ids = Vec::new();
    for title in [
        "Alpha Film",
        "Bravo Film",
        "Charlie Film",
        "Delta Film",
        "Echo Film",
        "Foxtrot Film",
        "Zulu Film",
    ] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().add_collection_entry(&watch_q.id, &e.id, None).await.unwrap();
        watch_ids.push(e.id);
    }
    // Put Alpha Film in read_q too, where it is NOT compared, to prove per-queue pair scoping.
    svc.repo().add_collection_entry(&read_q.id, &watch_ids[0], None).await.unwrap();

    let mut read_ids = Vec::new();
    for title in ["Book A", "Book B", "Book C", "Book D"] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().add_collection_entry(&read_q.id, &e.id, None).await.unwrap();
        read_ids.push(e.id);
    }

    // Watch queue: Zulu > Alpha (above & below zero), Charlie == Echo (tied at 0.0 -> zero_compared).
    // Bravo, Delta, Foxtrot stay uncompared and interleave alphabetically with Charlie & Echo.
    svc.append_comparison(
        Some(&watch_q.id),
        &[vec![watch_ids[6].clone()], vec![watch_ids[0].clone()]],
        None,
    )
    .await
    .unwrap();
    svc.append_comparison(
        Some(&watch_q.id),
        &[vec![watch_ids[2].clone(), watch_ids[4].clone()]],
        None,
    )
    .await
    .unwrap();

    // Read queue: Book D > Book B; Alpha Film, Book A, Book C remain uncompared.
    // Also add a merged entry and a stale comparison referencing an entry removed from the queue.
    let merged_dup = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book B Duplicate".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().add_collection_entry(&read_q.id, &merged_dup.id, None).await.unwrap();
    svc.merge_entries(&merged_dup.id, &read_ids[1]).await.unwrap();

    let removed_entry = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Removed From Queue".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().add_collection_entry(&read_q.id, &removed_entry.id, None).await.unwrap();
    svc.append_comparison(
        Some(&read_q.id),
        &[vec![read_ids[3].clone()], vec![read_ids[1].clone()]],
        None,
    )
    .await
    .unwrap();
    svc.append_comparison(
        Some(&read_q.id),
        &[vec![removed_entry.id.clone()], vec![read_ids[1].clone()]],
        None,
    )
    .await
    .unwrap();
    svc.repo().remove_collection_entry(&read_q.id, &removed_entry.id).await.unwrap();

    // Non-Want global list passed alongside Want collections must be ignored by overview.
    let non_want_list = svc
        .repo()
        .create_manual_collection(
            "Global Shelf",
            Some("global-shelf"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    svc.repo().add_collection_entry(&non_want_list.id, &read_ids[0], None).await.unwrap();

    let mut candidate_cols: Vec<CollectionSummary> = svc
        .repo()
        .list_collections(true, false)
        .await
        .unwrap()
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want || c.id == non_want_list.id)
        .collect();
    assert!(candidate_cols.iter().any(|c| c.role != CollectionRole::Want));

    for page_size in [2, 3, 4, 50] {
        let (overview, total_items) = svc
            .load_want_queues_overview(&candidate_cols, page_size, WantQueueSort::Priority)
            .await
            .unwrap();
        assert_eq!(overview.len(), 2, "empty queue and non-Want list should be excluded");

        // Cross-path EpScoreCache parity: `load_want_queues_overview` warmed the cache, so
        // per-queue `get_ranked_collection_page` calls must trigger zero additional EP solves.
        let solves_after_overview = cache.component_solve_count();
        let mut expected_total = 0usize;
        for actual in &overview {
            let slug = actual.collection.slug.as_deref().unwrap_or(&actual.collection.id);
            let expected = svc
                .get_ranked_collection_page(
                    slug,
                    true,
                    &RankedCollectionFilter::default(),
                    1,
                    page_size,
                    false,
                )
                .await
                .unwrap();
            expected_total += expected.full_total;
            assert_eq!(actual.collection.id, expected.view.collection.id);
            assert_eq!(actual.collection.member_count, expected.full_total);
            assert_eq!(actual.comparison_count, expected.view.comparison_count);
            assert_eq!(actual.is_priority_scope, expected.view.is_priority_scope);
            assert_eq!(actual.rows.len(), expected.view.rows.len());
            for (got_row, exp_row) in actual.rows.iter().zip(expected.view.rows.iter()) {
                assert_eq!(got_row.rank, exp_row.rank);
                assert_eq!(got_row.entry.id, exp_row.entry.id);
                assert_eq!(got_row.tier, exp_row.tier);
                assert!(got_row.added_at.is_some());
                assert_eq!(got_row.added_at, exp_row.added_at);
                assert!((got_row.score.mean - exp_row.score.mean).abs() <= 1e-12);
                assert!((got_row.score.variance - exp_row.score.variance).abs() <= 1e-12);
                assert!((got_row.bar_pct - exp_row.bar_pct).abs() <= 1e-9);
            }
        }
        assert_eq!(cache.component_solve_count(), solves_after_overview);
        assert_eq!(total_items, expected_total);
    }

    // Re-running with warm cache must perform zero additional EP solves.
    let solves_before = cache.component_solve_count();
    candidate_cols.retain(|c| c.role == CollectionRole::Want);
    let (overview_cached, _) =
        svc.load_want_queues_overview(&candidate_cols, 10, WantQueueSort::Priority).await.unwrap();
    assert_eq!(overview_cached.len(), 2);
    assert_eq!(cache.component_solve_count(), solves_before);
}

#[tokio::test]
async fn test_load_want_queues_overview_sorting_modes_and_added_at() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);
    let read_q = svc.repo().get_or_create_want_collection("read").await.unwrap();

    let t1 = UtcDateTime::from_ymd_hms(2025, 1, 1, 10, 0, 0).unwrap();
    let t2 = UtcDateTime::from_ymd_hms(2025, 1, 2, 10, 0, 0).unwrap();
    let t3 = UtcDateTime::from_ymd_hms(2025, 1, 3, 10, 0, 0).unwrap();
    let t4 = UtcDateTime::from_ymd_hms(2025, 1, 4, 10, 0, 0).unwrap();

    // Create 4 items with distinct titles, publication dates, and added_at timestamps:
    // - "Alpha Oldest" (added t1, published 2024)
    // - "Bravo Mid"    (added t2, no pub date)
    // - "Charlie New"  (added t3, published 2025-06-01)
    // - "Zulu Latest"  (added t4, published 2020)
    let specs = [
        (
            "Alpha Oldest",
            Some(UtcDateTime::from_ymd_hms(2024, 3, 1, 0, 0, 0).unwrap()),
            Some(2024),
            t1,
        ),
        ("Bravo Mid", None, None, t2),
        (
            "Charlie New",
            Some(UtcDateTime::from_ymd_hms(2025, 6, 1, 0, 0, 0).unwrap()),
            Some(2025),
            t3,
        ),
        (
            "Zulu Latest",
            Some(UtcDateTime::from_ymd_hms(2020, 1, 1, 0, 0, 0).unwrap()),
            Some(2020),
            t4,
        ),
    ];
    let mut ids = Vec::new();
    for (title, pub_at, year, added_at) in specs {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: title.to_owned(),
                published_at: pub_at,
                release_year: year,
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().add_collection_entry(&read_q.id, &e.id, None).await.unwrap();
        sqlx::query(
            "UPDATE collection_entries SET added_at = ? WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(added_at)
        .bind(&read_q.id)
        .bind(&e.id)
        .execute(db.pool())
        .await
        .unwrap();
        ids.push(e.id);
    }

    // Priority comparison: Bravo > Alpha
    svc.append_comparison(Some(&read_q.id), &[vec![ids[1].clone()], vec![ids[0].clone()]], None)
        .await
        .unwrap();

    let want_cols: Vec<CollectionSummary> = svc
        .repo()
        .list_collections(true, false)
        .await
        .unwrap()
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want)
        .collect();

    // 1. Default (`WantQueueSort::default()` -> AddedDesc): even with page_size=2,
    //    newly queued "Zulu Latest" (t4) and "Charlie New" (t3) are NEVER cut off!
    let (default_top2, total_top2) =
        svc.load_want_queues_overview(&want_cols, 2, WantQueueSort::default()).await.unwrap();
    assert_eq!(total_top2, 4);
    let top2_titles: Vec<&str> =
        default_top2[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(top2_titles, vec!["Zulu Latest", "Charlie New"]);
    assert_eq!(default_top2[0].rows[0].added_at, Some(t4));
    assert_eq!(default_top2[0].rows[1].added_at, Some(t3));

    // Full AddedDesc order
    let (added_all, _) =
        svc.load_want_queues_overview(&want_cols, 20, WantQueueSort::default()).await.unwrap();
    let added_titles: Vec<&str> =
        added_all[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(added_titles, vec!["Zulu Latest", "Charlie New", "Bravo Mid", "Alpha Oldest"]);

    // 2. Priority: Bravo (>0), then zero-band (Charlie New, Zulu Latest), then Alpha (<0)
    let (prio, _) =
        svc.load_want_queues_overview(&want_cols, 20, WantQueueSort::Priority).await.unwrap();
    let prio_titles: Vec<&str> = prio[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(prio_titles, vec!["Bravo Mid", "Charlie New", "Zulu Latest", "Alpha Oldest"]);

    // 3. PublishedDesc: 2025 -> 2024 -> 2020 -> NULL (Bravo Mid last)
    let (pub_desc, _) =
        svc.load_want_queues_overview(&want_cols, 20, WantQueueSort::PublishedDesc).await.unwrap();
    let pub_titles: Vec<&str> = pub_desc[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(pub_titles, vec!["Charlie New", "Alpha Oldest", "Zulu Latest", "Bravo Mid"]);

    // 4. TitleAsc: Alpha -> Bravo -> Charlie -> Zulu
    let (title_asc, _) =
        svc.load_want_queues_overview(&want_cols, 20, WantQueueSort::TitleAsc).await.unwrap();
    let alpha_titles: Vec<&str> =
        title_asc[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(alpha_titles, vec!["Alpha Oldest", "Bravo Mid", "Charlie New", "Zulu Latest"]);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_load_want_queues_overview_pagination_across_all_sort_modes() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache = EpScoreCache::new();
    let svc = CatalogService::with_cache(&db, &cache);
    let read_q = svc.repo().get_or_create_want_collection("read").await.unwrap();

    let t1 = UtcDateTime::from_ymd_hms(2025, 1, 1, 10, 0, 0).unwrap();
    let t2 = UtcDateTime::from_ymd_hms(2025, 1, 2, 10, 0, 0).unwrap();
    let t3 = UtcDateTime::from_ymd_hms(2025, 1, 3, 10, 0, 0).unwrap();
    let t4 = UtcDateTime::from_ymd_hms(2025, 1, 4, 10, 0, 0).unwrap();
    let t5 = UtcDateTime::from_ymd_hms(2025, 1, 5, 10, 0, 0).unwrap();
    let t6 = UtcDateTime::from_ymd_hms(2025, 1, 6, 10, 0, 0).unwrap();

    // 6 items (3 compared: Charlie > Echo > Alpha; 3 uncompared: Bravo, Delta, Foxtrot) arranged
    // so EVERY sort mode mixes compared and uncompared items on both sides of page_size = 2 and 3.
    let specs = [
        ("Alpha", Some(UtcDateTime::from_ymd_hms(2024, 3, 1, 0, 0, 0).unwrap()), Some(2024), t1),
        ("Bravo", Some(UtcDateTime::from_ymd_hms(2021, 1, 1, 0, 0, 0).unwrap()), Some(2021), t5),
        ("Charlie", Some(UtcDateTime::from_ymd_hms(2025, 6, 1, 0, 0, 0).unwrap()), Some(2025), t3),
        ("Delta", None, None, t2),
        ("Echo", Some(UtcDateTime::from_ymd_hms(2022, 5, 1, 0, 0, 0).unwrap()), Some(2022), t6),
        ("Foxtrot", Some(UtcDateTime::from_ymd_hms(2026, 1, 1, 0, 0, 0).unwrap()), Some(2026), t4),
    ];
    let mut ids = Vec::new();
    for (title, pub_at, year, added_at) in specs {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: title.to_owned(),
                published_at: pub_at,
                release_year: year,
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().add_collection_entry(&read_q.id, &e.id, None).await.unwrap();
        sqlx::query(
            "UPDATE collection_entries SET added_at = ? WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(added_at)
        .bind(&read_q.id)
        .bind(&e.id)
        .execute(db.pool())
        .await
        .unwrap();
        ids.push(e.id);
    }

    // Priority chain: Charlie (>0) > Echo (0) > Alpha (<0).
    svc.append_comparison(
        Some(&read_q.id),
        &[vec![ids[2].clone()], vec![ids[4].clone()], vec![ids[0].clone()]],
        None,
    )
    .await
    .unwrap();

    let manual_cols: Vec<CollectionSummary> = svc
        .repo()
        .list_collections(true, false)
        .await
        .unwrap()
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want)
        .collect();
    // Clone with `has_generator = true` to also exercise the defensive dynamic/generator fallback.
    let generator_fallback_cols: Vec<CollectionSummary> = manual_cols
        .iter()
        .cloned()
        .map(|mut c| {
            c.has_generator = true;
            c
        })
        .collect();

    let expected_by_sort = [
        (WantQueueSort::AddedDesc, vec!["Echo", "Bravo", "Foxtrot", "Charlie", "Delta", "Alpha"]),
        (WantQueueSort::Priority, vec!["Charlie", "Bravo", "Delta", "Echo", "Foxtrot", "Alpha"]),
        (
            WantQueueSort::PublishedDesc,
            vec!["Foxtrot", "Charlie", "Alpha", "Echo", "Bravo", "Delta"],
        ),
        (WantQueueSort::TitleAsc, vec!["Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot"]),
    ];

    for cols in [&manual_cols, &generator_fallback_cols] {
        for (sort, full_expected) in &expected_by_sort {
            let (full_views, full_total) =
                svc.load_want_queues_overview(cols, 20, *sort).await.unwrap();
            assert_eq!(full_total, 6);
            assert_eq!(full_views[0].collection.member_count, 6);
            let full_titles: Vec<&str> =
                full_views[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
            assert_eq!(full_titles, *full_expected);

            for page_size in [2usize, 3usize] {
                let (paged_views, paged_total) =
                    svc.load_want_queues_overview(cols, page_size, *sort).await.unwrap();
                assert_eq!(paged_total, 6, "total count must stay 6 for {sort:?} page={page_size}");
                assert_eq!(paged_views[0].collection.member_count, 6);
                assert_eq!(paged_views[0].rows.len(), page_size);
                let paged_titles: Vec<&str> =
                    paged_views[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
                assert_eq!(
                    paged_titles,
                    full_expected[..page_size],
                    "paginated prefix mismatch for {sort:?} page_size={page_size}"
                );
                let ranks: Vec<usize> = paged_views[0].rows.iter().map(|r| r.rank).collect();
                let expected_ranks: Vec<usize> = (1..=page_size).collect();
                assert_eq!(ranks, expected_ranks);
                for (got, exp) in paged_views[0].rows.iter().zip(full_views[0].rows.iter()) {
                    assert_eq!(got.entry.id, exp.entry.id);
                    assert_eq!(got.added_at, exp.added_at);
                }
            }
        }
    }
}

#[tokio::test]
async fn test_catalog_service_resolve_add_and_toggle_want_queue() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    // 1. resolve_or_create_and_add_to_collection: creates with dominant kind, links existing.
    let books_list = svc
        .repo()
        .create_manual_collection("Reading Canon", Some("canon"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let seed = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            creators: vec!["Frank Herbert".to_owned()],
            release_year: Some(1965),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().add_collection_entry(&books_list.id, &seed.id, None).await.unwrap();

    assert!(
        svc.resolve_or_create_and_add_to_collection(&books_list.id, "   ", None, vec![], None)
            .await
            .is_err()
    );
    let linked = svc
        .resolve_or_create_and_add_to_collection(&books_list.id, "Dune", None, vec![], None)
        .await
        .unwrap();
    assert!(linked.linked_existing);
    assert_eq!(linked.entry.id, seed.id);

    let created = svc
        .resolve_or_create_and_add_to_collection(
            &books_list.id,
            "Hyperion",
            None,
            vec!["Dan Simmons".to_owned()],
            Some(1989),
        )
        .await
        .unwrap();
    assert!(!created.linked_existing);
    assert_eq!(created.entry.kind, EntryKind::Book);

    // 2. toggle_entry_want_queue: toggles membership on and off (default + override).
    let added = svc.toggle_entry_want_queue(&created.entry.id, None).await.unwrap();
    assert!(added.in_queue);
    assert_eq!(added.queue_title, "Want: Book");
    let removed = svc.toggle_entry_want_queue(&created.entry.id, None).await.unwrap();
    assert!(!removed.in_queue);
    assert_eq!(removed.queue_title, "Want: Book");
    let custom_added =
        svc.toggle_entry_want_queue(&created.entry.id, Some(WANT_TO_READ_SLUG)).await.unwrap();
    assert!(custom_added.in_queue);
    assert_eq!(custom_added.queue_title, "Want to Read");
    let custom_removed =
        svc.toggle_entry_want_queue(&created.entry.id, Some(WANT_TO_READ_SLUG)).await.unwrap();
    assert!(!custom_removed.in_queue);
    assert_eq!(custom_removed.queue_title, "Want to Read");
}

#[tokio::test]
async fn test_catalog_service_quick_log_and_complete_want_queue() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    // 1. quick_log_entry: want + consumed workflows and validation.
    let w1 = svc
        .quick_log_entry(QuickLogInput {
            title: "Stalker".to_owned(),
            kind: "movie".to_owned(),
            action: "want".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            release_year: Some(1979),
            identifier: None,
            notes: Some("Weekend".to_owned()),
            rank_after: true,
        })
        .await
        .unwrap();
    assert_eq!(w1.action, "want");
    assert!(w1.rank_want);
    assert!(w1.rank_slug.is_none());

    let w2 = svc
        .quick_log_entry(QuickLogInput {
            title: "Solaris".to_owned(),
            kind: "movie".to_owned(),
            action: "want".to_owned(),
            creators: vec!["Andrei Tarkovsky".to_owned()],
            release_year: Some(1972),
            identifier: None,
            notes: None,
            rank_after: true,
        })
        .await
        .unwrap();
    assert_eq!(w2.rank_slug.as_deref(), Some("movies"));

    let c1 = svc
        .quick_log_entry(QuickLogInput {
            title: "Stalker".to_owned(),
            kind: "movie".to_owned(),
            action: "consumed".to_owned(),
            creators: vec![],
            release_year: None,
            identifier: None,
            notes: None,
            rank_after: true,
        })
        .await
        .unwrap();
    assert_eq!(c1.action, "consumed");
    assert_eq!(c1.entry.id, w1.entry.id);
    assert!(c1.rank_slug.is_none());

    // 4. complete_want_queue_entry: validates queue existence and resolves post-consumption rank.
    assert!(svc.complete_want_queue_entry("", &w2.entry.id, true).await.is_err());
    assert!(svc.complete_want_queue_entry("nonexistent", &w2.entry.id, true).await.is_err());
    let (completed_log, rank_slug) =
        svc.complete_want_queue_entry("movies", &w2.entry.id, true).await.unwrap();
    assert_eq!(completed_log.entry.id, w2.entry.id);
    assert_eq!(rank_slug.as_deref(), Some("movies"));
}

#[tokio::test]
async fn test_ep_component_cache_persists_across_restarts_and_warms_global_scope() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cache1 = EpScoreCache::new();
    let svc1 = CatalogService::with_cache(&db, &cache1);

    let mut ids = Vec::new();
    for (kind, title) in [
        (EntryKind::Movie, "Movie A"),
        (EntryKind::Movie, "Movie B"),
        (EntryKind::Book, "Book A"),
        (EntryKind::Book, "Book B"),
    ] {
        let e = svc1
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(kind),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc1.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        svc1.repo()
            .add_collection_entry(roche_core::identity::STARRED_COLLECTION_ID, &e.id, None)
            .await
            .unwrap();
        ids.push(e.id);
    }

    svc1.append_comparison(None, &[vec![ids[0].clone()], vec![ids[1].clone()]], None)
        .await
        .unwrap();
    svc1.append_comparison(None, &[vec![ids[2].clone()], vec![ids[3].clone()]], None)
        .await
        .unwrap();

    // Pre-warming solves both global components once and persists them to SQLite.
    let warmed = svc1.warm_global_ep_cache().await.unwrap();
    assert_eq!(warmed, 2);
    assert_eq!(cache1.component_solve_count(), 2);

    // Loading Starred on the warm cache performs zero solves.
    let page1 = svc1
        .get_ranked_collection_page(
            "starred",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(cache1.component_solve_count(), 2);
    assert_eq!(page1.view.rows.len(), 4);

    // Simulating a server restart with a brand-new in-memory `EpScoreCache` must hydrate
    // both components from SQLite with ZERO EP solves and identical scores.
    let restarted_cache = EpScoreCache::new();
    let restarted_svc = CatalogService::with_cache(&db, &restarted_cache);
    let page2 = restarted_svc
        .get_ranked_collection_page(
            "starred",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(restarted_cache.component_solve_count(), 0);
    assert_eq!(page2.view.rows.len(), page1.view.rows.len());
    for (r1, r2) in page1.view.rows.iter().zip(page2.view.rows.iter()) {
        assert_eq!(r1.entry.id, r2.entry.id);
        assert!((r1.score.mean - r2.score.mean).abs() <= 1e-12);
        assert!((r1.score.variance - r2.score.variance).abs() <= 1e-12);
    }
}

#[tokio::test]
async fn test_ep_component_cache_sqlite_lru_prune_touch_and_tombstone_hydration_guard() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let repo = db.catalog();
    let timeout = std::time::Duration::from_secs(1);

    let d1 = [1u8; 32];
    let d2 = [2u8; 32];
    let d3 = [3u8; 32];
    let d4 = [4u8; 32];
    let blob = vec![1u8, 1u8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xf0, 0x3f];

    // Insert 3 entries and manually age d1 & d2 so pruning order is deterministic.
    repo.save_ep_component_cache_entries(
        &[(d1, 1, blob.clone()), (d2, 1, blob.clone()), (d3, 1, blob.clone())],
        10,
        timeout,
    )
    .await
    .unwrap();
    sqlx::query("UPDATE ep_component_cache SET updated_at = 100 WHERE digest = ?")
        .bind(d1.as_slice())
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE ep_component_cache SET updated_at = 200 WHERE digest = ?")
        .bind(d2.as_slice())
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE ep_component_cache SET updated_at = 300 WHERE digest = ?")
        .bind(d3.as_slice())
        .execute(db.pool())
        .await
        .unwrap();

    // Touch d1 so it becomes newest; then insert d4 with cap=3 -> d2 (oldest) must be pruned.
    repo.touch_ep_component_cache_entries(&[d1], timeout).await.unwrap();
    repo.save_ep_component_cache_entries(&[(d4, 1, blob)], 3, timeout).await.unwrap();
    let loaded = repo.load_ep_component_cache_entries(&[d1, d2, d3, d4]).await.unwrap();
    assert_eq!(loaded.len(), 3);
    assert!(loaded.contains_key(&d1), "touched entry must survive LRU pruning");
    assert!(!loaded.contains_key(&d2), "oldest untouched entry must be evicted");
    assert!(loaded.contains_key(&d3));
    assert!(loaded.contains_key(&d4));

    // Verify `load_entries_with_added_at_by_ids` filters out merged tombstones and non-members.
    let svc = CatalogService::new(&db);
    let e_keep = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Keep Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let e_dup = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dup Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let e_unstarred = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Unstarred Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo()
        .add_collection_entry(roche_core::identity::STARRED_COLLECTION_ID, &e_keep.id, None)
        .await
        .unwrap();
    svc.repo()
        .add_collection_entry(roche_core::identity::STARRED_COLLECTION_ID, &e_dup.id, None)
        .await
        .unwrap();
    svc.merge_entries(&e_dup.id, &e_keep.id).await.unwrap();

    let (hydrated, added) = repo
        .load_entries_with_added_at_by_ids(
            Some(roche_core::identity::STARRED_COLLECTION_ID),
            &[e_keep.id.clone(), e_dup.id.clone(), e_unstarred.id.clone()],
        )
        .await
        .unwrap();
    assert_eq!(hydrated.len(), 1);
    assert!(hydrated.contains_key(&e_keep.id));
    assert!(!hydrated.contains_key(&e_dup.id), "merged tombstone must not be hydrated");
    assert!(!hydrated.contains_key(&e_unstarred.id), "non-member must not be hydrated");
    assert!(added.contains_key(&e_keep.id));
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_albums_list_includes_all_entries_defaults_to_engaged_and_implies_started_from_tracks()
{
    use crate::domain::ListStatusFilter;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let finished = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kind of Blue".to_owned(),
            creators: vec!["Miles Davis".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let started_direct = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "In Rainbows".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let started_via_track = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kid A".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let unstarted = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Amnesiac".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let track = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Everything In Its Right Place".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            parent_collection_id: Some(started_via_track.id.clone()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    svc.repo()
        .log_consumption(&finished.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&started_direct.id, ConsumptionStatus::Started, None, None)
        .await
        .unwrap();
    // Playing/finishing a track implies its parent album is started (without marking the album finished).
    svc.repo().log_consumption(&track.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    svc.append_comparison(
        None,
        &[vec![finished.id.clone()], vec![started_direct.id.clone()]],
        None,
    )
    .await
    .unwrap();

    // 1. Default status filter on `albums` is Engaged (finished + started + implied-started = 3 of 4).
    let engaged_page = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(engaged_page.default_status_filter, ListStatusFilter::Engaged);
    assert_eq!(engaged_page.status_filter, ListStatusFilter::Engaged);
    assert_eq!(engaged_page.full_total, 3);
    assert_eq!(engaged_page.all_total, 4);
    assert_eq!(engaged_page.total_matching, 3);
    let engaged_ids: HashSet<&str> =
        engaged_page.view.rows.iter().map(|r| r.entry.id.as_str()).collect();
    assert!(engaged_ids.contains(finished.id.as_str()));
    assert!(engaged_ids.contains(started_direct.id.as_str()));
    assert!(engaged_ids.contains(started_via_track.id.as_str()));
    assert!(!engaged_ids.contains(unstarted.id.as_str()));

    // 2. Consumed filter shows only directly finished album.
    let consumed_page = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::Consumed),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(consumed_page.total_matching, 1);
    assert_eq!(consumed_page.view.rows[0].entry.id, finished.id);

    // 3. Started filter shows both directly-started and track-implied-started albums, excluding finished.
    let started_page = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::Started),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(started_page.total_matching, 2);
    let started_ids: HashSet<&str> =
        started_page.view.rows.iter().map(|r| r.entry.id.as_str()).collect();
    assert!(started_ids.contains(started_direct.id.as_str()));
    assert!(started_ids.contains(started_via_track.id.as_str()));

    // 4. All filter includes the unstarted album after the ranked pool with `tier: None`.
    let all_page = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter { status: Some(ListStatusFilter::All), ..Default::default() },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(all_page.total_matching, 4);
    assert_eq!(all_page.full_total, 3);
    let unstarted_row = all_page.view.rows.iter().find(|r| r.entry.id == unstarted.id).unwrap();
    assert_eq!(unstarted_row.rank, 4);
    assert_eq!(unstarted_row.tier, None);
    assert!(unstarted_row.is_unranked);

    // 5. Unstarted album STILL appears in `load_entry_ranked_appearances` with `rank: None`
    //    and can be focus-ranked via `prepare_rank_session` and `select_next_cluster`.
    let unstarted_detail = svc.repo().get_entry_detail(&unstarted.id).await.unwrap().unwrap();
    let apps = svc.load_entry_ranked_appearances(&unstarted_detail).await;
    assert_eq!(apps.len(), 1);
    assert_eq!(apps[0].slug, "albums");
    assert_eq!(apps[0].rank, None);
    assert_eq!(apps[0].total, 3);

    let session = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "albums",
                focus_id: Some(&unstarted.id),
                max_rounds: 3,
                effective_k: 3,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert!(!session.focus_missing);
    assert!(session.cluster.entries.iter().any(|e| e.id == unstarted.id));

    let (_col, cluster_entries, _scores) = svc
        .select_next_cluster(
            "albums",
            false,
            &ClusterSelectFilter {
                focus_ids: vec![unstarted.id.clone()],
                max_k: 3,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(cluster_entries.iter().any(|e| e.id == unstarted.id));

    // 6. Once compared, the unstarted album joins the Engaged ranking pool with a real rank & tier.
    svc.append_comparison(None, &[vec![unstarted.id.clone()], vec![finished.id.clone()]], None)
        .await
        .unwrap();
    let after_rank = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(after_rank.full_total, 4);
    assert_eq!(after_rank.view.rows[0].entry.id, unstarted.id);
    assert_eq!(after_rank.view.rows[0].tier, Some('S'));
    assert!(!after_rank.view.rows[0].is_unranked);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_four_band_pagination_abandoned_merged_tracks_and_export_parity() {
    use roche_core::domain::ListStatusFilter;
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let a_win = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Alpha Winner".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_zero = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Beta Zero".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_lose = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Gamma Loser".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_unstarted = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Delta Unstarted".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_abandoned = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Epsilon Abandoned".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_merged_track_host = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Zeta Merged Track Host".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // `a_win` has BOTH a consumed child track AND its own consumed log -> Finished, NOT Started.
    let win_track = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Win Track".to_owned(),
            creators: vec!["Artist".to_owned()],
            parent_collection_id: Some(a_win.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&win_track.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    svc.repo().log_consumption(&a_win.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // `a_zero` is started via a `started` child song.
    let zero_track = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Zero Track".to_owned(),
            creators: vec!["Artist".to_owned()],
            parent_collection_id: Some(a_zero.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&zero_track.id, ConsumptionStatus::Started, None, None)
        .await
        .unwrap();

    // `a_lose` is consumed.
    svc.repo().log_consumption(&a_lose.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // `a_abandoned` was started then later abandoned -> NOT in Engaged or Started.
    let t1 = UtcDateTime::from_ymd_hms(2026, 1, 1, 10, 0, 0).unwrap();
    let t2 = UtcDateTime::from_ymd_hms(2026, 1, 2, 10, 0, 0).unwrap();
    svc.repo()
        .log_consumption(&a_abandoned.id, ConsumptionStatus::Started, None, Some(t1))
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&a_abandoned.id, ConsumptionStatus::Abandoned, None, Some(t2))
        .await
        .unwrap();

    // `a_merged_track_host` has a child track tombstoned via `merged_into_id` -> NOT implied started.
    let merged_track = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Merged Dup Track".to_owned(),
            creators: vec!["Artist".to_owned()],
            parent_collection_id: Some(a_merged_track_host.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&merged_track.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&win_track.id)
        .bind(&merged_track.id)
        .execute(db.pool())
        .await
        .unwrap();

    // Compare `a_win > a_lose` so `a_win` is Band 1 (above), `a_zero` is Band 2 (zero), `a_lose` is Band 3 (below).
    svc.append_comparison(None, &[vec![a_win.id.clone()], vec![a_lose.id.clone()]], None)
        .await
        .unwrap();

    // Multi-page 4-band pagination (`limit = 1`) under `status=all` must step cleanly across all 6 albums.
    let mut seen_ids = Vec::new();
    let mut unranked_flags = Vec::new();
    for page in 1..=6 {
        let p = svc
            .get_ranked_collection_page(
                "albums",
                false,
                &RankedCollectionFilter {
                    status: Some(ListStatusFilter::All),
                    ..Default::default()
                },
                page,
                1,
                true,
            )
            .await
            .unwrap();
        assert_eq!(p.total_matching, 6);
        assert_eq!(p.full_total, 3);
        assert_eq!(p.all_total, 6);
        assert_eq!(p.view.rows.len(), 1);
        seen_ids.push(p.view.rows[0].entry.id.clone());
        unranked_flags.push(p.view.rows[0].is_unranked);
    }
    assert_eq!(&seen_ids[0..3], &[a_win.id.clone(), a_zero.id.clone(), a_lose.id.clone()]);
    assert_eq!(&unranked_flags[0..3], &[false, false, false]);
    assert_eq!(&unranked_flags[3..6], &[true, true, true]);
    assert!(seen_ids[3..6].contains(&a_unstarted.id));
    assert!(seen_ids[3..6].contains(&a_abandoned.id));
    assert!(seen_ids[3..6].contains(&a_merged_track_host.id));

    // `Started` filter must include ONLY `a_zero` (excluding `a_win` which is also consumed,
    // `a_abandoned`, and `a_merged_track_host`), and status-scoped `full_tier_counts` sums to 1.
    let started_only = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::Started),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(started_only.total_matching, 1);
    assert_eq!(started_only.view.rows[0].entry.id, a_zero.id);
    assert_eq!(started_only.full_tier_counts.iter().sum::<usize>(), 1);

    // `status=all` + `tier=S` excludes Band 4 unengaged rows.
    let all_tier_s = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::All),
                tier: Some('S'),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(all_tier_s.total_matching, 1);
    assert_eq!(all_tier_s.view.rows[0].entry.id, a_win.id);

    // Mixed-kind generator list: switching to `status=all` exposes unengaged kinds in `kind_counts`,
    // and export snapshot `member_count` matches live Engaged pool count.
    let gen_col = svc
        .repo()
        .create_manual_collection(
            "Mixed Draw",
            Some("mixed-draw"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let book = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Unstarted Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&gen_col.id, &a_win.id, None).await.unwrap();
    db.catalog().add_collection_entry(&gen_col.id, &book.id, None).await.unwrap();
    db.catalog().set_collection_generator_enabled(&gen_col.id, true).await.unwrap();

    let gen_engaged = svc
        .get_ranked_collection_page(
            "mixed-draw",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(gen_engaged.full_total, 1);
    assert_eq!(gen_engaged.all_total, 2);
    assert_eq!(gen_engaged.kind_counts, vec![(EntryKind::Album, 1)]);

    let gen_all = svc
        .get_ranked_collection_page(
            "mixed-draw",
            false,
            &RankedCollectionFilter { status: Some(ListStatusFilter::All), ..Default::default() },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(gen_all.total_matching, 2);
    assert_eq!(gen_all.kind_counts.len(), 2);

    let collections = db.catalog().list_collections(false, false).await.unwrap();
    let albums_col = collections.iter().find(|c| c.slug.as_deref() == Some("albums")).unwrap();
    let gen_summary = collections.iter().find(|c| c.id == gen_col.id).unwrap();
    assert_eq!(albums_col.member_count, 3);
    assert_eq!(gen_summary.member_count, 1);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_abandoned_album_not_implied_started_by_child_song() {
    use roche_core::domain::ListStatusFilter;
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let album = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Skipped Album".to_owned(),
            creators: vec!["Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let song = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Single Track".to_owned(),
            creators: vec!["Artist".to_owned()],
            parent_collection_id: Some(album.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let t1 = UtcDateTime::from_ymd_hms(2026, 12, 1, 10, 0, 0).unwrap();
    let t2 = UtcDateTime::from_ymd_hms(2026, 12, 2, 10, 0, 0).unwrap();
    let t2_later = UtcDateTime::from_ymd_hms(2026, 12, 2, 15, 0, 0).unwrap();
    let t3 = UtcDateTime::from_ymd_hms(2026, 12, 3, 10, 0, 0).unwrap();
    svc.repo()
        .log_consumption(&song.id, ConsumptionStatus::Consumed, None, Some(t1))
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&album.id, ConsumptionStatus::Abandoned, None, Some(t2))
        .await
        .unwrap();
    // Even a subsequent child-track play does not undo an explicit album abandon.
    svc.repo()
        .log_consumption(&song.id, ConsumptionStatus::Consumed, None, Some(t2_later))
        .await
        .unwrap();

    // Abandoned album in a generator list: counts as abandoned in pool, NOT engaged.
    let gen_col = svc
        .repo()
        .create_manual_collection("Draw Test", Some("draw-test"), CollectionRole::List, None, None)
        .await
        .unwrap();
    db.catalog().add_collection_entry(&gen_col.id, &album.id, None).await.unwrap();
    db.catalog().set_collection_generator_enabled(&gen_col.id, true).await.unwrap();
    let gen_state = db.catalog().get_collection_generator(&gen_col.id).await.unwrap();
    assert_eq!(gen_state.abandoned_count, 1);
    assert_eq!(gen_state.remaining_count, 0);

    // Abandoned album must NOT be implied-started by its consumed child song.
    let engaged = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(engaged.full_total, 0);
    assert_eq!(engaged.all_total, 1);

    let started = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::Started),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(started.total_matching, 0);

    let collections = db.catalog().list_collections(false, false).await.unwrap();
    let albums_col = collections.iter().find(|c| c.slug.as_deref() == Some("albums")).unwrap();
    let gen_summary = collections.iter().find(|c| c.id == gen_col.id).unwrap();
    assert_eq!(albums_col.member_count, 0);
    assert_eq!(gen_summary.member_count, 0);

    // Explicitly re-starting the album after abandoning re-engages it directly.
    svc.repo()
        .log_consumption(&album.id, ConsumptionStatus::Started, None, Some(t3))
        .await
        .unwrap();
    let re_engaged = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(re_engaged.full_total, 1);
    let re_started = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::Started),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(re_started.total_matching, 1);
    let collections_after = db.catalog().list_collections(false, false).await.unwrap();
    let albums_after =
        collections_after.iter().find(|c| c.slug.as_deref() == Some("albums")).unwrap();
    assert_eq!(albums_after.member_count, 1);

    // Consumed + abandoned album remains Engaged (not Started) and matches export.
    svc.repo()
        .log_consumption(&album.id, ConsumptionStatus::Consumed, None, Some(t3))
        .await
        .unwrap();
    let consumed_engaged = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter::default(),
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(consumed_engaged.full_total, 1);
    let consumed_started = svc
        .get_ranked_collection_page(
            "albums",
            false,
            &RankedCollectionFilter {
                status: Some(ListStatusFilter::Started),
                ..Default::default()
            },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    assert_eq!(consumed_started.total_matching, 0);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_article_ignoring_sort_banded_pagination_and_alpha_before_parity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let titles = [
        "There Will Be Blood",
        "The Beatles",
        "Beatles",
        "A Tribe Called Quest",
        "An Awesome Wave",
        "The",
        "The   Strokes",
        "Top Compared",
        "Bottom Compared",
    ];
    let mut by_title: HashMap<&str, String> = HashMap::new();
    for title in titles {
        let entry = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Artist),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo()
            .log_consumption(&entry.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        by_title.insert(title, entry.id);
    }
    // Exercise untrimmed leading/trailing spaces directly in SQLite (as synced/legacy rows can hold).
    sqlx::query("UPDATE entries SET title = '  The   Strokes ' WHERE id = ?")
        .bind(&by_title["The   Strokes"])
        .execute(db.pool())
        .await
        .unwrap();

    // Place "Top Compared" strictly above 0.0 and "Bottom Compared" strictly below 0.0;
    // leave all article-test artists in the zero-band so SQLite ORDER BY and AlphaBefore run.
    let top_id = by_title["Top Compared"].clone();
    let bottom_id = by_title["Bottom Compared"].clone();
    svc.append_comparison(None, &[vec![top_id], vec![bottom_id]], None).await.unwrap();

    let expected_order = [
        "Top Compared",
        "An Awesome Wave",
        "Beatles",
        "The Beatles",
        "  The   Strokes ",
        "The",
        "There Will Be Blood",
        "A Tribe Called Quest",
        "Bottom Compared",
    ];

    // 1. Full in-memory ranking (`sort_by_score_with_ties` + `cmp_title_id_ascii`).
    let full = svc.get_ranked_collection("artists", false).await.unwrap();
    let full_titles: Vec<&str> = full.rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(full_titles, expected_order);

    // 2. Banded SQL pagination (page_size = 2) must match full order & ranks identically.
    let mut paged_titles = Vec::new();
    let mut paged_ranks = Vec::new();
    for page_num in 1..=5 {
        let page = svc
            .get_ranked_collection_page(
                "artists",
                false,
                &RankedCollectionFilter::default(),
                page_num,
                2,
                false,
            )
            .await
            .unwrap();
        for row in page.view.rows {
            paged_titles.push(row.entry.title);
            paged_ranks.push(row.rank);
        }
    }
    assert_eq!(paged_titles, expected_order);
    assert_eq!(paged_ranks, (1..=expected_order.len()).collect::<Vec<_>>());

    // 3. `load_entry_ranked_appearances` (`AlphaBefore` SQLite + `non_zero_before` Rust)
    //    must match every entry's exact rank in `full`!
    for row in &full.rows {
        let detail = svc.repo().get_entry_detail(&row.entry.id).await.unwrap().unwrap();
        let appearances = svc.load_entry_ranked_appearances(&detail).await;
        let artist_app = appearances
            .iter()
            .find(|a| a.slug == "artists")
            .unwrap_or_else(|| panic!("missing artists appearance for '{}'", row.entry.title));
        assert_eq!(
            artist_app.rank,
            Some(row.rank),
            "AlphaBefore rank drift for '{}'",
            row.entry.title
        );
        assert_eq!(artist_app.total, full.rows.len());
    }

    // 4. Want queue overview (`TitleAsc` and `Priority`) SQLite + Rust parity.
    let read_q = svc.repo().get_or_create_want_collection("read").await.unwrap();
    for title in ["The Beatles", "Beatles", "A Clockwork Orange", "An American Tail", "The"] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().add_collection_entry(&read_q.id, &e.id, None).await.unwrap();
    }
    let want_cols: Vec<CollectionSummary> = svc
        .repo()
        .list_collections(true, false)
        .await
        .unwrap()
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want)
        .collect();
    let (title_asc, _) =
        svc.load_want_queues_overview(&want_cols, 20, WantQueueSort::TitleAsc).await.unwrap();
    let want_titles: Vec<&str> = title_asc[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(
        want_titles,
        ["An American Tail", "Beatles", "The Beatles", "A Clockwork Orange", "The"]
    );
    let (title_asc_top2, _) =
        svc.load_want_queues_overview(&want_cols, 2, WantQueueSort::TitleAsc).await.unwrap();
    let want_top2: Vec<&str> =
        title_asc_top2[0].rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(want_top2, ["An American Tail", "Beatles"]);

    // 5. `list_collections` and `ItemRepo::list_filtered_page` (`ItemSortField::Title`).
    svc.repo()
        .create_manual_collection("The Classics", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    svc.repo()
        .create_manual_collection("Classics", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    svc.repo()
        .create_manual_collection("A Brief History", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let manual_titles: Vec<String> = svc
        .repo()
        .list_collections(false, false)
        .await
        .unwrap()
        .into_iter()
        .filter(|c| !c.is_dynamic() && c.id != roche_core::identity::STARRED_COLLECTION_ID)
        .map(|c| c.title)
        .collect();
    assert_eq!(manual_titles, ["A Brief History", "Classics", "The Classics"]);

    for (slug, title) in [
        ("the-strokes", "The Strokes"),
        ("beatles", "Beatles"),
        ("the-beatles", "The Beatles"),
        ("an-american", "An American Tail"),
    ] {
        let url = url::Url::parse(&format!("https://example.com/{slug}")).unwrap();
        db.items()
            .save_manual_input_with_tags(&crate::db::ManualItemInput {
                url: &url,
                title,
                summary: None,
                content_html: Some("<p>Body</p>"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: crate::db::ContentType::Article,
                tags: &[],
            })
            .await
            .unwrap();
    }
    let items_asc = db
        .items()
        .list_filtered_page(&crate::db::ItemFilter {
            sort: Some(crate::db::ItemSortField::Title),
            order: Some(crate::db::SortOrder::Asc),
            ..crate::db::ItemFilter::default()
        })
        .await
        .unwrap();
    let asc_titles: Vec<&str> = items_asc.items.iter().map(|i| i.title.as_str()).collect();
    assert_eq!(asc_titles, ["An American Tail", "Beatles", "The Beatles", "The Strokes"]);

    let items_desc = db
        .items()
        .list_filtered_page(&crate::db::ItemFilter {
            sort: Some(crate::db::ItemSortField::Title),
            order: Some(crate::db::SortOrder::Desc),
            ..crate::db::ItemFilter::default()
        })
        .await
        .unwrap();
    let desc_titles: Vec<&str> = items_desc.items.iter().map(|i| i.title.as_str()).collect();
    assert_eq!(desc_titles, ["The Strokes", "The Beatles", "Beatles", "An American Tail"]);
}
