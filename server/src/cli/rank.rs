use std::collections::HashSet;

use super::{
    args::{DrawCommand, RankArgs},
    format::print_generator_state,
};
use crate::{
    db::Db,
    domain::{CollectionRole, EntryKind},
    ranking::{MAX_FOCUSED_CUSTOM_ROUNDS, RANDOM_SEED_EVERY, focused_safety_round_cap},
    service::{CatalogService, ClusterSelectFilter, RankSessionRequest},
    tui_rank::{ClusterRankOutcome, open_system_browser, prompt_cluster_tty},
    util::terminal::sanitize_terminal_text,
};

const DEFAULT_UNFOCUSED_MAX_ITERS: usize = 50;

const fn resolve_cli_rank_bounds(
    max_k: usize,
    is_focused: bool,
    max_iters: Option<usize>,
) -> (usize, usize) {
    if is_focused {
        let round_cap = match max_iters {
            Some(n) => n,
            None => focused_safety_round_cap(max_k),
        };
        let clamped_cap = if round_cap < 1 {
            1
        } else if round_cap > MAX_FOCUSED_CUSTOM_ROUNDS {
            MAX_FOCUSED_CUSTOM_ROUNDS
        } else {
            round_cap
        };
        let loop_budget = clamped_cap.saturating_mul(4);
        let max_loops = if loop_budget > DEFAULT_UNFOCUSED_MAX_ITERS {
            loop_budget
        } else {
            DEFAULT_UNFOCUSED_MAX_ITERS
        };
        (clamped_cap, max_loops)
    } else {
        let max_loops = match max_iters {
            Some(n) => n,
            None => DEFAULT_UNFOCUSED_MAX_ITERS,
        };
        (0, max_loops)
    }
}

async fn print_focused_settlement(
    catalog: &CatalogService<'_>,
    target: &str,
    effective_want: bool,
    kind_filter: Option<EntryKind>,
    focus_id: &str,
    quit_early: bool,
) -> anyhow::Result<()> {
    let sess = catalog
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: target,
                want: effective_want,
                kind: kind_filter,
                focus_id: Some(focus_id),
                done: true,
                ..RankSessionRequest::default()
            },
            |id| id,
            |_| false,
        )
        .await?;
    let Some(row) = sess.focus_row else {
        return Ok(());
    };
    let verb = if quit_early { "Stopped placing" } else { "Settled" };
    let title = sanitize_terminal_text(&row.entry.title);
    if sess.focus_is_compared
        && sess.compared_rows < sess.total_rows
        && let Some(compared_rank) = sess.focus_compared_rank
    {
        let tier_badge =
            sess.focus_compared_tier.map_or_else(String::new, |t| format!(" [{t} tier]"));
        println!(
            "{verb} '{title}' at #{compared_rank}/{} ranked (score {:+.2}){tier_badge}",
            sess.compared_rows, row.score.mean
        );
    } else if sess.focus_is_compared {
        let tier_badge = row.tier.map_or_else(String::new, |t| format!(" [{t} tier]"));
        println!(
            "{verb} '{title}' at #{}/{} (score {:+.2}){tier_badge}",
            row.rank, sess.total_rows, row.score.mean
        );
    } else {
        println!("{verb} '{title}' in '{}'", sanitize_terminal_text(&sess.collection.title));
    }
    Ok(())
}

#[expect(clippy::too_many_arguments)]
fn build_cli_cluster_filter(
    args: &RankArgs,
    kind_filter: Option<EntryKind>,
    focus_ids: &[String],
    parent_id: Option<&str>,
    skipped_opponents: &HashSet<String>,
    max_k: usize,
    focused_round_cap: usize,
    iteration: usize,
    appended: usize,
    skip_requested: bool,
) -> ClusterSelectFilter {
    let is_focused = !focus_ids.is_empty();
    let eff_iter = if is_focused {
        appended
    } else if skip_requested {
        RANDOM_SEED_EVERY.saturating_add(iteration)
    } else {
        iteration
    };
    let (excluded_ids, session_faced_ids) = if skip_requested {
        let skipped: Vec<String> = skipped_opponents.iter().cloned().collect();
        if is_focused { (Vec::new(), skipped) } else { (skipped, Vec::new()) }
    } else {
        (Vec::new(), Vec::new())
    };
    ClusterSelectFilter {
        max_k,
        iteration: eff_iter,
        round_cap: focused_round_cap,
        force_random: skip_requested,
        kind: kind_filter,
        focus_ids: focus_ids.to_vec(),
        excluded_ids,
        session_faced_ids,
        recent_limit: args.recent,
        by_creator: args.by.clone(),
        from_parent_id: parent_id.map(ToOwned::to_owned),
    }
}

#[expect(clippy::too_many_lines)]
pub(super) async fn run_rank_cmd(db: &Db, args: &RankArgs) -> anyhow::Result<()> {
    let catalog = CatalogService::new(db);
    let kind_filter = EntryKind::parse_optional_media_filter(args.kind.as_deref())?;
    let focus_ids = if let Some(ref f) = args.focus {
        let entry = db.catalog().resolve_entry(f, None, None).await?;
        vec![entry.id]
    } else {
        Vec::new()
    };
    let parent_id = if let Some(ref p) = args.from {
        let entry = db.catalog().resolve_entry(p, None, None).await?;
        Some(entry.id)
    } else {
        None
    };

    let mut appended = 0usize;
    let mut force_random_next = false;
    let mut quit_early = false;
    let mut judged_clusters: Vec<HashSet<String>> = Vec::new();
    let mut skipped_opponents: HashSet<String> = HashSet::new();
    let mut skipped_clusters: Vec<HashSet<String>> = Vec::new();
    let max_k = args.max_k.clamp(2, 9);
    let is_focused = !focus_ids.is_empty();
    let (focused_round_cap, max_loop_iters) =
        resolve_cli_rank_bounds(max_k, is_focused, args.max_iters);

    let mut effective_want = args.want;
    for iteration in 0..max_loop_iters {
        if is_focused && appended >= focused_round_cap {
            break;
        }
        let skip_requested = force_random_next;
        force_random_next = false;
        let filter = build_cli_cluster_filter(
            args,
            kind_filter,
            &focus_ids,
            parent_id.as_deref(),
            &skipped_opponents,
            max_k,
            focused_round_cap,
            iteration,
            appended,
            skip_requested,
        );
        let (summary, cluster, _) = catalog
            .select_next_uncovered_cluster(&args.target, effective_want, &filter, |cand_ids| {
                !cand_ids.is_empty()
                    && (judged_clusters.iter().any(|s| cand_ids.iter().all(|id| s.contains(id)))
                        || skipped_clusters.iter().any(|s| {
                            s.len() == cand_ids.len() && cand_ids.iter().all(|id| s.contains(id))
                        }))
            })
            .await?;
        if summary.role == CollectionRole::Want {
            effective_want = true;
        }
        if cluster.len() < 2 {
            if iteration == 0 && summary.member_count < 2 {
                anyhow::bail!(
                    "Need at least 2 items in '{}' to rank (found {}).",
                    sanitize_terminal_text(&summary.title),
                    summary.member_count
                );
            }
            break;
        }

        let cluster_ids: HashSet<String> = cluster.iter().map(|c| c.id.clone()).collect();
        let display_iter = appended;
        match prompt_cluster_tty(&summary.title, cluster, display_iter, appended)? {
            ClusterRankOutcome::Submitted(ordering) => {
                let scope_id = effective_want.then_some(summary.id.as_str());
                catalog.append_comparison(scope_id, &ordering, None).await?;
                judged_clusters.push(cluster_ids);
                skipped_opponents.clear();
                appended += 1;
            }
            ClusterRankOutcome::Skip => {
                for id in &cluster_ids {
                    if !focus_ids.iter().any(|f| f == id) {
                        skipped_opponents.insert(id.clone());
                    }
                }
                if !skipped_clusters.iter().any(|s| s == &cluster_ids) {
                    skipped_clusters.push(cluster_ids);
                }
                force_random_next = true;
            }
            ClusterRankOutcome::Quit => {
                quit_early = true;
                break;
            }
        }
    }

    println!("Saved {appended} comparison(s).");
    if appended > 0
        && let Some(fid) = focus_ids.first()
    {
        print_focused_settlement(
            &catalog,
            &args.target,
            effective_want,
            kind_filter,
            fid,
            quit_early,
        )
        .await?;
    }
    Ok(())
}

async fn resolve_target_generator_collection(
    db: &Db,
    explicit: Option<&str>,
) -> anyhow::Result<String> {
    if let Some(col) = explicit.map(str::trim).filter(|s| !s.is_empty()) {
        return Ok(col.to_owned());
    }
    let active = db.catalog().list_collection_generators(true).await?;
    match active.as_slice() {
        [single] => Ok(single.collection_id.clone()),
        [] => anyhow::bail!(
            "No manual lists currently have an enabled draw. Enable one with `roche draw enable <list>`."
        ),
        many => {
            let names: Vec<String> = many
                .iter()
                .map(|g| {
                    sanitize_terminal_text(
                        g.collection_slug.as_deref().unwrap_or(&g.collection_title),
                    )
                })
                .collect();
            anyhow::bail!(
                "Multiple list draws are active ({}); specify which collection to target.",
                names.join(", ")
            )
        }
    }
}

pub(super) async fn run_draw_cmd(db: &Db, action: DrawCommand) -> anyhow::Result<()> {
    let repo = db.catalog();
    match action {
        DrawCommand::Status { collection } => {
            if let Some(col) = collection.as_deref() {
                let state = repo.get_collection_generator(col).await?;
                print_generator_state(&state);
            } else {
                let states = repo.list_collection_generators(false).await?;
                if states.is_empty() {
                    println!(
                        "No collection draws configured. Run `roche draw enable <list>` to start one."
                    );
                } else {
                    for (idx, state) in states.iter().enumerate() {
                        if idx > 0 {
                            println!();
                        }
                        print_generator_state(state);
                    }
                }
            }
        }
        DrawCommand::Enable { collection } => {
            let state = repo.set_collection_generator_enabled(&collection, true).await?;
            print_generator_state(&state);
        }
        DrawCommand::Disable { collection } => {
            let state = repo.set_collection_generator_enabled(&collection, false).await?;
            print_generator_state(&state);
        }
        DrawCommand::Open { collection } => {
            let target = resolve_target_generator_collection(db, collection.as_deref()).await?;
            let state = repo.get_collection_generator(&target).await?;
            let Some(active) = state.current_entry else {
                anyhow::bail!(
                    "No active entry is currently drawn for '{}'.",
                    sanitize_terminal_text(&state.collection_title)
                );
            };
            let Some(url) = active.primary_open_url() else {
                anyhow::bail!(
                    "No external URL available for '{}'.",
                    sanitize_terminal_text(&active.title)
                );
            };
            open_system_browser(&url)?;
            println!("Opened {}", sanitize_terminal_text(&url));
        }
        DrawCommand::Finish { collection, notes, no_rank } => {
            let catalog = CatalogService::new(db);
            run_draw_finish_cmd(db, &catalog, collection.as_deref(), notes.as_deref(), no_rank)
                .await?;
        }
        DrawCommand::Abandon { collection, notes } => {
            let target = resolve_target_generator_collection(db, collection.as_deref()).await?;
            let (abandoned, next_state) =
                repo.abandon_active_generator_entry(&target, notes.as_deref()).await?;
            println!(
                "Abandoned '{}' — {}",
                sanitize_terminal_text(&abandoned.title),
                sanitize_terminal_text(&abandoned.creators.join(", "))
            );
            println!();
            print_generator_state(&next_state);
        }
    }
    Ok(())
}

async fn run_draw_finish_cmd(
    db: &Db,
    catalog: &CatalogService<'_>,
    collection: Option<&str>,
    notes: Option<&str>,
    no_rank: bool,
) -> anyhow::Result<()> {
    let target = resolve_target_generator_collection(db, collection).await?;
    let (finished, next_state) = db.catalog().finish_active_generator_entry(&target, notes).await?;
    println!(
        "Finished '{}' — {}",
        sanitize_terminal_text(&finished.title),
        sanitize_terminal_text(&finished.creators.join(", "))
    );
    if !no_rank {
        let rank_target = catalog
            .rank_target_after_generator_finish(&next_state.collection_id, &finished)
            .await?;
        if let Some(list_slug) = rank_target {
            let rank_args = RankArgs {
                target: list_slug,
                want: false,
                kind: None,
                max_k: 5,
                max_iters: None,
                focus: Some(finished.id.clone()),
                recent: None,
                by: None,
                from: None,
            };
            if let Err(err) = run_rank_cmd(db, &rank_args).await {
                eprintln!(
                    "Skipped interactive ranking ({})",
                    sanitize_terminal_text(&err.to_string())
                );
            }
        }
    }
    println!();
    print_generator_state(&next_state);
    Ok(())
}
