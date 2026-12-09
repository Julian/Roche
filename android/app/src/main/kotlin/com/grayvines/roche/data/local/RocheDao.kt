package com.grayvines.roche.data.local

/**
 * Composite view uniting the 7 focused domain DAOs ([InboxDao], [FeedDao], [CatalogEntryDao],
 * [CollectionDao], [DiaryDao], [SyncDao], and [BoardDao]) for cross-table workflows. Implemented
 * via Kotlin interface delegation in [RocheDatabase.dao] so Room only generates code for the 7
 * focused DAOs once. Prefer injecting the narrowest domain DAO directly whenever a collaborator
 * operates on a single domain.
 */
interface RocheDao :
    InboxDao, FeedDao, CatalogEntryDao, CollectionDao, DiaryDao, SyncDao, BoardDao, ListStatusDao
