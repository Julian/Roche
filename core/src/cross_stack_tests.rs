#![allow(clippy::unwrap_used)]

use std::net::IpAddr;

use chrono::{DateTime, TimeZone, Utc};
use serde::Deserialize;
use url::Url;

use crate::{
    boards::{merge_discussions_json_arrays, parse_hn_item_json},
    classify::{classify_url, infer_feed_type},
    crdt::{BoardItemStateSnapshot, resolve_merged_board_item_state},
    document_meta::{
        extract_arxiv_id_from_text, extract_doi_from_text, extract_metadata_from_plain_text,
        is_placeholder_entry_title, normalize_isbn,
    },
    domain::{ContentType, EntryKind},
    external_links::external_identifier_url_for_kind,
    feeds::{ArxivParser, RssParser, YouTubeParser},
    hrw::{FeedPollState, NetworkTier, PeerNode, should_peer_poll_feed},
    identity::{board_natural_key, deterministic_board_id, deterministic_item_id},
    math::strip_inline_math_delimiters,
    media_urls::{
        canonical_arxiv_abstract_url, extract_youtube_video_id, is_arxiv_host, is_youtube_feed_url,
        youtube_thumbnail_url,
    },
    ranking::RankBoard,
    url_guard::{is_global_ip, parse_public_url},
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
        let now = Utc.timestamp_opt(case.now_epoch_secs, 0).unwrap();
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
                last_seen_at: Utc.timestamp_opt(p.last_seen_epoch_secs, 0).unwrap(),
            })
            .collect();
        let feed = FeedPollState {
            url: case.feed.url.clone(),
            poll_interval: case.feed.poll_interval_mins,
            is_active: case.feed.is_active,
            last_polled: case.feed.last_polled_epoch_secs.map(|s| Utc.timestamp_opt(s, 0).unwrap()),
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
    let parsed = YouTubeParser::parse(&fixture.xml).unwrap();
    assert_eq!(parsed.channel_title, fixture.expected_feed_title, "{}", fixture.name);
    assert_eq!(parsed.items.len(), fixture.expected_items.len(), "{}", fixture.name);
    for (item, exp) in parsed.items.iter().zip(&fixture.expected_items) {
        assert_eq!(item.title, exp.title, "{}", fixture.name);
        assert_eq!(item.watch_url.as_str(), exp.url, "{}", fixture.name);
        assert_eq!(
            deterministic_item_id(Some(&fixture.feed_url), item.watch_url.as_str()),
            exp.expected_item_id,
            "{}",
            fixture.name
        );
        assert_eq!(youtube_thumbnail_url(&item.watch_url), exp.thumbnail_url, "{}", fixture.name);
        assert_eq!(
            item.published_at.map(|dt| dt.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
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
    let parsed = ArxivParser::parse(&fixture.xml).unwrap();
    assert_eq!(parsed.title, fixture.expected_feed_title, "{}", fixture.name);
    assert_eq!(parsed.items.len(), fixture.expected_items.len(), "{}", fixture.name);
    for (item, exp) in parsed.items.iter().zip(&fixture.expected_items) {
        let url_str = item.abstract_url.as_ref().unwrap().as_str();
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
                item.summary.contains(needle),
                "{}: expected '{}' in '{}'",
                fixture.name,
                needle,
                item.summary
            );
        }
    }
}

fn assert_rss_xml_fixture(fixture: &FeedXmlFixtureVector) {
    let (feed, items) = RssParser::parse(&fixture.xml).unwrap();
    assert_eq!(feed.title, fixture.expected_feed_title, "{}", fixture.name);
    assert_eq!(items.len(), fixture.expected_items.len(), "{}", fixture.name);
    for (item, exp) in items.iter().zip(&fixture.expected_items) {
        let url_str = item.link.as_ref().unwrap().as_str();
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
        assert_eq!(item.duration, exp.duration_secs, "{}", fixture.name);
        assert_eq!(item.thumbnail_url, exp.thumbnail_url, "{}", fixture.name);
        assert_eq!(item.authors, exp.authors, "{}", fixture.name);
        let joined_authors = (!item.authors.is_empty()).then(|| item.authors.join(", "));
        assert_eq!(joined_authors, exp.author, "{}", fixture.name);
        assert_eq!(
            item.pub_date.map(|dt| dt.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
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

fn parse_utc_rfc3339(raw: &str) -> DateTime<Utc> {
    DateTime::parse_from_rfc3339(raw).unwrap().with_timezone(&Utc)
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
                    actual.published_at.map(|dt| dt.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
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
