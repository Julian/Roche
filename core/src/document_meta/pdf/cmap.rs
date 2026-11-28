use std::collections::HashMap;

use super::stream::{
    MAX_OBJSTM_BYTES, MAX_STREAMS_TO_INSPECT, PdfStreamIter, StreamParseAt,
    find_preceding_obj_number, find_subslice, parse_pdf_dict_uint, parse_pdf_name_after,
    parse_stream_at,
};
use crate::pdf_fonts::{PdfFontKind, classify_pdf_font_name};

/// Scans top-level PDF objects and compressed PDF 1.5 `/ObjStm` streams to map font resource names
/// (e.g. `"F40"`) to semantic font families (`MathItalic`, `MathSymbol`, `BlackboardBold`, etc.).
pub(super) fn collect_pdf_font_kinds(bytes: &[u8]) -> HashMap<String, PdfFontKind> {
    let mut obj_kinds: HashMap<u32, PdfFontKind> = HashMap::new();
    let mut res_to_obj: HashMap<String, u32> = HashMap::new();

    scan_top_level_objects_for_fonts(bytes, &mut obj_kinds);
    scan_font_resource_dicts(bytes, &mut res_to_obj);
    scan_objstm_streams_for_fonts(bytes, &mut obj_kinds, &mut res_to_obj);

    let mut resolved = HashMap::new();
    for (res_name, obj_num) in res_to_obj {
        if let Some(&kind) = obj_kinds.get(&obj_num) {
            resolved.insert(res_name, kind);
        }
    }
    resolved
}

fn scan_top_level_objects_for_fonts(bytes: &[u8], obj_kinds: &mut HashMap<u32, PdfFontKind>) {
    let mut pos = 0usize;
    while let Some(rel) = find_subslice(&bytes[pos..], b"/BaseFont") {
        let bf_pos = pos + rel;
        pos = bf_pos + b"/BaseFont".len();
        let Some(font_name) = parse_pdf_name_after(bytes, pos) else {
            continue;
        };
        let kind = classify_pdf_font_name(&font_name);
        let lookback_start = bf_pos.saturating_sub(512);
        if let Some(obj_num) = find_preceding_obj_number(&bytes[lookback_start..bf_pos]) {
            obj_kinds.entry(obj_num).or_insert(kind);
        }
    }
}

fn scan_objstm_streams_for_fonts(
    bytes: &[u8],
    obj_kinds: &mut HashMap<u32, PdfFontKind>,
    res_to_obj: &mut HashMap<String, u32>,
) {
    let mut offset = 0usize;
    let mut seen = 0usize;
    while seen < 64 {
        let Some(rel) = find_subslice(&bytes[offset..], b"/ObjStm") else {
            break;
        };
        let objstm_pos = offset + rel;
        offset = objstm_pos + b"/ObjStm".len();
        seen += 1;

        let dict_start = objstm_pos.saturating_sub(256);
        let Some(stream_rel) = find_subslice(&bytes[objstm_pos..], b"stream") else {
            break;
        };
        if stream_rel > 512 {
            continue;
        }
        let abs_stream = objstm_pos + stream_rel;
        let dict_slice = &bytes[dict_start..abs_stream];
        let Some(n_objs) = parse_pdf_dict_uint(dict_slice, b"/N") else {
            continue;
        };
        let Some(first_offset) = parse_pdf_dict_uint(dict_slice, b"/First") else {
            continue;
        };
        if n_objs == 0 || n_objs > 10_000 {
            continue;
        }

        let stream = match parse_stream_at(bytes, abs_stream, dict_start) {
            StreamParseAt::Found { stream, next_offset } => {
                offset = next_offset;
                stream
            }
            StreamParseAt::NotStreamKeyword { .. } => continue,
            StreamParseAt::NoEndstream => break,
        };

        let Some(decompressed) = stream.decode(MAX_OBJSTM_BYTES) else {
            continue;
        };

        let first = usize::try_from(first_offset).unwrap_or(usize::MAX);
        if first >= decompressed.len() {
            continue;
        }
        let header_text = String::from_utf8_lossy(&decompressed[..first]);
        let nums: Vec<u32> =
            header_text.split_whitespace().filter_map(|tok| tok.parse::<u32>().ok()).collect();
        let pairs: Vec<(u32, usize)> = nums
            .as_chunks::<2>()
            .0
            .iter()
            .take(usize::try_from(n_objs).unwrap_or(0))
            .filter_map(|c| Some((c[0], usize::try_from(c[1]).ok()?)))
            .collect();

        for (idx, &(obj_num, rel_off)) in pairs.iter().enumerate() {
            let start = first.saturating_add(rel_off);
            let end = pairs
                .get(idx + 1)
                .map_or(decompressed.len(), |&(_, next_off)| first.saturating_add(next_off))
                .min(decompressed.len());
            if start >= end {
                continue;
            }
            let body = &decompressed[start..end];
            if let Some(bf_rel) = find_subslice(body, b"/BaseFont")
                && let Some(font_name) = parse_pdf_name_after(body, bf_rel + b"/BaseFont".len())
            {
                obj_kinds.entry(obj_num).or_insert_with(|| classify_pdf_font_name(&font_name));
            }
            if find_subslice(body, b"/Font").is_some() {
                scan_font_resource_dicts(body, res_to_obj);
            }
        }
    }
}

fn scan_font_resource_dicts(bytes: &[u8], res_to_obj: &mut HashMap<String, u32>) {
    let mut offset = 0usize;
    while let Some(rel) = find_subslice(&bytes[offset..], b"/Font") {
        let mut pos = offset + rel + b"/Font".len();
        offset = pos;
        if bytes.get(pos).is_some_and(|b| b.is_ascii_alphanumeric() || *b == b'_') {
            continue;
        }
        while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
            pos += 1;
        }
        if bytes.get(pos..pos + 2) != Some(b"<<") {
            continue;
        }
        pos += 2;
        let Some(end_rel) = find_subslice(&bytes[pos..], b">>") else {
            break;
        };
        let dict_body = &bytes[pos..pos + end_rel.min(4096)];
        parse_font_ref_entries(dict_body, res_to_obj);
        offset = pos + end_rel + 2;
    }
}

fn parse_font_ref_entries(dict_body: &[u8], res_to_obj: &mut HashMap<String, u32>) {
    let text = String::from_utf8_lossy(dict_body);
    let tokens: Vec<&str> = text.split_whitespace().collect();
    let mut i = 0usize;
    while i + 3 < tokens.len() {
        if let Some(res_name) = tokens[i].strip_prefix('/')
            && !res_name.is_empty()
            && tokens[i + 3] == "R"
            && let Ok(obj_num) = tokens[i + 1].parse::<u32>()
        {
            res_to_obj.entry(res_name.to_owned()).or_insert(obj_num);
            i += 4;
            continue;
        }
        i += 1;
    }
}

/// Collects merged `ToUnicode` `CMap` mappings across the PDF to decode subsetted/CID fonts.
pub(super) fn collect_tounicode_cmaps(bytes: &[u8]) -> HashMap<u16, String> {
    let mut map = HashMap::new();
    for stream in PdfStreamIter::new(bytes, 320, MAX_STREAMS_TO_INSPECT) {
        let Some(data) = stream.decode(256 * 1024) else {
            continue;
        };
        if find_subslice(&data, b"beginbfchar").is_some()
            || find_subslice(&data, b"beginbfrange").is_some()
        {
            parse_cmap_stream(&String::from_utf8_lossy(&data), &mut map);
        }
    }
    map
}

fn parse_cmap_stream(text: &str, out: &mut HashMap<u16, String>) {
    let mut in_bfchar = false;
    let mut in_bfrange = false;
    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.contains("beginbfchar") {
            in_bfchar = true;
            continue;
        }
        if line.contains("endbfchar") {
            in_bfchar = false;
            continue;
        }
        if line.contains("beginbfrange") {
            in_bfrange = true;
            continue;
        }
        if line.contains("endbfrange") {
            in_bfrange = false;
            continue;
        }
        if in_bfchar {
            let hexes = extract_angle_hex_tokens(line);
            if hexes.len() >= 2
                && let (Some(code), Some(dst)) =
                    (parse_u16_hex(&hexes[0]), decode_utf16be_hex(&hexes[1]))
            {
                out.entry(code).or_insert(dst);
            }
        } else if in_bfrange {
            let hexes = extract_angle_hex_tokens(line);
            if hexes.len() >= 3
                && let (Some(start), Some(end), Some(base)) =
                    (parse_u16_hex(&hexes[0]), parse_u16_hex(&hexes[1]), parse_u16_hex(&hexes[2]))
                && end >= start
                && (end - start) <= 256
            {
                for (i, code) in (start..=end).enumerate() {
                    if let Ok(offset) = u32::try_from(i)
                        && let Some(ch) = char::from_u32(u32::from(base) + offset)
                    {
                        out.entry(code).or_insert_with(|| ch.to_string());
                    }
                }
            }
        }
    }
}

fn extract_angle_hex_tokens(line: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut rest = line;
    while let Some(open) = rest.find('<') {
        let after = &rest[open + 1..];
        let Some(close) = after.find('>') else {
            break;
        };
        out.push(after[..close].trim().to_owned());
        rest = &after[close + 1..];
    }
    out
}

fn parse_u16_hex(hex: &str) -> Option<u16> {
    u16::from_str_radix(hex.trim(), 16).ok()
}

fn decode_utf16be_hex(hex: &str) -> Option<String> {
    let clean: String = hex.chars().filter(char::is_ascii_hexdigit).collect();
    if clean.is_empty() || !clean.len().is_multiple_of(2) {
        return None;
    }
    let bytes: Vec<u8> = (0..clean.len())
        .step_by(2)
        .filter_map(|i| u8::from_str_radix(&clean[i..i + 2], 16).ok())
        .collect();
    if bytes.len() >= 2 && bytes.len().is_multiple_of(2) {
        let units: Vec<u16> =
            bytes.as_chunks::<2>().0.iter().map(|c| u16::from_be_bytes(*c)).collect();
        let s: String =
            char::decode_utf16(units).map(|r| r.unwrap_or(char::REPLACEMENT_CHARACTER)).collect();
        return (!s.is_empty()).then_some(s);
    }
    None
}
