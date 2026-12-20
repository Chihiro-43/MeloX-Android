package com.lladlam.melox.core.provider.bilibili

import android.content.Context
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.MeloXMusicProviders
import com.lladlam.melox.core.music.provider.ReviewedMigrationPackages
import com.lladlam.melox.core.plugin.PluginCapability
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import kotlinx.coroutines.CancellationException

/** A plugin can produce search terms, never media associations or changes to the active queue. */
internal object LegacyBilibiliLyricLookup {
    val route = Binding(MusicSource.Bilibili, "org.melox.bilibili", Regex("BV[A-Za-z0-9]{10}:[1-9][0-9]{0,15}"),
        ReviewedMigrationPackages.approved(MusicSource.Bilibili), "legacy_lyric_lookup")
    suspend fun terms(context: Context, id: MusicResourceId, title: String, artist: String): List<BilibiliTitleCandidate>? {
        if (title.length !in 1..1024 || artist.length > 512 || !route.accepts(id.value) ||
            (id.sourceId.builtIn != route.legacy && id.sourceId != route.source)) return null
        route.initialize(context)
        if (!route.enabled.value) return null
        val registry = MeloXMusicProviders.create(context)
        val plugin = registry[route.source] as? PluginMusicProvider ?: return null
        if (!route.approved(plugin.archiveDigest) || PluginCapability.LyricLookup !in plugin.manifest.capabilities) return null
        fun current() = registry[route.source] === plugin && route.approved(plugin.archiveDigest)
        return try {
            plugin.lyricLookup(title, artist, ::current).map { (t, a) -> BilibiliTitleCandidate(t, a) }
                .filter { BilibiliLyricAlignment.normalize(it.title).isNotBlank() }
                .takeIf { current() && it.isNotEmpty() }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }
}
