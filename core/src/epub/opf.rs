use std::{
    collections::{HashMap, HashSet},
    io::{Read, Seek},
    path::Path,
};

use quick_xml::{Reader, events::Event};

use super::{
    EpubError, EpubIdentifier, EpubMetadata, EpubSpineItem, EpubVersion,
    archive::{
        EpubArchive, MAX_EPUB_CHAPTER_BYTES, MAX_EPUB_SPINE_ITEMS, MAX_EPUB_ZIP_ENTRIES,
        normalize_raster_image_media_type, resolve_epub_href,
    },
};
use crate::{
    document_meta::{
        collapse_whitespace, is_valid_isbn_checksum, normalize_isbn, parse_publication_date_str,
    },
    html::{
        HtmlSanitizer, MAX_SUMMARY_CHARS,
        dom::{DomNode, parse_html_document},
    },
    xml_util::{
        decode_entity, decode_text, doctype_contains_external_entity, find_non_empty_attr_local,
    },
};

const NCX_MEDIA_TYPE: &str = "application/x-dtbncx+xml";

#[derive(Debug, Clone)]
pub(super) struct ManifestEntry {
    pub(super) id: String,
    pub(super) path: String,
    pub(super) media_type: String,
    pub(super) properties: Vec<String>,
}

impl ManifestEntry {
    #[must_use]
    pub(super) fn has_property(&self, expected: &str) -> bool {
        self.properties.iter().any(|p| p.eq_ignore_ascii_case(expected))
    }

    #[must_use]
    pub(super) fn is_xhtml_like(&self) -> bool {
        let lower = self.media_type.to_ascii_lowercase();
        matches!(lower.as_str(), "application/xhtml+xml" | "text/html" | "application/x-dtbook+xml")
            || Path::new(&self.path).extension().is_some_and(|ext| {
                ext.eq_ignore_ascii_case("xhtml")
                    || ext.eq_ignore_ascii_case("html")
                    || ext.eq_ignore_ascii_case("htm")
            })
    }

    #[must_use]
    pub(super) fn raster_image_media_type(&self) -> Option<&'static str> {
        normalize_raster_image_media_type(Some(&self.media_type), &self.path)
    }
}

pub(super) struct ParsedOpf {
    pub(super) package_path: String,
    pub(super) metadata: EpubMetadata,
    manifest_by_path: HashMap<String, ManifestEntry>,
    manifest_by_lower_path: HashMap<String, ManifestEntry>,
    pub(super) spine: Vec<EpubSpineItem>,
    spine_index_by_path: HashMap<String, u32>,
    spine_index_by_lower_path: HashMap<String, u32>,
    pub(super) nav_path: Option<String>,
    pub(super) ncx_path: Option<String>,
    pub(super) guide_cover_path: Option<String>,
    pub(super) guide_bodymatter_path: Option<String>,
    pub(super) guide_toc_path: Option<String>,
}

impl ParsedOpf {
    #[must_use]
    pub(super) fn manifest_entry(&self, path: &str) -> Option<&ManifestEntry> {
        self.manifest_by_path
            .get(path)
            .or_else(|| self.manifest_by_lower_path.get(&path.to_ascii_lowercase()))
    }

    #[must_use]
    pub(super) fn spine_index_for_path(&self, path: &str) -> Option<u32> {
        self.spine_index_by_path
            .get(path)
            .copied()
            .or_else(|| self.spine_index_by_lower_path.get(&path.to_ascii_lowercase()).copied())
    }
}

#[derive(Default)]
struct RawTitle {
    id: Option<String>,
    text: String,
}

#[derive(Default)]
struct RawCreator {
    id: Option<String>,
    text: String,
    role: Option<String>,
}

#[derive(Default)]
struct RawContributor {
    id: Option<String>,
    text: String,
    role: Option<String>,
}

#[derive(Default)]
struct RawIdentifier {
    id: Option<String>,
    scheme: Option<String>,
    value: String,
}

#[derive(Default)]
struct RawDate {
    event: Option<String>,
    value: String,
}

#[derive(Default)]
struct RawMetaProperty {
    id: Option<String>,
    property: String,
    refines: Option<String>,
    text: String,
}

#[derive(Default)]
struct OpfAccumulator {
    version: EpubVersion,
    titles: Vec<RawTitle>,
    creators: Vec<RawCreator>,
    contributors: Vec<RawContributor>,
    identifiers: Vec<RawIdentifier>,
    dates: Vec<RawDate>,
    raw_descriptions: Vec<String>,
    publishers: Vec<String>,
    languages: Vec<String>,
    subjects: Vec<String>,
    meta_properties: Vec<RawMetaProperty>,
    meta_cover_id: Option<String>,
    calibre_series: Option<String>,
    calibre_series_index: Option<String>,
    manifest: Vec<ManifestEntry>,
    spine_toc_id: Option<String>,
    spine_refs: Vec<(String, bool)>,
    guide_cover_path: Option<String>,
    guide_bodymatter_path: Option<String>,
    guide_toc_path: Option<String>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum OpfSection {
    Root,
    Metadata,
    Manifest,
    Spine,
    Guide,
}

enum ActiveTextElement {
    Title(RawTitle),
    Creator(RawCreator),
    Contributor(RawContributor),
    Identifier(RawIdentifier),
    Date(RawDate),
    Description(String),
    Publisher(String),
    Language(String),
    Subject(String),
    MetaProperty(RawMetaProperty),
}

impl ActiveTextElement {
    fn push_str(&mut self, s: &str) {
        match self {
            Self::Title(v) => v.text.push_str(s),
            Self::Creator(v) => v.text.push_str(s),
            Self::Contributor(v) => v.text.push_str(s),
            Self::Description(v) | Self::Publisher(v) | Self::Language(v) | Self::Subject(v) => {
                v.push_str(s);
            }
            Self::Identifier(v) => v.value.push_str(s),
            Self::Date(v) => v.value.push_str(s),
            Self::MetaProperty(v) => v.text.push_str(s),
        }
    }

    fn finish(self, acc: &mut OpfAccumulator) {
        match self {
            Self::Title(mut v) => {
                v.text = collapse_whitespace(&v.text);
                if !v.text.is_empty() {
                    acc.titles.push(v);
                }
            }
            Self::Creator(mut v) => {
                v.text = collapse_whitespace(&v.text);
                if !v.text.is_empty() {
                    acc.creators.push(v);
                }
            }
            Self::Contributor(mut v) => {
                v.text = collapse_whitespace(&v.text);
                if !v.text.is_empty() {
                    acc.contributors.push(v);
                }
            }
            Self::Identifier(mut v) => {
                v.value = collapse_whitespace(&v.value);
                if !v.value.is_empty() {
                    acc.identifiers.push(v);
                }
            }
            Self::Date(mut v) => {
                v.value = collapse_whitespace(&v.value);
                if !v.value.is_empty() {
                    acc.dates.push(v);
                }
            }
            Self::Description(raw) => {
                if !raw.trim().is_empty() {
                    acc.raw_descriptions.push(raw);
                }
            }
            Self::Publisher(raw) => {
                let clean = collapse_whitespace(&raw);
                if !clean.is_empty() {
                    acc.publishers.push(clean);
                }
            }
            Self::Language(raw) => {
                let clean = collapse_whitespace(&raw);
                if !clean.is_empty() {
                    acc.languages.push(clean);
                }
            }
            Self::Subject(raw) => {
                let clean = collapse_whitespace(&raw);
                if !clean.is_empty() {
                    acc.subjects.push(clean);
                }
            }
            Self::MetaProperty(mut v) => {
                v.text = collapse_whitespace(&v.text);
                if !v.property.is_empty() && !v.text.is_empty() {
                    acc.meta_properties.push(v);
                }
            }
        }
    }
}

pub(super) fn parse_opf_package<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    package_path: &str,
    xml: &str,
) -> Result<ParsedOpf, EpubError> {
    let acc = scan_opf_xml(package_path, xml)?;
    finalize_parsed_opf(archive, package_path, acc)
}

fn handle_active_nested_start(
    tag: &quick_xml::events::BytesStart<'_>,
    is_empty: bool,
    elem_depth: usize,
    active_el: &mut ActiveTextElement,
    ignored_nested_depth: &mut Option<usize>,
) {
    if ignored_nested_depth.is_some() {
        return;
    }
    let local = tag.local_name().as_ref().to_ascii_lowercase();
    if !is_empty && matches!(local.as_str(), "script" | "style") {
        *ignored_nested_depth = Some(elem_depth);
    } else if (!is_empty && matches!(local.as_str(), "p" | "br" | "div" | "li"))
        || (is_empty && local == "br")
    {
        active_el.push_str(" ");
    }
}

struct OpfScanState {
    acc: OpfAccumulator,
    section: OpfSection,
    in_legacy_meta_wrapper: bool,
    xml_depth: usize,
    active: Option<(usize, ActiveTextElement)>,
    ignored_nested_depth: Option<usize>,
}

impl OpfScanState {
    fn new() -> Self {
        Self {
            acc: OpfAccumulator::default(),
            section: OpfSection::Root,
            in_legacy_meta_wrapper: false,
            xml_depth: 0,
            active: None,
            ignored_nested_depth: None,
        }
    }

    fn handle_open_tag(
        &mut self,
        tag: &quick_xml::events::BytesStart<'_>,
        is_empty: bool,
        package_path: &str,
    ) {
        let elem_depth = self.xml_depth;
        if !is_empty {
            self.xml_depth += 1;
        }
        if let Some((_, ref mut active_el)) = self.active {
            handle_active_nested_start(
                tag,
                is_empty,
                elem_depth,
                active_el,
                &mut self.ignored_nested_depth,
            );
            return;
        }
        let local = tag.local_name().as_ref().to_ascii_lowercase();
        match (self.section, elem_depth, local.as_str()) {
            (OpfSection::Root, 0, "package") => {
                if let Some(ver) = find_non_empty_attr_local(tag, "version") {
                    self.acc.version = parse_epub_version(&ver);
                }
            }
            (OpfSection::Root, 1, "metadata") if !is_empty => self.section = OpfSection::Metadata,
            (OpfSection::Root, 1, "manifest") if !is_empty => self.section = OpfSection::Manifest,
            (OpfSection::Root, 1, "spine") => {
                if let Some(toc_id) = find_non_empty_attr_local(tag, "toc") {
                    self.acc.spine_toc_id = Some(toc_id);
                }
                if !is_empty {
                    self.section = OpfSection::Spine;
                }
            }
            (OpfSection::Root, 1, "guide") if !is_empty => self.section = OpfSection::Guide,
            (OpfSection::Metadata, 2, "dc-metadata" | "x-metadata") if !is_empty => {
                self.in_legacy_meta_wrapper = true;
            }
            (OpfSection::Metadata, 2, _) => {
                handle_metadata_tag(
                    tag,
                    &local,
                    is_empty,
                    elem_depth,
                    &mut self.active,
                    &mut self.acc,
                );
            }
            (OpfSection::Metadata, 3, _) if self.in_legacy_meta_wrapper => {
                handle_metadata_tag(
                    tag,
                    &local,
                    is_empty,
                    elem_depth,
                    &mut self.active,
                    &mut self.acc,
                );
            }
            (OpfSection::Manifest, 2, "item") => {
                handle_manifest_item(tag, package_path, &mut self.acc);
            }
            (OpfSection::Spine, 2, "itemref") => handle_spine_itemref(tag, &mut self.acc),
            (OpfSection::Guide, 2, "reference") => {
                handle_guide_reference(tag, package_path, &mut self.acc);
            }
            _ => {}
        }
    }

    fn handle_end_tag(&mut self, tag: &quick_xml::events::BytesEnd<'_>) {
        self.xml_depth = self.xml_depth.saturating_sub(1);
        if self.ignored_nested_depth == Some(self.xml_depth) {
            self.ignored_nested_depth = None;
        }
        let local = tag.local_name().as_ref().to_ascii_lowercase();
        if let Some((active_depth, _)) = self.active {
            if self.xml_depth == active_depth {
                self.ignored_nested_depth = None;
                if let Some((_, finished)) = self.active.take() {
                    finished.finish(&mut self.acc);
                }
            } else if self.ignored_nested_depth.is_none()
                && let Some((_, ref mut active_el)) = self.active
                && matches!(local.as_str(), "p" | "div" | "li")
            {
                active_el.push_str(" ");
            }
        } else if self.xml_depth == 2
            && self.section == OpfSection::Metadata
            && matches!(local.as_str(), "dc-metadata" | "x-metadata")
        {
            self.in_legacy_meta_wrapper = false;
        } else if self.xml_depth == 1
            && matches!(local.as_str(), "metadata" | "manifest" | "spine" | "guide")
        {
            self.section = OpfSection::Root;
            self.in_legacy_meta_wrapper = false;
        }
    }
}

fn scan_opf_xml(package_path: &str, xml: &str) -> Result<OpfAccumulator, EpubError> {
    let mut reader = Reader::from_str(xml);
    let mut state = OpfScanState::new();

    loop {
        match reader.read_event() {
            Ok(Event::DocType(dt)) => {
                if doctype_contains_external_entity(dt.as_ref()) {
                    return Err(EpubError::ExternalDtdBlocked);
                }
            }
            Ok(Event::Start(ref tag)) => state.handle_open_tag(tag, false, package_path),
            Ok(Event::Empty(ref tag)) => state.handle_open_tag(tag, true, package_path),
            Ok(Event::Text(ref text)) if state.ignored_nested_depth.is_none() => {
                if let Some((_, ref mut el)) = state.active {
                    el.push_str(&decode_text(text));
                }
            }
            Ok(Event::CData(ref cdata)) if state.ignored_nested_depth.is_none() => {
                if let Some((_, ref mut el)) = state.active {
                    el.push_str(cdata.as_ref());
                }
            }
            Ok(Event::GeneralRef(ref entity)) if state.ignored_nested_depth.is_none() => {
                if let Some((_, ref mut el)) = state.active {
                    el.push_str(&decode_entity(entity));
                }
            }
            Ok(Event::End(ref tag)) => state.handle_end_tag(tag),
            Ok(Event::Eof) => break,
            Err(err) => {
                return Err(EpubError::MalformedXml {
                    path: package_path.to_owned(),
                    message: err.to_string(),
                });
            }
            _ => {}
        }
    }
    if let Some((_, finished)) = state.active.take() {
        finished.finish(&mut state.acc);
    }
    Ok(state.acc)
}

fn handle_metadata_tag(
    tag: &quick_xml::events::BytesStart<'_>,
    local: &str,
    is_empty: bool,
    elem_depth: usize,
    active: &mut Option<(usize, ActiveTextElement)>,
    acc: &mut OpfAccumulator,
) {
    if local == "meta" {
        let name = find_non_empty_attr_local(tag, "name");
        let content = find_non_empty_attr_local(tag, "content");
        if let (Some(n), Some(c)) = (name.as_deref(), content.as_deref()) {
            if n.eq_ignore_ascii_case("cover") && acc.meta_cover_id.is_none() {
                acc.meta_cover_id = Some(c.to_owned());
            } else if n.eq_ignore_ascii_case("calibre:series") && acc.calibre_series.is_none() {
                acc.calibre_series = Some(collapse_whitespace(c));
            } else if n.eq_ignore_ascii_case("calibre:series_index")
                && acc.calibre_series_index.is_none()
            {
                acc.calibre_series_index = Some(c.trim().to_owned());
            }
        }
        if !is_empty && let Some(property) = find_non_empty_attr_local(tag, "property") {
            *active = Some((
                elem_depth,
                ActiveTextElement::MetaProperty(RawMetaProperty {
                    id: find_non_empty_attr_local(tag, "id"),
                    property: property.to_ascii_lowercase(),
                    refines: find_non_empty_attr_local(tag, "refines")
                        .map(|r| r.trim_start_matches('#').to_owned()),
                    text: String::new(),
                }),
            ));
        }
        return;
    }
    if is_empty {
        return;
    }
    let next = match local {
        "title" => Some(ActiveTextElement::Title(RawTitle {
            id: find_non_empty_attr_local(tag, "id"),
            text: String::new(),
        })),
        "creator" => Some(ActiveTextElement::Creator(RawCreator {
            id: find_non_empty_attr_local(tag, "id"),
            text: String::new(),
            role: find_non_empty_attr_local(tag, "role").map(|r| r.to_ascii_lowercase()),
        })),
        "contributor" => Some(ActiveTextElement::Contributor(RawContributor {
            id: find_non_empty_attr_local(tag, "id"),
            text: String::new(),
            role: find_non_empty_attr_local(tag, "role").map(|r| r.to_ascii_lowercase()),
        })),
        "identifier" => Some(ActiveTextElement::Identifier(RawIdentifier {
            id: find_non_empty_attr_local(tag, "id"),
            scheme: find_non_empty_attr_local(tag, "scheme").map(|s| s.to_ascii_lowercase()),
            value: String::new(),
        })),
        "date" => Some(ActiveTextElement::Date(RawDate {
            event: find_non_empty_attr_local(tag, "event").map(|e| e.to_ascii_lowercase()),
            value: String::new(),
        })),
        "description" => Some(ActiveTextElement::Description(String::new())),
        "publisher" => Some(ActiveTextElement::Publisher(String::new())),
        "language" => Some(ActiveTextElement::Language(String::new())),
        "subject" => Some(ActiveTextElement::Subject(String::new())),
        _ => None,
    };
    if let Some(el) = next {
        *active = Some((elem_depth, el));
    }
}

fn handle_manifest_item(
    tag: &quick_xml::events::BytesStart<'_>,
    package_path: &str,
    acc: &mut OpfAccumulator,
) {
    if acc.manifest.len() >= MAX_EPUB_ZIP_ENTRIES * 2 {
        return;
    }
    let Some(id) = find_non_empty_attr_local(tag, "id") else {
        return;
    };
    let Some(raw_href) = find_non_empty_attr_local(tag, "href") else {
        return;
    };
    let Some((path, _)) = resolve_epub_href(package_path, &raw_href) else {
        return;
    };
    let media_type =
        find_non_empty_attr_local(tag, "media-type").unwrap_or_default().to_ascii_lowercase();
    let properties = find_non_empty_attr_local(tag, "properties")
        .map_or_default(|p| p.split_whitespace().map(str::to_owned).collect());
    acc.manifest.push(ManifestEntry { id, path, media_type, properties });
}

fn handle_spine_itemref(tag: &quick_xml::events::BytesStart<'_>, acc: &mut OpfAccumulator) {
    if acc.spine_refs.len() >= MAX_EPUB_SPINE_ITEMS {
        return;
    }
    let Some(idref) = find_non_empty_attr_local(tag, "idref") else {
        return;
    };
    let linear =
        find_non_empty_attr_local(tag, "linear").is_none_or(|v| !v.eq_ignore_ascii_case("no"));
    acc.spine_refs.push((idref, linear));
}

fn handle_guide_reference(
    tag: &quick_xml::events::BytesStart<'_>,
    package_path: &str,
    acc: &mut OpfAccumulator,
) {
    let Some(ref_type) = find_non_empty_attr_local(tag, "type") else {
        return;
    };
    let Some(raw_href) = find_non_empty_attr_local(tag, "href") else {
        return;
    };
    let Some((path, _)) = resolve_epub_href(package_path, &raw_href) else {
        return;
    };
    match ref_type.to_ascii_lowercase().as_str() {
        "cover" if acc.guide_cover_path.is_none() => acc.guide_cover_path = Some(path),
        "text" | "bodymatter" | "start" if acc.guide_bodymatter_path.is_none() => {
            acc.guide_bodymatter_path = Some(path);
        }
        "toc" if acc.guide_toc_path.is_none() => acc.guide_toc_path = Some(path),
        _ => {}
    }
}

struct IndexedManifest {
    ordered: Vec<ManifestEntry>,
    by_id: HashMap<String, ManifestEntry>,
    by_path: HashMap<String, ManifestEntry>,
    by_lower_path: HashMap<String, ManifestEntry>,
    nav_path: Option<String>,
    ncx_path: Option<String>,
}

fn index_manifest(ordered: Vec<ManifestEntry>, spine_toc_id: Option<&str>) -> IndexedManifest {
    let mut by_id = HashMap::with_capacity(ordered.len());
    let mut by_path = HashMap::with_capacity(ordered.len());
    let mut by_lower_path = HashMap::with_capacity(ordered.len());
    let mut nav_path: Option<String> = None;
    let mut ncx_path: Option<String> = None;

    for entry in &ordered {
        if nav_path.is_none() && entry.has_property("nav") {
            nav_path = Some(entry.path.clone());
        }
        if ncx_path.is_none() && entry.media_type.eq_ignore_ascii_case(NCX_MEDIA_TYPE) {
            ncx_path = Some(entry.path.clone());
        }
        by_path.entry(entry.path.clone()).or_insert_with(|| entry.clone());
        by_lower_path.entry(entry.path.to_ascii_lowercase()).or_insert_with(|| entry.clone());
        by_id.entry(entry.id.clone()).or_insert_with(|| entry.clone());
    }
    if let Some(toc_id) = spine_toc_id
        && let Some(item) = by_id.get(toc_id)
    {
        ncx_path = Some(item.path.clone());
    }
    IndexedManifest { ordered, by_id, by_path, by_lower_path, nav_path, ncx_path }
}

fn finalize_parsed_opf<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    package_path: &str,
    acc: OpfAccumulator,
) -> Result<ParsedOpf, EpubError> {
    let manifest = index_manifest(acc.manifest, acc.spine_toc_id.as_deref());

    let mut spine = Vec::with_capacity(acc.spine_refs.len());
    let mut spine_index_by_path = HashMap::with_capacity(acc.spine_refs.len());
    let mut spine_index_by_lower_path = HashMap::with_capacity(acc.spine_refs.len());
    for (idref, linear) in acc.spine_refs {
        let Some(item) = manifest.by_id.get(&idref) else {
            continue;
        };
        if !archive.contains_path(&item.path) {
            continue;
        }
        let Ok(index) = u32::try_from(spine.len()) else {
            break;
        };
        spine_index_by_path.entry(item.path.clone()).or_insert(index);
        spine_index_by_lower_path.entry(item.path.to_ascii_lowercase()).or_insert(index);
        spine.push(EpubSpineItem {
            index,
            idref,
            path: item.path.clone(),
            media_type: item.media_type.clone(),
            linear,
        });
    }

    if spine.is_empty() {
        return Err(EpubError::MalformedXml {
            path: package_path.to_owned(),
            message: "OPF package spine contains no readable entries".to_owned(),
        });
    }

    let refinements = index_refinements(&acc.meta_properties);
    let (title, subtitle) = resolve_title_and_subtitle(&acc.titles, &refinements);
    let (authors, contributors) =
        resolve_authors_and_contributors(&acc.creators, &acc.contributors, &refinements);
    let (isbn, identifiers) = resolve_identifiers(&acc.identifiers, &refinements);
    let (published_at, release_year) = resolve_publication_date(&acc.dates);
    let (series_name, series_index) = resolve_series(
        &acc.meta_properties,
        &refinements,
        acc.calibre_series,
        acc.calibre_series_index,
    );
    let description = acc.raw_descriptions.iter().find_map(|raw| {
        let clean = HtmlSanitizer::plain_text_excerpt(raw, MAX_SUMMARY_CHARS);
        (!clean.is_empty()).then_some(clean)
    });
    let (cover_path, cover_media_type) = resolve_cover_image(
        archive,
        package_path,
        &manifest.ordered,
        &manifest.by_id,
        &manifest.by_path,
        &manifest.by_lower_path,
        acc.meta_cover_id.as_deref(),
        acc.guide_cover_path.as_deref(),
    );

    let mut seen_subjects = HashSet::new();
    let subjects: Vec<String> =
        acc.subjects.into_iter().filter(|s| seen_subjects.insert(s.to_ascii_lowercase())).collect();

    let metadata = EpubMetadata {
        title,
        subtitle,
        authors,
        contributors,
        description,
        publisher: acc.publishers.into_iter().next(),
        language: acc.languages.into_iter().next(),
        published_at,
        release_year,
        isbn,
        identifiers,
        subjects,
        series_name,
        series_index,
        cover_path,
        cover_media_type,
        epub_version: acc.version,
    };

    Ok(ParsedOpf {
        package_path: package_path.to_owned(),
        metadata,
        manifest_by_path: manifest.by_path,
        manifest_by_lower_path: manifest.by_lower_path,
        spine,
        spine_index_by_path,
        spine_index_by_lower_path,
        nav_path: manifest.nav_path,
        ncx_path: manifest.ncx_path,
        guide_cover_path: acc.guide_cover_path,
        guide_bodymatter_path: acc.guide_bodymatter_path,
        guide_toc_path: acc.guide_toc_path,
    })
}

fn index_refinements(props: &[RawMetaProperty]) -> HashMap<String, HashMap<String, Vec<String>>> {
    let mut map: HashMap<String, HashMap<String, Vec<String>>> = HashMap::new();
    for p in props {
        if let Some(ref target) = p.refines {
            map.entry(target.clone())
                .or_default()
                .entry(p.property.clone())
                .or_default()
                .push(p.text.clone());
        }
    }
    map
}

fn resolve_title_and_subtitle(
    titles: &[RawTitle],
    refinements: &HashMap<String, HashMap<String, Vec<String>>>,
) -> (Option<String>, Option<String>) {
    if titles.is_empty() {
        return (None, None);
    }
    let mut main_title: Option<String> = None;
    let mut subtitle: Option<String> = None;
    let mut untyped: Vec<&str> = Vec::new();

    for t in titles {
        let title_type =
            t.id.as_deref()
                .and_then(|id| refinements.get(id))
                .and_then(|m| m.get("title-type"))
                .and_then(|vals| vals.first())
                .map(|s| s.trim().to_ascii_lowercase());
        match title_type.as_deref() {
            Some("main") if main_title.is_none() => main_title = Some(t.text.clone()),
            Some("subtitle") if subtitle.is_none() => subtitle = Some(t.text.clone()),
            None => untyped.push(&t.text),
            _ => {}
        }
    }

    let mut untyped_iter = untyped.into_iter();
    if main_title.is_none() {
        main_title = untyped_iter.next().map(str::to_owned);
    }
    if subtitle.is_none() {
        subtitle = untyped_iter.next().map(str::to_owned);
    }
    if main_title.is_none() {
        main_title = titles.first().map(|t| t.text.clone());
    }
    (main_title, subtitle)
}

fn resolve_authors_and_contributors(
    creators: &[RawCreator],
    extra_contributors: &[RawContributor],
    refinements: &HashMap<String, HashMap<String, Vec<String>>>,
) -> (Vec<String>, Vec<String>) {
    let mut primary_authors = Vec::new();
    let mut secondary_creators = Vec::new();
    let mut other_contributors = Vec::new();
    let mut seen_primary = HashSet::new();
    let mut seen_secondary = HashSet::new();

    for c in creators {
        let mut roles: Vec<String> = c
            .id
            .as_deref()
            .and_then(|id| refinements.get(id))
            .and_then(|m| m.get("role"))
            .map_or_default(|vals| vals.iter().map(|r| r.trim().to_ascii_lowercase()).collect());
        if let Some(ref attr_role) = c.role {
            roles.push(attr_role.clone());
        }
        let is_author =
            roles.is_empty() || roles.iter().any(|r| matches!(r.as_str(), "" | "aut" | "author"));
        let is_book_producer = !roles.is_empty() && roles.iter().all(|r| r == "bkp");
        if is_book_producer {
            continue;
        }
        let key = c.text.to_ascii_lowercase();
        if is_author {
            if seen_primary.insert(key) {
                primary_authors.push(c.text.clone());
            }
        } else if seen_secondary.insert(key) {
            secondary_creators.push(c.text.clone());
        }
    }

    // Only non-author `<dc:creator>` entries (never `<dc:contributor>`) can act as fallback
    // authors when an EPUB omits primary `aut` roles.
    let (authors, mut contributors) =
        if primary_authors.is_empty() && !secondary_creators.is_empty() {
            (secondary_creators, Vec::new())
        } else {
            (primary_authors, secondary_creators)
        };

    let author_keys: HashSet<String> = authors.iter().map(|a| a.to_ascii_lowercase()).collect();
    let mut contrib_keys: HashSet<String> =
        contributors.iter().map(|c| c.to_ascii_lowercase()).collect();

    for contrib in extra_contributors {
        let mut roles: Vec<String> = contrib
            .id
            .as_deref()
            .and_then(|id| refinements.get(id))
            .and_then(|m| m.get("role"))
            .map_or_default(|vals| vals.iter().map(|r| r.trim().to_ascii_lowercase()).collect());
        if let Some(ref attr_role) = contrib.role {
            roles.push(attr_role.clone());
        }
        if !roles.is_empty() && roles.iter().all(|r| r == "bkp") {
            continue;
        }
        let key = contrib.text.to_ascii_lowercase();
        if !author_keys.contains(&key) && contrib_keys.insert(key) {
            other_contributors.push(contrib.text.clone());
        }
    }
    contributors.extend(other_contributors);
    (authors, contributors)
}

fn resolve_identifiers(
    raw_identifiers: &[RawIdentifier],
    refinements: &HashMap<String, HashMap<String, Vec<String>>>,
) -> (Option<String>, Vec<EpubIdentifier>) {
    let mut explicit_isbn: Option<String> = None;
    let mut bare_isbn: Option<String> = None;
    let mut out = Vec::with_capacity(raw_identifiers.len());

    for ident in raw_identifiers {
        let refined_scheme = ident
            .id
            .as_deref()
            .and_then(|id| refinements.get(id))
            .and_then(|m| m.get("identifier-type"))
            .and_then(|vals| vals.first())
            .map(|s| s.trim().to_ascii_lowercase());
        let scheme = ident.scheme.clone().or(refined_scheme);
        let is_explicit_isbn =
            scheme.as_deref().is_some_and(|s| s.contains("isbn") || matches!(s, "02" | "15"))
                || ident.value.to_ascii_lowercase().contains("isbn");

        if is_explicit_isbn && explicit_isbn.is_none() {
            explicit_isbn = normalize_isbn(&ident.value);
        } else if !is_explicit_isbn
            && explicit_isbn.is_none()
            && bare_isbn.is_none()
            && let Some(cand) = normalize_isbn(&ident.value)
            && is_valid_isbn_checksum(&cand)
        {
            bare_isbn = Some(cand);
        }
        out.push(EpubIdentifier { scheme, value: ident.value.clone() });
    }
    (explicit_isbn.or(bare_isbn), out)
}

fn resolve_publication_date(dates: &[RawDate]) -> (Option<crate::UtcDateTime>, Option<i32>) {
    let preferred = dates
        .iter()
        .filter(|d| {
            d.event.as_deref().is_some_and(|e| matches!(e, "original-publication" | "publication"))
        })
        .find_map(|d| parse_publication_date_str(&d.value))
        .or_else(|| {
            dates
                .iter()
                .filter(|d| {
                    d.event
                        .as_deref()
                        .is_none_or(|e| !matches!(e, "modification" | "ops-publication"))
                })
                .find_map(|d| parse_publication_date_str(&d.value))
        });
    preferred.map_or((None, None), |parsed| (parsed.published_at, parsed.release_year))
}

fn resolve_series(
    props: &[RawMetaProperty],
    refinements: &HashMap<String, HashMap<String, Vec<String>>>,
    calibre_series: Option<String>,
    calibre_index: Option<String>,
) -> (Option<String>, Option<String>) {
    for prop in props {
        if prop.property == "belongs-to-collection" && prop.refines.is_none() {
            let pos = prop
                .id
                .as_deref()
                .and_then(|id| refinements.get(id))
                .and_then(|m| m.get("group-position"))
                .and_then(|vals| vals.first())
                .cloned();
            return (Some(prop.text.clone()), pos.or(calibre_index));
        }
    }
    (calibre_series, calibre_index)
}

#[allow(clippy::too_many_arguments)]
fn resolve_cover_image<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    package_path: &str,
    ordered_manifest: &[ManifestEntry],
    manifest_by_id: &HashMap<String, ManifestEntry>,
    manifest_by_path: &HashMap<String, ManifestEntry>,
    manifest_by_lower_path: &HashMap<String, ManifestEntry>,
    meta_cover_id: Option<&str>,
    guide_cover_path: Option<&str>,
) -> (Option<String>, Option<String>) {
    // 1. EPUB 3 `properties="cover-image"` raster image (deterministic manifest order).
    if let Some(entry) = ordered_manifest.iter().find(|m| m.has_property("cover-image"))
        && let Some(mt) = entry.raster_image_media_type()
        && archive.contains_path(&entry.path)
    {
        return (Some(entry.path.clone()), Some(mt.to_owned()));
    }

    // 2. EPUB 2 `<meta name="cover" content="...">` (id or OPF-relative path).
    if let Some(cover_ref) = meta_cover_id {
        if let Some(entry) = manifest_by_id.get(cover_ref) {
            if let Some(mt) = entry.raster_image_media_type()
                && archive.contains_path(&entry.path)
            {
                return (Some(entry.path.clone()), Some(mt.to_owned()));
            }
            if entry.is_xhtml_like()
                && let Some(found) = extract_cover_from_xhtml_page(
                    archive,
                    &entry.path,
                    manifest_by_path,
                    manifest_by_lower_path,
                )
            {
                return (Some(found.0), Some(found.1));
            }
        }
        if let Some((resolved_ref, _)) = resolve_epub_href(package_path, cover_ref) {
            let declared_mt = manifest_by_path
                .get(&resolved_ref)
                .or_else(|| manifest_by_lower_path.get(&resolved_ref.to_ascii_lowercase()))
                .map(|m| m.media_type.as_str());
            if let Some(mt) = normalize_raster_image_media_type(declared_mt, &resolved_ref)
                && archive.contains_path(&resolved_ref)
            {
                return (Some(resolved_ref), Some(mt.to_owned()));
            }
        }
    }

    // 3. Manifest heuristic in deterministic order (`id` or filename equals `cover` / `cover-image`).
    for entry in ordered_manifest {
        let Some(mt) = entry.raster_image_media_type() else {
            continue;
        };
        if !archive.contains_path(&entry.path) {
            continue;
        }
        let id_lower = entry.id.to_ascii_lowercase();
        let file_stem = Path::new(&entry.path)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        if matches!(id_lower.as_str(), "cover" | "cover-image" | "cover_image" | "coverimage")
            || matches!(file_stem.as_str(), "cover" | "cover-image" | "cover_image")
        {
            return (Some(entry.path.clone()), Some(mt.to_owned()));
        }
    }

    // 4. EPUB 2 `<guide type="cover" href="cover.xhtml">` fallback.
    if let Some(cover_doc) = guide_cover_path
        && let Some(found) = extract_cover_from_xhtml_page(
            archive,
            cover_doc,
            manifest_by_path,
            manifest_by_lower_path,
        )
    {
        return (Some(found.0), Some(found.1));
    }

    (None, None)
}

fn extract_cover_from_xhtml_page<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    xhtml_path: &str,
    manifest_by_path: &HashMap<String, ManifestEntry>,
    manifest_by_lower_path: &HashMap<String, ManifestEntry>,
) -> Option<(String, String)> {
    let raw_html = archive
        .read_text_bounded(xhtml_path, MAX_EPUB_CHAPTER_BYTES, Some("application/xhtml+xml"))
        .ok()?;
    let doc = parse_html_document(&raw_html);
    let mut candidates = Vec::new();
    collect_image_srcs(&doc.nodes, &mut candidates);
    for raw_src in candidates {
        let Some((resolved, _)) = resolve_epub_href(xhtml_path, &raw_src) else {
            continue;
        };
        if !archive.contains_path(&resolved) {
            continue;
        }
        let declared_mt = manifest_by_path
            .get(&resolved)
            .or_else(|| manifest_by_lower_path.get(&resolved.to_ascii_lowercase()))
            .map(|m| m.media_type.as_str());
        if let Some(mt) = normalize_raster_image_media_type(declared_mt, &resolved) {
            return Some((resolved, mt.to_owned()));
        }
    }
    None
}

fn collect_image_srcs(nodes: &[DomNode], out: &mut Vec<String>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "img"
            && let Some(src) = el.attr("src").map(str::trim).filter(|s| !s.is_empty())
        {
            out.push(src.to_owned());
        } else if el.tag == "image"
            && let Some(href) = el
                .attr("href")
                .or_else(|| el.attr("xlink:href"))
                .map(str::trim)
                .filter(|s| !s.is_empty())
        {
            out.push(href.to_owned());
        }
        collect_image_srcs(&el.children, out);
    }
}

fn parse_epub_version(raw: &str) -> EpubVersion {
    let trimmed = raw.trim();
    if trimmed.starts_with('3') {
        EpubVersion::Epub3
    } else if trimmed.starts_with('2') {
        EpubVersion::Epub2
    } else {
        EpubVersion::Unknown
    }
}
