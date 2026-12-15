package com.lladlam.melox.core.provider.qishui

import com.lladlam.melox.core.music.model.*
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Native protocol adapter for guowenye/qishui-api; no external Node service is required. */
internal class QishuiApiClient(
    private val sessionProvider: () -> QishuiSession,
    httpClient: OkHttpClient = com.lladlam.melox.core.network.MeloXHttpClient.shared,
) {
    private val http = httpClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build()
    private val cursors = ConcurrentHashMap<String, String>()
    private val passport = mapOf(
        "passport_jssdk_version" to "2.4.13", "passport_jssdk_type" to "normal",
        "is_from_ttaccountsdk" to "1", "aid" to "386088",
    )

    private suspend fun request(
        path: String, params: Map<String, String> = emptyMap(), body: RequestBody? = null,
        app: Boolean = false, session: QishuiSession = sessionProvider(),
    ): JSONObject = withContext(Dispatchers.IO) {
        val url = (if (app) "https://beta-luna.douyin.com".toHttpUrl() else ApiUrl).newBuilder()
            .encodedPath(path).apply { params.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        val builder = Request.Builder().url(url).header("Accept", "application/json")
            .header("User-Agent", if (path.contains("/h5/")) WebAgent else if (app) "Luna/19.1.0 Android" else "LunaPC/3.0.0(290101097)")
        if (path == "/luna/pc/me") builder.cacheControl(NoAuthCache)
        val credentials = session.cookie.takeIf(String::isNotBlank)
            ?: session.sessionId.takeIf(String::isNotBlank)?.let { "sessionid=$it" }
            ?: ""
        if (credentials.isNotBlank()) builder.header("Cookie", credentials)
        if (body != null) builder.post(body)
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("汽水音乐请求失败：HTTP ${response.code}（$path）")
            }
            val text = response.body.string()
            if (text.isBlank()) throw IOException(if (path.contains("/pc/search/"))
                "汽水音乐搜索未返回数据，请先登录；此接口可能需要上游 PC 签名" else "汽水音乐返回了空响应，请稍后重试")
            val json = runCatching { JSONObject(text) }
                .getOrElse { throw IOException("汽水音乐返回了无法解析的数据") }
            val info = json.optJSONObject("status_info")
            val code = json.optInt("status_code", json.optInt("error_code", info?.optInt("status_code", 0) ?: 0))
            if (code != 0) throw IOException("汽水音乐请求未获通过（$code），请检查登录状态后重试")
            val error = QishuiParsing.text(info, "status_msg")
            if (error.startsWith("ERR_")) throw IOException("汽水音乐暂未允许本次请求，请登录后重试")
            json
        }
    }

    private suspend fun post(path: String, body: JSONObject, session: QishuiSession = sessionProvider()) =
        request(path, body = body.toString().toRequestBody(Json), app = true, session = session)

    suspend fun search(
        query: String, page: Int, pageSize: Int, session: QishuiSession = sessionProvider(),
    ): MusicPage<MusicTrack> {
        val size = pageSize.coerceIn(1, 50)
        if (query.isBlank()) return MusicPage(emptyList(), page, size, 0, false)
        val key = "search:${query.trim()}:$size:"
        val cursor = if (page <= 1) "0" else cursors["$key$page"] ?: return MusicPage(emptyList(), page, size, hasMore = false)
        val params = mapOf(
            "aid" to "386088", "app_name" to "luna_pc", "region" to "cn", "geo_region" to "cn", "os_region" to "cn",
            "device_id" to session.deviceId, "iid" to session.installId, "fp" to session.deviceId,
            "version_name" to "3.0.0", "version_code" to "30000000", "channel" to "official", "build_mode" to "master",
            "ac" to "wifi", "tz_name" to "Asia/Shanghai", "device_platform" to "windows", "device_type" to "Windows",
            "os_version" to "Windows 11", "q" to query.trim(), "cursor" to cursor, "search_method" to "input",
        )
        val body = request("/luna/pc/search/track", params, session = session)
        val tracks = QishuiParsing.searchResources(body).mapNotNull(QishuiParsing::track).distinctBy { it.id }
        val next = QishuiParsing.text(body, "next_cursor").ifBlank { QishuiParsing.text(body, "cursor") }
        val more = body.optBoolean("has_more", false) && next.isNotBlank() && next != cursor && tracks.isNotEmpty()
        if (more) cursors["$key${page.coerceAtLeast(1) + 1}"] = next
        else cursors.remove("$key${page.coerceAtLeast(1) + 1}")
        // Search batch size is determined by upstream, so never discard returned items.
        return MusicPage(tracks, page, tracks.size.coerceAtLeast(size), hasMore = more)
    }

    suspend fun home(limit: Int): MusicHomeFeed {
        val body = post("/luna/discover/mix", JSONObject().put("count", limit.coerceIn(1, 50)))
        val playlists = QishuiParsing.objects(body.optJSONArray("inner_block")).flatMap { QishuiParsing.objects(it.optJSONArray("resources")) }
            .mapNotNull(QishuiParsing::playlist).distinctBy { it.id }.take(limit)
        return MusicHomeFeed(recommendedPlaylists = playlists)
    }

    suspend fun playlist(
        playlist: MusicPlaylistSummary, page: Int, pageSize: Int, session: QishuiSession = sessionProvider(),
    ): MusicPlaylistDetail {
        require(playlist.id.source == MusicSource.Qishui)
        val size = pageSize.coerceIn(1, 100)
        val key = "playlist:${playlist.id.value}:$size:"
        val cursor = if (page <= 1) "" else cursors["$key$page"] ?: return MusicPlaylistDetail(playlist, emptyList())
        val body = post("/luna/playlist/detail", JSONObject().put("playlist_id", playlist.id.value).put("count", size)
            .apply { if (cursor.isNotEmpty()) put("cursor", cursor) }, session)
        val tracks = QishuiParsing.objects(body.optJSONArray("media_resources")).mapNotNull(QishuiParsing::track).distinctBy { it.id }
        val next = QishuiParsing.text(body, "next_cursor")
        val more = next.isNotBlank() && next != cursor && body.optBoolean("has_more", true) && tracks.isNotEmpty()
        if (more) cursors["$key${page + 1}"] = next
        val summary = body.optJSONObject("playlist")?.let(QishuiParsing::playlist) ?: playlist
        val total = summary.trackCount?.toLong() ?: ((page - 1L) * size + tracks.size + if (more) 1 else 0)
        return MusicPlaylistDetail(summary, tracks, total, more)
    }

    suspend fun seo(id: MusicResourceId): JSONObject {
        require(id.source == MusicSource.Qishui)
        return request("/luna/h5/seo_track", mapOf("track_id" to id.value, "device_platform" to "web"), app = true)
    }

    suspend fun playbackBody(track: MusicTrack, quality: AudioQualityTier): JSONObject {
        require(track.id.source == MusicSource.Qishui)
        if (sessionProvider().isLoggedIn) {
            try {
                val body = post("/luna/media-player", JSONObject().put("media_id", track.id.value)
                    .put("media_type", "track").put("queue_type", "").put("enable_refresh_api", false).put("enable_dash", false))
                val infos = QishuiParsing.objects(body.optJSONArray("player_infos"))
                val info = infos.firstOrNull { QishuiParsing.text(it, "media_id") == track.id.value }
                    ?: infos.singleOrNull()
                if (info != null) {
                    val normalized = JSONObject().put("track_player", info)
                    if (QishuiParsing.audio(normalized, track.durationMs, quality) != null) return normalized
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                // The H5 endpoint may still provide an explicitly identified preview.
            }
        }
        return seo(track.id)
    }

    suspend fun profile(session: QishuiSession = sessionProvider()): MusicAccountSummary? {
        if (!session.isLoggedIn) return null
        val response = request("/luna/pc/me", mapOf("aid" to "386088"), session = session)
        val user = response.optJSONObject("my_info") ?: response.optJSONObject("user") ?: response
        val id = QishuiParsing.text(user, "id").ifBlank { session.userId }
        if (id.isBlank()) throw IOException("汽水音乐账号状态已失效，请重新登录")
        return MusicAccountSummary(MusicSource.Qishui, id, QishuiParsing.text(user, "nickname").ifBlank { "汽水音乐用户" },
            subtitle = if (user.optBoolean("is_vip")) "汽水音乐 VIP" else "汽水音乐")
    }

    suspend fun userPlaylists(page: Int, pageSize: Int): MusicPage<MusicPlaylistSummary> {
        if (!sessionProvider().isLoggedIn) throw IOException("请先登录汽水音乐")
        val size = pageSize.coerceIn(1, 100)
        val response = request("/luna/pc/me/playlist", mapOf("aid" to "386088", "iid" to "27960026095955", "version_code" to "30020100"))
        val all = QishuiParsing.objects(response.optJSONArray("playlists")).mapNotNull(QishuiParsing::playlist).distinctBy { it.id }
        return MusicPage(all.drop(((page - 1L) * size).coerceIn(0, all.size.toLong()).toInt()).take(size), page, size, all.size.toLong())
    }

    class Qr(val token: String, val link: String, val frontier: Boolean, initialCookies: Map<String, String>) {
        val initialCookies = initialCookies.toMap()
        val cookies = initialCookies.toMutableMap()
    }
    enum class QrStatus { Waiting, Scanned, Confirmed, Expired, RateLimited, VerificationRequired }
    data class QrState(val status: QrStatus, val session: QishuiSession? = null)

    suspend fun createQr(computerName: String): Qr {
        val cookies = linkedMapOf<String, String>()
        val url = passportUrl("/passport/web/get_qrcode/", mapOf(
            "next" to "https://api.qishui.com", "need_logo" to "false", "need_short_url" to "false", "is_new_login" to "1",
        ))
        val response = passportRequest(url, cookies).body
        val data = response.optJSONObject("data") ?: response
        checkPassportError(passportError(response, data))
        val token = QishuiParsing.text(data, "token")
        val indexUrl = QishuiParsing.text(data, "qrcode_index_url")
        val scanUrl = scanLoginUrl(indexUrl, computerName)
        if (token.isBlank() || scanUrl == null) throw IOException("汽水音乐未返回有效的登录二维码")
        return Qr(token, scanUrl, data.optBoolean("is_frontier"), cookies)
    }

    suspend fun pollQr(qr: Qr): QrState {
        val form = FormBody.Builder().add("need_logo", "false").add("need_short_url", "false")
            .add("is_frontier", qr.frontier.toString()).add("token", qr.token)
            .add("is_new_login", "1").add("next", "https://api.qishui.com").build()
        val url = passportUrl("/passport/web/check_qrconnect/", mapOf("iid" to "27960026095955"))
        val (response, location, redirected) = passportRequest(url, qr.cookies, form)
        val data = response.optJSONObject("data") ?: response
        when (val error = passportError(response, data)) {
            2 -> return QrState(QrStatus.Expired)
            7 -> return QrState(QrStatus.RateLimited)
            2046 -> return QrState(QrStatus.VerificationRequired)
            else -> checkPassportError(error)
        }
        val status = QishuiParsing.text(data, "status").trim().lowercase()
        if (status in setOf("expired", "expire", "timeout", "cancelled", "canceled", "refused")) {
            return QrState(QrStatus.Expired)
        }
        val confirmed = status in setOf("3", "confirmed", "success") || data.optBoolean("logged_in") ||
            (status.isBlank() && redirected && (location != null || sessionCredential(qr) != null))
        if (!confirmed) {
            return QrState(if (status in setOf("2", "scanned", "scaned")) QrStatus.Scanned else QrStatus.Waiting)
        }
        var callback = location ?: QishuiParsing.text(data, "redirect_url").takeIf(String::isNotBlank)
        var callbackBase = url
        for (hop in 0 until 3) {
            val target = callback ?: break
            if (sessionCredential(qr) != null) break
            val next = callbackBase.resolve(target)
                ?.takeIf { it.isHttps && it.host == ApiUrl.host && it.port == ApiUrl.port &&
                    it.username.isEmpty() && it.password.isEmpty() }
                ?: throw IOException("汽水音乐返回了无效的登录回调")
            callback = passportRequest(next, qr.cookies, callback = true).location
            callbackBase = next
        }
        val session = sessionCredential(qr)?.let {
            QishuiSession(sessionId = it, cookie = cookieHeader(qr.cookies))
        }
        return QrState(QrStatus.Confirmed, session)
    }

    private fun passportUrl(path: String, params: Map<String, String>): HttpUrl =
        ApiUrl.newBuilder().encodedPath(path).apply {
            (passport + params).forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()

    private data class PassportResponse(val body: JSONObject, val location: String?, val redirected: Boolean)

    private suspend fun passportRequest(
        url: HttpUrl,
        cookies: MutableMap<String, String>,
        form: FormBody? = null,
        callback: Boolean = false,
    ): PassportResponse = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url).cacheControl(NoAuthCache)
            .header("Accept", "application/json").header("User-Agent", WebAgent)
        if (cookies.isNotEmpty()) builder.header("Cookie", cookieHeader(cookies))
        if (form != null) {
            (cookies["passport_csrf_token"] ?: cookies["passport_csrf_token_default"])
                ?.let { builder.header("x-tt-passport-csrf-token", it) }
            builder.post(form)
        }
        http.newCall(builder.build()).execute().use { response ->
            val redirected = response.code in 300..399
            val location = response.header("Location")?.takeIf { redirected }
            if (!response.isSuccessful && !redirected && !callback) {
                throw IOException("汽水音乐登录请求失败：HTTP ${response.code}")
            }
            response.headers.values("Set-Cookie").forEach { header ->
                // Passport may issue a cookie with a domain different from the API
                // hostname. Keep it in this QR flow and send it only to the API.
                val cookie = Cookie.parse(url, header)
                val pair = header.substringBefore(';').trim().split('=', limit = 2)
                if (pair.size == 2) {
                    val (name, value) = pair
                    if (value.isEmpty() || cookie?.expiresAt?.let { it <= System.currentTimeMillis() } == true) {
                        cookies.remove(name)
                    } else {
                        cookies[name] = value
                    }
                }
            }
            val json = if (callback) {
                JSONObject()
            } else {
                val text = response.body.string()
                runCatching { JSONObject(text) }.getOrElse {
                    if (!redirected) throw IOException("汽水音乐返回了无法解析的登录数据")
                    JSONObject()
                }
            }
            PassportResponse(json, location, redirected)
        }
    }

    private fun passportError(response: JSONObject, data: JSONObject): Int =
        data.optInt("error_code").takeIf { it != 0 }
            ?: response.optInt("error_code", response.optInt("status_code"))

    private fun checkPassportError(code: Int) {
        if (code != 0) throw IOException("汽水音乐登录请求未获通过（$code）")
    }

    private fun cookieHeader(cookies: Map<String, String>): String =
        cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }

    private fun sessionCredential(qr: Qr): String? =
        sequenceOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt").firstNotNullOfOrNull { name ->
            qr.cookies[name]?.takeIf { it != qr.initialCookies[name] }
        }

    companion object {
        const val WebAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36"
        private val ApiUrl = "https://api.qishui.com".toHttpUrl()
        private val NoAuthCache = CacheControl.Builder().noCache().noStore().build()
        private val Json = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * The live desktop scan-login page. Upstream's `qrcode_index_url` still embeds
 * the retired `ucenter_web/app/sdk-next` path (HTTP 404). The token in the
 * scan URL can differ from the token used to poll Passport.
 */
internal fun scanLoginUrl(indexUrl: String, computerName: String): String? {
    val token = indexUrl.toHttpUrlOrNull()?.queryParameter("token")?.takeIf(String::isNotBlank) ?: return null
    return "https://bff-pc.qishui.com/light/invoke/scan_login".toHttpUrl().newBuilder()
        .addQueryParameter("token", token)
        .addQueryParameter("os", "Windows")
        .addQueryParameter("computer_name", computerName.ifBlank { "MeloX" })
        .build().toString()
}
