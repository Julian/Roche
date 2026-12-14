use roche_core::document_meta::normalize_isbn;

use super::CatalogService;
use crate::{db::EntryIdentifier, service::AppError, util::is_spotify_web_url};

impl CatalogService<'_> {
    /// Parses an explicit CLI `--id` flag (`scheme=value`, `spotify:...`, or `scheme:value`).
    pub fn parse_cli_identifier(raw: &str) -> Result<EntryIdentifier, AppError> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Err(AppError::bad_request("Identifier cannot be empty"));
        }
        if let Some((scheme, val)) = trimmed.split_once('=') {
            let s = scheme.trim();
            let v = val.trim();
            if s.is_empty() || v.is_empty() {
                return Err(AppError::bad_request(format!(
                    "Identifier '{raw}' must have non-empty scheme and value"
                )));
            }
            return Ok(EntryIdentifier { scheme: s.to_owned(), value: v.to_owned() });
        }
        if trimmed.starts_with("spotify:") {
            return Ok(EntryIdentifier { scheme: "spotify".to_owned(), value: trimmed.to_owned() });
        }
        if let Some((scheme, val)) = trimmed.split_once(':')
            && !matches!(scheme.to_ascii_lowercase().as_str(), "http" | "https")
        {
            let s = scheme.trim();
            let v = val.trim();
            if !s.is_empty() && !v.is_empty() {
                return Ok(EntryIdentifier { scheme: s.to_owned(), value: v.to_owned() });
            }
        }
        Err(AppError::bad_request(format!("Identifier '{raw}' must use `scheme=value` format")))
    }

    /// Parses a free-form web/quick-log identifier field (HTTP URL, Spotify URI/URL, `IMDb` `tt...`,
    /// ISBN-10/13, `scheme=value`, `scheme:value`, or bare external ID).
    #[must_use]
    pub fn parse_smart_identifier(raw: Option<&str>) -> (Option<String>, Vec<EntryIdentifier>) {
        let Some(s) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
            return (None, Vec::new());
        };
        if s.starts_with("spotify:") || is_spotify_web_url(s) {
            let url_opt =
                (s.starts_with("https://") || s.starts_with("http://")).then(|| s.to_owned());
            return (
                url_opt,
                vec![EntryIdentifier { scheme: "spotify".to_owned(), value: s.to_owned() }],
            );
        }
        if s.starts_with("https://") || s.starts_with("http://") {
            return (
                Some(s.to_owned()),
                vec![EntryIdentifier { scheme: "url".to_owned(), value: s.to_owned() }],
            );
        }
        if s.starts_with("tt") && s.len() >= 5 && s[2..].chars().all(|c| c.is_ascii_digit()) {
            return (
                None,
                vec![EntryIdentifier { scheme: "imdb".to_owned(), value: s.to_owned() }],
            );
        }
        if let Some(isbn) = normalize_isbn(s) {
            return (None, vec![EntryIdentifier { scheme: "isbn".to_owned(), value: isbn }]);
        }
        if let Some((scheme, val)) = s.split_once('=') {
            let sc = scheme.trim();
            let vl = val.trim();
            if !sc.is_empty() && !vl.is_empty() {
                return (
                    None,
                    vec![EntryIdentifier { scheme: sc.to_owned(), value: vl.to_owned() }],
                );
            }
        }
        if let Some((scheme, val)) = s.split_once(':') {
            let sc = scheme.trim();
            let vl = val.trim();
            if !sc.is_empty() && !vl.is_empty() {
                return (
                    None,
                    vec![EntryIdentifier { scheme: sc.to_owned(), value: vl.to_owned() }],
                );
            }
        }
        (None, vec![EntryIdentifier { scheme: "external".to_owned(), value: s.to_owned() }])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_smart_identifier_recognizes_isbn_variants_via_core_normalizer() {
        for (raw, expected) in [
            ("978-0-306-40615-7", "9780306406157"),
            ("979 10 90636 07 1", "9791090636071"),
            ("0-306-40615-2", "0306406152"),
            ("0-8044-2957-x", "080442957X"),
            ("isbn:978-0-306-40615-7", "9780306406157"),
            ("ISBN-13: 978-0-306-40615-7", "9780306406157"),
        ] {
            let (url, idents) = CatalogService::parse_smart_identifier(Some(raw));
            assert!(url.is_none());
            assert_eq!(
                idents,
                vec![EntryIdentifier { scheme: "isbn".to_owned(), value: expected.to_owned() }]
            );
        }

        // Non-978/979 13-digit numbers are NOT classified as ISBN.
        let (url, idents) = CatalogService::parse_smart_identifier(Some("1234567890123"));
        assert!(url.is_none());
        assert_eq!(
            idents,
            vec![EntryIdentifier {
                scheme: "external".to_owned(),
                value: "1234567890123".to_owned()
            }]
        );

        // Explicit non-ISBN scheme prefixes stay intact.
        let (_, idents) = CatalogService::parse_smart_identifier(Some("openlibrary:OL123M"));
        assert_eq!(
            idents,
            vec![EntryIdentifier { scheme: "openlibrary".to_owned(), value: "OL123M".to_owned() }]
        );
    }
}
