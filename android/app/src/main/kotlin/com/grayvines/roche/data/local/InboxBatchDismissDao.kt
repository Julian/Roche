package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Query

private const val BATCH_DISMISS_SQL_MODE_ALL = "all"

@Dao
interface InboxBatchDismissDao {
    @Query(VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getVisibleUnreadAllFormatBatchDismissSummary(
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getVisibleUnreadFormattedBatchDismissSummary(
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    suspend fun getVisibleUnreadBatchDismissSummary(
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getVisibleUnreadAllFormatBatchDismissSummary(cutoff7dIso, cutoff30dIso)
        } else {
            getVisibleUnreadFormattedBatchDismissSummary(formatMode, cutoff7dIso, cutoff30dIso)
        }

    @Query(VISIBLE_STARRED_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getVisibleStarredAllFormatBatchDismissSummary(
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(VISIBLE_STARRED_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getVisibleStarredFormattedBatchDismissSummary(
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    suspend fun getVisibleStarredBatchDismissSummary(
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getVisibleStarredAllFormatBatchDismissSummary(cutoff7dIso, cutoff30dIso)
        } else {
            getVisibleStarredFormattedBatchDismissSummary(formatMode, cutoff7dIso, cutoff30dIso)
        }

    @Query(FEED_SCOPED_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getFeedScopedAllFormatBatchDismissSummary(
        feedId: String,
        starredOnly: Boolean,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(FEED_SCOPED_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getFeedScopedFormattedBatchDismissSummary(
        feedId: String,
        starredOnly: Boolean,
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    suspend fun getFeedScopedBatchDismissSummary(
        feedId: String,
        starredOnly: Boolean = false,
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getFeedScopedAllFormatBatchDismissSummary(
                feedId = feedId,
                starredOnly = starredOnly,
                cutoff7dIso = cutoff7dIso,
                cutoff30dIso = cutoff30dIso,
            )
        } else {
            getFeedScopedFormattedBatchDismissSummary(
                feedId = feedId,
                starredOnly = starredOnly,
                formatMode = formatMode,
                cutoff7dIso = cutoff7dIso,
                cutoff30dIso = cutoff30dIso,
            )
        }

    @Query(TAG_SCOPED_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getTagScopedAllFormatBatchDismissSummary(
        tagName: String,
        starredOnly: Boolean,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(TAG_SCOPED_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getTagScopedFormattedBatchDismissSummary(
        tagName: String,
        starredOnly: Boolean,
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    suspend fun getTagScopedBatchDismissSummary(
        tagName: String,
        starredOnly: Boolean = false,
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getTagScopedAllFormatBatchDismissSummary(
                tagName = tagName,
                starredOnly = starredOnly,
                cutoff7dIso = cutoff7dIso,
                cutoff30dIso = cutoff30dIso,
            )
        } else {
            getTagScopedFormattedBatchDismissSummary(
                tagName = tagName,
                starredOnly = starredOnly,
                formatMode = formatMode,
                cutoff7dIso = cutoff7dIso,
                cutoff30dIso = cutoff30dIso,
            )
        }

    @Query(BATCH_DISMISSIBLE_UNREAD_ALL_FORMAT_IDS_SQL)
    suspend fun getBatchDismissibleUnreadAllFormatIds(
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    @Query(BATCH_DISMISSIBLE_UNREAD_INBOX_IDS_SQL)
    suspend fun getBatchDismissibleUnreadFormattedIds(
        formatMode: String,
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    suspend fun getBatchDismissibleUnreadInboxIds(
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoffIso: String? = null,
        limit: Int,
    ): List<String> =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getBatchDismissibleUnreadAllFormatIds(cutoffIso, limit)
        } else {
            getBatchDismissibleUnreadFormattedIds(formatMode, cutoffIso, limit)
        }

    @Query(BATCH_DISMISSIBLE_STARRED_ALL_FORMAT_IDS_SQL)
    suspend fun getBatchDismissibleStarredAllFormatIds(
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    @Query(BATCH_DISMISSIBLE_STARRED_INBOX_IDS_SQL)
    suspend fun getBatchDismissibleStarredFormattedIds(
        formatMode: String,
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    suspend fun getBatchDismissibleStarredInboxIds(
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoffIso: String? = null,
        limit: Int,
    ): List<String> =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getBatchDismissibleStarredAllFormatIds(cutoffIso, limit)
        } else {
            getBatchDismissibleStarredFormattedIds(formatMode, cutoffIso, limit)
        }

    @Query(FEED_SCOPED_BATCH_DISMISSIBLE_ALL_FORMAT_IDS_SQL)
    suspend fun getFeedScopedBatchDismissibleAllFormatIds(
        feedId: String,
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    @Query(FEED_SCOPED_BATCH_DISMISSIBLE_IDS_SQL)
    suspend fun getFeedScopedBatchDismissibleFormattedIds(
        feedId: String,
        formatMode: String,
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    suspend fun getFeedScopedBatchDismissibleIds(
        feedId: String,
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoffIso: String? = null,
        limit: Int,
    ): List<String> =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getFeedScopedBatchDismissibleAllFormatIds(feedId, cutoffIso, limit)
        } else {
            getFeedScopedBatchDismissibleFormattedIds(feedId, formatMode, cutoffIso, limit)
        }

    @Query(TAG_SCOPED_BATCH_DISMISSIBLE_ALL_FORMAT_IDS_SQL)
    suspend fun getTagScopedBatchDismissibleAllFormatIds(
        tagName: String,
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    @Query(TAG_SCOPED_BATCH_DISMISSIBLE_IDS_SQL)
    suspend fun getTagScopedBatchDismissibleFormattedIds(
        tagName: String,
        formatMode: String,
        cutoffIso: String?,
        limit: Int,
    ): List<String>

    suspend fun getTagScopedBatchDismissibleIds(
        tagName: String,
        formatMode: String = BATCH_DISMISS_SQL_MODE_ALL,
        cutoffIso: String? = null,
        limit: Int,
    ): List<String> =
        if (formatMode == BATCH_DISMISS_SQL_MODE_ALL) {
            getTagScopedBatchDismissibleAllFormatIds(tagName, cutoffIso, limit)
        } else {
            getTagScopedBatchDismissibleFormattedIds(tagName, formatMode, cutoffIso, limit)
        }
}
