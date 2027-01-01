#![expect(clippy::unwrap_used)]

use std::net::IpAddr;

use serde::Deserialize;
use url::Url;

use crate::{
    UtcDateTime,
    boards::{merge_discussions_json_arrays, parse_hn_item_json},
    classify::{classify_url, infer_feed_type},
    crdt::{
        BoardItemStateSnapshot, CollectionEntryMergeSnapshot, EditMergeAuthority,
        EntryBibliographicSnapshot, FeedTitleMergeInput, FeedTitleMergeOutcome,
        GeneratorMergeOutcome, GeneratorMergeSnapshot, MergedEntryFields, PollTelemetrySnapshot,
        ResolvedConsumptionLogId, merge_entry_metadata_json, resolve_edit_merge_authority,
        resolve_incoming_consumption_log_id, resolve_merged_board_item_state,
        resolve_merged_collection_entry, resolve_merged_entry_fields,
        resolve_merged_feed_source_title, resolve_merged_poll_telemetry,
        resolve_winning_generator_state,
    },
    dearrow::{
        DeArrowBranding, DeArrowPresentation, dearrow_thumbnail_url, format_dearrow_fallback_title,
        resolve_dearrow_presentation,
    },
    document_meta::{
        extract_arxiv_id_from_text, extract_doi_from_text, extract_metadata_from_plain_text,
        is_placeholder_entry_title, normalize_isbn,
    },
    domain::{ContentType, EntryKind, FeedType},
    external_links::external_identifier_url_for_kind,
    feeds::parse_feed_xml,
    found_in::{
        FoundInSource, extract_found_in_from_metadata_json, is_self_reference,
        merge_found_in_json_arrays,
    },
    hrw::{FeedPollState, NetworkTier, PeerNode, should_peer_poll_feed},
    identity::{
        board_natural_key, canonicalize_and_digest_memberships, deterministic_board_id,
        deterministic_item_id,
    },
    math::strip_inline_math_delimiters,
    media_urls::{
        canonical_arxiv_abstract_url, extract_youtube_video_id, is_arxiv_host, is_youtube_feed_url,
        youtube_thumbnail_url,
    },
    ranking::RankBoard,
    url_guard::{
        is_global_ip, is_syncable_item_url, is_syncable_public_url, is_syncable_tombstone,
        parse_public_url,
    },
};

#[derive(Deserialize)]
struct UrlClassificationVector {
    url: String,
    expected_content_type: String,
    expected_reader_class: String,
    expected_feed_type: String,
    expected_is_youtube_feed: bool,
    expected_youtube_video_id: Option<String>,
    expected_is_arxiv: bool,
}

#[derive(Deserialize)]
struct IpValidationVector {
    ip: String,
    expected_allowed: bool,
}

#[derive(Deserialize)]
struct UrlValidationVector {
    url: String,
    expected_allowed: bool,
}

#[derive(Deserialize)]
struct SsrfValidationSuite {
    ips: Vec<IpValidationVector>,
    urls: Vec<UrlValidationVector>,
}

#[derive(Deserialize)]
struct ExternalIdentifierUrlVector {
    scheme: String,
    value: String,
    kind: Option<EntryKind>,
    expected_url: Option<String>,
}

#[derive(Deserialize)]
struct RankBoardOpFixture {
    op: String,
    entry_id: Option<String>,
    target_slot: Option<usize>,
}

#[derive(Deserialize)]
struct RankBoardScenarioVector {
    name: String,
    initial_items: Vec<String>,
    ops: Vec<RankBoardOpFixture>,
    expected_ordering: Vec<Vec<String>>,
    expected_display_ranks: Vec<usize>,
    expected_tied_with_above: Vec<bool>,
}

#[derive(Deserialize)]
struct PollDecisionPeerFixture {
    peer_id: String,
    network_tier: NetworkTier,
    weight: f64,
    #[serde(default)]
    weight_special: Option<String>,
    last_seen_epoch_secs: i64,
}

#[derive(Deserialize)]
struct PollDecisionFeedFixture {
    url: String,
    poll_interval_mins: i64,
    is_active: bool,
    last_polled_epoch_secs: Option<i64>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
}

#[derive(Deserialize)]
struct PollDecisionVector {
    name: String,
    local_peer_id: String,
    now_epoch_secs: i64,
    peers: Vec<PollDecisionPeerFixture>,
    feed: PollDecisionFeedFixture,
    expected_should_poll: bool,
}

#[derive(Deserialize)]
struct FeedXmlExpectedItemFixture {
    title: String,
    url: String,
    audio_url: Option<String>,
    duration_secs: Option<i64>,
    thumbnail_url: Option<String>,
    author: Option<String>,
    authors: Vec<String>,
    published_at: Option<String>,
    description_contains: Option<String>,
    expected_item_id: String,
}

#[derive(Deserialize)]
struct FeedXmlFixtureVector {
    name: String,
    feed_url: String,
    feed_type: String,
    xml: String,
    expected_feed_title: String,
    expected_items: Vec<FeedXmlExpectedItemFixture>,
}

#[derive(Deserialize)]
struct BoardIdVector {
    adapter_type: String,
    source_key: String,
    expected_natural_key: String,
    expected_board_id: String,
}

#[derive(Deserialize)]
struct PlaceholderTitleVector {
    title: String,
    url: Option<String>,
    expected: bool,
}

#[derive(Deserialize)]
struct BoardItemStateFixture {
    seen_at: Option<String>,
    dismissed_at: Option<String>,
    last_seen_in_snapshot_at: String,
    updated_at: String,
    hlc: String,
}

#[derive(Deserialize)]
struct BoardItemStateScenarioVector {
    name: String,
    now: String,
    existing: BoardItemStateFixture,
    incoming: BoardItemStateFixture,
    expected: BoardItemStateFixture,
}

#[derive(Deserialize)]
struct InlineMathVector {
    input: String,
    expected: String,
}

#[derive(Deserialize)]
struct TextIdentifierVector {
    text: String,
    expected: Option<String>,
}

#[derive(Deserialize)]
struct IsbnVector {
    raw: String,
    expected: Option<String>,
}

#[derive(Deserialize)]
struct DocumentIdentifiersSuite {
    dois: Vec<TextIdentifierVector>,
    arxiv_from_text: Vec<TextIdentifierVector>,
    isbn_normalizations: Vec<IsbnVector>,
}

#[derive(Deserialize)]
struct PlainTextAuthorsVector {
    name: String,
    text: String,
    expected_authors: Vec<String>,
}

#[derive(Deserialize)]
struct DocumentHeuristicsSuite {
    plain_text_authors: Vec<PlainTextAuthorsVector>,
}

#[derive(Deserialize)]
struct ExpectedHnItemFixture {
    external_id: String,
    title: String,
    url: String,
    discussion_url: String,
    author: Option<String>,
    domain: Option<String>,
    score: Option<i64>,
    comment_count: Option<i64>,
    published_at: Option<String>,
}

#[derive(Deserialize)]
struct HackerNewsItemVector {
    name: String,
    raw_json: String,
    expected: Option<ExpectedHnItemFixture>,
}

#[derive(Deserialize)]
struct ArxivCanonicalUrlVector {
    input: String,
    expected: Option<String>,
}

#[derive(Deserialize)]
struct ExpectedDiscussionItemFixture {
    source: String,
    url: String,
    external_id: Option<String>,
    label: Option<String>,
}

#[derive(Deserialize)]
struct DiscussionMergeVector {
    name: String,
    existing: Vec<serde_json::Value>,
    incoming: Vec<serde_json::Value>,
    expected_items: Vec<ExpectedDiscussionItemFixture>,
}

#[derive(Deserialize)]
struct BoardAdaptersSuite {
    hacker_news_items: Vec<HackerNewsItemVector>,
    arxiv_canonical_urls: Vec<ArxivCanonicalUrlVector>,
    discussion_merges: Vec<DiscussionMergeVector>,
}

#[derive(Deserialize)]
struct EntryBibliographicFixture {
    kind: EntryKind,
    title: String,
    creators: Vec<String>,
    url: Option<String>,
    published_at: Option<String>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    edited_hlc: Option<String>,
    hlc: String,
}

#[derive(Deserialize)]
struct ExpectedEntryBibliographicFixture {
    authority: String,
    kind: EntryKind,
    title: String,
    creators: Vec<String>,
    url: Option<String>,
    published_at: Option<String>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    edited_hlc: Option<String>,
    hlc: String,
    metadata_incoming_wins: bool,
    content_incoming_wins: bool,
}

#[derive(Deserialize)]
struct EntryBibliographicMergeVector {
    name: String,
    now: String,
    local_dirty: bool,
    existing: EntryBibliographicFixture,
    incoming: EntryBibliographicFixture,
    expected: ExpectedEntryBibliographicFixture,
}

#[derive(Deserialize)]
struct PollTelemetryFixture {
    last_polled_at: Option<String>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
}

#[derive(Deserialize)]
struct PollTelemetryMergeVector {
    name: String,
    now: String,
    config_wins: bool,
    url_changed: bool,
    unarchived: bool,
    existing: PollTelemetryFixture,
    incoming: PollTelemetryFixture,
    expected: PollTelemetryFixture,
}

#[derive(Deserialize)]
struct ExpectedFeedTitleOutcomeFixture {
    feed_title: Option<String>,
    title: String,
    needs_heal_hlc_bump: bool,
}

#[derive(Deserialize)]
struct FeedTitlePlaceholderMergeVector {
    name: String,
    existing_feed_title: Option<String>,
    existing_entry_title: Option<String>,
    existing_feed_url: String,
    incoming_feed_title: Option<String>,
    incoming_entry_title: Option<String>,
    incoming_feed_url: String,
    target_feed_url: String,
    config_wins: bool,
    url_changed: bool,
    deferred_url_collision: bool,
    expected: ExpectedFeedTitleOutcomeFixture,
}

#[derive(Deserialize)]
struct ExpectedConsumptionLogIdFixture {
    log_id: String,
    auto_log_id: String,
    is_auto_log: bool,
    tombstone_keys: Vec<String>,
}

#[derive(Deserialize)]
struct ConsumptionLogIdResolutionVector {
    name: String,
    raw_log_id: String,
    raw_entry_id: String,
    resolved_entry_id: String,
    ts_ms: i64,
    status: String,
    expected: ExpectedConsumptionLogIdFixture,
}

#[derive(Deserialize)]
struct GeneratorStateFixture {
    enabled: bool,
    current_entry_id: Option<String>,
    drawn_at: Option<String>,
    updated_at: String,
    hlc: String,
}

#[derive(Deserialize)]
struct ExpectedGeneratorOutcomeFixture {
    state: GeneratorStateFixture,
    incoming_won: bool,
    local_won_conflict: bool,
}

#[derive(Deserialize)]
struct GeneratorMergeVector {
    name: String,
    now: String,
    existing: Option<GeneratorStateFixture>,
    incoming: GeneratorStateFixture,
    expected: ExpectedGeneratorOutcomeFixture,
}

#[derive(Deserialize)]
struct CollectionEntryStateFixture {
    position: Option<f64>,
    #[serde(default)]
    position_special: Option<String>,
    added_at: String,
    hlc: String,
}

#[derive(Deserialize)]
struct ExpectedCollectionEntryOutcomeFixture {
    state: CollectionEntryStateFixture,
    changed: bool,
}

#[derive(Deserialize)]
struct CollectionEntryMergeVector {
    name: String,
    now: String,
    existing: Option<CollectionEntryStateFixture>,
    incoming: CollectionEntryStateFixture,
    expected: ExpectedCollectionEntryOutcomeFixture,
}

#[derive(Deserialize)]
struct GeneratorAndCollectionEntrySuite {
    generators: Vec<GeneratorMergeVector>,
    collection_entries: Vec<CollectionEntryMergeVector>,
}

#[derive(Deserialize)]
struct MembershipPairFixture {
    collection_id: String,
    entry_id: String,
}

#[derive(Deserialize)]
struct CollectionMembershipsDigestVector {
    name: String,
    pairs: Vec<MembershipPairFixture>,
    expected_digest: String,
}

#[derive(Deserialize)]
struct SyncUrlFilterVector {
    url: String,
    expected: bool,
}

#[derive(Deserialize)]
struct SyncTombstoneFilterVector {
    entity_type: String,
    natural_key: String,
    expected: bool,
}

#[derive(Deserialize)]
struct SyncUrlAndTombstoneFilteringSuite {
    item_urls: Vec<SyncUrlFilterVector>,
    public_urls: Vec<SyncUrlFilterVector>,
    tombstones: Vec<SyncTombstoneFilterVector>,
}

#[derive(Deserialize)]
struct DeArrowFallbackTitleVector {
    raw: String,
    expected: String,
}

#[derive(Deserialize)]
struct DeArrowThumbnailUrlVector {
    video_id: String,
    timestamp: Option<f64>,
    expected: Option<String>,
}

#[derive(Deserialize)]
struct DeArrowPresentationVector {
    name: String,
    video_id: String,
    original_title: String,
    original_thumbnail_url: Option<String>,
    branding_loaded: bool,
    branding: Option<DeArrowBranding>,
    show_original: bool,
    expected: DeArrowPresentation,
}

#[derive(Deserialize)]
struct FoundInMergeVector {
    name: String,
    existing: Vec<serde_json::Value>,
    incoming: Vec<serde_json::Value>,
    expected: Vec<FoundInSource>,
}

#[derive(Deserialize)]
struct FoundInSelfReferenceVector {
    name: String,
    source: FoundInSource,
    target_entry_id: Option<String>,
    target_url: Option<String>,
    expected: bool,
}

#[derive(Deserialize)]
struct FoundInProvenanceSuite {
    merges: Vec<FoundInMergeVector>,
    self_references: Vec<FoundInSelfReferenceVector>,
}

#[derive(Deserialize)]
struct CoreCrossStackVectors {
    url_classification: Vec<UrlClassificationVector>,
    ssrf_url_validation: SsrfValidationSuite,
    external_identifier_urls: Vec<ExternalIdentifierUrlVector>,
    rank_board_operations: Vec<RankBoardScenarioVector>,
    poll_decision_matrix: Vec<PollDecisionVector>,
    feed_xml_fixtures: Vec<FeedXmlFixtureVector>,
    board_ids: Vec<BoardIdVector>,
    placeholder_entry_titles: Vec<PlaceholderTitleVector>,
    board_item_states: Vec<BoardItemStateScenarioVector>,
    inline_math: Vec<InlineMathVector>,
    document_identifiers: DocumentIdentifiersSuite,
    document_heuristics: DocumentHeuristicsSuite,
    board_adapters: BoardAdaptersSuite,
    entry_bibliographic_merge: Vec<EntryBibliographicMergeVector>,
    poll_telemetry_merge: Vec<PollTelemetryMergeVector>,
    feed_title_placeholder_merge: Vec<FeedTitlePlaceholderMergeVector>,
    consumption_log_id_resolution: Vec<ConsumptionLogIdResolutionVector>,
    generator_and_collection_entry_merge: GeneratorAndCollectionEntrySuite,
    collection_memberships_digest: Vec<CollectionMembershipsDigestVector>,
    sync_url_and_tombstone_filtering: SyncUrlAndTombstoneFilteringSuite,
    dearrow_fallback_titles: Vec<DeArrowFallbackTitleVector>,
    dearrow_thumbnail_urls: Vec<DeArrowThumbnailUrlVector>,
    dearrow_presentations: Vec<DeArrowPresentationVector>,
    found_in_provenance: FoundInProvenanceSuite,
}

fn load_core_vectors() -> CoreCrossStackVectors {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../testdata/cross_stack_vectors.json");
    let raw = std::fs::read_to_string(&path).unwrap();
    serde_json::from_str(&raw).unwrap()
}

#[test]
fn test_cross_stack_url_classification() {
    let vectors = load_core_vectors();
    assert!(vectors.url_classification.len() >= 15);
    for case in &vectors.url_classification {
        let parsed = Url::parse(&case.url).unwrap();
        let ct = classify_url(&parsed);
        let ct_wire = serde_json::to_value(ct).unwrap();
        assert_eq!(
            ct_wire.as_str(),
            Some(case.expected_content_type.as_str()),
            "content_type mismatch for {}",
            case.url
        );
        let reader_class = match ct {
            ContentType::Paper | ContentType::Pdf => "pdf",
            ContentType::Epub => "epub",
            ContentType::Video => "video",
            ContentType::Audio => "audio",
            ContentType::Article => "article",
        };
        assert_eq!(reader_class, case.expected_reader_class, "reader_class for {}", case.url);
        let feed_wire = serde_json::to_value(infer_feed_type(&parsed)).unwrap();
        assert_eq!(
            feed_wire.as_str(),
            Some(case.expected_feed_type.as_str()),
            "feed_type mismatch for {}",
            case.url
        );
        assert_eq!(
            is_youtube_feed_url(&parsed),
            case.expected_is_youtube_feed,
            "is_youtube_feed mismatch for {}",
            case.url
        );
        assert_eq!(
            extract_youtube_video_id(&parsed),
            case.expected_youtube_video_id,
            "youtube_video_id mismatch for {}",
            case.url
        );
        assert_eq!(
            is_arxiv_host(parsed.host_str()),
            case.expected_is_arxiv,
            "is_arxiv mismatch for {}",
            case.url
        );
    }
}

#[test]
fn test_cross_stack_ssrf_url_validation() {
    let suite = load_core_vectors().ssrf_url_validation;
    assert!(suite.ips.len() >= 25);
    assert!(suite.urls.len() >= 20);
    for case in &suite.ips {
        let ip: IpAddr = case.ip.parse().unwrap();
        assert_eq!(
            is_global_ip(ip),
            case.expected_allowed,
            "is_global_ip mismatch for {}",
            case.ip
        );
    }
    for case in &suite.urls {
        assert_eq!(
            parse_public_url(&case.url).is_ok(),
            case.expected_allowed,
            "parse_public_url mismatch for {}",
            case.url
        );
    }
}

#[test]
fn test_cross_stack_external_identifier_urls() {
    let vectors = load_core_vectors().external_identifier_urls;
    assert!(vectors.len() >= 30);
    for case in &vectors {
        let actual = external_identifier_url_for_kind(&case.scheme, &case.value, case.kind);
        assert_eq!(
            actual, case.expected_url,
            "external_identifier_url mismatch for ({}, '{}', {:?})",
            case.scheme, case.value, case.kind
        );
    }
}

#[test]
fn test_cross_stack_rank_board_operations() {
    let vectors = load_core_vectors().rank_board_operations;
    assert!(vectors.len() >= 4);
    for case in &vectors {
        let mut board = RankBoard::new(case.initial_items.clone());
        for step in &case.ops {
            match step.op.as_str() {
                "move_up" => {
                    assert!(board.select_entry_id(step.entry_id.as_deref().unwrap()));
                    board.move_up();
                }
                "move_down" => {
                    assert!(board.select_entry_id(step.entry_id.as_deref().unwrap()));
                    board.move_down();
                }
                "toggle_tie_with_above" => {
                    assert!(board.select_entry_id(step.entry_id.as_deref().unwrap()));
                    board.toggle_tie_with_above();
                }
                "move_to_rank_slot" => {
                    assert!(board.select_entry_id(step.entry_id.as_deref().unwrap()));
                    board.move_to_rank_slot(step.target_slot.unwrap());
                }
                "toggle_tie_all" => board.toggle_tie_all(),
                other => panic!("unknown RankBoard op: {other}"),
            }
        }
        assert_eq!(board.to_ordering(), case.expected_ordering, "ordering for {}", case.name);
        let rows = board.flat_rows();
        let ranks: Vec<usize> = rows.iter().map(|r| r.display_rank).collect();
        let tied: Vec<bool> = rows.iter().map(|r| r.is_tied_with_above).collect();
        assert_eq!(ranks, case.expected_display_ranks, "display_ranks for {}", case.name);
        assert_eq!(tied, case.expected_tied_with_above, "tied_with_above for {}", case.name);
    }
}

#[test]
fn test_cross_stack_poll_decision_matrix() {
    let cases = load_core_vectors().poll_decision_matrix;
    assert!(cases.len() >= 12);

    for case in cases {
        let now = UtcDateTime::from_unix_secs(case.now_epoch_secs).unwrap();
        let peers: Vec<PeerNode> = case
            .peers
            .iter()
            .map(|p| PeerNode {
                peer_id: p.peer_id.clone(),
                device_name: p.peer_id.clone(),
                network_tier: p.network_tier,
                weight: match p.weight_special.as_deref() {
                    Some("nan") => f64::NAN,
                    Some("inf") => f64::INFINITY,
                    _ => p.weight,
                },
                last_seen_at: UtcDateTime::from_unix_secs(p.last_seen_epoch_secs).unwrap(),
            })
            .collect();
        let feed = FeedPollState {
            url: case.feed.url.clone(),
            poll_interval: case.feed.poll_interval_mins,
            is_active: case.feed.is_active,
            last_polled: case
                .feed
                .last_polled_epoch_secs
                .map(|s| UtcDateTime::from_unix_secs(s).unwrap()),
            last_polled_by: case.feed.last_polled_by.clone(),
            last_error: case.feed.last_error.clone(),
            last_error_by: case.feed.last_error_by.clone(),
            consecutive_failures: case.feed.consecutive_failures,
        };
        let actual = should_peer_poll_feed(&case.local_peer_id, &peers, &feed, now);
        assert_eq!(
            actual, case.expected_should_poll,
            "poll_decision_matrix mismatch for '{}'",
            case.name
        );
    }
}

fn assert_youtube_xml_fixture(fixture: &FeedXmlFixtureVector) {
    let parsed = parse_feed_xml(&fixture.xml, None, FeedType::Youtube).unwrap();
    assert_eq!(
        parsed.title.as_deref().unwrap_or(""),
        fixture.expected_feed_title,
        "{}",
        fixture.name
    );
    assert_eq!(parsed.items.len(), fixture.expected_items.len(), "{}", fixture.name);
    for (item, exp) in parsed.items.iter().zip(&fixture.expected_items) {
        let watch_url = item.url.as_ref().unwrap();
        assert_eq!(item.title, exp.title, "{}", fixture.name);
        assert_eq!(watch_url.as_str(), exp.url, "{}", fixture.name);
        assert_eq!(
            deterministic_item_id(Some(&fixture.feed_url), watch_url.as_str()),
            exp.expected_item_id,
            "{}",
            fixture.name
        );
        assert_eq!(youtube_thumbnail_url(watch_url), exp.thumbnail_url, "{}", fixture.name);
        assert_eq!(
            item.published_at.map(UtcDateTime::to_rfc3339_secs),
            exp.published_at,
            "{}",
            fixture.name
        );
        if let Some(ref needle) = exp.description_contains {
            assert!(
                item.description.contains(needle),
                "{}: expected '{}' in '{}'",
                fixture.name,
                needle,
                item.description
            );
        }
    }
}

fn assert_arxiv_xml_fixture(fixture: &FeedXmlFixtureVector) {
    let parsed = parse_feed_xml(&fixture.xml, None, FeedType::Arxiv).unwrap();
    assert_eq!(
        parsed.title.as_deref().unwrap_or(""),
        fixture.expected_feed_title,
        "{}",
        fixture.name
    );
    assert_eq!(parsed.items.len(), fixture.expected_items.len(), "{}", fixture.name);
    for (item, exp) in parsed.items.iter().zip(&fixture.expected_items) {
        let url_str = item.url.as_ref().unwrap().as_str();
        assert_eq!(item.title, exp.title, "{}", fixture.name);
        assert_eq!(url_str, exp.url, "{}", fixture.name);
        assert_eq!(
            deterministic_item_id(Some(&fixture.feed_url), url_str),
            exp.expected_item_id,
            "{}",
            fixture.name
        );
        assert_eq!(item.authors, exp.authors, "{}", fixture.name);
        let joined_authors = (!item.authors.is_empty()).then(|| item.authors.join(", "));
        assert_eq!(joined_authors, exp.author, "{}", fixture.name);
        if let Some(ref needle) = exp.description_contains {
            assert!(
                item.description.contains(needle),
                "{}: expected '{}' in '{}'",
                fixture.name,
                needle,
                item.description
            );
        }
    }
}

fn assert_rss_xml_fixture(fixture: &FeedXmlFixtureVector) {
    let feed = parse_feed_xml(&fixture.xml, None, FeedType::Rss).unwrap();
    assert_eq!(
        feed.title.as_deref().unwrap_or(""),
        fixture.expected_feed_title,
        "{}",
        fixture.name
    );
    assert_eq!(feed.items.len(), fixture.expected_items.len(), "{}", fixture.name);
    for (item, exp) in feed.items.iter().zip(&fixture.expected_items) {
        let url_str = item.url.as_ref().unwrap().as_str();
        assert_eq!(item.title, exp.title, "{}", fixture.name);
        assert_eq!(url_str, exp.url, "{}", fixture.name);
        assert_eq!(
            deterministic_item_id(Some(&fixture.feed_url), url_str),
            exp.expected_item_id,
            "{}",
            fixture.name
        );
        assert_eq!(
            item.audio_url.as_ref().map(Url::as_str),
            exp.audio_url.as_deref(),
            "{}",
            fixture.name
        );
        assert_eq!(item.duration_secs, exp.duration_secs, "{}", fixture.name);
        assert_eq!(
            item.effective_thumbnail_url(feed.episode_fallback_thumbnail_url.as_deref()),
            exp.thumbnail_url,
            "{}",
            fixture.name
        );
        assert_eq!(item.authors, exp.authors, "{}", fixture.name);
        let joined_authors = (!item.authors.is_empty()).then(|| item.authors.join(", "));
        assert_eq!(joined_authors, exp.author, "{}", fixture.name);
        assert_eq!(
            item.published_at.map(UtcDateTime::to_rfc3339_secs),
            exp.published_at,
            "{}",
            fixture.name
        );
        if let Some(ref needle) = exp.description_contains {
            assert!(
                item.description.contains(needle),
                "{}: expected '{}' in '{}'",
                fixture.name,
                needle,
                item.description
            );
        }
    }
}

#[test]
fn test_cross_stack_feed_xml_fixtures() {
    let fixtures = load_core_vectors().feed_xml_fixtures;
    assert!(fixtures.len() >= 5);

    for fixture in &fixtures {
        match fixture.feed_type.as_str() {
            "youtube" => assert_youtube_xml_fixture(fixture),
            "arxiv" => assert_arxiv_xml_fixture(fixture),
            _ => assert_rss_xml_fixture(fixture),
        }
    }
}

#[test]
fn test_cross_stack_board_ids() {
    let vectors = load_core_vectors().board_ids;
    assert!(vectors.len() >= 6);
    for case in &vectors {
        assert_eq!(
            board_natural_key(&case.adapter_type, &case.source_key),
            case.expected_natural_key,
            "board_natural_key mismatch for ({}, {})",
            case.adapter_type,
            case.source_key
        );
        assert_eq!(
            deterministic_board_id(&case.adapter_type, &case.source_key),
            case.expected_board_id,
            "deterministic_board_id mismatch for ({}, {})",
            case.adapter_type,
            case.source_key
        );
    }
}

#[test]
fn test_cross_stack_placeholder_entry_titles() {
    let vectors = load_core_vectors().placeholder_entry_titles;
    assert!(vectors.len() >= 8);
    for case in &vectors {
        assert_eq!(
            is_placeholder_entry_title(&case.title, case.url.as_deref()),
            case.expected,
            "is_placeholder_entry_title mismatch for ('{}', {:?})",
            case.title,
            case.url
        );
    }
}

fn parse_utc_rfc3339(raw: &str) -> UtcDateTime {
    UtcDateTime::parse_rfc3339(raw).unwrap()
}

fn to_board_item_state_snapshot(fixture: &BoardItemStateFixture) -> BoardItemStateSnapshot {
    BoardItemStateSnapshot {
        seen_at: fixture.seen_at.as_deref().map(parse_utc_rfc3339),
        dismissed_at: fixture.dismissed_at.as_deref().map(parse_utc_rfc3339),
        last_seen_in_snapshot_at: parse_utc_rfc3339(&fixture.last_seen_in_snapshot_at),
        updated_at: parse_utc_rfc3339(&fixture.updated_at),
        hlc: fixture.hlc.clone(),
    }
}

#[test]
fn test_cross_stack_board_item_states() {
    let vectors = load_core_vectors().board_item_states;
    assert!(vectors.len() >= 5);
    for case in &vectors {
        let now = parse_utc_rfc3339(&case.now);
        let existing = to_board_item_state_snapshot(&case.existing);
        let incoming = to_board_item_state_snapshot(&case.incoming);
        let expected = to_board_item_state_snapshot(&case.expected);
        let actual = resolve_merged_board_item_state(&existing, &incoming, now);
        assert_eq!(actual, expected, "board_item_states mismatch for '{}'", case.name);
        if existing.hlc == incoming.hlc {
            let reversed = resolve_merged_board_item_state(&incoming, &existing, now);
            assert_eq!(
                reversed, expected,
                "board_item_states equal-HLC commutativity mismatch for '{}'",
                case.name
            );
        }
    }
}

#[test]
fn test_cross_stack_inline_math() {
    let vectors = load_core_vectors().inline_math;
    assert!(vectors.len() >= 8);
    for case in &vectors {
        assert_eq!(
            strip_inline_math_delimiters(&case.input),
            case.expected,
            "inline_math mismatch for '{}'",
            case.input
        );
    }
}

#[test]
fn test_cross_stack_document_identifiers_and_heuristics() {
    let vectors = load_core_vectors();
    let ids = vectors.document_identifiers;
    assert!(ids.dois.len() >= 4);
    for case in &ids.dois {
        assert_eq!(
            extract_doi_from_text(&case.text),
            case.expected,
            "doi mismatch for '{}'",
            case.text
        );
    }
    assert!(ids.arxiv_from_text.len() >= 5);
    for case in &ids.arxiv_from_text {
        assert_eq!(
            extract_arxiv_id_from_text(&case.text),
            case.expected,
            "arxiv_from_text mismatch for '{}'",
            case.text
        );
    }
    assert!(ids.isbn_normalizations.len() >= 4);
    for case in &ids.isbn_normalizations {
        assert_eq!(normalize_isbn(&case.raw), case.expected, "isbn mismatch for '{}'", case.raw);
    }

    let heuristics = vectors.document_heuristics;
    assert!(heuristics.plain_text_authors.len() >= 4);
    for case in &heuristics.plain_text_authors {
        let meta = extract_metadata_from_plain_text(&case.text);
        assert_eq!(
            meta.authors, case.expected_authors,
            "document_heuristics mismatch for '{}'",
            case.name
        );
    }
}

#[test]
fn test_cross_stack_board_adapters() {
    let suite = load_core_vectors().board_adapters;
    assert!(suite.hacker_news_items.len() >= 7);
    for case in &suite.hacker_news_items {
        let parsed = parse_hn_item_json(&case.raw_json).unwrap();
        match (&parsed, &case.expected) {
            (None, None) => {}
            (Some(actual), Some(exp)) => {
                assert_eq!(actual.external_id, exp.external_id, "{}", case.name);
                assert_eq!(actual.title, exp.title, "{}", case.name);
                assert_eq!(actual.url.as_str(), exp.url, "{}", case.name);
                assert_eq!(actual.discussion_url, exp.discussion_url, "{}", case.name);
                assert_eq!(actual.author, exp.author, "{}", case.name);
                assert_eq!(actual.domain, exp.domain, "{}", case.name);
                assert_eq!(actual.score, exp.score, "{}", case.name);
                assert_eq!(actual.comment_count, exp.comment_count, "{}", case.name);
                assert_eq!(
                    actual.published_at.map(UtcDateTime::to_rfc3339_secs),
                    exp.published_at,
                    "{}",
                    case.name
                );
            }
            _ => panic!("hacker_news_items mismatch for '{}': got {parsed:?}", case.name),
        }
    }

    assert!(suite.arxiv_canonical_urls.len() >= 5);
    for case in &suite.arxiv_canonical_urls {
        let actual = Url::parse(&case.input)
            .ok()
            .and_then(|u| canonical_arxiv_abstract_url(&u))
            .map(String::from);
        assert_eq!(actual, case.expected, "arxiv_canonical_urls mismatch for '{}'", case.input);
    }

    assert!(!suite.discussion_merges.is_empty());
    for case in &suite.discussion_merges {
        let merged = merge_discussions_json_arrays(&case.existing, &case.incoming);
        assert_eq!(
            merged.len(),
            case.expected_items.len(),
            "discussion_merges count mismatch for '{}'",
            case.name
        );
        for (actual, exp) in merged.iter().zip(&case.expected_items) {
            let obj = actual.as_object().unwrap();
            assert_eq!(
                obj.get("source").and_then(serde_json::Value::as_str),
                Some(exp.source.as_str()),
                "{}: source",
                case.name
            );
            assert_eq!(
                obj.get("url").and_then(serde_json::Value::as_str),
                Some(exp.url.as_str()),
                "{}: url",
                case.name
            );
            assert_eq!(
                obj.get("external_id").and_then(serde_json::Value::as_str),
                exp.external_id.as_deref(),
                "{}: external_id",
                case.name
            );
            assert_eq!(
                obj.get("label").and_then(serde_json::Value::as_str),
                exp.label.as_deref(),
                "{}: label",
                case.name
            );
        }
    }
}

fn to_entry_bibliographic_snapshot(f: &EntryBibliographicFixture) -> EntryBibliographicSnapshot {
    EntryBibliographicSnapshot {
        kind: f.kind,
        title: f.title.clone(),
        creators: f.creators.clone(),
        url: f.url.clone(),
        published_at: f.published_at.as_deref().map(parse_utc_rfc3339),
        release_year: f.release_year,
        summary: f.summary.clone(),
        thumbnail_url: f.thumbnail_url.clone(),
        edited_hlc: f.edited_hlc.clone(),
        hlc: f.hlc.clone(),
    }
}

fn parse_edit_authority(raw: &str) -> EditMergeAuthority {
    match raw {
        "incoming_edit" => EditMergeAuthority::IncomingEdit,
        "existing_edit" => EditMergeAuthority::ExistingEdit,
        "unedited" => EditMergeAuthority::Unedited,
        other => panic!("unknown EditMergeAuthority: {other}"),
    }
}

#[test]
fn test_cross_stack_entry_bibliographic_merge() {
    let cases = load_core_vectors().entry_bibliographic_merge;
    assert!(cases.len() >= 9);
    for case in &cases {
        let now = parse_utc_rfc3339(&case.now);
        let existing = to_entry_bibliographic_snapshot(&case.existing);
        let incoming = to_entry_bibliographic_snapshot(&case.incoming);
        let expected_auth = parse_edit_authority(&case.expected.authority);
        assert_eq!(
            resolve_edit_merge_authority(
                existing.edited_hlc.as_deref(),
                incoming.edited_hlc.as_deref(),
            ),
            expected_auth,
            "edit_merge_authority mismatch for '{}'",
            case.name
        );
        let expected = MergedEntryFields {
            authority: expected_auth,
            kind: case.expected.kind,
            title: case.expected.title.clone(),
            creators: case.expected.creators.clone(),
            url: case.expected.url.clone(),
            published_at: case.expected.published_at.as_deref().map(parse_utc_rfc3339),
            release_year: case.expected.release_year,
            summary: case.expected.summary.clone(),
            thumbnail_url: case.expected.thumbnail_url.clone(),
            edited_hlc: case.expected.edited_hlc.clone(),
            hlc: case.expected.hlc.clone(),
            metadata_incoming_wins: case.expected.metadata_incoming_wins,
            content_incoming_wins: case.expected.content_incoming_wins,
        };
        let actual = resolve_merged_entry_fields(&existing, &incoming, now, case.local_dirty);
        assert_eq!(actual, expected, "entry_bibliographic_merge mismatch for '{}'", case.name);
    }
}

fn to_poll_telemetry_snapshot(f: &PollTelemetryFixture) -> PollTelemetrySnapshot {
    PollTelemetrySnapshot {
        last_polled_at: f.last_polled_at.as_deref().map(parse_utc_rfc3339),
        last_polled_by: f.last_polled_by.clone(),
        last_error: f.last_error.clone(),
        last_error_by: f.last_error_by.clone(),
        consecutive_failures: f.consecutive_failures,
    }
}

#[test]
fn test_cross_stack_poll_telemetry_merge() {
    let cases = load_core_vectors().poll_telemetry_merge;
    assert!(cases.len() >= 6);
    for case in &cases {
        let now = parse_utc_rfc3339(&case.now);
        let existing = to_poll_telemetry_snapshot(&case.existing);
        let incoming = to_poll_telemetry_snapshot(&case.incoming);
        let expected = to_poll_telemetry_snapshot(&case.expected);
        let actual = resolve_merged_poll_telemetry(
            &existing,
            &incoming,
            now,
            case.config_wins,
            case.url_changed,
            case.unarchived,
        );
        assert_eq!(actual, expected, "poll_telemetry_merge mismatch for '{}'", case.name);
    }
}

#[test]
fn test_cross_stack_feed_title_placeholder_merge() {
    let cases = load_core_vectors().feed_title_placeholder_merge;
    assert!(cases.len() >= 5);
    for case in &cases {
        let input = FeedTitleMergeInput {
            existing_feed_title: case.existing_feed_title.clone(),
            existing_entry_title: case.existing_entry_title.clone(),
            existing_feed_url: case.existing_feed_url.clone(),
            incoming_feed_title: case.incoming_feed_title.clone(),
            incoming_entry_title: case.incoming_entry_title.clone(),
            incoming_feed_url: case.incoming_feed_url.clone(),
            target_feed_url: case.target_feed_url.clone(),
            config_wins: case.config_wins,
            url_changed: case.url_changed,
            deferred_url_collision: case.deferred_url_collision,
        };
        let expected = FeedTitleMergeOutcome {
            feed_title: case.expected.feed_title.clone(),
            title: case.expected.title.clone(),
            needs_heal_hlc_bump: case.expected.needs_heal_hlc_bump,
        };
        let actual = resolve_merged_feed_source_title(&input);
        assert_eq!(actual, expected, "feed_title_placeholder_merge mismatch for '{}'", case.name);
    }
}

#[test]
fn test_cross_stack_consumption_log_id_resolution() {
    let cases = load_core_vectors().consumption_log_id_resolution;
    assert!(cases.len() >= 5);
    for case in &cases {
        let actual = resolve_incoming_consumption_log_id(
            &case.raw_log_id,
            &case.raw_entry_id,
            &case.resolved_entry_id,
            case.ts_ms,
            &case.status,
        );
        let expected = ResolvedConsumptionLogId {
            log_id: case.expected.log_id.clone(),
            auto_log_id: case.expected.auto_log_id.clone(),
            is_auto_log: case.expected.is_auto_log,
            tombstone_keys: case.expected.tombstone_keys.clone(),
        };
        assert_eq!(actual, expected, "consumption_log_id_resolution mismatch for '{}'", case.name);
    }
}

fn to_generator_snapshot(f: &GeneratorStateFixture) -> GeneratorMergeSnapshot {
    GeneratorMergeSnapshot {
        enabled: f.enabled,
        current_entry_id: f.current_entry_id.clone(),
        drawn_at: f.drawn_at.as_deref().map(parse_utc_rfc3339),
        updated_at: parse_utc_rfc3339(&f.updated_at),
        hlc: f.hlc.clone(),
    }
}

fn to_collection_entry_snapshot(f: &CollectionEntryStateFixture) -> CollectionEntryMergeSnapshot {
    let position = match f.position_special.as_deref() {
        Some("nan") => Some(f64::NAN),
        Some("inf") => Some(f64::INFINITY),
        Some("neg_inf") => Some(f64::NEG_INFINITY),
        _ => f.position,
    };
    CollectionEntryMergeSnapshot {
        position,
        added_at: parse_utc_rfc3339(&f.added_at),
        hlc: f.hlc.clone(),
    }
}

fn assert_opt_f64_eq(actual: Option<f64>, expected: Option<f64>, context: &str) {
    match (actual, expected) {
        (Some(a), Some(b)) => {
            assert!(a.total_cmp(&b).is_eq(), "{context}: expected {b}, got {a}");
        }
        (None, None) => {}
        _ => panic!("{context}: expected {expected:?}, got {actual:?}"),
    }
}

#[test]
fn test_cross_stack_generator_and_collection_entry_merge() {
    let suite = load_core_vectors().generator_and_collection_entry_merge;
    assert!(suite.generators.len() >= 5);
    for case in &suite.generators {
        let now = parse_utc_rfc3339(&case.now);
        let existing = case.existing.as_ref().map(to_generator_snapshot);
        let incoming = to_generator_snapshot(&case.incoming);
        let expected = GeneratorMergeOutcome {
            state: to_generator_snapshot(&case.expected.state),
            incoming_won: case.expected.incoming_won,
            local_won_conflict: case.expected.local_won_conflict,
        };
        let actual = resolve_winning_generator_state(existing.as_ref(), &incoming, now);
        assert_eq!(actual, expected, "generator merge mismatch for '{}'", case.name);
        if let Some(ex) = existing.as_ref()
            && ex.hlc == incoming.hlc
        {
            let reversed = resolve_winning_generator_state(Some(&incoming), ex, now);
            assert_eq!(
                reversed.state, expected.state,
                "generator equal-HLC commutativity mismatch for '{}'",
                case.name
            );
        }
    }

    assert!(suite.collection_entries.len() >= 5);
    for case in &suite.collection_entries {
        let now = parse_utc_rfc3339(&case.now);
        let existing = case.existing.as_ref().map(to_collection_entry_snapshot);
        let incoming = to_collection_entry_snapshot(&case.incoming);
        let exp_state = to_collection_entry_snapshot(&case.expected.state);
        let actual = resolve_merged_collection_entry(existing.as_ref(), &incoming, now);
        assert_eq!(actual.changed, case.expected.changed, "ce changed for '{}'", case.name);
        assert_opt_f64_eq(actual.state.position, exp_state.position, &case.name);
        assert_eq!(actual.state.added_at, exp_state.added_at, "ce added_at for '{}'", case.name);
        assert_eq!(actual.state.hlc, exp_state.hlc, "ce hlc for '{}'", case.name);
        if let Some(ex) = existing.as_ref()
            && ex.hlc == incoming.hlc
        {
            let reversed = resolve_merged_collection_entry(Some(&incoming), ex, now);
            assert_opt_f64_eq(reversed.state.position, exp_state.position, &case.name);
            assert_eq!(
                reversed.state.added_at, exp_state.added_at,
                "ce equal-HLC added_at commutativity mismatch for '{}'",
                case.name
            );
            assert_eq!(
                reversed.state.hlc, exp_state.hlc,
                "ce equal-HLC hlc commutativity mismatch for '{}'",
                case.name
            );
        }
    }
}

#[test]
fn test_cross_stack_collection_memberships_digest() {
    let cases = load_core_vectors().collection_memberships_digest;
    assert!(cases.len() >= 4);
    for case in &cases {
        let pairs: Vec<(String, String)> =
            case.pairs.iter().map(|p| (p.collection_id.clone(), p.entry_id.clone())).collect();
        let actual = canonicalize_and_digest_memberships(&pairs);
        assert_eq!(
            actual, case.expected_digest,
            "collection_memberships_digest mismatch for '{}'",
            case.name
        );
    }
}

#[test]
fn test_cross_stack_sync_url_and_tombstone_filtering() {
    let suite = load_core_vectors().sync_url_and_tombstone_filtering;
    assert!(suite.item_urls.len() >= 15);
    assert!(suite.public_urls.len() >= 8);
    assert!(suite.tombstones.len() >= 15);

    for case in &suite.item_urls {
        assert_eq!(
            is_syncable_item_url(&case.url),
            case.expected,
            "is_syncable_item_url mismatch for {:?}",
            case.url
        );
    }
    for case in &suite.public_urls {
        assert_eq!(
            is_syncable_public_url(&case.url),
            case.expected,
            "is_syncable_public_url mismatch for {:?}",
            case.url
        );
    }
    for case in &suite.tombstones {
        assert_eq!(
            is_syncable_tombstone(&case.entity_type, &case.natural_key),
            case.expected,
            "is_syncable_tombstone mismatch for ({:?}, {:?})",
            case.entity_type,
            case.natural_key
        );
    }
}

#[test]
fn test_cross_stack_dearrow_vectors() {
    let vectors = load_core_vectors();
    assert!(vectors.dearrow_fallback_titles.len() >= 30);
    for case in &vectors.dearrow_fallback_titles {
        assert_eq!(
            format_dearrow_fallback_title(&case.raw),
            case.expected,
            "dearrow fallback title mismatch for {:?}",
            case.raw
        );
    }

    assert!(vectors.dearrow_thumbnail_urls.len() >= 5);
    for case in &vectors.dearrow_thumbnail_urls {
        assert_eq!(
            dearrow_thumbnail_url(&case.video_id, case.timestamp),
            case.expected,
            "dearrow thumbnail url mismatch for ({:?}, {:?})",
            case.video_id,
            case.timestamp
        );
    }

    assert!(vectors.dearrow_presentations.len() >= 5);
    for case in &vectors.dearrow_presentations {
        let actual = resolve_dearrow_presentation(
            &case.video_id,
            &case.original_title,
            case.original_thumbnail_url.as_deref(),
            case.branding_loaded,
            case.branding.as_ref(),
            case.show_original,
        );
        assert_eq!(actual, case.expected, "dearrow presentation mismatch for '{}'", case.name);
    }
}

#[test]
fn test_cross_stack_found_in_provenance() {
    let suite = load_core_vectors().found_in_provenance;
    assert!(suite.merges.len() >= 3);
    assert!(suite.self_references.len() >= 6);

    for case in &suite.merges {
        let ab_json = merge_found_in_json_arrays(&case.existing, &case.incoming);
        let ba_json = merge_found_in_json_arrays(&case.incoming, &case.existing);
        assert_eq!(ab_json, ba_json, "found_in merge commutativity mismatch for '{}'", case.name);

        let parsed: Vec<FoundInSource> =
            ab_json.iter().map(|v| serde_json::from_value(v.clone()).unwrap()).collect();
        assert_eq!(parsed, case.expected, "found_in merge mismatch for '{}'", case.name);

        // Verify metadata CRDT merge parity regardless of `inc_newer` and merge order.
        let meta_a = serde_json::json!({ "found_in": case.existing });
        let meta_b = serde_json::json!({ "found_in": case.incoming });
        let merged_ab_older = merge_entry_metadata_json(&meta_a.to_string(), Some(&meta_b), false);
        let merged_ab_newer = merge_entry_metadata_json(&meta_a.to_string(), Some(&meta_b), true);
        let merged_ba_older = merge_entry_metadata_json(&meta_b.to_string(), Some(&meta_a), false);
        assert_eq!(
            extract_found_in_from_metadata_json(&merged_ab_older),
            case.expected,
            "metadata merge (ab, inc_newer=false) mismatch for '{}'",
            case.name
        );
        assert_eq!(
            extract_found_in_from_metadata_json(&merged_ab_newer),
            case.expected,
            "metadata merge (ab, inc_newer=true) mismatch for '{}'",
            case.name
        );
        assert_eq!(
            extract_found_in_from_metadata_json(&merged_ba_older),
            case.expected,
            "metadata merge (ba, inc_newer=false) mismatch for '{}'",
            case.name
        );
    }

    for case in &suite.self_references {
        assert_eq!(
            is_self_reference(
                &case.source,
                case.target_entry_id.as_deref(),
                case.target_url.as_deref(),
            ),
            case.expected,
            "found_in self_reference mismatch for '{}'",
            case.name
        );
    }
}
