use std::borrow::Cow;

use quick_xml::{
    XmlVersion,
    events::{BytesRef, BytesStart, BytesText, attributes::Attribute},
};

/// Normalizes XML attribute whitespace (`\r\n`, `\r`, `\n`, `\t` -> `' '`) per XML 1.0 §3.3.3.
fn normalize_xml_attr_whitespace(raw: &str) -> Cow<'_, str> {
    if !raw.bytes().any(|b| matches!(b, b'\r' | b'\n' | b'\t')) {
        return Cow::Borrowed(raw);
    }
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            '\r' => {
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                out.push(' ');
            }
            '\n' | '\t' => out.push(' '),
            other => out.push(other),
        }
    }
    Cow::Owned(out)
}

/// Decodes a `quick_xml` attribute value using XML normalization, falling back to XML attribute
/// whitespace normalization plus HTML/XML entity decoding when an attribute contains HTML named
/// entities (e.g. `&mdash;`, `&eacute;`) that `quick_xml` rejects.
#[must_use]
fn attr_value(attr: &Attribute<'_>) -> String {
    attr.normalized_value(XmlVersion::default()).map_or_else(
        |_| {
            let normalized = normalize_xml_attr_whitespace(attr.value.as_ref());
            decode_html_entities(&normalized)
        },
        Into::into,
    )
}

/// Iterates over all attributes of `tag` (with checks disabled for HTML/feed leniency), yielding
/// `(key, decoded_value)` pairs.
pub(crate) fn iter_attrs<'a>(
    tag: &'a BytesStart<'a>,
) -> impl Iterator<Item = (&'a str, String)> + 'a {
    let mut attrs = tag.attributes();
    attrs.with_checks(false);
    attrs.flatten().map(|attr| (attr.key.into_inner(), attr_value(&attr)))
}

/// Finds the first attribute on `tag` whose name matches `name` ASCII-case-insensitively and
/// returns its trimmed value if non-empty.
#[must_use]
pub fn find_non_empty_attr(tag: &BytesStart<'_>, name: &str) -> Option<String> {
    iter_attrs(tag).find_map(|(k, v)| {
        if k.eq_ignore_ascii_case(name) {
            let trimmed = v.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_owned());
            }
        }
        None
    })
}

/// Finds the first non-empty attribute matching `local_name` ASCII-case-insensitively.
///
/// Prefers an exact unprefixed match over a namespace-prefixed attribute (e.g. `id` over
/// `xml:id`).
#[must_use]
pub fn find_non_empty_attr_local(tag: &BytesStart<'_>, local_name: &str) -> Option<String> {
    let mut prefixed_match: Option<String> = None;
    for (k, v) in iter_attrs(tag) {
        let trimmed = v.trim();
        if trimmed.is_empty() {
            continue;
        }
        if k.eq_ignore_ascii_case(local_name) {
            return Some(trimmed.to_owned());
        }
        if prefixed_match.is_none()
            && let Some((_, local)) = k.rsplit_once(':')
            && local.eq_ignore_ascii_case(local_name)
        {
            prefixed_match = Some(trimmed.to_owned());
        }
    }
    prefixed_match
}

/// Decodes an XML/HTML text event using full XML + WHATWG HTML5 named + strict numeric entity
/// decoding, leaving unrecognized entities and NUL character references untouched.
#[must_use]
pub fn decode_text(text: &BytesText<'_>) -> String {
    decode_html_entities(text.as_ref())
}

/// Decodes an XML/HTML general entity reference (`&...;`) using full XML + WHATWG HTML5 named +
/// strict numeric entity resolution, falling back to the raw `&name;` string when unrecognized.
#[must_use]
pub fn decode_entity(entity: &BytesRef<'_>) -> String {
    let name = entity.as_ref();
    resolve_entity_name(name).map_or_else(|| format!("&{name};"), Cow::into_owned)
}

/// Resolves XML built-in entities, WHATWG HTML5 named entities, and strict decimal/hex numeric
/// character references (`&#...;`, `&#x...;`, `&#X...;`), rejecting NUL (`&#0;`), leading signs
/// (`&#+65;`), surrogates, and out-of-range scalar values.
///
/// Uses a fast-path XML lookup plus binary search over `::html_escape::NAMED_ENTITIES` (the
/// sorted WHATWG HTML5 semicolon-terminated named-entity table) instead of `html5ever::tokenizer`
/// so named entity resolution stays allocation-free and never decodes legacy semicolon-less
/// prefixes (e.g. `&notreal;` -> `¬real;`).
///
/// Never expands custom DTD entities (safe against Billion Laughs / XXE).
#[must_use]
pub(crate) fn resolve_entity_name(name: &str) -> Option<Cow<'static, str>> {
    if let Some(xml) = quick_xml::escape::resolve_xml_entity(name) {
        return Some(Cow::Borrowed(xml));
    }
    if let Ok(idx) =
        ::html_escape::NAMED_ENTITIES.binary_search_by(|&(k, _)| k.cmp(name.as_bytes()))
        && let Some(&(_, value)) = ::html_escape::NAMED_ENTITIES.get(idx)
    {
        return Some(Cow::Borrowed(value));
    }
    if let Some(num_body) = name.strip_prefix('#') {
        let code =
            if let Some(hex) = num_body.strip_prefix('x').or_else(|| num_body.strip_prefix('X')) {
                if hex.is_empty() || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return None;
                }
                let trimmed = hex.trim_start_matches('0');
                if trimmed.is_empty() || trimmed.len() > 6 {
                    return None;
                }
                u32::from_str_radix(trimmed, 16).ok()?
            } else {
                if num_body.is_empty() || !num_body.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                let trimmed = num_body.trim_start_matches('0');
                if trimmed.is_empty() || trimmed.len() > 7 {
                    return None;
                }
                trimmed.parse::<u32>().ok()?
            };
        let ch = char::from_u32(code).filter(|&c| c != '\0')?;
        return Some(Cow::Owned(ch.to_string()));
    }
    None
}

/// Performs a single linear-time pass of XML/HTML entity decoding.
///
/// Leaves unrecognized entities, unterminated entities, NUL character references (`&#0;`), and
/// malformed numeric references (`&#+65;`) untouched.
#[must_use]
pub fn decode_html_entities(input: &str) -> String {
    if !input.contains('&') {
        return input.to_owned();
    }
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut cursor = 0usize;
    while let Some(rel_amp) = memchr::memchr(b'&', &bytes[cursor..]) {
        let amp = cursor + rel_amp;
        out.push_str(&input[cursor..amp]);
        let after_amp = amp + 1;
        let Some(rel_delim) = memchr::memchr2(b'&', b';', &bytes[after_amp..]) else {
            out.push_str(&input[amp..]);
            return out;
        };
        let delim = after_amp + rel_delim;
        if bytes[delim] == b';' {
            if rel_delim > 0
                && let Some(decoded) = resolve_entity_name(&input[after_amp..delim])
            {
                out.push_str(&decoded);
            } else {
                out.push_str(&input[amp..=delim]);
            }
            cursor = delim + 1;
        } else {
            // Encountered another `&` before `;`: emit literal text up to the next `&`.
            out.push_str(&input[amp..delim]);
            cursor = delim;
        }
    }
    out.push_str(&input[cursor..]);
    out
}

const fn is_xml_name_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.' | b':')
}

fn skip_xml_comment(bytes: &[u8], start: usize) -> Option<usize> {
    if !bytes.get(start..)?.starts_with(b"<!--") {
        return None;
    }
    let mut pos = start + 4;
    while pos + 2 < bytes.len() {
        if bytes[pos] == b'-' && bytes[pos + 1] == b'-' && bytes[pos + 2] == b'>' {
            return Some(pos + 3);
        }
        pos += 1;
    }
    Some(bytes.len())
}

fn skip_quoted_literal(bytes: &[u8], start: usize) -> Option<usize> {
    let quote = *bytes.get(start)?;
    if quote != b'"' && quote != b'\'' {
        return None;
    }
    let mut pos = start + 1;
    while pos < bytes.len() {
        if bytes[pos] == quote {
            return Some(pos + 1);
        }
        pos += 1;
    }
    Some(bytes.len())
}

fn entity_decl_is_external(bytes: &[u8], start: usize) -> (bool, usize) {
    let mut i = start;
    // Skip optional `%` parameter-entity marker and whitespace before the entity name.
    while i < bytes.len() && bytes[i].is_ascii_whitespace() {
        i += 1;
    }
    if bytes.get(i) == Some(&b'%') {
        i += 1;
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
    }
    // Skip the entity name itself so `<!ENTITY system "ok">` is never misclassified.
    while i < bytes.len() && is_xml_name_char(bytes[i]) {
        i += 1;
    }
    while i < bytes.len() {
        if let Some(after_comment) = skip_xml_comment(bytes, i) {
            i = after_comment;
            continue;
        }
        if let Some(after_quote) = skip_quoted_literal(bytes, i) {
            i = after_quote;
            continue;
        }
        if bytes[i] == b'>' {
            return (false, i + 1);
        }
        if is_xml_name_char(bytes[i]) {
            let tok_start = i;
            while i < bytes.len() && is_xml_name_char(bytes[i]) {
                i += 1;
            }
            let tok = &bytes[tok_start..i];
            if tok.eq_ignore_ascii_case(b"system") || tok.eq_ignore_ascii_case(b"public") {
                return (true, i);
            }
            continue;
        }
        i += 1;
    }
    (false, i)
}

/// Returns `true` if a `<!DOCTYPE ...>` body references an external DTD subset via `SYSTEM` or
/// declares an external XML entity (`<!ENTITY ... SYSTEM|PUBLIC ...>`, outside comments and
/// quoted literals).
///
/// Legacy `<!DOCTYPE rss PUBLIC ...>` declarations (such as RSS 0.91) and harmless internal
/// entities (`<!ENTITY lol "lol">`, `<!ENTITY system "ok">`) are allowed.
#[must_use]
pub(crate) fn doctype_contains_external_entity(doctype: &str) -> bool {
    let bytes = doctype.as_bytes();
    let mut i = 0;
    let mut in_internal_subset = false;
    let mut header_token_count = 0usize;

    while i < bytes.len() {
        if let Some(after_comment) = skip_xml_comment(bytes, i) {
            i = after_comment;
            continue;
        }
        if let Some(after_quote) = skip_quoted_literal(bytes, i) {
            i = after_quote;
            continue;
        }

        if !in_internal_subset {
            if bytes[i] == b'[' {
                in_internal_subset = true;
                i += 1;
                continue;
            }
            if is_xml_name_char(bytes[i]) {
                let tok_start = i;
                while i < bytes.len() && is_xml_name_char(bytes[i]) {
                    i += 1;
                }
                let tok = &bytes[tok_start..i];
                // Token 0 is the root element name (`rss`, `feed`); token 1 is `SYSTEM` or `PUBLIC`.
                if header_token_count == 1 && tok.eq_ignore_ascii_case(b"system") {
                    return true;
                }
                header_token_count += 1;
                continue;
            }
            i += 1;
            continue;
        }

        if bytes[i] == b']' {
            in_internal_subset = false;
            i += 1;
            continue;
        }
        let rest = &bytes[i..];
        if rest.len() >= 8
            && rest[..8].eq_ignore_ascii_case(b"<!entity")
            && rest.get(8).is_some_and(|&b| b.is_ascii_whitespace() || b == b'%')
        {
            let (is_external, next_i) = entity_decl_is_external(bytes, i + 8);
            if is_external {
                return true;
            }
            i = next_i;
            continue;
        }
        i += 1;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_doctype_contains_external_entity() {
        assert!(doctype_contains_external_entity(
            r#"rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]"#
        ));
        assert!(doctype_contains_external_entity(
            r#"feed [<!entity ext public "-//W3C//ENTITIES//EN" "http://127.0.0.1/x">]"#
        ));
        assert!(doctype_contains_external_entity(
            r#"rss [<!ENTITY % pe SYSTEM "http://evil.example/dtd">]"#
        ));
        assert!(doctype_contains_external_entity(r#"rss SYSTEM "http://evil.example/ext.dtd""#));
        assert!(!doctype_contains_external_entity(r#"rss [<!ENTITY lol "lol">]"#));
        assert!(!doctype_contains_external_entity(r#"rss [<!ENTITY note "SYSTEM PUBLIC">]"#));
        assert!(!doctype_contains_external_entity(r#"rss [<!ENTITY system "ok">]"#));
        assert!(!doctype_contains_external_entity(r#"rss [<!ENTITY foo-SYSTEM "ok">]"#));
        assert!(!doctype_contains_external_entity(
            r#"rss [<!-- <!ENTITY xxe SYSTEM "file:///etc/passwd"> -->]"#
        ));
        assert!(!doctype_contains_external_entity(
            r#"rss PUBLIC "-//Netscape Communications//DTD RSS 0.91//EN" "http://my.netscape.com/publish/formats/rss-0.91.dtd""#
        ));
    }

    #[test]
    fn test_decode_html_entities_blocks_nul_and_plus_and_decodes_full_table() {
        // NUL references and signed numeric references must remain unexpanded (no NUL injection).
        assert_eq!(decode_html_entities("a&#0;b&#x0;c&#x0000;d"), "a&#0;b&#x0;c&#x0000;d");
        assert!(!decode_html_entities("&#0;&#x0;").contains('\0'));
        assert_eq!(decode_html_entities("&#+65;&#x+41;&#-1;"), "&#+65;&#x+41;&#-1;");

        // Uppercase HTML aliases, European accents, currency, math/arrows, spacing.
        assert_eq!(
            decode_html_entities("&AMP; &LT; &GT; &QUOT; &COPY; &REG;"),
            "& < > \" \u{00A9} \u{00AE}"
        );
        assert_eq!(
            decode_html_entities(
                "Caf&eacute; &uuml;ber &ouml; &aring; &ccedil; &ntilde; &szlig; &euro;10 &minus; 5 &rarr; &infin;"
            ),
            "Caf\u{00E9} \u{00FC}ber \u{00F6} \u{00E5} \u{00E7} \u{00F1} \u{00DF} \u{20AC}10 \u{2212} 5 \u{2192} \u{221E}"
        );
        assert_eq!(
            decode_html_entities("Writing &amp; Thinking &#x27;OK&#39;"),
            "Writing & Thinking 'OK'"
        );
    }

    #[test]
    fn test_decode_html_entities_greek_latin_scientific_and_xml_helpers() {
        // Greek uppercase, lowercase & variants
        assert_eq!(
            decode_html_entities(
                "&alpha;-synuclein &beta;&gamma;&delta;&epsilon;&theta;&lambda;&mu;&pi;&sigma;&sigmaf;&phi;&psi;&omega; &Gamma;&Delta;&Theta;&Lambda;&Pi;&Sigma;&Phi;&Psi;&Omega; &thetasym;&upsih;&piv;"
            ),
            "α-synuclein βγδεθλμπσςφψω ΓΔΘΛΠΣΦΨΩ ϑϒϖ"
        );
        // Latin-1 / Latin-Extended additions
        assert_eq!(
            decode_html_entities(
                "&Aacute;&Agrave;&Acirc;&Atilde;&Aring;&AElig;&Ccedil;&Egrave;&Ecirc;&Euml;&Iacute;&Igrave;&Icirc;&Iuml;&ETH;&eth;&Ntilde;&Oacute;&Ograve;&Ocirc;&Otilde;&Oslash;&OElig;&Uacute;&Ugrave;&Ucirc;&Yacute;&yacute;&yuml;&Yuml;&THORN;&thorn;&Scaron;&scaron;&fnof;"
            ),
            "ÁÀÂÃÅÆÇÈÊËÍÌÎÏÐðÑÓÒÔÕØŒÚÙÛÝýÿŸÞþŠšƒ"
        );
        // Scientific, mathematical, arrows & typographic entities
        assert_eq!(
            decode_html_entities(
                "10&sup2;&micro;m &dagger;&Dagger; &permil; &lsaquo;&rsaquo; &asymp;&equiv;&sum;&prod;&radic;&int;&part;&nabla;&forall;&exist;&empty;&isin;&notin;&cap;&cup;&sub;&sup;&sube;&supe;&oplus;&otimes;&perp;&sdot;&and;&or;&not;&sim;&cong;&prop;&ang;&there4;&lArr;&rArr;&hArr;&alefsym;&weierp;&image;&real;"
            ),
            "10²µm †‡ ‰ ‹› ≈≡∑∏√∫∂∇∀∃∅∈∉∩∪⊂⊃⊆⊇⊕⊗⊥⋅∧∨¬∼≅∝∠∴⇐⇒⇔ℵ℘ℑℜ"
        );
        // Unknown / malformed entities stay literal
        assert_eq!(decode_html_entities("&notreal; &alpha"), "&notreal; &alpha");

        // `decode_entity`, `decode_text`, and `find_non_empty_attr` resolve HTML entities too.
        let mut reader = quick_xml::Reader::from_str(
            r#"<outline title="Caf&eacute; &amp; &alpha;-synuclein &mdash; Notes"/>"#,
        );
        if let Ok(quick_xml::events::Event::Empty(tag)) = reader.read_event() {
            assert_eq!(
                find_non_empty_attr(&tag, "title").as_deref(),
                Some("Café & α-synuclein — Notes")
            );
        } else {
            panic!("expected empty outline tag");
        }
        assert_eq!(decode_text(&BytesText::from_escaped("x &le; &pi; &amp; &#0;")), "x ≤ π & &#0;");
        assert_eq!(decode_entity(&BytesRef::new("alpha")), "α");
        assert_eq!(decode_entity(&BytesRef::new("unknown_ent")), "&unknown_ent;");
        // HTML5 angle brackets (`&lang;`/`&rang;`) and leading-zero numeric entities.
        assert_eq!(decode_html_entities("&lang;x, y&rang;"), "⟨x, y⟩");
        assert_eq!(
            decode_html_entities("&#0000000065; &#x00000042; &#000; &#x00;"),
            "A B &#000; &#x00;"
        );
    }

    #[test]
    fn test_decode_html_entities_extended_whatwg_and_invariants() {
        // Extended WHATWG HTML5 named entities beyond the old hand-maintained subset:
        // math/symbols, long entity names (>16 chars), multi-codepoint entities, Latin-Ext/Cyrillic.
        assert_eq!(decode_html_entities("&nexists; &therefore; &clubs;"), "∄ ∴ ♣");
        assert_eq!(
            decode_html_entities(
                "&CounterClockwiseContourIntegral; &DoubleLongLeftRightArrow; &NegativeVeryThinSpace;"
            ),
            "\u{2233} \u{27FA} \u{200B}"
        );
        assert_eq!(
            decode_html_entities("&NotEqualTilde; &acE;"),
            "\u{2242}\u{0338} \u{223E}\u{0333}"
        );
        assert_eq!(
            decode_html_entities("&Amacr;&amacr;&Ccaron;&Dstrok;&Lstrok;&Acy;&YAcy;"),
            "\u{0100}\u{0101}\u{010C}\u{0110}\u{0141}\u{0410}\u{042F}"
        );
        assert_eq!(decode_entity(&BytesRef::new("nexists")), "∄");
        assert_eq!(decode_entity(&BytesRef::new("CounterClockwiseContourIntegral")), "\u{2233}");

        // Single-pass invariant: never double-decode.
        assert_eq!(
            decode_html_entities("&amp;lt; &amp;amp; &amp;#39; &amp;eacute;"),
            "&lt; &amp; &#39; &eacute;"
        );

        // Semicolon-terminated only: query strings, dangling `&`, empty `&;`, adjacent `&`.
        assert_eq!(decode_html_entities("?a=1&copy=2&reg=3"), "?a=1&copy=2&reg=3");
        assert_eq!(decode_html_entities("& &; &&amp; &foo&amp;"), "& &; && &foo&");

        // Reject NUL, surrogates, out-of-range, overflow, and signed numeric refs.
        assert_eq!(
            decode_html_entities("&#0; &#x0; &#x0000; &#000; &#xD800; &#x110000; &#99999999;"),
            "&#0; &#x0; &#x0000; &#000; &#xD800; &#x110000; &#99999999;"
        );

        // Multibyte UTF-8 inside/around entity-like spans must never panic.
        assert_eq!(
            decode_html_entities(
                "A &0123456789\u{2014}end &日本語; &amp; &quot;Bj\u{00f6}rk&quot; &日本語テスト文字列"
            ),
            "A &0123456789\u{2014}end &日本語; & \"Bj\u{00f6}rk\" &日本語テスト文字列"
        );
    }
}
