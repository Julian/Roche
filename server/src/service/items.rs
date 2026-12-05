use std::collections::HashSet;

use serde::Serialize;
use url::Url;

use super::{
    ActiveRefreshGuard, AppError, RocheService,
    enrich::{HtmlEnrichPolicy, SavedItemBackgroundEnrichSpec, enrich_saved_item_in_background},
};
use crate::{
    content::classify_url,
    db::{ConsumptionLogView, Db, Item, ItemFilter, ItemPage, ManualItemInput, Media, Tag},
    domain::{ArchiveBatchScope, ContentType, ItemStatus, ProgressSource, ReadAtPatch},
    util::{
        media_urls::{extract_arxiv_id, youtube_thumbnail_url},
        url_guard::validate_public_url,
    },
};

#[derive(Debug, Clone, Serialize)]
pub struct ItemDetail {
    #[serde(flatten)]
    pub item: Item,
    pub tags: Vec<Tag>,
    pub media: Vec<Media>,
}

/// Outcome of atomically finishing a reader item (archived + `consumed` diary log).
#[derive(Debug, Clone)]
pub struct FinishedReaderItem {
    pub has_feed: bool,
    pub logged: ConsumptionLogView,
}

pub struct ItemService<'a> {
    pub(super) service: &'a RocheService,
}

impl<'a> ItemService<'a> {
    /// Starts a chainable query builder for filtering, searching, sorting, and paginating items.
    #[must_use]
    pub fn query(&self) -> ItemQuery<'a> {
        ItemQuery { db: &self.service.db, filter: ItemFilter::default() }
    }

    pub async fn get(&self, id: &str) -> Result<ItemDetail, AppError> {
        let item = self
            .service
            .db
            .items()
            .get(id)
            .await?
            .ok_or_else(|| AppError::not_found("Item not found"))?;
        let tags = self.service.db.tags().list_for_item(id).await?;
        let media = self.service.db.media().list_for_item(id).await?;
        Ok(ItemDetail { item, tags, media })
    }

    pub async fn existing_ids(&self, ids: &[String]) -> Result<HashSet<String>, AppError> {
        Ok(self.service.db.items().existing_ids(ids).await?)
    }

    pub async fn reader_openable_ids(&self, ids: &[String]) -> Result<HashSet<String>, AppError> {
        Ok(self.service.db.items().reader_openable_ids(ids).await?)
    }

    pub async fn count_unread(&self) -> Result<i64, AppError> {
        Ok(self.service.db.items().count_unread().await?)
    }

    pub async fn save(
        &self,
        url: &Url,
        title: Option<&str>,
        tags: &[String],
    ) -> Result<ItemDetail, AppError> {
        validate_public_url(url)
            .map_err(|e| AppError::ssrf_blocked(format!("Invalid item URL: {e}")))?;

        let arxiv_id = extract_arxiv_id(url.as_str());
        let content_type = if arxiv_id.is_some() { ContentType::Paper } else { classify_url(url) };
        let explicit_title = title.map(str::trim).filter(|t| !t.is_empty());
        let has_explicit_title = explicit_title.is_some_and(|t| {
            !roche_core::document_meta::is_placeholder_entry_title(t, Some(url.as_str()))
        });
        let initial_title = explicit_title.unwrap_or_else(|| url.as_str());
        let yt_thumb_fallback = youtube_thumbnail_url(url);
        let audio_url = (content_type == ContentType::Audio).then(|| url.as_str());

        let (item, _) = self
            .service
            .db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url,
                title: initial_title,
                summary: None,
                content_html: None,
                thumbnail_url: yt_thumb_fallback.as_deref(),
                audio_url,
                duration: None,
                content_type,
                tags,
            })
            .await?;

        let service_clone = self.service.clone();
        let item_id = item.id.clone();
        let item_url = url.clone();
        let refresh_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);

        self.service.spawn_background(async move {
            let _guard = refresh_guard;
            Self::enrich_and_ingest_saved_item(
                &service_clone,
                &item_id,
                &item_url,
                content_type,
                arxiv_id.as_deref(),
                has_explicit_title,
            )
            .await;
        });

        self.get(&item.id).await
    }

    async fn enrich_and_ingest_saved_item(
        service: &RocheService,
        item_id: &str,
        item_url: &Url,
        content_type: ContentType,
        arxiv_id: Option<&str>,
        has_explicit_title: bool,
    ) {
        let is_youtube_video = content_type == ContentType::Video
            && crate::util::media_urls::extract_youtube_video_id(item_url).is_some();
        let html_policy = if arxiv_id.is_some() {
            HtmlEnrichPolicy::Skip
        } else if content_type == ContentType::Article {
            HtmlEnrichPolicy::FullSnapshot
        } else if is_youtube_video {
            HtmlEnrichPolicy::VideoMetadata
        } else if !has_explicit_title
            && !matches!(content_type, ContentType::Pdf | ContentType::Audio)
        {
            HtmlEnrichPolicy::MetadataOnly
        } else {
            HtmlEnrichPolicy::Skip
        };

        enrich_saved_item_in_background(
            service,
            SavedItemBackgroundEnrichSpec {
                item_id,
                item_url,
                content_type,
                arxiv_id,
                html_policy,
                lookup_doi_via_enricher: true,
                run_media_ingest: true,
            },
        )
        .await;
    }

    pub async fn update_with_source(
        &self,
        id: &str,
        status: Option<ItemStatus>,
        is_favorite: Option<bool>,
        read_progress: Option<f64>,
        read_at: ReadAtPatch,
        progress_source: Option<ProgressSource>,
    ) -> Result<ItemDetail, AppError> {
        if let Some(p) = read_progress
            && (!p.is_finite() || !(0.0..=1.0).contains(&p))
        {
            return Err(AppError::bad_request("read_progress must be between 0.0 and 1.0"));
        }
        if !self
            .service
            .db
            .items()
            .update_with_source(id, status, is_favorite, read_progress, read_at, progress_source)
            .await?
        {
            return Err(AppError::not_found("Item not found"));
        }
        self.get(id).await
    }

    /// Atomically archives/completes a reader item (`read_progress = 1.0`, `read_at = now`)
    /// and logs a `'consumed'` diary entry in a single transaction.
    pub async fn finish_reader_item(
        &self,
        id: &str,
        notes: Option<&str>,
    ) -> Result<FinishedReaderItem, AppError> {
        let Some((has_feed, logged)) =
            self.service.db.items().finish_reader_item(id, notes).await?
        else {
            return Err(AppError::not_found("Item not found"));
        };
        Ok(FinishedReaderItem { has_feed, logged })
    }

    /// Atomically unfinishes a reader item with explicit control over whether non-feed items are
    /// re-added to `Want to Read` (`requeue_non_feed = false` preserves Queue state for promoted
    /// board stories).
    pub async fn unfinish_reader_item_with_options(
        &self,
        id: &str,
        requeue_non_feed: bool,
    ) -> Result<(), AppError> {
        if !self.service.db.items().unfinish_reader_item_with_options(id, requeue_non_feed).await? {
            return Err(AppError::not_found("Item not found"));
        }
        Ok(())
    }

    /// Strictly dismisses an item without logging `'consumed'` (deleting any existing `'consumed'`
    /// logs if the item was previously Finished).
    pub async fn dismiss(&self, id: &str) -> Result<ItemDetail, AppError> {
        if !self.service.db.items().dismiss(id).await? {
            return Err(AppError::not_found("Item not found"));
        }
        self.get(id).await
    }

    pub async fn archive(&self, id: &str) -> Result<ItemDetail, AppError> {
        self.dismiss(id).await
    }

    pub async fn archive_batch(
        &self,
        item_ids: &[String],
        feed_id: Option<&str>,
        all_unread: bool,
    ) -> Result<u64, AppError> {
        let Some(scope) = ArchiveBatchScope::from_request(item_ids, feed_id, all_unread) else {
            return Err(AppError::bad_request(
                "Specify non-empty item_ids, feed_id, or all_unread: true",
            ));
        };
        if let Some(fid) = scope.feed_id() {
            let _ = self.service.feeds().get(fid).await?;
        }
        Ok(self.service.db.items().archive_batch(&scope).await?)
    }

    pub async fn unarchive(&self, id: &str) -> Result<ItemDetail, AppError> {
        if !self.service.db.items().unarchive(id).await? {
            return Err(AppError::not_found("Item not found"));
        }
        self.get(id).await
    }

    pub async fn delete(&self, id: &str) -> Result<(), AppError> {
        let item_repo = self.service.db.items();
        let media_list = self.service.db.media().list_for_item(id).await?;
        let outcome = item_repo.delete_returning_outcome(id).await?;
        if !outcome.deleted {
            return Err(AppError::not_found("Item not found"));
        }

        if outcome.readable_content_removed {
            self.service.media().remove_media_files_and_rows(media_list).await?;
        }
        Ok(())
    }

    pub async fn add_tag(
        &self,
        item_id: &str,
        tag_id: Option<&str>,
        name: Option<&str>,
    ) -> Result<ItemDetail, AppError> {
        if self.service.db.items().get(item_id).await?.is_none() {
            return Err(AppError::not_found("Item not found"));
        }

        if let Some(tid) = tag_id {
            let tag = self.service.tags().get(tid).await?;
            self.service.db.tags().add_to_item(item_id, &tag.id).await?;
        } else if let Some(name) = name {
            let trimmed = name.trim();
            if trimmed.is_empty() {
                return Err(AppError::bad_request("Tag name cannot be empty"));
            }
            self.service.db.tags().add_named_to_item(item_id, trimmed).await?;
        } else {
            return Err(AppError::bad_request("Either tag_id or name must be provided"));
        }

        self.get(item_id).await
    }

    pub async fn remove_tag(&self, item_id: &str, tag_id: &str) -> Result<(), AppError> {
        if self.service.db.items().get(item_id).await?.is_none() {
            return Err(AppError::not_found("Item not found"));
        }
        let _ = self.service.db.tags().remove_from_item(item_id, tag_id).await?;
        Ok(())
    }

    pub async fn list_media(&self, item_id: &str) -> Result<Vec<Media>, AppError> {
        if self.service.db.items().get(item_id).await?.is_none() {
            return Err(AppError::not_found("Item not found"));
        }
        Ok(self.service.db.media().list_for_item(item_id).await?)
    }
}

/// Fluent, chainable query builder for items (`service.items().query().with_filter(...).feed_id(...).list_page()`).
pub struct ItemQuery<'a> {
    db: &'a Db,
    filter: ItemFilter,
}

impl ItemQuery<'_> {
    #[must_use]
    pub fn with_filter(mut self, filter: ItemFilter) -> Self {
        self.filter = filter;
        self
    }

    #[must_use]
    pub fn feed_id(mut self, feed_id: impl Into<String>) -> Self {
        self.filter.feed_id = Some(feed_id.into());
        self
    }

    pub async fn list_page(self) -> Result<ItemPage, AppError> {
        Ok(self.db.items().list_filtered_page(&self.filter).await?)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::collections::HashMap;

    use super::*;
    use crate::{config::Config, ingest::FeedFetcher};

    struct DummyItemFetcher;

    impl FeedFetcher for DummyItemFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Ok(String::new()))
        }
    }

    struct MapItemFetcher(HashMap<String, String>);

    impl FeedFetcher for MapItemFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let res = self
                .0
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
            std::future::ready(res)
        }
    }

    #[tokio::test]
    async fn test_item_service_existing_ids() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), DummyItemFetcher, Config::default());
        let url = Url::parse("https://example.com/service-existing-id").unwrap();
        let (saved, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &url,
                title: "Service Existing Item",
                summary: None,
                content_html: Some("<p>body</p>"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
            })
            .await
            .unwrap();

        let existing = service
            .items()
            .existing_ids(&[saved.id.clone(), "missing-item-id".to_owned()])
            .await
            .unwrap();
        assert_eq!(existing.len(), 1);
        assert!(existing.contains(&saved.id));
    }

    #[tokio::test]
    async fn test_finish_reader_item_atomically_archives_and_logs_consumption() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), DummyItemFetcher, Config::default());
        let url = Url::parse("https://example.com/finish-atomically").unwrap();
        let (saved, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &url,
                title: "Finish Atomically",
                summary: None,
                content_html: Some("<p>body</p>"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
            })
            .await
            .unwrap();

        let outcome =
            service.items().finish_reader_item(&saved.id, Some("Great read")).await.unwrap();
        assert!(!outcome.has_feed);
        assert_eq!(outcome.logged.entry.id, saved.id);
        assert_eq!(outcome.logged.notes.as_deref(), Some("Great read"));

        let updated = service.items().get(&saved.id).await.unwrap();
        assert_eq!(updated.item.status, ItemStatus::Archived);
        assert!((updated.item.read_progress - 1.0).abs() < f64::EPSILON);

        let missing_err = service.items().finish_reader_item("no-such-id", None).await.unwrap_err();
        assert!(matches!(missing_err, AppError::NotFound(_)));
    }

    #[tokio::test]
    async fn test_log_entry_and_resolve_rank_target_handles_reader_and_catalog_entries() {
        use crate::{
            db::UpsertEntryInput,
            domain::{ConsumptionStatus, EntryKind},
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), DummyItemFetcher, Config::default());

        // Seed two reader articles so finishing the second becomes eligible for ranking.
        let mut art_ids = Vec::new();
        for (idx, title) in ["Reader One", "Reader Two"].into_iter().enumerate() {
            let url = Url::parse(&format!("https://example.com/read-{idx}")).unwrap();
            let (saved, _) = db
                .items()
                .save_manual_input_with_tags(&ManualItemInput {
                    url: &url,
                    title,
                    summary: None,
                    content_html: Some("<p>body</p>"),
                    thumbnail_url: None,
                    audio_url: None,
                    duration: None,
                    content_type: ContentType::Article,
                    tags: &[],
                })
                .await
                .unwrap();
            art_ids.push(saved.id);
        }

        // Reader-item branch: Consumed with rank_after=false finishes & archives without rank slug.
        let (log1, slug1) = service
            .log_entry_and_resolve_rank_target(
                &art_ids[0],
                ConsumptionStatus::Consumed,
                Some("first"),
                false,
            )
            .await
            .unwrap();
        assert_eq!(log1.entry.id, art_ids[0]);
        assert_eq!(slug1, None);
        assert_eq!(
            service.items().get(&art_ids[0]).await.unwrap().item.status,
            ItemStatus::Archived
        );

        // Reader-item branch: Consumed with rank_after=true finishes & returns `articles`.
        let (log2, slug2) = service
            .log_entry_and_resolve_rank_target(&art_ids[1], ConsumptionStatus::Consumed, None, true)
            .await
            .unwrap();
        assert_eq!(log2.entry.id, art_ids[1]);
        assert_eq!(slug2.as_deref(), Some("articles"));
        assert_eq!(
            service.items().get(&art_ids[1]).await.unwrap().item.status,
            ItemStatus::Archived
        );

        // Catalog-only branch (no reader item): Started never triggers rank_slug; Consumed with
        // >= 2 movies resolves `movies` only when `rank_after=true`.
        let m1 = service
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Stalker".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let m2 = service
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: "Solaris".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let (_, started_slug) = service
            .log_entry_and_resolve_rank_target(&m1.id, ConsumptionStatus::Started, None, true)
            .await
            .unwrap();
        assert_eq!(started_slug, None);

        let (_, m1_no_rank) = service
            .log_entry_and_resolve_rank_target(&m1.id, ConsumptionStatus::Consumed, None, false)
            .await
            .unwrap();
        assert_eq!(m1_no_rank, None);

        let (_, m2_rank) = service
            .log_entry_and_resolve_rank_target(
                &m2.id,
                ConsumptionStatus::Consumed,
                Some("wow"),
                true,
            )
            .await
            .unwrap();
        assert_eq!(m2_rank.as_deref(), Some("movies"));
    }

    #[tokio::test]
    async fn test_arxiv_save_enrichment_preserves_separate_authors_in_creators_json() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let paper_url = Url::parse("https://arxiv.org/abs/2402.54321").unwrap();
        let api_url = "https://export.arxiv.org/api/query?id_list=2402.54321";
        let arxiv_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>ArXiv Query</title>
          <entry>
            <id>http://arxiv.org/abs/2402.54321v1</id>
            <title>Multi Author Paper</title>
            <summary>Abstract text.</summary>
            <author><name>Alice Smith</name></author>
            <author><name>Bob Jones</name></author>
            <link rel="alternate" type="text/html" href="https://arxiv.org/abs/2402.54321"/>
          </entry>
        </feed>"#;

        let fetcher = MapItemFetcher(HashMap::from([(api_url.to_owned(), arxiv_xml.to_owned())]));
        let service = RocheService::new(db.clone(), fetcher, Config::default());
        let (saved, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &paper_url,
                title: paper_url.as_str(),
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Paper,
                tags: &[],
            })
            .await
            .unwrap();

        ItemService::enrich_and_ingest_saved_item(
            &service,
            &saved.id,
            &paper_url,
            ContentType::Paper,
            Some("2402.54321"),
            false,
        )
        .await;

        let creators_json: String =
            sqlx::query_scalar("SELECT creators_json FROM entries WHERE id = ?")
                .bind(&saved.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(creators_json, r#"["Alice Smith","Bob Jones"]"#);

        let item = db.items().get(&saved.id).await.unwrap().unwrap();
        assert_eq!(item.title, "Multi Author Paper");
        assert_eq!(item.author.as_deref(), Some("Alice Smith, Bob Jones"));
    }

    #[tokio::test]
    async fn test_content_startup_maintenance_normalizes_html_summaries_and_skips_rerun() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let url1 = Url::parse("https://example.com/legacy-post").unwrap();
        let item1 = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Legacy Post",
                url: &url1,
                author: None,
                published_at: None,
                summary: Some(
                    "<figure><img src=\"https://example.com/a.png\"></figure><p>Clean &amp; fast summary</p>",
                ),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let url2 = Url::parse("https://example.com/angle-post").unwrap();
        let item2 = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Angle Post",
                url: &url2,
                author: None,
                published_at: None,
                summary: Some("<p>Use &lt;div&gt; or x &lt; y &gt; z</p>"),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        crate::service::run_content_startup_maintenance(&db).await;

        let refreshed1 = db.items().get(&item1.id).await.unwrap().unwrap();
        assert_eq!(refreshed1.summary.as_deref(), Some("Clean & fast summary"));
        assert!(refreshed1.content_html.as_deref().unwrap().contains("<figure>"));
        assert_eq!(refreshed1.thumbnail_url.as_deref(), Some("https://example.com/a.png"));

        let refreshed2 = db.items().get(&item2.id).await.unwrap().unwrap();
        assert_eq!(refreshed2.summary.as_deref(), Some("Use <div> or x < y > z"));

        // Inject raw HTML after maintenance completion; re-running skips completed tasks
        let url3 = Url::parse("https://example.com/after-maint").unwrap();
        let item3 = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "After Maint",
                url: &url3,
                author: None,
                published_at: None,
                summary: Some("<p>Should NOT be rescanned</p>"),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        crate::service::run_content_startup_maintenance(&db).await;
        let untouched = db.items().get(&item3.id).await.unwrap().unwrap();
        assert_eq!(untouched.summary.as_deref(), Some("<p>Should NOT be rescanned</p>"));
    }

    #[tokio::test]
    async fn test_save_single_youtube_video_enriches_lightweight_metadata_and_queues_to_want_videos()
     {
        struct YouTubeWatchFetcher(String);
        impl FeedFetcher for YouTubeWatchFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Ok(String::new()))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let res = if url.as_str() == "https://www.youtube.com/watch?v=dQw4w9WgXcQ" {
                    Some(self.0.clone())
                } else {
                    None
                };
                std::future::ready(Ok(res))
            }
        }

        let watch_html = r#"<!doctype html><html><head>
            <title>Saved Talk - YouTube</title>
            <meta itemprop="duration" content="PT12M05S">
            <meta property="og:image" content="https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg">
            <script>var ytInitialPlayerResponse = {"videoDetails":{
                "title":"Saved Talk",
                "author":"Conference Channel",
                "shortDescription":"Slides at https://example.org/slides\n\nThanks for watching!"
            }};</script>
        </head><body></body></html>"#
            .to_owned();

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service =
            RocheService::new(db.clone(), YouTubeWatchFetcher(watch_html), Config::default());
        let saved_url = Url::parse("https://youtu.be/dQw4w9WgXcQ").unwrap();

        let detail = service.items().save(&saved_url, None, &[]).await.unwrap();
        assert!(service.shutdown_background_tasks(std::time::Duration::from_secs(5)).await);

        let reloaded = service.items().get(&detail.item.id).await.unwrap();
        assert_eq!(reloaded.item.title, "Saved Talk");
        assert_eq!(reloaded.item.author.as_deref(), Some("Conference Channel"));
        assert_eq!(reloaded.item.duration, Some(725));
        assert_eq!(
            reloaded.item.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
        );
        assert!(
            reloaded
                .item
                .content_html
                .as_deref()
                .unwrap_or("")
                .contains("<a href=\"https://example.org/slides\"")
        );
        assert!(
            reloaded.media.is_empty(),
            "must not auto-download MP4 when auto_download_videos=false"
        );
        assert!(reloaded.item.in_want_to_read);
        assert_eq!(reloaded.item.status, ItemStatus::Unread);

        let want_videos = db.catalog().get_collection_summary("want:videos").await.unwrap();
        assert_eq!(want_videos.member_count, 1);
    }
}
