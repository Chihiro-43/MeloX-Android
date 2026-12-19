package com.lladlam.melox.core.music.provider

import android.content.Context
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.network.MeloXHttpClient
import okhttp3.OkHttpClient

/** Creates provider instances that all read their authentication state locally. */
object MeloXMusicProviders {
    private val dynamicProviders = DynamicMusicProviders()
    @Volatile
    private var sharedRegistry: MusicProviderRegistry? = null

    fun create(
        context: Context,
        httpClient: OkHttpClient = MeloXHttpClient.shared,
    ): MusicProviderRegistry {
        val appContext = context.applicationContext
        if (httpClient !== MeloXHttpClient.shared) return buildRegistry(appContext, httpClient)
        return sharedRegistry ?: synchronized(this) {
            sharedRegistry ?: buildRegistry(appContext, httpClient).also { sharedRegistry = it }
        }
    }

    /** Registry reserved for URL resolution and quality probing. */
    fun createPlayback(
        context: Context,
        httpClient: OkHttpClient = MeloXHttpClient.shared,
    ): MusicProviderRegistry = buildRegistry(context.applicationContext, httpClient, forPlayback = true)

    private fun buildRegistry(
        context: Context,
        httpClient: OkHttpClient,
        forPlayback: Boolean = false,
    ): MusicProviderRegistry {
        lateinit var registry: MusicProviderRegistry
        val factories = LegacyProviderFactories.create(context, httpClient, forPlayback) {
            registry.providers.filterNot { it.sourceId.builtIn == MusicSource.Spotify }
        }
        registry = MusicProviderRegistry(
            providers = emptyList(),
            factories = factories,
            dynamic = dynamicProviders,
            awaitDynamicReady = { com.lladlam.melox.core.plugin.MeloXPlugins.awaitRestored() },
            playbackCacheScopes = if (forPlayback) LegacyProviderFactories.playbackCacheScopes(context) else emptyMap(),
        )
        return registry
    }
}
