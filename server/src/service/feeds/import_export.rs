use std::{collections::HashSet, path::Path};

use super::FeedService;
use crate::{
    db::{Db, Feed},
    domain::OpmlOutline,
    feeds::OpmlDocument,
    import_antennapod::ImportAntennaPodError,
    service::AppError,
};

#[derive(Debug, Clone)]
pub struct OpmlImportOutcome {
    pub feeds: Vec<Feed>,
    pub auto_detect_podcast_feed_ids: HashSet<String>,
}

impl FeedService<'_> {
    #[cfg(test)]
    pub async fn import_opml(&self, opml_str: String) -> Result<Vec<Feed>, AppError> {
        self.import_opml_detailed(opml_str).await.map(|o| o.feeds)
    }

    pub async fn import_opml_detailed(
        &self,
        opml_str: String,
    ) -> Result<OpmlImportOutcome, AppError> {
        let outlines =
            tokio::task::spawn_blocking(move || -> Result<Vec<OpmlOutline>, AppError> {
                OpmlDocument::parse_strict(&opml_str).map_err(AppError::bad_request)
            })
            .await
            .map_err(|e| anyhow::anyhow!("OPML parse task failed: {e}"))??;
        let default_interval = self.service.config.feeds.default_poll_interval;
        let (feeds, auto_detect_podcast_feed_ids) = self
            .service
            .db
            .feeds()
            .import_outlines_with_auto_detect(outlines, default_interval)
            .await?;
        Ok(OpmlImportOutcome { feeds, auto_detect_podcast_feed_ids })
    }

    pub async fn import_antennapod_db(
        &self,
        path: &Path,
        dry_run: bool,
    ) -> Result<roche_core::feeds::AntennaPodImportReport, AppError> {
        crate::import_antennapod::import_antennapod_db(&self.service.db, path, dry_run)
            .await
            .map_err(|err| match err {
                ImportAntennaPodError::InvalidBackup(msg) => AppError::bad_request(msg),
                ImportAntennaPodError::Database(e) => AppError::Database(e),
                ImportAntennaPodError::Catalog(e) => AppError::from(e),
                ImportAntennaPodError::Join(msg) => AppError::Internal(anyhow::anyhow!(msg)),
            })
    }

    pub async fn export_opml_from_db(db: &Db) -> Result<String, AppError> {
        let feeds = db.feeds().list().await?;
        let outlines: Vec<OpmlOutline> = feeds
            .into_iter()
            .map(|f| OpmlOutline {
                feed_type: f.feed_type,
                xml_url: f.url,
                html_url: f.site_url,
                title: f.title,
                show_in_inbox: f.show_in_inbox,
                explicit_feed_type: true,
            })
            .collect();
        Ok(OpmlDocument::to_xml(&outlines))
    }

    pub async fn export_opml(&self) -> Result<String, AppError> {
        Self::export_opml_from_db(&self.service.db).await
    }
}
