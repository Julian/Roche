use quick_xml::{Reader, events::Event};

use super::{PdfInfoAndXmp, encoding::MAX_XMP_BYTES};
use crate::{
    document_meta::{
        collapse_whitespace, extract_all_arxiv_ids_from_text, extract_all_dois_from_text,
        extract_doi_from_text,
        heuristics::{is_junk_pdf_author, is_junk_pdf_title},
        is_placeholder_entry_title, parse_publication_date_str,
    },
    xml_util::{decode_entity, decode_text, find_non_empty_attr},
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ActiveXmpBlock {
    Title,
    Creator,
    Description,
    CreateDate,
    DcDate,
    PrismDoi,
    DcIdentifier,
}

impl ActiveXmpBlock {
    fn from_tag(tag: &str) -> Option<Self> {
        match tag {
            "dc:title" => Some(Self::Title),
            "dc:creator" => Some(Self::Creator),
            "dc:description" => Some(Self::Description),
            "xmp:CreateDate" => Some(Self::CreateDate),
            "dc:date" => Some(Self::DcDate),
            "prism:doi" => Some(Self::PrismDoi),
            "dc:identifier" => Some(Self::DcIdentifier),
            _ => None,
        }
    }

    const fn tag_name(self) -> &'static str {
        match self {
            Self::Title => "dc:title",
            Self::Creator => "dc:creator",
            Self::Description => "dc:description",
            Self::CreateDate => "xmp:CreateDate",
            Self::DcDate => "dc:date",
            Self::PrismDoi => "prism:doi",
            Self::DcIdentifier => "dc:identifier",
        }
    }

    const fn is_rdf_container(self) -> bool {
        matches!(self, Self::Title | Self::Creator | Self::Description)
    }
}

#[derive(Debug, Default)]
struct XmpCollected {
    title_items: Vec<String>,
    creator_items: Vec<String>,
    description_items: Vec<String>,
    create_date: Option<String>,
    dc_date: Option<String>,
    prism_doi_elem: Option<String>,
    prism_doi_attr: Option<String>,
    dc_identifier_elems: Vec<String>,
    dc_identifier_attr: Option<String>,
}

impl XmpCollected {
    const fn has_block(&self, block: ActiveXmpBlock) -> bool {
        match block {
            ActiveXmpBlock::Title => !self.title_items.is_empty(),
            ActiveXmpBlock::Creator => !self.creator_items.is_empty(),
            ActiveXmpBlock::Description => !self.description_items.is_empty(),
            ActiveXmpBlock::CreateDate => self.create_date.is_some(),
            ActiveXmpBlock::DcDate => self.dc_date.is_some(),
            ActiveXmpBlock::PrismDoi => self.prism_doi_elem.is_some(),
            // Collect all paired `<dc:identifier>` elements (e.g. URN + DOI).
            ActiveXmpBlock::DcIdentifier => false,
        }
    }
}

pub(super) fn extract_xmp_packet(bytes: &[u8]) -> Option<String> {
    let start = memchr::memmem::find(bytes, b"<x:xmpmeta")?;
    let window_end = start.saturating_add(MAX_XMP_BYTES).min(bytes.len());
    let end_rel = memchr::memmem::find(&bytes[start..window_end], b"</x:xmpmeta>")?;
    let end = start + end_rel + b"</x:xmpmeta>".len();
    Some(String::from_utf8_lossy(&bytes[start..end]).into_owned())
}

/// Extracts XMP XML text from a decoded `/Root -> /Metadata` stream, accepting either a wrapped
/// `<x:xmpmeta>...</x:xmpmeta>` packet or a bare `<rdf:RDF>` / `<rdf:Description>` document.
pub(super) fn extract_xmp_from_stream_bytes(bytes: &[u8]) -> Option<String> {
    let bounded = &bytes[..bytes.len().min(MAX_XMP_BYTES)];
    if let Some(packet) = extract_xmp_packet(bounded) {
        return Some(packet);
    }
    let stripped = bounded.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bounded);
    if memchr::memmem::find(stripped, b"<rdf:RDF").is_some()
        || memchr::memmem::find(stripped, b"<rdf:Description").is_some()
    {
        return Some(String::from_utf8_lossy(stripped).into_owned());
    }
    None
}

pub(super) fn parse_xmp_metadata(xmp: &str, source_url: Option<&str>, out: &mut PdfInfoAndXmp) {
    let collected = parse_xmp_fields(xmp);

    if let Some(val) = collected.title_items.into_iter().next() {
        let clean = collapse_whitespace(&val);
        if !clean.is_empty()
            && !is_junk_pdf_title(&clean)
            && !is_placeholder_entry_title(&clean, source_url)
        {
            out.title = Some(clean);
        }
    }
    if !collected.creator_items.is_empty() {
        let creators: Vec<String> = collected
            .creator_items
            .into_iter()
            .map(|c| collapse_whitespace(&c))
            .filter(|c| !c.is_empty() && !is_junk_pdf_author(c))
            .collect();
        if !creators.is_empty() {
            out.authors = creators;
        }
    }
    if let Some(val) = collected.description_items.into_iter().next() {
        let clean = collapse_whitespace(&val);
        if clean.len() >= 25 {
            out.summary = Some(clean);
        }
    }
    if let Some(date_raw) = collected.create_date.or(collected.dc_date)
        && let Some(parsed) = parse_publication_date_str(&date_raw)
    {
        out.creation_date = parsed.published_at;
    }
    if let Some(prism_doi) = collected.prism_doi_elem.or(collected.prism_doi_attr)
        && let Some(d) = extract_doi_from_text(&prism_doi)
    {
        out.record_doi(d);
    }
    if !collected.dc_identifier_elems.is_empty() {
        for dc_id in &collected.dc_identifier_elems {
            for d in extract_all_dois_from_text(dc_id) {
                out.record_doi(d);
            }
            for aid in extract_all_arxiv_ids_from_text(dc_id) {
                out.record_arxiv_id(aid);
            }
        }
    } else if let Some(dc_id) = collected.dc_identifier_attr {
        for d in extract_all_dois_from_text(&dc_id) {
            out.record_doi(d);
        }
        for aid in extract_all_arxiv_ids_from_text(&dc_id) {
            out.record_arxiv_id(aid);
        }
    }
    for d in extract_all_dois_from_text(xmp) {
        out.record_doi(d);
    }
    for aid in extract_all_arxiv_ids_from_text(xmp) {
        out.record_arxiv_id(aid);
    }
}

fn parse_xmp_fields(xmp: &str) -> XmpCollected {
    let mut reader = Reader::from_str(xmp);
    reader.config_mut().check_end_names = false;
    reader.config_mut().check_comments = false;

    let mut collected = XmpCollected::default();
    let mut active: Option<ActiveXmpBlock> = None;
    let mut in_rdf_li = false;
    let mut rdf_items: Vec<String> = Vec::new();
    let mut li_buf = String::new();
    let mut block_text = String::new();

    let reset_active = |active: &mut Option<ActiveXmpBlock>,
                        in_rdf_li: &mut bool,
                        rdf_items: &mut Vec<String>,
                        li_buf: &mut String,
                        block_text: &mut String| {
        *active = None;
        *in_rdf_li = false;
        rdf_items.clear();
        li_buf.clear();
        block_text.clear();
    };

    loop {
        match reader.read_event() {
            Ok(Event::Start(tag)) => {
                capture_attr_shorthands(&tag, &mut collected);
                let name = tag.name();
                let raw_name = name.as_ref();
                // None of the tracked XMP blocks validly nest inside one another; opening a new
                // tracked block always abandons any prior unclosed tracked block so malformed XMP
                // cannot swallow subsequent fields or steal their `<rdf:li>` entries.
                if let Some(block) = ActiveXmpBlock::from_tag(raw_name) {
                    reset_active(
                        &mut active,
                        &mut in_rdf_li,
                        &mut rdf_items,
                        &mut li_buf,
                        &mut block_text,
                    );
                    if !collected.has_block(block) {
                        active = Some(block);
                    }
                } else if active.is_some_and(ActiveXmpBlock::is_rdf_container)
                    && raw_name == "rdf:li"
                {
                    in_rdf_li = true;
                    li_buf.clear();
                }
            }
            Ok(Event::Empty(tag)) => {
                capture_attr_shorthands(&tag, &mut collected);
            }
            Ok(Event::Text(text)) if active.is_some() => {
                append_xmp_text(&decode_text(&text), in_rdf_li, &mut li_buf, &mut block_text);
            }
            Ok(Event::GeneralRef(entity)) if active.is_some() => {
                append_xmp_text(&decode_entity(&entity), in_rdf_li, &mut li_buf, &mut block_text);
            }
            Ok(Event::CData(cdata)) if active.is_some() => {
                append_xmp_text(cdata.as_ref(), in_rdf_li, &mut li_buf, &mut block_text);
            }
            Ok(Event::End(tag)) => {
                let name = tag.name();
                let raw_name = name.as_ref();
                if in_rdf_li && raw_name == "rdf:li" {
                    let trimmed = li_buf.trim();
                    if !trimmed.is_empty() {
                        rdf_items.push(trimmed.to_owned());
                    }
                    li_buf.clear();
                    in_rdf_li = false;
                } else if let Some(block) = active
                    && raw_name == block.tag_name()
                {
                    finalize_xmp_block(
                        block,
                        &mut collected,
                        std::mem::take(&mut rdf_items),
                        &block_text,
                    );
                    reset_active(
                        &mut active,
                        &mut in_rdf_li,
                        &mut rdf_items,
                        &mut li_buf,
                        &mut block_text,
                    );
                } else if matches!(raw_name, "rdf:Description" | "rdf:RDF") {
                    reset_active(
                        &mut active,
                        &mut in_rdf_li,
                        &mut rdf_items,
                        &mut li_buf,
                        &mut block_text,
                    );
                }
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
    }

    collected
}

fn capture_attr_shorthands(tag: &quick_xml::events::BytesStart<'_>, collected: &mut XmpCollected) {
    if collected.prism_doi_attr.is_none() {
        collected.prism_doi_attr = find_non_empty_attr(tag, "prism:doi");
    }
    if collected.dc_identifier_attr.is_none() {
        collected.dc_identifier_attr = find_non_empty_attr(tag, "dc:identifier");
    }
}

fn append_xmp_text(piece: &str, in_rdf_li: bool, li_buf: &mut String, block_text: &mut String) {
    if in_rdf_li {
        li_buf.push_str(piece);
    }
    block_text.push_str(piece);
}

fn finalize_xmp_block(
    block: ActiveXmpBlock,
    collected: &mut XmpCollected,
    mut rdf_items: Vec<String>,
    block_text: &str,
) {
    let trimmed = block_text.trim();
    if block.is_rdf_container() {
        if rdf_items.is_empty() && !trimmed.is_empty() {
            rdf_items.push(trimmed.to_owned());
        }
        if rdf_items.is_empty() {
            return;
        }
        match block {
            ActiveXmpBlock::Title => collected.title_items = rdf_items,
            ActiveXmpBlock::Creator => collected.creator_items = rdf_items,
            ActiveXmpBlock::Description => collected.description_items = rdf_items,
            _ => {}
        }
        return;
    }

    if trimmed.is_empty() {
        return;
    }
    let val = trimmed.to_owned();
    match block {
        ActiveXmpBlock::CreateDate => collected.create_date = Some(val),
        ActiveXmpBlock::DcDate => collected.dc_date = Some(val),
        ActiveXmpBlock::PrismDoi => collected.prism_doi_elem = Some(val),
        ActiveXmpBlock::DcIdentifier => collected.dc_identifier_elems.push(val),
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_xmp_entities_rdf_lists_and_skips_self_closing_tags() {
        let xmp = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/">
            <!-- comment with -- double dash tolerated -->
            <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description prism:doi="10.1145/3133873">
                    <dc:title><rdf:Alt><rdf:li xml:lang="x-default">Types &amp; Proofs &#x2014; Part I</rdf:li></rdf:Alt></dc:title>
                    <dc:creator><rdf:Seq><rdf:li>Alice Smith</rdf:li><rdf:li>Bob Jones</rdf:li></rdf:Seq></dc:creator>
                    <dc:description><rdf:Alt><rdf:li><![CDATA[A concise empirical study of sound type systems.]]></rdf:li></rdf:Alt></dc:description>
                    <xmp:CreateDate>2024-05-12T10:00:00Z</xmp:CreateDate>
                    <dc:identifier rdf:resource="urn:skip"/>
                    <dc:identifier>urn:isbn:978-0-262-03384-8</dc:identifier>
                    <dc:identifier>arXiv:2405.01234</dc:identifier>
                </rdf:Description>
            </rdf:RDF>
        </x:xmpmeta>"#;

        let mut out = PdfInfoAndXmp::default();
        parse_xmp_metadata(xmp, None, &mut out);
        assert_eq!(out.title.as_deref(), Some("Types & Proofs \u{2014} Part I"));
        assert_eq!(out.authors, vec!["Alice Smith", "Bob Jones"]);
        assert_eq!(
            out.summary.as_deref(),
            Some("A concise empirical study of sound type systems.")
        );
        assert_eq!(out.doi.as_deref(), Some("10.1145/3133873"));
        assert_eq!(out.arxiv_id.as_deref(), Some("2405.01234"));
        assert!(out.creation_date.is_some());
    }

    #[test]
    fn recovers_from_unclosed_xmp_tag_and_skips_empty_rdf_containers() {
        // Unclosed <dc:title> must not swallow subsequent <dc:creator> or <xmp:CreateDate>.
        let unclosed_xmp = r"<x:xmpmeta>
            <rdf:RDF>
                <rdf:Description>
                    <dc:title><rdf:Alt><rdf:li>Truncated Title
                    <dc:creator><rdf:Seq><rdf:li>Ada Lovelace</rdf:li></rdf:Seq></dc:creator>
                    <xmp:CreateDate>2023-08-10T00:00:00Z</xmp:CreateDate>
                </rdf:Description>
            </rdf:RDF>
        </x:xmpmeta>";
        let mut out = PdfInfoAndXmp::default();
        parse_xmp_metadata(unclosed_xmp, None, &mut out);
        assert!(out.title.is_none());
        assert_eq!(out.authors, vec!["Ada Lovelace"]);
        assert!(out.creation_date.is_some());

        // An empty <dc:title> container in one rdf:Description must not suppress a later populated one.
        let empty_first_xmp = r"<x:xmpmeta>
            <rdf:RDF>
                <rdf:Description>
                    <dc:title><rdf:Alt><rdf:li>   </rdf:li></rdf:Alt></dc:title>
                </rdf:Description>
                <rdf:Description>
                    <dc:title><rdf:Alt><rdf:li>Recovered Paper Title</rdf:li></rdf:Alt></dc:title>
                </rdf:Description>
            </rdf:RDF>
        </x:xmpmeta>";
        let mut out2 = PdfInfoAndXmp::default();
        parse_xmp_metadata(empty_first_xmp, None, &mut out2);
        assert_eq!(out2.title.as_deref(), Some("Recovered Paper Title"));
    }
}
