use crate::{
    db::{CatalogEntry, CollectionGeneratorState},
    util::terminal::sanitize_terminal_text,
};

pub(super) fn format_duration(duration_secs: Option<i64>) -> String {
    let Some(secs) = duration_secs.filter(|&d| d > 0) else {
        return "-".to_owned();
    };
    let hours = secs / 3600;
    let mins = (secs % 3600) / 60;
    let rem = secs % 60;
    if hours > 0 { format!("{hours}h{mins:02}m{rem:02}s") } else { format!("{mins}m{rem:02}s") }
}

pub(super) fn format_bytes(bytes: u64) -> String {
    const KIB: u64 = 1024;
    const MIB: u64 = 1024 * 1024;
    const GIB: u64 = 1024 * 1024 * 1024;
    if bytes >= GIB {
        format!("{}.{} GiB", bytes / GIB, ((bytes % GIB) * 10) / GIB)
    } else if bytes >= MIB {
        format!("{}.{} MiB", bytes / MIB, ((bytes % MIB) * 10) / MIB)
    } else if bytes >= KIB {
        format!("{}.{} KiB", bytes / KIB, ((bytes % KIB) * 10) / KIB)
    } else {
        format!("{bytes} B")
    }
}

pub(super) fn print_generator_state(state: &CollectionGeneratorState) {
    let status_word = if state.enabled { "enabled" } else { "paused" };
    println!(
        "{} Draw ({status_word}) — {}/{} finished, {} abandoned, {} remaining",
        sanitize_terminal_text(&state.collection_title),
        state.consumed_count,
        state.total_pool,
        state.abandoned_count,
        state.remaining_count
    );
    if let Some(entry) = &state.current_entry {
        print_active_draw_card(entry);
    } else if !state.enabled {
        let slug = state.collection_slug.as_deref().unwrap_or(&state.collection_id);
        println!(
            "Run `roche draw enable {}` to draw your next item.",
            sanitize_terminal_text(slug)
        );
    } else {
        println!(
            "All items in '{}' have been completed!",
            sanitize_terminal_text(&state.collection_title)
        );
    }
}

fn print_active_draw_card(entry: &CatalogEntry) {
    let creator_suffix = if entry.creators.is_empty() {
        String::new()
    } else {
        format!(" — {}", sanitize_terminal_text(&entry.creators.join(", ")))
    };
    let year = entry.release_year.map_or_else(String::new, |y| format!(" ({y})"));
    println!("Active draw: {}{creator_suffix}{year}", sanitize_terminal_text(&entry.title));
    if let Some(genres) = entry.metadata.get("genres").and_then(|v| v.as_array()) {
        let joined: Vec<String> =
            genres.iter().filter_map(|v| v.as_str()).map(sanitize_terminal_text).collect();
        if !joined.is_empty() {
            println!("Tags:        {}", joined.join(", "));
        }
    }
    if let Some(open_url) = entry.primary_open_url() {
        println!("Open:        {}", sanitize_terminal_text(&open_url));
    }
    let providers: Vec<String> = entry
        .sorted_external_identifiers()
        .into_iter()
        .map(|id| sanitize_terminal_text(id.label()))
        .filter(|s| !s.is_empty())
        .collect();
    if !providers.is_empty() {
        println!("Sources:     {}", providers.join(" · "));
    }
    if let Some(spotify_uri) = entry.identifier("spotify") {
        println!("Spotify URI: {}", sanitize_terminal_text(spotify_uri));
    }
}
