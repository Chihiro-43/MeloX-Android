package com.lladlam.melox.core.provider.youtubemusic

import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeRankingTrackPagesTest {
    private fun song(id: String) = MusicTrack(MusicResourceId(MusicSource.YouTubeMusic, id), id, emptyList())

    @Test fun firstPageAdvertisesTheTailAndDoesNotLoseRepeatedPositions() = runBlocking {
        val pager = YouTubeRankingTrackPages()
        val rows = listOf(song("one"), song("two"), song("one"))
        val first = pager.page("chart", 1, 2) { rows }
        assertEquals(rows.take(2), first.items)
        assertTrue(first.hasMore)
        val last = pager.page("chart", 2, 2) { error("chart was fetched twice") }
        assertEquals(rows.drop(2), last.items)
        assertEquals(3L, last.total)
        assertFalse(last.hasMore)
    }

    @Test fun aNewRegionOrChartDoesNotReadAnotherChartsSnapshot() = runBlocking {
        val pager = YouTubeRankingTrackPages()
        pager.page("old", 1, 1) { listOf(song("a"), song("b")) }
        val next = pager.page("new", 2, 1) { listOf(song("c"), song("d")) }
        assertEquals(listOf(song("d")), next.items)
        assertFalse(next.hasMore)
    }
}
