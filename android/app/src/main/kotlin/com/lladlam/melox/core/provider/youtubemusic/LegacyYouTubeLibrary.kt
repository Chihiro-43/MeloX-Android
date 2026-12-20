package com.lladlam.melox.core.provider.youtubemusic

import android.content.Context
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.music.provider.*
import com.lladlam.melox.core.plugin.PluginCapability
import com.lladlam.melox.core.plugin.PluginManifest
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.core.plugin.PluginPackageTrust
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** The host binds a single signed-in channel; no cookie, continuation token or channel secret goes to JS. */
internal object LegacyYouTubeLibrary {
    val binding = Binding(MusicSource.YouTubeMusic, "org.melox.youtube-music", Regex("[A-Za-z0-9_-]{1,256}"),
        ReviewedMigrationPackages.approved(MusicSource.YouTubeMusic), "legacy_channel_library")
    val methods = setOf("accountSummary", "userPlaylists", "savedAlbums", "followedArtists")
    fun isNativeLibraryMethod(manifest: PluginManifest, method: String): Boolean =
        manifest.sourceId == binding.source && PluginCapability.UserLibrary in manifest.capabilities && method in methods

    suspend fun <T : Any> read(context: Context, action: suspend PluginMusicProvider.(() -> Boolean) -> T?): T? {
        binding.initialize(context)
        val before = YouTubeSessionStore.read(context)
        if (!before.isLoggedIn || !binding.enabled.value) return null
        val revision = YouTubeSessionStore.revision.value
        val registry = MeloXMusicProviders.create(context)
        val plugin = registry[binding.source] as? PluginMusicProvider ?: return null
        if (!binding.approved(plugin.archiveDigest) || PluginCapability.UserLibrary !in plugin.manifest.capabilities) return null
        fun current() = registry[binding.source] === plugin && binding.approved(plugin.archiveDigest) &&
            YouTubeSessionStore.read(context) == before && YouTubeSessionStore.revision.value == revision
        return try {
            plugin.action(::current).also { check(current()) { "YouTube Music 频道已切换，请刷新" } }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            check(current()) { "YouTube Music 频道已切换，请刷新" }
            null
        }
    }

    suspend fun serve(context: Context, manifest: PluginManifest, archive: String, method: String,
        args: JSONArray, current: () -> Boolean): Any {
        binding.initialize(context)
        require(isNativeLibraryMethod(manifest, method) && manifest.authentication == null && binding.approved(archive)) { "PERMISSION_DENIED" }
        val before = YouTubeSessionStore.read(context)
        if (!before.isLoggedIn) {
            if (method == "accountSummary") return JSONObject.NULL
            error("LOGIN_REQUIRED")
        }
        val revision = YouTubeSessionStore.revision.value
        val provider = MeloXMusicProviders.create(context)[MusicSource.YouTubeMusic] as YouTubeMusicProvider
        fun checkChannel() {
            check(current() && binding.approved(archive) && YouTubeSessionStore.revision.value == revision &&
                YouTubeSessionStore.read(context) == before) { "CANCELLED" }
        }
        checkChannel()
        val result = if (method == "accountSummary") {
            require(args.length() == 0)
            val name = before.accountName.trim().take(512).ifBlank { "YouTube Music" }
            // ID is opaque and channel-scoped, not a persistent Google identifier.
            JSONObject().put("id", PluginPackageTrust.sha256(YouTubeSessionStore.authFingerprint(context).toByteArray()))
                .put("displayName", name)
        } else {
            require(args.length() == 2)
            val page = integer(args.get(0), 1..100)
            val size = integer(args.get(1), 1..100)
            when (method) {
                "userPlaylists" -> encode(provider.rawUserPlaylists(page, size)) { item -> JSONObject()
                    .put("id", item.id.value).put("title", item.title.take(1024)).put("artworkUrl", item.artworkUrl)
                    .put("creatorName", item.creatorName?.take(512)).put("trackCount", item.trackCount).put("isEditable", item.isEditable == true) }
                "savedAlbums" -> encode(provider.rawAlbums(page, size)) { item -> JSONObject()
                    .put("id", item.id.value).put("title", item.title.take(1024)).put("artworkUrl", item.artworkUrl)
                    .put("releaseDate", item.releaseDate).put("artists", JSONArray(item.artists.take(32).map {
                        JSONObject().put("name", it.name.take(512)).put("id", it.id?.value)
                    })) }
                "followedArtists" -> encode(provider.rawArtists(page, size)) { item -> JSONObject()
                    .put("id", item.id.value).put("name", item.name.take(512)).put("artworkUrl", item.artworkUrl) }
                else -> error("UNSUPPORTED_OPERATION")
            }
        }
        checkChannel()
        return result
    }
    internal fun integer(value: Any, range: IntRange): Int {
        require(value is Int && value in range) { "INVALID_ARGUMENT" }
        return value
    }
    private fun <T> encode(page: MusicPage<T>, row: (T) -> JSONObject) = JSONObject()
        .put("items", JSONArray(page.items.map(row))).put("page", page.page).put("pageSize", page.pageSize)
        .put("hasMore", page.hasMore).put("total", page.total)

    fun legacy(id: MusicResourceId): MusicResourceId {
        require(id.sourceId == binding.source && binding.accepts(id.value))
        return MusicResourceId(binding.legacy, id.value)
    }
}
