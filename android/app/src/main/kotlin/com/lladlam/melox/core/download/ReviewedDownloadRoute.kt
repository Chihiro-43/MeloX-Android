package com.lladlam.melox.core.download

import android.content.Context
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.music.provider.*
import com.lladlam.melox.core.plugin.PluginAccountVault
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.core.provider.bilibili.BilibiliDirectedTrafficPolicy
import com.lladlam.melox.core.provider.bilibili.BilibiliPlaybackAssociationStore
import com.lladlam.melox.core.provider.bilibili.BilibiliSessionStore
import com.lladlam.melox.core.provider.kugou.KugouSessionStore
import com.lladlam.melox.core.provider.kuwo.KuwoSessionStore
import com.lladlam.melox.core.provider.qishui.QishuiSessionStore
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding
import kotlinx.coroutines.CancellationException

/** Only transport changes; the task, downloaded track and lyrics keep their original identities. */
internal data class ReviewedDownloadRoute(
    val provider: PluginMusicProvider,
    val resolution: PlaybackResolution.Playable,
    val current: () -> Boolean,
)

internal object ReviewedMediaRoutes {
    private fun binding(source: MusicSource, suffix: String, pattern: String) = Binding(source, "org.melox.$suffix",
        Regex(pattern), ReviewedMigrationPackages.approved(source), "legacy_downloads")
    val bindings = listOf(
        binding(MusicSource.Netease, "netease", "[1-9][0-9]{0,18}"),
        binding(MusicSource.QQMusic, "qqmusic", "[A-Za-z0-9]{1,64}"),
        binding(MusicSource.Kugou, "kugou", "[A-Fa-f0-9]{32}"),
        binding(MusicSource.KugouLite, "kugou-lite", "[A-Fa-f0-9]{32}"),
        binding(MusicSource.Kuwo, "kuwo", "[1-9][0-9]{0,19}"),
        binding(MusicSource.Qishui, "qishui", "[1-9][0-9]{0,31}"),
        binding(MusicSource.Bilibili, "bilibili", "BV[A-Za-z0-9]{10}:[1-9][0-9]{0,15}"),
    )

    internal fun mapped(route: Binding, track: MusicTrack): MusicTrack? {
        if (route.legacy != track.id.sourceId.builtIn || !route.accepts(track.id.value) ||
            track.availability != TrackAvailability.Playable && track.availability != TrackAvailability.Unknown) return null
        val extra = when (val meta = track.providerMetadata) {
            is ProviderTrackMetadata.QQMusic -> {
                if (route.legacy != MusicSource.QQMusic || meta.songMid != track.id.value) return null
                meta.mediaMid?.takeIf(route::accepts)
            }
            is ProviderTrackMetadata.Kugou -> {
                if (route.legacy !in setOf(MusicSource.Kugou, MusicSource.KugouLite) || !track.id.value.equals(meta.hash, true)) return null
                meta.albumAudioId?.takeIf { it > 0 }?.toString()
            }
            is ProviderTrackMetadata.Bilibili -> {
                if (route.legacy != MusicSource.Bilibili || track.id.value != "${meta.bvid}:${meta.cid}") return null
                null
            }
            else -> null
        }
        return track.copy(id = MusicResourceId(route.source, track.id.value), albumTrackId = extra)
    }

    /** Stable task identity, not an authorization grant. Never persist raw session data. */
    fun taskScope(context: Context, source: MusicSource): String? {
        val route = bindings.firstOrNull { it.legacy == source }
        val identity = when (source) {
            MusicSource.Netease -> com.lladlam.melox.core.account.NeteaseSessionStore.parseCookie(
                PlaybackAccountStore.neteaseCookie(context))["MUSIC_U"].orEmpty()
            MusicSource.QQMusic -> PlaybackAccountStore.qqSession(context).let { "${it.uin}:${it.musicKey}" }
            MusicSource.Kugou -> PlaybackAccountStore.kugouSession(context).let { "${it.userId}:${it.token}" }
            MusicSource.KugouLite -> KugouSessionStore.readLite(context).let { "${it.userId}:${it.token}" }
            MusicSource.Kuwo -> com.lladlam.melox.core.provider.kuwo.KuwoProviderRegistration.playbackSession(context).let { "${it.userId}:${it.token}" }
            MusicSource.Qishui -> QishuiSessionStore.read(context).let { "${it.userId}:${it.sessionId}:${it.ticket}:${it.cookie}" }
            MusicSource.Bilibili -> BilibiliSessionStore.read(context).let {
                "${it.userId}:${it.sessData}:${BilibiliPlaybackAssociationStore.revision(context)}:${BilibiliDirectedTrafficPolicy.isActive(context)}"
            }
            MusicSource.Spotify -> com.lladlam.melox.core.provider.spotify.SpotifySessionStore.read(context).let {
                if (it.accountId.isNotBlank()) "account:${it.accountId}" else "unverified:${it.accessToken}"
            }
            MusicSource.YouTubeMusic -> com.lladlam.melox.core.provider.youtubemusic.YouTubeSessionStore.authFingerprint(context)
            else -> return null
        }
        route?.initialize(context)
        val selected = if (route != null && route.enabled.value) PluginAccountVault(context, route.source).sessionStamp().orEmpty() else ""
        return com.lladlam.melox.core.plugin.PluginPackageTrust.sha256("${source.storageValue}\n$identity\n$selected".toByteArray())
    }

    private fun bilibiliDirect(context: Context, track: MusicTrack) = !BilibiliDirectedTrafficPolicy.isActive(context) &&
        BilibiliPlaybackAssociationStore.read(context, track.id.value.substringBefore(':'), track.id.value.substringAfter(':').toLong()) == null

    private fun guest(context: Context, track: MusicTrack): Boolean = when (track.id.sourceId.builtIn) {
        MusicSource.Netease -> PlaybackAccountStore.neteaseCookie(context).isBlank()
        MusicSource.QQMusic -> PlaybackAccountStore.qqSession(context).let { it.cookie.isBlank() && it.musicKey.isBlank() }
        MusicSource.Kugou -> PlaybackAccountStore.kugouSession(context).let { it.token.isBlank() && it.userId == 0L }
        MusicSource.KugouLite -> KugouSessionStore.readLite(context).let { it.token.isBlank() && it.userId == 0L && it.auth.isBlank() }
        MusicSource.Kuwo -> KuwoSessionStore.read(context).token.isBlank() &&
            (!PlaybackAccountStore.isEnabled(context) || KuwoSessionStore.read(context, playback = true).token.isBlank())
        MusicSource.Qishui -> !QishuiSessionStore.read(context).isLoggedIn
        MusicSource.Bilibili -> BilibiliSessionStore.read(context).sessData.isBlank() &&
            bilibiliDirect(context, track)
        else -> false
    }

    suspend fun resolve(context: Context, track: MusicTrack, quality: AudioQualityTier,
        playback: Binding? = null): ReviewedDownloadRoute? {
        val route = playback ?: bindings.firstOrNull { it.legacy == track.id.sourceId.builtIn } ?: return null
        route.initialize(context)
        if (!route.enabled.value) return null
        val item = mapped(route, track) ?: return null
        val registry = MeloXMusicProviders.create(context)
        val plugin = registry[route.source] as? PluginMusicProvider ?: return null
        val operation = if (playback != null) MusicCapability.Playback else MusicCapability.Download
        if (!route.approved(plugin.archiveDigest) || !plugin.supports(operation)) return null
        val vault = PluginAccountVault(context, route.source)
        val stamp = vault.sessionStamp()
        val car = if (route.legacy == MusicSource.Qishui && stamp?.substringBefore('\n').isNullOrBlank())
            QishuiSessionStore.read(context).takeIf { it.ticket.isNotBlank() } else null
        val linked = if (stamp?.substringBefore('\n').isNullOrBlank()) null else {
            if (route.legacy !in setOf(MusicSource.Netease, MusicSource.QQMusic, MusicSource.Bilibili, MusicSource.Kuwo, MusicSource.Kugou, MusicSource.KugouLite)) return null
            val lease = vault.lease(plugin.archiveDigest) ?: return null
            if (lease.linkedFingerprint == null || lease.policy != plugin.manifest.authentication) return null
            lease
        }
        fun sameAccount(): Boolean {
            if (car != null) return QishuiSessionStore.read(context) == car &&
                (car.ticketExpiresAt <= 0L || car.ticketExpiresAt > System.currentTimeMillis())
            if (linked == null) return guest(context, track)
            if (route.legacy == MusicSource.Bilibili) return linked.current() && bilibiliDirect(context, track) &&
                BilibiliSessionStore.read(context).sessData == linked.token
            if (route.legacy in setOf(MusicSource.Kugou, MusicSource.KugouLite)) {
                val s = if (route.legacy == MusicSource.Kugou) PlaybackAccountStore.kugouSession(context) else KugouSessionStore.readLite(context)
                return linked.current() && s.userId.toString() == linked.fields["userid"] && s.token == linked.fields["token"] &&
                    s.mid == linked.fields["mid"] && s.dfid.ifBlank { "-" } == linked.fields["dfid"]
            }
            if (route.legacy == MusicSource.Kuwo) {
                val session = com.lladlam.melox.core.provider.kuwo.KuwoProviderRegistration.playbackSession(context)
                // Public anti.s never receives login credentials; require parity with the chosen legacy account anyway.
                return linked.current() && session.userId == linked.fields["uid"] && session.token == linked.fields["loginSid"]
            }
            if (route.legacy == MusicSource.QQMusic) {
                val session = PlaybackAccountStore.qqSession(context)
                return linked.current() && session.uin == linked.fields["uin"] && session.musicKey == linked.fields["qm_keyst"]
            }
            val playbackCookie = PlaybackAccountStore.neteaseCookie(context)
            return linked.current() && com.lladlam.melox.core.account.NeteaseSessionStore.parseCookie(playbackCookie)["MUSIC_U"] == linked.token
        }
        if (!sameAccount()) return null
        fun current() = registry[route.source] === plugin && route.approved(plugin.archiveDigest) &&
            vault.sessionStamp() == stamp && sameAccount()
        val result = try {
            if (playback == null) plugin.resolveDownload(item, quality, ::current)
            else plugin.resolvePlayback(item, quality, ::current)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            check(current()) { "DOWNLOAD_ACCOUNT_CHANGED" }
            return null
        }
        check(current()) { "DOWNLOAD_ACCOUNT_CHANGED" }
        if (result !is PlaybackResolution.Playable || result.credentialReference != null || result.requestedQuality != quality) return null
        val actual = result.actualQuality ?: return null
        if (actual.ordinal > quality.ordinal || result.expiresAtEpochMs?.let { it <= System.currentTimeMillis() } == true) return null
        return ReviewedDownloadRoute(plugin, result) { current() && result.nativeMediaCurrent?.invoke() != false }
    }
}
