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

/// Decodes an XML/HTML text event using full XML + common HTML + strict numeric entity decoding,
/// leaving unrecognized entities and NUL character references untouched.
#[must_use]
pub fn decode_text(text: &BytesText<'_>) -> String {
    decode_html_entities(text.as_ref())
}

/// Decodes an XML/HTML general entity reference (`&...;`) using full XML + common HTML + strict
/// numeric entity resolution, falling back to the raw `&name;` string when unrecognized.
#[must_use]
pub fn decode_entity(entity: &BytesRef<'_>) -> String {
    let name = entity.as_ref();
    resolve_entity_name(name).map_or_else(|| format!("&{name};"), Cow::into_owned)
}

/// Resolves XML built-in entities, common HTML named entities, and strict decimal/hex numeric
/// character references (`&#...;`, `&#x...;`, `&#X...;`), rejecting NUL (`&#0;`), leading signs
/// (`&#+65;`), surrogates, and out-of-range scalar values.
///
/// Uses an O(1) static lookup table instead of `html5ever::tokenizer` because `html5ever` keeps
/// its WHATWG named-entity table private; instantiating a `Tokenizer` per unknown entity would
/// incur heavy allocation overhead (a `DoS` vector on entity-dense text) and decode HTML5 legacy
/// semicolon-less prefixes (e.g. `&notreal;` -> `¬real;`). Full HTML documents already decode
/// the full WHATWG entity set via `crate::html::dom::parse_html_document`.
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
        let search_end = (after_amp + 16).min(bytes.len());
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

#[allow(clippy::too_many_lines)]
fn resolve_common_html_entity(name: &str) -> Option<&'static str> {
    Some(match name {
        // Uppercase XML / HTML aliases
        "AMP" => "&",
        "LT" => "<",
        "GT" => ">",
        "QUOT" => "\"",
        // Spacing & directional marks
        "nbsp" => "\u{00A0}",
        "ensp" => "\u{2002}",
        "emsp" => "\u{2003}",
        "thinsp" => "\u{2009}",
        "hairsp" => "\u{200A}",
        "shy" => "\u{00AD}",
        "zwnj" => "\u{200C}",
        "zwj" => "\u{200D}",
        "lrm" => "\u{200E}",
        "rlm" => "\u{200F}",
        // Punctuation, dashes, quotes & typographic marks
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
        "lsaquo" => "\u{2039}",
        "rsaquo" => "\u{203A}",
        "bull" => "\u{2022}",
        "middot" => "\u{00B7}",
        "dagger" => "\u{2020}",
        "Dagger" => "\u{2021}",
        "permil" => "\u{2030}",
        "frasl" => "\u{2044}",
        "copy" | "COPY" => "\u{00A9}",
        "reg" | "REG" => "\u{00AE}",
        "trade" => "\u{2122}",
        "sect" => "\u{00A7}",
        "para" => "\u{00B6}",
        "iexcl" => "\u{00A1}",
        "iquest" => "\u{00BF}",
        "brvbar" => "\u{00A6}",
        "ordf" => "\u{00AA}",
        "ordm" => "\u{00BA}",
        "macr" => "\u{00AF}",
        "acute" => "\u{00B4}",
        "cedil" => "\u{00B8}",
        "uml" => "\u{00A8}",
        "oline" => "\u{203E}",
        "circ" => "\u{02C6}",
        "tilde" => "\u{02DC}",
        // Currency
        "euro" => "\u{20AC}",
        "pound" => "\u{00A3}",
        "yen" => "\u{00A5}",
        "cent" => "\u{00A2}",
        "curren" => "\u{00A4}",
        // Arrows
        "larr" => "\u{2190}",
        "uarr" => "\u{2191}",
        "rarr" => "\u{2192}",
        "darr" => "\u{2193}",
        "harr" => "\u{2194}",
        "crarr" => "\u{21B5}",
        "lArr" => "\u{21D0}",
        "uArr" => "\u{21D1}",
        "rArr" => "\u{21D2}",
        "dArr" => "\u{21D3}",
        "hArr" => "\u{21D4}",
        // Scientific, fractions, superscripts & mathematical operators
        "deg" => "\u{00B0}",
        "plusmn" => "\u{00B1}",
        "sup1" => "\u{00B9}",
        "sup2" => "\u{00B2}",
        "sup3" => "\u{00B3}",
        "micro" => "\u{00B5}",
        "times" => "\u{00D7}",
        "divide" => "\u{00F7}",
        "frac12" => "\u{00BD}",
        "frac14" => "\u{00BC}",
        "frac34" => "\u{00BE}",
        "prime" => "\u{2032}",
        "Prime" => "\u{2033}",
        "minus" => "\u{2212}",
        "le" => "\u{2264}",
        "ge" => "\u{2265}",
        "ne" => "\u{2260}",
        "approx" | "asymp" => "\u{2248}",
        "equiv" => "\u{2261}",
        "infin" => "\u{221E}",
        "sum" => "\u{2211}",
        "prod" => "\u{220F}",
        "radic" => "\u{221A}",
        "int" => "\u{222B}",
        "part" => "\u{2202}",
        "nabla" => "\u{2207}",
        "forall" => "\u{2200}",
        "exist" => "\u{2203}",
        "empty" => "\u{2205}",
        "isin" => "\u{2208}",
        "notin" => "\u{2209}",
        "ni" => "\u{220B}",
        "cap" => "\u{2229}",
        "cup" => "\u{222A}",
        "sub" => "\u{2282}",
        "sup" => "\u{2283}",
        "nsub" => "\u{2284}",
        "sube" => "\u{2286}",
        "supe" => "\u{2287}",
        "oplus" => "\u{2295}",
        "otimes" => "\u{2297}",
        "perp" => "\u{22A5}",
        "sdot" => "\u{22C5}",
        "lowast" => "\u{2217}",
        "and" => "\u{2227}",
        "or" => "\u{2228}",
        "not" => "\u{00AC}",
        "sim" => "\u{223C}",
        "cong" => "\u{2245}",
        "prop" => "\u{221D}",
        "ang" => "\u{2220}",
        "there4" => "\u{2234}",
        "alefsym" => "\u{2135}",
        "weierp" => "\u{2118}",
        "image" => "\u{2111}",
        "real" => "\u{211C}",
        "lceil" => "\u{2308}",
        "rceil" => "\u{2309}",
        "lfloor" => "\u{230A}",
        "rfloor" => "\u{230B}",
        "lang" => "\u{27E8}",
        "rang" => "\u{27E9}",
        "loz" => "\u{25CA}",
        "spades" => "\u{2660}",
        "clubs" => "\u{2663}",
        "hearts" => "\u{2665}",
        "diams" => "\u{2666}",
        // Greek uppercase
        "Alpha" => "\u{0391}",
        "Beta" => "\u{0392}",
        "Gamma" => "\u{0393}",
        "Delta" => "\u{0394}",
        "Epsilon" => "\u{0395}",
        "Zeta" => "\u{0396}",
        "Eta" => "\u{0397}",
        "Theta" => "\u{0398}",
        "Iota" => "\u{0399}",
        "Kappa" => "\u{039A}",
        "Lambda" => "\u{039B}",
        "Mu" => "\u{039C}",
        "Nu" => "\u{039D}",
        "Xi" => "\u{039E}",
        "Omicron" => "\u{039F}",
        "Pi" => "\u{03A0}",
        "Rho" => "\u{03A1}",
        "Sigma" => "\u{03A3}",
        "Tau" => "\u{03A4}",
        "Upsilon" => "\u{03A5}",
        "Phi" => "\u{03A6}",
        "Chi" => "\u{03A7}",
        "Psi" => "\u{03A8}",
        "Omega" => "\u{03A9}",
        // Greek lowercase & variants
        "alpha" => "\u{03B1}",
        "beta" => "\u{03B2}",
        "gamma" => "\u{03B3}",
        "delta" => "\u{03B4}",
        "epsilon" => "\u{03B5}",
        "zeta" => "\u{03B6}",
        "eta" => "\u{03B7}",
        "theta" => "\u{03B8}",
        "iota" => "\u{03B9}",
        "kappa" => "\u{03BA}",
        "lambda" => "\u{03BB}",
        "mu" => "\u{03BC}",
        "nu" => "\u{03BD}",
        "xi" => "\u{03BE}",
        "omicron" => "\u{03BF}",
        "pi" => "\u{03C0}",
        "rho" => "\u{03C1}",
        "sigmaf" => "\u{03C2}",
        "sigma" => "\u{03C3}",
        "tau" => "\u{03C4}",
        "upsilon" => "\u{03C5}",
        "phi" => "\u{03C6}",
        "chi" => "\u{03C7}",
        "psi" => "\u{03C8}",
        "omega" => "\u{03C9}",
        "thetasym" => "\u{03D1}",
        "upsih" => "\u{03D2}",
        "piv" => "\u{03D6}",
        // Latin-1 & Latin-Extended uppercase
        "Agrave" => "\u{00C0}",
        "Aacute" => "\u{00C1}",
        "Acirc" => "\u{00C2}",
        "Atilde" => "\u{00C3}",
        "Auml" => "\u{00C4}",
        "Aring" => "\u{00C5}",
        "AElig" => "\u{00C6}",
        "Ccedil" => "\u{00C7}",
        "Egrave" => "\u{00C8}",
        "Eacute" => "\u{00C9}",
        "Ecirc" => "\u{00CA}",
        "Euml" => "\u{00CB}",
        "Igrave" => "\u{00CC}",
        "Iacute" => "\u{00CD}",
        "Icirc" => "\u{00CE}",
        "Iuml" => "\u{00CF}",
        "ETH" => "\u{00D0}",
        "Ntilde" => "\u{00D1}",
        "Ograve" => "\u{00D2}",
        "Oacute" => "\u{00D3}",
        "Ocirc" => "\u{00D4}",
        "Otilde" => "\u{00D5}",
        "Ouml" => "\u{00D6}",
        "Oslash" => "\u{00D8}",
        "Ugrave" => "\u{00D9}",
        "Uacute" => "\u{00DA}",
        "Ucirc" => "\u{00DB}",
        "Uuml" => "\u{00DC}",
        "Yacute" => "\u{00DD}",
        "THORN" => "\u{00DE}",
        "OElig" => "\u{0152}",
        "Scaron" => "\u{0160}",
        "Yuml" => "\u{0178}",
        // Latin-1 & Latin-Extended lowercase
        "szlig" => "\u{00DF}",
        "agrave" => "\u{00E0}",
        "aacute" => "\u{00E1}",
        "acirc" => "\u{00E2}",
        "atilde" => "\u{00E3}",
        "auml" => "\u{00E4}",
        "aring" => "\u{00E5}",
        "aelig" => "\u{00E6}",
        "ccedil" => "\u{00E7}",
        "egrave" => "\u{00E8}",
        "eacute" => "\u{00E9}",
        "ecirc" => "\u{00EA}",
        "euml" => "\u{00EB}",
        "igrave" => "\u{00EC}",
        "iacute" => "\u{00ED}",
        "icirc" => "\u{00EE}",
        "iuml" => "\u{00EF}",
        "eth" => "\u{00F0}",
        "ntilde" => "\u{00F1}",
        "ograve" => "\u{00F2}",
        "oacute" => "\u{00F3}",
        "ocirc" => "\u{00F4}",
        "otilde" => "\u{00F5}",
        "ouml" => "\u{00F6}",
        "oslash" => "\u{00F8}",
        "ugrave" => "\u{00F9}",
        "uacute" => "\u{00FA}",
        "ucirc" => "\u{00FB}",
        "uuml" => "\u{00FC}",
        "yacute" => "\u{00FD}",
        "thorn" => "\u{00FE}",
        "yuml" => "\u{00FF}",
        "oelig" => "\u{0153}",
        "scaron" => "\u{0161}",
        "fnof" => "\u{0192}",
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
}
