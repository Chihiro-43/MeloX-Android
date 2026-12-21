package com.lladlam.melox.core.provider.netease

import com.lladlam.melox.core.model.SearchSong
import com.lladlam.melox.core.music.model.AudioQualityTier
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseFavoriteTracksTest {
    private fun row(id: Long) = SearchSong(id, "song", "A / B", "album", artworkUrl = null,
        durationMs = 15000L, bestQuality = AudioQualityTier.Lossless, bestBitrate = 1200000)

    @Test fun pluginMembershipIsSelectedAndLegacyTrackFieldsAreRetained() = runBlocking {
        val track = readNeteaseFavoriteTracks(
            pluginIds = { listOf(42L) },
            nativeIds = { error("unexpected native membership read") },
            details = { ids -> ids.map(::row) },
        ).single()
        assertEquals(MusicResourceId(MusicSource.Netease, "42"), track.id)
        assertEquals(ProviderTrackMetadata.Netease(42), track.providerMetadata)
        assertEquals(listOf("A", "B"), track.artists.map { it.name })
        assertEquals("album", track.album?.name)
        assertEquals(15000L, track.durationMs)
        assertEquals(AudioQualityTier.Lossless, track.bestQuality)
        assertEquals(1200000, track.bestBitrate)
    }

    @Test fun pluginCanReportAnAuthoritativelyEmptyCollection() = runBlocking {
        val tracks = readNeteaseFavoriteTracks(
            pluginIds = { emptyList() },
            nativeIds = { error("unexpected native membership read") },
            details = { error("no IDs to hydrate") },
        )
        assertTrue(tracks.isEmpty())
    }

    @Test fun noPluginUsesTheOriginalHundredItemBatchesAndLegacyOrdering() = runBlocking {
        val ids = (1L..105L).toList()
        val batches = mutableListOf<List<Long>>()
        val tracks = readNeteaseFavoriteTracks(
            pluginIds = { null },
            nativeIds = { ids },
            details = { batch -> batches += batch; batch.map(::row) },
        )
        assertEquals(ids.chunked(100), batches)
        assertEquals(ids.map(Long::toString), tracks.map { it.id.value })
    }
}
