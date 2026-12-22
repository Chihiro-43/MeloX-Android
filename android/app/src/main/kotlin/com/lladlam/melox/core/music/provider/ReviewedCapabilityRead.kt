package com.lladlam.melox.core.music.provider

import android.content.Context
import com.lladlam.melox.core.plugin.PluginCapability
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding

/** Guest/pure reads only. Private library reads additionally need their account/server lease. */
internal suspend fun <T> reviewedCapabilityRead(context: Context, route: Binding, capability: PluginCapability,
    read: suspend PluginMusicProvider.(() -> Boolean) -> T): SelectedCatalogRead<T> {
    route.initialize(context)
    if (!route.enabled.value) return SelectedCatalogRead.NotSelected
    val registry = MeloXMusicProviders.create(context)
    val plugin = registry[route.source] as? PluginMusicProvider ?: return SelectedCatalogRead.Failed
    if (!route.approved(plugin.archiveDigest) || capability !in plugin.manifest.capabilities) return SelectedCatalogRead.Failed
    fun current() = registry[route.source] === plugin && route.approved(plugin.archiveDigest)
    return selectedCatalogRead(::current) { plugin.read(::current) }
}
