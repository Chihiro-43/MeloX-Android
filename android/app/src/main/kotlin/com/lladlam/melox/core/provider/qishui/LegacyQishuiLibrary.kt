package com.lladlam.melox.core.provider.qishui

import android.content.Context
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.music.provider.*
import com.lladlam.melox.core.plugin.PluginAccountVault
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object LegacyQishuiLibrary {
    val binding = Binding(MusicSource.Qishui, "org.melox.qishui", Regex("[1-9][0-9]{0,31}"),
        ReviewedMigrationPackages.approved(MusicSource.Qishui), "legacy_pc_library")
    fun eligible(session: QishuiSession) = session.ticket.isBlank() && session.sessionId.isNotBlank() && session.userId.isNotBlank()

    private suspend fun <T> read(context: Context?, session: () -> QishuiSession,
        fetch: suspend PluginMusicProvider.(MusicAccountSummary, () -> Boolean) -> T): T? {
        val app = context ?: return null
        binding.initialize(app)
        if (!binding.enabled.value) return null
        return withContext(Dispatchers.IO) {
            val legacy = session().takeIf(::eligible) ?: return@withContext null
            val registry = MeloXMusicProviders.create(app)
            val plugin = registry[binding.source] as? PluginMusicProvider ?: return@withContext null
            if (!binding.approved(plugin.archiveDigest) || !plugin.supports(MusicCapability.Library)) return@withContext null
            val vault = PluginAccountVault(app, binding.source)
            val stamp = vault.sessionStamp() ?: return@withContext null
            val lease = vault.lease(plugin.archiveDigest) ?: return@withContext null
            if (lease.linkedFingerprint == null || lease.policy != plugin.manifest.authentication || lease.token != legacy.sessionId)
                return@withContext null
            fun current() = lease.current() && legacy == session() && registry[binding.source] === plugin &&
                binding.approved(plugin.archiveDigest) && vault.sessionStamp() == stamp
            try {
                val profile = plugin.accountSummary(::current) ?: return@withContext null
                check(current())
                if (profile.id != legacy.userId) return@withContext null
                plugin.fetch(profile, ::current).also { check(current()) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                check(current()) { "汽水账号或插件已切换，请刷新" }
                null
            }
        }
    }
    suspend fun account(context: Context?, session: () -> QishuiSession) = read(context, session) { profile, _ ->
        MusicAccountSummary(binding.legacy, profile.id, profile.displayName, subtitle = profile.subtitle)
    }
    suspend fun playlists(context: Context?, session: () -> QishuiSession, page: Int, size: Int): MusicPage<MusicPlaylistSummary>? {
        if (page < 1 || size !in 1..100) return null
        return read(context, session) { _, guard ->
            val result = userPlaylists(page, size, guard)
            result.copy(items = result.items.map { row ->
                require(row.id.sourceId == binding.source && binding.accepts(row.id.value))
                row.copy(id = MusicResourceId(binding.legacy, row.id.value), isEditable = null)
            })
        }
    }
}
