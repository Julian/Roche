use std::{collections::HashSet, fmt, marker::PhantomData};

use anyhow::{Result, bail};
use serde::{
    Deserialize, Deserializer,
    de::{IgnoredAny, MapAccess, SeqAccess, Visitor},
};
use url::Url;

use super::{
    MAX_PARSED_FEED_ENTRIES, ParsedFeedBatch, ParsedFeedItem,
    date::parse_feed_date,
    non_empty_opt,
    podcast::sanitize_mime_opt,
    rss::{
        EnclosureMediaKind, ExtractedEnclosure, classify_enclosure_media,
        collect_shared_entry_links, record_enclosure_candidate, select_feed_icon_from_urls,
        select_item_link,
    },
    xml_feed::push_unique_author,
};
use crate::{
    domain::FeedType,
    html::HtmlSanitizer,
    identity::canonicalize_sync_url,
    math::{normalize_plain_text, normalize_title_text},
    media_urls::{is_youtube_host, resolve_and_validate_thumbnail_url},
    url_guard::{MAX_SYNC_URL_LEN, parse_public_url, resolve_public_url},
};

const MAX_JSON_FEED_BYTES: usize = 50 * 1024 * 1024;
const MAX_JSON_HTML_BYTES: usize = 2 * 1024 * 1024;
const MAX_JSON_TEXT_BYTES: usize = 16 * 1024;
const MAX_JSON_AUTHORS: usize = 64;
const MAX_JSON_ATTACHMENTS: usize = 64;
const MAX_ATTACHMENT_DURATION_SECS: i64 = 31_536_000;
const MAX_ATTACHMENT_DURATION_SECS_F64: f64 = 31_536_000.0;

fn truncate_utf8_str(s: &str, max_bytes: usize) -> String {
    if s.len() <= max_bytes {
        s.to_owned()
    } else {
        let end = s.floor_char_boundary(max_bytes);
        s[..end].to_owned()
    }
}

fn truncate_utf8_string(mut s: String, max_bytes: usize) -> String {
    if s.len() > max_bytes {
        let end = s.floor_char_boundary(max_bytes);
        s.truncate(end);
    }
    s
}

fn resolve_bounded_public_url(raw: &str, base: Option<&Url>) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let resolved = resolve_public_url(trimmed, base)?;
    (resolved.as_str().len() <= MAX_SYNC_URL_LEN).then_some(resolved)
}

fn parse_bounded_public_url(raw: &str) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let parsed = parse_public_url(trimmed).ok()?;
    (parsed.as_str().len() <= MAX_SYNC_URL_LEN).then_some(parsed)
}

fn drain_seq<'de, A: SeqAccess<'de>>(mut seq: A) -> std::result::Result<(), A::Error> {
    while seq.next_element::<IgnoredAny>()?.is_some() {}
    Ok(())
}

fn drain_map<'de, A: MapAccess<'de>>(mut map: A) -> std::result::Result<(), A::Error> {
    while map.next_entry::<IgnoredAny, IgnoredAny>()?.is_some() {}
    Ok(())
}

struct TolerantStringVisitor(usize);

impl<'de> Visitor<'de> for TolerantStringVisitor {
    type Value = Option<String>;

    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("a string or ignorable JSON value")
    }

    fn visit_str<E>(self, v: &str) -> std::result::Result<Self::Value, E> {
        Ok(Some(truncate_utf8_str(v, self.0)))
    }

    fn visit_string<E>(self, v: String) -> std::result::Result<Self::Value, E> {
        Ok(Some(truncate_utf8_string(v, self.0)))
    }

    fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_i64<E>(self, _: i64) -> std::result::Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_u64<E>(self, _: u64) -> std::result::Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E> {
        Ok(None)
    }

    fn visit_seq<A: SeqAccess<'de>>(self, seq: A) -> std::result::Result<Self::Value, A::Error> {
        drain_seq(seq)?;
        Ok(None)
    }

    fn visit_map<A: MapAccess<'de>>(self, map: A) -> std::result::Result<Self::Value, A::Error> {
        drain_map(map)?;
        Ok(None)
    }
}

fn de_opt_text<'de, D: Deserializer<'de>>(d: D) -> std::result::Result<Option<String>, D::Error> {
    d.deserialize_any(TolerantStringVisitor(MAX_JSON_TEXT_BYTES))
}

struct TolerantText(Option<String>);

impl<'de> Deserialize<'de> for TolerantText {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        Ok(Self(de_opt_text(d)?))
    }
}

struct TolerantHtml(Option<String>);

impl<'de> Deserialize<'de> for TolerantHtml {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        Ok(Self(d.deserialize_any(TolerantStringVisitor(MAX_JSON_HTML_BYTES))?))
    }
}

struct TolerantId(Option<String>);

impl<'de> Deserialize<'de> for TolerantId {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct IdVisitor;

        impl<'de> Visitor<'de> for IdVisitor {
            type Value = Option<String>;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a string or integer item ID")
            }

            fn visit_str<E>(self, v: &str) -> std::result::Result<Self::Value, E> {
                Ok(Some(truncate_utf8_str(v, MAX_JSON_TEXT_BYTES)))
            }

            fn visit_string<E>(self, v: String) -> std::result::Result<Self::Value, E> {
                Ok(Some(truncate_utf8_string(v, MAX_JSON_TEXT_BYTES)))
            }

            fn visit_i64<E>(self, v: i64) -> std::result::Result<Self::Value, E> {
                Ok(Some(v.to_string()))
            }

            fn visit_u64<E>(self, v: u64) -> std::result::Result<Self::Value, E> {
                Ok(Some(v.to_string()))
            }

            fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_seq(seq)?;
                Ok(None)
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_map(map)?;
                Ok(None)
            }
        }

        Ok(Self(d.deserialize_any(IdVisitor)?))
    }
}

struct TolerantPositiveI64(Option<i64>);

impl<'de> Deserialize<'de> for TolerantPositiveI64 {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct PosVisitor;

        impl<'de> Visitor<'de> for PosVisitor {
            type Value = Option<i64>;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a positive integer or ignorable JSON value")
            }

            fn visit_i64<E>(self, v: i64) -> std::result::Result<Self::Value, E> {
                Ok((v > 0).then_some(v))
            }

            fn visit_u64<E>(self, v: u64) -> std::result::Result<Self::Value, E> {
                Ok(i64::try_from(v).ok().filter(|&n| n > 0))
            }

            fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_str<E>(self, _: &str) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_seq(seq)?;
                Ok(None)
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_map(map)?;
                Ok(None)
            }
        }

        Ok(Self(d.deserialize_any(PosVisitor)?))
    }
}

struct TolerantDuration(Option<i64>);

impl<'de> Deserialize<'de> for TolerantDuration {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct DurVisitor;

        impl<'de> Visitor<'de> for DurVisitor {
            type Value = Option<i64>;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a positive duration in seconds or ignorable JSON value")
            }

            fn visit_i64<E>(self, v: i64) -> std::result::Result<Self::Value, E> {
                Ok((1..=MAX_ATTACHMENT_DURATION_SECS).contains(&v).then_some(v))
            }

            fn visit_u64<E>(self, v: u64) -> std::result::Result<Self::Value, E> {
                Ok(i64::try_from(v).ok().filter(|n| (1..=MAX_ATTACHMENT_DURATION_SECS).contains(n)))
            }

            fn visit_f64<E>(self, v: f64) -> std::result::Result<Self::Value, E> {
                if !v.is_finite() || v <= 0.0 || v > MAX_ATTACHMENT_DURATION_SECS_F64 {
                    return Ok(None);
                }
                #[expect(clippy::cast_possible_truncation)]
                let rounded = v.round() as i64;
                Ok((1..=MAX_ATTACHMENT_DURATION_SECS).contains(&rounded).then_some(rounded))
            }

            fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_str<E>(self, _: &str) -> std::result::Result<Self::Value, E> {
                Ok(None)
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_seq(seq)?;
                Ok(None)
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_map(map)?;
                Ok(None)
            }
        }

        Ok(Self(d.deserialize_any(DurVisitor)?))
    }
}

struct TolerantAuthor(Option<String>);

impl From<TolerantAuthor> for Option<String> {
    fn from(value: TolerantAuthor) -> Self {
        value.0
    }
}

impl<'de> Deserialize<'de> for TolerantAuthor {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        struct AuthorVisitor;

        impl<'de> Visitor<'de> for AuthorVisitor {
            type Value = TolerantAuthor;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a JSON Feed author object or string")
            }

            fn visit_str<E>(self, v: &str) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(Some(truncate_utf8_str(v, MAX_JSON_TEXT_BYTES))))
            }

            fn visit_string<E>(self, v: String) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(Some(truncate_utf8_string(v, MAX_JSON_TEXT_BYTES))))
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                mut map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                let mut name: Option<String> = None;
                while let Some(key) = map.next_key::<String>()? {
                    if key == "name" {
                        name = map.next_value::<TolerantText>()?.0;
                    } else {
                        let _ = map.next_value::<IgnoredAny>()?;
                    }
                }
                Ok(TolerantAuthor(name))
            }

            fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(None))
            }

            fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(None))
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(None))
            }

            fn visit_i64<E>(self, _: i64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(None))
            }

            fn visit_u64<E>(self, _: u64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(None))
            }

            fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAuthor(None))
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_seq(seq)?;
                Ok(TolerantAuthor(None))
            }
        }

        deserializer.deserialize_any(AuthorVisitor)
    }
}

#[derive(Debug, Default)]
struct RawJsonAttachment {
    url: Option<String>,
    mime_type: Option<String>,
    size_in_bytes: Option<i64>,
    duration_in_seconds: Option<i64>,
}

struct TolerantAttachment(Option<RawJsonAttachment>);

impl From<TolerantAttachment> for Option<RawJsonAttachment> {
    fn from(value: TolerantAttachment) -> Self {
        value.0
    }
}

impl<'de> Deserialize<'de> for TolerantAttachment {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        struct AttVisitor;

        impl<'de> Visitor<'de> for AttVisitor {
            type Value = TolerantAttachment;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a JSON Feed attachment object")
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                mut map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                let mut att = RawJsonAttachment::default();
                while let Some(key) = map.next_key::<String>()? {
                    match key.as_str() {
                        "url" => att.url = map.next_value::<TolerantText>()?.0,
                        "mime_type" => att.mime_type = map.next_value::<TolerantText>()?.0,
                        "size_in_bytes" => {
                            att.size_in_bytes = map.next_value::<TolerantPositiveI64>()?.0;
                        }
                        "duration_in_seconds" => {
                            att.duration_in_seconds = map.next_value::<TolerantDuration>()?.0;
                        }
                        _ => {
                            let _ = map.next_value::<IgnoredAny>()?;
                        }
                    }
                }
                Ok(TolerantAttachment(Some(att)))
            }

            fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_i64<E>(self, _: i64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_u64<E>(self, _: u64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_str<E>(self, _: &str) -> std::result::Result<Self::Value, E> {
                Ok(TolerantAttachment(None))
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_seq(seq)?;
                Ok(TolerantAttachment(None))
            }
        }

        deserializer.deserialize_any(AttVisitor)
    }
}

#[derive(Debug, Default)]
struct RawJsonItem {
    id: Option<String>,
    url: Option<String>,
    external_url: Option<String>,
    title: Option<String>,
    content_html: Option<String>,
    content_text: Option<String>,
    summary: Option<String>,
    image: Option<String>,
    banner_image: Option<String>,
    date_published: Option<String>,
    date_modified: Option<String>,
    author: Option<String>,
    authors: Vec<String>,
    attachments: Vec<RawJsonAttachment>,
}

struct TolerantItem(Option<RawJsonItem>);

impl From<TolerantItem> for Option<RawJsonItem> {
    fn from(value: TolerantItem) -> Self {
        value.0
    }
}

impl<'de> Deserialize<'de> for TolerantItem {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        struct ItemVisitor;

        impl<'de> Visitor<'de> for ItemVisitor {
            type Value = TolerantItem;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a JSON Feed item object")
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                mut map: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                let mut item = RawJsonItem::default();
                while let Some(key) = map.next_key::<String>()? {
                    match key.as_str() {
                        "id" => item.id = map.next_value::<TolerantId>()?.0,
                        "url" => item.url = map.next_value::<TolerantText>()?.0,
                        "external_url" => item.external_url = map.next_value::<TolerantText>()?.0,
                        "title" => item.title = map.next_value::<TolerantText>()?.0,
                        "content_html" => item.content_html = map.next_value::<TolerantHtml>()?.0,
                        "content_text" => item.content_text = map.next_value::<TolerantHtml>()?.0,
                        "summary" => item.summary = map.next_value::<TolerantHtml>()?.0,
                        "image" => item.image = map.next_value::<TolerantText>()?.0,
                        "banner_image" => item.banner_image = map.next_value::<TolerantText>()?.0,
                        "date_published" => {
                            item.date_published = map.next_value::<TolerantText>()?.0;
                        }
                        "date_modified" => item.date_modified = map.next_value::<TolerantText>()?.0,
                        "author" => item.author = map.next_value::<TolerantAuthor>()?.0,
                        "authors" => {
                            item.authors = map
                                .next_value::<CappedTolerantVec<String, TolerantAuthor, MAX_JSON_AUTHORS>>()?
                                .0;
                        }
                        "attachments" => {
                            item.attachments = map
                                .next_value::<CappedTolerantVec<
                                    RawJsonAttachment,
                                    TolerantAttachment,
                                    MAX_JSON_ATTACHMENTS,
                                >>()?
                                .0;
                        }
                        _ => {
                            let _ = map.next_value::<IgnoredAny>()?;
                        }
                    }
                }
                Ok(TolerantItem(Some(item)))
            }

            fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_i64<E>(self, _: i64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_u64<E>(self, _: u64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_str<E>(self, _: &str) -> std::result::Result<Self::Value, E> {
                Ok(TolerantItem(None))
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                drain_seq(seq)?;
                Ok(TolerantItem(None))
            }
        }

        deserializer.deserialize_any(ItemVisitor)
    }
}

fn de_capped_tolerant_vec<'de, D, T, W>(
    d: D,
    max_len: usize,
    ignore_non_seq: bool,
) -> std::result::Result<Vec<T>, D::Error>
where
    D: Deserializer<'de>,
    W: Deserialize<'de> + Into<Option<T>>,
{
    struct CappedSeqVisitor<T, W> {
        max_len: usize,
        ignore_non_seq: bool,
        _marker: PhantomData<fn() -> (T, W)>,
    }

    impl<'de, T, W> Visitor<'de> for CappedSeqVisitor<T, W>
    where
        W: Deserialize<'de> + Into<Option<T>>,
    {
        type Value = Vec<T>;

        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("a JSON array")
        }

        fn visit_seq<A: SeqAccess<'de>>(
            self,
            mut seq: A,
        ) -> std::result::Result<Self::Value, A::Error> {
            let mut out = Vec::new();
            while let Some(elem) = seq.next_element::<W>()? {
                if let Some(valid) = elem.into() {
                    out.push(valid);
                    if out.len() >= self.max_len {
                        drain_seq(seq)?;
                        break;
                    }
                }
            }
            Ok(out)
        }

        fn visit_unit<E>(self) -> std::result::Result<Self::Value, E> {
            Ok(Vec::new())
        }

        fn visit_none<E>(self) -> std::result::Result<Self::Value, E> {
            Ok(Vec::new())
        }

        fn visit_bool<E: serde::de::Error>(self, v: bool) -> std::result::Result<Self::Value, E> {
            if self.ignore_non_seq {
                Ok(Vec::new())
            } else {
                Err(E::invalid_type(serde::de::Unexpected::Bool(v), &self))
            }
        }

        fn visit_i64<E: serde::de::Error>(self, v: i64) -> std::result::Result<Self::Value, E> {
            if self.ignore_non_seq {
                Ok(Vec::new())
            } else {
                Err(E::invalid_type(serde::de::Unexpected::Signed(v), &self))
            }
        }

        fn visit_u64<E: serde::de::Error>(self, v: u64) -> std::result::Result<Self::Value, E> {
            if self.ignore_non_seq {
                Ok(Vec::new())
            } else {
                Err(E::invalid_type(serde::de::Unexpected::Unsigned(v), &self))
            }
        }

        fn visit_f64<E: serde::de::Error>(self, v: f64) -> std::result::Result<Self::Value, E> {
            if self.ignore_non_seq {
                Ok(Vec::new())
            } else {
                Err(E::invalid_type(serde::de::Unexpected::Float(v), &self))
            }
        }

        fn visit_str<E: serde::de::Error>(self, v: &str) -> std::result::Result<Self::Value, E> {
            if self.ignore_non_seq {
                Ok(Vec::new())
            } else {
                Err(E::invalid_type(serde::de::Unexpected::Str(v), &self))
            }
        }

        fn visit_map<A: MapAccess<'de>>(
            self,
            map: A,
        ) -> std::result::Result<Self::Value, A::Error> {
            if self.ignore_non_seq {
                drain_map(map)?;
                Ok(Vec::new())
            } else {
                Err(serde::de::Error::invalid_type(serde::de::Unexpected::Map, &self))
            }
        }
    }

    d.deserialize_any(CappedSeqVisitor::<T, W> { max_len, ignore_non_seq, _marker: PhantomData })
}

struct CappedTolerantVec<T, W, const MAX: usize>(Vec<T>, PhantomData<fn() -> W>);

impl<'de, T, W, const MAX: usize> Deserialize<'de> for CappedTolerantVec<T, W, MAX>
where
    W: Deserialize<'de> + Into<Option<T>>,
{
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        Ok(Self(de_capped_tolerant_vec::<_, T, W>(d, MAX, true)?, PhantomData))
    }
}

fn de_opt_author<'de, D: Deserializer<'de>>(d: D) -> std::result::Result<Option<String>, D::Error> {
    Ok(TolerantAuthor::deserialize(d)?.0)
}

fn de_capped_authors<'de, D: Deserializer<'de>>(
    d: D,
) -> std::result::Result<Vec<String>, D::Error> {
    de_capped_tolerant_vec::<_, String, TolerantAuthor>(d, MAX_JSON_AUTHORS, true)
}

fn de_capped_items<'de, D: Deserializer<'de>>(
    d: D,
) -> std::result::Result<Vec<RawJsonItem>, D::Error> {
    de_capped_tolerant_vec::<_, RawJsonItem, TolerantItem>(d, MAX_PARSED_FEED_ENTRIES, false)
}

#[derive(Debug, Default, Deserialize)]
struct RawJsonFeed {
    #[serde(default, deserialize_with = "de_opt_text")]
    version: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    title: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    home_page_url: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    feed_url: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    description: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    icon: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    favicon: Option<String>,
    #[serde(default, deserialize_with = "de_opt_text")]
    language: Option<String>,
    #[serde(default, deserialize_with = "de_opt_author")]
    author: Option<String>,
    #[serde(default, deserialize_with = "de_capped_authors")]
    authors: Vec<String>,
    #[serde(default, deserialize_with = "de_capped_items")]
    items: Vec<RawJsonItem>,
}

fn is_valid_json_feed_version(raw: &str) -> bool {
    let trimmed = raw.trim();
    let Some(ver) = trimmed.strip_prefix("https://jsonfeed.org/version/") else {
        return false;
    };
    if ver.is_empty() || ver.len() > 16 {
        return false;
    }
    let mut parts = ver.split('.');
    parts.next() == Some("1")
        && parts.all(|seg| !seg.is_empty() && seg.bytes().all(|b| b.is_ascii_digit()))
}

fn collect_clean_authors(authors: &[String], single_author: Option<&str>) -> Vec<String> {
    let mut out = Vec::new();
    for raw in authors {
        let clean = normalize_plain_text(raw);
        if !clean.is_empty() {
            push_unique_author(&mut out, &clean);
            if out.len() >= MAX_JSON_AUTHORS {
                break;
            }
        }
    }
    if out.is_empty()
        && let Some(raw) = single_author
    {
        let clean = normalize_plain_text(raw);
        if !clean.is_empty() {
            push_unique_author(&mut out, &clean);
        }
    }
    out
}

struct ExtractedJsonAttachments {
    audio: Option<ExtractedEnclosure>,
    video: Option<ExtractedEnclosure>,
    image_fallback: Option<String>,
}

fn extract_json_attachments(
    attachments: &[RawJsonAttachment],
    base_url: Option<&Url>,
) -> ExtractedJsonAttachments {
    let mut audio: Option<ExtractedEnclosure> = None;
    let mut video: Option<ExtractedEnclosure> = None;
    let mut image_fallback: Option<String> = None;

    for att in attachments {
        let Some(raw_url) = att.url.as_deref() else {
            continue;
        };
        let Some(url) = resolve_bounded_public_url(raw_url, base_url) else {
            continue;
        };
        let clean_mime =
            sanitize_mime_opt(att.mime_type.as_deref()).map(|m| m.to_ascii_lowercase());
        let mime_essence =
            clean_mime.as_deref().and_then(|m| m.split(';').next()).map_or("", str::trim);
        if let Some(kind) = classify_enclosure_media(mime_essence, None, &url) {
            let candidate = ExtractedEnclosure {
                url,
                mime_type: clean_mime,
                file_size: att.size_in_bytes,
                duration: att.duration_in_seconds,
                is_primary_enclosure: true,
            };
            match kind {
                EnclosureMediaKind::Audio => {
                    record_enclosure_candidate(&mut audio, candidate, EnclosureMediaKind::Audio);
                }
                EnclosureMediaKind::Video => {
                    record_enclosure_candidate(&mut video, candidate, EnclosureMediaKind::Video);
                }
            }
        } else if mime_essence.starts_with("image/") && image_fallback.is_none() {
            image_fallback = resolve_and_validate_thumbnail_url(url.as_str(), None);
        }
    }

    ExtractedJsonAttachments { audio, video, image_fallback }
}

fn detect_json_podcast(extracted: &[ExtractedJsonAttachments]) -> (bool, bool) {
    let total_items = extracted.len();
    if total_items == 0 {
        return (false, false);
    }
    let mut audio_items = 0usize;
    let mut media_items = 0usize;
    let mut audio_with_duration_items = 0usize;
    for att in extracted {
        if let Some(ref audio) = att.audio {
            audio_items += 1;
            media_items += 1;
            if audio.duration.is_some() {
                audio_with_duration_items += 1;
            }
        } else if att.video.is_some() {
            media_items += 1;
        }
    }
    if media_items == 0 {
        return (false, false);
    }
    let detected =
        audio_items * 2 > total_items && (total_items >= 2 || audio_with_duration_items > 0);
    (detected, true)
}

fn build_json_item(
    item: &RawJsonItem,
    media: ExtractedJsonAttachments,
    feed_base_url: Option<&Url>,
    feed_authors: &[String],
    shared_links: Option<&HashSet<String>>,
) -> ParsedFeedItem {
    let primary_enclosure = media.audio.as_ref().or(media.video.as_ref());
    let enclosure_mime_type = primary_enclosure.and_then(|e| e.mime_type.clone());
    let enclosure_file_size = primary_enclosure.and_then(|e| e.file_size);
    let duration_secs = primary_enclosure
        .and_then(|e| e.duration)
        .or_else(|| media.video.as_ref().and_then(|e| e.duration));
    let audio_url = media.audio.map(|e| e.url);
    let video_url = media.video.map(|e| e.url);

    let guid = item.id.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
    let direct_url =
        item.url.as_deref().and_then(|raw| resolve_bounded_public_url(raw, feed_base_url));
    let external_url =
        item.external_url.as_deref().and_then(|raw| resolve_bounded_public_url(raw, feed_base_url));
    // Resolve relative item artwork and HTML links against the publisher's item URL (or feed
    // base) BEFORE `select_item_link` may substitute an external linkblog or CDN enclosure URL.
    let item_base = direct_url.as_ref().or(feed_base_url);

    let primary_link = direct_url.clone().or_else(|| external_url.clone());
    let fallback_permalink = external_url
        .filter(|ext| primary_link.as_ref() != Some(ext))
        .or_else(|| guid.as_deref().and_then(parse_bounded_public_url));

    let (url, has_shared_url) = select_item_link(
        primary_link.as_ref(),
        fallback_permalink,
        audio_url.as_ref(),
        video_url.as_ref(),
        shared_links,
    );

    let thumbnail_url = item
        .image
        .as_deref()
        .and_then(|raw| resolve_and_validate_thumbnail_url(raw, item_base))
        .or_else(|| {
            item.banner_image
                .as_deref()
                .and_then(|raw| resolve_and_validate_thumbnail_url(raw, item_base))
        })
        .or(media.image_fallback);

    let title = item.title.as_deref().map_or_default(normalize_title_text);
    let published_at = item
        .date_published
        .as_deref()
        .and_then(parse_feed_date)
        .or_else(|| item.date_modified.as_deref().and_then(parse_feed_date));

    let clean_html_body = item
        .content_html
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|raw| HtmlSanitizer::clean_with_base(raw, item_base))
        .filter(|s| !s.trim().is_empty());
    let body = clean_html_body.or_else(|| {
        item.content_text.as_deref().and_then(HtmlSanitizer::format_atom_plain_text_html)
    });
    let summary = item.summary.as_deref().and_then(HtmlSanitizer::format_atom_plain_text_html);
    let description = summary.clone().or_else(|| body.clone()).unwrap_or_default();
    let content_html = body.or(summary);

    let item_authors = collect_clean_authors(&item.authors, item.author.as_deref());
    let authors = if item_authors.is_empty() { feed_authors.to_vec() } else { item_authors };

    let is_short = url.as_ref().is_some_and(|u| {
        is_youtube_host(u.host_str()) && u.as_str().to_ascii_lowercase().contains("/shorts/")
    });

    ParsedFeedItem {
        title,
        url,
        guid,
        authors,
        published_at,
        description,
        content_html,
        thumbnail_url,
        audio_url,
        video_url,
        enclosure_mime_type,
        enclosure_file_size,
        duration_secs,
        chapters: Vec::new(),
        podcastindex_chapter_url: None,
        podcastindex_transcript_url: None,
        podcastindex_transcript_type: None,
        doi: None,
        is_short,
        is_youtube_plain_description: false,
        has_shared_url,
    }
}

pub(super) struct JsonFeedDocumentInfo {
    pub(super) raw_feed_url: Option<String>,
    pub(super) raw_home_page_url: Option<String>,
    pub(super) title: Option<String>,
    pub(super) detected_podcast: bool,
}

struct ValidatedJsonFeed {
    raw: RawJsonFeed,
    declared_feed_url: Option<Url>,
    site_url: Option<Url>,
    extracted_media: Vec<ExtractedJsonAttachments>,
    detected_podcast: bool,
    has_any_media: bool,
    title: Option<String>,
}

fn parse_validated_json_feed(content: &str, feed_url: Option<&Url>) -> Result<ValidatedJsonFeed> {
    let clean = content.strip_prefix('\u{FEFF}').unwrap_or(content).trim();
    if clean.is_empty() {
        bail!("JSON Feed document is empty");
    }
    if clean.len() > MAX_JSON_FEED_BYTES {
        bail!("JSON Feed document exceeds maximum allowed size");
    }
    let raw: RawJsonFeed =
        serde_json::from_str(clean).map_err(|err| anyhow::anyhow!("Invalid JSON Feed: {err}"))?;
    let Some(version) = raw.version.as_deref() else {
        bail!("JSON Feed is missing required 'version' field");
    };
    if !is_valid_json_feed_version(version) {
        bail!("Unsupported JSON Feed version: {version}");
    }

    let declared_feed_url =
        raw.feed_url.as_deref().and_then(|raw_u| resolve_bounded_public_url(raw_u, feed_url));
    let link_base = feed_url.or(declared_feed_url.as_ref());
    let site_url =
        raw.home_page_url.as_deref().and_then(|u| resolve_bounded_public_url(u, link_base));
    let feed_base_url = site_url.as_ref().or(feed_url).or(declared_feed_url.as_ref());

    let extracted_media: Vec<ExtractedJsonAttachments> = raw
        .items
        .iter()
        .map(|item| extract_json_attachments(&item.attachments, feed_base_url))
        .collect();
    let (detected_podcast, has_any_media) = detect_json_podcast(&extracted_media);
    let title = raw.title.as_deref().map(normalize_plain_text).and_then(non_empty_opt);

    Ok(ValidatedJsonFeed {
        raw,
        declared_feed_url,
        site_url,
        extracted_media,
        detected_podcast,
        has_any_media,
        title,
    })
}

pub(super) fn extract_json_feed_document_info(clean: &str) -> Option<JsonFeedDocumentInfo> {
    let parsed = parse_validated_json_feed(clean, None).ok()?;
    Some(JsonFeedDocumentInfo {
        raw_feed_url: parsed.raw.feed_url,
        raw_home_page_url: parsed.raw.home_page_url,
        title: parsed.title,
        detected_podcast: parsed.detected_podcast,
    })
}

/// Parses a JSON Feed 1.0 or 1.1 document into a normalized [`ParsedFeedBatch`].
pub(super) fn parse_json_feed_batch(
    content: &str,
    feed_url: Option<&Url>,
    is_podcast: bool,
) -> Result<ParsedFeedBatch> {
    let ValidatedJsonFeed {
        raw,
        declared_feed_url,
        site_url,
        extracted_media,
        detected_podcast,
        has_any_media,
        title,
    } = parse_validated_json_feed(content, feed_url)?;
    let feed_base_url = site_url.as_ref().or(feed_url).or(declared_feed_url.as_ref());
    let effective_is_podcast = is_podcast || detected_podcast;

    let icon_candidates = [raw.icon.as_deref(), raw.favicon.as_deref()]
        .into_iter()
        .flatten()
        .map(|raw_u| (raw_u, feed_base_url));
    let feed_thumbnail_url = select_feed_icon_from_urls(icon_candidates);
    let episode_fallback_thumbnail_url = [raw.icon.as_deref(), raw.favicon.as_deref()]
        .into_iter()
        .flatten()
        .find_map(|raw_u| resolve_and_validate_thumbnail_url(raw_u, feed_base_url));

    let feed_authors = collect_clean_authors(&raw.authors, raw.author.as_deref());
    let shared_entries = raw.items.iter().flat_map(|item| {
        let direct = item.url.as_deref().and_then(|u| resolve_bounded_public_url(u, feed_base_url));
        let ext = item
            .external_url
            .as_deref()
            .and_then(|u| resolve_bounded_public_url(u, feed_base_url))
            .filter(|e| {
                direct.as_ref().is_none_or(|d| {
                    canonicalize_sync_url(d.as_str()) != canonicalize_sync_url(e.as_str())
                })
            });
        let id = item.id.as_deref();
        [direct, ext].into_iter().filter_map(move |opt| opt.map(|u| (Some(u), id)))
    });
    let shared_links = collect_shared_entry_links(
        shared_entries,
        site_url.as_ref(),
        feed_url.or(declared_feed_url.as_ref()),
        effective_is_podcast || has_any_media,
    );

    let items = raw
        .items
        .iter()
        .zip(extracted_media)
        .map(|(item, media)| {
            build_json_item(
                item,
                media,
                feed_base_url,
                &feed_authors,
                (!shared_links.is_empty()).then_some(&shared_links),
            )
        })
        .collect();

    let description = raw.description.as_deref().map(normalize_plain_text).and_then(non_empty_opt);
    let language = raw.language.as_deref().map(|s| s.trim().to_owned()).and_then(non_empty_opt);

    Ok(ParsedFeedBatch {
        resolved_feed_type: if effective_is_podcast { FeedType::Podcast } else { FeedType::Rss },
        title,
        description,
        language,
        site_url,
        feed_thumbnail_url,
        episode_fallback_thumbnail_url,
        new_feed_url: None,
        items,
    })
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_json_feed_v11_metadata_and_html_text_sanitization() {
        let doc = "\u{FEFF}{
            \"version\": \"https://jsonfeed.org/version/1.1\",
            \"title\": \"  Systems &amp; Compilers  \",
            \"home_page_url\": \"https://systems.example.org/\",
            \"feed_url\": \"https://systems.example.org/feed.json\",
            \"description\": \"Deep dives on compilers.\",
            \"icon\": \"/icon-512.png\",
            \"favicon\": \"/favicon.ico\",
            \"language\": \"en-US\",
            \"items\": [
                {
                    \"id\": \"post-1\",
                    \"url\": \"/posts/1\",
                    \"external_url\": \"https://external.example.com/ref\",
                    \"title\": \"Memory &mdash; <i>Safety</i>\",
                    \"content_html\": \"<p>Safe <a href=\\\"/more\\\">link</a></p><script>alert(1)</script>\",
                    \"summary\": \"Quick summary <Vec<T>>\",
                    \"image\": \"/img/post1.jpg\",
                    \"banner_image\": \"/img/post1-banner.jpg\",
                    \"date_published\": \"2026-05-01T12:30:00Z\"
                },
                {
                    \"id\": 2,
                    \"url\": \"/posts/2\",
                    \"title\": \"Plain Text Fallback\",
                    \"content_html\": \"<script>only_xss()</script>\",
                    \"content_text\": \"Line 1: a < b\\nLine 2\\n\\nPara 2: <script>safe</script>\",
                    \"banner_image\": \"https://cdn.example.org/banner2.webp\",
                    \"date_modified\": \"2026-05-02T08:00:00+02:00\"
                }
            ]
        }";

        let feed_url = Url::parse("https://systems.example.org/feed.json").unwrap();
        let batch = parse_json_feed_batch(doc, Some(&feed_url), false).unwrap();

        assert_eq!(batch.resolved_feed_type, FeedType::Rss);
        assert_eq!(batch.title.as_deref(), Some("Systems & Compilers"));
        assert_eq!(batch.description.as_deref(), Some("Deep dives on compilers."));
        assert_eq!(batch.language.as_deref(), Some("en-US"));
        assert_eq!(batch.site_url.as_ref().map(Url::as_str), Some("https://systems.example.org/"));
        assert_eq!(
            batch.feed_thumbnail_url.as_deref(),
            Some("https://systems.example.org/icon-512.png")
        );
        assert_eq!(batch.new_feed_url, None);
        assert_eq!(batch.items.len(), 2);

        let item0 = &batch.items[0];
        assert_eq!(item0.guid.as_deref(), Some("post-1"));
        assert_eq!(
            item0.url.as_ref().map(Url::as_str),
            Some("https://systems.example.org/posts/1")
        );
        assert_eq!(item0.title, "Memory — <i>Safety</i>");
        assert_eq!(
            item0.published_at.map(crate::UtcDateTime::to_rfc3339_secs),
            Some("2026-05-01T12:30:00Z".to_owned())
        );
        assert!(
            item0.content_html.as_deref().unwrap().contains("https://systems.example.org/more")
        );
        assert!(!item0.content_html.as_deref().unwrap().contains("<script>"));
        assert_eq!(item0.description, "<p>Quick summary &lt;Vec&lt;T&gt;&gt;</p>");
        assert_eq!(
            item0.thumbnail_url.as_deref(),
            Some("https://systems.example.org/img/post1.jpg")
        );

        let item1 = &batch.items[1];
        assert_eq!(item1.guid.as_deref(), Some("2"));
        assert_eq!(
            item1.published_at.map(crate::UtcDateTime::to_rfc3339_secs),
            Some("2026-05-02T06:00:00Z".to_owned())
        );
        assert_eq!(
            item1.content_html.as_deref(),
            Some(
                "<p>Line 1: a &lt; b<br>Line 2</p><p>Para 2: &lt;script&gt;safe&lt;/script&gt;</p>"
            )
        );
        assert_eq!(item1.thumbnail_url.as_deref(), Some("https://cdn.example.org/banner2.webp"));
    }

    #[test]
    fn test_parse_json_feed_author_precedence_and_linkblog_publisher_relative_base() {
        let doc = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "Linkblog",
            "home_page_url": "https://systems.example.org/",
            "author": {"name": "Deprecated Feed Author"},
            "authors": [{"name": "Ada Lovelace"}],
            "items": [
                {
                    "id": "p1",
                    "url": "/posts/1",
                    "title": "V11 Authors Beat Deprecated Author",
                    "author": {"name": "Deprecated Item Author"},
                    "authors": [{"name": "Grace Hopper"}, {"name": "grace hopper"}]
                },
                {
                    "id": "p2",
                    "external_url": "https://linked.example.com/article",
                    "title": "Blank V11 Authors Falls Back To V10",
                    "banner_image": "/img/local-banner2.webp",
                    "authors": [{"name": "   "}],
                    "author": {"name": "Fallback V10 Author"}
                },
                {
                    "id": "p3",
                    "external_url": "https://other.example.com/story",
                    "title": "Inherits Feed V11 Authors And Publisher Base",
                    "content_html": "<p>See <a href=\"/notes/3\">notes</a></p>"
                }
            ]
        }"#;
        let feed_url = Url::parse("https://systems.example.org/feed.json").unwrap();
        let batch = parse_json_feed_batch(doc, Some(&feed_url), false).unwrap();
        assert_eq!(batch.items.len(), 3);

        assert_eq!(batch.items[0].authors, vec!["Grace Hopper"]);
        assert_eq!(batch.items[1].authors, vec!["Fallback V10 Author"]);
        assert_eq!(
            batch.items[1].url.as_ref().map(Url::as_str),
            Some("https://linked.example.com/article")
        );
        assert_eq!(
            batch.items[1].thumbnail_url.as_deref(),
            Some("https://systems.example.org/img/local-banner2.webp")
        );
        assert_eq!(batch.items[2].authors, vec!["Ada Lovelace"]);
        assert!(
            batch.items[2]
                .content_html
                .as_deref()
                .unwrap()
                .contains("https://systems.example.org/notes/3")
        );
    }

    #[test]
    fn test_parse_json_feed_v10_podcast_autodetect_relative_art_and_shared_external_urls() {
        let doc = r#"{
            "version": "https://jsonfeed.org/version/1",
            "title": "Audio Show",
            "home_page_url": "https://pod.example.org/",
            "icon": "https://cdn.example.org/show-cover.jpg",
            "author": { "name": "Host One" },
            "items": [
                {
                    "id": "ep-1",
                    "url": "https://pod.example.org/",
                    "external_url": "https://shared-ext.example.org/show",
                    "title": "Episode 1",
                    "image": "/art/ep1.jpg",
                    "content_text": "Show notes for episode 1",
                    "attachments": [
                        {
                            "url": "https://cdn.example.org/ep1-preview.mp3",
                            "mime_type": "audio/mpeg",
                            "size_in_bytes": 50000000,
                            "duration_in_seconds": 30
                        },
                        {
                            "url": "https://cdn.example.org/ep1-full.mp3",
                            "mime_type": "audio/mpeg",
                            "size_in_bytes": 42000000,
                            "duration_in_seconds": 1825.4
                        }
                    ]
                },
                {
                    "id": "ep-2",
                    "external_url": "https://shared-ext.example.org/show",
                    "title": "Episode 2",
                    "author": { "name": "Guest Host" },
                    "attachments": [
                        {
                            "url": "https://cdn.example.org/ep2.ogg",
                            "mime_type": "audio/ogg",
                            "size_in_bytes": 25000000,
                            "duration_in_seconds": 1500
                        },
                        {
                            "url": "https://cdn.example.org/ep2.m4a",
                            "mime_type": "audio/mp4",
                            "size_in_bytes": 20000000,
                            "duration_in_seconds": 1500
                        }
                    ]
                }
            ]
        }"#;

        let batch = parse_json_feed_batch(doc, None, false).unwrap();
        assert_eq!(batch.resolved_feed_type, FeedType::Podcast);
        assert_eq!(batch.items.len(), 2);

        // Ep 1: shared homepage URL AND shared external_url both bypassed -> falls back to audio_url,
        // while relative image resolves against publisher origin (pod.example.org, NOT cdn.example.org)
        // and longer duration (1825s) beats shorter larger-file preview (30s)
        assert_eq!(
            batch.items[0].url.as_ref().map(Url::as_str),
            Some("https://cdn.example.org/ep1-full.mp3")
        );
        assert!(!batch.items[0].has_shared_url);
        assert_eq!(
            batch.items[0].thumbnail_url.as_deref(),
            Some("https://pod.example.org/art/ep1.jpg")
        );
        assert_eq!(batch.items[0].duration_secs, Some(1_825));
        assert_eq!(batch.items[0].authors, vec!["Host One"]);

        // Ep 2: repeated external_url across distinct IDs is marked shared -> falls back to audio_url;
        // audio/mp4 beats audio/ogg
        assert_eq!(
            batch.items[1].url.as_ref().map(Url::as_str),
            Some("https://cdn.example.org/ep2.m4a")
        );
        assert!(!batch.items[1].has_shared_url);
        assert_eq!(batch.items[1].enclosure_mime_type.as_deref(), Some("audio/mp4"));
        assert_eq!(batch.items[1].authors, vec!["Guest Host"]);
        assert_eq!(
            batch.items[1]
                .effective_thumbnail_url(batch.episode_fallback_thumbnail_url.as_deref())
                .as_deref(),
            Some("https://cdn.example.org/show-cover.jpg")
        );
    }

    #[test]
    fn test_json_feed_negative_podcast_detection_for_occasional_or_single_audio() {
        // 1. Valid public .mp3 on 1 of 3 text posts stays FeedType::Rss
        let narrated_blog = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "Essays",
            "items": [
                {
                    "id": "1",
                    "url": "https://essays.example.org/1",
                    "title": "Narrated Essay",
                    "attachments": [
                        {"url": "https://cdn.essays.example.org/1.mp3", "mime_type": "audio/mpeg", "duration_in_seconds": 600}
                    ]
                },
                {"id": "2", "url": "https://essays.example.org/2", "title": "Text 2"},
                {"id": "3", "url": "https://essays.example.org/3", "title": "Text 3"}
            ]
        }"#;
        assert_eq!(
            parse_json_feed_batch(narrated_blog, None, false).unwrap().resolved_feed_type,
            FeedType::Rss
        );

        // 2. Single-item feed with audio attachment and NO duration_in_seconds stays FeedType::Rss
        let single_no_dur = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "Single Audio Note",
            "items": [
                {
                    "id": "1",
                    "url": "https://notes.example.org/1",
                    "title": "Voice Note",
                    "attachments": [
                        {"url": "https://cdn.notes.example.org/1.mp3", "mime_type": "audio/mpeg", "size_in_bytes": 5000000}
                    ]
                }
            ]
        }"#;
        assert_eq!(
            parse_json_feed_batch(single_no_dur, None, false).unwrap().resolved_feed_type,
            FeedType::Rss
        );
    }

    #[test]
    fn test_json_feed_ssrf_url_bounds_malformed_types_multibyte_and_dos_caps() {
        use std::fmt::Write as _;

        // 1. SSRF and overlong (> MAX_SYNC_URL_LEN) URLs are rejected cleanly
        let overlong_url = format!("https://safe.example.org/{}", "a".repeat(MAX_SYNC_URL_LEN));
        let ssrf_and_long = format!(
            r#"{{
                "version": "https://jsonfeed.org/version/1.1",
                "title": 123,
                "home_page_url": "{overlong_url}",
                "feed_url": "http://127.0.0.1/feed.json",
                "icon": "http://169.254.169.254/icon.png",
                "favicon": "https://user:pass@cdn.example.org/fav.ico",
                "items": [
                    null,
                    42,
                    "not-an-object",
                    {{
                        "id": "{overlong_url}",
                        "url": "{overlong_url}",
                        "external_url": "https://safe.example.org/post/1",
                        "title": "Tolerated After Bad Items",
                        "image": "http://192.168.1.1/secret.jpg",
                        "banner_image": "javascript:alert(1)",
                        "attachments": [
                            null,
                            {{"url": "http://127.0.0.1/evil.mp3", "mime_type": "audio/mpeg"}},
                            {{"url": "{overlong_url}", "mime_type": "audio/mpeg"}},
                            {{"url": "https://safe.example.org/photo.jpg", "mime_type": "image/jpeg"}}
                        ]
                    }}
                ]
            }}"#
        );
        let parsed = parse_json_feed_batch(&ssrf_and_long, None, false).unwrap();
        assert_eq!(parsed.title, None);
        assert_eq!(parsed.site_url, None);
        assert_eq!(parsed.feed_thumbnail_url, None);
        assert_eq!(parsed.items.len(), 1);
        assert_eq!(
            parsed.items[0].url.as_ref().map(Url::as_str),
            Some("https://safe.example.org/post/1")
        );
        assert_eq!(parsed.items[0].audio_url, None);
        assert_eq!(
            parsed.items[0].thumbnail_url.as_deref(),
            Some("https://safe.example.org/photo.jpg")
        );

        // 2. Multibyte UTF-8 strings longer than MAX_JSON_TEXT_BYTES truncate on char boundaries safely
        let emoji_title = "🦀".repeat(MAX_JSON_TEXT_BYTES / 2);
        let emoji_doc = format!(
            r#"{{"version":"https://jsonfeed.org/version/1.1","title":"{emoji_title}","items":[]}}"#
        );
        let emoji_batch = parse_json_feed_batch(&emoji_doc, None, false).unwrap();
        assert!(emoji_batch.title.as_deref().unwrap().len() <= MAX_JSON_TEXT_BYTES);

        // 3. Invalid / spoofed / malformed versions, non-array items, and deep JSON nesting MUST return Err
        let deep_nested = format!("{}{}", "{\"a\":".repeat(200), "1".to_owned() + &"}".repeat(200));
        for bad in [
            "",
            "{}",
            r#"{"title": "JSON Feed"}"#,
            r#"{"version": "http://jsonfeed.org/version/1", "title": "HTTP", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/", "title": "Empty Ver", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/...", "title": "Dots", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/1.", "title": "Trailing Dot", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/1..1", "title": "Double Dot", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/2", "title": "V2", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/1.12345678901234567", "title": "Long", "items": []}"#,
            r#"{"version": "https://jsonfeed.org/version/1.1", "items": "not-an-array"}"#,
            r#"[{"id": 1}]"#,
            "{not valid json",
            &deep_nested,
        ] {
            assert!(
                parse_json_feed_batch(bad, None, false).is_err(),
                "expected Err for invalid JSON Feed: {}",
                &bad[..bad.len().min(80)]
            );
        }

        // 4. Large item fan-out is capped at MAX_PARSED_FEED_ENTRIES (1,000) cleanly
        let mut big = String::from(
            r#"{"version":"https://jsonfeed.org/version/1.1","title":"Big","items":["#,
        );
        for i in 0..1_200 {
            if i > 0 {
                big.push(',');
            }
            let _ = write!(
                big,
                r#"{{"id":"id-{i}","url":"https://example.org/{i}","title":"Item {i}"}}"#
            );
        }
        big.push_str("]}");
        let big_batch = parse_json_feed_batch(&big, None, false).unwrap();
        assert_eq!(big_batch.items.len(), MAX_PARSED_FEED_ENTRIES);
        assert_eq!(big_batch.items[0].title, "Item 0");
    }
}
