package com.lladlam.melox.ui.player

import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.plugin.PluginTrackLink
import org.junit.Assert.*
import org.junit.Test

class SongActionPresentationTest {
    private fun id(source: MusicSource, value: String) = MusicResourceId(source, value)
    private fun render(identity: MusicResourceId, title: String = "Song", artists: List<String> = listOf("A", "B")) =
        songActionShareText(MusicTrack(identity, title, artists.map { MusicArtistRef(name = it) }), identity, "Untitled")

    @Test fun publicLinksExactlyMatchTheShareSheetForEveryBuiltIn() {
        val expected = mapOf(
            MusicSource.QQMusic to "https://y.qq.com/n/ryqq/songDetail/X",
            MusicSource.AppleMusic to "https://music.apple.com/song/X",
            MusicSource.Bilibili to "https://www.bilibili.com/video/X",
            MusicSource.Spotify to "https://open.spotify.com/track/X",
            MusicSource.YouTubeMusic to "https://music.youtube.com/watch?v=X",
            MusicSource.Qishui to "https://music.douyin.com/qishui/song/X",
            MusicSource.Kugou to null, MusicSource.KugouLite to null, MusicSource.Kuwo to null,
            MusicSource.Netease to null, MusicSource.Jellyfin to null, MusicSource.Local to null,
        )
        assertEquals(MusicSource.entries.toSet(), expected.keys)
        expected.forEach { (source, link) ->
            assertEquals("Song · A / B" + (link?.let { "\n$it" } ?: ""), render(id(source, "X")))
        }
    }

    @Test fun multipartAndTitleFormattingUseTheOriginalActionIdentity() {
        val identity = id(MusicSource.Bilibili, "BVabc:42:9")
        val other = MusicTrack(id(MusicSource.QQMusic, "99"), "", emptyList())
        assertEquals("Untitled\nhttps://www.bilibili.com/video/BVabc", songActionShareText(other, identity, "Untitled"))
        assertEquals("Untitled", render(id(MusicSource.Bilibili, ":23"), "  ", emptyList()))
        assertEquals("Song · 未知歌手", render(id(MusicSource.Local, "content://example/file"), artists = listOf("")))
    }

    @Test fun unregisteredAndDynamicSourcesNeverBorrowABuiltInPublicLink() {
        listOf("future_source", "plugin:org.melox.spotify").forEach { source ->
            val identity = MusicResourceId(requireNotNull(SourceId.parse(source)), "a &/中")
            val text = render(identity, "有 & 无", emptyList())
            assertTrue(text.startsWith("有 & 无\nmelox://plugin-track?"))
            val parsed = PluginTrackLink.parse(text.substringAfter('\n'))
            assertEquals(identity, parsed.id)
            assertEquals("有 & 无", parsed.title)
            assertSame(ProviderTrackMetadata.Empty, songActionFallbackMetadata(identity))
        }
    }

    @Test fun fallbackMetadataIsSpecificToTheHistoricSourceAndConversion() {
        MusicSource.entries.forEach { source ->
            val expected = when (source) {
                MusicSource.Kugou -> ProviderTrackMetadata.Kugou("42")
                MusicSource.Kuwo -> ProviderTrackMetadata.Kuwo(42)
                else -> ProviderTrackMetadata.Empty
            }
            assertEquals(expected, songActionFallbackMetadata(id(source, "42")))
        }
        assertEquals(ProviderTrackMetadata.Kuwo(0), songActionFallbackMetadata(id(MusicSource.Kuwo, "invalid")))
        assertEquals(ProviderTrackMetadata.Empty, songActionFallbackMetadata(id(MusicSource.KugouLite, "hash")))
    }
}
