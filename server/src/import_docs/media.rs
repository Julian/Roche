use std::path::Path;

use anyhow::{Context, Result, bail};
use tokio::io::AsyncReadExt as _;

use crate::{db::Db, domain::MediaType, media::MediaStore};

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) enum PdfMediaOutcome {
    Stored(String),
    Reused(String),
}

/// Reads a regular file safely into memory while strictly enforcing `max_bytes` against TOCTOU
/// growth or special-file substitution.
pub(super) async fn read_file_bounded(path: &Path, max_bytes: u64) -> Result<Vec<u8>> {
    let meta = tokio::fs::metadata(path)
        .await
        .with_context(|| format!("Failed inspecting file '{}'", path.display()))?;
    if !meta.is_file() {
        bail!("Path '{}' is not a regular file", path.display());
    }
    if meta.len() > max_bytes {
        bail!("File '{}' exceeds maximum allowed size of {max_bytes} bytes", path.display());
    }
    let file = tokio::fs::File::open(path)
        .await
        .with_context(|| format!("Failed opening file '{}'", path.display()))?;
    let mut reader = file.take(max_bytes.saturating_add(1));
    let mut buf = Vec::with_capacity(usize::try_from(meta.len().min(4 * 1024 * 1024)).unwrap_or(0));
    reader
        .read_to_end(&mut buf)
        .await
        .with_context(|| format!("Failed reading file '{}'", path.display()))?;
    if u64::try_from(buf.len()).unwrap_or(u64::MAX) > max_bytes {
        bail!(
            "File '{}' exceeded maximum allowed size of {max_bytes} bytes while reading",
            path.display()
        );
    }
    Ok(buf)
}

pub(super) async fn ensure_pdf_media_stored(
    db: &Db,
    media_store: &MediaStore,
    entry_id: &str,
    pdf_bytes: &[u8],
    max_pdf_bytes: u64,
) -> Result<PdfMediaOutcome> {
    let rel_path = format!("pdfs/{entry_id}.pdf");
    let safe_target = media_store.validate_path_async(Path::new(&rel_path)).await?;
    let existing_rows = db.media().list_for_item(entry_id).await?;
    let existing_row =
        existing_rows.iter().find(|m| m.media_type == MediaType::Pdf && m.path == rel_path);
    let expected_size = i64::try_from(pdf_bytes.len()).unwrap_or(i64::MAX);

    let mut had_existing_file = false;
    if let Ok(existing_meta) = tokio::fs::metadata(&safe_target).await
        && existing_meta.is_file()
    {
        had_existing_file = true;
        if i64::try_from(existing_meta.len()).ok() == Some(expected_size)
            && let Ok(existing_bytes) = read_file_bounded(&safe_target, max_pdf_bytes).await
            && existing_bytes.as_slice() == pdf_bytes
        {
            if existing_row.is_none_or(|row| row.file_size != Some(expected_size)) {
                db.media()
                    .create(entry_id, MediaType::Pdf, &rel_path, Some(expected_size), None)
                    .await?;
            }
            return Ok(PdfMediaOutcome::Reused(rel_path));
        }
    }

    let (stored_rel_path, _) =
        media_store.store_pdf_with_db(db, entry_id, pdf_bytes, had_existing_file).await?;
    Ok(PdfMediaOutcome::Stored(stored_rel_path))
}
