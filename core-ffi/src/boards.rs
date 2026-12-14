#![allow(clippy::needless_pass_by_value)]

use roche_core::boards::{
    HackerNewsSection, ParsedHnItem, extract_hn_item_id, hn_item_api_url,
    parse_hn_item_json_with_fallback, parse_hn_story_ids_lenient,
};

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
pub fn board_hn_parse_section_key(raw: String) -> Option<String> {
    HackerNewsSection::parse_flexible(&raw).ok().map(|s| s.source_key().to_owned())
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

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_hn_section_and_story_ids_and_item_parsing() {
        assert_eq!(board_hn_parse_section_key("askhn".to_owned()).as_deref(), Some("ask"));
        assert_eq!(board_hn_parse_section_key("shownew".to_owned()).as_deref(), Some("show"));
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
    }
}
