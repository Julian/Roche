mod reader;
#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests;

use std::{
    collections::{HashMap, HashSet},
    path::Path,
};

use roche_core::{
    feeds::{
        AntennaPodImportReport, MappedAntennaPodEpisodeOutcome, MappedAntennaPodFeed,
        MappedAntennaPodFeedOutcome, antennapod_fallback_episode_guid, map_antennapod_episode,
        map_antennapod_feed,
    },
    identity::canonicalize_sync_url,
    url_guard::parse_public_url,
};
use thiserror::Error;

use crate::{
    db::{Db, PreparedAntennaPodEpisode, PreparedAntennaPodImport, apply_antennapod_import},
    util::clock::now_utc,
};

#[derive(Debug, Error)]
pub enum ImportAntennaPodError {
    #[error("{0}")]
    InvalidBackup(String),
    #[error("Database error during AntennaPod import: {0}")]
    Database(#[from] sqlx::Error),
    #[error("Catalog error during AntennaPod import: {0}")]
    Catalog(#[from] crate::db::DbError),
    #[error("AntennaPod preparation task failed: {0}")]
    Join(String),
}

#[expect(clippy::too_many_lines)]
fn prepare_backup_sync(backup: reader::ParsedAntennaPodBackup) -> PreparedAntennaPodImport {
    let mut warnings = backup.warnings;
    let mut feeds = Vec::new();
    let mut feeds_by_id: HashMap<i64, MappedAntennaPodFeed> = HashMap::new();
    let mut feed_home_urls: HashMap<i64, HashSet<String>> = HashMap::new();
    let mut feeds_skipped = 0usize;

    for row in backup.feeds {
        match map_antennapod_feed(&row.raw) {
            MappedAntennaPodFeedOutcome::Import(boxed) => {
                let mapped = *boxed;
                let mut homes = HashSet::new();
                homes.insert(canonicalize_sync_url(&mapped.feed_url));
                if let Some(ref su) = mapped.site_url {
                    homes.insert(canonicalize_sync_url(su));
                }
                feed_home_urls.insert(row.id, homes);
                feeds_by_id.insert(row.id, mapped.clone());
                feeds.push((row.id, mapped));
            }
            MappedAntennaPodFeedOutcome::Skip { reason } => {
                feeds_skipped += 1;
                warnings.push(reason);
            }
        }
    }

    // Count canonicalized <link> occurrences across all non-skipped-feed items so shared
    // homepage links (same-feed or cross-feed) never collapse distinct episodes.
    let mut link_counts: HashMap<String, usize> = HashMap::new();
    for item_row in &backup.items {
        if !feeds_by_id.contains_key(&item_row.feed_id) {
            continue;
        }
        if let Some(raw_link) =
            item_row.raw.link.as_deref().map(str::trim).filter(|s| !s.is_empty())
            && let Ok(parsed) = parse_public_url(raw_link)
        {
            *link_counts.entry(canonicalize_sync_url(parsed.as_str())).or_insert(0) += 1;
        }
    }

    let mut raw_episodes = Vec::new();
    let mut episodes_skipped = 0usize;
    for mut item_row in backup.items {
        let Some(parent_feed) = feeds_by_id.get(&item_row.feed_id) else {
            // Episode belongs to a skipped feed (password/local/unsubscribed preview)
            episodes_skipped += 1;
            continue;
        };
        if let Some(raw_link) =
            item_row.raw.link.as_deref().map(str::trim).filter(|s| !s.is_empty())
            && let Ok(parsed) = parse_public_url(raw_link)
        {
            let canon_link = canonicalize_sync_url(parsed.as_str());
            let repeats = link_counts.get(&canon_link).copied().unwrap_or(0) > 1;
            let matches_home =
                feed_home_urls.get(&item_row.feed_id).is_some_and(|h| h.contains(&canon_link));
            if repeats || matches_home {
                item_row.raw.is_shared_link = true;
            }
        }
        item_row.raw.fallback_author.clone_from(&parent_feed.author);
        item_row.raw.fallback_thumbnail_url.clone_from(&parent_feed.thumbnail_url);
        match map_antennapod_episode(&item_row.raw) {
            MappedAntennaPodEpisodeOutcome::Import(boxed) => {
                raw_episodes.push((item_row.id, item_row.feed_id, *boxed));
            }
            MappedAntennaPodEpisodeOutcome::Skip { reason } => {
                episodes_skipped += 1;
                warnings.push(reason);
            }
        }
    }

    // Mark any episode whose final canonicalized URL or media URL repeats across >1 mapped episode.
    let mut mapped_url_counts: HashMap<String, usize> = HashMap::new();
    let mut media_url_counts: HashMap<String, usize> = HashMap::new();
    for (_, _, mapped) in &raw_episodes {
        *mapped_url_counts.entry(canonicalize_sync_url(&mapped.url)).or_insert(0) += 1;
        if let Some(media_url) = mapped.audio_url.as_deref().or(mapped.video_url.as_deref()) {
            *media_url_counts.entry(canonicalize_sync_url(media_url)).or_insert(0) += 1;
        }
    }

    // Compute deterministic fallback GUIDs for GUID-less episodes (occurrence scoped per ap_feed_id).
    let mut fallback_occurrences: HashMap<(i64, String, String, Option<i64>), usize> =
        HashMap::new();
    let mut episodes = Vec::with_capacity(raw_episodes.len());
    for (ap_item_id, ap_feed_id, mut mapped) in raw_episodes {
        let canon_url = canonicalize_sync_url(&mapped.url);
        if mapped_url_counts.get(&canon_url).copied().unwrap_or(0) > 1 {
            mapped.has_shared_url = true;
        }
        let has_shared_media_url =
            mapped.audio_url.as_deref().or(mapped.video_url.as_deref()).is_some_and(|u| {
                media_url_counts.get(&canonicalize_sync_url(u)).copied().unwrap_or(0) > 1
            });
        let fallback_guid = if mapped.guid.is_none() {
            let key =
                (ap_feed_id, canon_url, mapped.title.trim().to_owned(), mapped.published_at_ms);
            let occ_entry = fallback_occurrences.entry(key).or_insert(0);
            let occ = *occ_entry;
            *occ_entry = occ.saturating_add(1);
            Some(antennapod_fallback_episode_guid(
                &mapped.url,
                &mapped.title,
                mapped.published_at_ms,
                occ,
            ))
        } else {
            None
        };
        episodes.push(PreparedAntennaPodEpisode {
            ap_item_id,
            ap_feed_id,
            mapped,
            fallback_guid,
            has_shared_media_url,
        });
    }

    PreparedAntennaPodImport {
        feeds,
        episodes,
        favorite_item_ids: backup.favorite_item_ids,
        queue_item_ids: backup.queue_item_ids,
        feeds_skipped,
        episodes_skipped,
        warnings,
    }
}

/// Imports an `AntennaPod` SQLite `.db` backup into Roche.
///
/// When `dry_run` is `true`, executes the exact import SQL path inside a write transaction and
/// rolls it back cleanly without committing or advancing `sync_clock`, guaranteeing exact
/// preview/commit parity with zero persisted writes.
pub async fn import_antennapod_db(
    db: &Db,
    path: &Path,
    dry_run: bool,
) -> Result<AntennaPodImportReport, ImportAntennaPodError> {
    let now = now_utc();
    let backup = reader::read_antennapod_backup(path, now.timestamp_millis()).await?;
    let prepared = tokio::task::spawn_blocking(move || prepare_backup_sync(backup))
        .await
        .map_err(|e| ImportAntennaPodError::Join(e.to_string()))?;

    Ok(apply_antennapod_import(db, &prepared, now, dry_run).await?)
}
