use std::{cmp::Ordering, collections::HashMap, hash::BuildHasher};

use super::{MEAN_TIE_EPSILON, Score, sort_by_score_with_ties};
use crate::math::strip_inline_math_delimiters;

/// Strategy for resolving which side of `mean = 0.0` claims tie-band boundary items.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ZeroBandAnchor {
    /// Walk descending from highest mean to lowest, matching [`sort_by_score_with_ties`].
    DescendingScore,
    /// Walk ascending from lowest mean to highest, matching quantile bucketing.
    ///
    /// Guarantees every entry in `zero_compared` shares `uncompared`'s bucket in
    /// [`crate::ranking::rescale_to_quantiles_with_uncompared`].
    AscendingQuantile,
}

/// Title normalization mode used for equal-score tie breaking.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TitleTieBreakMode {
    /// ASCII-lowercase raw titles (matching `SQLite`'s built-in `ORDER BY LOWER(title), id`).
    AsciiRaw,
    /// Strip inline math/HTML delimiters and Unicode-lowercase for human-facing display order.
    PlainUnicode,
}

/// Partition of compared items around the uncompared `mean = 0.0` tie group.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZeroSplitBands<T> {
    pub above: Vec<T>,
    pub zero_compared: Vec<T>,
    pub below: Vec<T>,
}

impl<T> Default for ZeroSplitBands<T> {
    fn default() -> Self {
        Self { above: Vec::new(), zero_compared: Vec::new(), below: Vec::new() }
    }
}

/// Lightweight `(id, title, mean)` reference for FFI-friendly sorting and band partitioning.
#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RankableItemRef {
    pub id: String,
    pub title: String,
    pub mean: f64,
}

/// Ordered original input indices for the three compared bands around `mean = 0.0`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct SplitBandIndices {
    pub above: Vec<u32>,
    pub zero_compared: Vec<u32>,
    pub below: Vec<u32>,
}

enum BandItem<T> {
    Compared(T),
    UncomparedMarker,
}

struct IndexedKeyedItem<'a> {
    index: u32,
    id: &'a str,
    title_key: String,
    mean: f64,
}

/// Allocation-free ASCII case-insensitive title tie-breaker matching `SQLite`.
#[must_use]
pub fn cmp_title_id_ascii(title_a: &str, id_a: &str, title_b: &str, id_b: &str) -> Ordering {
    title_a
        .as_bytes()
        .iter()
        .map(u8::to_ascii_lowercase)
        .cmp(title_b.as_bytes().iter().map(u8::to_ascii_lowercase))
        .then_with(|| id_a.cmp(id_b))
}

/// Normalizes a display title by stripping inline math/HTML delimiters and lowercasing.
#[must_use]
pub fn normalize_plain_title_sort_key(title: &str) -> String {
    strip_inline_math_delimiters(title).to_lowercase()
}

/// Compares two items by plain-normalized lowercase title, breaking ties by `id`.
#[must_use]
pub fn cmp_title_id_tiebreak(title_a: &str, id_a: &str, title_b: &str, id_b: &str) -> Ordering {
    normalize_plain_title_sort_key(title_a)
        .cmp(&normalize_plain_title_sort_key(title_b))
        .then_with(|| id_a.cmp(id_b))
}

/// Sorts `items` in place by descending mean, breaking ties with [`cmp_title_id_tiebreak`].
pub fn sort_items_by_score_and_title<T, S, IdFn, TitleFn>(
    items: &mut [T],
    scores: &HashMap<String, Score, S>,
    id_of: IdFn,
    title_of: TitleFn,
) where
    S: BuildHasher,
    IdFn: Fn(&T) -> &str,
    TitleFn: Fn(&T) -> &str,
{
    sort_items_by_score_and_title_with_mode(
        items,
        scores,
        TitleTieBreakMode::PlainUnicode,
        id_of,
        title_of,
    );
}

/// Sorts `items` in place by descending posterior mean with an explicit [`TitleTieBreakMode`].
pub fn sort_items_by_score_and_title_with_mode<T, S, IdFn, TitleFn>(
    items: &mut [T],
    scores: &HashMap<String, Score, S>,
    mode: TitleTieBreakMode,
    id_of: IdFn,
    title_of: TitleFn,
) where
    S: BuildHasher,
    IdFn: Fn(&T) -> &str,
    TitleFn: Fn(&T) -> &str,
{
    if items.len() <= 1 {
        return;
    }
    match mode {
        TitleTieBreakMode::AsciiRaw => {
            sort_by_score_with_ties(items, scores, &id_of, |a, b| {
                cmp_title_id_ascii(title_of(a), id_of(a), title_of(b), id_of(b))
            });
        }
        TitleTieBreakMode::PlainUnicode => {
            let mut keyed: Vec<(usize, f64, String)> = items
                .iter()
                .enumerate()
                .map(|(idx, item)| {
                    let mean = scores.get(id_of(item)).copied().unwrap_or_default().mean;
                    (idx, mean, normalize_plain_title_sort_key(title_of(item)))
                })
                .collect();
            sort_slice_by_mean_with_ties(
                &mut keyed,
                |entry| entry.1,
                |a, b| {
                    a.2.cmp(&b.2)
                        .then_with(|| id_of(&items[a.0]).cmp(id_of(&items[b.0])))
                        .then_with(|| a.0.cmp(&b.0))
                },
            );
            let mut order: Vec<usize> = keyed.into_iter().map(|(idx, _, _)| idx).collect();
            permute_in_place(items, &mut order);
        }
    }
}

/// Partitions compared items into above, zero-tied, and below bands around `mean = 0.0`.
///
/// Uses [`ZeroBandAnchor::DescendingScore`] and [`TitleTieBreakMode::AsciiRaw`] to match
/// [`sort_by_score_with_ties`] and `SQLite`'s `ORDER BY LOWER(title), id`.
#[must_use]
pub fn split_compared_bands_around_zero_by<T, S, IdFn, TitleFn>(
    compared: Vec<T>,
    scores: &HashMap<String, Score, S>,
    has_uncompared: bool,
    id_of: IdFn,
    title_of: TitleFn,
) -> ZeroSplitBands<T>
where
    S: BuildHasher,
    IdFn: Fn(&T) -> &str,
    TitleFn: Fn(&T) -> &str,
{
    split_compared_bands_with_options(
        compared,
        scores,
        has_uncompared,
        ZeroBandAnchor::DescendingScore,
        TitleTieBreakMode::AsciiRaw,
        id_of,
        title_of,
    )
}

/// Partitions compared items around `mean = 0.0` using explicit anchor and tie-break modes.
#[must_use]
pub fn split_compared_bands_with_options<T, S, IdFn, TitleFn>(
    compared: Vec<T>,
    scores: &HashMap<String, Score, S>,
    has_uncompared: bool,
    anchor: ZeroBandAnchor,
    title_mode: TitleTieBreakMode,
    id_of: IdFn,
    title_of: TitleFn,
) -> ZeroSplitBands<T>
where
    S: BuildHasher,
    IdFn: Fn(&T) -> &str,
    TitleFn: Fn(&T) -> &str,
{
    if compared.is_empty() {
        return ZeroSplitBands::default();
    }
    match title_mode {
        TitleTieBreakMode::AsciiRaw => split_compared_bands_by_mean(
            compared,
            has_uncompared,
            anchor,
            &|item| scores.get(id_of(item)).copied().unwrap_or_default().mean,
            &id_of,
            &|a, b| cmp_title_id_ascii(title_of(a), id_of(a), title_of(b), id_of(b)),
        ),
        TitleTieBreakMode::PlainUnicode => {
            let keyed: Vec<(T, f64, String)> = compared
                .into_iter()
                .map(|item| {
                    let mean = scores.get(id_of(&item)).copied().unwrap_or_default().mean;
                    let key = normalize_plain_title_sort_key(title_of(&item));
                    (item, mean, key)
                })
                .collect();
            let bands = split_compared_bands_by_mean(
                keyed,
                has_uncompared,
                anchor,
                &|entry| entry.1,
                &|entry| id_of(&entry.0),
                &|a, b| a.2.cmp(&b.2).then_with(|| id_of(&a.0).cmp(id_of(&b.0))),
            );
            ZeroSplitBands {
                above: bands.above.into_iter().map(|(item, _, _)| item).collect(),
                zero_compared: bands.zero_compared.into_iter().map(|(item, _, _)| item).collect(),
                below: bands.below.into_iter().map(|(item, _, _)| item).collect(),
            }
        }
    }
}

/// Returns original item indices sorted by descending mean and stripped Unicode-lowercase title.
#[must_use]
pub fn sort_item_indices_by_score_and_title(items: &[RankableItemRef]) -> Vec<u32> {
    if items.is_empty() {
        return Vec::new();
    }
    let mut keyed = build_indexed_keyed_items(items);
    sort_slice_by_mean_with_ties(&mut keyed, |it| it.mean, cmp_indexed_keyed_item);
    keyed.into_iter().map(|it| it.index).collect()
}

/// Partitions original item indices into `above`, `zero_compared`, and `below` bands.
///
/// Uses [`ZeroBandAnchor::AscendingQuantile`] and [`TitleTieBreakMode::PlainUnicode`] so every
/// `zero_compared` entry shares `default_bucket` with uncompared items in
/// [`crate::ranking::rescale_to_quantiles_with_uncompared`].
#[must_use]
pub fn split_compared_band_indices(
    items: &[RankableItemRef],
    has_uncompared: bool,
) -> SplitBandIndices {
    if items.is_empty() {
        return SplitBandIndices::default();
    }
    let keyed = build_indexed_keyed_items(items);
    let bands = split_compared_bands_by_mean(
        keyed,
        has_uncompared,
        ZeroBandAnchor::AscendingQuantile,
        &|it| it.mean,
        &|it| it.id,
        &cmp_indexed_keyed_item,
    );
    SplitBandIndices {
        above: bands.above.into_iter().map(|it| it.index).collect(),
        zero_compared: bands.zero_compared.into_iter().map(|it| it.index).collect(),
        below: bands.below.into_iter().map(|it| it.index).collect(),
    }
}

fn build_indexed_keyed_items(items: &[RankableItemRef]) -> Vec<IndexedKeyedItem<'_>> {
    items
        .iter()
        .enumerate()
        .map(|(idx, item)| IndexedKeyedItem {
            index: u32::try_from(idx).unwrap_or(u32::MAX),
            id: item.id.as_str(),
            title_key: normalize_plain_title_sort_key(&item.title),
            mean: item.mean,
        })
        .collect()
}

fn cmp_indexed_keyed_item(a: &IndexedKeyedItem<'_>, b: &IndexedKeyedItem<'_>) -> Ordering {
    a.title_key.cmp(&b.title_key).then_with(|| a.id.cmp(b.id)).then_with(|| a.index.cmp(&b.index))
}

fn sort_slice_by_mean_with_ties<T>(
    items: &mut [T],
    mean_of: impl Fn(&T) -> f64,
    mut tie_cmp: impl FnMut(&T, &T) -> Ordering,
) {
    items.sort_by(|a, b| mean_of(b).total_cmp(&mean_of(a)).then_with(|| tie_cmp(a, b)));
    let mut tie_start = 0usize;
    while tie_start < items.len() {
        let base_mean = mean_of(&items[tie_start]);
        let mut tie_end = tie_start + 1;
        while tie_end < items.len()
            && (mean_of(&items[tie_end]) - base_mean).abs() <= MEAN_TIE_EPSILON
        {
            tie_end += 1;
        }
        if tie_end - tie_start > 1 {
            items[tie_start..tie_end].sort_by(&mut tie_cmp);
        }
        tie_start = tie_end;
    }
}

/// Applies `order` (`order[dest]` = source index for `dest`) to `items` in place.
fn permute_in_place<T>(items: &mut [T], order: &mut [usize]) {
    for i in 0..items.len() {
        let mut current = i;
        while order[current] != i {
            let next = order[current];
            items.swap(current, next);
            order[current] = current;
            current = next;
        }
        order[current] = current;
    }
}

fn split_compared_bands_by_mean<T, MeanFn, IdFn, TieCmp>(
    mut compared: Vec<T>,
    has_uncompared: bool,
    anchor: ZeroBandAnchor,
    mean_of_item: &MeanFn,
    id_of: &IdFn,
    tie_cmp: &TieCmp,
) -> ZeroSplitBands<T>
where
    MeanFn: Fn(&T) -> f64,
    IdFn: Fn(&T) -> &str,
    TieCmp: Fn(&T, &T) -> Ordering,
{
    if compared.is_empty() {
        return ZeroSplitBands::default();
    }
    if !has_uncompared {
        sort_slice_by_mean_with_ties(&mut compared, mean_of_item, tie_cmp);
        return ZeroSplitBands { above: compared, zero_compared: Vec::new(), below: Vec::new() };
    }
    match anchor {
        ZeroBandAnchor::DescendingScore => split_descending(compared, mean_of_item, tie_cmp),
        ZeroBandAnchor::AscendingQuantile => {
            split_ascending(compared, mean_of_item, id_of, tie_cmp)
        }
    }
}

fn split_descending<T, MeanFn, TieCmp>(
    mut compared: Vec<T>,
    mean_of_item: &MeanFn,
    tie_cmp: &TieCmp,
) -> ZeroSplitBands<T>
where
    MeanFn: Fn(&T) -> f64,
    TieCmp: Fn(&T, &T) -> Ordering,
{
    compared
        .sort_by(|a, b| mean_of_item(b).total_cmp(&mean_of_item(a)).then_with(|| tie_cmp(a, b)));

    let mut seq: Vec<BandItem<T>> = Vec::with_capacity(compared.len() + 1);
    let mut inserted_marker = false;
    for entry in compared {
        if !inserted_marker && mean_of_item(&entry).total_cmp(&0.0) != Ordering::Greater {
            seq.push(BandItem::UncomparedMarker);
            inserted_marker = true;
        }
        seq.push(BandItem::Compared(entry));
    }
    if !inserted_marker {
        seq.push(BandItem::UncomparedMarker);
    }

    let mean_of = |item: &BandItem<T>| match item {
        BandItem::Compared(e) => mean_of_item(e),
        BandItem::UncomparedMarker => 0.0,
    };
    let group_sizes = collect_tie_groups(&seq, &mean_of);

    let mut above = Vec::new();
    let mut zero_compared = Vec::new();
    let mut below = Vec::new();
    let mut seen_marker_group = false;
    let mut seq_iter = seq.into_iter();
    for (count, has_marker) in group_sizes {
        let mut group_entries: Vec<T> = Vec::with_capacity(count);
        for item in seq_iter.by_ref().take(count) {
            if let BandItem::Compared(entry) = item {
                group_entries.push(entry);
            }
        }
        group_entries.sort_by(tie_cmp);
        if has_marker {
            zero_compared.extend(group_entries);
            seen_marker_group = true;
        } else if seen_marker_group {
            below.extend(group_entries);
        } else {
            above.extend(group_entries);
        }
    }

    ZeroSplitBands { above, zero_compared, below }
}

fn split_ascending<T, MeanFn, IdFn, TieCmp>(
    compared: Vec<T>,
    mean_of_item: &MeanFn,
    id_of: &IdFn,
    tie_cmp: &TieCmp,
) -> ZeroSplitBands<T>
where
    MeanFn: Fn(&T) -> f64,
    IdFn: Fn(&T) -> &str,
    TieCmp: Fn(&T, &T) -> Ordering,
{
    let mean_of = |item: &BandItem<T>| match item {
        BandItem::Compared(e) => mean_of_item(e),
        BandItem::UncomparedMarker => 0.0,
    };
    let mut seq: Vec<BandItem<T>> = Vec::with_capacity(compared.len() + 1);
    seq.extend(compared.into_iter().map(BandItem::Compared));
    seq.push(BandItem::UncomparedMarker);
    seq.sort_by(|a, b| {
        let key_a = match a {
            BandItem::Compared(e) => id_of(e),
            BandItem::UncomparedMarker => "",
        };
        let key_b = match b {
            BandItem::Compared(e) => id_of(e),
            BandItem::UncomparedMarker => "",
        };
        mean_of(a).total_cmp(&mean_of(b)).then_with(|| key_a.cmp(key_b))
    });

    let group_sizes = collect_tie_groups(&seq, &mean_of);

    let mut above = Vec::new();
    let mut zero_compared = Vec::new();
    let mut below = Vec::new();
    let mut seen_marker_group = false;
    let mut seq_iter = seq.into_iter();
    for (count, has_marker) in group_sizes {
        for item in seq_iter.by_ref().take(count) {
            if let BandItem::Compared(entry) = item {
                if has_marker {
                    zero_compared.push(entry);
                } else if seen_marker_group {
                    above.push(entry);
                } else {
                    below.push(entry);
                }
            }
        }
        if has_marker {
            seen_marker_group = true;
        }
    }

    sort_slice_by_mean_with_ties(&mut above, mean_of_item, tie_cmp);
    zero_compared.sort_by(tie_cmp);
    sort_slice_by_mean_with_ties(&mut below, mean_of_item, tie_cmp);
    ZeroSplitBands { above, zero_compared, below }
}

fn collect_tie_groups<T>(
    seq: &[BandItem<T>],
    mean_of: &impl Fn(&BandItem<T>) -> f64,
) -> Vec<(usize, bool)> {
    let mut group_sizes = Vec::new();
    let mut tie_start = 0usize;
    while tie_start < seq.len() {
        let base_mean = mean_of(&seq[tie_start]);
        let mut tie_end = tie_start + 1;
        let mut has_marker = matches!(seq[tie_start], BandItem::UncomparedMarker);
        while tie_end < seq.len() && (mean_of(&seq[tie_end]) - base_mean).abs() <= MEAN_TIE_EPSILON
        {
            if matches!(seq[tie_end], BandItem::UncomparedMarker) {
                has_marker = true;
            }
            tie_end += 1;
        }
        group_sizes.push((tie_end - tie_start, has_marker));
        tie_start = tie_end;
    }
    group_sizes
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::collections::HashMap;

    use super::*;
    use crate::ranking::{N_QUANTILES, rescale_to_quantiles_with_uncompared};

    fn item(id: &str, title: &str, mean: f64) -> RankableItemRef {
        RankableItemRef { id: id.to_owned(), title: title.to_owned(), mean }
    }

    fn map_ids<'a>(items: &'a [RankableItemRef], indices: &[u32]) -> Vec<&'a str> {
        indices.iter().map(|&idx| items[usize::try_from(idx).unwrap()].id.as_str()).collect()
    }

    #[test]
    fn empty_and_no_uncompared_inputs() {
        assert_eq!(split_compared_band_indices(&[], true), SplitBandIndices::default());
        assert_eq!(sort_item_indices_by_score_and_title(&[]), Vec::<u32>::new());

        let items = vec![
            item("e-high-z", "zeta", 1.5 + 1e-6),
            item("e-high-a", "Alpha", 1.5),
            item("e-mid-2", "Beta", 0.0),
            item("e-mid-1", "beta", 0.0),
            item("e-low", "Gamma", -1.2),
        ];

        let sorted = sort_item_indices_by_score_and_title(&items);
        let bands = split_compared_band_indices(&items, false);
        assert_eq!(
            map_ids(&items, &sorted),
            vec!["e-high-a", "e-high-z", "e-mid-1", "e-mid-2", "e-low"]
        );
        assert_eq!(bands.above, sorted);
        assert_eq!(bands.zero_compared, Vec::<u32>::new());
        assert_eq!(bands.below, Vec::<u32>::new());
    }

    #[test]
    fn descending_anchor_matches_sort_by_score_with_ties_on_tie_chain_edges() {
        // Case 1: (+1.4e-5, +0.8e-5) tie together strictly ABOVE uncompared (0.0).
        let entry_a = ("a", "Zeta");
        let entry_b = ("b", "Alpha");
        let uncomp_1 = ("u", "Middle");
        let scores = HashMap::from([
            ("a".to_owned(), Score { mean: 1.4e-5, variance: 1.0 }),
            ("b".to_owned(), Score { mean: 0.8e-5, variance: 1.0 }),
        ]);

        let mut full = vec![entry_a, entry_b, uncomp_1];
        sort_by_score_with_ties(
            &mut full,
            &scores,
            |&(id, _)| id,
            |a, b| cmp_title_id_ascii(a.1, a.0, b.1, b.0),
        );
        let bands = split_compared_bands_around_zero_by(
            vec![entry_a, entry_b],
            &scores,
            true,
            |&(id, _)| id,
            |&(_, title)| title,
        );
        let mut zero_band = bands.zero_compared;
        zero_band.push(uncomp_1);
        zero_band.sort_by(|a, b| cmp_title_id_ascii(a.1, a.0, b.1, b.0));
        let reconstructed: Vec<&str> =
            bands.above.into_iter().chain(zero_band).chain(bands.below).map(|(id, _)| id).collect();
        let full_ids: Vec<&str> = full.into_iter().map(|(id, _)| id).collect();
        assert_eq!(reconstructed, full_ids);

        // Case 2: (+0.6e-5, 0.0, -0.6e-5) places +0.6e-5 in zero band and -0.6e-5 strictly BELOW.
        let pos_entry = ("p", "Zebra");
        let neg_entry = ("n", "Aardvark");
        let uncomp_2 = ("u2", "Mango");
        let scores2 = HashMap::from([
            ("p".to_owned(), Score { mean: 0.6e-5, variance: 1.0 }),
            ("n".to_owned(), Score { mean: -0.6e-5, variance: 1.0 }),
        ]);
        let mut full2 = vec![pos_entry, neg_entry, uncomp_2];
        sort_by_score_with_ties(
            &mut full2,
            &scores2,
            |&(id, _)| id,
            |a, b| cmp_title_id_ascii(a.1, a.0, b.1, b.0),
        );
        let bands2 = split_compared_bands_around_zero_by(
            vec![pos_entry, neg_entry],
            &scores2,
            true,
            |&(id, _)| id,
            |&(_, title)| title,
        );
        assert_eq!(bands2.above, Vec::<(&str, &str)>::new());
        assert_eq!(bands2.below, vec![neg_entry]);
        let mut zero_band2 = bands2.zero_compared;
        zero_band2.push(uncomp_2);
        zero_band2.sort_by(|a, b| cmp_title_id_ascii(a.1, a.0, b.1, b.0));
        let reconstructed2: Vec<&str> = bands2
            .above
            .into_iter()
            .chain(zero_band2)
            .chain(bands2.below)
            .map(|(id, _)| id)
            .collect();
        let full_ids2: Vec<&str> = full2.into_iter().map(|(id, _)| id).collect();
        assert_eq!(reconstructed2, full_ids2);
    }

    #[test]
    fn ascending_anchor_keeps_zero_compared_aligned_with_default_quantile_bucket() {
        let items = vec![
            item("c00", "Alpha", 0.0),
            item("c01", "Beta", 5.77e-6),
            item("c02", "Gamma", -9.30e-6),
        ];
        let scores = HashMap::from([
            ("c00".to_owned(), Score { mean: 0.0, variance: 0.5 }),
            ("c01".to_owned(), Score { mean: 5.77e-6, variance: 0.5 }),
            ("c02".to_owned(), Score { mean: -9.30e-6, variance: 0.5 }),
        ]);

        let quantiles = rescale_to_quantiles_with_uncompared(&scores, 10, N_QUANTILES);
        let bands = split_compared_band_indices(&items, true);
        assert!(quantiles.uncompared.is_some());
        assert_eq!(map_ids(&items, &bands.above), vec!["c01"]);
        assert_eq!(map_ids(&items, &bands.zero_compared), vec!["c00", "c02"]);
        assert_eq!(bands.below, Vec::<u32>::new());
        for zero_id in map_ids(&items, &bands.zero_compared) {
            assert_eq!(quantiles.compared.get(zero_id), quantiles.uncompared.as_ref());
        }
    }

    #[test]
    fn plain_unicode_title_tiebreak_strips_inline_math_and_html_tags() {
        let items = vec![
            item("z", "<i>Zebra</i>", 1.0),
            item("b", "Banana", 1.0),
            item("a", "<i>Aardvark</i>", 1.0),
            item("w", "H<sub>2</sub>O", 1.0),
            item("h", "Halo", 1.0),
        ];
        let equal = items
            .iter()
            .map(|it| (it.id.clone(), Score { mean: 1.0, variance: 0.2 }))
            .collect::<HashMap<_, _>>();
        let ordered = sort_item_indices_by_score_and_title(&items);
        assert_eq!(map_ids(&items, &ordered), vec!["a", "b", "w", "h", "z"]);

        // Exercise in-place cycle permutation with precomputed PlainUnicode keys.
        let mut in_place = items;
        sort_items_by_score_and_title(
            &mut in_place,
            &equal,
            |it| it.id.as_str(),
            |it| it.title.as_str(),
        );
        let in_place_ids: Vec<&str> = in_place.iter().map(|it| it.id.as_str()).collect();
        assert_eq!(in_place_ids, vec!["a", "b", "w", "h", "z"]);
    }

    #[test]
    fn ascending_full_three_band_partition_and_single_items() {
        let items = vec![
            item("above-z", "Zebra", 2.0 + 1e-6),
            item("above-a", "apple", 2.0),
            item("zero-b", "Middle B", 4e-6),
            item("zero-a", "middle a", 0.0),
            item("zero-neg-eps", "Anchor", -4e-6),
            item("below-2", "Same", -0.5),
            item("below-1", "same", -0.5 - 1e-6),
            item("below-deep", "Deep", -2.0),
        ];

        let bands = split_compared_band_indices(&items, true);
        assert_eq!(map_ids(&items, &bands.above), vec!["above-a", "above-z"]);
        assert_eq!(map_ids(&items, &bands.zero_compared), vec!["zero-neg-eps", "zero-a", "zero-b"]);
        assert_eq!(map_ids(&items, &bands.below), vec!["below-1", "below-2", "below-deep"]);

        let solo_above = split_compared_band_indices(&[item("solo", "Solo", 1.0)], true);
        assert_eq!(solo_above.above, vec![0]);
        assert_eq!(solo_above.zero_compared, Vec::<u32>::new());
        assert_eq!(solo_above.below, Vec::<u32>::new());

        let solo_zero = split_compared_band_indices(&[item("solo", "Solo", 0.0)], true);
        assert_eq!(solo_zero.zero_compared, vec![0]);

        let solo_below = split_compared_band_indices(&[item("solo", "Solo", -1.0)], true);
        assert_eq!(solo_below.below, vec![0]);
    }

    #[test]
    fn duplicate_ids_non_finite_and_missing_scores_preserve_distinct_indices() {
        // Duplicate IDs retain distinct original indices instead of collapsing by ID.
        let dup_items = vec![
            item("dup", "<i>Zeta</i>", 0.0),
            item("dup", "Alpha", 0.0),
            item("dup", "Middle", 1.0),
        ];
        assert_eq!(sort_item_indices_by_score_and_title(&dup_items), vec![2, 1, 0]);
        let dup_bands = split_compared_band_indices(&dup_items, true);
        assert_eq!(dup_bands.above, vec![2]);
        assert_eq!(dup_bands.zero_compared, vec![1, 0]);
        assert_eq!(dup_bands.below, Vec::<u32>::new());

        // Non-finite values (NaN, +/-inf, -0.0) never panic and partition every index exactly once.
        let edge_items = vec![
            item("neg-inf", "NegInf", f64::NEG_INFINITY),
            item("neg-zero", "NegZero", -0.0),
            item("pos-zero", "PosZero", 0.0),
            item("pos-inf", "PosInf", f64::INFINITY),
            item("nan-item", "NaN", f64::NAN),
        ];
        let sorted_edge = sort_item_indices_by_score_and_title(&edge_items);
        assert_eq!(sorted_edge.len(), 5);
        assert_eq!(sorted_edge.last(), Some(&0));

        let edge_bands = split_compared_band_indices(&edge_items, true);
        assert_eq!(edge_bands.below, vec![0]);
        assert_eq!(edge_bands.zero_compared, vec![1, 2]);
        assert_eq!(edge_bands.above.len(), 2);
        let mut all_indices: Vec<u32> = edge_bands
            .above
            .into_iter()
            .chain(edge_bands.zero_compared)
            .chain(edge_bands.below)
            .collect();
        all_indices.sort_unstable();
        assert_eq!(all_indices, vec![0, 1, 2, 3, 4]);

        // Missing scores default cleanly to mean = 0.0 in generic score-map helpers.
        let mut generic =
            vec![("scored-low", "Aardvark"), ("missing-b", "Beta"), ("missing-a", "Alpha")];
        let partial_scores =
            HashMap::from([("scored-low".to_owned(), Score { mean: -1.0, variance: 0.5 })]);
        sort_items_by_score_and_title(&mut generic, &partial_scores, |&(id, _)| id, |&(_, t)| t);
        assert_eq!(
            generic.iter().map(|&(id, _)| id).collect::<Vec<_>>(),
            vec!["missing-a", "missing-b", "scored-low"]
        );
    }
}
