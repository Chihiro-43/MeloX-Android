package com.lladlam.melox.core.music.provider

import android.content.Context
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.plugin.PluginAccountVault
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Private library bridge. Only explicit links may act on old records; imported accounts are separate. */
internal object LinkedPluginLibrary {
    private fun route(source: MusicSource, suffix: String) = Binding(source, "org.melox.$suffix",
        Regex("[A-Za-z0-9_-]{1,128}"), ReviewedMigrationPackages.approved(source), "legacy_linked_library")
    val routes = listOf(route(MusicSource.QQMusic, "qqmusic"), route(MusicSource.Kuwo, "kuwo"),
        route(MusicSource.Kugou, "kugou"), route(MusicSource.KugouLite, "kugou-lite"))

    private suspend fun <T> read(context: Context?, source: MusicSource, user: () -> String?,
        action: suspend PluginMusicProvider.(Binding, () -> Boolean) -> T): T? {
        val app = context ?: return null
        val binding = routes.firstOrNull { it.legacy == source } ?: return null
        binding.initialize(app)
        if (!binding.enabled.value) return null
        return withContext(Dispatchers.IO) {
            val account = user()?.takeIf { it.isNotBlank() } ?: return@withContext null
            val registry = MeloXMusicProviders.create(app)
            val plugin = registry[binding.source] as? PluginMusicProvider ?: return@withContext null
            if (!binding.approved(plugin.archiveDigest) || !plugin.supports(MusicCapability.Library)) return@withContext null
            val vault = PluginAccountVault(app, binding.source)
            val lease = vault.lease(plugin.archiveDigest) ?: return@withContext null
            if (lease.policy != plugin.manifest.authentication || lease.linkedFingerprint == null || lease.account.accountId != account)
                return@withContext null
            fun current() = registry[binding.source] === plugin && binding.approved(plugin.archiveDigest) &&
                vault.sessionStamp() == lease.selectionStamp && lease.current() && user() == account
            try {
                plugin.action(binding, ::current).also { check(current()) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                check(current()) { "账号或插件已更换，请刷新" }
                null
            }
        }
    }

    suspend fun playlists(context: Context?, source: MusicSource, page: Int, size: Int, user: () -> String?): MusicPage<MusicPlaylistSummary>? {
        if (page < 1 || size !in 1..200) return null
        val limit = if (source == MusicSource.Kuwo) 100 else 50
        return read(context, source, user) { binding, guard ->
            val result = pluginPageWindow(page, size, limit) { p, n -> userPlaylists(p, n, guard) }
            result.copy(items = result.items.map { row ->
                require(row.id.sourceId == binding.source && binding.accepts(row.id.value))
                row.copy(id = MusicResourceId(source, row.id.value), isEditable = null)
            })
        }
    }

    suspend fun kuwoDetail(context: Context, row: MusicPlaylistSummary, page: Int, size: Int, user: () -> String?): MusicPlaylistDetail? {
        if (page < 1 || size !in 1..100 || row.id.sourceId.builtIn != MusicSource.Kuwo) return null
        return read(context, MusicSource.Kuwo, user) { binding, guard ->
            require(binding.accepts(row.id.value))
            val result = playlistDetail(row.copy(id = MusicResourceId(binding.source, row.id.value)), page, size, guard)
            result.copy(summary = row, tracks = result.tracks.map {
                require(it.id.sourceId == binding.source)
                val mid = requireNotNull(it.id.value.toLongOrNull()?.takeIf { value -> value > 0L })
                it.copy(id = MusicResourceId(MusicSource.Kuwo, it.id.value), providerMetadata = ProviderTrackMetadata.Kuwo(mid),
                    album = it.album?.copy(id = null), artists = it.artists.map { artist -> artist.copy(id = null) })
            })
        }
    }
}
