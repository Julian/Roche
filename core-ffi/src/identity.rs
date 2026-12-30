// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::{
    discography::{
        CleanedReleaseTitle, canonical_release_type, classify_and_clean_release_title,
        normalize_album_match_key, release_type_sort_rank,
    },
    document_meta::{normalize_doi, normalize_isbn},
    domain::{CollectionRole, EntryIdentifier, EntryKind, derive_manual_collection_slug_and_id},
    identity::{
        LEGACY_WANT_SLUGS, board_natural_key, canonical_ordering_json,
        canonicalize_legacy_want_collection_id, collection_entry_natural_key,
        deterministic_auto_consumption_log_id, deterministic_board_id, deterministic_comparison_id,
        deterministic_consumption_log_id, deterministic_feed_id, deterministic_item_id,
        deterministic_system_collection_id, deterministic_tag_id, deterministic_title_entry_id,
        feed_guid_identifier_value, feed_natural_key, is_legacy_want_collection_id,
        item_natural_key, legacy_want_slug_for_collection_id, tag_natural_key,
    },
    identity_norm::{
        choose_deterministic_entry_id_raw, normalize_identifier_scheme, normalize_identifier_value,
        strip_album_edition_suffix,
    },
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiDerivedCollectionId {
    pub slug: String,
    pub collection_id: String,
}

// --- Deterministic Entity IDs and Natural Keys ---

#[uniffi::export]
#[must_use]
pub fn entity_feed_natural_key(url: String) -> String {
    feed_natural_key(&url)
}

#[uniffi::export]
#[must_use]
pub fn entity_item_natural_key(feed_url: Option<String>, item_url: String) -> String {
    item_natural_key(feed_url.as_deref(), &item_url)
}

#[uniffi::export]
#[must_use]
pub fn entity_tag_natural_key(name: String) -> String {
    tag_natural_key(&name)
}

#[uniffi::export]
#[must_use]
pub fn entity_board_natural_key(adapter_type: String, source_key: String) -> String {
    board_natural_key(&adapter_type, &source_key)
}

#[uniffi::export]
#[must_use]
pub fn entity_collection_entry_natural_key(collection_id: String, entry_id: String) -> String {
    collection_entry_natural_key(&collection_id, &entry_id)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_feed_id(url: String) -> String {
    deterministic_feed_id(&url)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_board_id(adapter_type: String, source_key: String) -> String {
    deterministic_board_id(&adapter_type, &source_key)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_item_id(feed_url: Option<String>, item_url: String) -> String {
    deterministic_item_id(feed_url.as_deref(), &item_url)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_feed_guid_item_id(feed_url: String, guid: String) -> String {
    roche_core::identity::deterministic_feed_guid_item_id(&feed_url, &guid)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_tag_id(name: String) -> String {
    deterministic_tag_id(&name)
}

#[uniffi::export]
#[must_use]
pub fn entity_system_collection_uuid(slug: String) -> String {
    deterministic_system_collection_id(&slug)
}

#[uniffi::export]
#[must_use]
pub fn entity_legacy_want_slugs() -> Vec<String> {
    LEGACY_WANT_SLUGS.iter().map(|&slug| slug.to_owned()).collect()
}

#[uniffi::export]
#[must_use]
pub fn entity_is_legacy_want_collection_id(id: String) -> bool {
    is_legacy_want_collection_id(&id)
}

#[uniffi::export]
#[must_use]
pub fn entity_legacy_want_slug_for_collection_id(id: String) -> Option<String> {
    legacy_want_slug_for_collection_id(&id).map(str::to_owned)
}

#[uniffi::export]
#[must_use]
pub fn entity_canonicalize_legacy_want_collection_id(id: String) -> String {
    canonicalize_legacy_want_collection_id(&id).to_owned()
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_title_entry_id(kind: String, title: String) -> String {
    deterministic_title_entry_id(&kind, &title)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_consumption_log_id(
    entry_id: String,
    ts_millis: i64,
    status: String,
) -> String {
    deterministic_consumption_log_id(&entry_id, ts_millis, &status)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_auto_log_id(entry_id: String) -> String {
    deterministic_auto_consumption_log_id(&entry_id)
}

#[uniffi::export]
#[must_use]
pub fn entity_canonical_ordering_json(ordering: Vec<Vec<String>>) -> String {
    canonical_ordering_json(&ordering)
}

#[uniffi::export]
#[must_use]
pub fn entity_deterministic_comparison_id(
    scope_collection_id: Option<String>,
    ts_millis: i64,
    ordering: Vec<Vec<String>>,
) -> String {
    deterministic_comparison_id(scope_collection_id.as_deref(), ts_millis, &ordering)
}

// --- Catalog Identity & Normalization ---

#[uniffi::export]
#[must_use]
pub fn catalog_feed_guid_identifier_value(
    feed_id: String,
    raw_guid: Option<String>,
) -> Option<String> {
    raw_guid.and_then(|guid| feed_guid_identifier_value(&feed_id, &guid))
}

#[uniffi::export]
#[must_use]
pub fn catalog_normalize_identifier_scheme(raw_scheme: String) -> String {
    normalize_identifier_scheme(&raw_scheme)
}

#[uniffi::export]
#[must_use]
pub fn catalog_normalize_identifier_value(
    kind: String,
    scheme: String,
    raw_value: String,
) -> String {
    let parsed_kind = EntryKind::parse_flexible(&kind).unwrap_or(EntryKind::Article);
    normalize_identifier_value(parsed_kind, &scheme, &raw_value)
}

#[uniffi::export]
#[must_use]
pub fn catalog_normalize_doi(raw: String) -> Option<String> {
    normalize_doi(&raw)
}

#[uniffi::export]
#[must_use]
pub fn catalog_normalize_isbn(raw: String) -> Option<String> {
    normalize_isbn(&raw)
}

#[uniffi::export]
#[must_use]
pub fn catalog_derive_collection_identity(
    title: String,
    role: String,
) -> Option<FfiDerivedCollectionId> {
    let parsed_role = CollectionRole::parse_manual(&role)?;
    derive_manual_collection_slug_and_id(&title, None, parsed_role)
        .ok()
        .map(|(_, slug, collection_id)| FfiDerivedCollectionId { slug, collection_id })
}

#[uniffi::export]
#[must_use]
pub fn catalog_strip_album_edition_suffix(raw_title: String) -> String {
    strip_album_edition_suffix(&raw_title)
}

#[uniffi::export]
#[must_use]
pub fn catalog_canonical_release_type(raw: String) -> Option<String> {
    canonical_release_type(&raw).map(str::to_owned)
}

#[uniffi::export]
#[must_use]
pub fn catalog_classify_and_clean_release_title(raw_title: String) -> CleanedReleaseTitle {
    classify_and_clean_release_title(&raw_title)
}

#[uniffi::export]
#[must_use]
pub fn catalog_normalize_album_match_key(title: String) -> String {
    normalize_album_match_key(&title)
}

#[uniffi::export]
#[must_use]
pub fn catalog_release_type_sort_rank(release_type: String) -> u32 {
    u32::from(release_type_sort_rank(&release_type))
}

#[uniffi::export]
#[must_use]
pub fn catalog_choose_deterministic_entry_id(
    explicit_id: Option<String>,
    kind: String,
    title: String,
    creators: Vec<String>,
    identifiers: Vec<EntryIdentifier>,
) -> String {
    choose_deterministic_entry_id_raw(
        explicit_id.as_deref(),
        &kind,
        &title,
        &creators,
        &identifiers,
    )
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_entity_ids_and_catalog_identity_roundtrip() {
        assert_eq!(
            entity_system_collection_uuid(s("starred")),
            roche_core::identity::STARRED_COLLECTION_ID
        );

        assert_eq!(entity_board_natural_key(s(" Hacker_News "), s(" TOP ")), "hacker_news\0top");
        assert_eq!(
            entity_deterministic_board_id(s("HACKER_NEWS"), s("TOP")),
            roche_core::identity::deterministic_entity_uuid("board", "hacker_news\0top")
        );

        assert_eq!(
            entity_canonical_ordering_json(vec![vec![s("b"), s("a")], vec![s("c")]]),
            r#"[["a","b"],["c"]]"#
        );
        let comp_a = entity_deterministic_comparison_id(
            None,
            1_750_000_000_000,
            vec![vec![s("b"), s("a")], vec![s("c")]],
        );
        let comp_b = entity_deterministic_comparison_id(
            Some(s("  ")),
            1_750_000_000_000,
            vec![vec![s("a"), s("b")], vec![s("c")]],
        );
        assert_eq!(comp_a, comp_b);

        assert_eq!(
            catalog_feed_guid_identifier_value(s(" feed-1 "), Some(s(" Ep-1 "))).as_deref(),
            Some("feed-1:Ep-1")
        );
        assert_eq!(catalog_feed_guid_identifier_value(s("feed-1"), None), None);

        assert_eq!(
            catalog_normalize_identifier_scheme(s("MusicBrainz-Release")),
            "musicbrainz_release"
        );
        assert_eq!(
            catalog_normalize_identifier_value(
                s("ALBUM"),
                s("spotify"),
                s("https://open.spotify.com/album/6dVIqQ8qmQ5GBnJ9shOYGE")
            ),
            "spotify:album:6dVIqQ8qmQ5GBnJ9shOYGE"
        );
        assert_eq!(
            catalog_normalize_doi(s("https://doi.org/10.1145/359545.359563.")).as_deref(),
            Some("10.1145/359545.359563")
        );
        assert_eq!(
            catalog_normalize_isbn(s("ISBN-13: 978-0-306-40615-7")).as_deref(),
            Some("9780306406157")
        );

        let want = catalog_derive_collection_identity(s("Articles"), s("want")).unwrap();
        assert_eq!(want.slug, roche_core::identity::WANT_TO_READ_SLUG);
        assert_eq!(want.collection_id, roche_core::identity::WANT_TO_READ_COLLECTION_ID);
        assert_eq!(catalog_derive_collection_identity(s("System"), s("system")), None);

        assert_eq!(
            catalog_strip_album_edition_suffix(s("In Rainbows (Deluxe Edition)")),
            "In Rainbows"
        );
        assert_eq!(catalog_canonical_release_type(s(" EP ")).as_deref(), Some("ep"));
        assert_eq!(catalog_canonical_release_type(s("other")), None);
        assert_eq!(
            catalog_classify_and_clean_release_title(s("Into the Flame (Deluxe Edition) - EP")),
            CleanedReleaseTitle { title: s("Into the Flame"), release_type: s("ep") }
        );
        assert_eq!(
            catalog_normalize_album_match_key(s("Kind of Blue (Legacy Edition) - 2019 Remaster")),
            "kind of blue"
        );
        assert_eq!(catalog_release_type_sort_rank(s("album")), 0);
        assert_eq!(catalog_release_type_sort_rank(s("single")), 4);

        let entry_id = catalog_choose_deterministic_entry_id(
            None,
            s("album"),
            s("In Rainbows (Deluxe Edition)"),
            vec![s("Radiohead")],
            vec![],
        );
        let entry_id_base = catalog_choose_deterministic_entry_id(
            None,
            s("album"),
            s("In Rainbows"),
            vec![s("Radiohead")],
            vec![],
        );
        assert_eq!(entry_id, entry_id_base);

        // Unknown future `kind` wire values must preserve their wire kind instead of coercing to
        // `"article"`.
        let custom_kind_id = catalog_choose_deterministic_entry_id(
            None,
            s("board_game"),
            s("Go"),
            vec![],
            vec![EntryIdentifier { scheme: s("bgg"), value: s("188") }],
        );
        assert_eq!(
            custom_kind_id,
            roche_core::identity::deterministic_catalog_entry_id("board_game", "bgg", "188")
        );
        assert_ne!(
            custom_kind_id,
            roche_core::identity::deterministic_catalog_entry_id("article", "bgg", "188")
        );
    }

    #[test]
    fn ffi_legacy_want_collection_helpers_roundtrip() {
        let want_movies = catalog_derive_collection_identity(s("Movies"), s("want")).unwrap();
        assert_eq!(want_movies.slug, roche_core::identity::WANT_TO_READ_SLUG);
        assert_eq!(want_movies.collection_id, roche_core::identity::WANT_TO_READ_COLLECTION_ID);

        let legacy_slugs = entity_legacy_want_slugs();
        assert!(legacy_slugs.iter().any(|s| s == "want:videos"));
        assert!(legacy_slugs.iter().any(|s| s == "want:movies"));
        let legacy_videos_id = entity_system_collection_uuid(s("want:videos"));
        assert!(entity_is_legacy_want_collection_id(legacy_videos_id.clone()));
        assert_eq!(
            entity_legacy_want_slug_for_collection_id(legacy_videos_id.clone()).as_deref(),
            Some("want:videos")
        );
        assert_eq!(
            entity_canonicalize_legacy_want_collection_id(legacy_videos_id),
            roche_core::identity::WANT_TO_READ_COLLECTION_ID
        );
        assert!(!entity_is_legacy_want_collection_id(s(
            roche_core::identity::WANT_TO_READ_COLLECTION_ID
        )));
        assert_eq!(
            entity_legacy_want_slug_for_collection_id(s(
                roche_core::identity::WANT_TO_READ_COLLECTION_ID
            )),
            None
        );
        assert_eq!(
            entity_canonicalize_legacy_want_collection_id(s(
                roche_core::identity::STARRED_COLLECTION_ID
            )),
            roche_core::identity::STARRED_COLLECTION_ID
        );
    }
}
