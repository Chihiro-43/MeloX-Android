package com.lladlam.melox.core.music.provider

import android.content.Context
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.core.provider.spotify.SpotifySessionStore
import com.lladlam.melox.core.provider.youtubemusic.YouTubeSessionStore
import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.provider.applemusic.AppleMusicApiClient
import com.lladlam.melox.core.provider.applemusic.AppleMusicSessionStore
import com.lladlam.melox.core.provider.kugou.KugouLiteProvider
import com.lladlam.melox.core.provider.kugou.KugouProvider
import com.lladlam.melox.core.provider.kugou.KugouSessionStore
import com.lladlam.melox.core.provider.kuwo.KuwoProviderRegistration
import com.lladlam.melox.core.provider.netease.NeteaseProvider
import com.lladlam.melox.core.provider.qqmusic.QQMusicProvider
import com.lladlam.melox.core.provider.qqmusic.QQMusicSessionStore
import com.lladlam.melox.core.provider.bilibili.BilibiliProvider
import com.lladlam.melox.core.provider.bilibili.BilibiliSessionStore
import com.lladlam.melox.core.provider.bilibili.BilibiliPlaybackAssociationStore
import com.lladlam.melox.core.provider.bilibili.BilibiliApiCache
import com.lladlam.melox.core.provider.bilibili.BilibiliDirectedTrafficPolicy
import com.lladlam.melox.core.provider.spotify.SpotifyClientConfig
import com.lladlam.melox.core.provider.spotify.SpotifyProvider
import com.lladlam.melox.core.provider.youtubemusic.YouTubeMusicProvider
import com.lladlam.melox.core.provider.jellyfin.JellyfinProvider
import com.lladlam.melox.core.provider.jellyfin.JellyfinSessionStore
import com.lladlam.melox.core.provider.local.LocalProvider
import okhttp3.OkHttpClient
import com.lladlam.melox.core.provider.qishui.QishuiProvider
import com.lladlam.melox.core.provider.qishui.QishuiSessionStore

/** Compatibility implementations. Dynamic-only registries need no legacy factories. */
internal object LegacyProviderFactories {
    fun playbackCacheScopes(context: Context): Map<SourceId, () -> String> {
        return mapOf(
            SourceId.fromBuiltIn(MusicSource.Netease) to { PlaybackAccountStore.neteaseCookie(context) },
            SourceId.fromBuiltIn(MusicSource.QQMusic) to { PlaybackAccountStore.qqSession(context).cookie },
            SourceId.fromBuiltIn(MusicSource.Kugou) to { PlaybackAccountStore.kugouSession(context).let { session ->
                listOf(session.userId, session.token, session.vipToken, session.dfid).joinToString("|")
            } },
            SourceId.fromBuiltIn(MusicSource.KugouLite) to { KugouSessionStore.readLite(context).let { session ->
                listOf(session.userId, session.token, session.vipToken, session.dfid, session.auth).joinToString("|")
            } },
            SourceId.fromBuiltIn(MusicSource.AppleMusic) to { AppleMusicSessionStore.read(context).let { session ->
                listOf(session.developerToken, session.musicUserToken, session.storefront).joinToString("|")
            } },
            SourceId.fromBuiltIn(MusicSource.Bilibili) to { listOf(
                BilibiliSessionStore.read(context).cookie,
                BilibiliPlaybackAssociationStore.revision(context),
                "directedTraffic=${BilibiliDirectedTrafficPolicy.isActive(context)}",
            ).joinToString("|") },
            SourceId.fromBuiltIn(MusicSource.Spotify) to { SpotifySessionStore.read(context).let { session ->
                listOf(session.accountId, session.expiresAtEpochMs).joinToString("|")
            } },
            SourceId.fromBuiltIn(MusicSource.YouTubeMusic) to { YouTubeSessionStore.authFingerprint(context) },
            SourceId.fromBuiltIn(MusicSource.Kuwo) to { KuwoProviderRegistration.playbackSession(context).let {
                listOf(it.userId, it.token).joinToString("|")
            } },
            SourceId.fromBuiltIn(MusicSource.Jellyfin) to { JellyfinSessionStore.read(context).let { session ->
                listOf(session.serverUrl, session.accessToken, session.userId).joinToString("|")
            } },
            SourceId.fromBuiltIn(MusicSource.Local) to { "local" },
            SourceId.fromBuiltIn(MusicSource.Qishui) to { QishuiSessionStore.read(context).let {
                listOf(it.userId, it.sessionId, it.ticket, it.cookie, it.carDeviceId).joinToString("|")
            } },
        )
    }

    private fun liteProvider(context: Context, httpClient: OkHttpClient): KugouLiteProvider =
        KugouLiteProvider(
            sessionProvider = { KugouSessionStore.readLite(context) },
            context = context,
            httpClient = httpClient,
            persistAuth = { auth -> KugouSessionStore.updateLiteEntitlements(context, auth = auth) },
            persistDfid = { dfid -> KugouSessionStore.updateLiteDfid(context, dfid) },
            onAuthExpired = { KugouSessionStore.clearLiteLogin(context) },
            persistVip = { vip ->
                KugouSessionStore.updateLiteEntitlements(
                    context = context,
                    vipType = vip.vipType,
                    vipExpiresAtEpochSeconds = vip.expiresAtEpochSeconds,
                    superVip = vip.superVip,
                    vipActive = vip.isVip,
                    freeListenEligible = vip.freeListen,
                )
            },
        )

    fun create(
        context: Context, httpClient: OkHttpClient, forPlayback: Boolean,
        alternatives: () -> List<MusicProvider>,
    ): Map<MusicSource, () -> MusicProvider> {
        val factories = linkedMapOf<MusicSource, () -> MusicProvider>()
        factories[MusicSource.Netease] = {
            NeteaseProvider(
                cookieProvider = {
                    if (forPlayback) PlaybackAccountStore.neteaseCookie(context) else NeteaseSessionStore.readCookie(context)
                },
                httpClient = httpClient,
                context = context,
            )
        }
        factories[MusicSource.QQMusic] = {
            QQMusicProvider(
                sessionProvider = {
                    if (forPlayback) PlaybackAccountStore.qqSession(context) else QQMusicSessionStore.read(context)
                },
                httpClient = httpClient,
                saveRefreshedSession = { old, next -> QQMusicSessionStore.replaceIfCurrent(context, old, next) },
                context = context,
            )
        }
        factories[MusicSource.Kugou] = {
            KugouProvider({ if (forPlayback) PlaybackAccountStore.kugouSession(context) else KugouSessionStore.read(context) },
                httpClient, context)
        }
        factories[MusicSource.KugouLite] = { liteProvider(context, httpClient) }
        factories[MusicSource.Qishui] = { QishuiProvider({ QishuiSessionStore.read(context) }, httpClient, context) }
        factories[MusicSource.Kuwo] = { KuwoProviderRegistration.create(context, httpClient, forPlayback) }
        factories[MusicSource.AppleMusic] = { AppleMusicApiClient({ AppleMusicSessionStore.read(context) }, httpClient) }
        factories[MusicSource.Bilibili] = {
            BilibiliProvider(
                sessionProvider = { BilibiliSessionStore.read(context) },
                httpClient = httpClient,
                associationProvider = { bvid, cid -> BilibiliPlaybackAssociationStore.read(context, bvid, cid) },
                apiCache = BilibiliApiCache.shared(context),
                sessionRevisionProvider = { BilibiliSessionStore.revision(context) },
                directedTrafficProvider = { BilibiliDirectedTrafficPolicy.isActive(context) },
                context = context,
            )
        }
        factories[MusicSource.Jellyfin] = { JellyfinProvider({ JellyfinSessionStore.read(context) }, httpClient, context) }
        factories[MusicSource.Local] = { LocalProvider(context) }
        factories[MusicSource.YouTubeMusic] = { YouTubeMusicProvider(context, httpClient) }
        factories[MusicSource.Spotify] = {
            SpotifyProvider(context, SpotifyClientConfig.effective(context), httpClient, playbackProviders = alternatives)
        }
        return factories
    }
}
