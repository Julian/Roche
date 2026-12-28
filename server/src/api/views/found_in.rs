use std::collections::{HashMap, HashSet};

use roche_core::{
    found_in::FoundInSource, identity::canonicalize_url_match_key,
    math::strip_inline_math_delimiters,
};
use serde::{Deserialize, Serialize};

use super::links::sanitize_non_local_href;
use crate::{
    db::{FoundInTargetResolution, ResolvedFoundInTarget},
    service::RocheService,
};

/// Resolved `"Found in"` provenance link projected into Web reader, queue, and home payloads.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderFoundInLink {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub entry_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub target_entry_id: Option<String>,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub source_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub saved_at: Option<String>,
}

fn clean_opt_non_empty(raw: Option<&str>) -> Option<String> {
    raw.map(strip_inline_math_delimiters).map(|s| s.trim().to_owned()).filter(|s| !s.is_empty())
}

fn project_found_in_link(
    owner_entry_id: &str,
    excluded_ids: &HashSet<&str>,
    src: FoundInSource,
    live: Option<&ResolvedFoundInTarget>,
) -> Option<ReaderFoundInLink> {
    if src
        .entry_id
        .as_deref()
        .is_some_and(|eid| eid == owner_entry_id || excluded_ids.contains(eid))
        || live.is_some_and(|t| t.id == owner_entry_id || excluded_ids.contains(t.id.as_str()))
    {
        return None;
    }

    let snap_title = strip_inline_math_delimiters(&src.title).trim().to_owned();
    let title = live
        .and_then(|t| {
            let live_clean = strip_inline_math_delimiters(&t.title).trim().to_owned();
            if live_clean.is_empty() {
                return None;
            }
            if roche_core::document_meta::is_placeholder_entry_title(&live_clean, t.url.as_deref())
                && !snap_title.is_empty()
                && !roche_core::document_meta::is_placeholder_entry_title(
                    &snap_title,
                    src.url.as_deref(),
                )
            {
                return None;
            }
            Some(live_clean)
        })
        .unwrap_or(snap_title);

    if title.is_empty() {
        return None;
    }

    let url =
        src.url.as_deref().and_then(sanitize_non_local_href).map(str::to_owned).or_else(|| {
            live.and_then(|t| t.url.as_deref()).and_then(sanitize_non_local_href).map(str::to_owned)
        });

    let source_name = clean_opt_non_empty(src.source_name.as_deref())
        .or_else(|| clean_opt_non_empty(live.and_then(|t| t.feed_title.as_deref())));

    Some(ReaderFoundInLink {
        entry_id: src.entry_id,
        target_entry_id: live.map(|t| t.id.clone()),
        title,
        url,
        source_name,
        saved_at: src.saved_at,
    })
}

fn push_deduped_link(
    links: &mut Vec<ReaderFoundInLink>,
    index_by_target: &mut HashMap<String, usize>,
    link: ReaderFoundInLink,
) {
    if let Some(ref tid) = link.target_entry_id {
        if let Some(&existing_idx) = index_by_target.get(tid) {
            let existing = &mut links[existing_idx];
            if existing.url.is_none() && link.url.is_some() {
                existing.url = link.url;
            }
            if existing.source_name.is_none() && link.source_name.is_some() {
                existing.source_name = link.source_name;
            }
            if existing.saved_at.is_none() && link.saved_at.is_some() {
                existing.saved_at = link.saved_at;
            }
            return;
        }
        index_by_target.insert(tid.clone(), links.len());
    }
    links.push(link);
}

async fn resolve_found_in_links_batch_inner(
    service: &RocheService,
    by_owner: HashMap<String, Vec<FoundInSource>>,
    excluded_ids_by_owner: &HashMap<&str, HashSet<&str>>,
) -> HashMap<String, Vec<ReaderFoundInLink>> {
    if by_owner.is_empty() {
        return HashMap::new();
    }

    let mut raw_ids: Vec<String> = Vec::new();
    let mut seen_ids: HashSet<String> = HashSet::new();
    let mut url_keys: Vec<String> = Vec::new();
    let mut seen_keys: HashSet<String> = HashSet::new();

    for sources in by_owner.values() {
        for src in sources {
            if let Some(ref eid) = src.entry_id {
                let trimmed = eid.trim();
                if !trimmed.is_empty() && seen_ids.insert(trimmed.to_owned()) {
                    raw_ids.push(trimmed.to_owned());
                }
            } else if let Some(ref raw_url) = src.url
                && let Some(mk) = canonicalize_url_match_key(raw_url)
                && seen_keys.insert(mk.clone())
            {
                url_keys.push(mk);
            }
        }
    }

    let resolution = match service.db().items().resolve_found_in_targets(&raw_ids, &url_keys).await
    {
        Ok(res) => res,
        Err(err) => {
            tracing::warn!(error = %err, "Failed to resolve found_in target entries");
            FoundInTargetResolution::default()
        }
    };

    let empty_excluded: HashSet<&str> = HashSet::new();
    let mut out = HashMap::new();
    for (owner_id, sources) in by_owner {
        let excluded = excluded_ids_by_owner.get(owner_id.as_str()).unwrap_or(&empty_excluded);
        let mut links: Vec<ReaderFoundInLink> = Vec::with_capacity(sources.len());
        let mut index_by_target: HashMap<String, usize> = HashMap::new();
        for src in sources {
            let live = if let Some(ref eid) = src.entry_id {
                resolution.by_raw_id.get(eid.trim())
            } else {
                src.url
                    .as_deref()
                    .and_then(canonicalize_url_match_key)
                    .and_then(|mk| resolution.by_url_match_key.get(&mk))
            };
            if let Some(link) = project_found_in_link(&owner_id, excluded, src, live) {
                push_deduped_link(&mut links, &mut index_by_target, link);
            }
        }
        if !links.is_empty() {
            out.insert(owner_id, links);
        }
    }

    out
}

/// Batch-resolves raw `FoundInSource` provenance lists across multiple owner entries in a single
/// set of batched DB lookups (zero N+1 queries), deduplicating links that resolve to the same
/// live `target_entry_id` and excluding each owner's own simulcast/rebroadcast counterparts.
/// Owners with no resolved links are omitted.
pub(in crate::api) async fn resolve_found_in_links_batch(
    service: &RocheService,
    by_owner: HashMap<String, Vec<FoundInSource>>,
) -> HashMap<String, Vec<ReaderFoundInLink>> {
    if by_owner.is_empty() {
        return HashMap::new();
    }
    let owner_ids: Vec<String> = by_owner.keys().cloned().collect();
    let self_groups = match service.db().items().load_self_group_ids_for_entries(&owner_ids).await {
        Ok(map) => map,
        Err(err) => {
            tracing::warn!(error = %err, "Failed to load self-group IDs for found_in filtering");
            HashMap::new()
        }
    };
    let excluded_by_owner: HashMap<&str, HashSet<&str>> = self_groups
        .iter()
        .map(|(owner, ids)| (owner.as_str(), ids.iter().map(String::as_str).collect()))
        .collect();
    resolve_found_in_links_batch_inner(service, by_owner, &excluded_by_owner).await
}

/// Resolves `"Found in"` provenance links for a single owner entry, excluding any `excluded_ids`
/// (such as simulcast siblings or rebroadcast editions in the same reader group).
pub(in crate::api) async fn resolve_found_in_links_for_entry_excluding(
    service: &RocheService,
    owner_entry_id: &str,
    sources: &[FoundInSource],
    excluded_ids: &HashSet<&str>,
) -> Vec<ReaderFoundInLink> {
    if sources.is_empty() {
        return Vec::new();
    }
    let mut by_owner = HashMap::with_capacity(1);
    by_owner.insert(owner_entry_id.to_owned(), sources.to_vec());
    let mut excluded_map: HashMap<&str, HashSet<&str>> = HashMap::with_capacity(1);
    if !excluded_ids.is_empty() {
        excluded_map.insert(owner_entry_id, excluded_ids.clone());
    }
    resolve_found_in_links_batch_inner(service, by_owner, &excluded_map)
        .await
        .remove(owner_entry_id)
        .unwrap_or_default()
}

/// Resolves `"Found in"` provenance links for a single owner entry using the shared batch
/// resolver (including simulcast/rebroadcast self-group exclusion).
pub(in crate::api) async fn resolve_found_in_links_for_entry(
    service: &RocheService,
    owner_entry_id: &str,
    sources: &[FoundInSource],
) -> Vec<ReaderFoundInLink> {
    if sources.is_empty() {
        return Vec::new();
    }
    let mut by_owner = HashMap::with_capacity(1);
    by_owner.insert(owner_entry_id.to_owned(), sources.to_vec());
    resolve_found_in_links_batch(service, by_owner).await.remove(owner_entry_id).unwrap_or_default()
}
