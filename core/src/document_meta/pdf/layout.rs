use std::collections::HashMap;

use super::{
    cmap::{PdfFontResources, collect_pdf_font_resources},
    find_pdf_header_offset,
    stream::{
        MAX_DECOMPRESSED_STREAM_BYTES, MAX_MULTI_PAGE_STREAMS, MAX_PDF_SCAN_BYTES,
        MAX_STREAMS_TO_INSPECT, PdfStreamIter, decode_winansi_byte, find_subslice,
        is_pdf_delimiter, parse_pdf_hex_string, parse_pdf_literal_string,
    },
};
use crate::{
    math_runs::{MathRunConfig, MathRunSpan, consume_math_run},
    pdf_fonts::PdfFontKind,
};

const MAX_LAYOUT_LINES: usize = 160;

#[derive(Debug, Clone)]
struct LineSpan {
    text: String,
    font_kind: PdfFontKind,
    font_size: f32,
    y: f32,
    space_before: bool,
}

impl MathRunSpan for LineSpan {
    fn text(&self) -> &str {
        &self.text
    }

    fn font_kind(&self) -> PdfFontKind {
        self.font_kind
    }

    fn font_size(&self) -> f32 {
        self.font_size
    }

    fn vertical_pos(&self) -> f32 {
        self.y
    }
}

#[derive(Debug, Clone)]
struct RawLayoutLine {
    spans: Vec<LineSpan>,
    font_size: f32,
    y: f32,
}

/// Single line of text extracted from page 1 of a PDF with approximate font size and vertical position.
#[derive(Debug, Clone, PartialEq)]
pub struct LayoutLine {
    pub text: String,
    pub font_size: f32,
    pub y: f32,
}

/// Extracts layout lines from up to `max_pages` text-bearing content streams of a PDF.
///
/// Used both for page-1 bibliographic metadata discovery and as a pure-Rust fallback for
/// multi-page reflow when external PDF tools are unavailable.
#[must_use]
pub fn extract_pdf_pages_lines(pdf_bytes: &[u8], max_pages: usize) -> Vec<Vec<LayoutLine>> {
    if max_pages == 0 {
        return Vec::new();
    }
    let Some(header_offset) = find_pdf_header_offset(pdf_bytes) else {
        return Vec::new();
    };
    let aligned = &pdf_bytes[header_offset..];
    let bounded = &aligned[..aligned.len().min(MAX_PDF_SCAN_BYTES)];
    let fonts = collect_pdf_font_resources(bounded);
    let max_streams = if max_pages > 1 {
        (max_pages.saturating_mul(4).saturating_add(MAX_STREAMS_TO_INSPECT))
            .min(MAX_MULTI_PAGE_STREAMS)
    } else {
        MAX_STREAMS_TO_INSPECT
    };

    let mut pages = Vec::new();
    for stream in PdfStreamIter::new(bounded, 512, max_streams) {
        // Skip image, font, XRef, and compressed object streams quickly
        if find_subslice(stream.dict, b"/Image").is_some()
            || find_subslice(stream.dict, b"/Subtype /Image").is_some()
            || find_subslice(stream.dict, b"/FontFile").is_some()
            || find_subslice(stream.dict, b"/DCTDecode").is_some()
            || find_subslice(stream.dict, b"/ObjStm").is_some()
            || find_subslice(stream.dict, b"/XRef").is_some()
        {
            continue;
        }

        let Some(decompressed) = stream.decode(MAX_DECOMPRESSED_STREAM_BYTES) else {
            continue;
        };

        if find_subslice(&decompressed, b"BT").is_none()
            || find_subslice(&decompressed, b"beginbfchar").is_some()
            || find_subslice(&decompressed, b"beginbfrange").is_some()
        {
            continue;
        }

        let lines = parse_content_stream_lines(&decompressed, &fonts);
        let min_alpha = if pages.is_empty() { 10 } else { 4 };
        if lines.iter().any(|l| l.text.chars().filter(|c| c.is_alphabetic()).count() >= min_alpha) {
            pages.push(lines);
            if pages.len() >= max_pages {
                break;
            }
        }
    }
    pages
}

#[derive(Debug, Clone)]
enum StreamToken {
    Num(f32),
    Name(String),
    Str(Vec<u8>, bool), // (bytes, is_hex)
    Array(Vec<Self>),
    Word(String),
}

struct TextExtractorState<'a> {
    fonts: &'a PdfFontResources,
    current_cmap: &'a HashMap<u16, String>,
    in_text: bool,
    font_kind: PdfFontKind,
    font_size: f32,
    tm_scale: f32,
    cur_x: f32,
    cur_y: f32,
    leading: f32,
    last_emit_width: f32,
    lines: Vec<RawLayoutLine>,
}

impl<'a> TextExtractorState<'a> {
    const fn new(fonts: &'a PdfFontResources) -> Self {
        Self {
            fonts,
            current_cmap: fonts.fallback_cmap(),
            in_text: false,
            font_kind: PdfFontKind::Roman,
            font_size: 10.0,
            tm_scale: 1.0,
            cur_x: 0.0,
            cur_y: 0.0,
            leading: 12.0,
            last_emit_width: 0.0,
            lines: Vec::new(),
        }
    }

    fn effective_font_size(&self) -> f32 {
        (self.font_size * self.tm_scale).abs().clamp(4.0, 96.0)
    }

    fn emit_text(&mut self, piece: &str, prepend_space_if_same_line: bool) {
        if piece.is_empty() || self.lines.len() >= MAX_LAYOUT_LINES {
            return;
        }
        let fs = self.effective_font_size();
        let y = self.cur_y;
        self.last_emit_width += estimate_text_width(piece, fs);

        if let Some(last) = self.lines.last_mut()
            && (last.y - y).abs() <= last.font_size.max(fs) * 0.45
        {
            last.spans.push(LineSpan {
                text: piece.to_owned(),
                font_kind: self.font_kind,
                font_size: fs,
                y,
                space_before: prepend_space_if_same_line,
            });
            if fs > last.font_size {
                last.font_size = fs;
            }
            return;
        }
        self.lines.push(RawLayoutLine {
            spans: vec![LineSpan {
                text: piece.to_owned(),
                font_kind: self.font_kind,
                font_size: fs,
                y,
                space_before: false,
            }],
            font_size: fs,
            y,
        });
    }

    fn decode_content_bytes(&self, bytes: &[u8], is_hex: bool) -> String {
        if !self.current_cmap.is_empty()
            && is_hex
            && bytes.len() >= 2
            && bytes.len().is_multiple_of(2)
        {
            let mut mapped = String::new();
            let mut hits = 0usize;
            for pair in bytes.as_chunks::<2>().0 {
                let code = u16::from_be_bytes(*pair);
                if let Some(s) = self.current_cmap.get(&code) {
                    mapped.push_str(s);
                    hits += 1;
                }
            }
            if hits * 2 >= bytes.len() / 2 {
                return mapped;
            }
        }
        decode_content_stream_string(bytes, self.current_cmap, self.font_kind)
    }
}

#[allow(clippy::too_many_lines)]
fn parse_content_stream_lines(stream: &[u8], fonts: &PdfFontResources) -> Vec<LayoutLine> {
    let tokens = tokenize_pdf_stream(stream);
    let mut state = TextExtractorState::new(fonts);
    let mut operands: Vec<StreamToken> = Vec::new();
    let mut pending_inline_space = false;

    for tok in tokens {
        match tok {
            StreamToken::Word(op) => {
                match op.as_str() {
                    "BT" => {
                        state.in_text = true;
                        state.cur_x = 0.0;
                        state.cur_y = 0.0;
                        state.tm_scale = 1.0;
                        state.last_emit_width = 0.0;
                        pending_inline_space = false;
                    }
                    "ET" => {
                        state.in_text = false;
                        pending_inline_space = false;
                    }
                    "Tf" if operands.len() >= 2 => {
                        let n = operands.len();
                        if let StreamToken::Name(font_name) = &operands[n - 2] {
                            state.font_kind = state.fonts.font_kind_for(font_name);
                            state.current_cmap = state.fonts.cmap_for(font_name);
                        }
                        if let StreamToken::Num(sz) = &operands[n - 1] {
                            state.font_size = sz.abs().max(1.0);
                        }
                    }
                    "TL" if !operands.is_empty() => {
                        if let Some(StreamToken::Num(l)) = operands.last() {
                            state.leading = l.abs();
                        }
                    }
                    "Td" | "TD" if state.in_text && operands.len() >= 2 => {
                        let n = operands.len();
                        if let (StreamToken::Num(tx), StreamToken::Num(ty)) =
                            (&operands[n - 2], &operands[n - 1])
                        {
                            let fs = state.effective_font_size();
                            if op == "TD" {
                                state.leading = (-ty).abs();
                            }
                            if ty.abs() <= fs * 0.45 {
                                let gap = *tx - state.last_emit_width;
                                pending_inline_space = gap > fs * 0.11;
                            } else {
                                pending_inline_space = false;
                            }
                            state.cur_x += *tx;
                            state.cur_y += *ty;
                            state.last_emit_width = 0.0;
                        }
                    }
                    "Tm" if state.in_text && operands.len() >= 6 => {
                        let n = operands.len();
                        if let (
                            StreamToken::Num(a),
                            StreamToken::Num(_b),
                            StreamToken::Num(_c),
                            StreamToken::Num(d),
                            StreamToken::Num(e),
                            StreamToken::Num(f),
                        ) = (
                            &operands[n - 6],
                            &operands[n - 5],
                            &operands[n - 4],
                            &operands[n - 3],
                            &operands[n - 2],
                            &operands[n - 1],
                        ) {
                            let scale = a.abs().max(d.abs());
                            if scale > 0.01 {
                                state.tm_scale = scale;
                            }
                            let fs = state.effective_font_size();
                            if (f - state.cur_y).abs() <= fs * 0.45 {
                                let gap = (*e - state.cur_x) - state.last_emit_width;
                                pending_inline_space = gap > fs * 0.11;
                            } else {
                                pending_inline_space = false;
                            }
                            state.cur_x = *e;
                            state.cur_y = *f;
                            state.last_emit_width = 0.0;
                        }
                    }
                    "T*" if state.in_text => {
                        state.cur_y -= state.leading;
                        state.last_emit_width = 0.0;
                        pending_inline_space = false;
                    }
                    "Tj" | "'" | "\"" if state.in_text => {
                        if op == "'" || op == "\"" {
                            state.cur_y -= state.leading;
                            state.last_emit_width = 0.0;
                            pending_inline_space = false;
                        }
                        if let Some(StreamToken::Str(bytes, is_hex)) = operands.last() {
                            let s = state.decode_content_bytes(bytes, *is_hex);
                            state.emit_text(&s, pending_inline_space);
                            pending_inline_space = false;
                        }
                    }
                    "TJ" if state.in_text => {
                        if let Some(StreamToken::Array(items)) = operands.last() {
                            let mut buf = String::new();
                            for item in items {
                                match item {
                                    StreamToken::Str(bytes, is_hex) => {
                                        buf.push_str(&state.decode_content_bytes(bytes, *is_hex));
                                    }
                                    StreamToken::Num(kern)
                                        if *kern <= -140.0
                                            && !buf.is_empty()
                                            && !buf.ends_with(' ') =>
                                    {
                                        buf.push(' ');
                                    }
                                    _ => {}
                                }
                            }
                            state.emit_text(&buf, pending_inline_space);
                            pending_inline_space = false;
                        }
                    }
                    _ => {}
                }
                operands.clear();
            }
            other => {
                if operands.len() < 16 {
                    operands.push(other);
                }
            }
        }
    }

    state.lines.iter().map(finalize_raw_line).collect()
}

fn finalize_raw_line(raw: &RawLayoutLine) -> LayoutLine {
    let has_math = raw.spans.iter().any(|s| s.font_kind.is_math());
    if !has_math {
        let mut text = String::new();
        for span in &raw.spans {
            append_plain_span(&mut text, &span.text, span.space_before);
        }
        return LayoutLine { text, font_size: raw.font_size, y: raw.y };
    }

    let base_y = raw.y;
    let base_fs = raw.font_size;
    let spans = &raw.spans;
    let mut out = String::new();
    let mut i = 0usize;

    while i < spans.len() {
        if !spans[i].font_kind.is_math() {
            append_plain_span(&mut out, &spans[i].text, spans[i].space_before);
            i += 1;
            continue;
        }

        let space_before_run = spans[i].space_before;
        let run = consume_math_run(spans, i, base_y, base_fs, MathRunConfig::PDF_LAYOUT);
        let clean_expr = run.expr.trim();
        if !clean_expr.is_empty() {
            let wrapped = format!("${clean_expr}$");
            append_plain_span(&mut out, &wrapped, space_before_run);
        }
        if let Some(rem) = run.trailing_plain {
            append_plain_span(&mut out, rem, false);
        }
        i = run.next_index;
    }

    LayoutLine { text: out, font_size: raw.font_size, y: raw.y }
}

fn append_plain_span(out: &mut String, piece: &str, space_before: bool) {
    if space_before
        && !out.is_empty()
        && !out.ends_with(' ')
        && !out.ends_with('(')
        && !out.ends_with('[')
        && !piece.starts_with(' ')
        && !piece.starts_with(')')
        && !piece.starts_with(']')
        && !piece.starts_with(',')
        && !piece.starts_with('.')
        && !piece.starts_with(';')
        && !piece.starts_with(':')
    {
        out.push(' ');
    }
    out.push_str(piece);
}

fn estimate_text_width(text: &str, font_size: f32) -> f32 {
    let units: f32 = text
        .chars()
        .map(|c| match c {
            ' ' => 0.28,
            'i' | 'l' | 'I' | '1' | '.' | ',' | ':' | ';' | '!' | '\'' | '(' | ')' | '|' => 0.27,
            'f' | 'j' | 'r' | 't' | '-' => 0.34,
            'm' | 'w' | 'M' | 'W' => 0.72,
            c if c.is_ascii_uppercase() => 0.62,
            _ => 0.47,
        })
        .sum();
    units * font_size
}

fn tokenize_pdf_stream(bytes: &[u8]) -> Vec<StreamToken> {
    let mut out = Vec::new();
    let mut pos = 0;
    let len = bytes.len();
    while pos < len && out.len() < 20_000 {
        let b = bytes[pos];
        if b.is_ascii_whitespace() {
            pos += 1;
        } else if b == b'%' {
            while pos < len && bytes[pos] != b'\n' && bytes[pos] != b'\r' {
                pos += 1;
            }
        } else if b == b'(' {
            if let Some((s, next)) = parse_pdf_literal_string(bytes, pos) {
                out.push(StreamToken::Str(s, false));
                pos = next;
            } else {
                pos += 1;
            }
        } else if b == b'<' {
            if bytes.get(pos + 1) == Some(&b'<') {
                pos += 2;
            } else if let Some((s, next)) = parse_pdf_hex_string(bytes, pos) {
                out.push(StreamToken::Str(s, true));
                pos = next;
            } else {
                pos += 1;
            }
        } else if b == b'>' {
            pos += 1;
        } else if b == b'[' {
            let (arr, next) = parse_pdf_array(bytes, pos + 1);
            out.push(StreamToken::Array(arr));
            pos = next;
        } else if b == b'/' {
            pos += 1;
            let start = pos;
            while pos < len && !is_pdf_delimiter(bytes[pos]) {
                pos += 1;
            }
            out.push(StreamToken::Name(String::from_utf8_lossy(&bytes[start..pos]).into_owned()));
        } else {
            let start = pos;
            while pos < len && !is_pdf_delimiter(bytes[pos]) {
                pos += 1;
            }
            if pos == start {
                pos += 1;
                continue;
            }
            let word = String::from_utf8_lossy(&bytes[start..pos]);
            if let Ok(num) = word.parse::<f32>() {
                out.push(StreamToken::Num(num));
            } else {
                out.push(StreamToken::Word(word.into_owned()));
            }
        }
    }
    out
}

fn parse_pdf_array(bytes: &[u8], mut pos: usize) -> (Vec<StreamToken>, usize) {
    const MAX_PDF_ARRAY_ITEMS: usize = 4_096;
    let mut items = Vec::new();
    let len = bytes.len();
    while pos < len && items.len() < MAX_PDF_ARRAY_ITEMS {
        let b = bytes[pos];
        if b == b']' {
            return (items, pos + 1);
        }
        if b.is_ascii_whitespace() {
            pos += 1;
        } else if b == b'(' {
            if let Some((s, next)) = parse_pdf_literal_string(bytes, pos) {
                items.push(StreamToken::Str(s, false));
                pos = next;
            } else {
                pos += 1;
            }
        } else if b == b'<' {
            if let Some((s, next)) = parse_pdf_hex_string(bytes, pos) {
                items.push(StreamToken::Str(s, true));
                pos = next;
            } else {
                pos += 1;
            }
        } else {
            let start = pos;
            while pos < len && !is_pdf_delimiter(bytes[pos]) {
                pos += 1;
            }
            if pos == start {
                pos += 1;
                continue;
            }
            let word = String::from_utf8_lossy(&bytes[start..pos]);
            if let Ok(num) = word.parse::<f32>() {
                items.push(StreamToken::Num(num));
            }
        }
    }
    (items, pos)
}

fn decode_content_stream_string(
    bytes: &[u8],
    cmap: &HashMap<u16, String>,
    font_kind: PdfFontKind,
) -> String {
    let mut out = String::with_capacity(bytes.len());
    for &b in bytes {
        match font_kind {
            PdfFontKind::MathItalic => {
                if let Some(sym) = decode_cmmi_oml_byte(b) {
                    out.push_str(sym);
                } else if b >= 0x80
                    && let Some(mapped) = cmap.get(&u16::from(b))
                {
                    out.push_str(mapped);
                } else if b >= 0x20 {
                    out.push(decode_winansi_byte(b));
                }
            }
            PdfFontKind::MathSymbol => {
                if let Some(sym) = decode_cmsy_oms_byte(b) {
                    out.push_str(sym);
                } else if b >= 0x80
                    && let Some(mapped) = cmap.get(&u16::from(b))
                {
                    out.push_str(mapped);
                } else if b >= 0x20 {
                    out.push(decode_winansi_byte(b));
                }
            }
            _ => {
                // OT1 Computer Modern / TeX standard ligatures in low control range (0x0B..=0x0F)
                match b {
                    0x0B => out.push_str("ff"),
                    0x0C => out.push_str("fi"),
                    0x0D => out.push_str("fl"),
                    0x0E => out.push_str("ffi"),
                    0x0F => out.push_str("ffl"),
                    0x00..=0x0A | 0x10..=0x1F => {
                        if let Some(mapped) = cmap.get(&u16::from(b)) {
                            out.push_str(mapped);
                        }
                    }
                    _ => {
                        if b >= 0x80
                            && let Some(mapped) = cmap.get(&u16::from(b))
                        {
                            out.push_str(mapped);
                        } else {
                            out.push(decode_winansi_byte(b));
                        }
                    }
                }
            }
        }
    }
    out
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
