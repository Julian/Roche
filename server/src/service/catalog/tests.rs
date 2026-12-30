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
    domain::CollectionRole,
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
    // Calibrate the peer pool (`ids[1..]`), then tie `focus` with `opp1` so `opp1` stays highly
    // confusable with `focus`.
    svc.append_comparison(
        None,
        &ids[1..].iter().map(|id| vec![id.clone()]).collect::<Vec<_>>(),
        None,
    )
    .await
    .unwrap();
    svc.append_comparison(None, &[vec![focus.clone(), opp1.clone()]], None).await.unwrap();

    let ranked = svc.get_ranked_collection("movies", false).await.unwrap();
    let covered_pair: HashSet<String> = [focus.clone(), opp1.clone()].into_iter().collect();

    // Round 0 (prior-session tie with `opp1`): `opp1` is rejected via `is_covered`, retried with
    // exclusion, and `opp2` is honored from `excluded_ids`.
    let covered_retry_filter = ClusterSelectFilter {
        max_k: 2,
        iteration: 0,
        focus_ids: vec![focus.clone()],
        excluded_ids: vec![opp2.clone()],
        ..ClusterSelectFilter::default()
    };
    let retried = svc
        .select_uncovered_cluster_prioritized_from_ranked_view(
            &ranked,
            &covered_retry_filter,
            |cand_ids| cand_ids.iter().all(|id| covered_pair.contains(id)),
        )
        .await
        .unwrap();
    assert_eq!(retried.entries.len(), 2);
    assert_eq!(retried.priority_ids[0], focus);
    assert!(retried.entries.iter().any(|e| e.id == focus));
    assert!(retried.entries.iter().all(|e| e.id != opp1));
    assert!(retried.entries.iter().all(|e| e.id != opp2));

    // Round 1 (same-session tie with `opp1`): avoids both session-faced `opp1` and excluded `opp2`.
    let filter = ClusterSelectFilter {
        max_k: 2,
        iteration: 1,
        focus_ids: vec![focus.clone()],
        excluded_ids: vec![opp2.clone()],
        ..ClusterSelectFilter::default()
    };
    let picked = svc
        .select_uncovered_cluster_prioritized_from_ranked_view(&ranked, &filter, |cand_ids| {
            cand_ids.iter().all(|id| covered_pair.contains(id))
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
        .select_uncovered_cluster_prioritized_from_ranked_view(
            &ranked,
            &fallback_filter,
            |cand_ids| cand_ids.iter().all(|id| covered_pair.contains(id)),
        )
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
            .get_ranked_collection_page("songs", false, &RankedCollectionFilter::default(), p, 5)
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
async fn test_ranked_collection_page_filtering_json_creators_monotonic_ranks_and_clamped_page() {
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
        )
        .await
        .unwrap();
    assert_eq!(herbert.total_matching, 3);
    let ranks: Vec<usize> = herbert.view.rows.iter().map(|r| r.rank).collect();
    assert_eq!(ranks, vec![1, 2, 3]);

    // Out-of-range page numbers clamp cleanly to `1..=total_pages`.
    let past_end = svc
        .get_ranked_collection_page("books", false, &RankedCollectionFilter::default(), 99, 2)
        .await
        .unwrap();
    assert_eq!(past_end.page_num, 3);
    assert_eq!(past_end.total_pages, 3);
    assert_eq!(past_end.view.rows.len(), 1);
    assert_eq!(past_end.view.rows[0].rank, 5);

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

    for page_size in [2, 3, 4, 50] {
        let actual =
            svc.load_unified_queue_overview(page_size, WantQueueSort::Priority).await.unwrap();

        // Cross-path EpScoreCache parity: `load_unified_queue_overview` warmed the cache, so
        // `get_ranked_collection_page` must trigger zero additional EP solves.
        let solves_after_overview = cache.component_solve_count();
        let slug = actual.collection.slug.as_deref().unwrap_or(&actual.collection.id);
        let expected = svc
            .get_ranked_collection_page(
                slug,
                true,
                &RankedCollectionFilter::default(),
                1,
                page_size,
            )
            .await
            .unwrap();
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
        assert_eq!(cache.component_solve_count(), solves_after_overview);
    }

    // Re-running with warm cache must perform zero additional EP solves.
    let solves_before = cache.component_solve_count();
    let overview_cached =
        svc.load_unified_queue_overview(10, WantQueueSort::Priority).await.unwrap();
    assert!(!overview_cached.rows.is_empty());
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

    // 1. Default (`WantQueueSort::default()` -> AddedDesc): even with page_size=2,
    //    newly queued "Zulu Latest" (t4) and "Charlie New" (t3) are NEVER cut off!
    let default_top2 = svc.load_unified_queue_overview(2, WantQueueSort::default()).await.unwrap();
    assert_eq!(default_top2.collection.member_count, 4);
    let top2_titles: Vec<&str> = default_top2.rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(top2_titles, vec!["Zulu Latest", "Charlie New"]);
    assert_eq!(default_top2.rows[0].added_at, Some(t4));
    assert_eq!(default_top2.rows[1].added_at, Some(t3));

    // Full AddedDesc order
    let added_all = svc.load_unified_queue_overview(20, WantQueueSort::default()).await.unwrap();
    let added_titles: Vec<&str> = added_all.rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(added_titles, vec!["Zulu Latest", "Charlie New", "Bravo Mid", "Alpha Oldest"]);

    // 2. Priority: Bravo (>0), then zero-band (Charlie New, Zulu Latest), then Alpha (<0)
    let prio = svc.load_unified_queue_overview(20, WantQueueSort::Priority).await.unwrap();
    let prio_titles: Vec<&str> = prio.rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(prio_titles, vec!["Bravo Mid", "Charlie New", "Zulu Latest", "Alpha Oldest"]);

    // 3. PublishedDesc: 2025 -> 2024 -> 2020 -> NULL (Bravo Mid last)
    let pub_desc = svc.load_unified_queue_overview(20, WantQueueSort::PublishedDesc).await.unwrap();
    let pub_titles: Vec<&str> = pub_desc.rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(pub_titles, vec!["Charlie New", "Alpha Oldest", "Zulu Latest", "Bravo Mid"]);

    // 4. TitleAsc: Alpha -> Bravo -> Charlie -> Zulu
    let title_asc = svc.load_unified_queue_overview(20, WantQueueSort::TitleAsc).await.unwrap();
    let alpha_titles: Vec<&str> = title_asc.rows.iter().map(|r| r.entry.title.as_str()).collect();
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

    let expected_by_sort = [
        (WantQueueSort::AddedDesc, vec!["Echo", "Bravo", "Foxtrot", "Charlie", "Delta", "Alpha"]),
        (WantQueueSort::Priority, vec!["Charlie", "Bravo", "Delta", "Echo", "Foxtrot", "Alpha"]),
        (
            WantQueueSort::PublishedDesc,
            vec!["Foxtrot", "Charlie", "Alpha", "Echo", "Bravo", "Delta"],
        ),
        (WantQueueSort::TitleAsc, vec!["Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot"]),
    ];

    for (sort, full_expected) in &expected_by_sort {
        let full_view = svc.load_unified_queue_overview(20, *sort).await.unwrap();
        assert_eq!(full_view.collection.member_count, 6);
        let full_titles: Vec<&str> =
            full_view.rows.iter().map(|r| r.entry.title.as_str()).collect();
        assert_eq!(full_titles, *full_expected);

        for page_size in [2usize, 3usize] {
            let paged_view = svc.load_unified_queue_overview(page_size, *sort).await.unwrap();
            assert_eq!(
                paged_view.collection.member_count, 6,
                "total count must stay 6 for {sort:?} page={page_size}"
            );
            assert_eq!(paged_view.rows.len(), page_size);
            let paged_titles: Vec<&str> =
                paged_view.rows.iter().map(|r| r.entry.title.as_str()).collect();
            assert_eq!(
                paged_titles,
                full_expected[..page_size],
                "paginated prefix mismatch for {sort:?} page_size={page_size}"
            );
            let ranks: Vec<usize> = paged_view.rows.iter().map(|r| r.rank).collect();
            let expected_ranks: Vec<usize> = (1..=page_size).collect();
            assert_eq!(ranks, expected_ranks);
            for (got, exp) in paged_view.rows.iter().zip(full_view.rows.iter()) {
                assert_eq!(got.entry.id, exp.entry.id);
                assert_eq!(got.added_at, exp.added_at);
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
    assert_eq!(added.queue_title, "Queue");
    let removed = svc.toggle_entry_want_queue(&created.entry.id, None).await.unwrap();
    assert!(!removed.in_queue);
    assert_eq!(removed.queue_title, "Queue");
    let custom_added =
        svc.toggle_entry_want_queue(&created.entry.id, Some(WANT_TO_READ_SLUG)).await.unwrap();
    assert!(custom_added.in_queue);
    assert_eq!(custom_added.queue_title, "Queue");
    let custom_removed =
        svc.toggle_entry_want_queue(&created.entry.id, Some(WANT_TO_READ_SLUG)).await.unwrap();
    assert!(!custom_removed.in_queue);
    assert_eq!(custom_removed.queue_title, "Queue");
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
    assert_eq!(w2.rank_slug.as_deref(), Some("queue"));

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
        .get_ranked_collection_page("starred", false, &RankedCollectionFilter::default(), 1, 50)
        .await
        .unwrap();
    assert_eq!(cache1.component_solve_count(), 2);
    assert_eq!(page1.view.rows.len(), 4);

    // Simulating a server restart with a brand-new in-memory `EpScoreCache` must hydrate
    // both components from SQLite with ZERO EP solves and identical scores.
    let restarted_cache = EpScoreCache::new();
    let restarted_svc = CatalogService::with_cache(&db, &restarted_cache);
    let page2 = restarted_svc
        .get_ranked_collection_page("starred", false, &RankedCollectionFilter::default(), 1, 50)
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
        .get_ranked_collection_page("albums", false, &RankedCollectionFilter::default(), 1, 50)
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

    let (col, cluster_entries, _scores) = svc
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
    assert_eq!(col.member_count, session.collection.member_count);
    assert_eq!(col.comparison_count, session.collection.comparison_count);

    // 6. Once compared, the unstarted album joins the Engaged ranking pool with a real rank & tier.
    svc.append_comparison(None, &[vec![unstarted.id.clone()], vec![finished.id.clone()]], None)
        .await
        .unwrap();
    let after_rank = svc
        .get_ranked_collection_page("albums", false, &RankedCollectionFilter::default(), 1, 50)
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
        .get_ranked_collection_page("mixed-draw", false, &RankedCollectionFilter::default(), 1, 50)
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
        .get_ranked_collection_page("albums", false, &RankedCollectionFilter::default(), 1, 50)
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
        .get_ranked_collection_page("albums", false, &RankedCollectionFilter::default(), 1, 50)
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
        .get_ranked_collection_page("albums", false, &RankedCollectionFilter::default(), 1, 50)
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
    let title_asc = svc.load_unified_queue_overview(20, WantQueueSort::TitleAsc).await.unwrap();
    let want_titles: Vec<&str> = title_asc.rows.iter().map(|r| r.entry.title.as_str()).collect();
    assert_eq!(
        want_titles,
        ["An American Tail", "Beatles", "The Beatles", "A Clockwork Orange", "The"]
    );
    let title_asc_top2 = svc.load_unified_queue_overview(2, WantQueueSort::TitleAsc).await.unwrap();
    let want_top2: Vec<&str> = title_asc_top2.rows.iter().map(|r| r.entry.title.as_str()).collect();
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
                found_in: None,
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

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_prepare_rank_session_adaptive_focused_settlement_skip_and_keep_refining() {
    use crate::ranking::{
        FOCUSED_REFINE_EXTENSION_ROUNDS, FOCUSED_REFINE_MIN_EXTRA_ROUNDS, focused_safety_round_cap,
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut ranked_ids = Vec::new();
    for i in 0..20usize {
        let entry = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: format!("Movie {i:02}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo()
            .log_consumption(&entry.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        ranked_ids.push(entry.id);
    }
    // Seed overlapping k=5 windows + cross-links for a well-calibrated main component.
    for start in (0..ranked_ids.len().saturating_sub(1)).step_by(2) {
        let end = (start + 5).min(ranked_ids.len());
        if end - start >= 2 {
            let ord: Vec<Vec<String>> =
                ranked_ids[start..end].iter().map(|id| vec![id.clone()]).collect();
            svc.append_comparison(None, &ord, None).await.unwrap();
        }
    }
    for offset in [0usize, 1, 2, 3] {
        let ord: Vec<Vec<String>> =
            (0..5).map(|j| vec![ranked_ids[offset + j * 4].clone()]).collect();
        svc.append_comparison(None, &ord, None).await.unwrap();
    }

    // Add a new uncompared focus movie whose true rank sits near the middle (#10).
    let focus_entry = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Focus Film".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo()
        .log_consumption(&focus_entry.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();

    let baseline = svc.get_ranked_collection("movies", false).await.unwrap();
    let mut oracle_rank: HashMap<String, usize> = HashMap::new();
    let target_pos = 10usize;
    let mut idx = 0usize;
    for row in &baseline.rows {
        if row.entry.id == focus_entry.id {
            continue;
        }
        oracle_rank.insert(row.entry.id.clone(), if idx < target_pos { idx } else { idx + 1 });
        idx += 1;
    }
    oracle_rank.insert(focus_entry.id.clone(), target_pos);

    let safety_cap = focused_safety_round_cap(5);
    assert_eq!(safety_cap, 10);

    let mut round = 0usize;
    let mut covered_sets: Vec<HashSet<String>> = Vec::new();
    while round < safety_cap {
        let sess = svc
            .prepare_rank_session(
                &RankSessionRequest {
                    slug_or_id: "movies",
                    focus_id: Some(&focus_entry.id),
                    round,
                    effective_k: 5,
                    ..RankSessionRequest::default()
                },
                |s| s,
                |cand| covered_sets.iter().any(|prev| cand.iter().all(|id| prev.contains(id))),
            )
            .await
            .unwrap();
        if sess.cluster.entries.len() < 2 {
            break;
        }
        assert_eq!(sess.cluster.priority_ids[0], focus_entry.id);
        let mut dealt_ids: Vec<String> =
            sess.cluster.entries.iter().map(|e| e.id.clone()).collect();
        covered_sets.push(dealt_ids.iter().cloned().collect());
        dealt_ids.sort_by_key(|id| oracle_rank[id]);
        let ord: Vec<Vec<String>> = dealt_ids.into_iter().map(|id| vec![id]).collect();
        svc.append_comparison(None, &ord, None).await.unwrap();
        round += 1;
    }

    assert!(
        (2..safety_cap).contains(&round),
        "expected adaptive settlement before safety cap ({safety_cap}), settled at round {round}"
    );

    // 1. Focused Skip (`skip_count > 0`) MUST NOT settle prematurely even at the settled round,
    //    and should dodge opponents passed in `session_faced_tokens`.
    let last_opps: HashSet<String> = covered_sets
        .last()
        .unwrap()
        .iter()
        .filter(|id| id.as_str() != focus_entry.id.as_str())
        .cloned()
        .collect();
    let skip_sess = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "movies",
                focus_id: Some(&focus_entry.id),
                round,
                skip_count: 1,
                effective_k: 5,
                session_faced_tokens: Some(&last_opps),
                ..RankSessionRequest::default()
            },
            |s| s,
            |cand| covered_sets.iter().any(|prev| cand.iter().all(|id| prev.contains(id))),
        )
        .await
        .unwrap();
    assert!(
        skip_sess.cluster.entries.len() >= 2,
        "focused Skip must bypass auto-settlement and return an alternate cluster"
    );
    assert_eq!(skip_sess.cluster.priority_ids[0], focus_entry.id);
    assert!(
        skip_sess
            .cluster
            .entries
            .iter()
            .filter(|e| e.id != focus_entry.id)
            .all(|e| !last_opps.contains(&e.id)),
        "focused Skip should avoid previously skipped/faced opponents when alternatives exist"
    );

    // 2. Keep Refining (`min_rounds` + extended `max_rounds`) continues instead of re-settling.
    let refine_sess = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "movies",
                focus_id: Some(&focus_entry.id),
                round,
                min_rounds: round + FOCUSED_REFINE_MIN_EXTRA_ROUNDS,
                max_rounds: round + FOCUSED_REFINE_EXTENSION_ROUNDS,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |cand| covered_sets.iter().any(|prev| cand.iter().all(|id| prev.contains(id))),
        )
        .await
        .unwrap();
    assert!(
        refine_sess.cluster.entries.len() >= 2,
        "Keep Refining with min_rounds > round must return a fresh refinement cluster"
    );
    assert_eq!(refine_sess.cluster.priority_ids[0], focus_entry.id);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_prepare_rank_session_unfocused_cadence_recent_preference_and_island_stitching() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut calibrated_ids = Vec::new();
    for i in 0..12usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: format!("Calibrated Album {i:02}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let ts =
            UtcDateTime::from_ymd_hms(2025, 1, u32::try_from(i + 1).unwrap(), 12, 0, 0).unwrap();
        svc.repo()
            .log_consumption(&e.id, ConsumptionStatus::Consumed, None, Some(ts))
            .await
            .unwrap();
        calibrated_ids.push(e.id);
    }
    for start in (0..calibrated_ids.len().saturating_sub(1)).step_by(2) {
        let end = (start + 5).min(calibrated_ids.len());
        if end - start >= 2 {
            let ord: Vec<Vec<String>> =
                calibrated_ids[start..end].iter().map(|id| vec![id.clone()]).collect();
            svc.append_comparison(None, &ord, None).await.unwrap();
        }
    }

    // Add 32 uncompared albums: 24 older (2025) and 8 most recently consumed (2026), filling
    // `RECENT_UNCOMPARED_TOP_WINDOW = 8` (25% uniform baseline vs 85% biased selection rate).
    let mut uncompared_ids = HashSet::new();
    let mut recent_uncompared = HashSet::new();
    for i in 0..32usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: format!("Backlog Album {i:02}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let ts = if i >= 24 {
            recent_uncompared.insert(e.id.clone());
            UtcDateTime::from_ymd_hms(2026, 6, u32::try_from(i - 23).unwrap(), 12, 0, 0).unwrap()
        } else {
            UtcDateTime::from_ymd_hms(2025, 2, u32::try_from(i + 1).unwrap(), 12, 0, 0).unwrap()
        };
        svc.repo()
            .log_consumption(&e.id, ConsumptionStatus::Consumed, None, Some(ts))
            .await
            .unwrap();
        uncompared_ids.insert(e.id);
    }

    // Add a disconnected 2-album island (`isl_a > isl_b`).
    let mut island_ids = HashSet::new();
    let mut island_vec = Vec::new();
    for title in ["Island A", "Island B"] {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: title.to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo()
            .log_consumption(
                &e.id,
                ConsumptionStatus::Consumed,
                None,
                Some(UtcDateTime::from_ymd_hms(2025, 3, 1, 12, 0, 0).unwrap()),
            )
            .await
            .unwrap();
        island_ids.insert(e.id.clone());
        island_vec.push(e.id);
    }
    svc.append_comparison(None, &[vec![island_vec[0].clone()], vec![island_vec[1].clone()]], None)
        .await
        .unwrap();

    // 1. Round 0 (unfocused quality scope): stitches the disconnected island against main-component
    //    calibrated anchors (0 uncompared items).
    let stitch_sess = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "albums",
                round: 0,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(stitch_sess.cluster.entries.len(), 5);
    assert!(
        island_ids.contains(&stitch_sess.cluster.priority_ids[0]),
        "expected disconnected island item as seed, got {}",
        stitch_sess.cluster.priority_ids[0]
    );
    for opp in &stitch_sess.cluster.priority_ids[1..] {
        assert!(
            calibrated_ids.contains(opp),
            "expected island seed to stitch against main-component calibrated anchor, got {opp}"
        );
    }

    // Stitch the island into the main component so remaining rounds run on a unified graph.
    let stitch_ord: Vec<Vec<String>> =
        stitch_sess.cluster.entries.iter().map(|e| vec![e.id.clone()]).collect();
    svc.append_comparison(None, &stitch_ord, None).await.unwrap();

    // 2. Quality scope round 1 (`1 % 3 != 2`): pure calibrated refinement (0 uncompared items).
    let cal_sess = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "albums",
                round: 1,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert!((2..=5).contains(&cal_sess.cluster.entries.len()));
    assert!(
        cal_sess.cluster.entries.iter().all(|e| !uncompared_ids.contains(&e.id)),
        "quality calibrated round must contain 0 uncompared items"
    );

    // 3. Quality scope round 2 (`2 % 3 == 2`): backlog round with exactly 1 uncompared item
    //    anchored to 4 calibrated items, preferring recently consumed items.
    //    With 8 recent out of 32 uncompared albums, biased rate = 0.85 (expected 27.2/32) vs
    //    uniform baseline = 0.25 (expected 8.0/32); P(hits < 18 | p = 0.85) < 3e-5.
    let mut recent_hits = 0usize;
    for _ in 0..32 {
        let backlog_sess = svc
            .prepare_rank_session(
                &RankSessionRequest {
                    slug_or_id: "albums",
                    round: 2,
                    effective_k: 5,
                    ..RankSessionRequest::default()
                },
                |s| s,
                |_| false,
            )
            .await
            .unwrap();
        assert_eq!(backlog_sess.cluster.entries.len(), 5);
        let uncomp_in_cluster: Vec<&str> = backlog_sess
            .cluster
            .entries
            .iter()
            .filter(|e| uncompared_ids.contains(&e.id))
            .map(|e| e.id.as_str())
            .collect();
        assert_eq!(
            uncomp_in_cluster.len(),
            1,
            "backlog round must pair exactly 1 uncompared item with 4 calibrated anchors"
        );
        assert_eq!(backlog_sess.cluster.priority_ids[0], uncomp_in_cluster[0]);
        if recent_uncompared.contains(uncomp_in_cluster[0]) {
            recent_hits += 1;
        }
    }
    assert!(
        recent_hits >= 18,
        "expected recent consumed uncompared items to be preferred, got {recent_hits}/32"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_prepare_rank_session_sparse_library_compared_rank_and_tier() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    // Build a sparse library: 30 ranked books + 100 unranked books + 1 focus book.
    let mut ranked_ids = Vec::new();
    for i in 0..30usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Ranked Book {i:02}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ranked_ids.push(e.id);
    }
    for start in (0..ranked_ids.len().saturating_sub(1)).step_by(2) {
        let end = (start + 5).min(ranked_ids.len());
        if end - start >= 2 {
            let ord: Vec<Vec<String>> =
                ranked_ids[start..end].iter().map(|id| vec![id.clone()]).collect();
            svc.append_comparison(None, &ord, None).await.unwrap();
        }
    }

    for i in 0..100usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Unranked Book {i:03}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    }

    let focus = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Middle Unranked Focus".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&focus.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // Round 0 (uncompared focus): `focus_is_compared == false`, compared rank & tier are `None`,
    // while `focus_row.rank` still matches `get_ranked_collection`.
    let round0 = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "books",
                focus_id: Some(&focus.id),
                round: 0,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(round0.total_rows, 131);
    assert_eq!(round0.compared_rows, 30);
    assert!(!round0.focus_is_compared);
    assert_eq!(round0.focus_compared_rank, None);
    assert_eq!(round0.focus_compared_tier, None);
    let full_before = svc.get_ranked_collection("books", false).await.unwrap();
    let expected_r0 = full_before.rows.iter().find(|r| r.entry.id == focus.id).unwrap();
    assert_eq!(round0.focus_row.as_ref().unwrap().rank, expected_r0.rank);

    // Place focus below the median among the 30 ranked books (around #20 of 31 ranked),
    // which pushes its overall rank past all 100 unranked zero-mean books (> #115 of 131!).
    svc.append_comparison(
        None,
        &[
            vec![ranked_ids[15].clone()],
            vec![ranked_ids[18].clone()],
            vec![focus.id.clone()],
            vec![ranked_ids[22].clone()],
            vec![ranked_ids[26].clone()],
        ],
        None,
    )
    .await
    .unwrap();
    svc.append_comparison(
        None,
        &[
            vec![ranked_ids[17].clone()],
            vec![ranked_ids[19].clone()],
            vec![focus.id.clone()],
            vec![ranked_ids[20].clone()],
            vec![ranked_ids[23].clone()],
        ],
        None,
    )
    .await
    .unwrap();

    let after = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "books",
                focus_id: Some(&focus.id),
                round: 2,
                done: true,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(after.total_rows, 131);
    assert_eq!(after.compared_rows, 31);
    assert!(after.focus_is_compared);

    let full_after = svc.get_ranked_collection("books", false).await.unwrap();
    let expected_after = full_after.rows.iter().find(|r| r.entry.id == focus.id).unwrap();
    // Overall `focus_row.rank` stays > 100 (matches RankedCollectionView parity)...
    assert_eq!(after.focus_row.as_ref().unwrap().rank, expected_after.rank);
    assert!(
        expected_after.rank > 100,
        "below-median ranked book should sit below unranked 0-band in overall list, got #{}",
        expected_after.rank
    );
    // ...while `focus_compared_rank` reports strictly within the 31 ranked books (~#18..#24)
    // and `focus_compared_tier` reflects quantiles strictly over the 31 compared books!
    let comp_rank = after.focus_compared_rank.expect("compared rank");
    assert!(
        (16..=25).contains(&comp_rank),
        "expected focus_compared_rank near #20 of 31 ranked, got #{comp_rank}"
    );
    assert!(
        matches!(after.focus_compared_tier, Some('B' | 'C')),
        "expected compared-only tier B or C instead of collapsed D, got {:?}",
        after.focus_compared_tier
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_load_recent_consumed_entry_ids_for_collection_resists_song_scrobble_drowning() {
    use jiff::SignedDuration;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let repo = db.catalog();
    let base = UtcDateTime::from_ymd_hms(2026, 1, 1, 0, 0, 0).unwrap();

    let mut album_ids = Vec::new();
    let mut book_ids = Vec::new();
    let manual = repo
        .create_manual_collection(
            "Curated Mix",
            Some("curated-mix"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();

    for i in 0..3i64 {
        let album = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: format!("Recent Album {i}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(
            &album.id,
            ConsumptionStatus::Consumed,
            None,
            Some(base + SignedDuration::from_hours(i)),
        )
        .await
        .unwrap();
        album_ids.push(album.id);

        let book = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Recent Book {i}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(
            &book.id,
            ConsumptionStatus::Consumed,
            None,
            Some(base + SignedDuration::from_hours(10 + i)),
        )
        .await
        .unwrap();
        repo.add_collection_entry(&manual.id, &book.id, None).await.unwrap();
        book_ids.push(book.id);
    }

    // Log 200 NEWER song plays after all albums/books (simulating high-volume scrobbling).
    let mut song_ids = Vec::new();
    for i in 0..200i64 {
        let song = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: format!("Scrobble Track {}", i % 10),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(
            &song.id,
            ConsumptionStatus::Consumed,
            None,
            Some(base + SignedDuration::from_hours(100) + SignedDuration::from_mins(i)),
        )
        .await
        .unwrap();
        if !song_ids.contains(&song.id) {
            song_ids.push(song.id);
        }
    }

    // 1. Dynamic single non-song kind (`albums`) still returns all 3 albums newest-first.
    let albums_recent = repo
        .load_recent_consumed_entry_ids_for_collection("albums", Some(r#"{"kind":"album"}"#), 64)
        .await
        .unwrap();
    assert_eq!(
        albums_recent,
        vec![album_ids[2].clone(), album_ids[1].clone(), album_ids[0].clone()]
    );

    // 2. Dynamic single non-song kind (`books`) still returns all 3 books newest-first.
    let books_recent = repo
        .load_recent_consumed_entry_ids_for_collection("books", Some(r#"{"kind":"book"}"#), 64)
        .await
        .unwrap();
    assert_eq!(books_recent, vec![book_ids[2].clone(), book_ids[1].clone(), book_ids[0].clone()]);

    // 3. Manual collection returns its 3 books newest-first despite 200 newer song scrobbles.
    let manual_recent =
        repo.load_recent_consumed_entry_ids_for_collection(&manual.id, None, 64).await.unwrap();
    assert_eq!(manual_recent, vec![book_ids[2].clone(), book_ids[1].clone(), book_ids[0].clone()]);

    // 4. Dynamic `songs` collection scans bounded window and deduplicates up to limit.
    let songs_recent = repo
        .load_recent_consumed_entry_ids_for_collection("songs", Some(r#"{"kind":"song"}"#), 64)
        .await
        .unwrap();
    assert_eq!(songs_recent.len(), 10);
    assert!(songs_recent.iter().all(|id| song_ids.contains(id)));
}

#[tokio::test]
async fn test_prepare_rank_session_unfocused_four_and_five_compared_plus_backlog_never_stalls() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut ids = Vec::new();
    for i in 0..55usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: format!("Backlog Movie {i:02}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ids.push(e.id);
    }

    // Seed 4 compared items (`compared.len() == 4 < k = 5`) + 51 uncompared items.
    svc.append_comparison(
        None,
        &ids[0..4].iter().map(|id| vec![id.clone()]).collect::<Vec<_>>(),
        None,
    )
    .await
    .unwrap();
    let mut covered_sets: Vec<HashSet<String>> = vec![ids[0..4].iter().cloned().collect()];

    // Consecutive unfocused rounds across compared.len() == 4, 5, 6 must NEVER settle prematurely!
    for round in 0..4usize {
        let sess = svc
            .prepare_rank_session(
                &RankSessionRequest {
                    slug_or_id: "movies",
                    round,
                    effective_k: 5,
                    ..RankSessionRequest::default()
                },
                |s| s,
                |cand| covered_sets.iter().any(|prev| cand.iter().all(|id| prev.contains(id))),
            )
            .await
            .unwrap();
        if round <= 2 {
            // Rounds 0 (compared=4 < cap), 1 (compared=5 == cap), and 2 (backlog cadence) must
            // bring in an uncompared item anchored to 4 calibrated items (full 5-item cluster).
            assert_eq!(
                sess.cluster.entries.len(),
                5,
                "round {round} with compared={} and 50+ backlog must deal a full 5-item cluster",
                sess.compared_rows
            );
        } else {
            // Round 3 (compared=7 > cap, calibrated refinement) stays active without stalling.
            assert!(
                (2..=5).contains(&sess.cluster.entries.len()),
                "round {round} with compared={} must stay active (2..=5), got {}",
                sess.compared_rows,
                sess.cluster.entries.len()
            );
        }
        let ord: Vec<Vec<String>> =
            sess.cluster.entries.iter().map(|e| vec![e.id.clone()]).collect();
        covered_sets.push(sess.cluster.entries.iter().map(|e| e.id.clone()).collect());
        svc.append_comparison(None, &ord, None).await.unwrap();
    }
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_prepare_rank_session_small_list_skip_partial_swap_keep_refining_random_and_merge() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    // 1. 5-item list at k=5: Skip must NOT settle and must return `skip_notice`.
    let col5 = svc
        .repo()
        .create_manual_collection("Five List", Some("five-list"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let mut ids5 = Vec::new();
    for i in 0..5usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Five Book {i}"),
                parent_collection_id: Some(col5.id.clone()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ids5.push(e.id);
    }
    svc.append_comparison(None, &ids5.iter().map(|id| vec![id.clone()]).collect::<Vec<_>>(), None)
        .await
        .unwrap();
    let all5_set: HashSet<String> = ids5.iter().cloned().collect();

    // Unfocused skip on 5-item list at k=5
    let skip5_unfocused = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "five-list",
                skip_count: 1,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |cand| cand.iter().all(|id| all5_set.contains(id)),
        )
        .await
        .unwrap();
    assert_eq!(skip5_unfocused.cluster.entries.len(), 5, "5-item skip must not settle");
    assert_eq!(
        skip5_unfocused.skip_notice.as_deref(),
        Some("All items are shown — lower Compare size to swap items")
    );

    // Focused skip on 5-item list at k=5
    let opps5: HashSet<String> = ids5[1..].iter().cloned().collect();
    let skip5_focused = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "five-list",
                focus_id: Some(&ids5[0]),
                round: 2,
                skip_count: 1,
                effective_k: 5,
                session_faced_tokens: Some(&opps5),
                ..RankSessionRequest::default()
            },
            |s| s,
            |cand| cand.iter().all(|id| all5_set.contains(id)),
        )
        .await
        .unwrap();
    assert_eq!(skip5_focused.cluster.entries.len(), 5, "focused 5-item skip must not settle");
    assert_eq!(
        skip5_focused.skip_notice.as_deref(),
        Some("All items are shown — lower Compare size to swap items")
    );

    // Keep Refining on 5-item list at k=5 (both with cleared covered AND with covered 5-item set)
    for covered_all in [false, true] {
        let refine5 = svc
            .prepare_rank_session(
                &RankSessionRequest {
                    slug_or_id: "five-list",
                    focus_id: Some(&ids5[0]),
                    round: 2,
                    min_rounds: 4,
                    max_rounds: 7,
                    effective_k: 5,
                    ..RankSessionRequest::default()
                },
                |s| s,
                |cand| covered_all && cand.iter().all(|id| all5_set.contains(id)),
            )
            .await
            .unwrap();
        assert!(
            (2..=5).contains(&refine5.cluster.entries.len()),
            "Keep Refining on 5-item list (covered_all={covered_all}) must stay active (2..=5), got {}",
            refine5.cluster.entries.len()
        );
        assert_eq!(
            refine5.cluster.priority_ids.first().map(String::as_str),
            Some(ids5[0].as_str())
        );
        assert_eq!(refine5.skip_notice, None);
    }

    // 2. `?focus=<invalid>&random=1` ignores invalid focus and returns a valid random cluster.
    let random_with_bad_focus = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "five-list",
                focus_id: Some("definitely-missing-id"),
                random: true,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert!(!random_with_bad_focus.focus_missing);
    assert!(random_with_bad_focus.focus_row.is_none());
    assert!(
        (2..=5).contains(&random_with_bad_focus.cluster.entries.len()),
        "expected valid random cluster of 2..=5 cards on 5-item list, got {}",
        random_with_bad_focus.cluster.entries.len()
    );

    // 3. 6-item list at k=5: partial-swap Skip keeps 5 cards instead of shrinking to 2!
    let sixth = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Sixth Book".to_owned(),
            parent_collection_id: Some(col5.id.clone()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().log_consumption(&sixth.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // Focused partial-swap skip on 6-item list at k=5
    let skip6_focused = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "five-list",
                focus_id: Some(&ids5[0]),
                round: 1,
                skip_count: 1,
                effective_k: 5,
                session_faced_tokens: Some(&opps5),
                ..RankSessionRequest::default()
            },
            |s| s,
            |cand| cand.iter().all(|id| all5_set.contains(id)),
        )
        .await
        .unwrap();
    assert_eq!(
        skip6_focused.cluster.entries.len(),
        5,
        "6-item focused Skip at k=5 must partial-swap to a full 5-item cluster instead of shrinking to 2"
    );
    assert_eq!(skip6_focused.skip_notice, None);
    assert!(skip6_focused.cluster.entries.iter().any(|e| e.id == ids5[0]));
    assert!(skip6_focused.cluster.entries.iter().any(|e| e.id == sixth.id));

    // Unfocused partial-swap skip on 6-item list at k=5
    let skip6_unfocused = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "five-list",
                skip_count: 1,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |cand| cand.iter().all(|id| all5_set.contains(id)),
        )
        .await
        .unwrap();
    assert_eq!(
        skip6_unfocused.cluster.entries.len(),
        5,
        "6-item unfocused Skip at k=5 must keep 5 cards"
    );
    assert_eq!(skip6_unfocused.skip_notice, None);
    assert!(skip6_unfocused.cluster.entries.iter().any(|e| e.id == sixth.id));

    // 4. Merged `focus_id` canonicalizes cleanly to the surviving entry!
    let dup = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Duplicate Five Book 0".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.repo().merge_entries(&dup.id, &ids5[0]).await.unwrap();

    let merged_focus = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "five-list",
                focus_id: Some(&dup.id),
                round: 0,
                effective_k: 5,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert!(!merged_focus.focus_missing);
    assert_eq!(merged_focus.focus_row.as_ref().unwrap().entry.id, ids5[0]);
    assert_eq!(
        merged_focus.cluster.priority_ids.first().map(String::as_str),
        Some(ids5[0].as_str())
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_load_recent_consumed_multi_kind_non_song_and_query_plans() {
    use jiff::SignedDuration;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let repo = db.catalog();
    let base = UtcDateTime::from_ymd_hms(2026, 2, 1, 0, 0, 0).unwrap();

    let manual = repo
        .create_manual_collection("Plan Mix", Some("plan-mix"), CollectionRole::List, None, None)
        .await
        .unwrap();

    let mut book_ids = Vec::new();
    let mut movie_ids = Vec::new();
    for i in 0..2i64 {
        let book = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Multi Book {i}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(
            &book.id,
            ConsumptionStatus::Consumed,
            None,
            Some(base + SignedDuration::from_hours(i * 2)),
        )
        .await
        .unwrap();
        repo.add_collection_entry(&manual.id, &book.id, None).await.unwrap();
        book_ids.push(book.id);

        let movie = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: format!("Multi Movie {i}"),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(
            &movie.id,
            ConsumptionStatus::Consumed,
            None,
            Some(base + SignedDuration::from_hours(i * 2 + 1)),
        )
        .await
        .unwrap();
        movie_ids.push(movie.id);
    }

    // Add 200 newer song scrobbles after all books & movies.
    for i in 0..200i64 {
        let song = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: format!("Heavy Scrobble {}", i % 20),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(
            &song.id,
            ConsumptionStatus::Consumed,
            None,
            Some(base + SignedDuration::from_hours(100) + SignedDuration::from_mins(i)),
        )
        .await
        .unwrap();
    }

    // Multi-kind non-song dynamic rule (`kinds: ["book", "movie"]`) must NOT be drowned out by
    // 200 newer song scrobbles and must return all 4 items newest-first.
    let expected_newest_first =
        vec![movie_ids[1].clone(), book_ids[1].clone(), movie_ids[0].clone(), book_ids[0].clone()];
    let multi_recent = repo
        .load_recent_consumed_entry_ids_for_collection(
            "books-and-movies",
            Some(r#"{"kinds":["book","movie"]}"#),
            64,
        )
        .await
        .unwrap();
    assert_eq!(multi_recent, expected_newest_first);

    // Combining `kind` + `kinds` deduplicates and also stays on the non-song branch.
    let combined_recent = repo
        .load_recent_consumed_entry_ids_for_collection(
            "books-and-movies-combined",
            Some(r#"{"kind":"book","kinds":["movie","book"]}"#),
            64,
        )
        .await
        .unwrap();
    assert_eq!(combined_recent, expected_newest_first);

    let assert_non_song_plan = |plan: &[String], phase: &str| {
        let joined = plan.join("\n");
        assert!(
            plan.first().is_some_and(|line| {
                line.contains("SEARCH e USING") && line.contains("idx_entries_kind_lower_title_id")
            }),
            "expected multi-kind non-song query ({phase}) to drive from entries (e) via idx_entries_kind_lower_title_id, got:\n{joined}"
        );
        assert!(
            joined.contains("idx_consumption_log_entry_ts_iso"),
            "expected multi-kind non-song query ({phase}) to probe idx_consumption_log_entry_ts_iso, got:\n{joined}"
        );
    };

    // Verify multi-kind non-song plan BEFORE ANALYZE.
    let pre_analyze_non_song_plan = repo
        .explain_recent_consumed_plan_for_collection(
            "books-and-movies",
            Some(r#"{"kinds":["book","movie"]}"#),
            64,
        )
        .await
        .unwrap();
    assert_non_song_plan(&pre_analyze_non_song_plan, "before ANALYZE");

    // Run ANALYZE so SQLite has real table stats before checking EXPLAIN QUERY PLAN.
    sqlx::query("ANALYZE").execute(db.pool()).await.unwrap();

    // Verify `load_bounded_recent_consumed_ids` ALWAYS walks `idx_consumption_log_ts_iso`
    // with ZERO `USE TEMP B-TREE` across song, mixed-with-song, and unfiltered dynamic rules.
    for rule in [r#"{"kind":"song"}"#, r#"{"kinds":["song","book"]}"#, r"{}"] {
        let plan = repo
            .explain_recent_consumed_plan_for_collection("bounded", Some(rule), 64)
            .await
            .unwrap();
        let joined = plan.join("\n");
        assert!(
            joined.contains("idx_consumption_log_ts_iso"),
            "expected bounded recent query for rule {rule} to scan idx_consumption_log_ts_iso, got:\n{joined}"
        );
        assert!(
            !joined.to_ascii_uppercase().contains("USE TEMP B-TREE"),
            "expected bounded recent query for rule {rule} to avoid temp B-tree sort, got:\n{joined}"
        );
    }

    // Verify manual collection drives from `collection_entries` (`ce`) via CROSS JOIN.
    let manual_plan =
        repo.explain_recent_consumed_plan_for_collection(&manual.id, None, 64).await.unwrap();
    let manual_joined = manual_plan.join("\n");
    assert!(
        manual_plan
            .first()
            .is_some_and(|line| line.contains("SEARCH ce USING PRIMARY KEY (collection_id=?)")),
        "expected manual recent query to drive from collection_entries (ce), got:\n{manual_joined}"
    );
    assert!(
        manual_joined.contains("idx_consumption_log_entry_ts_iso"),
        "expected manual recent query to probe idx_consumption_log_entry_ts_iso, got:\n{manual_joined}"
    );

    // Verify multi-kind non-song drives from `entries` (`e`) -> `consumption_log` (`cl`) AFTER ANALYZE.
    let non_song_plan = repo
        .explain_recent_consumed_plan_for_collection(
            "books-and-movies",
            Some(r#"{"kinds":["book","movie"]}"#),
            64,
        )
        .await
        .unwrap();
    assert_non_song_plan(&non_song_plan, "after ANALYZE");

    // Seed a larger skewed song table (400 distinct songs) and re-run ANALYZE to confirm
    // `GROUP BY +e.id` stays deterministic and never regresses to a full `entries` PK scan.
    for i in 0..400i64 {
        repo.upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: format!("Catalog Skew Song {i:04}"),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    }
    sqlx::query("ANALYZE").execute(db.pool()).await.unwrap();

    let skewed_non_song_plan = repo
        .explain_recent_consumed_plan_for_collection(
            "books-and-movies",
            Some(r#"{"kinds":["book","movie"]}"#),
            64,
        )
        .await
        .unwrap();
    assert_non_song_plan(&skewed_non_song_plan, "after large song skew + ANALYZE");
    let skewed_recent = repo
        .load_recent_consumed_entry_ids_for_collection(
            "books-and-movies",
            Some(r#"{"kinds":["book","movie"]}"#),
            64,
        )
        .await
        .unwrap();
    assert_eq!(skewed_recent, expected_newest_first);
}

#[tokio::test]
async fn test_prepare_rank_session_keep_comparing_random_breaks_well_calibrated_settlement() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let col = svc
        .repo()
        .create_manual_collection(
            "Settled Books",
            Some("settled-books"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let mut ids = Vec::new();
    for i in 0..4usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Calibrated Book {i}"),
                parent_collection_id: Some(col.id.clone()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        ids.push(e.id);
    }

    // Submit repeated consistent strict orderings so every pair separates well past
    // `MIN_CONFUSABILITY` (0.15) and unfocused ranking naturally settles.
    let strict_ordering: Vec<Vec<String>> = ids.iter().map(|id| vec![id.clone()]).collect();
    for _ in 0..6 {
        svc.append_comparison(None, &strict_ordering, None).await.unwrap();
    }

    let settled = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "settled-books",
                effective_k: 4,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert!(
        settled.cluster.entries.is_empty(),
        "expected well-calibrated unfocused collection to settle without random=1, got {} cards",
        settled.cluster.entries.len()
    );

    // Keep Comparing passes `random: true`, relaxing `min_confusability` to 0.0 and dealing a board.
    let keep_comparing = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "settled-books",
                random: true,
                effective_k: 4,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(
        keep_comparing.cluster.entries.len(),
        4,
        "Keep Comparing (random=true) must deal a valid cluster instead of bouncing back to settled"
    );
    assert_eq!(keep_comparing.skip_notice, None);
}

#[tokio::test]
async fn test_select_next_cluster_updates_counts_after_appending_missing_focus_ids() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let mut engaged_ids = Vec::new();
    for i in 0..2usize {
        let e = svc
            .repo()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: format!("Creator Album {i}"),
                creators: vec!["Shared Artist".to_owned()],
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        svc.repo().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        engaged_ids.push(e.id);
    }
    let unstarted_focus = svc
        .repo()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Unstarted Creator Album".to_owned(),
            creators: vec!["Shared Artist".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    svc.append_comparison(
        None,
        &[vec![engaged_ids[0].clone()], vec![engaged_ids[1].clone()]],
        None,
    )
    .await
    .unwrap();

    let session = svc
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "albums",
                focus_id: Some(&unstarted_focus.id),
                effective_k: 3,
                ..RankSessionRequest::default()
            },
            |s| s,
            |_| false,
        )
        .await
        .unwrap();
    assert_eq!(session.collection.member_count, 3);
    assert_eq!(session.collection.comparison_count, 1);

    let (plain_col, plain_cluster, _) = svc
        .select_next_cluster(
            "albums",
            false,
            &ClusterSelectFilter {
                focus_ids: vec![unstarted_focus.id.clone()],
                max_k: 3,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(plain_col.member_count, session.collection.member_count);
    assert_eq!(plain_col.comparison_count, session.collection.comparison_count);
    assert!(plain_cluster.iter().any(|e| e.id == unstarted_focus.id));

    let (creator_col, creator_cluster, _) = svc
        .select_next_cluster(
            "albums",
            false,
            &ClusterSelectFilter {
                focus_ids: vec![unstarted_focus.id.clone()],
                by_creator: Some("Shared Artist".to_owned()),
                max_k: 3,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(creator_col.member_count, session.collection.member_count);
    assert_eq!(creator_col.comparison_count, session.collection.comparison_count);
    assert!(creator_cluster.iter().any(|e| e.id == unstarted_focus.id));
}

#[tokio::test]
async fn test_non_ascii_uppercase_album_edition_deduplication_and_empty_stripped_guard() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let repo = db.catalog();

    // 1. `"Ágætis byrjun"` + `"Ágætis byrjun (20th Anniversary Edition)"` deduplicate to 1 album.
    let base_sigur = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Ágætis byrjun".to_owned(),
            creators: vec!["Sigur Rós".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let anniversary_sigur = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Ágætis byrjun (20th Anniversary Edition)".to_owned(),
            creators: vec!["Sigur Rós".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert_eq!(
        anniversary_sigur.id, base_sigur.id,
        "non-ASCII uppercase album edition must deduplicate onto existing album"
    );

    // 2. `"Über"` + `"ÜBER (Remastered)"` (differing non-ASCII uppercase) deduplicate to 1 album.
    let base_uber = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Über".to_owned(),
            creators: vec!["Kraftwerk".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let remastered_uber = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "ÜBER (Remastered)".to_owned(),
            creators: vec!["Kraftwerk".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert_eq!(
        remastered_uber.id, base_uber.id,
        "differing non-ASCII casing album edition must deduplicate onto existing album"
    );

    // 3. An edition-only title whose stripped base is empty must NOT match unrelated albums.
    let unrelated = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Real Album".to_owned(),
            creators: vec!["Kraftwerk".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let paren_only = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "(Deluxe Edition)".to_owned(),
            creators: vec!["Kraftwerk".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert_ne!(paren_only.id, unrelated.id);
    assert_ne!(paren_only.id, base_uber.id);
}

#[tokio::test]
async fn test_find_artist_ids_by_names_prefers_newer_non_ascii_uppercase_over_older_lowercase() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    // Seed an older lowercase non-ASCII artist and a newer uppercase non-ASCII duplicate.
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at)
         VALUES
           ('artist-piaf-old', 'artist', 'édith piaf', '2025-01-01T00:00:00+00:00', '2025-01-01T00:00:00+00:00'),
           ('artist-piaf-new', 'artist', 'ÉDITH PIAF', '2026-06-01T00:00:00+00:00', '2026-06-01T00:00:00+00:00')",
    )
    .execute(pool)
    .await
    .unwrap();

    for query_name in ["Édith Piaf", "édith piaf", "ÉDITH PIAF"] {
        let found = db.catalog().find_artist_ids_by_names(&[query_name.to_owned()]).await.unwrap();
        assert_eq!(
            found.get("édith piaf").map(String::as_str),
            Some("artist-piaf-new"),
            "newer uppercase non-ASCII artist must win over older lowercase duplicate for {query_name:?}"
        );
    }
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_load_tiers_for_entries_batched_matches_per_list_ranking_across_kinds_and_edge_cases()
{
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);
    let repo = svc.repo();

    // Movies: 2 compared, 1 uncompared consumed, 1 unengaged, 1 merged duplicate.
    let m1 = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let m2 = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Solaris".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let m_uncomp = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Mirror".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let m_unengaged = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Unwatched Film".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let m_merged = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Duplicate Stalker".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    repo.log_consumption(&m1.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&m2.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&m_uncomp.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&m_merged.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&m1.id)
        .bind(&m_merged.id)
        .execute(db.pool())
        .await
        .unwrap();
    svc.append_comparison(None, &[vec![m1.id.clone()], vec![m2.id.clone()]], None).await.unwrap();

    // Albums: 2 compared, 1 engaged ONLY via consumed child song, 1 abandoned with consumed song, 1 unengaged.
    let a1 = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kid A".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a2 = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Amnesiac".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_via_song = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "In Rainbows".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_abandoned = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Abandoned LP".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let a_unengaged = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Unplayed LP".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let track_engaged = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Weird Fishes".to_owned(),
            parent_collection_id: Some(a_via_song.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let track_abandoned = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "Abandoned Track".to_owned(),
            parent_collection_id: Some(a_abandoned.id.clone()),
            parent_position: Some(1.0),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    repo.log_consumption(&a1.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&a2.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&track_engaged.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&track_abandoned.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    repo.log_consumption(&a_abandoned.id, ConsumptionStatus::Abandoned, None, None).await.unwrap();
    svc.append_comparison(None, &[vec![a1.id.clone()], vec![a2.id.clone()]], None).await.unwrap();

    // Books: 2 compared, 1 started-only (engaged!), 1 abandoned (not engaged!).
    let b1 = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b2 = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Hyperion".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b_started = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book of the New Sun".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b_abandoned = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dropped Tome".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    repo.log_consumption(&b1.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&b2.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    repo.log_consumption(&b_started.id, ConsumptionStatus::Started, None, None).await.unwrap();
    repo.log_consumption(&b_abandoned.id, ConsumptionStatus::Abandoned, None, None).await.unwrap();
    svc.append_comparison(None, &[vec![b1.id.clone()], vec![b2.id.clone()]], None).await.unwrap();

    // Article: consumed, but 0 comparisons in `articles` -> must receive no tier.
    let art = repo
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Uncompared Essay".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    repo.log_consumption(&art.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    let all_entries = vec![
        m1.clone(),
        m2.clone(),
        m_uncomp.clone(),
        m_unengaged.clone(),
        m_merged.clone(),
        a1.clone(),
        a2.clone(),
        a_via_song.clone(),
        a_abandoned.clone(),
        a_unengaged.clone(),
        b1.clone(),
        b2.clone(),
        b_started.clone(),
        b_abandoned.clone(),
        art.clone(),
        track_engaged.clone(),
    ];

    // Helper computing ground-truth tiers by ranking each non-song default kind list via
    // `get_ranked_collection(slug, false)` independently.
    let compute_ground_truth = async |entries: &[CatalogEntry]| -> HashMap<String, char> {
        let mut expected = HashMap::new();
        for slug in ["movies", "albums", "books", "articles"] {
            let ranked = svc.get_ranked_collection(slug, false).await.unwrap();
            for row in ranked.rows {
                if let Some(t) = row.tier
                    && entries.iter().any(|e| e.id == row.entry.id && e.kind != EntryKind::Song)
                {
                    expected.insert(row.entry.id, t);
                }
            }
        }
        expected
    };

    // 1. Standard batched path across all 4 default kind lists in a single ReadTx.
    let batched_tiers = svc.load_tiers_for_entries(&all_entries).await;
    let ground_truth = compute_ground_truth(&all_entries).await;
    assert_eq!(
        batched_tiers, ground_truth,
        "batched load_tiers_for_entries must match per-list get_ranked_collection bit-for-bit"
    );
    assert!(batched_tiers.contains_key(&m1.id));
    assert!(batched_tiers.contains_key(&m_uncomp.id));
    assert!(!batched_tiers.contains_key(&m_unengaged.id));
    assert!(!batched_tiers.contains_key(&m_merged.id));
    assert!(batched_tiers.contains_key(&a_via_song.id), "album engaged via track gets tier");
    assert!(!batched_tiers.contains_key(&a_abandoned.id), "abandoned album excluded");
    assert!(!batched_tiers.contains_key(&a_unengaged.id));
    assert!(batched_tiers.contains_key(&b_started.id), "started book gets tier");
    assert!(!batched_tiers.contains_key(&b_abandoned.id));
    assert!(!batched_tiers.contains_key(&art.id));
    assert!(!batched_tiers.contains_key(&track_engaged.id), "songs never receive tiers");

    // 2. Customized default list rule fallback on the SAME ReadTx:
    //    Narrow `books` rule_json to `{"kind":"book","consumed":true}` so `books` takes the
    //    fallback path while `movies`/`albums`/`articles` stay on the batched standard path.
    sqlx::query(
        "UPDATE collection_specs SET rule_json = '{\"kind\":\"book\",\"consumed\":true}' WHERE slug = 'books'",
    )
    .execute(db.pool())
    .await
    .unwrap();
    let mixed_tiers = svc.load_tiers_for_entries(&all_entries).await;
    let mixed_truth = compute_ground_truth(&all_entries).await;
    assert_eq!(
        mixed_tiers, mixed_truth,
        "mixed standard + customized-rule fallback must match ground truth bit-for-bit"
    );
    assert!(
        !mixed_tiers.contains_key(&b_started.id),
        "consumed-only books rule excludes started book"
    );
    assert!(mixed_tiers.contains_key(&b1.id));
    assert!(mixed_tiers.contains_key(&a_via_song.id));
}

#[tokio::test]
async fn test_starred_ranking_guards_and_kind_filtered_ranking_service() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let m1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Solaris".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let m2 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let b1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();

    for e in [&m1, &m2, &b1] {
        db.catalog().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        db.catalog()
            .add_collection_entry(roche_core::identity::STARRED_COLLECTION_ID, &e.id, None)
            .await
            .unwrap();
        db.catalog()
            .add_collection_entry(roche_core::identity::WANT_TO_READ_COLLECTION_ID, &e.id, None)
            .await
            .unwrap();
    }

    // 1. Starred cannot be ranked via `can_rank_collection`, `select_next_cluster`, or `prepare_rank_session`.
    assert!(!svc.can_rank_collection("starred", false).await.unwrap());
    assert!(
        !svc.can_rank_collection(roche_core::identity::STARRED_COLLECTION_ID, false).await.unwrap()
    );
    assert!(svc.can_rank_collection("movies", false).await.unwrap());

    assert!(matches!(
        svc.select_next_cluster("starred", false, &ClusterSelectFilter::default()).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        svc.select_next_cluster(
            "starred",
            false,
            &ClusterSelectFilter { by_creator: Some("x".to_owned()), ..Default::default() }
        )
        .await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        svc.prepare_rank_session(
            &RankSessionRequest { slug_or_id: "starred", ..Default::default() },
            |id| id,
            |_| false,
        )
        .await,
        Err(AppError::BadRequest(_))
    ));

    // 2. `load_entry_ranked_appearances` omits Starred even when entry is starred, while keeping
    //    default kind list ("movies") and `get_ranked_collection` / `get_ranked_collection_page`
    //    keep working for `/lists/starred`.
    let detail = db.catalog().get_entry_detail(&m1.id).await.unwrap().unwrap();
    let appearances = svc.load_entry_ranked_appearances(&detail).await;
    assert!(appearances.iter().any(|a| a.slug == "movies"));
    assert!(
        !appearances.iter().any(|a| a.slug == "starred"),
        "Starred must be omitted from load_entry_ranked_appearances"
    );
    let starred_view = svc.get_ranked_collection("starred", false).await.unwrap();
    assert_eq!(starred_view.rows.len(), 3);
    let starred_page = svc
        .get_ranked_collection_page("starred", false, &RankedCollectionFilter::default(), 1, 50)
        .await
        .unwrap();
    assert_eq!(starred_page.full_total, 3);

    // 3. Kind-filtered Queue ranking via `select_next_cluster` and `get_ranked_collection_filtered`.
    let (_, movie_cluster, _) = svc
        .select_next_cluster(
            "queue",
            true,
            &ClusterSelectFilter { kind: Some(EntryKind::Movie), max_k: 5, ..Default::default() },
        )
        .await
        .unwrap();
    assert_eq!(movie_cluster.len(), 2);
    assert!(movie_cluster.iter().all(|e| e.kind == EntryKind::Movie));

    let filtered_show =
        svc.get_ranked_collection_filtered("queue", true, Some(EntryKind::Movie)).await.unwrap();
    assert_eq!(filtered_show.rows.len(), 2);
    assert!(filtered_show.rows.iter().all(|r| r.entry.kind == EntryKind::Movie));
}

#[tokio::test]
async fn test_mixed_kind_manual_list_cluster_and_can_rank_guards() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let m1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Dune".to_owned(),
            creators: vec!["Denis Villeneuve".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();
    let m2 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Arrival".to_owned(),
            creators: vec!["Denis Villeneuve".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();
    let b1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            creators: vec!["Denis Villeneuve".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();

    // 1. Mixed-kind manual list: `can_rank_collection` returns false, `select_next_cluster`
    //    rejects both unfiltered and `by_creator`-filtered paths unless `kind` is specified.
    let mixed = db
        .catalog()
        .create_manual_collection(
            "Mixed Canon",
            Some("mixed-canon"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    for e in [&m1, &m2, &b1] {
        db.catalog().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        db.catalog().add_collection_entry(&mixed.id, &e.id, None).await.unwrap();
    }

    assert!(!svc.can_rank_collection("mixed-canon", false).await.unwrap());
    assert_eq!(
        svc.rank_target_after_generator_finish("mixed-canon", &m1).await.unwrap().as_deref(),
        Some("movies"),
        "mixed-kind list must fall back to completed entry's default kind list"
    );
    assert!(matches!(
        svc.select_next_cluster("mixed-canon", false, &ClusterSelectFilter::default()).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        svc.select_next_cluster(
            "mixed-canon",
            false,
            &ClusterSelectFilter {
                by_creator: Some("Villeneuve".to_owned()),
                ..Default::default()
            }
        )
        .await,
        Err(AppError::BadRequest(_))
    ));
    let (_, filtered_cluster, _) = svc
        .select_next_cluster(
            "mixed-canon",
            false,
            &ClusterSelectFilter {
                kind: Some(EntryKind::Movie),
                by_creator: Some("Villeneuve".to_owned()),
                max_k: 4,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(filtered_cluster.len(), 2);
    assert!(filtered_cluster.iter().all(|e| e.kind == EntryKind::Movie));
}

#[tokio::test]
async fn test_prepare_rank_session_rejects_cross_kind_focus_on_engaged_mixed_list() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let m1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Dune".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let m2 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Arrival".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let unconsumed_book = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Unfinished Book".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();

    // Engaged mixed-kind list (generator enabled): only movies are engaged, so without focus
    // it is single-kind, but `?focus=<book_id>` MUST still be rejected by `prepare_rank_session`.
    let gen_mixed = db
        .catalog()
        .create_manual_collection("Gen Mixed", Some("gen-mixed"), CollectionRole::List, None, None)
        .await
        .unwrap();
    for e in [&m1, &m2] {
        db.catalog().log_consumption(&e.id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    }
    for eid in [&m1.id, &m2.id, &unconsumed_book.id] {
        db.catalog().add_collection_entry(&gen_mixed.id, eid, None).await.unwrap();
    }
    db.catalog().set_collection_generator_enabled(&gen_mixed.id, true).await.unwrap();
    assert!(matches!(
        svc.prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: "gen-mixed",
                focus_id: Some(&unconsumed_book.id),
                ..Default::default()
            },
            |id| id,
            |_| false,
        )
        .await,
        Err(AppError::BadRequest(_))
    ));
}

#[tokio::test]
async fn test_unwant_entry_kind_disambiguation_and_collection_reject() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = CatalogService::new(&db);

    let movie_dune = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Dune".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let book_dune = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let shelf = db
        .catalog()
        .create_manual_collection("Shelf", Some("shelf"), CollectionRole::List, None, None)
        .await
        .unwrap();

    // `unwant_entry` disambiguates Movie "Dune" from Book "Dune" in unified Queue, refuses
    // wrong-kind title removals, and still allows exact entry ID fallback for legacy callers.
    db.catalog()
        .add_collection_entry(
            roche_core::identity::WANT_TO_READ_COLLECTION_ID,
            &movie_dune.id,
            None,
        )
        .await
        .unwrap();
    db.catalog()
        .add_collection_entry(roche_core::identity::WANT_TO_READ_COLLECTION_ID, &book_dune.id, None)
        .await
        .unwrap();

    let removed_movie = db.catalog().unwant_entry("movies", "Dune").await.unwrap();
    assert_eq!(removed_movie.id, movie_dune.id);
    assert_eq!(removed_movie.kind, EntryKind::Movie);

    // Only Book "Dune" remains; calling `unwant_entry("movies", "Dune")` must return NotFound
    // instead of silently removing the Book.
    assert!(matches!(
        db.catalog().unwant_entry("movies", "Dune").await,
        Err(crate::db::DbError::NotFound(_))
    ));

    // Exact entry ID fallback preserves legacy `DELETE /want/want:videos/{uuid}` compatibility.
    let removed_by_id = db.catalog().unwant_entry("want:videos", &book_dune.id).await.unwrap();
    assert_eq!(removed_by_id.id, book_dune.id);

    // `EntryKind::Collection` is consistently rejected by `toggle_entry_want_queue` and
    // `want_resolved_or_upsert` even with an explicit queue target.
    assert!(matches!(
        svc.toggle_entry_want_queue(&shelf.id, Some("queue")).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        db.catalog()
            .want_resolved_or_upsert(
                &UpsertEntryInput {
                    id: Some(shelf.id.clone()),
                    kind: Some(EntryKind::Collection),
                    title: shelf.title.clone(),
                    ..Default::default()
                },
                None,
                Some("queue"),
                false,
            )
            .await,
        Err(crate::db::DbError::InvalidInput(_))
    ));
}
