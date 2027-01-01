mod feeds;
mod pass1b_cache;
mod tags;
#[cfg(test)]
mod tests;
mod work_merge;
mod work_reconcile;

use std::collections::{HashMap, HashSet};

use roche_core::{UtcDateTime, crdt::is_reserved_sync_ident_scheme};

use self::{feeds::partition_pass_1a_entries, work_merge::build_incoming_parent_feed_map};
use super::{
    super::{
        SyncRepo,
        models::{InsertedItemCandidate, PreparedSyncEntry, SyncCollectionEntryRecord},
    },
    MergeContext,
};
use crate::db::{
    ContentType, DbResult as Result, EntryIdentifier, EntryKind, InboxState, WriteTx, entries_core,
};

#[derive(Clone, sqlx::FromRow)]
struct ExistingEntryRow {
    kind: EntryKind,
    title: String,
    creators_json: String,
    url: Option<String>,
    published_at: Option<UtcDateTime>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    metadata_json: String,
    hlc: String,
    sync_seq: i64,
}

#[derive(Clone, sqlx::FromRow)]
struct ExistingContentRow {
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    content_html: Option<String>,
    content_type: ContentType,
}

#[derive(Debug, Clone, sqlx::FromRow)]
struct EntryStateRow {
    inbox_state: InboxState,
    read_at: Option<UtcDateTime>,
    progress: f64,
    interaction_updated_at: Option<UtcDateTime>,
    hlc: String,
}

const fn is_dedup_container_kind(kind: EntryKind) -> bool {
    matches!(
        kind,
        EntryKind::Publication
            | EntryKind::Podcast
            | EntryKind::Channel
            | EntryKind::Collection
            | EntryKind::Artist
    )
}

const fn has_content_payload(prep: &PreparedSyncEntry) -> bool {
    prep.record.content.is_some()
        || prep.clean_html.is_some()
        || prep.clean_audio_url.is_some()
        || prep.clean_video_url.is_some()
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SharedUrlPolicy {
    Normal,
    OmittedUrlIdentity,
    KnownSharedPodcastUrl,
}

struct Pass1bItem<'a> {
    prep: &'a PreparedSyncEntry,
    final_title: &'a str,
    entry_hlc: String,
    state_hlc_opt: Option<String>,
    resolved_feed_url: Option<String>,
    det_inbox_id: Option<String>,
    url_match_key: Option<String>,
    is_active_inbox: bool,
    shared_url_policy: SharedUrlPolicy,
    work_idents: Vec<EntryIdentifier>,
    feed_guid_remapped: bool,
}

struct WorkMergeTarget<'a> {
    target_kind: EntryKind,
    final_title: &'a str,
    entry_hlc: &'a str,
    peer_id: &'a str,
    now: UtcDateTime,
}

impl SyncRepo<'_> {
    pub(super) async fn merge_incoming_entries_in_tx(
        tx: &mut WriteTx<'_>,
        entries: &[PreparedSyncEntry],
        incoming_memberships: &[SyncCollectionEntryRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<Vec<InsertedItemCandidate>> {
        let mut pending_merges: Vec<(&PreparedSyncEntry, String)> = Vec::new();
        let needs_feed_map = entries.iter().any(|e| e.record.feed_source.is_some())
            || !incoming_memberships.is_empty()
            || (ctx.echo_skip.is_some() && !entries.is_empty());
        let mut feed_url_by_id: HashMap<String, String> = if needs_feed_map {
            sqlx::query_as::<_, (String, String)>(
                "SELECT collection_id, feed_url FROM feed_sources",
            )
            .fetch_all(tx.conn())
            .await?
            .into_iter()
            .collect()
        } else {
            HashMap::new()
        };

        // Pass 1a: Feeds (existing local collection_ids first, retrying deferred URL swaps,
        // then new/URL-matched feeds), Tags, and Manual Lists/Want Collections so parent IDs map cleanly
        let (spec_entries, existing_feeds, new_feeds) =
            partition_pass_1a_entries(entries, &feed_url_by_id, &mut pending_merges);
        Self::merge_pass_1a_feeds_in_tx(tx, existing_feeds, new_feeds, &mut feed_url_by_id, ctx)
            .await?;
        for (prep, cs) in spec_entries {
            Self::merge_collection_spec_entry_in_tx(tx.conn(), prep, cs, ctx).await?;
        }

        // Map entry_id -> candidate parent feed_id from incoming `collection_entries`
        let incoming_parent_feed =
            build_incoming_parent_feed_map(incoming_memberships, &feed_url_by_id);

        // Pass 1b: Regular Catalog Works & Inbox Items
        let inserted_candidates = Self::merge_pass_1b_entries_in_tx(
            tx,
            entries,
            &incoming_parent_feed,
            &feed_url_by_id,
            ctx,
        )
        .await?;

        // Pass 2: Merge redirects (`merged_into_id`)
        Self::apply_pending_merges_in_tx(tx, &pending_merges, ctx).await?;

        Ok(inserted_candidates)
    }
}

fn metadata_json_matches_incoming(
    persisted_json: &str,
    incoming: Option<&serde_json::Value>,
) -> bool {
    let Ok(persisted_val) = serde_json::from_str::<serde_json::Value>(persisted_json) else {
        return false;
    };
    incoming.map_or_else(
        || persisted_val.as_object().is_some_and(serde_json::Map::is_empty),
        |inc| inc.is_object() && persisted_val == *inc,
    )
}

fn normalize_new_entry_identifiers(
    kind: EntryKind,
    clean_url: Option<&str>,
    prep: &PreparedSyncEntry,
    idents: &[EntryIdentifier],
) -> Vec<EntryIdentifier> {
    let mut normalized_idents: Vec<EntryIdentifier> = Vec::with_capacity(idents.len() + 2);
    let mut seen_idents: HashSet<(String, String)> = HashSet::with_capacity(idents.len() + 2);
    let preserve_omitted_url = entries_core::should_preserve_omitted_url_identity(kind, idents);
    if let Some(u) = clean_url {
        if !preserve_omitted_url {
            let val = prep
                .canon_url
                .clone()
                .unwrap_or_else(|| crate::db::normalize_identifier_value(kind, "url", u));
            if !val.is_empty() && seen_idents.insert(("url".to_owned(), val.clone())) {
                normalized_idents.push(EntryIdentifier { scheme: "url".to_owned(), value: val });
            }
        }
        let derived_arxiv = prep.arxiv_id.clone().or_else(|| {
            if prep
                .parsed_url
                .as_ref()
                .is_some_and(|pu| !roche_core::media_urls::is_arxiv_host(pu.host_str()))
            {
                None
            } else {
                crate::util::media_urls::extract_arxiv_id(u)
            }
        });
        if let Some(arxiv_id) = derived_arxiv {
            let norm_arxiv = crate::db::normalize_identifier_value(kind, "arxiv", &arxiv_id);
            if !norm_arxiv.is_empty()
                && seen_idents.insert(("arxiv".to_owned(), norm_arxiv.clone()))
            {
                normalized_idents
                    .push(EntryIdentifier { scheme: "arxiv".to_owned(), value: norm_arxiv });
            }
        }
    }
    for ident in idents {
        let scheme = crate::db::normalize_identifier_scheme(&ident.scheme);
        if is_reserved_sync_ident_scheme(&scheme) {
            continue;
        }
        let val = crate::db::normalize_identifier_value(kind, &scheme, &ident.value);
        if !scheme.is_empty()
            && !val.is_empty()
            && seen_idents.insert((scheme.clone(), val.clone()))
        {
            normalized_idents.push(EntryIdentifier { scheme, value: val });
        }
    }
    normalized_idents
}
