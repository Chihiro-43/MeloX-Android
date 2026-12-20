package com.lladlam.melox.core.provider.qqmusic

import android.content.Context
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import com.lladlam.melox.core.music.model.MusicPage
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.MeloXMusicProviders
import com.lladlam.melox.core.music.provider.MusicCapability
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback
import kotlinx.coroutines.CancellationException

internal object LegacyQQMusicCatalog {
    val binding = LegacyPluginPlayback.Binding(
        MusicSource.QQMusic, "org.melox.qqmusic", Regex("[A-Za-z0-9]{1,40}"),
        setOf(
            "8fb0fce61acfe4b6f92481ad9a83e135636a355d073131751164b5346f34aeb2",
            "4edd7307c58f280d57e304b0a77abd04e2a7a3dba72d67fa6128305b0fac8c4c",
        ) + com.lladlam.melox.core.music.provider.ReviewedMigrationPackages.approved(MusicSource.QQMusic),
        preferenceSuffix = "legacy_catalog_search",
    )

    suspend fun <T> search(
        context: Context?,
        capability: MusicCapability,
        page: Int,
        pageSize: Int,
        fetch: suspend (PluginMusicProvider, Int, Int) -> MusicPage<T>,
        remap: (T, (MusicResourceId) -> MusicResourceId) -> T,
    ): MusicPage<T>? {
        if (context == null) return null
        binding.initialize(context)
        if (!binding.enabled.value) return null
        val registry = MeloXMusicProviders.create(context)
        val plugin = registry[binding.source] as? PluginMusicProvider ?: return null
        fun isCurrent() = registry[binding.source] === plugin && binding.approved(plugin.archiveDigest)
        if (!isCurrent() || !plugin.supports(capability)) return null
        return try {
            val result = readPage(page.coerceAtLeast(1), pageSize.coerceIn(1, 50)) { index, size ->
                check(isCurrent())
                fetch(plugin, index, size)
            }
            val rows = result.items.map { row -> remap(row, ::legacyId) }
            check(isCurrent())
            result.copy(items = rows)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    internal fun legacyTrack(track: MusicTrack): MusicTrack {
        val id = legacyId(track.id)
        val media = track.albumTrackId?.also { require(binding.accepts(it)) }
        return track.copy(id = id, artists = track.artists.map { it.copy(id = it.id?.let(::legacyId)) },
            album = track.album?.let { it.copy(id = it.id?.let(::legacyId)) }, albumTrackId = null,
            providerMetadata = ProviderTrackMetadata.QQMusic(id.value, media))
    }

    private fun legacyId(id: MusicResourceId): MusicResourceId {
        require(id.sourceId == binding.source && binding.accepts(id.value))
        return MusicResourceId(binding.legacy, id.value)
    }

    /** Reassemble the requested window when the release caps each upstream request at 20. */
    internal suspend fun <T> readPage(page: Int, size: Int, fetch: suspend (Int, Int) -> MusicPage<T>): MusicPage<T> {
        val start = (page.toLong() - 1) * size
        val end = start + size
        val chunk = minOf(size, 20)
        var index = start / chunk + 1
        require((end - 1) / chunk + 1 <= Int.MAX_VALUE)
        val rows = mutableListOf<T>()
        var total: Long? = null
        var hasMore = false
        while ((index - 1) * chunk < end) {
            val result = fetch(index.toInt(), chunk)
            check(total == null || result.total == total)
            total = result.total
            check(!result.hasMore || result.items.size == chunk)
            val offset = (index - 1) * chunk
            rows += result.items.drop((start - offset).coerceAtLeast(0).toInt()).take(size - rows.size)
            hasMore = result.hasMore || offset + result.items.size > end
            if (!result.hasMore) break
            index++
        }
        return MusicPage(rows, page, size, total, hasMore)
    }
}
