package com.lladlam.melox.ui.discovery

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.provider.LocalAggregationCapability
import com.lladlam.melox.core.music.provider.MusicProviderRegistry
import kotlinx.coroutines.CancellationException

/** Home must not construct or substitute a provider when the legacy local source is unavailable. */
internal suspend fun localHomeTracks(registry: MusicProviderRegistry): List<MusicTrack> {
    val local = registry[MusicSource.Local] as? LocalAggregationCapability ?: return emptyList()
    return try {
        local.aggregationTracks(page = 1, pageSize = 1000).items.takeIf { tracks ->
            registry[MusicSource.Local] === local && tracks.all { it.id.sourceId.builtIn == MusicSource.Local }
        }.orEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList() // Other Home recommendations do not require a readable local index.
    }
}
