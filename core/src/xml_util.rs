use std::borrow::Cow;

use quick_xml::{
    Reader, XmlVersion,
    escape::unescape,
    events::{BytesRef, BytesStart, BytesText, Event, attributes::Attribute},
};

/// Decodes a `quick_xml` attribute value using XML normalization, falling back to the raw value
/// if entity decoding fails.
#[must_use]
fn attr_value(attr: &Attribute<'_>) -> String {
    attr.normalized_value(XmlVersion::default())
        .map_or_else(|_| attr.value.as_ref().to_owned(), Into::into)
}

/// Iterates over all attributes of `tag` (with checks disabled for HTML/feed leniency), yielding
/// `(key, decoded_value)` pairs.
pub fn iter_attrs<'a>(tag: &'a BytesStart<'a>) -> impl Iterator<Item = (&'a str, String)> + 'a {
    let mut attrs = tag.attributes();
    attrs.with_checks(false);
    attrs.flatten().map(|attr| (attr.key.into_inner(), attr_value(&attr)))
}

/// Finds the first attribute on `tag` whose name matches `name` ASCII-case-insensitively and
/// returns its decoded value.
#[must_use]
pub fn find_attr_ignore_ascii_case(tag: &BytesStart<'_>, name: &str) -> Option<String> {
    iter_attrs(tag).find_map(|(k, v)| k.eq_ignore_ascii_case(name).then_some(v))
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

/// Decodes an XML/HTML text event, falling back to the raw text on invalid/unknown entities.
#[must_use]
pub fn decode_text(text: &BytesText<'_>) -> String {
    unescape(text.as_ref()).map_or_else(|_| text.to_string(), Into::into)
}

/// Decodes an XML/HTML general entity reference (`&...;`), falling back to the raw entity string
/// when the entity is not recognized by `quick_xml::escape::unescape`.
#[must_use]
pub fn decode_entity(entity: &BytesRef<'_>) -> String {
    let raw = format!("&{};", entity.as_ref());
    if let Ok(decoded) = unescape(&raw) {
        return decoded.into_owned();
    }
    raw
}

/// Reads all text, entity, and CDATA content inside an element until its matching `end_tag`.
/// Unknown entities fall back to their raw representation instead of aborting mid-element.
#[must_use]
pub(crate) fn read_element_text(reader: &mut Reader<&[u8]>, end_tag: &str) -> Option<String> {
    let mut out = String::new();
    loop {
        match reader.read_event() {
            Ok(Event::Text(text)) => {
                out.push_str(&decode_text(&text));
            }
            Ok(Event::GeneralRef(entity)) => {
                out.push_str(&decode_entity(&entity));
            }
            Ok(Event::CData(cdata)) => {
                out.push_str(cdata.as_ref());
            }
            Ok(Event::End(tag)) if tag.name().as_ref() == end_tag => break,
            Ok(Event::Eof) | Err(_) => return None,
            _ => {}
        }
    }
    Some(out)
}

/// Resolves XML built-in entities, common HTML named entities, and strict decimal/hex numeric
/// character references (`&#...;`, `&#x...;`, `&#X...;`), rejecting NUL (`&#0;`), leading signs
/// (`&#+65;`), surrogates, and out-of-range scalar values.
///
/// Never expands custom DTD entities (safe against Billion Laughs / XXE).
#[must_use]
pub(crate) fn resolve_entity_name(name: &str) -> Option<Cow<'static, str>> {
    if let Some(xml) = quick_xml::escape::resolve_xml_entity(name) {
        return Some(Cow::Borrowed(xml));
    }
    if let Some(html) = resolve_common_html_entity(name) {
        return Some(Cow::Borrowed(html));
    }
    if let Some(num_body) = name.strip_prefix('#') {
        let code =
            if let Some(hex) = num_body.strip_prefix('x').or_else(|| num_body.strip_prefix('X')) {
                if hex.is_empty() || hex.len() > 6 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return None;
                }
                u32::from_str_radix(hex, 16).ok()?
            } else {
                if num_body.is_empty()
                    || num_body.len() > 7
                    || !num_body.bytes().all(|b| b.is_ascii_digit())
                {
                    return None;
                }
                num_body.parse::<u32>().ok()?
            };
        let ch = char::from_u32(code).filter(|&c| c != '\0')?;
        return Some(Cow::Owned(ch.to_string()));
    }
    None
}

/// Performs a single linear-time pass of XML/HTML entity decoding, leaving unrecognized entities,
/// NUL character references (`&#0;`), and malformed numeric references (`&#+65;`) untouched.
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
        let search_end = (after_amp + 13).min(bytes.len());
        if let Some(rel_semi) = memchr::memchr(b';', &bytes[after_amp..search_end])
            && rel_semi > 0
        {
            let entity_name = &input[after_amp..after_amp + rel_semi];
            if let Some(decoded) = resolve_entity_name(entity_name) {
                out.push_str(&decoded);
                cursor = after_amp + rel_semi + 1;
                continue;
            }
        }
        out.push('&');
        cursor = after_amp;
    }
    out.push_str(&input[cursor..]);
    out
}

fn resolve_common_html_entity(name: &str) -> Option<&'static str> {
    Some(match name {
        "AMP" => "&",
        "LT" => "<",
        "GT" => ">",
        "QUOT" => "\"",
        "nbsp" => "\u{00A0}",
        "mdash" => "\u{2014}",
        "ndash" => "\u{2013}",
        "hellip" => "\u{2026}",
        "lsquo" => "\u{2018}",
        "rsquo" => "\u{2019}",
        "ldquo" => "\u{201C}",
        "rdquo" => "\u{201D}",
        "sbquo" => "\u{201A}",
        "bdquo" => "\u{201E}",
        "laquo" => "\u{00AB}",
        "raquo" => "\u{00BB}",
        "bull" => "\u{2022}",
        "middot" => "\u{00B7}",
        "copy" | "COPY" => "\u{00A9}",
        "reg" | "REG" => "\u{00AE}",
        "trade" => "\u{2122}",
        "sect" => "\u{00A7}",
        "para" => "\u{00B6}",
        "deg" => "\u{00B0}",
        "plusmn" => "\u{00B1}",
        "times" => "\u{00D7}",
        "divide" => "\u{00F7}",
        "euro" => "\u{20AC}",
        "pound" => "\u{00A3}",
        "yen" => "\u{00A5}",
        "cent" => "\u{00A2}",
        "ensp" => "\u{2002}",
        "emsp" => "\u{2003}",
        "thinsp" => "\u{2009}",
        "shy" => "\u{00AD}",
        "zwnj" => "\u{200C}",
        "zwj" => "\u{200D}",
        "larr" => "\u{2190}",
        "rarr" => "\u{2192}",
        "uarr" => "\u{2191}",
        "darr" => "\u{2193}",
        "harr" => "\u{2194}",
        "frac12" => "\u{00BD}",
        "frac14" => "\u{00BC}",
        "frac34" => "\u{00BE}",
        "prime" => "\u{2032}",
        "Prime" => "\u{2033}",
        "minus" => "\u{2212}",
        "le" => "\u{2264}",
        "ge" => "\u{2265}",
        "ne" => "\u{2260}",
        "approx" => "\u{2248}",
        "infin" => "\u{221E}",
        "aacute" => "\u{00E1}",
        "agrave" => "\u{00E0}",
        "acirc" => "\u{00E2}",
        "auml" => "\u{00E4}",
        "aring" => "\u{00E5}",
        "aelig" => "\u{00E6}",
        "ccedil" => "\u{00E7}",
        "eacute" => "\u{00E9}",
        "egrave" => "\u{00E8}",
        "ecirc" => "\u{00EA}",
        "euml" => "\u{00EB}",
        "iacute" => "\u{00ED}",
        "ntilde" => "\u{00F1}",
        "oacute" => "\u{00F3}",
        "ouml" => "\u{00F6}",
        "oslash" => "\u{00F8}",
        "uacute" => "\u{00FA}",
        "uuml" => "\u{00FC}",
        "szlig" => "\u{00DF}",
        "oelig" => "\u{0153}",
        "Auml" => "\u{00C4}",
        "Eacute" => "\u{00C9}",
        "Ouml" => "\u{00D6}",
        "Uuml" => "\u{00DC}",
        _ => return None,
    })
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
}
