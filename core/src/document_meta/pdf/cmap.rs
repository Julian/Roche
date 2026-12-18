use std::collections::HashMap;

use super::{
    encoding::decode_winansi_byte,
    preflight::{is_pdf_delimiter, skip_ws_and_comments},
};
use crate::pdf_fonts::PdfFontKind;

const MAX_CMAP_TOKENS: usize = 65_536;
const MAX_HEX_BYTES: usize = 64;
const MAX_CODESPACE_RANGES: usize = 64;
const MAX_BFRANGE_SPAN: u32 = 1_024;
const MAX_CMAP_ENTRIES: usize = 16_384;

/// A single `begincodespacerange` rectangular byte range (ISO 32000-1 §9.7.6.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct CodespaceRange {
    len: u8,
    low: [u8; 4],
    high: [u8; 4],
}

impl CodespaceRange {
    fn from_bounds(low_bytes: &[u8], high_bytes: &[u8]) -> Option<Self> {
        let byte_len = low_bytes.len();
        if byte_len != high_bytes.len() || !(1..=4).contains(&byte_len) {
            return None;
        }
        if low_bytes.iter().zip(high_bytes).any(|(lo, hi)| lo > hi) {
            return None;
        }
        let mut low = [0_u8; 4];
        let mut high = [0_u8; 4];
        low[..byte_len].copy_from_slice(low_bytes);
        high[..byte_len].copy_from_slice(high_bytes);
        let len = u8::try_from(byte_len).ok()?;
        Some(Self { len, low, high })
    }

    fn matches(&self, slice: &[u8]) -> bool {
        let len = usize::from(self.len);
        if slice.len() < len {
            return false;
        }
        for i in 0..len {
            if !(self.low[i]..=self.high[i]).contains(&slice[i]) {
                return false;
            }
        }
        true
    }
}

/// Parsed PDF `/ToUnicode` `CMap` supporting `begincodespacerange` byte-width rules, `beginbfchar`,
/// and both scalar and array forms of `beginbfrange`.
#[derive(Debug, Default, Clone)]
pub(super) struct ToUnicodeCMap {
    codespaces: Vec<CodespaceRange>,
    mappings: HashMap<(u8, u32), String>,
    width_mask: u8,
}

impl ToUnicodeCMap {
    /// Parses a decoded `/ToUnicode` `CMap` stream into codespace rules and code-to-Unicode mappings.
    pub(super) fn parse(data: &[u8]) -> Self {
        let mut cursor = CMapCursor::new(data);
        let mut cmap = Self::default();

        while let Some(tok) = cursor.next_token() {
            match tok {
                CMapToken::BeginCodespaceRange => cmap.parse_codespace_section(&mut cursor),
                CMapToken::BeginBfChar => cmap.parse_bfchar_section(&mut cursor),
                CMapToken::BeginBfRange => cmap.parse_bfrange_section(&mut cursor),
                _ => {}
            }
        }

        cmap
    }

    pub(super) fn is_empty(&self) -> bool {
        self.mappings.is_empty()
    }

    fn insert_mapping(&mut self, byte_len: u8, code: u32, unicode: String) {
        if !(1..=4).contains(&byte_len) {
            return;
        }
        let key = (byte_len, code);
        // Allow later `bfchar` entries to override earlier `bfrange` defaults while keeping
        // total map cardinality strictly capped at `MAX_CMAP_ENTRIES`.
        if self.mappings.contains_key(&key) || self.mappings.len() < MAX_CMAP_ENTRIES {
            self.width_mask |= 1_u8 << byte_len;
            self.mappings.insert(key, unicode);
        }
    }

    fn parse_codespace_section(&mut self, cursor: &mut CMapCursor<'_>) {
        while let Some(tok) = cursor.next_token() {
            match tok {
                CMapToken::EndCodespaceRange => return,
                CMapToken::BeginCodespaceRange
                | CMapToken::BeginBfChar
                | CMapToken::BeginBfRange => {
                    cursor.put_back(tok);
                    return;
                }
                CMapToken::Hex { buf: lo_buf, len: lo_len } => {
                    let Some(next) = cursor.next_token() else {
                        return;
                    };
                    if let CMapToken::Hex { buf: hi_buf, len: hi_len } = next {
                        if self.codespaces.len() < MAX_CODESPACE_RANGES
                            && let Some(range) =
                                CodespaceRange::from_bounds(&lo_buf[..lo_len], &hi_buf[..hi_len])
                        {
                            self.codespaces.push(range);
                        }
                    } else {
                        cursor.put_back(next);
                    }
                }
                _ => {}
            }
        }
    }

    fn parse_bfchar_section(&mut self, cursor: &mut CMapCursor<'_>) {
        while let Some(tok) = cursor.next_token() {
            match tok {
                CMapToken::EndBfChar => return,
                CMapToken::BeginCodespaceRange
                | CMapToken::BeginBfChar
                | CMapToken::BeginBfRange => {
                    cursor.put_back(tok);
                    return;
                }
                CMapToken::Hex { buf: src_buf, len: src_len } => {
                    let Some(next) = cursor.next_token() else {
                        return;
                    };
                    if let CMapToken::Hex { buf: dst_buf, len: dst_len } = next {
                        if let (Some((byte_len, code)), Some(unicode)) = (
                            bytes_to_code(&src_buf[..src_len]),
                            decode_cmap_utf16be(&dst_buf[..dst_len]),
                        ) {
                            self.insert_mapping(byte_len, code, unicode);
                        }
                    } else {
                        cursor.put_back(next);
                    }
                }
                _ => {}
            }
        }
    }

    fn parse_bfrange_section(&mut self, cursor: &mut CMapCursor<'_>) {
        while let Some(tok) = cursor.next_token() {
            match tok {
                CMapToken::EndBfRange => return,
                CMapToken::BeginCodespaceRange
                | CMapToken::BeginBfChar
                | CMapToken::BeginBfRange => {
                    cursor.put_back(tok);
                    return;
                }
                CMapToken::Hex { buf: start_buf, len: start_len } => {
                    let Some(tok2) = cursor.next_token() else {
                        return;
                    };
                    let CMapToken::Hex { buf: end_buf, len: end_len } = tok2 else {
                        cursor.put_back(tok2);
                        continue;
                    };
                    let bounds = parse_bfrange_bounds(&start_buf[..start_len], &end_buf[..end_len]);
                    let Some(tok3) = cursor.next_token() else {
                        return;
                    };
                    match tok3 {
                        CMapToken::ArrayStart => self.parse_bfrange_array(cursor, bounds),
                        CMapToken::Hex { buf: base_buf, len: base_len } => {
                            if let Some((byte_len, start_code, end_code)) = bounds {
                                self.expand_scalar_bfrange(
                                    byte_len,
                                    start_code,
                                    end_code,
                                    &base_buf[..base_len],
                                );
                            }
                        }
                        other => cursor.put_back(other),
                    }
                }
                _ => {}
            }
        }
    }

    fn parse_bfrange_array(&mut self, cursor: &mut CMapCursor<'_>, bounds: Option<(u8, u32, u32)>) {
        let mut offset = 0_u32;
        while let Some(tok) = cursor.next_token() {
            match tok {
                CMapToken::ArrayEnd => return,
                CMapToken::EndBfRange
                | CMapToken::BeginCodespaceRange
                | CMapToken::BeginBfChar
                | CMapToken::BeginBfRange => {
                    cursor.put_back(tok);
                    return;
                }
                CMapToken::Hex { buf, len } => {
                    if let Some((byte_len, start_code, end_code)) = bounds
                        && offset <= MAX_BFRANGE_SPAN
                        && let Some(code) = start_code.checked_add(offset)
                        && code <= end_code
                        && let Some(unicode) = decode_cmap_utf16be(&buf[..len])
                    {
                        self.insert_mapping(byte_len, code, unicode);
                    }
                    offset = offset.saturating_add(1);
                }
                _ => {}
            }
        }
    }

    fn expand_scalar_bfrange(
        &mut self,
        byte_len: u8,
        start_code: u32,
        end_code: u32,
        base_dst: &[u8],
    ) {
        if base_dst.len() < 2 || !base_dst.len().is_multiple_of(2) {
            return;
        }
        let mut units: Vec<u16> =
            base_dst.as_chunks::<2>().0.iter().map(|c| u16::from_be_bytes(*c)).collect();
        let Some(&base_last) = units.last() else {
            return;
        };
        let span = (end_code - start_code).min(MAX_BFRANGE_SPAN);
        for offset in 0..=span {
            let Ok(offset_u16) = u16::try_from(offset) else {
                break;
            };
            let Some(next_last) = base_last.checked_add(offset_u16) else {
                break;
            };
            if let Some(last) = units.last_mut() {
                *last = next_last;
            }
            if let Ok(raw_unicode) =
                char::decode_utf16(units.iter().copied()).collect::<Result<String, _>>()
            {
                let unicode: String = raw_unicode.chars().filter(|&c| c != '\0').collect();
                if !unicode.is_empty() {
                    self.insert_mapping(byte_len, start_code + offset, unicode);
                }
            }
        }
    }

    /// Decodes a content-stream string byte slice according to this `CMap`'s codespace rules and
    /// `bfchar`/`bfrange` mappings, falling back to `font_kind` TeX/WinAnsi decoding where unmapped.
    pub(super) fn decode_bytes(&self, bytes: &[u8], font_kind: PdfFontKind) -> String {
        if self.mappings.is_empty() {
            return decode_single_byte_stream(bytes, font_kind);
        }

        if !self.codespaces.is_empty() {
            return self.decode_with_codespaces(bytes, font_kind);
        }

        // No explicit `begincodespacerange`: infer byte width from parsed `bfchar`/`bfrange` codes.
        if self.width_mask == (1_u8 << 2) && bytes.len() >= 2 && bytes.len().is_multiple_of(2) {
            let mut out = String::with_capacity(bytes.len() / 2);
            let mut hits = 0usize;
            for pair in bytes.as_chunks::<2>().0 {
                let code = u32::from(u16::from_be_bytes(*pair));
                if let Some(mapped) = self.mappings.get(&(2, code)) {
                    out.push_str(mapped);
                    hits += 1;
                }
            }
            if hits * 2 >= bytes.len() / 2 {
                return out;
            }
            return decode_single_byte_stream(bytes, font_kind);
        }

        if self.width_mask == (1_u8 << 1) {
            let mut out = String::with_capacity(bytes.len());
            for &b in bytes {
                self.push_single_byte(&mut out, b, font_kind);
            }
            return out;
        }

        self.decode_mixed_inferred(bytes, font_kind)
    }

    fn decode_with_codespaces(&self, bytes: &[u8], font_kind: PdfFontKind) -> String {
        let mut out = String::with_capacity(bytes.len());
        let mut pos = 0usize;

        while pos < bytes.len() {
            let rest = &bytes[pos..];
            if let Some(range) = self.codespaces.iter().find(|r| r.matches(rest)) {
                let len = usize::from(range.len);
                if range.len == 1 {
                    self.push_single_byte(&mut out, rest[0], font_kind);
                } else if let Some((byte_len, code)) = bytes_to_code(&rest[..len])
                    && let Some(mapped) = self.mappings.get(&(byte_len, code))
                {
                    out.push_str(mapped);
                }
                pos += len;
            } else {
                self.push_single_byte(&mut out, rest[0], font_kind);
                pos += 1;
            }
        }

        out
    }

    fn decode_mixed_inferred(&self, bytes: &[u8], font_kind: PdfFontKind) -> String {
        let mut out = String::with_capacity(bytes.len());
        let mut pos = 0usize;

        while pos < bytes.len() {
            let mut matched = false;
            for width in (1_u8..=4).rev() {
                if (self.width_mask & (1_u8 << width)) == 0 {
                    continue;
                }
                let w = usize::from(width);
                if pos + w <= bytes.len()
                    && let Some((_, code)) = bytes_to_code(&bytes[pos..pos + w])
                    && let Some(mapped) = self.mappings.get(&(width, code))
                {
                    out.push_str(mapped);
                    pos += w;
                    matched = true;
                    break;
                }
            }
            if !matched {
                push_single_byte_fallback(&mut out, bytes[pos], font_kind);
                pos += 1;
            }
        }

        out
    }

    fn push_single_byte(&self, out: &mut String, b: u8, font_kind: PdfFontKind) {
        if let Some(mapped) = self.mappings.get(&(1, u32::from(b))) {
            out.push_str(mapped);
        } else {
            push_single_byte_fallback(out, b, font_kind);
        }
    }
}

/// Decodes a content-stream text byte slice using an optional font-scoped `/ToUnicode` `CMap`,
/// TeX `OT1`/`CMMI`/`CMSY` ligature & math symbol tables, and `WinAnsiEncoding`.
pub(super) fn decode_content_bytes(
    bytes: &[u8],
    cmap: Option<&ToUnicodeCMap>,
    font_kind: PdfFontKind,
) -> String {
    cmap.filter(|c| !c.is_empty()).map_or_else(
        || decode_single_byte_stream(bytes, font_kind),
        |c| c.decode_bytes(bytes, font_kind),
    )
}

fn decode_single_byte_stream(bytes: &[u8], font_kind: PdfFontKind) -> String {
    let mut out = String::with_capacity(bytes.len());
    for &b in bytes {
        push_single_byte_fallback(&mut out, b, font_kind);
    }
    out
}

fn push_single_byte_fallback(out: &mut String, b: u8, font_kind: PdfFontKind) {
    match font_kind {
        PdfFontKind::MathItalic => {
            if let Some(sym) = decode_cmmi_oml_byte(b) {
                out.push_str(sym);
            } else if b >= 0x20 {
                out.push(decode_winansi_byte(b));
            }
        }
        PdfFontKind::MathSymbol => {
            if let Some(sym) = decode_cmsy_oms_byte(b) {
                out.push_str(sym);
            } else if b >= 0x20 {
                out.push(decode_winansi_byte(b));
            }
        }
        _ => match b {
            // OT1 Computer Modern / TeX standard ligatures in low control range (0x0B..=0x0F)
            0x0B => out.push_str("ff"),
            0x0C => out.push_str("fi"),
            0x0D => out.push_str("fl"),
            0x0E => out.push_str("ffi"),
            0x0F => out.push_str("ffl"),
            0x00..=0x0A | 0x10..=0x1F => {}
            _ => out.push(decode_winansi_byte(b)),
        },
    }
}

const fn decode_cmmi_oml_byte(b: u8) -> Option<&'static str> {
    Some(match b {
        0x0B => "\\alpha",
        0x0C => "\\beta",
        0x0D => "\\gamma",
        0x0E => "\\delta",
        0x0F => "\\epsilon",
        0x10 => "\\zeta",
        0x11 => "\\eta",
        0x12 => "\\theta",
        0x13 => "\\iota",
        0x14 => "\\kappa",
        0x15 => "\\lambda",
        0x16 => "\\mu",
        0x17 => "\\nu",
        0x18 => "\\xi",
        0x19 => "\\pi",
        0x1A => "\\rho",
        0x1B => "\\sigma",
        0x1C => "\\tau",
        0x1D => "\\upsilon",
        0x1E => "\\phi",
        0x1F => "\\chi",
        0x21 => "\\omega",
        0x22 => "\\varepsilon",
        0x23 => "\\vartheta",
        0x27 => "\\varphi",
        0x60 => "\\ell",
        _ => return None,
    })
}

const fn decode_cmsy_oms_byte(b: u8) -> Option<&'static str> {
    Some(match b {
        0x00 => "-",
        0x01 => "\\cdot",
        0x02 => "\\times",
        0x03 => "*",
        0x06 => "\\pm",
        0x0E => "\\circ",
        0x14 => "\\leq",
        0x15 => "\\geq",
        0x18 => "\\sim",
        0x19 => "\\approx",
        0x1A => "\\subset",
        0x1B => "\\supset",
        0x1C => "\\ll",
        0x1D => "\\gg",
        0x20 => "\\leftarrow",
        0x21 => "\\to",
        0x31 => "\\infty",
        0x32 => "\\in",
        0x38 => "\\forall",
        0x39 => "\\exists",
        0x3B => "\\emptyset",
        0x5B => "\\cup",
        0x5C => "\\cap",
        0x66 => "\\{",
        0x67 => "\\}",
        _ => return None,
    })
}

#[derive(Debug, Clone, Copy)]
enum CMapToken {
    Hex { buf: [u8; MAX_HEX_BYTES], len: usize },
    ArrayStart,
    ArrayEnd,
    BeginCodespaceRange,
    EndCodespaceRange,
    BeginBfChar,
    EndBfChar,
    BeginBfRange,
    EndBfRange,
}

struct CMapCursor<'a> {
    data: &'a [u8],
    pos: usize,
    tokens_seen: usize,
    peeked: Option<CMapToken>,
}

impl<'a> CMapCursor<'a> {
    const fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0, tokens_seen: 0, peeked: None }
    }

    const fn put_back(&mut self, token: CMapToken) {
        self.peeked = Some(token);
    }

    fn next_token(&mut self) -> Option<CMapToken> {
        if let Some(tok) = self.peeked.take() {
            return Some(tok);
        }

        let len = self.data.len();
        while self.pos < len && self.tokens_seen < MAX_CMAP_TOKENS {
            self.pos = skip_ws_and_comments(self.data, self.pos);
            if self.pos >= len {
                break;
            }
            let b = self.data[self.pos];
            match b {
                b'(' => self.pos = skip_literal_string(self.data, self.pos),
                b'<' => {
                    if self.data.get(self.pos + 1) == Some(&b'<') {
                        self.pos += 2;
                    } else if let Some(tok) = self.read_hex_token() {
                        self.tokens_seen += 1;
                        return Some(tok);
                    }
                }
                b'>' => self.pos += 1,
                b'[' => {
                    self.pos += 1;
                    self.tokens_seen += 1;
                    return Some(CMapToken::ArrayStart);
                }
                b']' => {
                    self.pos += 1;
                    self.tokens_seen += 1;
                    return Some(CMapToken::ArrayEnd);
                }
                b'/' => {
                    self.pos += 1;
                    while self.pos < len && !is_pdf_delimiter(self.data[self.pos]) {
                        self.pos += 1;
                    }
                }
                _ => {
                    let start = self.pos;
                    while self.pos < len && !is_pdf_delimiter(self.data[self.pos]) {
                        self.pos += 1;
                    }
                    if self.pos == start {
                        self.pos += 1;
                        continue;
                    }
                    let tok = match &self.data[start..self.pos] {
                        b"begincodespacerange" => Some(CMapToken::BeginCodespaceRange),
                        b"endcodespacerange" => Some(CMapToken::EndCodespaceRange),
                        b"beginbfchar" => Some(CMapToken::BeginBfChar),
                        b"endbfchar" => Some(CMapToken::EndBfChar),
                        b"beginbfrange" => Some(CMapToken::BeginBfRange),
                        b"endbfrange" => Some(CMapToken::EndBfRange),
                        _ => None,
                    };
                    if let Some(keyword) = tok {
                        self.tokens_seen += 1;
                        return Some(keyword);
                    }
                }
            }
        }

        None
    }

    const fn read_hex_token(&mut self) -> Option<CMapToken> {
        self.pos += 1; // skip opening '<'
        let mut buf = [0_u8; MAX_HEX_BYTES];
        let mut out_len = 0usize;
        let mut high_nibble: Option<u8> = None;

        while self.pos < self.data.len() {
            let b = self.data[self.pos];
            if b == b'>' {
                self.pos += 1;
                if let Some(hi) = high_nibble
                    && out_len < MAX_HEX_BYTES
                {
                    buf[out_len] = hi << 4;
                    out_len += 1;
                }
                return Some(CMapToken::Hex { buf, len: out_len });
            }
            if let Some(nibble) = hex_nibble(b) {
                self.pos += 1;
                if let Some(hi) = high_nibble.take() {
                    if out_len < MAX_HEX_BYTES {
                        buf[out_len] = (hi << 4) | nibble;
                        out_len += 1;
                    }
                } else {
                    high_nibble = Some(nibble);
                }
            } else if b.is_ascii_whitespace() || b == 0 {
                self.pos += 1;
            } else {
                // Bail out without consuming delimiter/non-hex bytes so an unclosed `<` cannot
                // swallow the remainder of the CMap stream.
                return None;
            }
        }

        None
    }
}

fn skip_literal_string(data: &[u8], start: usize) -> usize {
    let mut pos = start + 1;
    let mut depth = 1usize;
    while pos < data.len() && depth > 0 {
        match data[pos] {
            b'\\' => pos = (pos + 2).min(data.len()),
            b'(' => {
                depth += 1;
                pos += 1;
            }
            b')' => {
                depth -= 1;
                pos += 1;
            }
            _ => pos += 1,
        }
    }
    pos
}

const fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn parse_bfrange_bounds(start_bytes: &[u8], end_bytes: &[u8]) -> Option<(u8, u32, u32)> {
    let (start_len, start_code) = bytes_to_code(start_bytes)?;
    let (end_len, end_code) = bytes_to_code(end_bytes)?;
    (start_len == end_len && end_code >= start_code).then_some((start_len, start_code, end_code))
}

fn bytes_to_code(bytes: &[u8]) -> Option<(u8, u32)> {
    let len = u8::try_from(bytes.len()).ok()?;
    if !(1..=4).contains(&len) {
        return None;
    }
    let mut code = 0_u32;
    for &b in bytes {
        code = (code << 8) | u32::from(b);
    }
    Some((len, code))
}

fn decode_cmap_utf16be(bytes: &[u8]) -> Option<String> {
    if bytes.len() >= 2 && bytes.len().is_multiple_of(2) {
        let units = bytes.as_chunks::<2>().0.iter().map(|c| u16::from_be_bytes(*c));
        let s: String = char::decode_utf16(units)
            .map(|r| r.unwrap_or(char::REPLACEMENT_CHARACTER))
            .filter(|&c| c != '\0')
            .collect();
        return (!s.is_empty()).then_some(s);
    }
    if bytes.len() == 1 {
        let ch = char::from(bytes[0]);
        if ch != '\0' && !ch.is_control() {
            return Some(ch.to_string());
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_cmap_bfrange_array_form_and_1byte_codespace() {
        let raw = br"
/CIDInit /ProcSet findresource begin
12 dict begin
begincmap
/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
1 begincodespacerange
<00> <FF>
endcodespacerange
2 beginbfrange
<01> <02> [<0041> <0042>]
<03> <05> [
  <00660069>
  <0066006C>
  <D835DC5B>
]
endbfrange
endcmap
";
        let cmap = ToUnicodeCMap::parse(raw);
        assert_eq!(cmap.decode_bytes(&[0x01, 0x02], PdfFontKind::Roman), "AB");
        assert_eq!(
            cmap.decode_bytes(&[0x01, 0x02, 0x03, 0x04, 0x05], PdfFontKind::Roman),
            "ABfifl\u{1D45B}"
        );
    }

    #[test]
    fn test_cmap_2byte_and_mixed_codespace_ranges() {
        let two_byte = br"
1 begincodespacerange
<0000> <FFFF>
endcodespacerange
1 beginbfrange
<0001> <0003> <0041>
endbfrange
1 beginbfchar
<0010> <D835DC00>
endbfchar
";
        let cmap2 = ToUnicodeCMap::parse(two_byte);
        assert_eq!(
            cmap2.decode_bytes(
                &[0x00, 0x01, 0x00, 0x02, 0x00, 0x03, 0x00, 0x10],
                PdfFontKind::Roman
            ),
            "ABC\u{1D400}"
        );

        let mixed = br"
2 begincodespacerange
<00> <7F>
<8140> <FCFC>
endcodespacerange
2 beginbfchar
<41> <0041>
<8140> <3042>
endbfchar
1 beginbfrange
<8141> <8142> <3043>
endbfrange
";
        let cmap_mixed = ToUnicodeCMap::parse(mixed);
        assert_eq!(
            cmap_mixed.decode_bytes(
                &[0x41, 0x81, 0x40, 0x81, 0x41, 0x81, 0x42, b'!'],
                PdfFontKind::Roman
            ),
            "A\u{3042}\u{3043}\u{3044}!"
        );
    }

    #[test]
    fn test_cmap_scalar_bfrange_increments_surrogate_pairs_and_bounds_span() {
        let raw = br"
1 begincodespacerange
<0000> <FFFF>
endcodespacerange
2 beginbfrange
<0001> <0003> <D835DC00>
<1000> <FFFF> <0041>
endbfrange
";
        let cmap = ToUnicodeCMap::parse(raw);
        assert_eq!(
            cmap.decode_bytes(&[0x00, 0x01, 0x00, 0x02, 0x00, 0x03], PdfFontKind::Roman),
            "\u{1D400}\u{1D401}\u{1D402}"
        );
        assert!(cmap.mappings.len() <= usize::try_from(MAX_BFRANGE_SPAN + 10).unwrap_or(2048));
    }

    #[test]
    fn test_cmap_empty_hex_preserves_alignment_in_bfchar_and_bfrange_array() {
        let raw = br"
1 begincodespacerange
<00> <FF>
endcodespacerange
2 beginbfchar
<01> <>
<02> <0042>
endbfchar
1 beginbfrange
<10> <12> [<0041> <> <0043>]
endbfrange
";
        let cmap = ToUnicodeCMap::parse(raw);
        assert_eq!(cmap.mappings.get(&(1, 0x01)), None);
        assert_eq!(cmap.mappings.get(&(1, 0x02)).map(String::as_str), Some("B"));
        assert_eq!(cmap.mappings.get(&(1, 0x10)).map(String::as_str), Some("A"));
        assert_eq!(cmap.mappings.get(&(1, 0x11)), None);
        assert_eq!(cmap.mappings.get(&(1, 0x12)).map(String::as_str), Some("C"));
    }

    #[test]
    fn test_cmap_unclosed_hex_does_not_swallow_subsequent_entries() {
        let raw = br"
1 begincodespacerange
<0000> <FFFF>
endcodespacerange
2 beginbfchar
<0001 <0002> <0042>
<0003> <0043>
endbfchar
";
        let cmap = ToUnicodeCMap::parse(raw);
        assert_eq!(cmap.decode_bytes(&[0x00, 0x02, 0x00, 0x03], PdfFontKind::Roman), "BC");
    }

    #[test]
    fn test_cmap_strips_nul_notdef_and_lets_bfchar_override_bfrange() {
        let raw = br"
1 begincodespacerange
<0000> <FFFF>
endcodespacerange
2 beginbfrange
<0000> <0000> <0000>
<0001> <0003> <0041>
endbfrange
3 beginbfchar
<0002> <005A>
<0004> <0000>
<0005> <00000058>
endbfchar
";
        let cmap = ToUnicodeCMap::parse(raw);
        assert_eq!(cmap.mappings.get(&(2, 0x0000)), None);
        assert_eq!(cmap.mappings.get(&(2, 0x0004)), None);
        // `bfchar` <0002> -> 'Z' overrides `bfrange` <0002> -> 'B'; NUL stripped from <00000058> -> 'X'
        assert_eq!(
            cmap.decode_bytes(
                &[0x00, 0x00, 0x00, 0x01, 0x00, 0x02, 0x00, 0x03, 0x00, 0x04, 0x00, 0x05],
                PdfFontKind::Roman
            ),
            "AZCX"
        );
    }
}
