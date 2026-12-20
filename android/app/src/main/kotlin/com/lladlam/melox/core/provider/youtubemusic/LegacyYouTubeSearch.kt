package com.lladlam.melox.core.provider.youtubemusic

import android.content.Context
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.music.provider.MeloXMusicProviders
import com.lladlam.melox.core.music.provider.MusicCapability
import com.lladlam.melox.core.plugin.PluginErrors
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class LegacyYouTubeSearch(private val context: Context) {
    private data class Scope(val revision: Long, val fingerprint: String, val locale: String)
    private data class Route(val scope: Scope, val plugin: PluginMusicProvider?)
    private val routes = LinkedHashMap<Pair<String, Int>, Route>(24, 0.75f, true)
    private val mutex = Mutex()

    suspend fun search(query: String, page: Int, size: Int, native: suspend () -> MusicPage<MusicTrack>): MusicPage<MusicTrack> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                binding.initialize(context)
                val keyword = query.trim()
                val key = keyword to size
                fun scope() = Scope(YouTubeSessionStore.revision.value, YouTubeSessionStore.authFingerprint(context),
                    context.resources.configuration.locales[0].toLanguageTag())
                val snapshot = scope()
                fun restart(cause: Throwable? = null): Nothing =
                    throw IOException("YouTube Music 搜索分页已失效，请从第一页重新搜索", cause)
                fun approved(): PluginMusicProvider? {
                    if (!binding.enabled.value || YouTubeSessionStore.read(context).isLoggedIn) return null
                    return (MeloXMusicProviders.create(context)[binding.source] as? PluginMusicProvider)?.takeIf {
                        binding.approved(it.archiveDigest) && it.supports(MusicCapability.Search)
                    }
                }
                suspend fun nativePage() = native().also { if (scope() != snapshot) restart() }
                suspend fun pluginPage(plugin: PluginMusicProvider): MusicPage<MusicTrack> {
                    fun current() = scope() == snapshot && approved() === plugin
                    if (!current()) restart()
                    return try {
                        val result = plugin.searchSongs(keyword, page, size, ::current)
                        if (!current()) restart()
                        result.copy(items = result.items.map(::legacyTrack))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (!current() || PluginErrors.code(failure) == "NOT_FOUND") restart(failure)
                        throw failure
                    }
                }
                if (keyword.isBlank() || page !in 1..100 || size !in 1..100) return@withLock nativePage()
                if (page > 1) {
                    val route = routes[key] ?: restart()
                    if (route.scope != snapshot) restart()
                    return@withLock route.plugin?.let { pluginPage(it) } ?: nativePage()
                }
                routes.remove(key)
                val plugin = if (keyword.length <= 1024) approved() else null
                val result = plugin?.let {
                    try {
                        pluginPage(it).takeIf { result -> result.items.isNotEmpty() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
                val chosen = result ?: nativePage()
                routes[key] = Route(snapshot, plugin.takeIf { result != null })
                if (routes.size > 24) routes.remove(routes.keys.first())
                chosen
            }
        }

    companion object {
        const val DIGEST = "f87e2b904c08389f3ff0f8fa9b8ad4e0493de088c82e903979eaa418c7403b92"
        val binding = Binding(MusicSource.YouTubeMusic, "org.melox.youtube-music", Regex("[A-Za-z0-9_-]{11}"),
            setOf(DIGEST) + com.lladlam.melox.core.music.provider.ReviewedMigrationPackages.approved(MusicSource.YouTubeMusic), "legacy_guest_search")
        private val browseId = Regex("[A-Za-z0-9_-]{1,160}")

        internal fun legacyTrack(track: MusicTrack): MusicTrack {
            require(track.id.sourceId == binding.source && binding.accepts(track.id.value))
            fun map(id: MusicResourceId): MusicResourceId {
                require(id.sourceId == binding.source && browseId.matches(id.value))
                return MusicResourceId(binding.legacy, id.value)
            }
            return track.copy(
                id = map(track.id),
                artists = track.artists.map { it.copy(id = it.id?.let(::map)) },
                album = track.album?.let { it.copy(id = it.id?.let(::map)) },
                availability = TrackAvailability.Playable,
                providerMetadata = ProviderTrackMetadata.YouTube(videoId = track.id.value),
                bestQuality = AudioQualityTier.High,
                bestBitrate = 256_000,
            )
        }
    }
}
