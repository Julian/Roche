use std::io::{Read, Seek};

use quick_xml::{Reader, events::Event};

use super::{
    CONTAINER_XML_PATH, EpubError,
    archive::{EpubArchive, normalize_epub_archive_path, normalize_zip_entry_name},
};
use crate::xml_util::{doctype_contains_external_entity, find_non_empty_attr};

const OPF_MEDIA_TYPE: &str = "application/oebps-package+xml";

/// Parses `META-INF/container.xml` and returns the normalized archive path to the primary OPF
/// package document.
///
/// Per OCF spec, `<rootfile full-path>` is a literal archive path (not URI-encoded); literal
/// lookup is attempted first with a percent-decoded fallback for non-conforming producers.
pub(super) fn parse_container_rootfile<R: Read + Seek>(
    archive: &EpubArchive<R>,
    xml: &str,
) -> Result<String, EpubError> {
    let mut reader = Reader::from_str(xml);
    let mut fallback_path: Option<String> = None;

    loop {
        match reader.read_event() {
            Ok(Event::DocType(dt)) => {
                if doctype_contains_external_entity(dt.as_ref()) {
                    return Err(EpubError::ExternalDtdBlocked);
                }
            }
            Ok(Event::Start(ref tag) | Event::Empty(ref tag)) => {
                if tag.local_name().as_ref().eq_ignore_ascii_case("rootfile")
                    && let Some(raw_path) = find_non_empty_attr(tag, "full-path")
                {
                    let resolved = resolve_container_rootfile_path(archive, &raw_path)?;
                    let media_type = find_non_empty_attr(tag, "media-type");
                    if media_type.as_deref().is_some_and(|mt| {
                        mt.split(';')
                            .next()
                            .unwrap_or("")
                            .trim()
                            .eq_ignore_ascii_case(OPF_MEDIA_TYPE)
                    }) {
                        return Ok(resolved);
                    }
                    if fallback_path.is_none() {
                        fallback_path = Some(resolved);
                    }
                }
            }
            Ok(Event::Eof) => break,
            Err(err) => {
                return Err(EpubError::MalformedXml {
                    path: CONTAINER_XML_PATH.to_owned(),
                    message: err.to_string(),
                });
            }
            _ => {}
        }
    }

    fallback_path.ok_or_else(|| EpubError::MalformedXml {
        path: CONTAINER_XML_PATH.to_owned(),
        message: "No valid <rootfile full-path> declared in container.xml".to_owned(),
    })
}

fn resolve_container_rootfile_path<R: Read + Seek>(
    archive: &EpubArchive<R>,
    raw_path: &str,
) -> Result<String, EpubError> {
    let literal = normalize_zip_entry_name(raw_path.trim());
    if let Some(ref lit) = literal
        && archive.contains_path(lit)
    {
        return Ok(lit.clone());
    }
    if let Some(decoded) = normalize_epub_archive_path(raw_path)
        && archive.contains_path(&decoded)
    {
        return Ok(decoded);
    }
    literal.ok_or_else(|| EpubError::InvalidPath(raw_path.to_owned()))
}
