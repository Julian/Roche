use std::path::Path;

use super::FeedService;
use crate::{
    db::{Db, Feed},
    domain::OpmlOutline,
    feeds::OpmlDocument,
    import_antennapod::ImportAntennaPodError,
    service::AppError,
};

impl FeedService<'_> {
    pub async fn import_opml(&self, opml_str: String) -> Result<Vec<Feed>, AppError> {
        let outlines = tokio::task::spawn_blocking(move || OpmlDocument::parse(&opml_str))
            .await
            .map_err(|e| anyhow::anyhow!("OPML parse task failed: {e}"))?;
        let default_interval = self.service.config.feeds.default_poll_interval;
        Ok(self.service.db.feeds().import_outlines(outlines, default_interval).await?)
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
