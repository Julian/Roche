#![expect(clippy::unwrap_used)]

use std::{
    fmt::Write as _,
    io::{Cursor, Write},
};

use zip::{CompressionMethod, ZipWriter, write::SimpleFileOptions};

use super::*;
use crate::{
    document_meta::is_placeholder_entry_title,
    html::reader::{
        ArticleBlock, parse_html_article_document, prepare_epub_inline_html_for_compose,
        prepare_inline_html_for_compose,
    },
};

fn build_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut cursor = Cursor::new(Vec::new());
    {
        let mut writer = ZipWriter::new(&mut cursor);
        let stored = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        let deflated = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        for &(name, data) in entries {
            let opts = if name == "mimetype" { stored } else { deflated };
            writer.start_file(name, opts).unwrap();
            writer.write_all(data).unwrap();
        }
        writer.finish().unwrap();
    }
    cursor.into_inner()
}

const CONTAINER_OEBPS: &[u8] = br#"<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"#;

const TINY_PNG: &[u8] = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR";
const TINY_JPG: &[u8] = b"\xff\xd8\xff\xe0\x00\x10JFIF";
const TINY_GIF: &[u8] = b"GIF89a\x01\x00\x01\x00\x00\x00\x00;";
const TINY_WEBP: &[u8] = b"RIFF\x10\x00\x00\x00WEBPVP8 ";

#[expect(clippy::too_many_lines)]
fn build_sample_epub3() -> Vec<u8> {
    let opf = br##"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:isbn:978-0-14-312755-0</dc:identifier>
    <dc:identifier>https://www.gutenberg.org/ebooks/1342</dc:identifier>
    <dc:title id="t1">Pride and Prejudice</dc:title>
    <meta refines="#t1" property="title-type">main</meta>
    <dc:title id="t2">Annotated Edition</dc:title>
    <meta refines="#t2" property="title-type">subtitle</meta>
    <dc:creator id="c1">Jane Austen</dc:creator>
    <meta refines="#c1" property="role">aut</meta>
    <dc:creator id="c2">Hugh Thomson</dc:creator>
    <meta refines="#c2" property="role">ill</meta>
    <dc:language>en</dc:language>
    <dc:publisher>Public Domain Press</dc:publisher>
    <dc:date>1813</dc:date>
    <meta property="dcterms:modified">2026-01-15T12:00:00Z</meta>
    <dc:description>&lt;p&gt;A &lt;em&gt;classic&lt;/em&gt; novel of manners.&lt;/p&gt;</dc:description>
    <dc:subject>Fiction</dc:subject>
    <dc:subject>fiction</dc:subject>
    <dc:subject>England</dc:subject>
    <meta property="belongs-to-collection" id="col1">Regency Classics</meta>
    <meta refines="#col1" property="group-position">1</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="cover-img" href="Images/cover.png" media-type="image/png" properties="cover-image"/>
    <item id="plate1" href="Images/plate 1.png" media-type="image/png"/>
    <item id="icon1" href="Images/ornament.gif" media-type="image/gif"/>
    <item id="vector" href="Images/diagram.svg" media-type="image/svg+xml"/>
    <item id="css" href="Styles/book.css" media-type="text/css"/>
    <item id="print-css" href="Styles/print.css" media-type="text/css"/>
    <item id="alt-css" href="Styles/alt.css" media-type="text/css"/>
    <item id="ded" href="Text/dedication.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch1" href="Text/ch01.xhtml" media-type="application/xhtml+xml"/>
    <item id="notes" href="Text/notes.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="ded"/>
    <itemref idref="ch1"/>
    <itemref idref="notes" linear="no"/>
  </spine>
</package>"##;

    let nav = br#"<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <nav epub:type="toc">
    <ol>
      <li><a href="Text/dedication.xhtml">Dedication</a></li>
      <li>
        <a href="Text/ch01.xhtml">Chapter I</a>
        <ol>
          <li><a href="Text/ch01.xhtml#sec-opening">Opening Sentence</a></li>
        </ol>
      </li>
      <li><a href="Text/notes.xhtml">Endnotes</a></li>
    </ol>
  </nav>
  <nav epub:type="landmarks">
    <ol>
      <li><a epub:type="bodymatter" href="Text/ch01.xhtml">Start Reading</a></li>
      <li><a epub:type="toc" href="nav.xhtml">Contents</a></li>
    </ol>
  </nav>
</body>
</html>"#;

    let css = br"
        .ital { font-style: italic; color: #000000; background: #ffffff; }
        .strong-word { font-weight: 700; }
        .sr-hidden { display: none; }
        .note-sup { vertical-align: super; }
        .merged { font-style: italic; }
    ";
    let print_css = br".print-ignored { display: none; }";
    let alt_css = br".alt-ignored { display: none; }";

    let ded = br#"<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Dedication</title></head>
<body><p>For M.</p></body>
</html>"#;

    let ch1 = br##"<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xmlns:xlink="http://www.w3.org/1999/xlink">
<head>
  <title>Chapter I</title>
  <link rel="stylesheet" href="../Styles/book.css"/>
  <link rel="stylesheet" media="print" href="../Styles/print.css"/>
  <link rel="alternate stylesheet" href="../Styles/alt.css"/>
  <style>.inline-sub { vertical-align: sub; } .merged { font-weight: 700; }</style>
</head>
<body>
  <script>alert('xss')</script>
  <h1 id="sec-opening">Chapter I</h1>
  <a name="legacy-anchor"></a>
  <p xml:id="xml-target" class="print-ignored alt-ignored">Visible print/alt prose.</p>
  <svg id="cover-svg" viewBox="0 0 400 300"><image xlink:href="../Images/plate%201.png" width="400" height="300"/></svg>
  <svg><script>evil()</script><image href="../Images/plate%201.png"/></svg>
  <img src="../Images/ornament.gif" width="24" height="24" alt="ornament"/>
  <img src="https://tracker.example/pixel.png" alt="tracker"/>
  <p>It is a <span class="ital">truth</span> <span class="strong-word">universally</span> <span class="merged">both</span> acknowledged<a class="note-sup" epub:type="noteref" href="notes.xhtml#fn1">1</a>, with H<span class="inline-sub">2</span>O and <math display="inline"><msup><mi>x</mi><mn>2</mn></msup></math>.</p>
  <p class="sr-hidden">Hidden accessibility boilerplate</p>
  <p>See <a href="#sec-opening">top</a>, <a href="#legacy-anchor">legacy</a>, <a href="#xml-target">xmlid</a>, <a href="#fn%3A1">encoded</a>, <a href="https://example.org/notes">external</a>, <a href="javascript:alert(1)">bad</a>, and literal text src="epub-asset://untouched".</p>
</body>
</html>"##;

    let notes = r#"<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>Endnotes</title></head>
<body>
  <p id="fn1">First note about Regency England. <a epub:type="backlink" href="ch01.xhtml#sec-opening">↩</a></p>
</body>
</html>"#
        .as_bytes();

    build_zip(&[
        ("mimetype", b"application/epub+zip"),
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/nav.xhtml", nav),
        ("OEBPS/Images/cover.png", TINY_PNG),
        ("OEBPS/Images/plate 1.png", TINY_PNG),
        ("OEBPS/Images/ornament.gif", TINY_GIF),
        ("OEBPS/Images/diagram.svg", b"<svg xmlns='http://www.w3.org/2000/svg'/>"),
        ("OEBPS/Styles/book.css", css),
        ("OEBPS/Styles/print.css", print_css),
        ("OEBPS/Styles/alt.css", alt_css),
        ("OEBPS/Text/dedication.xhtml", ded),
        ("OEBPS/Text/ch01.xhtml", ch1),
        ("OEBPS/Text/notes.xhtml", notes),
    ])
}

#[test]
fn epub3_package_metadata_toc_landmarks_cover_and_file_open() {
    let bytes = build_sample_epub3();
    assert!(is_valid_epub_bytes(&bytes));
    assert!(is_placeholder_entry_title("pride-and-prejudice.epub", None));

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let pkg = doc.package().unwrap();
    assert_eq!(pkg.package_path, "OEBPS/package.opf");
    assert_eq!(pkg.metadata.epub_version, EpubVersion::Epub3);
    assert_eq!(pkg.metadata.title.as_deref(), Some("Pride and Prejudice"));
    assert_eq!(pkg.metadata.subtitle.as_deref(), Some("Annotated Edition"));
    assert_eq!(pkg.metadata.authors, vec!["Jane Austen"]);
    assert_eq!(pkg.metadata.contributors, vec!["Hugh Thomson"]);
    assert_eq!(pkg.metadata.isbn.as_deref(), Some("9780143127550"));
    assert_eq!(pkg.metadata.identifiers.len(), 2);
    assert_eq!(pkg.metadata.release_year, Some(1813));
    assert_eq!(pkg.metadata.language.as_deref(), Some("en"));
    assert_eq!(pkg.metadata.publisher.as_deref(), Some("Public Domain Press"));
    assert_eq!(pkg.metadata.description.as_deref(), Some("A classic novel of manners."));
    assert_eq!(pkg.metadata.subjects, vec!["Fiction", "England"]);
    assert_eq!(pkg.metadata.series_name.as_deref(), Some("Regency Classics"));
    assert_eq!(pkg.metadata.series_index.as_deref(), Some("1"));
    assert_eq!(pkg.metadata.cover_path.as_deref(), Some("OEBPS/Images/cover.png"));
    assert_eq!(pkg.metadata.cover_media_type.as_deref(), Some("image/png"));

    let doc_meta = pkg.metadata.to_document_metadata();
    assert_eq!(doc_meta.title.as_deref(), Some("Pride and Prejudice: Annotated Edition"));
    assert_eq!(doc_meta.authors, vec!["Jane Austen"]);
    assert_eq!(doc_meta.isbn.as_deref(), Some("9780143127550"));
    assert_eq!(doc_meta.release_year, Some(1813));

    assert_eq!(pkg.spine.len(), 3);
    assert!(pkg.spine[0].linear);
    assert!(pkg.spine[1].linear);
    assert!(!pkg.spine[2].linear);

    assert_eq!(pkg.toc.len(), 4);
    assert_eq!(pkg.toc[1].label, "Chapter I");
    assert_eq!(pkg.toc[1].spine_index, Some(1));
    assert_eq!(pkg.toc[2].label, "Opening Sentence");
    assert_eq!(pkg.toc[2].depth, 1);
    assert_eq!(pkg.toc[2].parent_index, Some(1));
    assert_eq!(pkg.toc[2].fragment.as_deref(), Some("prose-sec-opening"));
    assert_eq!(pkg.landmarks.bodymatter_spine_index, Some(1));

    let cover = doc.extract_cover().unwrap().unwrap();
    assert_eq!(cover.path, "OEBPS/Images/cover.png");
    assert_eq!(cover.media_type, "image/png");
    assert_eq!(cover.bytes, TINY_PNG);

    let plate = doc.read_image_resource("OEBPS/Images/plate 1.png").unwrap();
    assert_eq!(plate.media_type, "image/png");
    assert_eq!(plate.bytes, TINY_PNG);

    // SVG resources must be rejected by `read_image_resource`.
    assert!(matches!(
        doc.read_image_resource("OEBPS/Images/diagram.svg"),
        Err(EpubError::UnsupportedMediaType { .. })
    ));

    // Verify file-backed `EpubDocument::open_file` and `is_valid_epub_file`.
    let tmp_path =
        std::env::temp_dir().join(format!("roche_epub_test_{}.epub", std::process::id()));
    std::fs::write(&tmp_path, &bytes).unwrap();
    assert!(is_valid_epub_file(&tmp_path));
    let mut file_doc = EpubDocument::open_file(&tmp_path).unwrap();
    assert_eq!(file_doc.metadata().title.as_deref(), Some("Pride and Prejudice"));
    assert_eq!(file_doc.package().unwrap().toc.len(), 4);
    let _ = std::fs::remove_file(&tmp_path);
}

#[test]
fn epub3_chapter_sanitization_css_merge_links_and_compose_blocks() {
    let bytes = build_sample_epub3();
    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();

    // Short dedication must not be dropped by article Readability heuristics.
    let ded = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    assert!(ded.html.contains("For M."), "dedication HTML: {}", ded.html);
    assert_eq!(ded.word_count, 2);

    // Default `epub-asset://` mode (for Android / UniFFI).
    let ch1 = doc.render_chapter(1, &EpubChapterRenderOptions::default()).unwrap();
    assert_eq!(ch1.title.as_deref(), Some("Chapter I"));
    assert!(!ch1.html.contains("alert('xss')"));
    assert!(!ch1.html.contains("evil()"));
    assert!(!ch1.html.contains("tracker.example"));
    assert!(!ch1.html.contains("Hidden accessibility boilerplate"));
    assert!(!ch1.html.contains("javascript:"));
    assert!(ch1.html.contains("Visible print/alt prose."), "print/alt CSS ignored: {}", ch1.html);
    assert!(ch1.html.contains("<em>truth</em>"), "CSS italic lifted: {}", ch1.html);
    assert!(ch1.html.contains("<strong>universally</strong>"), "CSS bold lifted: {}", ch1.html);
    assert!(
        ch1.html.contains("<strong><em>both</em></strong>")
            || ch1.html.contains("<em><strong>both</strong></em>"),
        "linked + inline CSS merged on same class: {}",
        ch1.html
    );
    assert!(
        ch1.html.contains("<sup>") && ch1.html.contains("class=\"epub-noteref\""),
        "author class preserved for vertical-align:super lifting + epub-noteref kept: {}",
        ch1.html
    );
    assert!(ch1.html.contains("<sub>2</sub>"), "inline style sub lifted: {}", ch1.html);
    assert!(ch1.html.contains("<math display=\"inline\">"), "MathML kept: {}", ch1.html);
    assert!(
        ch1.html.contains("id=\"prose-cover-svg\"")
            && ch1.html.contains("src=\"epub-asset://OEBPS/Images/plate%201.png\""),
        "SVG image unwrapped with id & encoded path: {}",
        ch1.html
    );
    assert!(ch1.html.contains("id=\"prose-legacy-anchor\""), "a[name] promoted: {}", ch1.html);
    assert!(ch1.html.contains("id=\"prose-xml-target\""), "xml:id promoted: {}", ch1.html);
    assert!(ch1.html.contains("href=\"#prose-fn:1\""), "same-chapter %3A decoded: {}", ch1.html);
    assert!(
        ch1.html.contains("href=\"#epub-spine-2--prose-fn1\""),
        "cross-chapter footnote rewritten: {}",
        ch1.html
    );
    assert!(
        ch1.html.contains("href=\"https://example.org/notes\"")
            && ch1.html.contains("rel=\"noopener noreferrer\""),
        "external link hardened: {}",
        ch1.html
    );

    // Web `asset_url_prefix` mode must rewrite `<img src>` without corrupting literal prose text.
    let ch1_web = doc
        .render_chapter(
            1,
            &EpubChapterRenderOptions {
                asset_url_prefix: Some("/api/v1/media/item-42/epub-asset".to_owned()),
            },
        )
        .unwrap();
    assert!(
        ch1_web
            .html
            .contains("src=\"/api/v1/media/item-42/epub-asset/OEBPS/Images/plate%201.png\""),
        "prefix rewrite: {}",
        ch1_web.html
    );
    assert!(
        ch1_web.html.contains("literal text src=\"epub-asset://untouched\"")
            || ch1_web.html.contains("literal text src=&quot;epub-asset://untouched&quot;"),
        "literal prose untouched: {}",
        ch1_web.html
    );

    // Unsafe `asset_url_prefix` fails closed with `InvalidPath`.
    assert!(matches!(
        doc.render_chapter(
            1,
            &EpubChapterRenderOptions { asset_url_prefix: Some("//evil.example/x/".to_owned()) },
        ),
        Err(EpubError::InvalidPath(_))
    ));
}

#[test]
fn epub3_compose_blocks_preserve_local_assets_and_backlinks_only_for_epub() {
    let bytes = build_sample_epub3();
    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let ch1 = doc.render_chapter(1, &EpubChapterRenderOptions::default()).unwrap();

    // Compose AST bridge preserves `epub-asset://` (including small <=32px local ornaments!),
    // `#epub-spine-...` links, AND cross-chapter `↩` backlinks ONLY for EPUB.
    let blocks_doc = doc.render_chapter_blocks(1).unwrap();
    assert!(blocks_doc.document.blocks.iter().any(|b| matches!(
        b,
        ArticleBlock::ImageBlock { url, .. } if url == "epub-asset://OEBPS/Images/plate%201.png"
    )));
    assert!(blocks_doc.document.blocks.iter().any(|b| matches!(
        b,
        ArticleBlock::ImageBlock { url, .. } if url == "epub-asset://OEBPS/Images/ornament.gif"
    )));
    assert!(blocks_doc.document.blocks.iter().any(|b| matches!(
        b,
        ArticleBlock::Paragraph { html } if html.contains("#epub-spine-2--prose-fn1")
    )));

    let notes_blocks = doc.render_chapter_blocks(2).unwrap();
    assert!(
        notes_blocks.document.blocks.iter().any(|b| matches!(
            b,
            ArticleBlock::Paragraph { html } if html.contains("#epub-spine-1--prose-sec-opening") && html.contains('↩')
        )),
        "cross-chapter backlink preserved in Compose AST: {:?}",
        notes_blocks.document.blocks
    );

    // Regular article parser and inline HTML helper reject EPUB-internal URLs.
    let regular_article = parse_html_article_document(&ch1.html, None, None);
    assert!(!regular_article.blocks.iter().any(
        |b| matches!(b, ArticleBlock::ImageBlock { url, .. } if url.starts_with(EPUB_ASSET_SCHEME))
    ));
    assert!(
        !regular_article.blocks.iter().any(
            |b| matches!(b, ArticleBlock::Paragraph { html } if html.contains("#epub-spine-"))
        )
    );
    let sample_inline = r##"Note <a href="#epub-spine-2--prose-fn1">1</a>"##;
    assert!(
        prepare_epub_inline_html_for_compose(sample_inline, None)
            .contains("#epub-spine-2--prose-fn1")
    );
    assert!(!prepare_inline_html_for_compose(sample_inline, None, None).contains("#epub-spine-"));
}

#[test]
fn epub2_ncx_nested_toc_empty_parent_guide_and_xhtml_cover_fallback() {
    let opf = br#"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="id">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
    <dc:title>Moby-Dick</dc:title>
    <dc:creator opf:role="aut">Herman Melville</dc:creator>
    <dc:date opf:event="modification">2024-05-01</dc:date>
    <dc:date opf:event="publication">1851-10-18</dc:date>
    <meta name="cover" content="cover-page"/>
    <meta name="calibre:series" content="Sea Tales"/>
    <meta name="calibre:series_index" content="2"/>
  </metadata>
  <manifest>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="cover-page" href="cover.xhtml" media-type="application/xhtml+xml"/>
    <item id="cover-jpg" href="art/whale.jpg" media-type="image/jpeg"/>
    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine toc="ncx">
    <itemref idref="cover-page"/>
    <itemref idref="c1"/>
  </spine>
  <guide>
    <reference type="cover" title="Cover" href="cover.xhtml"/>
    <reference type="text" title="Start" href="ch1.xhtml"/>
  </guide>
</package>"#;

    let ncx = br#"<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <navMap>
    <navPoint id="np-empty" playOrder="0">
      <navLabel><text>   </text></navLabel>
      <navPoint id="np1" playOrder="1">
        <navLabel><text>Part I</text></navLabel>
        <navLabel><text>&mdash; Loomings</text></navLabel>
        <content src="ch1.xhtml"/>
        <navPoint id="np2" playOrder="2">
          <navLabel><text>Caf&eacute; Scene</text></navLabel>
          <content src="ch1.xhtml#cafe"/>
        </navPoint>
      </navPoint>
    </navPoint>
  </navMap>
</ncx>"#;

    let cover_xhtml = br#"<html xmlns="http://www.w3.org/1999/xhtml">
<body><img src="missing.png"/><svg><image xlink:href="art/whale.jpg"/></svg></body>
</html>"#;
    let ch1 = br#"<html xmlns="http://www.w3.org/1999/xhtml">
<body><h1 id="cafe">Loomings</h1><p>Call me Ishmael.</p></body>
</html>"#;

    let bytes = build_zip(&[
        ("mimetype", b"application/epub+zip"),
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/toc.ncx", ncx),
        ("OEBPS/cover.xhtml", cover_xhtml),
        ("OEBPS/art/whale.jpg", TINY_JPG),
        ("OEBPS/ch1.xhtml", ch1),
    ]);

    let pkg = parse_epub_package(&bytes).unwrap();
    assert_eq!(pkg.metadata.epub_version, EpubVersion::Epub2);
    assert_eq!(pkg.metadata.release_year, Some(1851));
    assert_eq!(pkg.metadata.series_name.as_deref(), Some("Sea Tales"));
    assert_eq!(pkg.metadata.series_index.as_deref(), Some("2"));
    assert_eq!(pkg.metadata.cover_path.as_deref(), Some("OEBPS/art/whale.jpg"));
    assert_eq!(pkg.metadata.cover_media_type.as_deref(), Some("image/jpeg"));
    assert_eq!(pkg.landmarks.cover_spine_index, Some(0));
    assert_eq!(pkg.landmarks.bodymatter_spine_index, Some(1));

    // Empty NCX parent must not inflate child depth; multiple `<navLabel>`s get separated cleanly.
    assert_eq!(pkg.toc.len(), 2);
    assert_eq!(pkg.toc[0].label, "Part I — Loomings");
    assert_eq!(pkg.toc[0].depth, 0);
    assert_eq!(pkg.toc[0].parent_index, None);
    assert_eq!(pkg.toc[0].spine_index, Some(1));
    assert_eq!(pkg.toc[1].label, "Café Scene");
    assert_eq!(pkg.toc[1].depth, 1);
    assert_eq!(pkg.toc[1].parent_index, Some(0));
    assert_eq!(pkg.toc[1].fragment.as_deref(), Some("prose-cafe"));
}

#[test]
fn fallback_toc_windows1252_and_utf8_prose_charset_mention() {
    let opf = br#"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>Legacy Encoding</dc:title>
  </metadata>
  <manifest>
    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
</package>"#;

    // Windows-1252 encoded `Café — résumé` (`0xE9` = é, `0x97` = —).
    let mut ch1 = b"<?xml version=\"1.0\" encoding=\"windows-1252\"?><html><body><h1>Caf".to_vec();
    ch1.push(0xE9);
    ch1.extend_from_slice(b" ");
    ch1.push(0x97);
    ch1.extend_from_slice(b" r");
    ch1.push(0xE9);
    ch1.extend_from_slice(b"sum");
    ch1.push(0xE9);
    ch1.extend_from_slice(b"</h1><p>Body text.</p></body></html>");

    // Valid UTF-8 chapter discussing `charset="iso-8859-1"` and `encoding="utf-16"` in prose.
    let ch2 = r#"<html><head><title>UTF-8 Prose</title></head><body><p>HTML examples often show charset="iso-8859-1" or encoding="utf-16" next to Café — 東京.</p></body></html>"#
        .as_bytes();

    let bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/ch1.xhtml", &ch1),
        ("OEBPS/ch2.xhtml", ch2),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let pkg = doc.package().unwrap();
    assert_eq!(pkg.toc.len(), 2);
    assert_eq!(pkg.toc[0].label, "Café — résumé");
    assert_eq!(pkg.toc[1].label, "UTF-8 Prose");

    let rendered1 = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    assert!(rendered1.html.contains("Café — résumé"));
    let rendered2 = doc.render_chapter(1, &EpubChapterRenderOptions::default()).unwrap();
    assert!(
        rendered2.html.contains("Café — 東京"),
        "UTF-8 must not be mojibaked: {}",
        rendered2.html
    );
}

#[test]
fn spine_weights_and_unicode_in_book_search_exclude_css_hidden() {
    let bytes = build_sample_epub3();
    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let weights = doc.compute_spine_weights().unwrap();
    assert_eq!(weights.len(), 3);
    assert!(weights[0] > 0 && weights[1] > weights[0] && weights[2] > 0);

    let hits = doc.search_text("UNIVERSALLY", 10).unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].spine_index, 1);
    assert_eq!(hits[0].chapter_title.as_deref(), Some("Chapter I"));
    assert!(hits[0].snippet.contains("universally"));

    // CSS-hidden text (`.sr-hidden { display: none; }`) must NOT produce phantom search hits.
    assert_eq!(doc.search_text("Hidden accessibility boilerplate", 10).unwrap(), Vec::new());

    let note_hits = doc.search_text("regency england", 10).unwrap();
    assert_eq!(note_hits.len(), 1);
    assert_eq!(note_hits[0].spine_index, 2);
    assert_eq!(note_hits[0].chapter_title.as_deref(), Some("Endnotes"));

    assert_eq!(doc.search_text("   ", 10).unwrap(), Vec::new());
    assert_eq!(doc.search_text("truth", 0).unwrap(), Vec::new());
    assert_eq!(doc.search_text(&"a".repeat(600), 10).unwrap(), Vec::new());

    // Multi-codepoint Unicode lowercase (`İ` -> `i\u{307}`) maps `char_offset` & snippet cleanly.
    let opf_tr = br#"<package version="3.0"><metadata/><manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"#;
    let ch_tr = "<html><body><p>Prefix İSTANBUL target word here.</p></body></html>".as_bytes();
    let tr_bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf_tr),
        ("OEBPS/c1.xhtml", ch_tr),
    ]);
    let mut tr_doc = EpubDocument::from_bytes(&tr_bytes).unwrap();
    let tr_hits = tr_doc.search_text("target", 5).unwrap();
    assert_eq!(tr_hits.len(), 1);
    assert_eq!(tr_hits[0].char_offset, 16);
    assert!(tr_hits[0].snippet.contains("İSTANBUL target word"));
}

#[test]
fn rejects_zip_bombs_and_bounds_cumulative_scan_dos() {
    let huge_xml = vec![b' '; MAX_EPUB_XML_ENTRY_BYTES + 4096];
    let bytes =
        build_zip(&[("mimetype", b"application/epub+zip"), ("META-INF/container.xml", &huge_xml)]);
    assert!(matches!(
        parse_epub_package(&bytes),
        Err(EpubError::EntryTooLarge { ref path, .. }) if path == "META-INF/container.xml"
    ));

    let opf_big = br#"<package version="3.0"><metadata/><manifest><item id="c1" href="big.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"#;
    let huge_chapter = vec![b'a'; MAX_EPUB_CHAPTER_BYTES + 4096];
    let bytes_big_ch = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf_big),
        ("OEBPS/big.xhtml", &huge_chapter),
    ]);
    assert!(matches!(
        render_epub_chapter(&bytes_big_ch, 0, &EpubChapterRenderOptions::default()),
        Err(EpubError::EntryTooLarge { ref path, .. }) if path == "OEBPS/big.xhtml"
    ));

    // Cumulative DoS test: 20 distinct chapters each > MAX_EPUB_CHAPTER_BYTES (so each fails with
    // EntryTooLarge), followed by a valid searchable chapter. Because failed reads still deduct
    // from the 32 MiB scan budget, the budget exhausts after 8 oversized entries and terminates
    // without decompressing the entire archive or reaching the tail chapter.
    let mut manifest = String::new();
    let mut spine = String::new();
    let mut entries: Vec<(String, Vec<u8>)> = vec![
        ("mimetype".to_owned(), b"application/epub+zip".to_vec()),
        ("META-INF/container.xml".to_owned(), CONTAINER_OEBPS.to_vec()),
    ];
    let oversize_html = vec![b' '; MAX_EPUB_CHAPTER_BYTES + 64];
    for i in 0..12 {
        let _ = write!(
            manifest,
            "<item id=\"b{i}\" href=\"b{i}.xhtml\" media-type=\"application/xhtml+xml\"/>"
        );
        let _ = write!(spine, "<itemref idref=\"b{i}\"/>");
        entries.push((format!("OEBPS/b{i}.xhtml"), oversize_html.clone()));
    }
    manifest
        .push_str("<item id=\"tail\" href=\"tail.xhtml\" media-type=\"application/xhtml+xml\"/>");
    spine.push_str("<itemref idref=\"tail\"/>");
    entries.push((
        "OEBPS/tail.xhtml".to_owned(),
        b"<html><body><p>needle-after-budget</p></body></html>".to_vec(),
    ));
    let opf_cum = format!(
        "<package version=\"3.0\"><metadata/><manifest>{manifest}</manifest><spine>{spine}</spine></package>"
    );
    entries.push(("OEBPS/package.opf".to_owned(), opf_cum.into_bytes()));
    let entry_refs: Vec<(&str, &[u8])> =
        entries.iter().map(|(k, v)| (k.as_str(), v.as_slice())).collect();
    let cum_bytes = build_zip(&entry_refs);

    let mut cum_doc = EpubDocument::from_bytes(&cum_bytes).unwrap();
    // Fallback TOC finishes boundedly despite 12 >4 MiB chapters (uses 32 KiB head reads).
    assert_eq!(cum_doc.package().unwrap().toc.len(), 13);
    // Cumulative 32 MiB scan cap stops search & weights before decompressing past budget.
    assert_eq!(cum_doc.search_text("needle-after-budget", 5).unwrap(), Vec::new());
    let weights = cum_doc.compute_spine_weights().unwrap();
    assert_eq!(weights.len(), 13);
    assert_eq!(weights[12], 0);
}

#[test]
fn rejects_drm_encryption_and_xml_parser_bypasses() {
    let opf = br#"<package version="3.0"><metadata><dc:title xmlns:dc="http://purl.org/dc/elements/1.1/">Book</dc:title></metadata><manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"#;
    let ch = b"<html><body><p>Hello</p></body></html>";

    let run = |enc: &[u8]| {
        let bytes = build_zip(&[
            ("META-INF/container.xml", CONTAINER_OEBPS),
            ("META-INF/encryption.xml", enc),
            ("OEBPS/package.opf", opf),
            ("OEBPS/c1.xhtml", ch),
        ]);
        EpubDocument::from_bytes(&bytes).map(|_| ())
    };

    // Benign IDPF & Adobe font obfuscation on strict font extensions is allowed.
    let benign_enc = br#"<encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container" xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
      <enc:EncryptedData>
        <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
        <enc:CipherData><enc:CipherReference URI="OEBPS/Fonts/serif.woff2"/></enc:CipherData>
      </enc:EncryptedData>
      <enc:EncryptedData>
        <enc:EncryptionMethod Algorithm="http://ns.adobe.com/pdf/enc#RC"/>
        <enc:CipherData><enc:CipherReference URI="OEBPS/Fonts/body.ttf"/></enc:CipherData>
      </enc:EncryptedData>
    </encryption>"#;
    assert_eq!(run(benign_enc), Ok(()));

    let blocked_cases: &[&[u8]] = &[
        // AES content DRM.
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/><enc:CipherData><enc:CipherReference URI="OEBPS/c1.xhtml"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        // Font obfuscation misapplied to XHTML, extensionless, JPG, SVG, query-param, percent-encoded ext.
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/c1.xhtml"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/ch1"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/cover.jpg"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/fig.svg"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/c1.xhtml?x=1.woff2"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/c1.%78html"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        // Missing CipherReference / inline CipherValue / empty EncryptedData.
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherValue>AAAA</enc:CipherValue><enc:CipherReference URI="OEBPS/f.woff2"/></enc:CipherData></enc:EncryptedData></encryption>"#,
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData/></encryption>"#,
        // Nested `<KeyInfo><EncryptedKey><EncryptionMethod>` attempting to override AES-CBC.
        br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#" xmlns:ds="http://www.w3.org/2000/09/xmldsig#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/><ds:KeyInfo><enc:EncryptedKey><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/></enc:EncryptedKey></ds:KeyInfo><enc:CipherData><enc:CipherReference URI="OEBPS/Fonts/serif.woff2"/></enc:CipherData></enc:EncryptedData></encryption>"#,
    ];

    for (idx, payload) in blocked_cases.iter().enumerate() {
        assert_eq!(
            run(payload),
            Err(EpubError::EncryptedDrm),
            "encryption.xml bypass case {idx} must be rejected"
        );
    }
}

#[test]
fn rejects_spoofed_image_mime_and_non_raster_magic_bytes() {
    let opf = br#"<package version="3.0"><metadata/>
      <manifest>
        <item id="cov" href="cover.png" media-type="image/png" properties="cover-image"/>
        <item id="evil-mt" href="evil.png" media-type="text/html"/>
        <item id="webp" href="ok.webp" media-type="image/webp"/>
        <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine><itemref idref="c1"/></spine>
    </package>"#;
    let ch = b"<html><body><img src=\"evil.png\"/><img src=\"ok.webp\"/></body></html>";
    let bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/cover.png", b"<svg onload=\"alert(1)\"/>"),
        ("OEBPS/evil.png", TINY_PNG),
        ("OEBPS/ok.webp", TINY_WEBP),
        ("OEBPS/c1.xhtml", ch),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    // SVG payload disguised as cover.png must fail magic-byte verification.
    assert!(matches!(doc.extract_cover(), Err(EpubError::UnsupportedMediaType { .. })));
    assert!(matches!(
        doc.read_image_resource("OEBPS/cover.png"),
        Err(EpubError::UnsupportedMediaType { .. })
    ));
    // Manifest-declared `text/html` must NOT fall back to `.png` extension.
    assert!(matches!(
        doc.read_image_resource("OEBPS/evil.png"),
        Err(EpubError::UnsupportedMediaType { .. })
    ));
    let rendered = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    assert!(!rendered.html.contains("evil.png"));
    assert!(rendered.html.contains("epub-asset://OEBPS/ok.webp"));
    // Legitimate WebP passes both manifest and magic-byte sniffing.
    let ok_webp = doc.read_image_resource("OEBPS/ok.webp").unwrap();
    assert_eq!(ok_webp.media_type, "image/webp");
}

#[test]
fn sanitization_hardening_code_highlight_video_area_mathml_and_xxe() {
    let opf = br#"<package version="3.0"><metadata/>
      <manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>
      <spine><itemref idref="c1"/></spine>
    </package>"#;
    let ch = br#"<html><body>
      <p id="dup">One</p>
      <p id="dup">Two</p>
      <p>   </p>
      <p><span class="syn-kw">untrusted-span</span></p>
      <pre><span><code class="evil-ui-class">fn main() {}</code></span></pre>
      <pre><code class="language-rust">let x = 1;</code></pre>
      <iframe src="https://www.youtube.com/embed/dQw4w9WgXcQ"></iframe>
      <lite-youtube videoid="dQw4w9WgXcQ"></lite-youtube>
      <map name="m"><area href="https://evil.example/click" alt="bad"/></map>
      <math><semantics><mi>x</mi><annotation-xml encoding="text/html"><img src="x" onerror="alert(1)"/></annotation-xml></semantics></math>
    </body></html>"#;
    let bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/c1.xhtml", ch),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let mut highlighter = |code_el: &mut crate::html::dom::DomElement, _pre_lang: Option<&str>| {
        if code_el.attr("class") == Some("language-rust") {
            let text = code_el.plain_text();
            code_el.children = vec![crate::html::dom::DomNode::TrustedRawHtml(format!(
                "<span class=\"syn-kw\">{text}</span>"
            ))];
        }
    };
    let rendered = doc
        .render_chapter_with_highlighter(0, &EpubChapterRenderOptions::default(), &mut highlighter)
        .unwrap();

    assert!(!rendered.html.contains("evil-ui-class"), "stripped non-lang class: {}", rendered.html);
    assert!(
        !rendered.html.contains("<span class=\"syn-kw\">untrusted-span</span>"),
        "author-supplied syn-kw span must be stripped before highlight pass: {}",
        rendered.html
    );
    assert!(
        rendered.html.contains("<pre tabindex=\"0\">"),
        "pre tabindex added: {}",
        rendered.html
    );
    assert!(
        rendered.html.contains("<span class=\"syn-kw\">let x = 1;</span>"),
        "CodeHighlightHook preserved: {}",
        rendered.html
    );
    assert!(!rendered.html.contains("youtube.com"), "video embeds dropped: {}", rendered.html);
    assert!(!rendered.html.contains("evil.example"), "area/map dropped: {}", rendered.html);
    assert!(
        !rendered.html.contains("onerror"),
        "MathML annotation-xml XSS dropped: {}",
        rendered.html
    );
    assert_eq!(rendered.html.matches("id=\"prose-dup\"").count(), 1);
    assert!(!rendered.html.contains("<p></p>"));

    // XXE blocked in container.xml, encryption.xml, package.opf, and toc.ncx.
    let xxe = b"<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>";
    let xxe_container = [xxe.as_slice(), b"<container/>"].concat();
    assert_eq!(
        parse_epub_package(&build_zip(&[("META-INF/container.xml", &xxe_container)])),
        Err(EpubError::ExternalDtdBlocked)
    );
    let xxe_enc = [xxe.as_slice(), b"<encryption/>"].concat();
    assert_eq!(
        parse_epub_package(&build_zip(&[
            ("META-INF/container.xml", CONTAINER_OEBPS),
            ("META-INF/encryption.xml", &xxe_enc),
        ])),
        Err(EpubError::ExternalDtdBlocked)
    );
    let xxe_opf = [xxe.as_slice(), b"<package/>"].concat();
    assert_eq!(
        parse_epub_package(&build_zip(&[
            ("META-INF/container.xml", CONTAINER_OEBPS),
            ("OEBPS/package.opf", &xxe_opf),
        ])),
        Err(EpubError::ExternalDtdBlocked)
    );
    let opf_with_ncx = br#"<package version="2.0"><metadata/><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine toc="ncx"><itemref idref="c1"/></spine></package>"#;
    let xxe_ncx = [xxe.as_slice(), b"<ncx/>"].concat();
    assert_eq!(
        parse_epub_package(&build_zip(&[
            ("META-INF/container.xml", CONTAINER_OEBPS),
            ("OEBPS/package.opf", opf_with_ncx),
            ("OEBPS/toc.ncx", &xxe_ncx),
            ("OEBPS/c1.xhtml", b"<html><body><p>ok</p></body></html>"),
        ])),
        Err(EpubError::ExternalDtdBlocked)
    );
}

#[test]
fn path_encoding_case_mismatch_non_epub_mimetype_and_href_bounds() {
    // Non-EPUB `mimetype` with `META-INF/container.xml` (e.g. ODT) must fail preflight.
    let odt_bytes = build_zip(&[
        ("mimetype", b"application/vnd.oasis.opendocument.text"),
        ("META-INF/container.xml", CONTAINER_OEBPS),
    ]);
    assert!(!is_valid_epub_bytes(&odt_bytes));
    assert!(!is_valid_epub_bytes(b"not a zip"));
    assert!(!is_valid_epub_bytes(&build_zip(&[("hello.txt", b"world")])));

    // Literal `%25`, `%ab`, `#`, and root-level `:` in ZIP entry names + case-mismatched paths +
    // OPF-relative `<meta name="cover" content="Images/cover.jpg"/>`.
    let container_weird = br#"<container><rootfiles><rootfile full-path="dir%25/book#1.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#;
    let opf_weird = br#"<package version="2.0">
      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
        <dc:title>Special Paths</dc:title>
        <meta name="cover" content="Images/cover.jpg"/>
      </metadata>
      <manifest>
        <item id="img1" href="/a:b%25c%23d%25ab.png" media-type="image/png"/>
        <item id="cov" href="Images/cover.jpg" media-type="image/jpeg"/>
        <item id="c1" href="Text/Ch01.XHTML" media-type="application/xhtml+xml"/>
        <item id="c2" href="Text/ch02.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
    </package>"#;
    let c1 = br#"<html><body><img src="/a%3Ab%25c%23d%25ab.png"/><a href="CH02.XHTML#top">Next</a></body></html>"#;
    let c2 = br#"<html><body><p id="top">Second</p></body></html>"#;

    let bytes = build_zip(&[
        ("mimetype", b"application/epub+zip"),
        ("META-INF/container.xml", container_weird),
        ("dir%25/book#1.opf", opf_weird),
        ("a:b%c#d%ab.png", TINY_PNG),
        ("dir%25/Images/cover.jpg", TINY_JPG),
        ("dir%25/Text/ch01.xhtml", c1),
        ("dir%25/Text/ch02.xhtml", c2),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    assert_eq!(doc.metadata().cover_path.as_deref(), Some("dir%25/Images/cover.jpg"));
    assert_eq!(doc.extract_cover().unwrap().unwrap().media_type, "image/jpeg");

    let ch = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    assert!(
        ch.html.contains("src=\"epub-asset://a%3Ab%25c%23d%25ab.png\""),
        "colon/percent/hash round-trip encoded: {}",
        ch.html
    );
    assert!(
        ch.html.contains("href=\"#epub-spine-1--prose-top\""),
        "case-mismatched spine href resolved: {}",
        ch.html
    );
    let parsed_path = parse_epub_asset_path("epub-asset://a%3Ab%25c%23d%25ab.png").unwrap();
    assert_eq!(parsed_path, "a:b%c#d%ab.png");
    assert_eq!(doc.read_image_resource(&parsed_path).unwrap().bytes, TINY_PNG);

    // Path traversal & href canonicalization bounds.
    let trav = build_zip(&[(
        "META-INF/container.xml",
        br#"<container><rootfiles><rootfile full-path="../../etc/passwd" media-type="application/oebps-package+xml"/></rootfiles></container>"#,
    )]);
    assert!(matches!(parse_epub_package(&trav), Err(EpubError::InvalidPath(_))));
    assert!(normalize_epub_archive_path("../../etc/passwd").is_none());
    assert!(normalize_epub_archive_path("%2e%2e/secret").is_none());
    assert!(normalize_epub_archive_path("OEBPS\\Images\\a.png").is_none());
    assert!(normalize_epub_archive_path("https://evil.example/a.png").is_none());
    assert!(parse_epub_asset_path("epub-asset://../../etc/passwd").is_none());
    assert_eq!(
        parse_epub_internal_href("#epub-spine-0"),
        Some(EpubLinkTarget::Spine { spine_index: 0, fragment: None })
    );
    assert_eq!(parse_epub_internal_href("#epub-spine-01"), None);
    assert_eq!(parse_epub_internal_href("#epub-spine-abc"), None);
    assert_eq!(parse_epub_internal_href("javascript:alert(1)"), None);
    assert!(matches!(
        doc.render_chapter(99, &EpubChapterRenderOptions::default()),
        Err(EpubError::InvalidSpineIndex { index: 99, count: 2 })
    ));
}

#[test]
fn opf_metadata_edge_cases_and_raster_image_spine_item() {
    let opf = br##"<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
    <dc:title>Main Work</dc:title>
    <dc:title>Untyped Subtitle</dc:title>
    <dc:creator id="c1">Ada Lovelace</dc:creator>
    <meta refines="#c1" property="role">aut</meta>
    <meta refines="#c1" property="role">ill</meta>
    <dc:contributor opf:role="bkp">calibre (7.0.0)</dc:contributor>
    <dc:contributor opf:role="edt">Charles Babbage</dc:contributor>
    <dc:identifier>1234567890</dc:identifier>
    <dc:identifier id="isbn1">URN:ISBN:978-0-14-312755-0</dc:identifier>
    <meta refines="#isbn1" property="identifier-type" scheme="onix:codelist5">15</meta>
    <dc:identifier>https://doi.org/10.1145/1234567.1234568</dc:identifier>
    <dc:identifier>arXiv:2401.12345</dc:identifier>
    <dc:date>0101-01-01T00:00:00+00:00</dc:date>
    <dc:date>2023-07-14</dc:date>
    <dc:description><p>First paragraph.</p><script>evil()</script><p>Second paragraph.</p></dc:description>
  </metadata>
  <manifest>
    <item id="p1" href="page1.png" media-type="image/png"/>
    <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="p1"/>
    <itemref idref="c1"/>
  </spine>
  <collection role="series">
    <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
      <dc:title>Should Be Ignored Collection Title</dc:title>
      <dc:creator>Wrong Collection Author</dc:creator>
    </metadata>
  </collection>
</package>"##;

    let bytes = build_zip(&[
        ("mimetype", b"application/epub+zip"),
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/page1.png", TINY_PNG),
        ("OEBPS/c1.xhtml", b"<html><body><p>Actual chapter text.</p></body></html>"),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let meta = doc.metadata();
    assert_eq!(meta.title.as_deref(), Some("Main Work"));
    assert_eq!(meta.subtitle.as_deref(), Some("Untyped Subtitle"));
    assert_eq!(meta.authors, vec!["Ada Lovelace"]);
    assert_eq!(meta.contributors, vec!["Charles Babbage"]);
    assert_eq!(meta.isbn.as_deref(), Some("9780143127550"));
    assert_eq!(meta.release_year, Some(2023));
    assert_eq!(meta.description.as_deref(), Some("First paragraph. Second paragraph."));

    let bridged = meta.to_document_metadata();
    assert_eq!(bridged.doi.as_deref(), Some("10.1145/1234567.1234568"));
    assert_eq!(bridged.arxiv_id.as_deref(), Some("2401.12345"));

    // Raster image spine item renders as `<figure><img .../></figure>` and has 0 text weight.
    let img_page = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    assert!(img_page.html.contains("<figure><img src=\"epub-asset://OEBPS/page1.png\""));
    let weights = doc.compute_spine_weights().unwrap();
    assert_eq!(weights[0], 0);
    assert!(weights[1] > 0);
    assert_eq!(doc.search_text("chapter", 5).unwrap().len(), 1);

    // Contributor with `role="bkp"` and no `<dc:creator>` must never be promoted to author.
    let opf_bkp_only = br#"<package version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf"><dc:title>No Author</dc:title><dc:contributor opf:role="bkp">calibre</dc:contributor><dc:contributor>Editor Only</dc:contributor></metadata><manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>"#;
    let bkp_bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf_bkp_only),
        ("OEBPS/c1.xhtml", b"<html><body><p>Text</p></body></html>"),
    ]);
    let bkp_meta = extract_epub_metadata(&bkp_bytes).unwrap();
    assert_eq!(bkp_meta.authors, Vec::<String>::new());
    assert_eq!(bkp_meta.contributors, vec!["Editor Only"]);
}

#[test]
fn toc_nav_nesting_landmarks_precedence_svg_title_and_nav_error_propagation() {
    let opf = br#"<package version="3.0">
      <metadata/>
      <manifest>
        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
        <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
        <item id="c2" href="c2.xhtml" media-type="application/xhtml+xml"/>
        <item id="c3" href="c3.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine><itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/></spine>
      <guide><reference type="text" href="c1.xhtml"/></guide>
    </package>"#;

    let nav =
        br#"<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
    <body>
      <nav epub:type="toc">
        <div>
          <ol>
            <li><span><a href="c1.xhtml">Wrapped Span Anchor</a></span></li>
            <li><span class="num">2.</span> <a href="c2.xhtml">Numbered Anchor</a></li>
            <li><p><a href="c3.xhtml">Paragraph Anchor</a></p></li>
          </ol>
        </div>
      </nav>
      <nav epub:type="landmarks">
        <ol><li><a epub:type="bodymatter" href="c2.xhtml">Body</a></li></ol>
      </nav>
    </body></html>"#;

    // `<svg><title>` must NOT be picked up as the chapter `<head><title>`.
    let c1 = br"<html><head><title>Real Head Title</title></head><body><svg><title>Wrong SVG Title</title></svg><p>Body.</p></body></html>";
    let c2 = br"<html><body><p>Chapter 2.</p></body></html>";
    let c3 = br"<html><body><p>Chapter 3.</p></body></html>";

    let bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/nav.xhtml", nav),
        ("OEBPS/c1.xhtml", c1),
        ("OEBPS/c2.xhtml", c2),
        ("OEBPS/c3.xhtml", c3),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let pkg = doc.package().unwrap();
    assert_eq!(pkg.toc.len(), 3);
    assert_eq!(pkg.toc[0].label, "Wrapped Span Anchor");
    assert_eq!(pkg.toc[0].spine_index, Some(0));
    assert_eq!(pkg.toc[1].label, "Numbered Anchor");
    assert_eq!(pkg.toc[1].spine_index, Some(1));
    assert_eq!(pkg.toc[2].label, "Paragraph Anchor");
    assert_eq!(pkg.toc[2].spine_index, Some(2));
    // EPUB 3 Nav landmarks must override deprecated `<guide>`.
    assert_eq!(pkg.landmarks.bodymatter_spine_index, Some(1));

    let ch1 = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    assert_eq!(ch1.title.as_deref(), Some("Real Head Title"));

    // Oversized `nav.xhtml` must propagate `EntryTooLarge` instead of falling back silently.
    let huge_nav = vec![b' '; MAX_EPUB_XML_ENTRY_BYTES + 128];
    let bad_nav_bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/nav.xhtml", &huge_nav),
        ("OEBPS/c1.xhtml", c1),
        ("OEBPS/c2.xhtml", c2),
        ("OEBPS/c3.xhtml", c3),
    ]);
    assert!(matches!(
        parse_epub_package(&bad_nav_bytes),
        Err(EpubError::EntryTooLarge { ref path, .. }) if path == "OEBPS/nav.xhtml"
    ));
}

#[test]
fn round2_security_regressions_ncx_linear_dual_cipher_ref_and_avif_ftyp() {
    // 1. Deeply nested unlabeled NCX `<navPoint>` tags must parse in O(N) linear time (not O(N^2)).
    let depth = 20_000usize;
    let mut ncx = String::with_capacity(depth * 22 + 128);
    ncx.push_str(r#"<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>"#);
    for _ in 0..depth {
        ncx.push_str("<navPoint>");
    }
    ncx.push_str(r#"<navLabel><text>Deep Leaf</text></navLabel><content src="c1.xhtml"/>"#);
    for _ in 0..depth {
        ncx.push_str("</navPoint>");
    }
    ncx.push_str("</navMap></ncx>");

    let opf = br#"<package version="2.0"><metadata/><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine toc="ncx"><itemref idref="c1"/></spine></package>"#;
    let ncx_bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/toc.ncx", ncx.as_bytes()),
        ("OEBPS/c1.xhtml", b"<html><body><p>ok</p></body></html>"),
    ]);
    let started = std::time::Instant::now();
    let pkg = parse_epub_package(&ncx_bytes).unwrap();
    assert!(
        started.elapsed() < std::time::Duration::from_secs(2),
        "deeply nested NCX took {:?}",
        started.elapsed()
    );
    assert_eq!(pkg.toc.len(), 1);
    assert_eq!(pkg.toc[0].label, "Deep Leaf");
    assert_eq!(pkg.toc[0].depth, 0);

    // 2. Multiple `<CipherReference>` or `<EncryptionMethod>` elements must be rejected as DRM.
    let dual_ref = br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/c1.xhtml"/><enc:CipherReference URI="OEBPS/Fonts/serif.woff2"/></enc:CipherData></enc:EncryptedData></encryption>"#;
    let dual_alg = br#"<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod/><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/><enc:CipherData><enc:CipherReference URI="OEBPS/Fonts/serif.woff2"/></enc:CipherData></enc:EncryptedData></encryption>"#;
    for enc in [dual_ref.as_slice(), dual_alg.as_slice()] {
        let z = build_zip(&[
            ("META-INF/container.xml", CONTAINER_OEBPS),
            ("META-INF/encryption.xml", enc),
            ("OEBPS/package.opf", opf),
            ("OEBPS/c1.xhtml", b"<html><body><p>ok</p></body></html>"),
        ]);
        assert_eq!(EpubDocument::from_bytes(&z).map(|_| ()), Err(EpubError::EncryptedDrm));
    }

    // 3. AVIF `ftyp` magic-byte checks reject invalid box sizes and `minor_version` spoofs.
    assert_eq!(sniff_raster_image_media_type(b"\x00\x00\x00\x00ftypavif\x00\x00\x00\x00"), None);
    assert_eq!(sniff_raster_image_media_type(b"\x00\x00\x00\x08ftypavif\x00\x00\x00\x00"), None);
    assert_eq!(sniff_raster_image_media_type(b"\x00\x00\x00\x10ftypisomavif"), None);
    assert_eq!(
        sniff_raster_image_media_type(b"\x00\x00\x00\x14ftypmif1\x00\x00\x00\x00avif"),
        Some("image/avif")
    );

    // 4. `is_valid_isbn_checksum` rejects non-digit check characters without integer underflow.
    assert!(!crate::document_meta::is_valid_isbn_checksum("123456789!"));
    assert!(!crate::document_meta::is_valid_isbn_checksum("123456789a"));
    assert!(crate::document_meta::is_valid_isbn_checksum("0306406152"));
    assert!(crate::document_meta::is_valid_isbn_checksum("9780143127550"));
}

#[test]
fn round2_sanitization_iframe_id_lite_video_eqno_and_inline_compose_links() {
    let opf = br#"<package version="3.0"><metadata/>
      <manifest>
        <item id="img" href="fig.png" media-type="image/png"/>
        <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
        <item id="c2" href="c2.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
    </package>"#;
    let c1 = br#"<html><body>
      <iframe id="sec1" src="https://evil.example/frame">Hidden frame</iframe>
      <h1 id="sec1">Real Heading</h1>
      <lite-youtube videoid="dQw4w9WgXcQ">Click to watch video</lite-youtube>
      <lite-vimeo videoid="12345">Watch on Vimeo</lite-vimeo>
      <figure class="video-embed"><img src="fig.png" alt="fig"/></figure>
      <figure class="paper-equation"><math display="block"><mi>x</mi></math><span class="paper-eqno">(1)</span></figure>
    </body></html>"#;
    let c2 = br##"<html><body><p>See <a href="#missing">dangling</a>.</p></body></html>"##;

    let bytes = build_zip(&[
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf),
        ("OEBPS/fig.png", TINY_PNG),
        ("OEBPS/c1.xhtml", c1),
        ("OEBPS/c2.xhtml", c2),
    ]);

    let mut doc = EpubDocument::from_bytes(&bytes).unwrap();
    let ch1 = doc.render_chapter(0, &EpubChapterRenderOptions::default()).unwrap();
    // `<iframe>` must be stripped before ID dedup so `<h1>` keeps `id="prose-sec1"`.
    assert!(ch1.html.contains(r#"<h1 id="prose-sec1">Real Heading</h1>"#), "html: {}", ch1.html);
    // `<lite-youtube>` / `<lite-vimeo>` fallback text must not leak into HTML or search.
    assert!(!ch1.html.contains("Click to watch video"), "html: {}", ch1.html);
    assert!(!ch1.html.contains("Watch on Vimeo"), "html: {}", ch1.html);
    assert_eq!(doc.search_text("Click to watch video", 5).unwrap(), Vec::new());
    // `figure.video-embed` spoof must be stripped from EPUB HTML and Compose AST.
    assert!(!ch1.html.contains("video-embed"), "html: {}", ch1.html);
    let blocks = doc.render_chapter_blocks(0).unwrap();
    assert!(
        !blocks
            .document
            .blocks
            .iter()
            .any(|b| matches!(b, ArticleBlock::ImageBlock { is_video_embed: true, .. }))
    );
    // `<span class="paper-eqno">` must survive EPUB hardening & sanitization.
    assert!(ch1.html.contains(r#"<span class="paper-eqno">(1)</span>"#), "html: {}", ch1.html);

    // Chapter with no IDs still unwraps dangling same-chapter `#missing` links in full AST.
    let ch2_blocks = doc.render_chapter_blocks(1).unwrap();
    assert!(ch2_blocks.document.blocks.iter().any(|b| matches!(
        b,
        ArticleBlock::Paragraph { html } if html.contains("dangling") && !html.contains("#prose-missing")
    )));

    // Ad-hoc `prepare_epub_inline_html_for_compose` preserves same-chapter `#prose-fn1` links.
    let prepared = prepare_epub_inline_html_for_compose(
        r##"See <mark>note</mark> <a href="#prose-fn1">1</a> and <a href="#epub-spine-1">ch2</a>"##,
        Some("#ffeeaa"),
    );
    assert!(prepared.contains("#prose-fn1"), "prepared: {prepared}");
    assert!(prepared.contains("#epub-spine-1"), "prepared: {prepared}");
    assert!(prepared.contains("background-color:#ffeeaa"), "prepared: {prepared}");
}

#[test]
fn round2_oebps12_metadata_wrappers_and_utf8_prefix_toc_truncation() {
    // 1. Legacy OEBPS 1.2 `<dc-metadata>` / `<x-metadata>` wrappers must parse cleanly.
    let opf_legacy = br#"<?xml version="1.0" encoding="UTF-8"?>
    <package xmlns="http://openebook.org/namespaces/oeb-package/1.0/" version="2.0">
      <metadata>
        <dc-metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
          <dc:Title>OEBPS Legacy Title</dc:Title>
          <dc:Creator>Mary Shelley</dc:Creator>
        </dc-metadata>
        <x-metadata>
          <meta name="cover" content="cov-img"/>
        </x-metadata>
      </metadata>
      <manifest>
        <item id="cov-img" href="cover.jpg" media-type="image/jpeg"/>
        <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
      </manifest>
      <spine><itemref idref="c1"/></spine>
    </package>"#;

    // 2. Fallback TOC prefix read (32 KiB) splitting a multi-byte UTF-8 char at byte 32,768
    // without an explicit charset declaration must NOT fall back to Windows-1252 mojibake.
    let mut c1 = "<html><body><h1>Café</h1><p>".as_bytes().to_vec();
    let pad_len = archive::MAX_EPUB_FALLBACK_TOC_HEAD_BYTES - c1.len() - 1;
    c1.resize(c1.len() + pad_len, b'a');
    // Put a 2-byte UTF-8 `é` (`0xC3 0xA9`) straddling byte 32,767..32,769.
    c1.extend_from_slice("é</p></body></html>".as_bytes());

    let bytes = build_zip(&[
        ("mimetype", b"application/epub+zip"),
        ("META-INF/container.xml", CONTAINER_OEBPS),
        ("OEBPS/package.opf", opf_legacy),
        ("OEBPS/cover.jpg", TINY_JPG),
        ("OEBPS/c1.xhtml", &c1),
    ]);

    let pkg = parse_epub_package(&bytes).unwrap();
    assert_eq!(pkg.metadata.title.as_deref(), Some("OEBPS Legacy Title"));
    assert_eq!(pkg.metadata.authors, vec!["Mary Shelley"]);
    assert_eq!(pkg.metadata.cover_path.as_deref(), Some("OEBPS/cover.jpg"));
    assert_eq!(pkg.toc.len(), 1);
    assert_eq!(pkg.toc[0].label, "Café");
}
