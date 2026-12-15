#![allow(clippy::needless_pass_by_value)]

use roche_core::{
    boards::{
        BoardSourceSpec, BoardType, DiscussionLink, HackerNewsSection, ParsedHnItem,
        extract_discussions_from_metadata_json, extract_discussions_with_hn_ids,
        extract_hn_item_id, hn_item_api_url, merge_discussion_lists,
        merge_discussions_into_metadata_json, merge_discussions_json_array_strings,
        parse_hn_item_json_with_fallback, parse_hn_story_ids_lenient,
    },
    identity::deterministic_board_id,
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiValidatedBoardSource {
    pub adapter_type: String,
    pub source_key: String,
    pub source_url: String,
    pub source_config_json: String,
    pub default_title: String,
    pub default_order_mode: String,
    pub deterministic_board_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiDiscussionLink {
    pub source: String,
    pub url: String,
    pub external_id: Option<String>,
    pub label: Option<String>,
}

impl From<DiscussionLink> for FfiDiscussionLink {
    fn from(link: DiscussionLink) -> Self {
        Self {
            source: link.source,
            url: link.url,
            external_id: link.external_id,
            label: link.label,
        }
    }
}

impl From<FfiDiscussionLink> for DiscussionLink {
    fn from(link: FfiDiscussionLink) -> Self {
        Self {
            source: link.source,
            url: link.url,
            external_id: link.external_id,
            label: link.label,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiParsedHnItem {
    pub external_id: String,
    pub title: String,
    pub url: String,
    pub discussion_url: String,
    pub author: Option<String>,
    pub domain: Option<String>,
    pub published_at_epoch_secs: Option<i64>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub raw_self_text: Option<String>,
    pub item_type: String,
}

impl From<ParsedHnItem> for FfiParsedHnItem {
    fn from(item: ParsedHnItem) -> Self {
        Self {
            external_id: item.external_id,
            title: item.title,
            url: item.url.into(),
            discussion_url: item.discussion_url,
            author: item.author,
            domain: item.domain,
            published_at_epoch_secs: item.published_at.map(|dt| dt.timestamp()),
            score: item.score,
            comment_count: item.comment_count,
            raw_self_text: item.raw_self_text,
            item_type: item.item_type,
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn board_validate_source_config(
    adapter_type: String,
    source_key: String,
    source_url: Option<String>,
    source_config_json: Option<String>,
) -> Option<FfiValidatedBoardSource> {
    let parsed_adapter = BoardType::parse_flexible(&adapter_type).ok()?;
    let raw_url = source_url.as_deref().map_or("", str::trim);
    let raw_cfg = source_config_json.as_deref().unwrap_or("");
    let spec =
        BoardSourceSpec::validate_config(parsed_adapter, &source_key, raw_url, raw_cfg).ok()?;
    let det_id = deterministic_board_id(spec.adapter_type.as_str(), &spec.source_key);
    Some(FfiValidatedBoardSource {
        adapter_type: spec.adapter_type.as_str().to_owned(),
        source_key: spec.source_key,
        source_url: spec.source_url,
        source_config_json: spec.source_config_json,
        default_title: spec.default_title,
        default_order_mode: spec.default_order_mode.as_str().to_owned(),
        deterministic_board_id: det_id,
    })
}

#[uniffi::export]
#[must_use]
pub fn board_hn_parse_section_or_url(raw: String) -> Option<String> {
    HackerNewsSection::from_section_or_url(&raw).map(|s| s.source_key().to_owned())
}

#[uniffi::export]
#[must_use]
pub fn board_hn_parse_section_from_config(
    source_config_json: Option<String>,
    fallback_source_key: Option<String>,
) -> Option<String> {
    HackerNewsSection::from_source_config_json(
        source_config_json.as_deref(),
        fallback_source_key.as_deref(),
    )
    .map(|s| s.source_key().to_owned())
}

#[uniffi::export]
#[must_use]
pub fn board_hn_parse_story_ids(raw_json: String) -> Vec<i64> {
    parse_hn_story_ids_lenient(&raw_json)
        .into_iter()
        .filter_map(|id| i64::try_from(id).ok())
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn board_hn_parse_item_json(
    raw_json: String,
    fallback_id: Option<i64>,
) -> Option<FfiParsedHnItem> {
    let safe_fallback = fallback_id.and_then(|id| u64::try_from(id).ok()).filter(|&id| id > 0);
    parse_hn_item_json_with_fallback(&raw_json, safe_fallback)
        .ok()
        .flatten()
        .map(FfiParsedHnItem::from)
}

#[uniffi::export]
#[must_use]
pub fn board_hn_item_api_url(item_id: String) -> Option<String> {
    let clean_id = extract_hn_item_id(&item_id)?;
    let parsed_id = clean_id.parse::<u64>().ok()?;
    Some(hn_item_api_url(parsed_id))
}

// --- Discussion links ---

#[uniffi::export]
#[must_use]
pub fn discussions_parse_from_metadata(metadata_json: String) -> Vec<FfiDiscussionLink> {
    extract_discussions_from_metadata_json(&metadata_json)
        .into_iter()
        .map(FfiDiscussionLink::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn discussions_extract_for_entry(
    metadata_json: String,
    hacker_news_id: Option<String>,
) -> Vec<FfiDiscussionLink> {
    let hn_ids: Vec<String> = hacker_news_id.into_iter().collect();
    extract_discussions_with_hn_ids(&metadata_json, &hn_ids)
        .into_iter()
        .map(FfiDiscussionLink::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn discussions_merge_lists(
    existing: Vec<FfiDiscussionLink>,
    incoming: Vec<FfiDiscussionLink>,
) -> Vec<FfiDiscussionLink> {
    let ex_core: Vec<DiscussionLink> = existing.into_iter().map(DiscussionLink::from).collect();
    let inc_core: Vec<DiscussionLink> = incoming.into_iter().map(DiscussionLink::from).collect();
    merge_discussion_lists(&ex_core, &inc_core).into_iter().map(FfiDiscussionLink::from).collect()
}

#[uniffi::export]
#[must_use]
pub fn discussions_merge_into_metadata(
    existing_metadata_json: Option<String>,
    link: FfiDiscussionLink,
) -> String {
    let base =
        existing_metadata_json.as_deref().map(str::trim).filter(|s| !s.is_empty()).unwrap_or("{}");
    let source = {
        let trimmed = link.source.trim().to_ascii_lowercase();
        if trimmed.is_empty() { "hacker_news".to_owned() } else { trimmed }
    };
    let core_link =
        DiscussionLink { source, url: link.url, external_id: link.external_id, label: link.label };
    merge_discussions_into_metadata_json(base, &[core_link])
}

#[uniffi::export]
#[must_use]
pub fn discussions_merge_json_arrays(existing_json: String, incoming_json: String) -> String {
    merge_discussions_json_array_strings(&existing_json, &incoming_json)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_hn_section_and_story_ids_and_item_parsing() {
        assert_eq!(
            board_hn_parse_section_or_url("www.news.ycombinator.com/active".to_owned()).as_deref(),
            Some("top")
        );
        assert_eq!(
            board_hn_parse_section_or_url("https://user@news.ycombinator.com/ask".to_owned()),
            None
        );

        assert_eq!(
            board_hn_parse_story_ids(r#"[101, 0, -5, "bad", 102, 101, 103]"#.to_owned()),
            vec![101, 102, 103]
        );

        let item = board_hn_parse_item_json(
            r#"{"type":"story","by":"pg","time":1730000000,"title":"Writing &amp; Thinking","url":"https://paulgraham.com/read.html","score":312,"descendants":144}"#.to_owned(),
            Some(42_001),
        )
        .unwrap();
        assert_eq!(item.external_id, "42001");
        assert_eq!(item.title, "Writing & Thinking");
        assert_eq!(item.domain.as_deref(), Some("paulgraham.com"));

        // Negative fallback IDs never panic or wrap
        assert_eq!(board_hn_parse_item_json(r#"{"title":"No ID"}"#.to_owned(), Some(-99)), None);
        assert_eq!(
            board_hn_item_api_url("42001".to_owned()).as_deref(),
            Some("https://hacker-news.firebaseio.com/v0/item/42001.json")
        );

        let with_disc = discussions_merge_into_metadata(
            Some(r#"{"edited_hlc":"001780315200000-0001-peer-a"}"#.to_owned()),
            FfiDiscussionLink {
                source: "hacker_news".to_owned(),
                url: "https://news.ycombinator.com/item?id=42".to_owned(),
                external_id: Some("42".to_owned()),
                label: Some("Hacker News".to_owned()),
            },
        );
        let parsed_links = discussions_parse_from_metadata(with_disc);
        assert_eq!(parsed_links.len(), 1);
        assert_eq!(parsed_links[0].url, "https://news.ycombinator.com/item?id=42");

        let validated = board_validate_source_config(
            "hacker_news".to_owned(),
            "ASK".to_owned(),
            Some("https://news.ycombinator.com/ask".to_owned()),
            Some(r#"{"section":"ask"}"#.to_owned()),
        )
        .unwrap();
        assert_eq!(validated.adapter_type, "hacker_news");
        assert_eq!(validated.source_key, "ask");
        assert_eq!(validated.source_url, "https://news.ycombinator.com/ask");
        assert_eq!(validated.source_config_json, r#"{"section":"ask"}"#);
        assert_eq!(validated.default_title, "Ask HN");
        assert_eq!(validated.default_order_mode, "ranked");
        assert_eq!(validated.deterministic_board_id, deterministic_board_id("hacker_news", "ask"));

        assert_eq!(
            board_validate_source_config(
                "hacker_news".to_owned(),
                "top".to_owned(),
                Some("http://127.0.0.1/news".to_owned()),
                None,
            ),
            None
        );
        assert_eq!(
            board_validate_source_config("hacker_news".to_owned(), "top".to_owned(), None, None),
            None
        );
    }
}
