package com.lladlam.melox.core.provider.netease

import android.content.Context
import com.lladlam.melox.core.model.SearchSong
import com.lladlam.melox.core.music.model.MusicPage
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.core.music.provider.MeloXMusicProviders
import com.lladlam.melox.core.music.provider.MusicCapability
import com.lladlam.melox.core.network.normalizeNeteaseSongQuery
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback
import kotlinx.coroutines.CancellationException

internal object LegacyNeteaseSearch {
    val binding = LegacyPluginPlayback.Binding(
        MusicSource.Netease, "org.melox.netease", Regex("[1-9][0-9]{0,18}"),
        setOf("ad43502e424a0c1218f22afb7a15fccef7d8ef8aad425cb3078d662a36210e19") + com.lladlam.melox.core.music.provider.ReviewedMigrationPackages.approved(MusicSource.Netease),
        preferenceSuffix = "legacy_search",
    )

    suspend fun search(context: Context, query: String, page: Int, pageSize: Int): MusicPage<SearchSong>? {
        binding.initialize(context)
        if (!binding.enabled.value) return null
        val registry = MeloXMusicProviders.create(context)
        val plugin = registry[binding.source] as? PluginMusicProvider ?: return null
        if (!binding.approved(plugin.archiveDigest) || !plugin.supports(MusicCapability.Search)) return null
        return try {
            val size = pageSize.coerceIn(1, 20)
            val result = plugin.searchSongs(normalizeNeteaseSongQuery(query), page, size)
            val songs = result.items.map(::legacySong)
            check(registry[binding.source] === plugin && binding.approved(plugin.archiveDigest))
            MusicPage(songs, result.page, result.pageSize, result.total, result.hasMore)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    internal fun legacySong(track: MusicTrack): SearchSong {
        fun numericId(source: SourceId, id: String): Long {
            require(source == binding.source && binding.accepts(id))
            return requireNotNull(id.toLongOrNull())
        }
        return SearchSong(
            id = numericId(track.id.sourceId, track.id.value),
            name = track.title,
            artists = track.artistText,
            album = track.album?.name.orEmpty(),
            albumId = track.album?.id?.let { numericId(it.sourceId, it.value) },
            artistId = track.artists.firstOrNull()?.id?.let { numericId(it.sourceId, it.value) },
            artworkUrl = track.artworkUrl,
            durationMs = track.durationMs ?: 0L,
            bestQuality = track.bestQuality,
            bestBitrate = track.bestBitrate,
        )
    }
}
