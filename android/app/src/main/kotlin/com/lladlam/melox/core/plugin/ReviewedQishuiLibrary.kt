package com.lladlam.melox.core.plugin

import android.content.Context
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.music.provider.ReviewedMigrationPackages
import com.lladlam.melox.core.provider.qishui.QishuiCarClient
import com.lladlam.melox.core.provider.qishui.QishuiSession
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import org.json.JSONArray
import org.json.JSONObject

/** Fixed native reads for the selected car account. No ticket, upstream cursor, or owner is accepted from JS. */
internal class ReviewedQishuiLibrary(private val context: Context, private val manifest: PluginManifest,
    private val archive: String, private val running: () -> Boolean) {
    companion object {
        val binding = Binding(MusicSource.Qishui, "org.melox.qishui", Regex("[1-9][0-9]{0,31}"),
            ReviewedMigrationPackages.approved(MusicSource.Qishui), "legacy_car_library")
        val methods = setOf("accountSummary", "authenticationStatus", "userPlaylists", "playlistDetail")
    }

    private class Window(val session: QishuiSession, val stamp: String?, val client: QishuiCarClient)
    private val vault = PluginAccountVault(context, manifest.sourceId)
    private var window: Window? = null

    fun currentSession(): QishuiSession? {
        binding.initialize(context)
        if (!running() || !binding.approved(archive) || !ReviewedQishuiMedia.authorized(manifest, archive) ||
            PluginCapability.UserLibrary !in manifest.capabilities) return null
        return ReviewedQishuiMedia.activeSession(context, vault.selected())
    }

    @Synchronized
    private fun client(before: QishuiSession): QishuiCarClient {
        val stamp = vault.sessionStamp()
        window?.takeIf { it.session == before && it.stamp == stamp }?.let { return it.client }
        fun pinned(): QishuiSession {
            check(vault.sessionStamp() == stamp && currentSession() == before) { "CANCELLED" }
            return before
        }
        val transport = com.lladlam.melox.core.network.MeloXHttpClient.shared.newBuilder()
            .followRedirects(false).followSslRedirects(false).build()
        // No Context here: an invocation holding the worker gate must not call an offline worker recursively.
        return QishuiCarClient(::pinned, { before.carDeviceId }, httpClient = transport).also { window = Window(before, stamp, it) }
    }

    suspend fun serve(before: QishuiSession, method: String, args: JSONArray, current: () -> Boolean): JSONObject {
        fun checkCurrent() = check(current() && currentSession() == before) { "CANCELLED" }
        checkCurrent()
        val result = when (method) {
            "accountSummary", "authenticationStatus" -> {
                require(args.length() == 0)
                val account = JSONObject().put("id", PluginPackageTrust.sha256("qishui-car\n${before.userId}".toByteArray()))
                    .put("displayName", before.nickname.trim().take(512).ifBlank { "汽水音乐用户" })
                    .put("subtitle", "汽水音乐车机")
                if (method == "accountSummary") account else JSONObject().put("type", "signedIn").put("account", account)
            }
            "userPlaylists" -> {
                require(args.length() == 2)
                val page = integer(args.get(0), 1..100)
                val size = integer(args.get(1), 1..100)
                val result = client(before).userPlaylists(page, size)
                encodePage(page, size, result.total, result.hasMore, result.items.map(::playlist))
            }
            "playlistDetail" -> {
                require(args.length() == 3)
                val id = args.get(0) as? String ?: error("INVALID_ARGUMENT")
                require(binding.accepts(id))
                val page = integer(args.get(1), 1..100)
                val size = integer(args.get(2), 1..100)
                val car = client(before)
                // Load the account's collection index (cached per ticket) to resolve owners natively.
                car.userPlaylists(1, 1)
                checkCurrent()
                val detail = car.playlistDetail(MusicPlaylistSummary(MusicResourceId(MusicSource.Qishui, id), "歌单"), page, size)
                JSONObject().put("summary", playlist(detail.summary)).put("tracks",
                    encodePage(page, size, detail.total, detail.hasMore == true, detail.tracks.map(::track)))
            }
            else -> error("UNSUPPORTED_OPERATION")
        }
        checkCurrent()
        return result
    }

    private fun integer(value: Any, range: IntRange): Int {
        require(value is Int && value in range) { "INVALID_ARGUMENT" }
        return value
    }

    private fun encodePage(page: Int, size: Int, total: Long?, more: Boolean, rows: List<JSONObject>) = JSONObject()
        .put("page", page).put("pageSize", size).put("total", total).put("hasMore", more).put("items", JSONArray(rows))

    private fun safeText(value: String?, max: Int = 1024) = value?.trim()?.take(max)?.takeIf(String::isNotBlank)
    private fun approvedArt(raw: String?) = raw?.takeIf {
        // Keep only artwork already allowed by the declared exact domains; no new CDN credentials.
        runCatching { PluginArtwork.wrap(manifest, it) }.isSuccess
    }

    private fun playlist(item: MusicPlaylistSummary): JSONObject {
        require(item.id.sourceId.builtIn == MusicSource.Qishui && binding.accepts(item.id.value))
        return JSONObject().put("id", item.id.value).put("title", safeText(item.title) ?: "歌单")
            .put("creatorName", safeText(item.creatorName)).put("trackCount", item.trackCount?.takeIf { it >= 0 })
            .put("artworkUrl", approvedArt(item.artworkUrl))
            .put("description", safeText(item.description, 4096)).put("isEditable", false)
    }

    private fun track(item: MusicTrack): JSONObject {
        require(item.id.sourceId.builtIn == MusicSource.Qishui && binding.accepts(item.id.value))
        return JSONObject().put("id", item.id.value).put("title", safeText(item.title) ?: "未知歌曲")
            .put("artists", JSONArray(item.artists.ifEmpty { listOf(MusicArtistRef(name = "未知艺人")) }.take(32).map { artist ->
                JSONObject().put("name", safeText(artist.name, 512) ?: "未知艺人")
                    .put("id", artist.id?.value?.takeIf(binding::accepts))
            })).put("album", item.album?.let { album -> safeText(album.name)?.let { name ->
                JSONObject().put("name", name).put("id", album.id?.value?.takeIf(binding::accepts))
                    .put("artworkUrl", approvedArt(album.artworkUrl))
            } }).put("artworkUrl", approvedArt(item.artworkUrl))
            .put("durationMs", item.durationMs?.takeIf { it in 1..86_400_000L })
            .put("availability", item.availability.name.replaceFirstChar { it.lowercaseChar() })
            .put("bestQuality", item.bestQuality?.name?.replaceFirstChar { it.lowercaseChar() })
    }
}
