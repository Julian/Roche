use url::Url;

use super::{
    clean_non_placeholder_title,
    json_feed::extract_json_feed_document_info,
    non_empty_opt,
    rss::{analyze_podcast_feed_signals, extract_entry_media},
    subscription_url::{
        FeedSubscriptionSchemeKind, is_feed_subscription_wrapper_url,
        unwrap_feed_subscription_url_with_kind,
    },
    xml_feed::{RawXmlLink, parse_xml_feed, select_feed_base_link, select_preferred_link},
};
use crate::{
    classify::infer_feed_type,
    domain::FeedType,
    url_guard::{MAX_SYNC_URL_LEN, parse_public_url, resolve_public_url},
};

/// Maximum document byte length accepted by [`extract_feed_document_subscription_target`] (5 MiB).
pub const MAX_FEED_DOCUMENT_TARGET_BYTES: usize = 5 * 1024 * 1024;
/// Upper bound on raw URL/wrapper length before attempting wrapper unwrapping.
/// Covers `https://podcasts.google.com/feed/` + max 4096-byte base64 payload + short query params.
const MAX_RAW_WRAPPER_URL_LEN: usize = 4_200;

const FEED_SELF_MIME_TYPES: [&str; 8] = [
    "application/rss+xml",
    "application/atom+xml",
    "application/rdf+xml",
    "application/feed+json",
    "application/xml",
    "text/xml",
    "text/rss+xml",
    "text/atom+xml",
];

/// Validated public HTTP(S) subscription target extracted from a local/downloaded RSS, Atom, RDF,
/// or JSON Feed document.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FeedDocumentSubscriptionTarget {
    pub url: String,
    pub is_direct_feed_url: bool,
    pub title: Option<String>,
    pub feed_type: FeedType,
}

fn finalize_public_target_url(mut url: Url) -> Option<Url> {
    url.set_fragment(None);
    if url.as_str().len() > MAX_SYNC_URL_LEN || is_feed_subscription_wrapper_url(&url) {
        return None;
    }
    Some(url)
}

fn resolve_valid_target_url(
    raw: &str,
    base: Option<&Url>,
) -> Option<(Url, Option<FeedSubscriptionSchemeKind>)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_RAW_WRAPPER_URL_LEN {
        return None;
    }
    if let Some((unwrapped, kind)) = unwrap_feed_subscription_url_with_kind(trimmed) {
        let parsed = parse_public_url(&unwrapped).ok()?;
        return finalize_public_target_url(parsed).map(|u| (u, Some(kind)));
    }
    if trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let resolved = resolve_public_url(trimmed, base)?;
    if let Some((unwrapped, kind)) = unwrap_feed_subscription_url_with_kind(resolved.as_str()) {
        let parsed = parse_public_url(&unwrapped).ok()?;
        return finalize_public_target_url(parsed).map(|u| (u, Some(kind)));
    }
    finalize_public_target_url(resolved).map(|u| (u, None))
}

fn is_self_rel(link: &RawXmlLink) -> bool {
    link.rel
        .as_deref()
        .is_some_and(|rel| rel.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("self")))
}

fn has_feed_self_mime(link: &RawXmlLink) -> bool {
    let Some(raw_mime) = link.media_type.as_deref() else {
        return false;
    };
    let essence = raw_mime.split(';').next().unwrap_or(raw_mime).trim();
    FEED_SELF_MIME_TYPES.iter().any(|allowed| essence.eq_ignore_ascii_case(allowed))
}

fn has_blank_mime(link: &RawXmlLink) -> bool {
    link.media_type.as_deref().is_none_or(|raw_mime| raw_mime.trim().is_empty())
}

fn select_xml_self_link(
    links: &[RawXmlLink],
    site_url: Option<&Url>,
) -> Option<(Url, Option<FeedSubscriptionSchemeKind>)> {
    let resolve_link = |link: &RawXmlLink| {
        let effective_base = link.xml_base.as_deref().or(site_url);
        resolve_valid_target_url(&link.href, effective_base)
    };
    links
        .iter()
        .filter(|link| is_self_rel(link) && has_feed_self_mime(link))
        .find_map(resolve_link)
        .or_else(|| {
            links
                .iter()
                .filter(|link| is_self_rel(link) && has_blank_mime(link))
                .find_map(resolve_link)
        })
        .or_else(|| links.iter().filter(|link| is_self_rel(link)).find_map(resolve_link))
}

fn resolve_document_feed_type(
    target_url: &Url,
    is_direct_feed_url: bool,
    detected_podcast: bool,
    wrapper_kind: Option<FeedSubscriptionSchemeKind>,
) -> FeedType {
    let inferred = infer_feed_type(target_url);
    if matches!(inferred, FeedType::Youtube | FeedType::Arxiv) {
        return inferred;
    }
    if detected_podcast
        || wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast)
        || (is_direct_feed_url && inferred == FeedType::Podcast)
    {
        return FeedType::Podcast;
    }
    FeedType::Rss
}

fn extract_json_feed_target(clean: &str) -> Option<FeedDocumentSubscriptionTarget> {
    let info = extract_json_feed_document_info(clean)?;
    let home_candidate =
        info.raw_home_page_url.as_deref().and_then(|u| resolve_valid_target_url(u, None));
    let feed_candidate = info
        .raw_feed_url
        .as_deref()
        .and_then(|u| resolve_valid_target_url(u, home_candidate.as_ref().map(|(url, _)| url)));
    let resolved_home_url = home_candidate.as_ref().map(|(url, _)| url.clone()).or_else(|| {
        let (feed_url, _) = feed_candidate.as_ref()?;
        info.raw_home_page_url
            .as_deref()
            .and_then(|u| resolve_valid_target_url(u, Some(feed_url)))
            .map(|(url, _)| url)
    });

    let (target_url, wrapper_kind, is_direct_feed_url) = match (feed_candidate, &home_candidate) {
        (Some((url, kind)), _) => (url, kind, true),
        (None, Some((url, kind))) => (url.clone(), *kind, kind.is_some()),
        (None, None) => return None,
    };

    let feed_type = resolve_document_feed_type(
        &target_url,
        is_direct_feed_url,
        info.detected_podcast,
        wrapper_kind,
    );
    let secondary_url = resolved_home_url.as_ref().map_or(target_url.as_str(), Url::as_str);
    let title =
        clean_non_placeholder_title(info.title.as_deref(), target_url.as_str(), secondary_url);
    Some(FeedDocumentSubscriptionTarget {
        url: target_url.into(),
        is_direct_feed_url,
        title,
        feed_type,
    })
}

fn extract_xml_feed_target(clean: &str) -> Option<FeedDocumentSubscriptionTarget> {
    let raw_feed = parse_xml_feed(clean, None).ok()?;
    let raw_site_url = select_preferred_link(&raw_feed.links, None);
    let site_url = raw_site_url.and_then(finalize_public_target_url);

    let (target_url, wrapper_kind, is_direct_feed_url) = if let Some((self_url, kind)) =
        select_xml_self_link(&raw_feed.links, site_url.as_ref())
    {
        (self_url, kind, true)
    } else if let Some(ref home_url) = site_url {
        (home_url.clone(), None, false)
    } else if let Some((new_url, kind)) =
        raw_feed.itunes_new_feed_url.as_deref().and_then(|raw| resolve_valid_target_url(raw, None))
    {
        (new_url, kind, true)
    } else {
        return None;
    };

    let feed_base_url =
        select_feed_base_link(&raw_feed.links, is_direct_feed_url.then_some(&target_url));
    let extracted_media: Vec<_> = raw_feed
        .entries
        .iter()
        .map(|entry| {
            let entry_base = entry.xml_base.as_deref().or(feed_base_url.as_ref());
            extract_entry_media(entry, entry_base)
        })
        .collect();
    let (detected_podcast, _) = analyze_podcast_feed_signals(&raw_feed, &extracted_media);

    let feed_type =
        resolve_document_feed_type(&target_url, is_direct_feed_url, detected_podcast, wrapper_kind);
    let raw_title = non_empty_opt(raw_feed.title);
    let secondary_url = site_url.as_ref().map_or(target_url.as_str(), Url::as_str);
    let title =
        clean_non_placeholder_title(raw_title.as_deref(), target_url.as_str(), secondary_url);

    Some(FeedDocumentSubscriptionTarget {
        url: target_url.into(),
        is_direct_feed_url,
        title,
        feed_type,
    })
}

/// Extracts a validated public HTTP(S) subscription target from a feed document.
///
/// Supports downloaded or local RSS, Atom, RDF, and JSON Feed documents (such as XML feeds
/// opened via Android `ACTION_VIEW` on a `content://` URI).
///
/// Rejects empty, oversized (`> 5 MiB`), non-feed (HTML, OPML, arbitrary JSON), private/loopback,
/// credentialed, and un-unwrappable subscription-wrapper targets.
#[must_use]
pub fn extract_feed_document_subscription_target(
    content: &str,
) -> Option<FeedDocumentSubscriptionTarget> {
    if content.len() > MAX_FEED_DOCUMENT_TARGET_BYTES {
        return None;
    }
    let clean = content.strip_prefix('\u{FEFF}').unwrap_or(content).trim();
    if clean.is_empty() {
        return None;
    }
    if clean.starts_with('{') {
        extract_json_feed_target(clean)
    } else {
        extract_xml_feed_target(clean)
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn extracts_vsi_podcast_rss_self_link_and_atom_hub_filtering() {
        let vsi_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:atom="http://www.w3.org/2005/Atom"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>The Very Short Introductions Podcast</title>
            <atom:link href="https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
                       rel="self" type="application/rss+xml"/>
            <link>https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/</link>
            <itunes:category text="Education"/>
            <itunes:explicit>false</itunes:explicit>
            <item>
              <title>Ep 1</title>
              <link>https://oxfordacademic.blubrry.net/ep1</link>
              <enclosure url="https://media.blubrry.com/vsi/ep1.mp3" type="audio/mpeg" length="12345"/>
              <itunes:duration>15:00</itunes:duration>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(vsi_rss),
            Some(FeedDocumentSubscriptionTarget {
                url:
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
                        .to_owned(),
                is_direct_feed_url: true,
                title: Some("The Very Short Introductions Podcast".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        // Atom feed with `rel="hub"` before `rel="self"` ignores `rel="hub"` and prefers feed MIME.
        let atom_with_hub = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Systems Engineering Notes</title>
          <link rel="hub" href="https://pubsubhubbub.appspot.com/"/>
          <link rel="self" href="https://blog.example.com/untyped-self"/>
          <link rel="self" type="application/atom+xml" href="https://blog.example.com/atom.xml"/>
          <link rel="alternate" type="text/html" href="https://blog.example.com/"/>
        </feed>"#;
        assert_eq!(
            extract_feed_document_subscription_target(atom_with_hub),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://blog.example.com/atom.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("Systems Engineering Notes".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        // YouTube Atom XML with `rel="self"` classifies as FeedType::Youtube.
        let yt_atom = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
          <link rel="self" href="https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"/>
          <title>3Blue1Brown</title>
          <link rel="alternate" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw"/>
        </feed>"#;
        assert_eq!(
            extract_feed_document_subscription_target(yt_atom),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
                    .to_owned(),
                is_direct_feed_url: true,
                title: Some("3Blue1Brown".to_owned()),
                feed_type: FeedType::Youtube,
            })
        );
    }

    #[test]
    fn handles_homepage_fallback_ssrf_self_links_and_itunes_new_feed_url_priority() {
        // RSS without `rel="self"` falls back to `<link>` homepage with `is_direct_feed_url=false`.
        let rss_home_only = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>Minimal Blog</title>
            <link>https://minimal.example.com/</link>
          </channel>
        </rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(rss_home_only),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://minimal.example.com/".to_owned(),
                is_direct_feed_url: false,
                title: Some("Minimal Blog".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        // Private/credentialed `rel="self"` is rejected and falls back to safe public `<link>`.
        let rss_private_self_public_home = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom">
          <channel>
            <title>Safe Fallback</title>
            <atom:link rel="self" type="application/rss+xml" href="http://127.0.0.1/feed.xml"/>
            <atom:link rel="self" type="application/rss+xml" href="https://user:pass@example.com/feed.xml"/>
            <link>https://safe.example.com/</link>
          </channel>
        </rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(rss_private_self_public_home),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://safe.example.com/".to_owned(),
                is_direct_feed_url: false,
                title: Some("Safe Fallback".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        // All-private links yield None.
        let rss_all_private = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom">
          <channel>
            <title>Internal Only</title>
            <atom:link rel="self" href="http://127.0.0.1/feed.xml"/>
            <link>http://192.168.1.50/</link>
          </channel>
        </rss>"#;
        assert_eq!(extract_feed_document_subscription_target(rss_all_private), None);

        // `<itunes:new-feed-url>`: prefers `rel="self"` when present, uses `<itunes:new-feed-url>`
        // when neither `rel="self"` nor `<link>` is present.
        let rss_self_beats_new = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:atom="http://www.w3.org/2005/Atom"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Migrating Show</title>
            <atom:link rel="self" type="application/rss+xml" href="https://old.example.com/rss.xml"/>
            <itunes:new-feed-url>https://new.example.com/rss.xml</itunes:new-feed-url>
            <itunes:category text="Tech"/>
            <itunes:explicit>false</itunes:explicit>
          </channel>
        </rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(rss_self_beats_new),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://old.example.com/rss.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("Migrating Show".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        let rss_new_feed_only = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Moved Show</title>
            <itunes:new-feed-url>https://new.example.com/pod.xml</itunes:new-feed-url>
            <itunes:category text="Tech"/>
            <itunes:explicit>false</itunes:explicit>
          </channel>
        </rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(rss_new_feed_only),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://new.example.com/pod.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("Moved Show".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );
    }

    #[test]
    fn extracts_json_feed_targets_and_rejects_non_feed_or_oversized_documents() {
        let json_with_feed_url = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "JSON Essays",
            "home_page_url": "https://jsonblog.example.com/",
            "feed_url": "https://jsonblog.example.com/feed.json",
            "items": []
        }"#;
        assert_eq!(
            extract_feed_document_subscription_target(json_with_feed_url),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://jsonblog.example.com/feed.json".to_owned(),
                is_direct_feed_url: true,
                title: Some("JSON Essays".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        let json_home_only = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "Home Only JSON",
            "home_page_url": "https://homeonly.example.com/",
            "items": []
        }"#;
        assert_eq!(
            extract_feed_document_subscription_target(json_home_only),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://homeonly.example.com/".to_owned(),
                is_direct_feed_url: false,
                title: Some("Home Only JSON".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        // Private `feed_url` falls back to safe `home_page_url`, and private-only returns None.
        let json_private_feed_public_home = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "JSON Pod",
            "feed_url": "http://127.0.0.1/feed.json",
            "home_page_url": "https://podjson.example.com/",
            "items": [
                {
                    "id": "1",
                    "title": "Ep 1",
                    "attachments": [
                        {"url": "https://cdn.example.com/ep1.mp3", "mime_type": "audio/mpeg", "duration_in_seconds": 600}
                    ]
                }
            ]
        }"#;
        assert_eq!(
            extract_feed_document_subscription_target(json_private_feed_public_home),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://podjson.example.com/".to_owned(),
                is_direct_feed_url: false,
                title: Some("JSON Pod".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        let json_all_private = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "Private",
            "feed_url": "http://127.0.0.1/feed.json",
            "items": []
        }"#;
        assert_eq!(extract_feed_document_subscription_target(json_all_private), None);

        // Non-feed XML/HTML/OPML/JSON, empty, and oversized (>5 MiB) documents return None.
        let oversized = " ".repeat(MAX_FEED_DOCUMENT_TARGET_BYTES + 1);
        for non_feed in [
            "",
            "   ",
            "<!DOCTYPE html><html><head><title>Page</title></head><body>Hi</body></html>",
            r#"<opml version="2.0"><body><outline xmlUrl="https://example.com/rss.xml"/></body></opml>"#,
            r#"{"title": "Not a JSON Feed"}"#,
            "<not valid xml",
            oversized.as_str(),
        ] {
            assert_eq!(
                extract_feed_document_subscription_target(non_feed),
                None,
                "expected None for non-feed input (len={})",
                non_feed.len()
            );
        }
    }

    #[test]
    fn handles_bom_relative_resolution_self_mime_priority_and_rdf() {
        let bom_xml = "\u{FEFF}  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\
            <rss version=\"2.0\" xmlns:atom=\"http://www.w3.org/2005/Atom\">\
              <channel><title>BOM Feed</title>\
                <atom:link rel=\"self\" href=\"/feed.xml\" type=\"application/rss+xml\"/>\
                <link>https://bom.example.com/</link>\
              </channel></rss>";
        assert_eq!(
            extract_feed_document_subscription_target(bom_xml),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://bom.example.com/feed.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("BOM Feed".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        let bom_json = "\u{FEFF} \n{\"version\":\"https://jsonfeed.org/version/1.1\",\
            \"title\":\"https://rel.example.com/\",\"home_page_url\":\"/\",\
            \"feed_url\":\"https://rel.example.com/feed.json\",\"items\":[]}";
        assert_eq!(
            extract_feed_document_subscription_target(bom_json),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://rel.example.com/feed.json".to_owned(),
                is_direct_feed_url: true,
                title: None, // placeholder title matches relative home_page_url resolved against feed_url
                feed_type: FeedType::Rss,
            })
        );

        let json_rel_feed = r#"{"version":"https://jsonfeed.org/version/1.1","title":"Rel Feed",
            "home_page_url":"https://relfeed.example.com/blog/","feed_url":"feed.json","items":[]}"#;
        assert_eq!(
            extract_feed_document_subscription_target(json_rel_feed),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://relfeed.example.com/blog/feed.json".to_owned(),
                is_direct_feed_url: true,
                title: Some("Rel Feed".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        // Relative rel="self" resolved via xml:base; private xml:base rejected.
        let xml_base_atom = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xml:base="https://base.example.com/news/">
          <title>XML Base Feed</title>
          <link rel="replies" href="https://base.example.com/replies.xml"/>
          <link rel="self" type="text/html" href="index.html"/>
          <link rel="self" href="atom.xml"/>
        </feed>"#;
        assert_eq!(
            extract_feed_document_subscription_target(xml_base_atom),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://base.example.com/news/atom.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("XML Base Feed".to_owned()),
                feed_type: FeedType::Rss,
            })
        );

        let private_xml_base = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xml:base="http://127.0.0.1/">
          <title>Private Base</title>
          <link rel="self" href="feed.xml"/>
        </feed>"#;
        assert_eq!(extract_feed_document_subscription_target(private_xml_base), None);

        // RDF 1.0 document support.
        let rdf_doc = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns="http://purl.org/rss/1.0/">
          <channel rdf:about="https://rdf.example.com/rss.rdf">
            <title>RDF Journal</title>
            <link>https://rdf.example.com/</link>
          </channel>
        </rdf:RDF>"#;
        assert_eq!(
            extract_feed_document_subscription_target(rdf_doc),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://rdf.example.com/".to_owned(),
                is_direct_feed_url: false,
                title: Some("RDF Journal".to_owned()),
                feed_type: FeedType::Rss,
            })
        );
    }

    #[test]
    fn unwraps_and_rejects_wrappers_across_self_json_and_new_feed_url() {
        let gp_b64 = "aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8";
        let rss_gp_self = format!(
            r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
                <title>VSI</title>
                <atom:link rel="self" href="https://podcasts.google.com/feed/{gp_b64}?sa=X"/>
            </channel></rss>"#
        );
        assert_eq!(
            extract_feed_document_subscription_target(&rss_gp_self),
            Some(FeedDocumentSubscriptionTarget {
                url:
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
                        .to_owned(),
                is_direct_feed_url: true,
                title: Some("VSI".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        let rss_soa_self = r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
            <title>SOA Show</title>
            <atom:link rel="self" href="https://subscribeonandroid.com/feeds.example.com/soa.xml"/>
        </channel></rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(rss_soa_self),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://feeds.example.com/soa.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("SOA Show".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        // Zero-item <itunes:new-feed-url> wrapper stub preserves FeedType::Podcast.
        let pcast_stub = r#"<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel><title>Moved Pod</title>
                <itunes:new-feed-url>pcast://feeds.example.com/moved.xml#frag</itunes:new-feed-url>
            </channel></rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(pcast_stub),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://feeds.example.com/moved.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("Moved Pod".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        // JSON Feed wrapper in feed_url and home_page_url (unwrapped home_page_url is direct).
        let json_wrapper_feed = r#"{"version":"https://jsonfeed.org/version/1.1","title":"Pod",
            "feed_url":"pcast://feeds.example.com/json-pod.xml","items":[]}"#;
        assert_eq!(
            extract_feed_document_subscription_target(json_wrapper_feed),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://feeds.example.com/json-pod.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("Pod".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );
        let json_wrapper_home = r#"{"version":"https://jsonfeed.org/version/1.1","title":"Pod",
            "home_page_url":"pcast://feeds.example.com/home-pod.xml","items":[]}"#;
        assert_eq!(
            extract_feed_document_subscription_target(json_wrapper_home),
            Some(FeedDocumentSubscriptionTarget {
                url: "https://feeds.example.com/home-pod.xml".to_owned(),
                is_direct_feed_url: true,
                title: Some("Pod".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );

        // Malformed wrapper URLs rejected everywhere.
        for bad_wrapper in ["https://podcasts.google.com/feed/", "https://subscribeonandroid.com/"]
        {
            let xml = format!(
                r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"
                    xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
                    <atom:link rel="self" href="{bad_wrapper}"/>
                    <itunes:new-feed-url>{bad_wrapper}</itunes:new-feed-url>
                </channel></rss>"#
            );
            assert_eq!(extract_feed_document_subscription_target(&xml), None);
            let json = format!(
                r#"{{"version":"https://jsonfeed.org/version/1.1","feed_url":"{bad_wrapper}","items":[]}}"#
            );
            assert_eq!(extract_feed_document_subscription_target(&json), None);
        }
    }

    #[test]
    fn enforces_security_placeholders_fragments_oversized_urls_and_youtube_arxiv_types() {
        // XXE DOCTYPE rejected.
        let xxe_rss = r#"<?xml version="1.0"?>
        <!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
        <rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
          <title>&xxe;</title>
          <atom:link rel="self" href="https://example.com/feed.xml"/>
        </channel></rss>"#;
        assert_eq!(extract_feed_document_subscription_target(xxe_rss), None);

        // Placeholder titles stripped to None; fragment stripped from URL.
        for placeholder in ["Share link", "Untitled", "https://example.com/feed.xml"] {
            let rss = format!(
                r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
                    <title>{placeholder}</title>
                    <atom:link rel="self" href="https://example.com/feed.xml#section"/>
                </channel></rss>"#
            );
            assert_eq!(
                extract_feed_document_subscription_target(&rss),
                Some(FeedDocumentSubscriptionTarget {
                    url: "https://example.com/feed.xml".to_owned(),
                    is_direct_feed_url: true,
                    title: None,
                    feed_type: FeedType::Rss,
                })
            );
        }

        // Oversized URL (> MAX_SYNC_URL_LEN) and pre-unwrap oversized href (> MAX_RAW_WRAPPER_URL_LEN) rejected.
        let long_path = "a".repeat(MAX_SYNC_URL_LEN + 10);
        let long_url_rss = format!(
            r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
                <atom:link rel="self" href="https://example.com/{long_path}"/>
            </channel></rss>"#
        );
        assert_eq!(extract_feed_document_subscription_target(&long_url_rss), None);
        let huge_wrapper = "A".repeat(MAX_RAW_WRAPPER_URL_LEN + 50);
        let huge_wrapper_rss = format!(
            r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
                <atom:link rel="self" href="https://podcasts.google.com/feed/{huge_wrapper}"/>
            </channel></rss>"#
        );
        assert_eq!(extract_feed_document_subscription_target(&huge_wrapper_rss), None);

        // arXiv direct feed, arXiv & YouTube without rel="self", and YouTube-linked podcast.
        let arxiv_direct = r#"<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel>
            <title>cs.AI updates</title>
            <atom:link rel="self" href="https://rss.arxiv.org/rss/cs.AI"/>
        </channel></rss>"#;
        assert_eq!(
            extract_feed_document_subscription_target(arxiv_direct).unwrap().feed_type,
            FeedType::Arxiv
        );

        let arxiv_home_only = r#"<rss version="2.0"><channel>
            <title>arXiv cs.AI</title>
            <link>https://arxiv.org/list/cs.AI/recent</link>
        </channel></rss>"#;
        let arxiv_home = extract_feed_document_subscription_target(arxiv_home_only).unwrap();
        assert!(!arxiv_home.is_direct_feed_url);
        assert_eq!(arxiv_home.feed_type, FeedType::Arxiv);

        let yt_home_podcast = r#"<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
            <title>Video Channel</title>
            <link>https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw</link>
            <itunes:category text="Science"/><itunes:explicit>false</itunes:explicit>
        </channel></rss>"#;
        let yt_home = extract_feed_document_subscription_target(yt_home_podcast).unwrap();
        assert!(!yt_home.is_direct_feed_url);
        assert_eq!(yt_home.feed_type, FeedType::Youtube);
    }
}
