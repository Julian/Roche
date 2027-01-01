#![expect(clippy::unwrap_used)]

use std::io::Write;

use flate2::{Compression, write::ZlibEncoder};

use super::*;

fn zlib_compress(data: &[u8]) -> Vec<u8> {
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
    encoder.write_all(data).unwrap();
    encoder.finish().unwrap()
}

fn png_up_encode(raw: &[u8], columns: usize) -> Vec<u8> {
    let mut padded = raw.to_vec();
    let rem = padded.len() % columns;
    if rem != 0 {
        padded.resize(padded.len() + (columns - rem), b' ');
    }
    let mut out = Vec::with_capacity(padded.len() + padded.len() / columns);
    let mut prev = vec![0_u8; columns];
    for row in padded.chunks_exact(columns) {
        out.push(2_u8);
        for (idx, &byte) in row.iter().enumerate() {
            out.push(byte.wrapping_sub(prev[idx]));
        }
        prev.copy_from_slice(row);
    }
    out
}

struct TestPdfBuilder {
    buf: Vec<u8>,
    offsets: Vec<(u32, usize)>,
}

impl TestPdfBuilder {
    fn new() -> Self {
        Self { buf: b"%PDF-1.5\n".to_vec(), offsets: Vec::new() }
    }

    fn add_obj(&mut self, obj_num: u32, body: &[u8]) -> usize {
        let offset = self.buf.len();
        self.offsets.push((obj_num, offset));
        self.buf.extend_from_slice(format!("{obj_num} 0 obj\n").as_bytes());
        self.buf.extend_from_slice(body);
        self.buf.extend_from_slice(b"\nendobj\n");
        offset
    }

    fn add_stream(&mut self, obj_num: u32, extra_dict: &str, data: &[u8]) -> usize {
        let offset = self.buf.len();
        self.offsets.push((obj_num, offset));
        let header = if extra_dict.is_empty() {
            format!("{obj_num} 0 obj\n<< /Length {} >>\nstream\n", data.len())
        } else {
            format!("{obj_num} 0 obj\n<< /Length {} {extra_dict} >>\nstream\n", data.len())
        };
        self.buf.extend_from_slice(header.as_bytes());
        self.buf.extend_from_slice(data);
        self.buf.extend_from_slice(b"\nendstream\nendobj\n");
        offset
    }

    fn finish_xref(&mut self, root_obj: u32, info_obj: Option<u32>) -> usize {
        let max_obj = self.offsets.iter().map(|(n, _)| *n).max().unwrap_or(0);
        let size = max_obj + 1;
        let mut table = vec![None; usize::try_from(size).unwrap()];
        for &(num, off) in &self.offsets {
            table[usize::try_from(num).unwrap()] = Some(off);
        }
        let xref_pos = self.buf.len();
        self.buf.extend_from_slice(format!("xref\n0 {size}\n").as_bytes());
        self.buf.extend_from_slice(b"0000000000 65535 f \n");
        for entry in table.iter().skip(1) {
            match entry {
                Some(off) => {
                    self.buf.extend_from_slice(format!("{off:010} 00000 n \n").as_bytes());
                }
                None => {
                    self.buf.extend_from_slice(b"0000000000 65535 f \n");
                }
            }
        }
        let info_part = info_obj.map_or_else(String::new, |id| format!(" /Info {id} 0 R"));
        self.buf.extend_from_slice(
            format!(
                "trailer\n<< /Size {size} /Root {root_obj} 0 R{info_part} >>\nstartxref\n{xref_pos}\n%%EOF\n"
            )
            .as_bytes(),
        );
        xref_pos
    }
}

fn build_minimal_pdf(info_dict: &str, page1_stream: &str) -> Vec<u8> {
    build_minimal_pdf_with_xmp(info_dict, page1_stream, None)
}

fn build_minimal_pdf_with_xmp(
    info_dict: &str,
    page1_stream: &str,
    xmp_xml: Option<&[u8]>,
) -> Vec<u8> {
    let compressed = zlib_compress(page1_stream.as_bytes());
    let mut builder = TestPdfBuilder::new();
    let catalog = if xmp_xml.is_some() {
        b"<< /Type /Catalog /Pages 2 0 R /Metadata 6 0 R >>".as_slice()
    } else {
        b"<< /Type /Catalog /Pages 2 0 R >>".as_slice()
    };
    builder.add_obj(1, catalog);
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    builder.add_stream(4, "/Filter /FlateDecode", &compressed);
    builder.add_obj(5, format!("<< {info_dict} >>").as_bytes());
    if let Some(xmp) = xmp_xml {
        builder.add_stream(6, "/Type /Metadata /Subtype /XML", xmp);
    }
    builder.finish_xref(1, Some(5));
    assert!(Pdf::new(builder.buf.clone()).is_ok());
    builder.buf
}

#[test]
fn test_extract_pdf_metadata_from_latex_page1_when_info_blank() {
    let stream = r"BT
/F38 17.2154 Tf 182.797 665.305 Td [(On)-302(the)-302(recen)26(tly)-302(p)1(r)-1(op)-26(osed)]TJ/F40 17.2154 Tf 179.934 0 Td [(o)]TJ/F38 17.2154 Tf 8.104 0 Td [(\050)]TJ/F40 17.2154 Tf 6.096 0 Td [(n)]TJ/F38 17.2154 Tf 12.931 0 Td [(log)]TJ/F40 17.2154 Tf 23.183 0 Td [(n)]TJ/F38 17.2154 Tf 10.062 0 Td [(\051)]TJ -226.793 -21.918 Td [(in)26(teger)-302(m)26(ultiplication)-302(algorithm)]TJ
/F39 11.9552 Tf 32.712 -37.086 Td [(Da)27(vid)-326(Harv)27(ey)82(,)-327(UNSW)-326(Sydney)]TJ
29.337 -31.233 Td [(20th)-326(Octob)-27(er)-327(2026)]TJ
/F64 9.9626 Tf 25.719 -28.319 Td [(Abstract)]TJ
/F28 9.9626 Tf -169.865 -18.978 Td [(I)-413(o\013er)-414(some)-413(thoughts)-414(about)-413(the)-413(algorithm.)]TJ
ET";
    let pdf =
        build_minimal_pdf("/Title() /Author() /CreationDate (D:20261020135200+11'00')", stream);
    let meta = extract_pdf_metadata(&pdf);
    assert_eq!(
        meta.title.as_deref(),
        Some("On the recently proposed o(n log n) integer multiplication algorithm")
    );
    assert_eq!(meta.authors, vec!["David Harvey"]);
    assert_eq!(meta.release_year, Some(2026));
    assert_eq!(meta.published_at.unwrap().to_ymd_string(), "2026-10-20");
    assert_eq!(meta.summary.as_deref(), Some("I offer some thoughts about the algorithm."));
}

#[test]
fn test_extract_pdf_metadata_prefers_clean_info_and_ignores_junk() {
    let stream = "BT /F1 16 Tf 72 720 Td (Real Paper Title) Tj /F2 11 Tf 0 -24 Td (Alice Smith and Bob Jones) Tj ET";
    let pdf = build_minimal_pdf("/Title (Microsoft Word - draft.docx) /Author (Admin)", stream);
    let meta = extract_pdf_metadata(&pdf);
    assert_eq!(meta.title.as_deref(), Some("Real Paper Title"));
    assert_eq!(meta.authors, vec!["Alice Smith", "Bob Jones"]);

    let good_info = build_minimal_pdf(
        "/Title (Attention Is All You Need) /Author (Ashish Vaswani; Noam Shazeer) /CreationDate (D:20170612000000Z)",
        "",
    );
    let meta2 = extract_pdf_metadata(&good_info);
    assert_eq!(meta2.title.as_deref(), Some("Attention Is All You Need"));
    assert_eq!(meta2.authors, vec!["Ashish Vaswani", "Noam Shazeer"]);
    assert_eq!(meta2.release_year, Some(2017));
}

#[test]
fn test_extract_pdf_metadata_detects_math_font_runs_as_latex() {
    let stream = r"BT
/F38 17.2154 Tf 182.797 665.305 Td [(On)-302(the)-302(recen)26(tly)-302(p)1(r)-1(op)-26(osed)]TJ/F40 17.2154 Tf 179.934 0 Td [(o)]TJ/F38 17.2154 Tf 8.104 0 Td [(\050)]TJ/F40 17.2154 Tf 6.096 0 Td [(n)]TJ/F38 17.2154 Tf 12.931 0 Td [(log)]TJ/F40 17.2154 Tf 23.183 0 Td [(n)]TJ/F38 17.2154 Tf 10.062 0 Td [(\051)]TJ -226.793 -21.918 Td [(in)26(teger)-302(m)26(ultiplication)-302(algorithm)]TJ
/F39 11.9552 Tf 32.712 -37.086 Td [(Da)27(vid)-326(Harv)27(ey)82(,)-327(UNSW)-326(Sydney)]TJ
29.337 -31.233 Td [(20th)-326(Octob)-27(er)-327(2026)]TJ
/F64 9.9626 Tf 25.719 -28.319 Td [(Abstract)]TJ
/F28 9.9626 Tf -169.865 -18.978 Td [(We)-300(study)]TJ /F40 9.9626 Tf 50 0 Td [(n)]TJ /F31 9.9626 Tf 12 0 Td [(important)]TJ /F28 9.9626 Tf 55 0 Td [(bounds.)]TJ
ET";
    let compressed = zlib_compress(stream.as_bytes());

    let mut builder = TestPdfBuilder::new();
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(
        3,
        b"<< /Type /Page /Parent 2 0 R /Resources << /Font << /F38 6 0 R /F40 7 0 R /F31 8 0 R >> >> /Contents 4 0 R >>",
    );
    builder.add_stream(4, "/Filter /FlateDecode", &compressed);
    builder.add_obj(5, b"<< /Title() /Author() >>");
    builder.add_obj(6, b"<< /Type /Font /Subtype /Type1 /BaseFont /FRQZFX+CMR17 >>");
    builder.add_obj(7, b"<< /Type /Font /Subtype /Type1 /BaseFont /ENDZGJ+CMMI12 >>");
    builder.add_obj(8, b"<< /Type /Font /Subtype /Type1 /BaseFont /GJXXPT+CMTI10 >>");
    builder.finish_xref(1, Some(5));

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let meta = extract_pdf_metadata(&builder.buf);
    assert_eq!(
        meta.title.as_deref(),
        Some("On the recently proposed $o(n \\log n)$ integer multiplication algorithm")
    );
    // CMTI text italics (`important`) must NOT be wrapped in `$...$`
    assert_eq!(meta.summary.as_deref(), Some("We study $n$ important bounds."));
}

#[test]
fn test_extract_pdf_metadata_reads_doi_and_arxiv_from_subject_keywords_and_xmp() {
    let pdf = build_minimal_pdf_with_xmp(
        "/Title (Empirical Study of Types) /Author (Alice Smith) /Subject (ACM OOPSLA doi:10.1145/3133873) /Keywords (software engineering, arXiv:1707.01234)",
        "",
        Some(
            b"<x:xmpmeta><dc:description><rdf:Alt><rdf:li>XMP abstract text describing empirical type studies.</rdf:li></rdf:Alt></dc:description></x:xmpmeta>",
        ),
    );
    let meta = extract_pdf_metadata(&pdf);
    assert_eq!(
        meta.summary.as_deref(),
        Some("XMP abstract text describing empirical type studies.")
    );
    assert_eq!(meta.doi.as_deref(), Some("10.1145/3133873"));
    assert_eq!(meta.arxiv_id.as_deref(), Some("1707.01234"));

    let xmp_id_pdf = build_minimal_pdf_with_xmp(
        "/Title (Preprint Study) /Author (Bob Jones)",
        "",
        Some(
            b"<x:xmpmeta><dc:identifier rdf:resource=\"urn:skip\"/><dc:identifier>doi:10.1109/ICSE.2019.00042</dc:identifier></x:xmpmeta>",
        ),
    );
    let meta2 = extract_pdf_metadata(&xmp_id_pdf);
    assert_eq!(meta2.doi.as_deref(), Some("10.1109/icse.2019.00042"));

    let multi_doi_pdf = build_minimal_pdf_with_xmp(
        "/Title (Multi DOI Paper) /Author (Carol Lin) /Subject (Proc 10.1145/2635868) /Keywords (doi:10.1145/2635868.2635922) /CreationDate (D:20250101000000Z)",
        "",
        Some(b"<x:xmpmeta><rdf:Description prism:doi=\"10.1145/2635868.9999999\"/></x:xmpmeta>"),
    );
    let full = extract_pdf_metadata_with_front_text(&multi_doi_pdf);
    assert!(full.year_is_creation_date_only);
    assert!(full.info_dois.contains(&"10.1145/2635868.9999999".to_owned()));
    assert!(full.info_dois.contains(&"10.1145/2635868".to_owned()));
    assert!(full.info_dois.contains(&"10.1145/2635868.2635922".to_owned()));
}

#[test]
fn test_winansi_windows_1252_decoding_preserves_extended_punctuation() {
    let raw = [b'R', b'o', b'c', b'h', b'e', 0x99, b' ', 0x8C, b' ', 0x86, b' ', 0x8A, 0x97];
    let decoded = encoding::decode_winansi_bytes(&raw);
    assert_eq!(decoded, "Roche™ Œ † Š—");
    assert_eq!(encoding::decode_winansi_byte(0x99), '™');
    assert_eq!(encoding::decode_winansi_byte(0x8C), 'Œ');
    assert_eq!(encoding::decode_winansi_byte(0x86), '†');
    assert_eq!(encoding::decode_winansi_byte(0x8A), 'Š');
    assert_eq!(encoding::decode_winansi_byte(0x97), '—');
}

#[test]
fn test_tounicode_cmaps_are_scoped_per_font_without_glyph_id_collision() {
    let cmap_f1 = b"beginbfchar\n\
        <0001> <0041>\n\
        <0002> <006C>\n\
        <0003> <0070>\n\
        <0004> <0068>\n\
        <0005> <0061>\n\
        endbfchar\n";
    let cmap_f2 = b"beginbfchar\n\
        <0001> <004F>\n\
        <0002> <006D>\n\
        <0003> <0065>\n\
        <0004> <0067>\n\
        <0005> <0061>\n\
        endbfchar\n";
    let content_stream = b"BT\n\
        /F1 16 Tf 72 720 Td <00010002000300040005> Tj\n\
        /F2 16 Tf 60 0 Td <00010002000300040005> Tj\n\
        ET\n";

    let mut builder = TestPdfBuilder::new();
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [5 0 R] /Count 1 >>");
    builder
        .add_obj(3, b"<< /Type /Font /Subtype /Type0 /BaseFont /AAA+FontOne /ToUnicode 10 0 R >>");
    builder
        .add_obj(4, b"<< /Type /Font /Subtype /Type0 /BaseFont /BBB+FontTwo /ToUnicode 11 0 R >>");
    builder.add_obj(
        5,
        b"<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents 12 0 R >>",
    );
    builder.add_stream(10, "", cmap_f1);
    builder.add_stream(11, "", cmap_f2);
    builder.add_stream(12, "", content_stream);
    builder.finish_xref(1, None);

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let pages = extract_pdf_pages_lines(&builder.buf, 1);
    assert_eq!(pages.len(), 1);
    assert_eq!(pages[0].len(), 1);
    assert_eq!(pages[0][0].text, "Alpha Omega");
}

#[test]
fn test_extract_pdf_metadata_with_options_handles_offset_header_placeholder_url_and_fallback() {
    let mut pdf = b"LEADING-BOM-JUNK".to_vec();
    pdf.extend_from_slice(&build_minimal_pdf(
        "/Title (My Paper File.pdf) /CreationDate (D:20260501120000Z)",
        "",
    ));
    let fallback_page1 = "\
Deep Algebraic Algorithms
Ada Lovelace and Alan Turing
1979
Abstract
We develop a fast algebraic algorithm with near-linear complexity for symbolic computation.
References
[1] Cited Work 10.1145/9999999.0000001
";
    let res = extract_pdf_metadata_with_options(
        &pdf,
        Some("https://example.org/papers/My%20Paper%20File.pdf"),
        Some(fallback_page1),
    );
    assert_eq!(res.metadata.title.as_deref(), Some("Deep Algebraic Algorithms"));
    assert_eq!(res.metadata.authors, vec!["Ada Lovelace", "Alan Turing"]);
    assert_eq!(res.metadata.release_year, Some(1979));
    assert!(res.metadata.published_at.is_none());
    assert!(res.metadata.doi.is_none());
}

#[test]
fn test_preceding_image_stream_does_not_poison_following_content_stream_dict() {
    let stream = "BT\n/F1 17 Tf\n100 720 Td (Fast Modular Multiplication) Tj\n/F1 12 Tf\n0 -24 Td (Grace Hopper) Tj\n0 -20 Td (March 10, 2024) Tj\nET\n";
    let compressed = zlib_compress(stream.as_bytes());

    let mut builder = TestPdfBuilder::new();
    builder.add_stream(1, "/Subtype /Image /Filter /DCTDecode", b"ABCD");
    builder.add_stream(2, "/Filter /FlateDecode", &compressed);
    builder.add_obj(3, b"<< /CreationDate (D:20261101120000Z) >>");
    builder.add_obj(4, b"<< /Type /Catalog /Pages 5 0 R >>");
    builder.add_obj(5, b"<< /Type /Pages /Kids [6 0 R] /Count 1 >>");
    builder.add_obj(6, b"<< /Type /Page /Parent 5 0 R /Contents 2 0 R >>");
    builder.finish_xref(4, Some(3));

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let meta = extract_pdf_metadata(&builder.buf);
    assert_eq!(meta.title.as_deref(), Some("Fast Modular Multiplication"));
    assert_eq!(meta.authors, vec!["Grace Hopper"]);
    assert_eq!(meta.release_year, Some(2024));
    assert_eq!(
        meta.published_at.map(crate::UtcDateTime::to_rfc3339_secs).as_deref(),
        Some("2024-03-10T12:00:00Z")
    );
}

#[test]
fn test_dict_boundary_ignores_name_substrings_and_guards_conflicting_plain_date() {
    let stream = "BT\n/F1 17 Tf\n100 720 Td (Classic Paper From 1979) Tj\n/F1 12 Tf\n0 -24 Td (Donald Knuth) Tj\n0 -20 Td (1979) Tj\nET\n";
    let compressed = zlib_compress(stream.as_bytes());

    let mut builder = TestPdfBuilder::new();
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    builder.add_stream(4, "/Filter /FlateDecode /Myendobj 1 /endobj 2", &compressed);
    builder.finish_xref(1, None);

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let conflicting_plain = "Classic Paper From 1979\nDonald Knuth\nMarch 10, 2024\n";
    let res = extract_pdf_metadata_with_options(&builder.buf, None, Some(conflicting_plain));
    assert_eq!(res.metadata.title.as_deref(), Some("Classic Paper From 1979"));
    assert_eq!(res.metadata.release_year, Some(1979));
    assert!(res.metadata.published_at.is_none());
}

#[test]
fn test_incremental_update_overrides_info_title_and_doi() {
    let mut builder = TestPdfBuilder::new();
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    builder.add_stream(
        4,
        "",
        b"BT /F1 12 Tf 72 700 Td (Incremental update document body text.) Tj ET",
    );
    builder.add_obj(5, b"<< /Title (Superseded First Revision Title) /Author (Alice Smith) >>");
    let xref_pos_1 = builder.finish_xref(1, Some(5));

    let obj6_pos = builder.buf.len();
    builder.buf.extend_from_slice(
        b"6 0 obj\n<< /Title (Updated Second Revision Title) /Author (Alice Smith) /DOI (10.1145/1234567.8901234) >>\nendobj\n",
    );
    let xref_pos_2 = builder.buf.len();
    builder.buf.extend_from_slice(
        format!(
            "xref\n6 1\n{obj6_pos:010} 00000 n \ntrailer\n<< /Size 7 /Root 1 0 R /Info 6 0 R /Prev {xref_pos_1} >>\nstartxref\n{xref_pos_2}\n%%EOF\n"
        )
        .as_bytes(),
    );

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let meta = extract_pdf_metadata(&builder.buf);
    assert_eq!(meta.title.as_deref(), Some("Updated Second Revision Title"));
    assert_eq!(meta.authors, vec!["Alice Smith"]);
    assert_eq!(meta.doi.as_deref(), Some("10.1145/1234567.8901234"));
}

#[test]
fn test_info_dict_inside_objstm_with_flate_and_png_predictor_12() {
    let mut pdf = b"%PDF-1.5\n".to_vec();

    let off1 = pdf.len();
    pdf.extend_from_slice(b"1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");

    let off2 = pdf.len();
    pdf.extend_from_slice(b"2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");

    let off3 = pdf.len();
    pdf.extend_from_slice(b"3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n");

    let content = b"BT /F1 12 Tf 72 700 Td (Body text inside compressed object stream test.) Tj ET";
    let off4 = pdf.len();
    pdf.extend_from_slice(format!("4 0 obj\n<< /Length {} >>\nstream\n", content.len()).as_bytes());
    pdf.extend_from_slice(content);
    pdf.extend_from_slice(b"\nendstream\nendobj\n");

    let objstm_header = b"6 0 ";
    let objstm_body =
        b"<< /Title (Compressed Object Stream Title) /Author (Grace Hopper) /DOI (10.5555/objstm.2026) >>";
    let mut raw_objstm = Vec::with_capacity(objstm_header.len() + objstm_body.len());
    raw_objstm.extend_from_slice(objstm_header);
    raw_objstm.extend_from_slice(objstm_body);
    let compressed_objstm = zlib_compress(&png_up_encode(&raw_objstm, 16));

    let off5 = pdf.len();
    pdf.extend_from_slice(
        format!(
            "5 0 obj\n<< /Type /ObjStm /N 1 /First {} /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 16 >> /Length {} >>\nstream\n",
            objstm_header.len(),
            compressed_objstm.len()
        )
        .as_bytes(),
    );
    pdf.extend_from_slice(&compressed_objstm);
    pdf.extend_from_slice(b"\nendstream\nendobj\n");

    let xref_pos = pdf.len();
    let mut raw_xref = Vec::with_capacity(8 * 7);
    let push_entry = |buf: &mut Vec<u8>, kind: u8, field2: u32, field3: u16| {
        buf.push(kind);
        buf.extend_from_slice(&field2.to_be_bytes());
        buf.extend_from_slice(&field3.to_be_bytes());
    };
    push_entry(&mut raw_xref, 0, 0, 0xFFFF);
    push_entry(&mut raw_xref, 1, u32::try_from(off1).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off2).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off3).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off4).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off5).unwrap(), 0);
    push_entry(&mut raw_xref, 2, 5, 0);
    push_entry(&mut raw_xref, 1, u32::try_from(xref_pos).unwrap(), 0);
    let compressed_xref = zlib_compress(&png_up_encode(&raw_xref, 7));

    pdf.extend_from_slice(
        format!(
            "7 0 obj\n<< /Type /XRef /Size 8 /W [1 4 2] /Root 1 0 R /Info 6 0 R /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 7 >> /Length {} >>\nstream\n",
            compressed_xref.len()
        )
        .as_bytes(),
    );
    pdf.extend_from_slice(&compressed_xref);
    pdf.extend_from_slice(
        format!("\nendstream\nendobj\nstartxref\n{xref_pos}\n%%EOF\n").as_bytes(),
    );

    assert!(Pdf::new(pdf.clone()).is_ok());
    let meta = extract_pdf_metadata(&pdf);
    assert_eq!(meta.title.as_deref(), Some("Compressed Object Stream Title"));
    assert_eq!(meta.authors, vec!["Grace Hopper"]);
    assert_eq!(meta.doi.as_deref(), Some("10.5555/objstm.2026"));
}

#[test]
fn test_out_of_order_page_streams_follow_pages_kids_order() {
    let mut builder = TestPdfBuilder::new();
    builder.add_stream(
        10,
        "",
        b"BT /F1 12 Tf 72 700 Td (Second Page Body Written Earlier In File) Tj ET",
    );
    builder.add_stream(
        11,
        "",
        b"BT /F1 16 Tf 72 700 Td (First Page Title Written Later In File) Tj ET",
    );
    builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 11 0 R >>");
    builder.add_obj(4, b"<< /Type /Page /Parent 2 0 R /Contents 10 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>");
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.finish_xref(1, None);

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let pages = extract_pdf_pages_lines(&builder.buf, 2);
    assert_eq!(pages.len(), 2);
    assert_eq!(pages[0][0].text, "First Page Title Written Later In File");
    assert_eq!(pages[1][0].text, "Second Page Body Written Earlier In File");
}

#[test]
fn test_per_page_font_resource_scoping_avoids_cross_page_f1_collision() {
    let cmap_page1 = b"1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n\
        10 beginbfchar\n\
        <0001> <0046>\n<0002> <0069>\n<0003> <0072>\n<0004> <0073>\n<0005> <0074>\n\
        <0006> <0041>\n<0007> <006C>\n<0008> <0070>\n<0009> <0068>\n<000A> <0061>\n\
        endbfchar\n";
    let cmap_page2 = b"1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n\
        10 beginbfchar\n\
        <0001> <0053>\n<0002> <0065>\n<0003> <0063>\n<0004> <006F>\n<0005> <006E>\n\
        <0006> <0064>\n<0007> <0042>\n<0008> <0065>\n<0009> <0074>\n<000A> <0061>\n\
        endbfchar\n";
    let shared_content = b"BT /F1 14 Tf 72 700 Td <000100020003000400050006000700080009000A> Tj ET";

    let mut builder = TestPdfBuilder::new();
    builder.add_stream(20, "", cmap_page1);
    builder.add_stream(21, "", cmap_page2);
    builder.add_obj(
        10,
        b"<< /Type /Font /Subtype /Type0 /BaseFont /AAA+PageOneFont /ToUnicode 20 0 R >>",
    );
    builder.add_obj(
        11,
        b"<< /Type /Font /Subtype /Type0 /BaseFont /BBB+PageTwoFont /ToUnicode 21 0 R >>",
    );
    builder.add_stream(12, "", shared_content);
    builder.add_obj(
        3,
        b"<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 10 0 R >> >> /Contents 12 0 R >>",
    );
    builder.add_obj(
        4,
        b"<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 11 0 R >> >> /Contents 12 0 R >>",
    );
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>");
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.finish_xref(1, None);

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let pages = extract_pdf_pages_lines(&builder.buf, 2);
    assert_eq!(pages.len(), 2);
    assert_eq!(pages[0][0].text, "FirstAlpha");
    assert_eq!(pages[1][0].text, "SecondBeta");
}

#[test]
fn test_tounicode_bfrange_array_and_1byte_codespace_in_real_pdf() {
    let cmap = b"1 begincodespacerange\n<00> <FF>\nendcodespacerange\n\
        1 beginbfrange\n\
        <01> <0A> [<0041> <006C> <0067> <006F> <0072> <0069> <0074> <0068> <006D> <0073>]\n\
        endbfrange\n";
    let content = b"BT /F1 16 Tf 72 700 Td <0102030405060708090A> Tj ET";

    let mut builder = TestPdfBuilder::new();
    builder.add_stream(10, "", cmap);
    builder.add_obj(
        11,
        b"<< /Type /Font /Subtype /Type1 /BaseFont /AAA+SingleByteFont /ToUnicode 10 0 R >>",
    );
    builder.add_stream(12, "", content);
    builder.add_obj(
        3,
        b"<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 11 0 R >> >> /Contents 12 0 R >>",
    );
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.finish_xref(1, None);

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let pages = extract_pdf_pages_lines(&builder.buf, 1);
    assert_eq!(pages.len(), 1);
    assert_eq!(pages[0][0].text, "Algorithms");
}

#[test]
fn test_pdf_doc_encoding_and_bom_strings_in_info_dict() {
    let mut info_bytes = Vec::new();
    info_bytes.extend_from_slice(b"<< /Title (Roche");
    info_bytes.extend_from_slice(&[
        0x92, b' ', 0x84, b' ', 0x96, b' ', 0x97, b' ', 0x99, b' ', 0xA0, b' ', 0x19, b' ', 0x1E,
    ]);
    info_bytes.extend_from_slice(b") /Author (Kurt G");
    info_bytes.push(0xF6);
    info_bytes.extend_from_slice(b"del) >>");

    let mut builder = TestPdfBuilder::new();
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    builder.add_stream(4, "", b"BT /F1 12 Tf 72 700 Td (PDFDocEncoding verification page.) Tj ET");
    builder.add_obj(5, &info_bytes);
    builder.finish_xref(1, Some(5));

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let meta = extract_pdf_metadata(&builder.buf);
    assert_eq!(meta.title.as_deref(), Some("Roche™ — Œ Š Ž € ˇ ˚"));
    assert_eq!(meta.authors, vec!["Kurt Gödel"]);

    let mut bom_info = Vec::new();
    bom_info.extend_from_slice(
        b"<< /Title <FEFF005100750061006E00740075006D2014004D006100740068> /Author (",
    );
    bom_info.extend_from_slice(&[0xEF, 0xBB, 0xBF]);
    bom_info.extend_from_slice(b"Emmy Noether");
    bom_info.extend_from_slice(b") >>");

    let mut bom_builder = TestPdfBuilder::new();
    bom_builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    bom_builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    bom_builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    bom_builder.add_stream(4, "", b"BT /F1 12 Tf 72 700 Td (BOM text string verification.) Tj ET");
    bom_builder.add_obj(5, &bom_info);
    bom_builder.finish_xref(1, Some(5));

    assert!(Pdf::new(bom_builder.buf.clone()).is_ok());
    let bom_meta = extract_pdf_metadata(&bom_builder.buf);
    assert_eq!(bom_meta.title.as_deref(), Some("Quantum—Math"));
    assert_eq!(bom_meta.authors, vec!["Emmy Noether"]);
}

#[test]
fn test_compressed_root_metadata_xmp_and_form_xobject_cm_transform() {
    let xmp_xml = br#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description prism:doi="10.1000/compressed.xmp.42"><dc:title><rdf:Alt><rdf:li>Compressed XMP Stream Paper</rdf:li></rdf:Alt></dc:title></rdf:Description></rdf:RDF></x:xmpmeta>"#;
    let compressed_xmp = zlib_compress(xmp_xml);
    let form_content = b"BT /F1 10 Tf 30 340 Td (Scaled Form XObject Title Text) Tj ET";
    let page_content = b"q 2 0 0 2 10 20 cm /Fm1 Do Q";

    let mut builder = TestPdfBuilder::new();
    builder.add_stream(8, "/Type /Metadata /Subtype /XML /Filter /FlateDecode", &compressed_xmp);
    builder.add_stream(9, "/Type /XObject /Subtype /Form /Matrix [1 0 0 1 0 0]", form_content);
    builder.add_stream(4, "", page_content);
    builder.add_obj(
        3,
        b"<< /Type /Page /Parent 2 0 R /Resources << /XObject << /Fm1 9 0 R >> >> /Contents 4 0 R >>",
    );
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R /Metadata 8 0 R >>");
    builder.finish_xref(1, None);

    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let meta = extract_pdf_metadata(&builder.buf);
    assert_eq!(meta.title.as_deref(), Some("Compressed XMP Stream Paper"));
    assert_eq!(meta.doi.as_deref(), Some("10.1000/compressed.xmp.42"));

    let pages = extract_pdf_pages_lines(&builder.buf, 1);
    assert_eq!(pages.len(), 1);
    assert_eq!(pages[0][0].text, "Scaled Form XObject Title Text");
    assert!((pages[0][0].font_size - 20.0).abs() < 0.01);
    assert!((pages[0][0].y - 700.0).abs() < 0.01);
}

#[test]
fn test_y_flipped_ctm_leading_small_tf_and_form_xobject_stack_isolation() {
    // 1. Y-flipped CTM (`1 0 0 -1 0 792 cm`) with positive `0 14 TD` and `T*` advances downward.
    let flipped_content = b"1 0 0 -1 0 792 cm BT /F1 12 Tf 72 100 Td 0 14 TD (First Flipped Line Text) Tj T* (Second Flipped Line Text) Tj ET";
    let mut b1 = TestPdfBuilder::new();
    b1.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    b1.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    b1.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    b1.add_stream(4, "", flipped_content);
    b1.finish_xref(1, None);

    assert!(Pdf::new(b1.buf.clone()).is_ok());
    let pages1 = extract_pdf_pages_lines(&b1.buf, 1);
    assert_eq!(pages1.len(), 1);
    assert_eq!(pages1[0].len(), 2);
    assert_eq!(pages1[0][0].text, "First Flipped Line Text");
    assert_eq!(pages1[0][1].text, "Second Flipped Line Text");
    assert!((pages1[0][0].y - 678.0).abs() < 0.01);
    assert!((pages1[0][1].y - 664.0).abs() < 0.01);

    // 2. Small `Tf` (`0.12 Tf`) scaled by `Tm` (`100 0 0 100 ... Tm` -> 12pt) + Form XObject with
    //    unbalanced `Q Q Q` and 70x `q` + `10 0 0 10 0 0 cm` must not corrupt parent page state.
    let rogue_form = format!(
        "{} Q Q Q Q 10 0 0 10 0 0 cm BT /F1 10 Tf 0 0 Td (Form Noise) Tj ET",
        "q ".repeat(70)
    );
    let page_content =
        b"q /Fm1 Do Q BT /F1 0.12 Tf 100 0 0 100 72 600 Tm (Parent Scaled Small Tf Line) Tj ET";
    let mut b2 = TestPdfBuilder::new();
    b2.add_stream(9, "/Type /XObject /Subtype /Form", rogue_form.as_bytes());
    b2.add_stream(4, "", page_content);
    b2.add_obj(
        3,
        b"<< /Type /Page /Parent 2 0 R /Resources << /XObject << /Fm1 9 0 R >> >> /Contents 4 0 R >>",
    );
    b2.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    b2.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    b2.finish_xref(1, None);

    assert!(Pdf::new(b2.buf.clone()).is_ok());
    let pages2 = extract_pdf_pages_lines(&b2.buf, 1);
    assert_eq!(pages2.len(), 1);
    let parent_line = pages2[0].iter().find(|l| l.text == "Parent Scaled Small Tf Line").unwrap();
    assert!((parent_line.font_size - 12.0).abs() < 0.01);
    assert!((parent_line.y - 600.0).abs() < 0.01);
}

#[test]
fn test_zip_bomb_streams_are_bounded_without_oom() {
    let ten_mib_zeros = vec![0_u8; 10 * 1024 * 1024];
    let bomb = zlib_compress(&ten_mib_zeros);
    assert!(bomb.len() < 32 * 1024, "10 MiB zeros should compress to < 32 KiB");

    // 1. Bomb in page `/Contents` stream
    let mut content_bomb = TestPdfBuilder::new();
    content_bomb.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    content_bomb.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    content_bomb.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    content_bomb.add_stream(4, "/Filter /FlateDecode", &bomb);
    content_bomb.finish_xref(1, None);
    assert_eq!(extract_pdf_pages_lines(&content_bomb.buf, 2).len(), 0);

    // 2. Bomb in `/ToUnicode` stream: rejected safely while page still extracts ASCII fallback
    let mut cmap_bomb = TestPdfBuilder::new();
    cmap_bomb.add_stream(10, "/Filter /FlateDecode", &bomb);
    cmap_bomb
        .add_obj(11, b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 10 0 R >>");
    cmap_bomb.add_stream(
        12,
        "",
        b"BT /F1 14 Tf 72 700 Td (Safe Fallback Text After CMap Bomb) Tj ET",
    );
    cmap_bomb.add_obj(
        3,
        b"<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 11 0 R >> >> /Contents 12 0 R >>",
    );
    cmap_bomb.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    cmap_bomb.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    cmap_bomb.finish_xref(1, None);
    let cmap_pages = extract_pdf_pages_lines(&cmap_bomb.buf, 1);
    assert_eq!(cmap_pages.len(), 1);
    assert_eq!(cmap_pages[0][0].text, "Safe Fallback Text After CMap Bomb");

    // 3. Bomb in `/Root -> /Metadata` XMP stream: rejected safely while `/Info` still extracts
    let mut xmp_bomb = TestPdfBuilder::new();
    xmp_bomb.add_stream(8, "/Type /Metadata /Subtype /XML /Filter /FlateDecode", &bomb);
    xmp_bomb.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R /Metadata 8 0 R >>");
    xmp_bomb.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    xmp_bomb.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    xmp_bomb.add_stream(4, "", b"BT /F1 12 Tf 72 700 Td (Body text after XMP bomb.) Tj ET");
    xmp_bomb.add_obj(5, b"<< /Title (Surviving Info Title) >>");
    xmp_bomb.finish_xref(1, Some(5));
    let xmp_meta = extract_pdf_metadata(&xmp_bomb.buf);
    assert_eq!(xmp_meta.title.as_deref(), Some("Surviving Info Title"));

    // 4. Bomb in `/Type /ObjStm` stream: caught by pre-flight guard before `Pdf::new`
    let mut objstm_bomb = TestPdfBuilder::new();
    objstm_bomb.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    objstm_bomb.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    objstm_bomb.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    objstm_bomb.add_stream(4, "", b"BT /F1 12 Tf 72 700 Td (ObjStm bomb body.) Tj ET");
    objstm_bomb.add_stream(5, "/Type /ObjStm /N 1 /First 4 /Filter /FlateDecode", &bomb);
    objstm_bomb.finish_xref(1, None);
    assert!(preflight::inspect_pdf_preflight(&objstm_bomb.buf).is_none());
    assert_eq!(extract_pdf_pages_lines(&objstm_bomb.buf, 1).len(), 0);

    // 5. Bomb in `/Type /XRef` stream + chained `/Filter [/FlateDecode /FlateDecode]`
    let mut xref_bomb = b"%PDF-1.5\n".to_vec();
    let xref_pos = xref_bomb.len();
    xref_bomb.extend_from_slice(
        format!(
            "1 0 obj\n<< /Type /XRef /Size 2 /W [1 2 1] /Filter /FlateDecode /Length {} >>\nstream\n",
            bomb.len()
        )
        .as_bytes(),
    );
    xref_bomb.extend_from_slice(&bomb);
    xref_bomb.extend_from_slice(
        format!("\nendstream\nendobj\nstartxref\n{xref_pos}\n%%EOF\n").as_bytes(),
    );
    assert!(preflight::inspect_pdf_preflight(&xref_bomb).is_none());
    assert!(extract_pdf_metadata(&xref_bomb).is_empty());

    let double_flate = zlib_compress(&bomb);
    let mut chained = TestPdfBuilder::new();
    chained.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    chained.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    chained.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    chained.add_stream(4, "/Filter [/FlateDecode /FlateDecode]", &double_flate);
    chained.finish_xref(1, None);
    assert!(preflight::inspect_pdf_preflight(&chained.buf).is_none());
    assert_eq!(extract_pdf_pages_lines(&chained.buf, 1).len(), 0);

    // 6. Malicious `/XRef` with giant `/DecodeParms /Columns` rejected before `Pdf::new`
    let tiny_flate = zlib_compress(&[0_u8; 8]);
    let mut cols_bomb = b"%PDF-1.5\n".to_vec();
    let cols_pos = cols_bomb.len();
    cols_bomb.extend_from_slice(
        format!(
            "1 0 obj\n<< /Type /XRef /Size 2 /W [1 2 1] /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 1000000000 >> /Length {} >>\nstream\n",
            tiny_flate.len()
        )
        .as_bytes(),
    );
    cols_bomb.extend_from_slice(&tiny_flate);
    cols_bomb.extend_from_slice(
        format!("\nendstream\nendobj\nstartxref\n{cols_pos}\n%%EOF\n").as_bytes(),
    );
    assert!(preflight::inspect_pdf_preflight(&cols_bomb).is_none());
    assert!(extract_pdf_metadata(&cols_bomb).is_empty());
}

#[test]
fn test_preflight_closes_type2_xref_and_trailer_differential_bypasses() {
    let ten_mib_zeros = vec![0_u8; 10 * 1024 * 1024];
    let bomb = zlib_compress(&ten_mib_zeros);

    // 1A: Unlabelled stream (no `/Type /ObjStm`, `/N`, or `/First`) targeted by a type-2 XRef entry
    let mut unlabelled_type2 = b"%PDF-1.5\n".to_vec();
    let off1 = unlabelled_type2.len();
    unlabelled_type2.extend_from_slice(b"1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
    let off2 = unlabelled_type2.len();
    unlabelled_type2
        .extend_from_slice(b"2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
    let off3 = unlabelled_type2.len();
    unlabelled_type2
        .extend_from_slice(b"3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n");
    let off4 = unlabelled_type2.len();
    unlabelled_type2.extend_from_slice(b"4 0 obj\n<< /Length 0 >>\nstream\n\nendstream\nendobj\n");
    let off5 = unlabelled_type2.len();
    unlabelled_type2.extend_from_slice(
        format!("5 0 obj\n<< /Filter /FlateDecode /Length {} >>\nstream\n", bomb.len()).as_bytes(),
    );
    unlabelled_type2.extend_from_slice(&bomb);
    unlabelled_type2.extend_from_slice(b"\nendstream\nendobj\n");
    let xref_pos = unlabelled_type2.len();
    let mut raw_xref = Vec::new();
    let push_entry = |buf: &mut Vec<u8>, kind: u8, field2: u32, field3: u16| {
        buf.push(kind);
        buf.extend_from_slice(&field2.to_be_bytes());
        buf.extend_from_slice(&field3.to_be_bytes());
    };
    push_entry(&mut raw_xref, 0, 0, 0xFFFF);
    push_entry(&mut raw_xref, 1, u32::try_from(off1).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off2).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off3).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off4).unwrap(), 0);
    push_entry(&mut raw_xref, 1, u32::try_from(off5).unwrap(), 0);
    push_entry(&mut raw_xref, 2, 5, 0); // points obj 6 into unlabelled bomb stream 5!
    push_entry(&mut raw_xref, 1, u32::try_from(xref_pos).unwrap(), 0);
    let compressed_xref = zlib_compress(&raw_xref);
    unlabelled_type2.extend_from_slice(
        format!(
            "7 0 obj\n<< /Type /XRef /Size 8 /W [1 4 2] /Root 1 0 R /Info 6 0 R /Filter /FlateDecode /Length {} >>\nstream\n",
            compressed_xref.len()
        )
        .as_bytes(),
    );
    unlabelled_type2.extend_from_slice(&compressed_xref);
    unlabelled_type2.extend_from_slice(
        format!("\nendstream\nendobj\nstartxref\n{xref_pos}\n%%EOF\n").as_bytes(),
    );
    assert!(preflight::inspect_pdf_preflight(&unlabelled_type2).is_none());
    assert!(extract_pdf_metadata(&unlabelled_type2).is_empty());

    // 1D: 5,000 trailing spaces after `%%EOF` + `/A (stream)` inside an XRef stream bomb dict
    let mut padded_xref = b"%PDF-1.5\n".to_vec();
    let padded_pos = padded_xref.len();
    padded_xref.extend_from_slice(
        format!(
            "1 0 obj\n<< /Type /XRef /A (stream) /Size 2 /W [1 2 1] /Filter /FlateDecode /Length {} >>\nstream\n",
            bomb.len()
        )
        .as_bytes(),
    );
    padded_xref.extend_from_slice(&bomb);
    padded_xref.extend_from_slice(
        format!("\nendstream\nendobj\nstartxref\n{padded_pos}\n%%EOF\n").as_bytes(),
    );
    padded_xref.extend_from_slice(&vec![b' '; 5_000]);
    assert!(preflight::inspect_pdf_preflight(&padded_xref).is_none());
}

#[test]
fn test_preflight_closes_comment_flood_length_encrypt_and_filter_padding_bypasses() {
    let ten_mib_zeros = vec![0_u8; 10 * 1024 * 1024];
    let bomb = zlib_compress(&ten_mib_zeros);

    // 1B: 4,100 `% stream\n` comments before an `/ObjStm` bomb must NOT exhaust stream budget
    let mut comment_flood = TestPdfBuilder::new();
    comment_flood.buf.extend_from_slice(&b"% stream\n".repeat(4_100));
    comment_flood.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    comment_flood.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    comment_flood.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    comment_flood.add_stream(4, "", b"BT /F1 12 Tf 72 700 Td (Comment flood body text.) Tj ET");
    comment_flood.add_stream(5, "/Type /ObjStm /N 1 /First 4 /Filter /FlateDecode", &bomb);
    comment_flood.finish_xref(1, None);
    assert!(preflight::inspect_pdf_preflight(&comment_flood.buf).is_none());

    // Valid PDF with 4,100 `% stream\n` comments still parses cleanly
    let mut benign_comments = TestPdfBuilder::new();
    benign_comments.buf.extend_from_slice(&b"% stream\n".repeat(4_100));
    benign_comments.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    benign_comments.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    benign_comments.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    benign_comments.add_stream(
        4,
        "",
        b"BT /F1 16 Tf 72 700 Td (Valid PDF With Many Stream Comments) Tj ET",
    );
    benign_comments.finish_xref(1, None);
    let benign_pages = extract_pdf_pages_lines(&benign_comments.buf, 1);
    assert_eq!(benign_pages.len(), 1);
    assert_eq!(benign_pages[0][0].text, "Valid PDF With Many Stream Comments");

    // 1C: Lying huge `/Length 999999` on an earlier stream must NOT jump over a following bomb
    let mut lying_length = TestPdfBuilder::new();
    lying_length.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    lying_length.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    lying_length.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    let fake_off = lying_length.buf.len();
    lying_length.offsets.push((4, fake_off));
    lying_length
        .buf
        .extend_from_slice(b"4 0 obj\n<< /Length 999999 >>\nstream\nshort\nendstream\nendobj\n");
    lying_length.add_stream(5, "/Type /ObjStm /N 1 /First 4 /Filter /FlateDecode", &bomb);
    lying_length.finish_xref(1, None);
    assert!(preflight::inspect_pdf_preflight(&lying_length.buf).is_none());

    // 1E: `/Encrypt` present alongside `/Type /ObjStm` fails closed
    let mut encrypted_objstm = TestPdfBuilder::new();
    encrypted_objstm.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    encrypted_objstm.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    encrypted_objstm.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    encrypted_objstm.add_stream(4, "", b"");
    encrypted_objstm.add_stream(5, "/Type /ObjStm /N 1 /First 4", b"6 0 << /Title (Enc) >>");
    encrypted_objstm.add_obj(7, b"<< /Filter /Standard /V 2 /R 3 /Length 128 >>");
    let enc_xref = encrypted_objstm.buf.len();
    encrypted_objstm.buf.extend_from_slice(
        format!(
            "xref\n0 1\n0000000000 65535 f \ntrailer\n<< /Size 8 /Root 1 0 R /Encrypt 7 0 R >>\nstartxref\n{enc_xref}\n%%EOF\n"
        )
        .as_bytes(),
    );
    assert!(preflight::inspect_pdf_preflight(&encrypted_objstm.buf).is_none());

    // 1F: Non-`Name` padding inside `/Filter [123 /FlateDecode /FlateDecode]` fails closed
    let double_flate = zlib_compress(&bomb);
    let mut padded_filter = TestPdfBuilder::new();
    padded_filter.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    padded_filter.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    padded_filter.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    padded_filter.add_stream(4, "/Filter [123 /FlateDecode /FlateDecode]", &double_flate);
    padded_filter.finish_xref(1, None);
    assert!(preflight::inspect_pdf_preflight(&padded_filter.buf).is_none());
}

#[test]
fn test_spec_valid_null_filter_and_decode_parms_are_accepted() {
    let content1 = b"BT /F1 16 Tf 72 720 Td (Null Filter Stream Title Text) Tj ET";
    let content2 = zlib_compress(b"BT /F1 12 Tf 72 680 Td (Null DecodeParms Line Text) Tj ET");
    let content3 = zlib_compress(b"BT /F1 12 Tf 72 650 Td (Array Null DecodeParms Text) Tj ET");

    let mut builder = TestPdfBuilder::new();
    builder.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    builder.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    builder.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents [4 0 R 5 0 R 6 0 R] >>");
    builder.add_stream(4, "/Filter null /DecodeParms null", content1);
    builder.add_stream(5, "/Filter /FlateDecode /DecodeParms null", &content2);
    builder.add_stream(6, "/Filter [/FlateDecode] /DecodeParms [null]", &content3);
    builder.finish_xref(1, None);

    assert!(preflight::inspect_pdf_preflight(&builder.buf).is_some());
    assert!(Pdf::new(builder.buf.clone()).is_ok());
    let pages = extract_pdf_pages_lines(&builder.buf, 1);
    assert_eq!(pages.len(), 1);
    assert_eq!(pages[0].len(), 3);
    assert_eq!(pages[0][0].text, "Null Filter Stream Title Text");
    assert_eq!(pages[0][1].text, "Null DecodeParms Line Text");
    assert_eq!(pages[0][2].text, "Array Null DecodeParms Text");
}

#[test]
fn test_preflight_closes_inline_comment_xrefstm_prev_and_trailerless_objstm() {
    let ten_mib_zeros = vec![0_u8; 10 * 1024 * 1024];
    let bomb = zlib_compress(&ten_mib_zeros);

    // 1. Inline `%` comment on the `>>` line before `stream\n<bomb>` is still caught
    let mut inline_comment = TestPdfBuilder::new();
    inline_comment.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    inline_comment.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    inline_comment.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    inline_comment.add_stream(4, "", b"");
    let obj5_off = inline_comment.buf.len();
    inline_comment.offsets.push((5, obj5_off));
    inline_comment.buf.extend_from_slice(
        format!(
            "5 0 obj\n<< /Type /ObjStm /N 1 /First 4 /Filter /FlateDecode /Length {} >> % inline comment\nstream\n",
            bomb.len()
        )
        .as_bytes(),
    );
    inline_comment.buf.extend_from_slice(&bomb);
    inline_comment.buf.extend_from_slice(b"\nendstream\nendobj\n");
    inline_comment.finish_xref(1, None);
    assert!(preflight::inspect_pdf_preflight(&inline_comment.buf).is_none());

    // 2. Hybrid classic `xref` whose `/XRefStm` declares forbidden `/Prev` fails closed
    let mut hybrid_prev = TestPdfBuilder::new();
    hybrid_prev.add_obj(1, b"<< /Type /Catalog /Pages 2 0 R >>");
    hybrid_prev.add_obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
    hybrid_prev.add_obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>");
    hybrid_prev.add_stream(4, "", b"");
    let raw_xref_stm = [0_u8, 0, 0, 0, 0, 0xFF, 0xFF];
    let stm_off = hybrid_prev.add_stream(
        5,
        "/Type /XRef /Size 6 /W [1 4 2] /Index [0 1] /Prev 0",
        &raw_xref_stm,
    );
    let xref_pos = hybrid_prev.buf.len();
    hybrid_prev.buf.extend_from_slice(
        format!(
            "xref\n0 1\n0000000000 65535 f \ntrailer\n<< /Size 6 /Root 1 0 R /XRefStm {stm_off} >>\nstartxref\n{xref_pos}\n%%EOF\n"
        )
        .as_bytes(),
    );
    assert!(preflight::inspect_pdf_preflight(&hybrid_prev.buf).is_none());

    // 3. Trailer-less PDF (no `startxref`) containing `/Type /ObjStm` fails closed
    let trailerless_objstm = b"%PDF-1.5\n\
        1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n\
        2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n\
        3 0 obj\n<< /Type /Page /Parent 2 0 R >>\nendobj\n\
        5 0 obj\n<< /Type /ObjStm /N 1 /First 4 /Length 22 >>\nstream\n\
        6 0 << /Title (No) >> \nendstream\nendobj\n%%EOF\n";
    assert!(preflight::inspect_pdf_preflight(trailerless_objstm).is_none());
}
