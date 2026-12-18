package com.lladlam.melox.core.provider.qishui

import com.lladlam.melox.core.music.model.AudioQualityTier
import com.lladlam.melox.core.music.model.MusicPage
import com.lladlam.melox.core.music.model.MusicPlaylistDetail
import com.lladlam.melox.core.music.model.MusicPlaylistSummary
import com.lladlam.melox.core.music.model.MusicTrack
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 车机开放平台业务客户端（open.douyin.com/api/luna/v1/platform）。
 *
 * 🔴 2026-12-17 背景：luna/pc（bff-pc / api.qishui.com/luna/pc）与 passport 一样在平台侧逐步失效
 *   （`/luna/pc/search/track` 即使合规设备也只回 HTTP 200 + 空体），所以搜索/歌词/播放统一迁到
 *   车机协议——它匿名可搜可看歌词（实测），播放 `player_info` 需要登录态。
 *
 * 认证分两种（对齐 node 包 guowenye/qishui-api）：
 *  - 公开读（search/media/lyrics）：`access-token: <client_token>` + 登录时带 `common_params.user_id`；
 *  - 账号接口（me/info）：ticket-guard 签名头（见 [QishuiCarAuth.guardHeaders]）。
 * 两种通道是**并列**的：车机 OAuth 登录拿的是 ticket，不是 sessionid cookie，不能复用 QishuiApiClient。
 */
internal class QishuiCarClient(
    private val sessionProvider: () -> QishuiSession,
    private val deviceIdProvider: () -> String,
    httpClient: OkHttpClient = com.lladlam.melox.core.network.MeloXHttpClient.shared,
) {
    private val http = httpClient.newBuilder().callTimeout(25, TimeUnit.SECONDS).build()
    private val carAuth = QishuiCarAuth(http)
    private val tokenLock = Any()
    private val searchIds = ConcurrentHashMap<String, String>()
    /** playlist_id → owner_id。车机 `/playlist/detail/` 需要 owner_id 才能读私人歌单（如“我喜欢的音乐”）。 */
    private val playlistOwners = ConcurrentHashMap<String, String>()
    /** 歌单详情的游标分页缓存，key = playlist:size:page。 */
    private val cursors = ConcurrentHashMap<String, String>()
    /** “我喜欢的音乐”歌单 id（车机里它是 type=1 的普通歌单，id 每个账号不同）。 */
    @Volatile
    private var likedPlaylistId: String? = null
    @Volatile
    private var likedIds: Set<String>? = null
    @Volatile
    private var likedIdsAt: Long = 0L

    @Volatile
    private var clientToken: String? = null

    private fun session() = sessionProvider()

    private fun credential(): QishuiCarAuth.CarCredential? {
        val s = session()
        if (s.ticket.isBlank()) return null
        return QishuiCarAuth.CarCredential(
            ticket = s.ticket,
            guardTsSign = s.guardTsSign,
            guardCert = s.guardCert,
            privateKeyB64 = s.guardKey,
            openId = s.userId,
            accessCode = s.accessCode,
            expiresAt = s.ticketExpiresAt,
        )
    }

    private fun deviceId(): String = deviceIdProvider().ifBlank { session().carDeviceId }

    // ============ 搜索 ============

    suspend fun search(query: String, page: Int, pageSize: Int): MusicPage<MusicTrack> {
        val size = pageSize.coerceIn(1, 50)
        if (query.isBlank()) return MusicPage(emptyList(), page, size, 0, false)
        val searchId = searchIds.computeIfAbsent(query.trim()) { java.util.UUID.randomUUID().toString() }
        val offset = (page - 1).coerceAtLeast(0) * size
        val body = platform("/search/", JSONObject()
            .put("q", query.trim())
            .put("cursor", offset.toString())
            .put("search_id", searchId)
            .put("from_search_id", searchId)
            .put("search_method", "input")
            .put("search_type", "track")
            .put("search_scene", "normal")
            .put("scene_name", "search")
            .put("ab_param", "")
            .put("last_viewed_media", JSONObject()))
        val groups = QishuiParsing.objects(body.optJSONArray("result_groups"))
        val group = groups.firstOrNull { QishuiParsing.text(it, "id").endsWith("tracks") } ?: groups.firstOrNull()
        val tracks = QishuiParsing.carSearchTracks(body).mapNotNull(QishuiParsing::carTrack).distinctBy { it.id }
        val more = group?.optBoolean("has_more", false) == true && tracks.isNotEmpty()
        // 车机搜索批次由上游决定，不丢弃返回条目。
        return MusicPage(tracks, page, tracks.size.coerceAtLeast(size), hasMore = more)
    }

    // ============ 歌词 ============

    suspend fun lyrics(track: MusicTrack): String? {
        val entity = trackDetail(track.id.value) ?: return null
        val lyricInfo = entity.optJSONObject("display_info")?.optJSONObject("lyric_info") ?: return null
        val lyricEntity = lyricInfo.optJSONObject("lyric_entity") ?: return null
        val content = lyricEntity.optString("content").ifBlank { lyricInfo.optString("content") }
        if (content.isBlank()) return null
        return QishuiParsing.krcToLrc(content)
    }

    // ============ 播放 ============

    suspend fun audio(track: MusicTrack, quality: AudioQualityTier): QishuiParsing.Audio? {
        // 车机 media/mget 是公开读：client_token + common_params.user_id（对齐 node client.cjs platform）。
        // ⚠ 不能用 ticket-guard 签名请求 media/mget——平台只把 guard 用于 me/* 账号接口，
        //   对公开读取端点用 guard 会被判 28001003（真机已验证）。
        val entity = trackDetail(track.id.value, useGuard = false) ?: return null
        // 1) 直接读 video_model_info.video_model.video_list（明文 https 音源）。
        val direct = QishuiParsing.carAudio(entity, track.durationMs, quality)
        if (direct != null && !direct.preview) return direct
        // 2) 车机有时只给 url_player_info（VOD PlayInfoList），对齐 node playback.cjs。
        val vod = resolvePlayerInfoVod(entity, quality)
        if (vod != null) return vod
        // 只有片段也返回，交给上层按 Preview 处理；彻底拿不到则返回 null 由 luna 兜底。
        return direct
    }

    /**
     * 从 player_info.{full,preview}.video_model_info.url_player_info 取 VOD 播放清单。
     * node playback.cjs：GET → PlayInfoList[]，逐项过滤加密/不可信主机后按码率排序。
     */
    private suspend fun resolvePlayerInfoVod(entity: JSONObject, quality: AudioQualityTier): QishuiParsing.Audio? {
        val player = entity.optJSONObject("player_info") ?: return null
        for (variant in listOf("full", "preview")) {
            val info = player.optJSONObject(variant)?.optJSONObject("video_model_info") ?: continue
            val rawUrl = QishuiParsing.text(info, "url_player_info").ifBlank { continue }
            val url = runCatching { rawUrl.toHttpUrl() }.getOrNull() ?: run {
                android.util.Log.i("MeloXQishui", "vod: untrusted url host skipped")
                continue
            }
            if (!QishuiParsing.isAudioUrl(rawUrl)) {
                android.util.Log.i("MeloXQishui", "vod: host rejected by isAudioUrl=" + url.host)
                continue
            }
            val json = try {
                withContext(Dispatchers.IO) { getJson(url, "读取车机播放清单") }
            } catch (e: Exception) {
                android.util.Log.i("MeloXQishui", "vod: GET failed=" + e.message)
                continue
            }
            val list = json.optJSONArray("PlayInfoList")
                ?: json.optJSONObject("data")?.optJSONArray("PlayInfoList")
                ?: json.optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("PlayInfoList")
                ?: continue
            val candidates = QishuiParsing.objects(list).mapNotNull { item ->
                val audioUrl = QishuiParsing.text(item, "MainPlayUrl")
                    .takeIf(QishuiParsing::isAudioUrl) ?: return@mapNotNull null
                val meta = item.optJSONObject("video_meta")
                QishuiParsing.CarVariant(
                    audioUrl,
                    QishuiParsing.carQuality(meta?.optString("quality")?.ifBlank { QishuiParsing.text(item, "Quality") }),
                    meta?.optInt("bitrate", 0)?.takeIf { it > 0 } ?: item.optInt("Bitrate", 0),
                )
            }
            if (candidates.isEmpty()) continue
            val rank = { tier: AudioQualityTier -> QishuiParsing.carQualityRank(tier) }
            val allowed = candidates.filter { rank(it.quality) <= rank(quality) }
            val best = (allowed.ifEmpty { candidates }).maxWith(compareBy({ rank(it.quality) }, { it.bitrate }))
            return QishuiParsing.Audio(best.url, best.bitrate, "mp3", null, null, preview = variant == "preview")
        }
        return null
    }

    private suspend fun trackDetail(id: String, useGuard: Boolean = false): JSONObject? {
        val body = try {
            platform("/media/mget/", JSONObject()
                .put("media_list", JSONArray().put(JSONObject().put("id", id).put("type", "track")))
                .put("card_context", JSONObject()), useGuard)
        } catch (e: Exception) {
            android.util.Log.e("MeloXQishui", "media/mget(" + (if (useGuard) "guard" else "public") + ") request failed: " + e.message)
            throw e
        }
        val list = QishuiParsing.objects(body.optJSONArray("media_list"))
        val media = list.firstOrNull {
            QishuiParsing.text(it, "media_id") == id ||
                it.optJSONObject("track_entity")?.optJSONObject("base_info")?.optString("id") == id
        } ?: list.firstOrNull()
        return media?.optJSONObject("track_entity")
    }

    // ============ 账号资料（ticket-guard） ============

    /** 读 me/info 的账号资料（id/nickname/头像），仅在持票时有效；未登录返回 null。 */
    suspend fun profile(): QishuiCarAuth.CarProfile? {
        val cred = credential() ?: return null
        return carAuth.profile(cred, deviceId())
    }

    // ============ 音乐库（ticket-guard） ============

    @Volatile private var libraryCache: List<MusicPlaylistSummary>? = null
    @Volatile private var libraryCacheUser: String? = null

    /**
     * 账号歌单（音乐库）。车机 `/me/playlist/` 用 ticket-guard，游标分页。
     * luna/pc 的 `/luna/pc/me/playlist` 在车机 OAuth 下恒回「登录状态已失效」，所以必须走这里。
     */
    suspend fun userPlaylists(page: Int, pageSize: Int): MusicPage<MusicPlaylistSummary> {
        val size = pageSize.coerceIn(1, 100)
        val offset = (page - 1).coerceAtLeast(0) * size
        val user = session().userId
        val all = libraryCache?.takeIf { libraryCacheUser == user } ?: run {
            if (credential() == null) throw IOException("请先登录汽水音乐")
            val collected = mutableListOf<MusicPlaylistSummary>()
            var cursor = ""
            var guard = 0
            while (guard++ < 20) {
                val body = platform("/me/playlist/", JSONObject()
                    .put("count", 100).put("cursor", cursor)
                    .put("item_types", JSONArray().put("playlist")), useGuard = true)
                val rows = QishuiParsing.objects(body.optJSONArray("playlists"))
                    .ifEmpty { QishuiParsing.objects(body.optJSONArray("playlist_list")) }
                rows.mapNotNull(QishuiParsing::carPlaylist).forEach(collected::add)
                // 记住每个歌单的 owner_id：车机 /playlist/detail/ 读私人歌单必须带 owner_id。
                rows.forEach { row ->
                    val pl = row.optJSONObject("playlist") ?: row
                    val base = pl.optJSONObject("base_info") ?: pl
                    val pid = QishuiParsing.text(base, "id").ifBlank { QishuiParsing.text(pl, "id") }
                    val owner = QishuiParsing.text(base, "owner_id").ifBlank { QishuiParsing.text(pl, "owner_id") }
                    if (pid.isNotBlank() && owner.isNotBlank()) playlistOwners[pid] = owner
                    if (base.optInt("type", 0) == 1) {
                        likedPlaylistId = pid
                    }
                }
                val next = QishuiParsing.text(body, "next_cursor")
                if (!body.optBoolean("has_more", false) || next.isBlank() || next == cursor) break
                cursor = next
            }
            collected.distinctBy { it.id }.also { libraryCache = it; libraryCacheUser = user }
        }
        val slice = all.drop(offset).take(size)
        return MusicPage(slice, page, all.size, hasMore = offset + size < all.size)
    }

    /**
     * 歌单详情（含“我喜欢的音乐”）。
     *
     * luna `/luna/playlist/detail` 对私人歌单在车机 OAuth 下无 sessionid ⇒ 恒失败，
     * 所以登录态下必须走车机 `/playlist/detail/`（公开读，但私人歌单要带 owner_id + type=1）。
     */
    suspend fun playlistDetail(
        playlist: MusicPlaylistSummary,
        page: Int,
        pageSize: Int,
    ): MusicPlaylistDetail {
        val size = pageSize.coerceIn(1, 100)
        val key = "playlist:${playlist.id.value}:$size:"
        val cursor = if (page <= 1) "" else cursors[key + page] ?: return MusicPlaylistDetail(playlist, emptyList())
        val owner = playlistOwners[playlist.id.value].orEmpty()
        val body = platform("/playlist/detail/", JSONObject()
            .put("playlist_id", playlist.id.value)
            .put("owner_id", owner)
            .put("count", size)
            .put("cursor", cursor)
            .put("type", 1))
        val rows = QishuiParsing.objects(body.optJSONArray("media_entities"))
            .ifEmpty { QishuiParsing.objects(body.optJSONArray("media_list")) }
        val tracks = rows.mapNotNull(QishuiParsing::carTrack).distinctBy { it.id }
        val next = QishuiParsing.text(body, "next_cursor")
        val more = next.isNotBlank() && next != cursor && body.optBoolean("has_more", true) && tracks.isNotEmpty()
        if (more) cursors[key + (page + 1)] = next
        val summary = body.optJSONObject("playlist")?.let(QishuiParsing::carPlaylist) ?: playlist
        val declared = summary.trackCount?.takeIf { it > 0 }
        val total = declared?.toLong()
            ?: body.optLong("total", 0).takeIf { it > 0 }
            ?: body.optJSONObject("stats")?.optLong("track_cnt", 0)?.takeIf { it > 0 }
            ?: ((page - 1L) * size + tracks.size + if (more) 1 else 0)
        return MusicPlaylistDetail(summary, tracks, total, more)
    }

    // ============ 喜欢（写入 / 状态） ============

    /**
     * 收藏/取消收藏。车机走 ticket-guard 的 `/media/collect/`、`/media/cancel/collect/`，
     * 写完后失效歌单缓存（曲目数、游标、liked id 集合），否则 UI 仍显示旧数据。
     */
    suspend fun setFavorite(track: MusicTrack, favorite: Boolean) {
        if (credential() == null) throw IOException("请先登录汽水音乐")
        val ref = JSONArray().put(JSONObject().put("id", track.id.value).put("type", "track"))
        if (favorite) {
            platform("/media/collect/", JSONObject()
                .put("media", ref).put("scene", "").put("collect_action", 1), useGuard = true)
        } else {
            platform("/media/cancel/collect/", JSONObject().put("media", ref), useGuard = true)
        }
        libraryCache = null
        cursors.clear()
        likedIds = null
    }

    suspend fun isFavorite(track: MusicTrack): Boolean = track.id.value in likedTrackIds()

    /** 读“我喜欢的音乐”全部曲目 id（分页），缓存 2 分钟。 */
    private suspend fun likedTrackIds(force: Boolean = false): Set<String> {
        val cached = likedIds
        if (!force && cached != null && System.currentTimeMillis() - likedIdsAt < 120_000L) return cached
        val pid = likedPlaylistId ?: run { userPlaylists(1, 100); likedPlaylistId } ?: return emptySet()
        val ids = mutableSetOf<String>()
        var cursor = ""
        var guard = 0
        while (guard++ < 20) {
            val body = platform("/playlist/detail/", JSONObject()
                .put("playlist_id", pid)
                .put("owner_id", playlistOwners[pid].orEmpty())
                .put("count", 100).put("cursor", cursor).put("type", 1))
            val rows = QishuiParsing.objects(body.optJSONArray("media_entities"))
                .ifEmpty { QishuiParsing.objects(body.optJSONArray("media_list")) }
            rows.mapNotNull(QishuiParsing::carTrack).forEach { ids += it.id.value }
            val next = QishuiParsing.text(body, "next_cursor")
            if (!body.optBoolean("has_more", false) || next.isBlank() || next == cursor) break
            cursor = next
        }
        likedIds = ids
        likedIdsAt = System.currentTimeMillis()
        return ids
    }

    // ============ 平台请求核心 ============

    private suspend fun platform(path: String, body: JSONObject, useGuard: Boolean = false): JSONObject {
        val cred = credential()
        val useGuardNow = useGuard && cred != null
        var attempt = 0
        while (true) {
            try {
                return withContext(Dispatchers.IO) { requestRaw(path, body, useGuardNow, cred) }
            } catch (expired: TokenExpired) {
                // 仅公开 token 过期可刷新重试；ticket-guard 失败直接报错。
                if (useGuardNow || attempt >= 1) throw IOException("汽水音乐请求未获通过（28001008）")
                clientToken = null
                attempt++
            }
        }
    }

    private fun requestRaw(path: String, body: JSONObject, useGuard: Boolean, cred: QishuiCarAuth.CarCredential?): JSONObject {
        val url = "https://open.douyin.com$Prefix$path".toHttpUrl().newBuilder()
            .apply { carAuth.platformParams(deviceId()).forEach { (k, v) -> addQueryParameter(k, v) } }
            .build()
        val payload = JSONObject().put("common_params", JSONObject().apply {
            val uid = session().userId
            if (uid.isNotBlank()) put("user_id", uid)
        })
        body.keys().forEach { payload.put(it, body.get(it)) }
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", UserAgent)
            .header("Content-Type", "application/json; charset=utf-8")
            .post(payload.toString().toRequestBody(Json))
        val headers = if (useGuard) carAuth.guardHeaders(cred!!, path) else mapOf("access-token" to clientToken())
        headers.forEach { (k, v) -> builder.header(k, v) }
        return http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("汽水音乐请求失败：HTTP ${response.code}（$path）")
            val text = response.body.string()
            if (text.isBlank()) throw IOException("汽水音乐返回了空响应（$path）")
            val json = runCatching { JSONObject(text) }.getOrElse { throw IOException("汽水音乐返回了无法解析的数据") }
            val errNo = json.optInt("err_no", json.optInt("error_code", 0))
            val inner = json.optJSONObject("data")
            val innerErr = inner?.optInt("error_code", 0) ?: 0
            val code = if (errNo != 0) errNo else innerErr
            if (code != 0) {
                if (!useGuard && code == 28001008) throw TokenExpired
                throw IOException("汽水音乐请求未获通过（$code）")
            }
            inner ?: json
        }
    }

    private fun clientToken(): String {
        clientToken?.let { return it }
        synchronized(tokenLock) {
            clientToken?.let { return it }
            val url = "https://open.qishui.com$Prefix/client/token/get/".toHttpUrl().newBuilder()
                .apply { carAuth.platformParams(deviceId()).forEach { (k, v) -> addQueryParameter(k, v) } }
                .addQueryParameter("trigger_type", "cold_start")
                .build()
            val json = getJson(url, "获取客户端令牌")
            val token = json.optString("client_token")
                .ifBlank { json.optJSONObject("data")?.optString("client_token").orEmpty() }
            if (token.isBlank()) throw IOException("汽水音乐未返回客户端令牌")
            clientToken = token
            return token
        }
    }

    private fun getJson(url: HttpUrl, action: String): JSONObject {
        val request = Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", UserAgent).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("$action 失败：HTTP ${response.code}")
            val text = response.body.string()
            return runCatching { JSONObject(text) }.getOrElse { throw IOException("$action 返回了无法解析的数据") }
        }
    }

    private object TokenExpired : Exception()

    private companion object {
        const val Prefix = "/api/luna/v1/platform"
        const val UserAgent = "LunaOpenSDK/1.0.10"
        val Json = "application/json; charset=utf-8".toMediaType()
    }
}
