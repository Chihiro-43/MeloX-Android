package com.lladlam.melox.core.provider.qishui

import android.content.Context
import com.lladlam.melox.core.lyrics.LrcLyricsParser
import com.lladlam.melox.core.lyrics.LyricsDocument
import com.lladlam.melox.core.music.model.*
import com.lladlam.melox.core.music.provider.*
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

class QishuiProvider(
    private val sessionProvider: () -> QishuiSession,
    private val http: OkHttpClient = com.lladlam.melox.core.network.MeloXHttpClient.shared,
    private val context: Context? = null,
) : MusicProvider, SearchCapability, PlaybackCapability, LyricsCapability, HomeFeedCapability, PlaylistCapability, UserLibraryCapability, AccountProfileCapability, FavoriteStateCapability, DownloadCapability {
    override val source = MusicSource.Qishui
    override val displayName = source.displayName
    override val capabilities = setOf(MusicCapability.Search, MusicCapability.Playback, MusicCapability.Lyrics,
        MusicCapability.HomeRecommendations, MusicCapability.Playlists, MusicCapability.Library, MusicCapability.Favorites, MusicCapability.Download)
    private val api = QishuiApiClient(sessionProvider, http)

    /**
     * 车机业务客户端：搜索/歌词/播放统一走车机协议（与登录 ticket 同一 id 空间）。
     * 🔴 2026-12-17：luna/pc（api.qishui.com/luna/pc）与 passport 一样在平台侧失效，
     *   `/luna/pc/search/track` 合规设备也只回 HTTP 200 + 空体，所以车机优先、luna 兜底。
     */
    private val carApi = QishuiCarClient(sessionProvider, {
        context?.let { QishuiSessionStore.carDeviceId(it.applicationContext) }.orEmpty()
            .ifBlank { sessionProvider().carDeviceId }
    }, http, context)

    private val legacySearch = context?.let { LegacyQishuiSearch.create(it.applicationContext, sessionProvider) }

    override suspend fun searchSongs(query: String, page: Int, pageSize: Int): MusicPage<MusicTrack> {
        val before = sessionProvider()
        try {
            return carApi.search(query, page, pageSize)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            check(sessionProvider() == before) { "汽水账号已切换" }
            // 车机搜索不可用时回退到 luna/pc（仍可能可用）。
        }
        return legacySearch?.search(query, page, pageSize) { snapshot -> api.search(query, page, pageSize, snapshot) }
            ?: api.search(query, page, pageSize)
    }
    private val legacyHome = context?.let { LegacyQishuiHome(it.applicationContext, sessionProvider) }

    override suspend fun homeFeed(playlistLimit: Int, newSongLimit: Int, rankingLimit: Int) =
        legacyHome?.load(playlistLimit) ?: api.home(playlistLimit)
    private val legacyPlaylist = context?.let { LegacyQishuiPlaylist(it.applicationContext, sessionProvider) }

    override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int): MusicPlaylistDetail {
        // 登录态走车机：luna 对私人歌单（“我喜欢的音乐”）没有 sessionid 恒失败。
        val before = sessionProvider()
        if (before.ticket.isNotBlank()) {
            try {
                val detail = carApi.playlistDetail(playlist, page, pageSize)
                // 车机空列表但声明有曲目时才回退 luna（公开歌单 luna 仍可用）。
                if (detail.tracks.isNotEmpty() || (detail.total ?: 0L) <= 0L) return detail
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (page > 1 || sessionProvider() != before) throw e
                // 回退 luna
            }
        }
        return legacyPlaylist?.load(playlist, page, pageSize) { snapshot -> api.playlist(playlist, page, pageSize, snapshot) }
            ?: api.playlist(playlist, page, pageSize)
    }
    override suspend fun setFavorite(track: MusicTrack, favorite: Boolean) {
        // 车机 /media/collect/ 写账号“我喜欢的音乐”；未登录时明确报错而不是静默本地标记。
        carApi.setFavorite(track, favorite)
    }

    override suspend fun isFavorite(track: MusicTrack): Boolean =
        sessionProvider().ticket.isNotBlank() && carApi.isFavorite(track)

    override suspend fun accountProfile(): ProviderAccountProfile? {
        val s = sessionProvider()
        if (s.ticket.isNotBlank()) {
            // 优先用持久化头像；在线 profile 能拿到更完整的资料时刷新。
            val live = runCatching { carApi.profile() }.getOrElse {
                if (it is CancellationException) throw it
                android.util.Log.i("MeloXQishui", "accountProfile: live profile failed=" + it.message)
                null
            }
            check(sessionProvider() == s && (s.userId.isBlank() || live?.id.isNullOrBlank() || live?.id == s.userId)) { "汽水账号已切换" }
            val id = live?.id?.takeIf(String::isNotBlank) ?: s.userId
            if (id.isBlank()) return null
            val nickname = live?.nickname?.takeIf(String::isNotBlank) ?: s.nickname
            val avatar = live?.avatarUrl?.takeIf(String::isNotBlank) ?: s.avatarUrl
            if (live != null && context != null && nickname.isNotBlank()) {
                ProviderProfileCache.write(context, MusicSource.Qishui, id, nickname, avatar.ifBlank { null })
                if (avatar.isNotBlank()) QishuiSessionStore.saveAvatar(context, avatar, s)
            }
            return ProviderAccountProfile(id, nickname.ifBlank { "汽水音乐用户" }, avatar.ifBlank { null })
        }
        return api.profile()?.let { profile ->
            ProviderAccountProfile(profile.id, profile.displayName, profile.avatarUrl)
        }
    }

    override suspend fun accountSummary(): MusicAccountSummary? {
        LegacyQishuiLibrary.account(context, sessionProvider)?.let { return it }
        val s = sessionProvider()
        if (s.ticket.isNotBlank()) {
            // 旧版本 session 没有 avatar_url：头像为空时在线刷新一次，尽量取回头像/昵称。
            val live = if (s.avatarUrl.isBlank() || s.userId.isBlank()) {
                runCatching { carApi.profile() }.getOrElse {
                if (it is CancellationException) throw it
                    android.util.Log.i("MeloXQishui", "accountSummary: live profile failed=" + it.message)
                    null
                }
            } else null
            check(sessionProvider() == s && (s.userId.isBlank() || live?.id.isNullOrBlank() || live?.id == s.userId)) { "汽水账号已切换" }
            val id = live?.id?.takeIf(String::isNotBlank) ?: s.userId
            if (id.isBlank()) return null
            val nickname = live?.nickname?.takeIf(String::isNotBlank) ?: s.nickname
            val avatar = live?.avatarUrl?.takeIf(String::isNotBlank) ?: s.avatarUrl
            // 老 session 没有头像字段：在线补到后写回展示缓存 + session，账号卡下次即可同步渲染头像。
            if (live != null && context != null && nickname.isNotBlank()) {
                ProviderProfileCache.write(context, MusicSource.Qishui, id, nickname, avatar.ifBlank { null })
                if (avatar.isNotBlank()) QishuiSessionStore.saveAvatar(context, avatar, s)
            }
            return MusicAccountSummary(MusicSource.Qishui, id, nickname.ifBlank { "汽水音乐用户" },
                avatarUrl = avatar.ifBlank { null }, subtitle = "汽水音乐")
        }
        return api.profile()
    }
    override suspend fun userPlaylists(page: Int, pageSize: Int): MusicPage<MusicPlaylistSummary> {
        // 车机 OAuth 下 luna/pc 的 me/playlist 恒「登录状态已失效」，优先走车机 ticket-guard。
        val before = sessionProvider()
        if (before.ticket.isNotBlank()) {
            try {
                return carApi.userPlaylists(page, pageSize)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (page > 1 || sessionProvider() != before || before.sessionId.isBlank()) throw e
                // 车机不可用时回退 luna/pc（仍可能对老 sessionid 有效）。
            }
        }
        return LegacyQishuiLibrary.playlists(context, sessionProvider, page, pageSize) ?: api.userPlaylists(page, pageSize)
    }

    override suspend fun lyrics(track: MusicTrack): LyricsDocument {
        carApi.lyrics(track)?.let { return LrcLyricsParser.parse(it) }
        val body = api.seo(track.id)
        return LrcLyricsParser.parse(QishuiParsing.text(body.optJSONObject("lyric"), "content"))
    }

    /**
     * 汽水 CDN 直链的请求头。
     *
     * 🔴 必须显式覆盖 `Referer`：播放器全局 `httpFactory` 把 Referer 硬编码成
     *   `https://music.163.com/`（网易云专用），而 douyinvod CDN 对非抖音 Referer 直接回
     *   403（真机实测：music.163.com→403，www.douyin.com / 无 Referer→206）。之前「汽水能
     *   解析出音频地址却一律 403」就是被这个全局 Referer 害的。
     */
    private val mediaHeaders get() = mapOf(
        "User-Agent" to QishuiApiClient.WebAgent,
        "Referer" to "https://www.douyin.com/",
    )

    override suspend fun resolvePlayback(track: MusicTrack, quality: AudioQualityTier): PlaybackResolution {
        // 登录态优先走车机：/media/mget/ 能拿到 player_info 明文地址（匿名无 player_info）。
        // ⚠ 但车机对「非会员 / 无播放权益」账号根本不下发 player_info（所有音质都是
        //   benefit_play_*），所以绝大多数情况下会落到下面的 luna seo_track 通道。
        val before = sessionProvider()
        if (before.isLoggedIn) {
            try {
                carApi.audio(track, quality)?.let { audio ->
                    check(sessionProvider() == before)
                    fun current() = sessionProvider() == before &&
                        (before.ticket.isBlank() || before.ticketExpiresAt == 0L || before.ticketExpiresAt > System.currentTimeMillis()) &&
                        audio.expiresAtMs?.let { it > System.currentTimeMillis() } != false
                    if (audio.preview) return PlaybackResolution.Preview(audio.url, audio.durationMs, mediaHeaders, ::current)
                    return PlaybackResolution.Playable(
                        audio.url, mediaHeaders, quality,
                        actualQuality = audio.tier ?: if (audio.bitrate >= 256_000) AudioQualityTier.High else AudioQualityTier.Standard,
                        bitrate = audio.bitrate.takeIf { it > 0 }, format = audio.format, expiresAtEpochMs = audio.expiresAtMs,
                        nativeMediaCurrent = ::current,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 车机播放失败回退到 luna/pc（seo 显式预览）。
            }
        }
        check(sessionProvider() == before) { "汽水账号已切换" }
        val body = api.playbackBody(track, quality)
        check(sessionProvider() == before) { "汽水账号已切换" }
        val fullDuration = body.optJSONObject("seo_track")?.optJSONObject("track")?.optLong("duration", 0)?.takeIf { it > 0 } ?: track.durationMs
        val audio = QishuiParsing.audio(body, fullDuration, quality)
            ?: return PlaybackResolution.Unavailable("汽水音乐未返回可播放的明文音频，或当前账号没有对应权限")
        if (audio.preview) return PlaybackResolution.Preview(audio.url, audio.durationMs, mediaHeaders)
        return PlaybackResolution.Playable(
            audio.url, mediaHeaders, quality,
            actualQuality = audio.tier ?: if (audio.bitrate >= 256_000) AudioQualityTier.High else AudioQualityTier.Standard,
            bitrate = audio.bitrate.takeIf { it > 0 }, format = audio.format, expiresAtEpochMs = audio.expiresAtMs,
        )
    }

    override suspend fun resolveDownload(track: MusicTrack, quality: AudioQualityTier): PlaybackResolution {
        require(track.id.sourceId.builtIn == MusicSource.Qishui)
        if (track.availability in setOf(TrackAvailability.PreviewOnly, TrackAvailability.Unavailable))
            return PlaybackResolution.Unavailable()
        val before = sessionProvider()
        fun current() = sessionProvider() == before && (before.ticket.isBlank() ||
            before.ticketExpiresAt == 0L || before.ticketExpiresAt > System.currentTimeMillis())
        if (!current()) return PlaybackResolution.LoginRequired
        val audio = if (before.ticket.isNotBlank()) {
            // Never use the hidden PC cookie or a public preview after a car authorization fails.
            carApi.audio(track, quality, strictMetadata = true)
        } else {
            val body = api.playbackBody(track, quality)
            val duration = body.optJSONObject("seo_track")?.optJSONObject("track")?.optLong("duration")
                ?.takeIf { it > 0 } ?: track.durationMs
            QishuiParsing.audio(body, duration, quality, requireFull = true)
        }
        check(current()) { "DOWNLOAD_ACCOUNT_CHANGED" }
        if (audio == null || audio.preview) return PlaybackResolution.Unavailable("汽水音乐未返回有完整时长和音质信息的音轨")
        val tier = audio.tier ?: return PlaybackResolution.Unavailable()
        fun stillAuthorized() = current() && audio.expiresAtMs?.let { it > System.currentTimeMillis() } != false
        if (tier > quality || !stillAuthorized() || audio.bitrate <= 0 && audio.format.isNullOrBlank())
            return PlaybackResolution.Unavailable()
        return PlaybackResolution.Playable(audio.url, mediaHeaders, quality, tier, audio.bitrate.takeIf { it > 0 },
            audio.format, audio.expiresAtMs, nativeMediaCurrent = ::stillAuthorized)
    }

}
