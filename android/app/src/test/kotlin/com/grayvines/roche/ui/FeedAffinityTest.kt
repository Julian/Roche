package com.grayvines.roche.ui

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.inbox.AFFINITY_HIGH_SCORE
import com.grayvines.roche.ui.inbox.AFFINITY_LEFT_BAR_WIDTH
import com.grayvines.roche.ui.inbox.AFFINITY_MIN_SCORE
import com.grayvines.roche.ui.inbox.AFFINITY_WARM_SCORE
import com.grayvines.roche.ui.inbox.FeedAffinity
import com.grayvines.roche.ui.inbox.FeedAffinityTier
import com.grayvines.roche.ui.inbox.buildFeedAffinityMap
import com.grayvines.roche.ui.inbox.buildInboxGridMetaAnnotated
import com.grayvines.roche.ui.inbox.computeAffinity
import com.grayvines.roche.ui.inbox.computeFeedAffinity
import com.grayvines.roche.ui.inbox.resolveAffinityBarColor
import com.grayvines.roche.ui.inbox.resolveAffinityFeedLabelColor
import com.grayvines.roche.ui.inbox.resolveAffinityFeedLabelWeight
import com.grayvines.roche.ui.inbox.resolveAffinityGridBorderColor
import com.grayvines.roche.ui.inbox.resolveAffinityUnreadDotColor
import com.grayvines.roche.ui.inbox.resolveAffinityWashColor
import com.grayvines.roche.ui.inbox.resolveInboxRowHighlight
import com.grayvines.roche.ui.theme.DarkRocheColors
import com.grayvines.roche.ui.theme.LightRocheColors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FeedAffinityTest {
    @Test
    fun `zero entries or zero consumed produces empty affinity`() {
        val noReads = computeFeedAffinity(consumedCount = 0, unreadCount = 5, entryCount = 5)
        assertEquals(FeedAffinity.Empty, noReads)
        assertFalse(noReads.hasVisualHint)
        assertNull(noReads.summary)

        val noEntries = computeFeedAffinity(consumedCount = 3, unreadCount = 0, entryCount = 0)
        assertEquals(FeedAffinity.Empty, noEntries)
    }

    @Test
    fun `small sample shrinkage keeps 1 of 1 and 2 of 2 neutral`() {
        val oneOfOne = computeFeedAffinity(consumedCount = 1, unreadCount = 1, entryCount = 2)
        assertEquals(1, oneOfOne.denominator)
        assertEquals(2, oneOfOne.entryCount)
        assertEquals(0.25f, oneOfOne.score, 1e-5f)
        assertEquals(0f, oneOfOne.intensity, 1e-5f)
        assertEquals(FeedAffinityTier.NONE, oneOfOne.tier)
        assertEquals("1 of 2 consumed (50%)", oneOfOne.summary)

        val twoOfTwo = computeFeedAffinity(consumedCount = 2, unreadCount = 1, entryCount = 3)
        assertEquals(2, twoOfTwo.denominator)
        assertEquals(0.4f, twoOfTwo.score, 1e-5f)
        assertEquals(0f, twoOfTwo.intensity, 1e-5f)
        assertEquals(FeedAffinityTier.NONE, twoOfTwo.tier)
        assertEquals("2 of 3 consumed (67%)", twoOfTwo.summary)
    }

    @Test
    fun `quiet feed score is not penalized when a single new entry arrives`() {
        val threeOfThree = computeFeedAffinity(consumedCount = 3, unreadCount = 1, entryCount = 4)
        assertEquals(3, threeOfThree.denominator)
        assertEquals(0.5f, threeOfThree.score, 1e-5f)
        assertTrue(threeOfThree.hasVisualHint)
        assertEquals(FeedAffinityTier.SUBTLE, threeOfThree.tier)
        assertEquals("3 of 4 consumed (75%)", threeOfThree.summary)
    }

    @Test
    fun `scales smoothly across none, warm, and high tiers`() {
        val halfRead = computeFeedAffinity(consumedCount = 10, unreadCount = 1, entryCount = 21)
        assertEquals(FeedAffinityTier.NONE, halfRead.tier)
        assertFalse(halfRead.hasVisualHint)
        assertEquals("10 of 21 consumed (48%)", halfRead.summary)

        val warm = computeFeedAffinity(consumedCount = 8, unreadCount = 1, entryCount = 11)
        assertEquals(FeedAffinityTier.WARM, warm.tier)
        assertTrue(warm.score >= AFFINITY_WARM_SCORE)
        assertTrue(warm.score < AFFINITY_HIGH_SCORE)
        assertEquals("8 of 11 consumed (73%)", warm.summary)

        val high = computeFeedAffinity(consumedCount = 18, unreadCount = 1, entryCount = 20)
        assertEquals(FeedAffinityTier.HIGH, high.tier)
        assertTrue(high.score >= AFFINITY_HIGH_SCORE)
        assertTrue(high.intensity <= 1f)
        assertEquals("18 of 20 consumed (90%)", high.summary)

        val maxed = computeFeedAffinity(consumedCount = 50, unreadCount = 0, entryCount = 50)
        assertEquals(1f, maxed.intensity, 1e-5f)
        assertEquals(FeedAffinityTier.HIGH, maxed.tier)
        assertEquals("50 of 50 consumed (100%)", maxed.summary)
    }

    @Test
    fun `handles exact tier boundaries, zero unread dismissed feeds, and large counts`() {
        val exactMin = computeFeedAffinity(consumedCount = 9, unreadCount = 0, entryCount = 17)
        assertEquals(17, exactMin.denominator)
        assertEquals(AFFINITY_MIN_SCORE, exactMin.score, 1e-5f)
        assertEquals(0f, exactMin.intensity, 1e-5f)
        assertEquals(FeedAffinityTier.NONE, exactMin.tier)

        val zeroUnreadDismissed =
            computeFeedAffinity(consumedCount = 6, unreadCount = 0, entryCount = 10)
        assertEquals(10, zeroUnreadDismissed.denominator)
        assertEquals(6f / 13f, zeroUnreadDismissed.score, 1e-5f)
        assertEquals(FeedAffinityTier.SUBTLE, zeroUnreadDismissed.tier)
        assertEquals("6 of 10 consumed (60%)", zeroUnreadDismissed.summary)

        val exactWarm = computeFeedAffinity(consumedCount = 59, unreadCount = 0, entryCount = 97)
        assertEquals(AFFINITY_WARM_SCORE, exactWarm.score, 1e-5f)
        assertEquals(FeedAffinityTier.WARM, exactWarm.tier)

        val exactHigh = computeFeedAffinity(consumedCount = 71, unreadCount = 0, entryCount = 97)
        assertEquals(AFFINITY_HIGH_SCORE, exactHigh.score, 1e-5f)
        assertEquals(FeedAffinityTier.HIGH, exactHigh.tier)

        val large = computeFeedAffinity(consumedCount = 1_200, unreadCount = 1, entryCount = 1_250)
        assertEquals(FeedAffinityTier.HIGH, large.tier)
        assertEquals("1,200 of 1,250 consumed (96%)", large.summary)
    }

    @Test
    fun `large ignored unread backlog lowers score and reports truthful totals`() {
        val ignored = computeFeedAffinity(consumedCount = 1, unreadCount = 40, entryCount = 41)
        assertEquals(40, ignored.denominator)
        assertFalse(ignored.hasVisualHint)
        assertEquals(FeedAffinityTier.NONE, ignored.tier)
        assertEquals("1 of 41 consumed (2%)", ignored.summary)
    }

    @Test
    fun `clamps stale, over-counted, and negative counts defensively`() {
        val overCount = computeFeedAffinity(consumedCount = 15, unreadCount = 99, entryCount = 10)
        assertEquals(10, overCount.consumedCount)
        assertEquals(10, overCount.entryCount)
        assertEquals(10, overCount.denominator)
        assertTrue(overCount.score <= 1f)
        assertEquals("10 of 10 consumed (100%)", overCount.summary)

        val unreadOver = computeFeedAffinity(consumedCount = 4, unreadCount = 25, entryCount = 5)
        assertEquals(4, unreadOver.denominator)
        assertEquals("4 of 5 consumed (80%)", unreadOver.summary)

        val negative = computeFeedAffinity(consumedCount = -3, unreadCount = -2, entryCount = 8)
        assertEquals(FeedAffinity.Empty, negative)
    }

    @Test
    fun `buildFeedAffinityMap indexes feeds with consumed history`() {
        val feeds =
            listOf(
                sampleFeed("silent", consumedCount = 0, unreadCount = 4, entryCount = 4),
                sampleFeed("quiet", consumedCount = 1, unreadCount = 1, entryCount = 2),
                sampleFeed("favorite", consumedCount = 12, unreadCount = 1, entryCount = 13),
            )

        val map = buildFeedAffinityMap(feeds)
        assertNull(map["silent"])
        assertEquals(FeedAffinityTier.NONE, map["quiet"]?.tier)
        assertEquals("1 of 2 consumed (50%)", map["quiet"]?.summary)
        assertEquals(FeedAffinityTier.HIGH, map["favorite"]?.tier)
        assertEquals("12 of 13 consumed (92%)", map["favorite"]?.summary)
        assertEquals(feeds[2].computeAffinity(), map["favorite"])
    }

    @Test
    fun `visual style resolvers preserve neutral baseline and scale cleanly`() {
        for (palette in listOf(DarkRocheColors, LightRocheColors)) {
            assertNull(resolveAffinityWashColor(palette, FeedAffinity.Empty))
            assertNull(resolveAffinityBarColor(palette, FeedAffinity.Empty))
            assertNull(resolveAffinityGridBorderColor(palette, FeedAffinity.Empty))
            assertNull(resolveAffinityFeedLabelColor(palette, FeedAffinityTier.NONE))
            assertNull(resolveAffinityFeedLabelColor(palette, FeedAffinityTier.SUBTLE))
            assertEquals(
                palette.textPrimary,
                resolveAffinityFeedLabelColor(palette, FeedAffinityTier.WARM),
            )
            assertEquals(
                palette.tierSGold,
                resolveAffinityFeedLabelColor(palette, FeedAffinityTier.HIGH),
            )
            assertNull(resolveAffinityFeedLabelWeight(FeedAffinityTier.SUBTLE))
            assertEquals(FontWeight.SemiBold, resolveAffinityFeedLabelWeight(FeedAffinityTier.WARM))
            assertEquals(FontWeight.SemiBold, resolveAffinityFeedLabelWeight(FeedAffinityTier.HIGH))
            assertEquals(
                palette.accentBlue,
                resolveAffinityUnreadDotColor(palette, FeedAffinityTier.WARM),
            )
            assertEquals(
                palette.tierSGold,
                resolveAffinityUnreadDotColor(palette, FeedAffinityTier.HIGH),
            )

            val high = computeFeedAffinity(consumedCount = 18, unreadCount = 1, entryCount = 20)
            val wash = resolveAffinityWashColor(palette, high)
            val bar = resolveAffinityBarColor(palette, high)
            val border = resolveAffinityGridBorderColor(palette, high)
            assertNotNull(wash)
            assertNotNull(bar)
            assertNotNull(border)
            assertTrue(wash!!.alpha in 0.02f..0.07f)
            assertTrue(bar!!.alpha in 0.24f..0.77f)
            assertNotEquals(palette.border, border)
            assertNotEquals(palette.tierSGold, border)
        }
    }

    @Test
    fun `playing and queued audio highlights take precedence over feed affinity`() {
        val high = computeFeedAffinity(consumedCount = 18, unreadCount = 1, entryCount = 20)

        val affinityHighlight =
            resolveInboxRowHighlight(
                colors = DarkRocheColors,
                isPlayingAudio = false,
                isQueuedNextAudio = false,
                feedAffinity = high,
            )
        assertEquals(DarkRocheColors.background, affinityHighlight.background)
        assertNotNull(affinityHighlight.washColor)
        assertNotNull(affinityHighlight.leftAccentColor)
        assertEquals(AFFINITY_LEFT_BAR_WIDTH, affinityHighlight.leftAccentWidth)

        val playingHighlight =
            resolveInboxRowHighlight(
                colors = DarkRocheColors,
                isPlayingAudio = true,
                isQueuedNextAudio = false,
                feedAffinity = high,
            )
        assertNull(playingHighlight.washColor)
        assertEquals(DarkRocheColors.accentBlue, playingHighlight.leftAccentColor)
        assertEquals(3.dp, playingHighlight.leftAccentWidth)

        val queuedHighlight =
            resolveInboxRowHighlight(
                colors = DarkRocheColors,
                isPlayingAudio = false,
                isQueuedNextAudio = true,
                feedAffinity = high,
            )
        assertNull(queuedHighlight.washColor)
        assertEquals(DarkRocheColors.accentVerdigris, queuedHighlight.leftAccentColor)
        assertEquals(3.dp, queuedHighlight.leftAccentWidth)
    }

    @Test
    fun `buildInboxGridMetaAnnotated styles only the leading feed title when shown`() {
        val entry =
            InboxEntry(
                id = "e1",
                title = "Essay",
                url = "https://editorial.example/1",
                feedId = "f1",
                feedTitle = "Editorial Essays",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                thumbnailMediaId = null,
                duration = null,
                publishedAt = "2026-12-20T12:00:00Z",
                createdAt = "2026-12-20T12:00:00Z",
                readAt = null,
                readProgress = 0.0,
                tags = emptyList(),
            )

        val styled =
            buildInboxGridMetaAnnotated(
                entry = entry,
                showChannelName = true,
                feedLabelColor = LightRocheColors.tierSGold,
                feedLabelWeight = FontWeight.SemiBold,
            )
        assertTrue(styled.text.startsWith("Editorial Essays · "))
        assertEquals(1, styled.spanStyles.size)
        val span = styled.spanStyles.single()
        assertEquals(0, span.start)
        assertEquals("Editorial Essays".length, span.end)
        assertEquals(LightRocheColors.tierSGold, span.item.color)
        assertEquals(FontWeight.SemiBold, span.item.fontWeight)

        val singleFeed =
            buildInboxGridMetaAnnotated(
                entry = entry,
                showChannelName = false,
                feedLabelColor = LightRocheColors.tierSGold,
                feedLabelWeight = FontWeight.SemiBold,
            )
        assertTrue(singleFeed.spanStyles.isEmpty())
    }

    private fun sampleFeed(
        id: String,
        consumedCount: Int,
        unreadCount: Int,
        entryCount: Int,
    ): FeedItem =
        FeedItem(
            id = id,
            title = id,
            url = "https://$id.example/feed.xml",
            siteUrl = null,
            feedType = FeedType.RSS,
            unreadCount = unreadCount,
            lastPolled = null,
            isActive = true,
            consumedCount = consumedCount,
            entryCount = entryCount,
        )
}
