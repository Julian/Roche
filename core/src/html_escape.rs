use std::fmt;

/// Zero-allocation `Display` wrapper that HTML-escapes `&`, `<`, `>`, `"`, and `'`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HtmlEscape<'a>(pub &'a str);

impl fmt::Display for HtmlEscape<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        for ch in self.0.chars() {
            match ch {
                '&' => f.write_str("&amp;")?,
                '<' => f.write_str("&lt;")?,
                '>' => f.write_str("&gt;")?,
                '"' => f.write_str("&quot;")?,
                '\'' => f.write_str("&#39;")?,
                other => fmt::Write::write_char(f, other)?,
            }
        }
        Ok(())
    }
}

/// Appends `raw` to `out`, escaping `&`, `<`, `>`, `"`, and `'` for safe HTML text and attributes.
pub fn push_escaped_html(out: &mut String, raw: &str) {
    for ch in raw.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            other => out.push(other),
        }
    }
}

/// Appends `raw` to `out`, escaping `&`, `<`, and `>` for HTML text nodes while keeping quotes
/// unescaped (matching HTML5 text serialization).
pub(crate) fn push_escaped_html_text(out: &mut String, raw: &str) {
    for ch in raw.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            other => out.push(other),
        }
    }
}

/// Returns a newly allocated HTML-escaped copy of `raw`.
#[must_use]
pub fn escape_html(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    push_escaped_html(&mut out, raw);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn escapes_all_five_html_special_chars_consistently() {
        let raw = r#"<a href="https://example.com/?a=1&b='2'">α & β</a>"#;
        let expected = "&lt;a href=&quot;https://example.com/?a=1&amp;b=&#39;2&#39;&quot;&gt;α &amp; β&lt;/a&gt;";
        assert_eq!(escape_html(raw), expected);
        assert_eq!(format!("{}", HtmlEscape(raw)), expected);

        let mut buf = String::from("prefix:");
        push_escaped_html(&mut buf, raw);
        assert_eq!(buf, format!("prefix:{expected}"));
    }

    #[test]
    fn passes_empty_and_plain_text_through_unchanged() {
        assert_eq!(escape_html(""), "");
        assert_eq!(escape_html("plain text 123 — Ω"), "plain text 123 — Ω");
        assert_eq!(format!("{}", HtmlEscape("plain text")), "plain text");
    }
}
