use std::{borrow::Cow, collections::HashMap, sync::Arc};

use hayro_syntax::{
    Pdf,
    content::{
        TypedIter,
        ops::{self, TypedInstruction},
    },
    object::{Array, Dict, Name, Number, Object, Stream, dict::keys},
    page::{Page, Resources},
};

use super::{
    cmap::{ToUnicodeCMap, decode_content_bytes},
    decode::decode_stream_bounded,
    encoding::{MAX_CMAP_STREAM_BYTES, MAX_DECOMPRESSED_STREAM_BYTES, MAX_PDF_SCAN_BYTES},
    find_pdf_header_offset,
    preflight::inspect_pdf_preflight,
};
use crate::{
    math_runs::{MathRunConfig, MathRunSpan, consume_math_run},
    pdf_fonts::{PdfFontKind, classify_pdf_font_name},
};

const MAX_LAYOUT_LINES: usize = 160;
const MAX_OPS_PER_PAGE: usize = 50_000;
const MAX_TJ_ARRAY_ITEMS: usize = 4_096;
const MAX_GRAPHICS_STACK: usize = 64;
const MAX_XOBJECT_DEPTH: usize = 4;
const MAX_XOBJECTS_PER_PAGE: usize = 32;
const MAX_INSPECT_PAGES: usize = 256;
const MAX_CONTENT_STREAMS_PER_PAGE: usize = 64;

#[derive(Debug, Clone, Default)]
struct ResolvedFont {
    kind: PdfFontKind,
    cmap: Option<Arc<ToUnicodeCMap>>,
}

struct DecodedFormXObject {
    data: Vec<u8>,
    matrix: Option<Affine2D>,
    obj_key: Option<(u32, i32)>,
    pushed_resources: bool,
}

#[derive(Debug, Clone, Copy)]
struct Affine2D([f32; 6]);

impl Affine2D {
    const IDENTITY: Self = Self([1.0, 0.0, 0.0, 1.0, 0.0, 0.0]);

    const fn translate(tx: f32, ty: f32) -> Self {
        Self([1.0, 0.0, 0.0, 1.0, tx, ty])
    }

    fn from_numbers(vals: [Number; 6]) -> Option<Self> {
        let mut out = [0.0_f32; 6];
        for (dst, num) in out.iter_mut().zip(vals) {
            let v = num.as_f32();
            if !v.is_finite() {
                return None;
            }
            *dst = v;
        }
        Some(Self(out))
    }

    fn is_finite(self) -> bool {
        self.0.iter().all(|v| v.is_finite())
    }

    /// Multiplies `self * rhs` in PDF row-vector convention (`[x y 1] * self * rhs`).
    fn concat(self, rhs: Self) -> Self {
        let lhs = self.0;
        let other = rhs.0;
        Self([
            lhs[0].mul_add(other[0], lhs[1] * other[2]),
            lhs[0].mul_add(other[1], lhs[1] * other[3]),
            lhs[2].mul_add(other[0], lhs[3] * other[2]),
            lhs[2].mul_add(other[1], lhs[3] * other[3]),
            lhs[4].mul_add(other[0], lhs[5].mul_add(other[2], other[4])),
            lhs[4].mul_add(other[1], lhs[5].mul_add(other[3], other[5])),
        ])
    }

    fn scale_factor(self) -> f32 {
        self.0[0].hypot(self.0[1]).max(self.0[2].hypot(self.0[3]))
    }

    const fn origin(self) -> (f32, f32) {
        (self.0[4], self.0[5])
    }
}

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
    end_x: f32,
}

/// Single line of text extracted from a PDF page with approximate font size and vertical position.
#[derive(Debug, Clone, PartialEq)]
pub struct LayoutLine {
    pub text: String,
    pub font_size: f32,
    pub y: f32,
}

/// Extracts layout lines from up to `max_pages` text-bearing pages of a PDF.
///
/// Pages are traversed in `/Pages -> /Kids` order via `hayro-syntax` with strictly bounded stream
/// decompression and per-page `/Resources -> /Font` scoping.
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
    if inspect_pdf_preflight(bounded).is_none() {
        return Vec::new();
    }

    Pdf::new(bounded.to_vec())
        .map_or_else(|_| Vec::new(), |pdf| extract_pages_lines_from_pdf(&pdf, max_pages))
}

pub(super) fn extract_pages_lines_from_pdf(pdf: &Pdf, max_pages: usize) -> Vec<Vec<LayoutLine>> {
    if max_pages == 0 {
        return Vec::new();
    }
    let max_inspect = max_pages.saturating_mul(4).clamp(16, MAX_INSPECT_PAGES);
    let mut cmap_cache: HashMap<(u32, i32), Arc<ToUnicodeCMap>> = HashMap::new();
    let mut pages = Vec::new();

    for page in pdf.pages().iter().take(max_inspect) {
        let lines = extract_single_page_lines(page, &mut cmap_cache);
        let min_alpha = if pages.is_empty() { 10 } else { 4 };
        if page_has_min_alpha(&lines, min_alpha) {
            pages.push(lines);
            if pages.len() >= max_pages {
                break;
            }
        }
    }

    pages
}

fn page_has_min_alpha(lines: &[LayoutLine], min_alpha: usize) -> bool {
    let total_alpha: usize =
        lines.iter().map(|line| line.text.chars().filter(|c| c.is_alphabetic()).count()).sum();
    total_alpha >= min_alpha
}

fn classify_font_dict(font_dict: &Dict<'_>) -> PdfFontKind {
    if let Some(base_font) = font_dict.get::<Name<'_>>(keys::BASE_FONT) {
        let kind = classify_pdf_font_name(base_font.as_str());
        if kind != PdfFontKind::Roman {
            return kind;
        }
    }
    if let Some(descendants) = font_dict.get::<Array<'_>>(keys::DESCENDANT_FONTS)
        && let Some(first) = descendants.iter::<Dict<'_>>().next()
        && let Some(base_font) = first.get::<Name<'_>>(keys::BASE_FONT)
    {
        let kind = classify_pdf_font_name(base_font.as_str());
        if kind != PdfFontKind::Roman {
            return kind;
        }
    }
    if let Some(desc) = font_dict.get::<Dict<'_>>(keys::FONT_DESC)
        && let Some(font_name) = desc.get::<Name<'_>>(keys::FONT_NAME)
    {
        return classify_pdf_font_name(font_name.as_str());
    }
    PdfFontKind::Roman
}

fn decode_page_contents(page: &Page<'_>) -> Option<Vec<u8>> {
    let raw_dict = page.raw();
    if let Some(stream) = raw_dict.get::<Stream<'_>>(keys::CONTENTS) {
        return decode_stream_bounded(&stream, MAX_DECOMPRESSED_STREAM_BYTES).map(Cow::into_owned);
    }
    let array = raw_dict.get::<Array<'_>>(keys::CONTENTS)?;
    let mut collected = Vec::new();
    for stream in array.filter_iter::<Stream<'_>>().take(MAX_CONTENT_STREAMS_PER_PAGE) {
        let remaining = MAX_DECOMPRESSED_STREAM_BYTES.saturating_sub(collected.len());
        if remaining == 0 {
            break;
        }
        if let Some(chunk) = decode_stream_bounded(&stream, remaining) {
            collected.extend_from_slice(&chunk);
            if collected.len() < MAX_DECOMPRESSED_STREAM_BYTES {
                collected.push(b' ');
            }
        }
    }
    (!collected.is_empty()).then_some(collected)
}

fn extract_single_page_lines(
    page: &Page<'_>,
    cmap_cache: &mut HashMap<(u32, i32), Arc<ToUnicodeCMap>>,
) -> Vec<LayoutLine> {
    let Some(content_bytes) = decode_page_contents(page) else {
        return Vec::new();
    };
    let mut resolver = PageFontResolver::new(page.resources().clone(), cmap_cache);
    let mut state = TextExtractorState::new();
    let mut active_xobjects = Vec::new();
    execute_ops(TypedIter::new(&content_bytes), &mut state, &mut resolver, 0, &mut active_xobjects);
    state.lines.iter().map(finalize_raw_line).collect()
}

struct PageFontResolver<'a, 'c> {
    scopes: Vec<(Resources<'a>, HashMap<Vec<u8>, ResolvedFont>)>,
    cmap_cache: &'c mut HashMap<(u32, i32), Arc<ToUnicodeCMap>>,
}

impl<'a, 'c> PageFontResolver<'a, 'c> {
    fn new(
        page_resources: Resources<'a>,
        cmap_cache: &'c mut HashMap<(u32, i32), Arc<ToUnicodeCMap>>,
    ) -> Self {
        Self { scopes: vec![(page_resources, HashMap::new())], cmap_cache }
    }

    fn resolve_font(&mut self, name: &[u8]) -> ResolvedFont {
        if let Some((_, cache)) = self.scopes.last()
            && let Some(cached) = cache.get(name)
        {
            return cached.clone();
        }

        let pdf_name = Name::new_unescaped(name);
        let resolved =
            self.scopes.iter().rev().find_map(|(res, _)| res.get_font(&pdf_name)).map_or_else(
                ResolvedFont::default,
                |font_dict| ResolvedFont {
                    kind: classify_font_dict(&font_dict),
                    cmap: load_font_tounicode(&font_dict, self.cmap_cache),
                },
            );

        if let Some((_, cache)) = self.scopes.last_mut() {
            cache.insert(name.to_vec(), resolved.clone());
        }
        resolved
    }

    fn enter_form_xobject(
        &mut self,
        name: &Name<'_>,
        active: &[(u32, i32)],
    ) -> Option<DecodedFormXObject> {
        let xobj = self.scopes.iter().rev().find_map(|(res, _)| res.get_x_object(name))?;
        if xobj.dict().get::<Name<'_>>(keys::SUBTYPE).as_deref() != Some(keys::FORM) {
            return None;
        }
        let obj_key = xobj
            .dict()
            .obj_id()
            .filter(|id| id.obj_number != 0)
            .map(|id| (id.obj_number, id.gen_number));
        if obj_key.is_some_and(|key| active.contains(&key)) {
            return None;
        }
        let decoded = decode_stream_bounded(&xobj, MAX_DECOMPRESSED_STREAM_BYTES)?;
        let data = decoded.into_owned();
        let matrix = parse_form_matrix(xobj.dict());
        let pushed_resources = xobj.dict().get::<Dict<'a>>(keys::RESOURCES).is_some_and(|res| {
            self.scopes.push((Resources::new(res), HashMap::new()));
            true
        });
        Some(DecodedFormXObject { data, matrix, obj_key, pushed_resources })
    }

    fn exit_form_xobject(&mut self, pushed_resources: bool) {
        if pushed_resources && self.scopes.len() > 1 {
            self.scopes.pop();
        }
    }
}

fn load_font_tounicode(
    font_dict: &Dict<'_>,
    cmap_cache: &mut HashMap<(u32, i32), Arc<ToUnicodeCMap>>,
) -> Option<Arc<ToUnicodeCMap>> {
    let tu_stream = font_dict.get::<Stream<'_>>(keys::TO_UNICODE)?;
    let cache_key = tu_stream
        .dict()
        .obj_id()
        .filter(|id| id.obj_number != 0)
        .map(|id| (id.obj_number, id.gen_number));
    if let Some(key) = cache_key
        && let Some(cached) = cmap_cache.get(&key)
    {
        return (!cached.is_empty()).then(|| Arc::clone(cached));
    }
    let decoded = decode_stream_bounded(&tu_stream, MAX_CMAP_STREAM_BYTES)?;
    let parsed = Arc::new(ToUnicodeCMap::parse(&decoded));
    if let Some(key) = cache_key {
        cmap_cache.insert(key, Arc::clone(&parsed));
    }
    (!parsed.is_empty()).then_some(parsed)
}

fn parse_form_matrix(dict: &Dict<'_>) -> Option<Affine2D> {
    let arr = dict.get::<Array<'_>>(keys::MATRIX)?;
    let mut vals = [Number::ZERO; 6];
    let mut count = 0usize;
    for obj in arr.iter::<Object<'_>>().take(6) {
        if let Object::Number(num) = obj {
            vals[count] = num;
            count += 1;
        } else {
            return None;
        }
    }
    if count == 6 { Affine2D::from_numbers(vals) } else { None }
}

#[derive(Clone)]
struct SavedGraphicsState {
    ctm: Affine2D,
    font: ResolvedFont,
    font_size: f32,
    leading: f32,
}

struct TextExtractorState {
    ctm: Affine2D,
    tm: Affine2D,
    tlm: Affine2D,
    gstack: Vec<SavedGraphicsState>,
    gstack_floor: usize,
    in_text: bool,
    font: ResolvedFont,
    font_size: f32,
    leading: f32,
    cur_x: f32,
    cur_y: f32,
    last_emit_width: f32,
    pending_inline_space: bool,
    ops_seen: usize,
    xobject_calls: usize,
    lines: Vec<RawLayoutLine>,
}

impl TextExtractorState {
    fn new() -> Self {
        Self {
            ctm: Affine2D::IDENTITY,
            tm: Affine2D::IDENTITY,
            tlm: Affine2D::IDENTITY,
            gstack: Vec::new(),
            gstack_floor: 0,
            in_text: false,
            font: ResolvedFont::default(),
            font_size: 10.0,
            leading: 12.0,
            cur_x: 0.0,
            cur_y: 0.0,
            last_emit_width: 0.0,
            pending_inline_space: false,
            ops_seen: 0,
            xobject_calls: 0,
            lines: Vec::new(),
        }
    }

    fn snapshot_graphics_state(&self) -> SavedGraphicsState {
        SavedGraphicsState {
            ctm: self.ctm,
            font: self.font.clone(),
            font_size: self.font_size,
            leading: self.leading,
        }
    }

    fn restore_snapshot(&mut self, saved: SavedGraphicsState) {
        self.ctm = saved.ctm;
        self.font = saved.font;
        self.font_size = saved.font_size;
        self.leading = saved.leading;
    }

    fn save_graphics_state(&mut self) {
        if self.gstack.len() < MAX_GRAPHICS_STACK {
            self.gstack.push(self.snapshot_graphics_state());
        }
    }

    fn restore_graphics_state(&mut self) {
        if self.gstack.len() > self.gstack_floor
            && let Some(saved) = self.gstack.pop()
        {
            self.restore_snapshot(saved);
        }
    }

    fn effective_font_size(&self) -> f32 {
        let trm = self.tm.concat(self.ctm);
        let scale = if trm.is_finite() { trm.scale_factor() } else { 1.0 };
        let eff_scale = if scale.is_finite() && scale > 0.01 { scale } else { 1.0 };
        (self.font_size * eff_scale).abs().clamp(4.0, 96.0)
    }

    const fn begin_text(&mut self) {
        self.in_text = true;
        self.tm = Affine2D::IDENTITY;
        self.tlm = Affine2D::IDENTITY;
        let (x, y) = self.ctm.origin();
        self.cur_x = x;
        self.cur_y = y;
        self.last_emit_width = 0.0;
        self.pending_inline_space = false;
    }

    fn move_text_matrix(&mut self, next_tlm: Affine2D) {
        if !next_tlm.is_finite() {
            return;
        }
        let rendered = next_tlm.concat(self.ctm);
        if !rendered.is_finite() {
            return;
        }
        self.tlm = next_tlm;
        self.tm = next_tlm;
        let (new_x, new_y) = rendered.origin();
        let fs = self.effective_font_size();
        if (new_y - self.cur_y).abs() <= fs * 0.45 {
            let gap = (new_x - self.cur_x) - self.last_emit_width;
            self.pending_inline_space = gap > fs * 0.11;
        } else {
            self.pending_inline_space = false;
        }
        self.cur_x = new_x;
        self.cur_y = new_y;
        self.last_emit_width = 0.0;
    }

    fn move_next_line(&mut self) {
        let next = Affine2D::translate(0.0, -self.leading).concat(self.tlm);
        if !next.is_finite() {
            return;
        }
        let next_trm = next.concat(self.ctm);
        if !next_trm.is_finite() {
            return;
        }
        self.tlm = next;
        self.tm = next;
        let (new_x, new_y) = next_trm.origin();
        self.cur_x = new_x;
        self.cur_y = new_y;
        self.last_emit_width = 0.0;
        self.pending_inline_space = false;
    }

    fn decode_bytes(&self, bytes: &[u8]) -> String {
        decode_content_bytes(bytes, self.font.cmap.as_deref(), self.font.kind)
    }

    fn emit_text(&mut self, piece: &str) {
        if piece.is_empty() || self.lines.len() >= MAX_LAYOUT_LINES {
            self.pending_inline_space = false;
            return;
        }
        let fs = self.effective_font_size();
        let y = self.cur_y;
        let width = estimate_text_width(piece, fs);
        let had_prev_emit = self.last_emit_width > 0.0;
        self.last_emit_width += width;
        let new_end_x = self.cur_x + self.last_emit_width;

        if let Some(last) = self.lines.last_mut()
            && (last.y - y).abs() <= last.font_size.max(fs) * 0.45
        {
            let space_before = self.pending_inline_space
                || (!had_prev_emit && (self.cur_x - last.end_x) > fs * 0.11);
            last.spans.push(LineSpan {
                text: piece.to_owned(),
                font_kind: self.font.kind,
                font_size: fs,
                y,
                space_before,
            });
            if fs > last.font_size {
                last.font_size = fs;
                last.y = y;
            }
            last.end_x = last.end_x.max(new_end_x);
            self.pending_inline_space = false;
            return;
        }

        self.lines.push(RawLayoutLine {
            spans: vec![LineSpan {
                text: piece.to_owned(),
                font_kind: self.font.kind,
                font_size: fs,
                y,
                space_before: false,
            }],
            font_size: fs,
            y,
            end_x: new_end_x,
        });
        self.pending_inline_space = false;
    }

    fn show_text_array(&mut self, arr: &Array<'_>) {
        let mut buf = String::new();
        for item in arr.iter::<Object<'_>>().take(MAX_TJ_ARRAY_ITEMS) {
            match item {
                Object::String(text) => {
                    buf.push_str(&self.decode_bytes(text.as_bytes()));
                }
                Object::Number(kern)
                    if kern.as_f32() <= -140.0 && !buf.is_empty() && !buf.ends_with(' ') =>
                {
                    buf.push(' ');
                }
                _ => {}
            }
        }
        self.emit_text(&buf);
    }
}

fn execute_ops(
    mut ops: TypedIter<'_>,
    state: &mut TextExtractorState,
    resolver: &mut PageFontResolver<'_, '_>,
    depth: usize,
    active_xobjects: &mut Vec<(u32, i32)>,
) {
    while let Some(op) = ops.next() {
        if state.ops_seen >= MAX_OPS_PER_PAGE || state.lines.len() >= MAX_LAYOUT_LINES {
            break;
        }
        state.ops_seen += 1;

        match op {
            TypedInstruction::SaveState(_) => state.save_graphics_state(),
            TypedInstruction::RestoreState(_) => state.restore_graphics_state(),
            TypedInstruction::Transform(ops::Transform(m0, m1, m2, m3, m4, m5)) => {
                if let Some(mat) = Affine2D::from_numbers([m0, m1, m2, m3, m4, m5]) {
                    let next = mat.concat(state.ctm);
                    if next.is_finite() {
                        state.ctm = next;
                    }
                }
            }
            TypedInstruction::BeginText(_) => state.begin_text(),
            TypedInstruction::EndText(_) => {
                state.in_text = false;
                state.pending_inline_space = false;
            }
            TypedInstruction::TextFont(ops::TextFont(font_name, size)) => {
                state.font = resolver.resolve_font(font_name.as_ref());
                let sz = size.as_f32();
                if sz.is_finite() && sz.abs() > 1e-4 {
                    state.font_size = sz.abs();
                }
            }
            TypedInstruction::TextLeading(ops::TextLeading(leading)) => {
                let l = leading.as_f32();
                if l.is_finite() {
                    state.leading = l;
                }
            }
            TypedInstruction::NextLine(ops::NextLine(tx, ty)) if state.in_text => {
                let (dx, dy) = (tx.as_f32(), ty.as_f32());
                if dx.is_finite() && dy.is_finite() {
                    let next = Affine2D::translate(dx, dy).concat(state.tlm);
                    state.move_text_matrix(next);
                }
            }
            TypedInstruction::NextLineAndSetLeading(ops::NextLineAndSetLeading(tx, ty))
                if state.in_text =>
            {
                let (dx, dy) = (tx.as_f32(), ty.as_f32());
                if dx.is_finite() && dy.is_finite() {
                    state.leading = -dy;
                    let next = Affine2D::translate(dx, dy).concat(state.tlm);
                    state.move_text_matrix(next);
                }
            }
            TypedInstruction::SetTextMatrix(ops::SetTextMatrix(m0, m1, m2, m3, m4, m5))
                if state.in_text =>
            {
                if let Some(mat) = Affine2D::from_numbers([m0, m1, m2, m3, m4, m5]) {
                    state.move_text_matrix(mat);
                }
            }
            TypedInstruction::NextLineUsingLeading(_) if state.in_text => state.move_next_line(),
            TypedInstruction::ShowText(ops::ShowText(text)) if state.in_text => {
                let decoded = state.decode_bytes(text.as_bytes());
                state.emit_text(&decoded);
            }
            TypedInstruction::NextLineAndShowText(ops::NextLineAndShowText(text))
            | TypedInstruction::ShowTextWithParameters(ops::ShowTextWithParameters(_, _, text))
                if state.in_text =>
            {
                state.move_next_line();
                let decoded = state.decode_bytes(text.as_bytes());
                state.emit_text(&decoded);
            }
            TypedInstruction::ShowTexts(ops::ShowTexts(arr)) if state.in_text => {
                state.show_text_array(arr);
            }
            TypedInstruction::XObject(ops::XObject(name))
                if depth < MAX_XOBJECT_DEPTH && state.xobject_calls < MAX_XOBJECTS_PER_PAGE =>
            {
                invoke_form_xobject(name, state, resolver, depth, active_xobjects);
            }
            _ => {}
        }
    }
}

fn invoke_form_xobject(
    name: &Name<'_>,
    state: &mut TextExtractorState,
    resolver: &mut PageFontResolver<'_, '_>,
    depth: usize,
    active_xobjects: &mut Vec<(u32, i32)>,
) {
    let Some(form) = resolver.enter_form_xobject(name, active_xobjects) else {
        return;
    };
    state.xobject_calls += 1;

    // Isolate the Form XObject's graphics state on the Rust call stack so unbalanced `q`/`Q` or
    // `MAX_GRAPHICS_STACK` overflow inside the XObject cannot corrupt the parent page's state.
    let saved_state = state.snapshot_graphics_state();
    let saved_gstack_len = state.gstack.len();
    let saved_gstack_floor = state.gstack_floor;
    let saved_in_text = state.in_text;
    state.gstack_floor = saved_gstack_len;
    state.in_text = false;

    if let Some(mat) = form.matrix {
        let next = mat.concat(state.ctm);
        if next.is_finite() {
            state.ctm = next;
        }
    }
    if let Some(key) = form.obj_key {
        active_xobjects.push(key);
    }
    execute_ops(TypedIter::new(&form.data), state, resolver, depth + 1, active_xobjects);
    if form.obj_key.is_some() {
        active_xobjects.pop();
    }

    state.gstack.truncate(saved_gstack_len);
    state.gstack_floor = saved_gstack_floor;
    state.in_text = saved_in_text;
    state.restore_snapshot(saved_state);
    resolver.exit_form_xobject(form.pushed_resources);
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
