package com.grayvines.roche.data.local

/**
 * Composite view uniting the 12 focused domain DAOs ([InboxDao], [InboxBatchDismissDao], [FeedDao],
 * [CatalogEntryDao], [CollectionDao], [DiaryDao], [SyncDao], [BoardDao], [ListStatusDao],
 * [SimulcastDao], [RebroadcastDao], and [FamiliarityDao]) for cross-table workflows and
 * repositories. Implemented via Kotlin interface delegation in [RocheDatabase.dao] so Room
 * generates code for each domain DAO once. Single-domain helpers (e.g. `CatalogDiaryLoader`,
 * `PersistedHlcClock`, `MergeRedirectIndex`, `EpComponentPersistence`) accept the narrow domain DAO
 * directly.
 */
interface RocheDao :
    InboxDao,
    InboxBatchDismissDao,
    FeedDao,
    CatalogEntryDao,
    CollectionDao,
    DiaryDao,
    SyncDao,
    BoardDao,
    ListStatusDao,
    SimulcastDao,
    RebroadcastDao,
    FamiliarityDao
