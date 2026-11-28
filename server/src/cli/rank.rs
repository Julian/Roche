use std::collections::HashSet;

use super::{
    args::{DrawCommand, RankArgs},
    format::print_generator_state,
};
use crate::{
    db::Db,
    domain::CollectionRole,
    ranking::RANDOM_SEED_EVERY,
    service::{CatalogService, ClusterSelectFilter},
    tui_rank::{ClusterRankOutcome, open_system_browser, prompt_cluster_tty},
    util::terminal::sanitize_terminal_text,
};

pub(super) async fn run_rank_cmd(db: &Db, args: &RankArgs) -> anyhow::Result<()> {
    let catalog = CatalogService::new(db);
    let focus_ids = if let Some(ref f) = args.focus {
        let entry = catalog.resolve_entry(f, None, None).await?;
        vec![entry.id]
    } else {
        Vec::new()
    };
    let parent_id = if let Some(ref p) = args.from {
        let entry = catalog.resolve_entry(p, None, None).await?;
        Some(entry.id)
    } else {
        None
    };

    let mut appended = 0usize;
    let mut force_random_next = false;
    let mut judged_clusters: Vec<HashSet<String>> = Vec::new();
    let max_k = args.max_k.clamp(2, 9);

    let mut effective_want = args.want;
    for iteration in 0..args.max_iters {
        let eff_iter = if force_random_next { RANDOM_SEED_EVERY } else { iteration };
        force_random_next = false;
        let filter = ClusterSelectFilter {
            max_k,
            iteration: eff_iter,
            focus_ids: focus_ids.clone(),
            recent_limit: args.recent,
            by_creator: args.by.clone(),
            from_parent_id: parent_id.clone(),
            ..ClusterSelectFilter::default()
        };
        let (summary, cluster, _) = catalog
            .select_next_uncovered_cluster(&args.target, effective_want, &filter, |cand| {
                !cand.is_empty()
                    && judged_clusters.iter().any(|s| cand.iter().all(|c| s.contains(&c.id)))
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
        match prompt_cluster_tty(&summary.title, cluster, iteration, appended)? {
            ClusterRankOutcome::Submitted(ordering) => {
                let scope_id = effective_want.then_some(summary.id.as_str());
                catalog.append_comparison(scope_id, &ordering, None).await?;
                judged_clusters.push(cluster_ids);
                appended += 1;
            }
            ClusterRankOutcome::Skip => {
                force_random_next = true;
            }
            ClusterRankOutcome::Quit => break,
        }
    }

    println!("Saved {appended} comparison(s).");
    if let Some(fid) = focus_ids.first() {
        let view = catalog.get_ranked_collection(&args.target, effective_want).await?;
        if let Some(row) = view.rows.iter().find(|r| &r.entry.id == fid) {
            let tier_badge = row.tier.map_or_else(String::new, |t| format!(" [{t} tier]"));
            println!(
                "Settled '{}' at #{}/{} (score {:+.2}){tier_badge}",
                sanitize_terminal_text(&row.entry.title),
                row.rank,
                view.rows.len(),
                row.score.mean
            );
        }
    }
    Ok(())
}

async fn resolve_target_generator_collection(
    catalog: &CatalogService<'_>,
    explicit: Option<&str>,
) -> anyhow::Result<String> {
    if let Some(col) = explicit.map(str::trim).filter(|s| !s.is_empty()) {
        return Ok(col.to_owned());
    }
    let active = catalog.list_collection_generators(true).await?;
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
    let catalog = CatalogService::new(db);
    match action {
        DrawCommand::Status { collection } => {
            if let Some(col) = collection.as_deref() {
                let state = catalog.get_collection_generator(col).await?;
                print_generator_state(&state);
            } else {
                let states = catalog.list_collection_generators(false).await?;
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
            let state = catalog.set_collection_generator_enabled(&collection, true).await?;
            print_generator_state(&state);
        }
        DrawCommand::Disable { collection } => {
            let state = catalog.set_collection_generator_enabled(&collection, false).await?;
            print_generator_state(&state);
        }
        DrawCommand::Open { collection } => {
            let target =
                resolve_target_generator_collection(&catalog, collection.as_deref()).await?;
            let state = catalog.get_collection_generator(&target).await?;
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
            run_draw_finish_cmd(db, &catalog, collection.as_deref(), notes.as_deref(), no_rank)
                .await?;
        }
        DrawCommand::Abandon { collection, notes } => {
            let target =
                resolve_target_generator_collection(&catalog, collection.as_deref()).await?;
            let (abandoned, next_state) =
                catalog.abandon_active_generator_entry(&target, notes.as_deref()).await?;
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
    let target = resolve_target_generator_collection(catalog, collection).await?;
    let (finished, next_state) = catalog.finish_active_generator_entry(&target, notes).await?;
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
                max_k: 5,
                max_iters: 20,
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
