use std::path::PathBuf;

use clap::{Args, Subcommand, ValueEnum};
use figment::{
    Figment, Metadata, Profile, Provider,
    value::{Dict, Map},
};

use crate::{
    db::UpsertEntryInput,
    domain::{EntryKind, FeedType, NewEpisodesAction, VolumeBoost},
    service::CatalogService,
};

/// Command-line configuration overrides (highest precedence: CLI > env > config.toml > defaults).
#[derive(Args, Debug, Default, Clone, PartialEq, Eq)]
pub struct CliOverrides {
    /// Interface/host address to listen on [env: `ROCHE_HOST`]
    #[arg(
        short = 'H',
        long,
        visible_alias = "interface",
        alias = "bind",
        global = true,
        value_name = "HOST"
    )]
    pub(super) host: Option<String>,

    /// TCP port to listen on [env: `ROCHE_PORT`]
    #[arg(short, long, global = true, value_name = "PORT")]
    pub(super) port: Option<u16>,

    /// Base directory for data, database, and media storage [env: `ROCHE_DATA_DIR`]
    #[arg(long, global = true, value_name = "DIR")]
    pub(super) data_dir: Option<PathBuf>,

    /// Tailscale Service name to auto-advertise via `tailscale serve` (e.g. `svc:roche`) [env: `ROCHE_TAILSCALE_ADVERTISE_SERVICE`]
    #[arg(long, global = true, value_name = "SERVICE")]
    pub(super) advertise_service: Option<String>,
}

impl Provider for CliOverrides {
    fn metadata(&self) -> Metadata {
        Metadata::named("CLI options")
    }

    fn data(&self) -> Result<Map<Profile, Dict>, figment::Error> {
        let mut figment = Figment::new();
        if let Some(host) = &self.host {
            figment = figment.merge(("server.host", host.as_str()));
        }
        if let Some(port) = self.port {
            figment = figment.merge(("server.port", port));
        }
        if let Some(data_dir) = &self.data_dir {
            figment = figment.merge(("storage.data_dir", data_dir.as_path()));
        }
        if let Some(svc) = &self.advertise_service {
            figment = figment.merge(("tailscale.advertise_service", svc.as_str()));
        }
        figment.data()
    }
}

#[derive(Subcommand, Debug, Clone, PartialEq)]
#[expect(clippy::doc_markdown)]
pub(super) enum Command {
    /// Run the HTTP server (default)
    Serve,
    /// Generate a short-lived pairing code on demand
    Pair,
    /// Auto-discover running Roche servers on the local Tailnet
    Discover,
    /// Manage paired devices and tokens
    Devices {
        #[command(subcommand)]
        action: DeviceCommand,
    },
    /// Manage subscribed feeds (RSS, podcasts, YouTube channels, arXiv)
    #[command(visible_alias = "feed")]
    Feeds {
        #[command(subcommand)]
        action: Option<FeedCommand>,
    },
    /// Import feeds from an OPML file into the local database
    Import {
        /// Path to the OPML file to import
        file: PathBuf,
        /// Immediately poll newly imported feeds
        #[arg(long)]
        poll: bool,
    },
    /// Import subscriptions, history, chapters, favorites, and Up Next queue from an AntennaPod SQLite `.db` backup
    ImportAntennapod {
        /// Path to the AntennaPod `.db` backup file
        file: PathBuf,
        /// Preview import counts and warnings without writing to the database
        #[arg(long)]
        dry_run: bool,
        /// Immediately poll newly imported active podcast feeds after committing
        #[arg(long)]
        poll: bool,
    },
    /// Export subscribed feeds as OPML XML
    Export {
        /// Optional output file path (defaults to stdout)
        #[arg(short, long, value_name = "FILE")]
        output: Option<PathBuf>,
    },
    /// Create, list, verify, prune, or restore verified SQLite backups
    Backup {
        #[command(flatten)]
        args: BackupRunArgs,
        #[command(subcommand)]
        action: Option<BackupCommand>,
    },
    /// Inspect SQLite storage usage and compact/optimize the database
    Db {
        #[command(subcommand)]
        action: DbCommand,
    },
    /// List ranked collections and want queues
    Lists {
        /// Include want queues
        #[arg(long)]
        want: bool,
        /// Include all system collections
        #[arg(long)]
        all: bool,
    },
    /// Display the inferred ranking for a collection or want queue
    Show {
        /// Collection slug, kind name (e.g. `movies`, `albums`, `queue`), or UUID
        target: String,
        /// Show the want-queue priority ranking for `target`
        #[arg(long)]
        want: bool,
        /// Filter ranked entries to a specific media kind (e.g. `movie`, `book`, `video`)
        #[arg(long)]
        kind: Option<String>,
    },
    /// Display the chronological consumption diary
    Diary {
        /// Filter to a specific calendar year
        #[arg(long)]
        year: Option<i32>,
        /// Filter by status (`consumed`, `started`, `abandoned`)
        #[arg(long)]
        status: Option<String>,
        /// Filter by media kind (`song`, `album`, `book`, `movie`, `all`, ...; hides songs by default)
        #[arg(long)]
        kind: Option<String>,
        /// Maximum entries to display
        #[arg(short = 'n', long, default_value_t = 50)]
        limit: usize,
    },
    /// Log a piece of media as consumed (auto-promoting out of Want queues)
    Consumed {
        #[command(flatten)]
        args: MediaEntryArgs,
        /// Immediately launch a focused interactive ranking session for this item
        #[arg(long)]
        rank: bool,
    },
    /// Log a piece of media as started
    Started {
        #[command(flatten)]
        args: MediaEntryArgs,
    },
    /// Log a piece of media as abandoned
    Abandoned {
        #[command(flatten)]
        args: MediaEntryArgs,
    },
    /// Add an item to the Queue
    Want {
        #[command(flatten)]
        args: MediaEntryArgs,
        /// Queue target (defaults to `queue`; legacy want aliases like `movies` also resolve to Queue)
        #[arg(long)]
        queue: Option<String>,
    },
    /// Remove an item from the Queue (`roche unwant <query>` or `roche unwant <kind-or-queue> <query>`)
    Unwant {
        /// Item title/UUID/identifier (1-arg form) or kind/queue target such as `queue` or `movies` (2-arg form)
        first: String,
        /// Item title, UUID, or external identifier when a target or kind is provided first
        second: Option<String>,
    },
    /// Run an interactive k-way terminal ranking session
    Rank(RankArgs),
    /// Manage random active draws across manual lists (status, enable, finish, abandon)
    Draw {
        #[command(subcommand)]
        action: Option<DrawCommand>,
    },
    /// Apply declarative operations against the unified media catalog
    Catalog {
        #[command(subcommand)]
        action: CatalogCommand,
    },
    /// Discover and manage cross-feed simulcast feed and entry links
    Simulcast {
        #[command(subcommand)]
        action: SimulcastCommand,
    },
    /// Detect and link same-feed rebroadcasted podcast episodes and edition chains
    Rebroadcast {
        #[command(subcommand)]
        action: RebroadcastCommand,
    },
}

#[derive(Subcommand, Debug, Clone, PartialEq)]
pub(super) enum RebroadcastCommand {
    /// Scan subscribed feeds for rebroadcasted episodes and standalone rerun cues
    Scan {
        /// Preview findings without modifying the database
        #[arg(long)]
        dry_run: bool,
        /// Restrict the scan to a specific feed (UUID or exact title, any feed type)
        #[arg(long, value_name = "FEED")]
        feed: Option<String>,
        /// Scan all subscribed feed types instead of podcast feeds only
        #[arg(long, conflicts_with = "feed")]
        all_feeds: bool,
        /// Minimum match confidence threshold in `[0.0, 1.0]` (default: 0.80)
        #[arg(long, value_name = "SCORE")]
        min_confidence: Option<f64>,
        /// Hide standalone self-declared reruns whose original episode is not in the database
        #[arg(long)]
        no_standalone: bool,
        /// Cap the number of matched pairs, multi-edition chains, and standalone cues printed in human-readable output
        #[arg(long, value_name = "N")]
        limit: Option<usize>,
        /// Emit machine-readable JSON report to stdout
        #[arg(long)]
        json: bool,
    },
}

#[derive(Subcommand, Debug, Clone, PartialEq, Eq)]
pub(super) enum SimulcastCommand {
    /// Scan subscribed feeds for cross-feed simulcast feed pairs and matching episodes/entries
    Scan {
        /// Preview discovered feed links, suggestions, and entry links without modifying the database
        #[arg(long)]
        dry_run: bool,
        /// Restrict the scan to pairs involving a specific feed (UUID or exact title)
        #[arg(long, value_name = "FEED")]
        feed: Option<String>,
        /// Emit machine-readable JSON report to stdout
        #[arg(long)]
        json: bool,
    },
}

#[derive(Subcommand, Debug, Clone, PartialEq, Eq)]
pub(super) enum DbCommand {
    /// Print SQLite file size, freelist, `auto_vacuum` mode, and top tables/indexes via dbstat
    Stats {
        /// Number of largest tables/indexes to list
        #[arg(short = 'n', long, default_value_t = 25)]
        top: usize,
    },
    /// Optimize FTS5 segments, enable incremental `auto_vacuum`, VACUUM, and truncate the WAL
    Compact,
    /// Detach trapped `feed_guid` / `url` collisions on podcast episodes that shared a homepage `<link>`
    RepairPodcastCollisions {
        /// Report affected entries and counts without modifying the database
        #[arg(long)]
        dry_run: bool,
    },
}

#[derive(Subcommand, Debug, Clone, PartialEq, Eq)]
pub(super) enum CatalogCommand {
    /// Apply a JSON (or streaming NDJSON) batch of catalog entries, logs, comparisons, and generators
    Apply {
        /// Path to the JSON batch file (or `-` to read from stdin)
        #[arg(default_value = "-")]
        file: PathBuf,
        /// Stream newline-delimited JSON (`CatalogBatchInput` per non-empty line)
        #[arg(long)]
        ndjson: bool,
        /// Validate and simulate inside a rolled-back transaction without modifying disk
        #[arg(long)]
        dry_run: bool,
        /// Emit machine-readable JSON result to stdout
        #[arg(long)]
        json: bool,
    },
    /// Import local PDF and HTML documents from a JSON manifest into the catalog, reader, and media store
    ImportDocs {
        /// Path to the JSON manifest file (or `-` to read from stdin)
        #[arg(default_value = "-")]
        file: PathBuf,
        /// Override base directory for resolving relative document paths in the manifest
        #[arg(long, value_name = "DIR")]
        base_dir: Option<PathBuf>,
        /// Query Crossref and arXiv APIs to verify DOIs/arXiv IDs and backfill bibliographic metadata
        #[arg(long)]
        enrich: bool,
        /// Skip extracting reflowed HTML reader text from PDF files
        #[arg(long)]
        no_reflow: bool,
        /// Maximum parallel document extraction/enrichment tasks (1..=16)
        #[arg(short = 'j', long, default_value_t = 4)]
        concurrency: usize,
        /// Validate, extract, and simulate inside a rolled-back transaction without modifying DB or media
        #[arg(long)]
        dry_run: bool,
        /// Emit machine-readable JSON report to stdout
        #[arg(long)]
        json: bool,
    },
    /// Deduplicate canonical song recordings using Deezer ISRC and `MusicBrainz` identifiers
    DeduplicateSongs {
        /// Preview canonical merge groups without modifying the database
        #[arg(long)]
        dry_run: bool,
        /// Only merge songs that already share stored `MusicBrainz` or ISRC identifiers (no network calls)
        #[arg(long)]
        offline: bool,
        /// Maximum number of candidate duplicate groups to inspect in one run
        #[arg(long, value_name = "N")]
        limit: Option<usize>,
        /// Number of candidate duplicate groups to skip before inspecting (for batched runs)
        #[arg(long, default_value_t = 0, value_name = "N")]
        offset: usize,
        /// Emit machine-readable JSON report to stdout
        #[arg(long)]
        json: bool,
    },
}

#[derive(Subcommand, Debug, Clone, PartialEq, Eq)]
pub(super) enum DeviceCommand {
    /// List all paired devices
    List,
    /// Revoke a paired device token by ID
    Revoke {
        /// Device token ID to revoke
        id: String,
    },
}

#[derive(Args, Debug, Default, Clone, PartialEq, Eq)]
pub(super) struct BackupRunArgs {
    /// Write the backup directly to an explicit file path (skips retention pruning)
    #[arg(short, long, value_name = "FILE")]
    pub(super) output: Option<PathBuf>,
    /// Override the managed backup directory for this run
    #[arg(long, value_name = "DIR")]
    pub(super) dir: Option<PathBuf>,
    /// Write an uncompressed `.db` snapshot instead of Zstandard `.db.zst`
    #[arg(long)]
    pub(super) no_compress: bool,
    /// Skip GFS retention pruning after creating the backup
    #[arg(long)]
    pub(super) no_prune: bool,
    /// Also incrementally mirror `storage.media_dir` into `<backup_dir>/media`
    #[arg(long)]
    pub(super) include_media: bool,
}

#[derive(Subcommand, Debug, Clone, PartialEq, Eq)]
pub(super) enum BackupCommand {
    /// List managed backups and their GFS retention tiers
    List {
        /// Override the managed backup directory to inspect
        #[arg(long, value_name = "DIR")]
        dir: Option<PathBuf>,
    },
    /// Apply GFS retention pruning to managed backups
    Prune {
        /// Override the managed backup directory to prune
        #[arg(long, value_name = "DIR")]
        dir: Option<PathBuf>,
        /// Show which backups would be kept or pruned without deleting any files
        #[arg(long)]
        dry_run: bool,
    },
    /// Verify a `.db.zst` or `.db` backup archive's checksum, SQLite integrity, and foreign keys
    Verify {
        /// Path to the backup file to verify
        file: PathBuf,
    },
    /// Verify and restore a `.db.zst` or `.db` backup into `storage.database_path`
    Restore {
        /// Path to the backup file to restore
        file: PathBuf,
        /// Overwrite an existing database file (stop `roche serve` first!)
        #[arg(long)]
        force: bool,
    },
}

#[derive(Args, Debug, Clone, PartialEq, Eq)]
pub(super) struct MediaEntryArgs {
    /// Entry kind (`movie`, `album`, `book`, `tv`, `game`, `song`, `article`, `paper`, `video`, ...)
    pub(super) kind: String,
    /// Title, UUID, or external identifier
    pub(super) title: String,
    /// Release year
    #[arg(short, long)]
    pub(super) year: Option<i32>,
    /// Creator(s) (repeatable: `--creator "Frank Sinatra"`)
    #[arg(long = "creator", visible_alias = "by")]
    pub(super) creators: Vec<String>,
    /// Primary web/consumption URL
    #[arg(long)]
    pub(super) url: Option<String>,
    /// External identifiers as `scheme=value` (e.g. `--id spotify=3GmwKB1tgPZgXeRJZSm9WX`)
    #[arg(long = "id", value_name = "SCHEME=VALUE")]
    pub(super) identifiers: Vec<String>,
    /// Optional diary notes
    #[arg(long)]
    pub(super) notes: Option<String>,
}

impl MediaEntryArgs {
    pub(super) fn to_upsert_input(&self) -> anyhow::Result<UpsertEntryInput> {
        let parsed_kind = EntryKind::parse_flexible(&self.kind)?;
        let mut idents = Vec::with_capacity(self.identifiers.len());
        for raw in &self.identifiers {
            idents.push(CatalogService::parse_cli_identifier(raw)?);
        }
        Ok(UpsertEntryInput {
            id: None,
            kind: Some(parsed_kind),
            title: self.title.clone(),
            creators: self.creators.clone(),
            url: self.url.clone(),
            published_at: None,
            release_year: self.year,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            identifiers: idents,
            parent_collection_id: None,
            parent_position: None,
        })
    }
}

#[derive(Args, Debug, Clone, PartialEq, Eq)]
pub(super) struct RankArgs {
    /// Target collection slug or kind (e.g. `albums`, `movies`, `queue`, `sci_fi_canon`)
    pub(super) target: String,
    /// Rank the want-queue priority order for `target`
    #[arg(long)]
    pub(super) want: bool,
    /// Restrict ranking candidates to a specific media kind (e.g. `movie`, `book`, `video`)
    #[arg(long)]
    pub(super) kind: Option<String>,
    /// Maximum cluster size per round (2..=9)
    #[arg(short = 'k', long = "max-k", default_value_t = 5)]
    pub(super) max_k: usize,
    /// Maximum comparison rounds in this session (defaults to 50, or adaptive safety cap in `--focus` mode)
    #[arg(short = 'n', long = "max-iters")]
    pub(super) max_iters: Option<usize>,
    /// Seed clusters around a specific item (title, UUID, or external ID) until settled
    #[arg(long)]
    pub(super) focus: Option<String>,
    /// Seed clusters from the N most recently consumed items
    #[arg(long)]
    pub(super) recent: Option<usize>,
    /// Restrict universe to items matching creator substring
    #[arg(long)]
    pub(super) by: Option<String>,
    /// Restrict universe to children of a parent collection (title or UUID)
    #[arg(long)]
    pub(super) from: Option<String>,
}

#[derive(Subcommand, Debug, Clone, PartialEq, Eq)]
pub(super) enum DrawCommand {
    /// Display active collection draws (or a specific list's generator status)
    Status {
        /// Optional manual list slug or ID
        collection: Option<String>,
    },
    /// Enable random draws on a manual list (drawing an initial item if none is active)
    Enable {
        /// Manual list slug or ID
        collection: String,
    },
    /// Pause random draws on a manual list (preserving any active draw)
    Disable {
        /// Manual list slug or ID
        collection: String,
    },
    /// Open the active drawn item in the system browser
    Open {
        /// Optional manual list slug or ID (auto-selected if exactly one draw is active)
        collection: Option<String>,
    },
    /// Finish the active drawn item, run focused ranking, and draw the next item
    Finish {
        /// Optional manual list slug or ID (auto-selected if exactly one draw is active)
        collection: Option<String>,
        /// Optional notes
        #[arg(long)]
        notes: Option<String>,
        /// Skip the interactive ranking prompt after finishing
        #[arg(long)]
        no_rank: bool,
    },
    /// Abandon the active drawn item without ranking it and draw the next item
    Abandon {
        /// Optional manual list slug or ID (auto-selected if exactly one draw is active)
        collection: Option<String>,
        /// Optional notes on why it was abandoned
        #[arg(long)]
        notes: Option<String>,
    },
}

#[derive(ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum CliFeedType {
    Rss,
    Podcast,
    Youtube,
    Arxiv,
}

impl From<CliFeedType> for FeedType {
    fn from(value: CliFeedType) -> Self {
        match value {
            CliFeedType::Rss => Self::Rss,
            CliFeedType::Podcast => Self::Podcast,
            CliFeedType::Youtube => Self::Youtube,
            CliFeedType::Arxiv => Self::Arxiv,
        }
    }
}

#[derive(ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum CliSkipSilence {
    #[value(alias = "default")]
    Inherit,
    On,
    Off,
}

impl From<CliSkipSilence> for Option<bool> {
    fn from(value: CliSkipSilence) -> Self {
        match value {
            CliSkipSilence::Inherit => None,
            CliSkipSilence::On => Some(true),
            CliSkipSilence::Off => Some(false),
        }
    }
}

#[derive(ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
#[value(rename_all = "kebab-case")]
pub(super) enum CliVolumeBoost {
    #[value(alias = "inherit")]
    Default,
    Off,
    #[value(alias = "light_reduction")]
    LightReduction,
    #[value(alias = "heavy_reduction")]
    HeavyReduction,
    #[value(alias = "light_boost")]
    LightBoost,
    #[value(alias = "medium_boost")]
    MediumBoost,
    #[value(alias = "heavy_boost", alias = "high-boost", alias = "high_boost")]
    HeavyBoost,
}

impl From<CliVolumeBoost> for Option<VolumeBoost> {
    fn from(value: CliVolumeBoost) -> Self {
        match value {
            CliVolumeBoost::Default => None,
            CliVolumeBoost::Off => Some(VolumeBoost::Off),
            CliVolumeBoost::LightReduction => Some(VolumeBoost::LightReduction),
            CliVolumeBoost::HeavyReduction => Some(VolumeBoost::HeavyReduction),
            CliVolumeBoost::LightBoost => Some(VolumeBoost::LightBoost),
            CliVolumeBoost::MediumBoost => Some(VolumeBoost::MediumBoost),
            CliVolumeBoost::HeavyBoost => Some(VolumeBoost::HeavyBoost),
        }
    }
}

#[derive(ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
#[value(rename_all = "snake_case")]
pub(super) enum CliNewEpisodesAction {
    Inbox,
    #[value(alias = "queue-top")]
    QueueTop,
    #[value(alias = "queue-bottom")]
    QueueBottom,
}

impl From<CliNewEpisodesAction> for NewEpisodesAction {
    fn from(value: CliNewEpisodesAction) -> Self {
        match value {
            CliNewEpisodesAction::Inbox => Self::Inbox,
            CliNewEpisodesAction::QueueTop => Self::QueueTop,
            CliNewEpisodesAction::QueueBottom => Self::QueueBottom,
        }
    }
}

#[derive(Subcommand, Debug, Clone, PartialEq)]
#[expect(clippy::doc_markdown)]
pub(super) enum FeedCommand {
    /// List subscribed feeds (default when no subcommand is given)
    List {
        /// Filter by feed type
        #[arg(short = 't', long = "type", value_enum)]
        feed_type: Option<CliFeedType>,
        /// Show only active (non-paused) feeds
        #[arg(long)]
        active_only: bool,
        /// Emit machine-readable JSON output
        #[arg(long)]
        json: bool,
    },
    /// Subscribe to one or more RSS, podcast, YouTube (`@handle`, URL, `UC...`), or arXiv feeds
    #[command(visible_alias = "subscribe")]
    Add {
        /// Feed URLs, YouTube `@handles`, `UC...` channel IDs, video links, or arXiv categories
        #[arg(value_name = "SOURCE")]
        sources: Vec<String>,
        /// Read newline-separated sources from a file (or `-` for stdin; ignores blank lines and `#` comments)
        #[arg(short = 'f', long, value_name = "FILE")]
        file: Option<PathBuf>,
        /// Explicit feed type (auto-detected for podcasts, YouTube, and arXiv when omitted)
        #[arg(short = 't', long = "type", value_enum)]
        feed_type: Option<CliFeedType>,
        /// Custom feed title (only valid when adding a single feed)
        #[arg(long)]
        title: Option<String>,
        /// Optional feed description (only valid when adding a single feed)
        #[arg(long)]
        description: Option<String>,
        /// Include YouTube Shorts for newly added YouTube channels
        #[arg(long)]
        include_shorts: bool,
        /// Fetch full article HTML from the original web page for newly added RSS feeds
        #[arg(long)]
        fetch_full_content: bool,
        /// Hide newly added feed(s) from the global Inbox stream (still browsable on the feed page)
        #[arg(long, alias = "no-show-in-inbox")]
        hide_from_inbox: bool,
        /// Immediately poll newly added feed(s)
        #[arg(long)]
        poll: bool,
        /// Emit machine-readable JSON output
        #[arg(long)]
        json: bool,
    },
    /// Update settings on an existing feed subscription
    Update {
        /// Feed UUID, unique ID prefix, exact URL, or title
        target: String,
        /// Replace the feed URL (supports YouTube `@handle`/channel/video discovery)
        #[arg(long)]
        url: Option<String>,
        /// Rename the feed
        #[arg(long)]
        title: Option<String>,
        /// Switch feed type between `rss` and `podcast`
        #[arg(short = 't', long = "type", value_enum)]
        feed_type: Option<CliFeedType>,
        /// Poll interval in minutes
        #[arg(long)]
        poll_interval: Option<i64>,
        /// Resume polling this feed
        #[arg(long, conflicts_with = "pause")]
        active: bool,
        /// Pause polling this feed
        #[arg(long, conflicts_with = "active")]
        pause: bool,
        /// Include YouTube Shorts for this channel
        #[arg(long, conflicts_with = "no_include_shorts")]
        include_shorts: bool,
        /// Filter out YouTube Shorts for this channel
        #[arg(long, conflicts_with = "include_shorts")]
        no_include_shorts: bool,
        /// Fetch full article HTML from the original web page for this feed
        #[arg(long, conflicts_with = "no_fetch_full_content")]
        fetch_full_content: bool,
        /// Use only the feed's own content instead of fetching original web pages
        #[arg(long, conflicts_with = "fetch_full_content")]
        no_fetch_full_content: bool,
        /// Show this feed's items in the global Inbox stream
        #[arg(long, conflicts_with = "no_show_in_inbox")]
        show_in_inbox: bool,
        /// Hide this feed's items from the global Inbox stream (still browsable on the feed page)
        #[arg(long, alias = "hide-from-inbox", conflicts_with = "show_in_inbox")]
        no_show_in_inbox: bool,
        /// Per-podcast playback speed override (0.5..=3.5)
        #[arg(long, conflicts_with = "clear_playback_speed")]
        playback_speed: Option<f64>,
        /// Clear per-podcast playback speed override (inherit global default)
        #[arg(long, conflicts_with = "playback_speed")]
        clear_playback_speed: bool,
        /// Automatically download new podcast episodes for this feed
        #[arg(long, conflicts_with = "no_auto_download")]
        auto_download: bool,
        /// Disable automatic episode downloads for this feed
        #[arg(long, conflicts_with = "auto_download")]
        no_auto_download: bool,
        /// Seconds to skip at the start of each episode (0..=3600)
        #[arg(long)]
        skip_intro: Option<i64>,
        /// Seconds to skip at the end of each episode (0..=3600)
        #[arg(long)]
        skip_ending: Option<i64>,
        /// Per-podcast skip silence override (`inherit`, `on`, `off`)
        #[arg(long, value_enum)]
        skip_silence: Option<CliSkipSilence>,
        /// Per-podcast volume boost preset (`default`, `off`, `light-reduction`, `heavy-reduction`, `light-boost`, `medium-boost`, `heavy-boost`)
        #[arg(long, value_enum)]
        volume_boost: Option<CliVolumeBoost>,
        /// Action for newly published episodes (`inbox`, `queue_top`, `queue_bottom`)
        #[arg(long, value_enum)]
        new_episodes_action: Option<CliNewEpisodesAction>,
        /// Only include episodes matching this filter (empty to clear). Case-insensitive; separate keywords with spaces or commas, and wrap multi-word phrases in "quotes".
        #[arg(long)]
        include_filter: Option<String>,
        /// Exclude episodes matching this filter (empty to clear). Case-insensitive; separate keywords with spaces or commas, and wrap multi-word phrases in "quotes".
        #[arg(long)]
        exclude_filter: Option<String>,
        /// Minimum episode duration in seconds (1..=86400; 0 to clear)
        #[arg(long, conflicts_with = "clear_min_duration")]
        min_duration: Option<i64>,
        /// Clear minimum episode duration filter
        #[arg(long, conflicts_with = "min_duration")]
        clear_min_duration: bool,
        /// Immediately poll the updated feed
        #[arg(long)]
        poll: bool,
        /// Emit machine-readable JSON output
        #[arg(long)]
        json: bool,
    },
    /// Poll one feed or all active feeds immediately
    Refresh {
        /// Feed UUID, unique ID prefix, exact URL, or title (omit with `--all`)
        target: Option<String>,
        /// Refresh all active feeds
        #[arg(long, conflicts_with = "target")]
        all: bool,
        /// Emit machine-readable JSON output
        #[arg(long)]
        json: bool,
    },
    /// Backfill older videos from a YouTube channel or playlist feed
    Backfill {
        /// Feed UUID, unique ID prefix, exact URL, or title (omit with `--all`)
        target: Option<String>,
        /// Backfill all active YouTube feeds sequentially
        #[arg(long, conflicts_with = "target")]
        all: bool,
        /// Number of pages to fetch per feed (default: 1)
        #[arg(long, default_value_t = 1, value_name = "N", conflicts_with = "full")]
        pages: usize,
        /// Paginate all the way to the beginning of the channel or playlist (capped at 200 pages)
        #[arg(long, conflicts_with = "pages")]
        full: bool,
        /// Insert newly backfilled videos as dismissed so they do not flood Unread
        #[arg(long)]
        archive: bool,
        /// Emit machine-readable JSON output
        #[arg(long)]
        json: bool,
    },
    /// Fetch and store missing icons and channel avatars for subscribed feeds
    RefreshAvatars {
        /// Optional feed UUID, unique ID prefix, exact URL, or title (refreshes all feeds when omitted)
        target: Option<String>,
        /// Re-fetch and overwrite existing feed icons and channel avatars
        #[arg(long)]
        force: bool,
        /// Emit machine-readable JSON output
        #[arg(long)]
        json: bool,
    },
    /// Remove a feed subscription
    #[command(visible_aliases = ["rm", "delete"])]
    Remove {
        /// Feed UUID, unique ID prefix, exact URL, or title
        target: String,
    },
}
