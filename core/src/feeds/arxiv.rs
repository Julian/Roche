use anyhow::Result;
use chrono::{DateTime, Utc};
use url::Url;

use super::xml_feed::{parse_xml_feed, select_feed_base_link, select_preferred_link};
use crate::{document_meta::normalize_doi, media_urls, url_guard::parse_public_url};

#[derive(Debug, Clone)]
pub struct ArxivFeed {
    pub title: String,
    pub site_url: Option<Url>,
    pub items: Vec<ArxivPaper>,
}

#[derive(Debug, Clone)]
pub struct ArxivPaper {
    pub guid: Option<String>,
    pub title: String,
    pub authors: Vec<String>,
    pub abstract_url: Option<Url>,
    pub published_at: Option<DateTime<Utc>>,
    pub summary: String,
    pub doi: Option<String>,
}

fn normalize_arxiv_site_url(raw: Option<Url>) -> Option<Url> {
    if let Some(url) = raw
        && let Some(host) = url.host_str()
        && !crate::url_guard::is_feed_proxy_host(host)
        && !host.eq_ignore_ascii_case("rss.arxiv.org")
        && !host.eq_ignore_ascii_case("export.arxiv.org")
        && !url.path().starts_with("/rss/")
    {
        return Some(url);
    }
    Url::parse("https://arxiv.org/").ok()
}

pub struct ArxivParser;

impl ArxivParser {
    pub fn parse(content: &str) -> Result<ArxivFeed> {
        Self::parse_with_base(content, None)
    }

    pub fn parse_with_base(content: &str, feed_url: Option<&Url>) -> Result<ArxivFeed> {
        let raw_feed = parse_xml_feed(content, feed_url)?;
        let site_url = normalize_arxiv_site_url(select_preferred_link(&raw_feed.links, feed_url));
        let feed_base_url = select_feed_base_link(&raw_feed.links, feed_url);

        let items = raw_feed
            .entries
            .into_iter()
            .map(|entry| {
                let entry_base = entry.xml_base.as_deref().or(feed_base_url.as_ref());
                let published_at = entry.published_at.or(entry.updated_at);
                let abstract_url = select_preferred_link(&entry.links, entry_base)
                    .map(|url| media_urls::canonical_arxiv_abstract_url(&url).unwrap_or(url))
                    .or_else(|| {
                        entry.guid.as_deref().and_then(media_urls::extract_arxiv_id).and_then(
                            |id| {
                                let versionless = media_urls::strip_arxiv_version(&id);
                                parse_public_url(&format!("https://arxiv.org/abs/{versionless}"))
                                    .ok()
                            },
                        )
                    });
                let title = entry.title.or(entry.media_title).unwrap_or_default();
                let authors = if entry.named_authors.is_empty() {
                    entry.email_authors
                } else {
                    entry.named_authors
                };
                let summary = entry.summary.or(entry.content_html).unwrap_or_default();
                let doi = entry.arxiv_doi.as_deref().and_then(normalize_doi);

                ArxivPaper {
                    guid: entry.guid,
                    title,
                    authors,
                    abstract_url,
                    published_at,
                    summary,
                    doi,
                }
            })
            .collect();

        Ok(ArxivFeed { title: raw_feed.title, site_url, items })
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_extract_arxiv_id() {
        assert_eq!(
            media_urls::extract_arxiv_id("http://arxiv.org/abs/2301.07041"),
            Some("2301.07041".to_string())
        );
    }

    #[test]
    fn test_arxiv_parser_normalizes_rss_site_url_to_https_arxiv_org() {
        let rss_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
            <title>cs.PL updates on arXiv.org</title>
            <link>http://rss.arxiv.org/rss/cs.PL</link>
            <item>
                <title>Type Systems</title>
                <link>https://arxiv.org/abs/2601.00001</link>
                <description>Abstract text</description>
            </item>
        </channel></rss>"#;
        let feed_url = Url::parse("https://rss.arxiv.org/rss/cs.PL").unwrap();
        let parsed = ArxivParser::parse_with_base(rss_xml, Some(&feed_url)).unwrap();
        assert_eq!(parsed.site_url.as_ref().map(Url::as_str), Some("https://arxiv.org/"));

        let atom_no_link = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
            <title>arXiv cs.LG</title>
        </feed>"#;
        let parsed_atom = ArxivParser::parse_with_base(atom_no_link, None).unwrap();
        assert_eq!(parsed_atom.site_url.as_ref().map(Url::as_str), Some("https://arxiv.org/"));
    }

    #[test]
    fn test_arxiv_extract_id_extra_variants() {
        assert_eq!(
            media_urls::extract_arxiv_id("https://arxiv.org/pdf/2301.07041.pdf"),
            Some("2301.07041".to_string())
        );
        assert_eq!(
            media_urls::extract_arxiv_id("http://arxiv.org/abs/2301.07041v2?context=cs"),
            Some("2301.07041v2".to_string())
        );
        assert_eq!(
            media_urls::extract_arxiv_id("oai:arXiv.org:2301.07041v1"),
            Some("2301.07041v1".to_string())
        );
        assert_eq!(
            media_urls::extract_arxiv_id("http://arxiv.org/abs/hep-th/9901001"),
            Some("hep-th/9901001".to_string())
        );
        assert_eq!(media_urls::extract_arxiv_id("2301.07041"), Some("2301.07041".to_string()));
    }

    #[test]
    fn test_parse_arxiv_feed() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns="http://purl.org/rss/1.0/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/">
         <channel rdf:about="http://arxiv.org/rss/cs.LG">
          <title>cs.LG updates on arXiv.org</title>
          <link>http://arxiv.org/rss/cs.LG</link>
          <description>arXiv cs.LG updates</description>
         </channel>
         <item rdf:about="http://arxiv.org/abs/2301.07041">
          <title>Attention Is All You Need</title>
          <link>http://arxiv.org/abs/2301.07041</link>
          <description>Abstract of paper</description>
          <dc:creator>Vaswani, Ashish</dc:creator>
         </item>
        </rdf:RDF>"#;

        let feed = ArxivParser::parse(xml).unwrap();
        assert_eq!(feed.title, "cs.LG updates on arXiv.org");
        assert_eq!(feed.items.len(), 1);
        assert_eq!(feed.items[0].title, "Attention Is All You Need");
        assert_eq!(
            feed.items[0].abstract_url.as_ref().map(Url::as_str),
            Some("https://arxiv.org/abs/2301.07041")
        );
        assert_eq!(feed.items[0].authors, vec!["Vaswani, Ashish"]);
        assert_eq!(feed.items[0].doi, None);
    }

    #[test]
    fn test_parse_arxiv_feed_canonicalizes_http_and_version_suffix() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns="http://purl.org/rss/1.0/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/">
         <channel rdf:about="http://arxiv.org/rss/cs.LG">
          <title>cs.LG updates on arXiv.org</title>
          <link>http://arxiv.org/rss/cs.LG</link>
          <description>arXiv cs.LG updates</description>
         </channel>
         <item rdf:about="http://arxiv.org/abs/2603.11842v1">
          <title>Speculative Decoding</title>
          <link>http://arxiv.org/abs/2603.11842v1</link>
          <description>Abstract</description>
         </item>
         <item rdf:about="http://arxiv.org/abs/hep-th/9901001v2">
          <title>Classic Paper</title>
          <link>http://arxiv.org/abs/hep-th/9901001v2</link>
          <description>Abstract</description>
         </item>
        </rdf:RDF>"#;

        let feed = ArxivParser::parse(xml).unwrap();
        assert_eq!(feed.items.len(), 2);
        assert_eq!(
            feed.items[0].abstract_url.as_ref().map(Url::as_str),
            Some("https://arxiv.org/abs/2603.11842")
        );
        assert_eq!(
            feed.items[1].abstract_url.as_ref().map(Url::as_str),
            Some("https://arxiv.org/abs/hep-th/9901001")
        );
    }

    #[test]
    fn test_parse_arxiv_atom_surfaces_doi_multiple_authors_and_dates() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xmlns:arxiv="http://arxiv.org/schemas/atom">
          <title>ArXiv Query: id_list=2401.11111</title>
          <entry>
            <id>http://arxiv.org/abs/2401.11111v2</id>
            <published>2024-01-10T18:00:00Z</published>
            <updated>2024-01-12T09:00:00Z</updated>
            <title>Sound Empirical Evaluation of Compilers</title>
            <summary>Compiler testing study.</summary>
            <author><name>Ada Lovelace</name></author>
            <author><name>Grace Hopper</name></author>
            <link title="pdf" href="http://arxiv.org/pdf/2401.11111v2" rel="related" type="application/pdf"/>
            <link href="http://arxiv.org/abs/2401.11111v2" rel="alternate" type="text/html"/>
            <arxiv:doi>10.1145/3656400</arxiv:doi>
          </entry>
        </feed>"#;

        let feed = ArxivParser::parse(xml).unwrap();
        assert_eq!(feed.title, "ArXiv Query: id_list=2401.11111");
        assert_eq!(feed.items.len(), 1);
        let paper = &feed.items[0];
        assert_eq!(paper.title, "Sound Empirical Evaluation of Compilers");
        assert_eq!(paper.authors, vec!["Ada Lovelace", "Grace Hopper"]);
        assert_eq!(
            paper.abstract_url.as_ref().map(Url::as_str),
            Some("https://arxiv.org/abs/2401.11111")
        );
        assert_eq!(
            paper.published_at.map(|dt| dt.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
            Some("2024-01-10T18:00:00Z".to_owned())
        );
        assert_eq!(paper.summary, "Compiler testing study.");
        assert_eq!(paper.doi.as_deref(), Some("10.1145/3656400"));
    }

    #[test]
    fn test_parse_arxiv_rss2_and_linkless_atom_id_fallback() {
        let rss2_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/">
          <channel>
            <title>cs.PL updates on arXiv.org</title>
            <link>https://rss.arxiv.org/rss/cs.PL</link>
            <item>
              <title>Linear Types at Scale</title>
              <link>https://arxiv.org/abs/2604.01234</link>
              <guid isPermaLink="false">oai:arXiv.org:2604.01234v1</guid>
              <dc:creator>Grace Hopper</dc:creator>
              <pubDate>Thu, 02 Apr 2026 04:00:00 -0400</pubDate>
              <description>arXiv:2604.01234v1 Announce Type: new Abstract: Linear types study.</description>
            </item>
          </channel>
        </rss>"#;

        let rss2_feed = ArxivParser::parse(rss2_xml).unwrap();
        assert_eq!(rss2_feed.title, "cs.PL updates on arXiv.org");
        assert_eq!(rss2_feed.items.len(), 1);
        assert_eq!(
            rss2_feed.items[0].abstract_url.as_ref().map(Url::as_str),
            Some("https://arxiv.org/abs/2604.01234")
        );
        assert_eq!(rss2_feed.items[0].authors, vec!["Grace Hopper"]);
        assert_eq!(
            rss2_feed.items[0].published_at.map(|d| d.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
            Some("2026-04-02T08:00:00Z".to_owned())
        );

        let linkless_atom = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <entry>
            <id>http://arxiv.org/abs/2401.11111v3</id>
            <title>Linkless Paper</title>
            <summary>Fallback via entry id.</summary>
          </entry>
        </feed>"#;
        let atom_feed = ArxivParser::parse(linkless_atom).unwrap();
        assert_eq!(atom_feed.items.len(), 1);
        assert_eq!(
            atom_feed.items[0].abstract_url.as_ref().map(Url::as_str),
            Some("https://arxiv.org/abs/2401.11111")
        );
    }
}
