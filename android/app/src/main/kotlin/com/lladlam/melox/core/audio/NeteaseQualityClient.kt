package com.lladlam.melox.core.audio

import android.util.Log
import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.remoteconfig.MeloXHotStrategies
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class NeteasePlaybackSource(
    val url: String,
    val bitrate: Int?,
    val format: String?,
    val quality: MusicQuality?,
)

class NeteasePlaybackUnavailableException(
    message: String,
    cause: Throwable? = null,
) : MeloXPlaybackUnavailableException(message, cause)

/**
 * Android port of the quality-sensitive parts of MeloX NeteaseAPI.
 *
 * The fallback order, level names, FLAC encodeType and sky/c51 handling mirror
 * the Swift implementation. A real MUSIC_U session is preserved for every
 * candidate request; logged-in playback never falls back to anonymous outer-url.
 */
class NeteaseQualityClient(
    private val cookieProvider: () -> String = { "" },
    private val httpClient: OkHttpClient = com.lladlam.melox.core.network.MeloXHttpClient.shared,
) {
    private val syntheticDeviceId: String = randomHex(26).uppercase()

    suspend fun audioAvailability(songId: Long): SongAudioAvailability =
        withContext(Dispatchers.IO) { audioAvailabilityBlocking(songId) }

    fun audioAvailabilityBlocking(songId: Long): SongAudioAvailability {
        if (songId <= 0L) return SongAudioAvailability.Unknown
        return runCatching {
            val songs = JSONArray().put(JSONObject().put("id", songId))
            val response = eapi(
                uri = "/api/v3/song/detail",
                data = JSONObject().put("c", songs.toString()),
            )
            parseAvailability(response, songId)
        }.getOrDefault(SongAudioAvailability.Unknown)
    }

    fun playbackSourceBlocking(
        songId: Long,
        requestedQuality: MusicQuality,
    ): NeteasePlaybackSource {
        val currentCookie = cookieProvider()
        val loggedIn = NeteaseSessionStore.containsMusicU(currentCookie)
        val availability = audioAvailabilityBlocking(songId)
        var lastRequestError: Exception? = null
        var serverReportedUnavailable = false
        // Signed `compat` strategy: cap the request at 高品质 so lossless and
        // immersive endpoints can be abandoned remotely.
        val effectiveQuality = if (MeloXHotStrategies.neteaseCompatMode()) {
            if (requestedQuality.ordinal > MusicQuality.High.ordinal) MusicQuality.High else requestedQuality
        } else {
            requestedQuality
        }
        val candidates = effectiveQuality.playbackCandidates(availability)
        if (availability.isKnown && candidates.isEmpty()) {
            serverReportedUnavailable = true
        }

        for (candidate in candidates) {
            try {
                val payload = JSONObject()
                    .put("ids", "[$songId]")
                    .put("level", candidate.apiLevel)
                    .put("encodeType", "flac")
                if (candidate.requiresImmersiveType) {
                    payload.put("immerseType", "c51")
                }

                val response = eapi(
                    uri = "/api/song/enhance/player/url/v1",
                    data = payload,
                    authenticated = loggedIn,
                    cookieHeaderOverride = currentCookie.takeIf(String::isNotBlank),
                    clientOsOverride = "pc".takeIf { candidate == MusicQuality.Dolby },
                )
                val sources = response.optJSONArray("data") ?: throw IOException("网易云音频接口响应缺少 data")
                val source = (0 until sources.length())
                    .asSequence()
                    .mapNotNull(sources::optJSONObject)
                    .firstOrNull { it.optLong("id", -1L) == songId }
                val sourceCode = source?.optInt("code", 200) ?: 200
                if (sourceCode == 408 || sourceCode == 429 || sourceCode in 500..599) {
                    throw IOException("网易云音频接口暂时不可用：$sourceCode")
                }
                val rawUrl = source?.optString("url")?.takeIf(::isUsableHttpUrl)
                if (source == null || rawUrl == null || isPreviewSource(source)) {
                    serverReportedUnavailable = true
                    continue
                }

                val actual = resolvedQuality(source, candidate)

                MusicQualityRuntime.recordActual(
                    songId = songId,
                    requested = requestedQuality,
                    actual = actual,
                    bitrate = source.optInt("br").takeIf { it > 0 },
                    format = source.optString("type").takeIf(String::isNotBlank),
                )
                Log.i(
                    TAG,
                    "Playback quality resolved: song=$songId requested=${requestedQuality.apiLevel} candidate=${candidate.apiLevel} actual=${actual?.apiLevel ?: "unknown"} bitrate=${source.optInt("br")}",
                )
                return NeteasePlaybackSource(
                    url = secureUrl(rawUrl),
                    bitrate = source.optInt("br").takeIf { it > 0 },
                    format = source.optString("type").takeIf(String::isNotBlank),
                    quality = actual,
                )
            } catch (error: IOException) {
                lastRequestError = error
            } catch (error: org.json.JSONException) {
                lastRequestError = error
            }
        }

        terminalPlaybackFailure(
            loggedIn = loggedIn,
            serverReportedUnavailable = serverReportedUnavailable,
            requestedQuality = requestedQuality,
            lastError = lastRequestError,
        )?.let { throw it }

        MusicQualityRuntime.recordActual(
            songId = songId,
            requested = requestedQuality,
            actual = MusicQuality.Standard,
            bitrate = null,
            format = "mp3",
        )
        Log.w(TAG, "Playback quality fallback: song=$songId requested=${requestedQuality.apiLevel} actual=standard authenticated=false")
        return NeteasePlaybackSource(
            url = "https://music.163.com/song/media/outer/url?id=$songId",
            bitrate = null,
            format = "mp3",
            quality = MusicQuality.Standard,
        )
    }

    internal companion object {
        const val TAG = "MeloXQuality"

        fun terminalPlaybackFailure(
            loggedIn: Boolean,
            serverReportedUnavailable: Boolean,
            requestedQuality: MusicQuality,
            lastError: Throwable?,
        ): IOException? = when {
            // An inconclusive candidate may have worked if its request had completed.
            // Do not enter the no-source cooldown or skip based on a partial result.
            serverReportedUnavailable && lastError != null -> IOException("网易云音质协商未完成，可重试", lastError)
            serverReportedUnavailable -> NeteasePlaybackUnavailableException(
                "网易云未返回可播放的 ${requestedQuality.title} 音源，且 MeloX 降级链路也没有可用资源",
                lastError,
            )
            loggedIn -> IOException("网易云音频接口请求失败", lastError)
            else -> null
        }

        fun resolvedQuality(source: JSONObject, candidate: MusicQuality): MusicQuality? {
            MusicQuality.fromApiLevel(source.optString("level"))?.let { return it }
            if (candidate == MusicQuality.Dolby) {
                throw IOException("网易云未确认杜比全景声音质")
            }
            return null
        }

        fun parseAvailability(response: JSONObject, songId: Long): SongAudioAvailability {
            fun findSong(rows: JSONArray?): JSONObject? = rows?.let { entries ->
                (0 until entries.length()).asSequence()
                    .mapNotNull(entries::optJSONObject)
                    .firstOrNull { it.optLong("id") == songId }
            }

            val song = findSong(response.optJSONArray("songs")) ?: return SongAudioAvailability.Unknown
            val privilege = findSong(response.optJSONArray("privileges"))
            val embeddedPrivilege = song.optJSONObject("privilege")

            fun maxQuality(privilege: JSONObject?): MusicQuality? {
                if (privilege == null) return null
                val level = privilege.optString("playMaxBrLevel").takeUnless { it.isBlank() || it == "null" }
                    ?: privilege.optString("maxBrLevel")
                return MusicQuality.fromApiLevel(level)
            }

            fun resource(key: String): SongAudioResource? {
                val value = song.optJSONObject(key) ?: return null
                return SongAudioResource(
                    bitrate = value.optInt("br").takeIf { it > 0 },
                    sampleRate = value.optInt("sr").takeIf { it > 0 },
                    size = value.optLong("size").takeIf { it > 0L },
                )
            }

            val keys = listOf("l", "m", "h", "sq", "hr", "je", "sk", "jm", "dl")
            val privilegeFlags = (privilege?.optInt("flag") ?: 0).coerceAtLeast(0) or
                (embeddedPrivilege?.optInt("flag") ?: 0).coerceAtLeast(0)
            val maxQuality = maxQuality(privilege) ?: maxQuality(embeddedPrivilege)

            return SongAudioAvailability(
                standard = resource("l"),
                medium = resource("m"),
                high = resource("h"),
                lossless = resource("sq"),
                hiResolution = resource("hr"),
                highDefinitionSurround = resource("je"),
                immersiveSurround = resource("sk"),
                ultraClearMaster = resource("jm"),
                dolby = resource("dl"),
                privilegeFlags = privilegeFlags,
                isKnown = keys.any(song::has) || maxQuality != null,
                maxQuality = maxQuality,
            )
        }

        /** NetEase may return a valid HTTP URL for a 30-second preview. */
        fun isPreviewSource(source: JSONObject): Boolean {
            val freeTrialInfo = source.opt("freeTrialInfo")
            if (freeTrialInfo != null && freeTrialInfo != JSONObject.NULL) {
                when (freeTrialInfo) {
                    is JSONObject -> if (freeTrialInfo.length() > 0) return true
                    is JSONArray -> if (freeTrialInfo.length() > 0) return true
                    is String -> if (freeTrialInfo.isNotBlank() && freeTrialInfo != "null") return true
                }
            }
            val privilege = source.optJSONObject("freeTrialPrivilege") ?: return false
            return privilege.optBoolean("resConsumable", false) ||
                privilege.optBoolean("userConsumable", false) ||
                privilege.optInt("listenType", 0) > 0
        }
    }

    fun downloadSourceBlocking(
        songId: Long,
        requestedQuality: MusicQuality,
    ): NeteasePlaybackSource {
        val availability = audioAvailabilityBlocking(songId)
        val loggedIn = NeteaseSessionStore.containsMusicU(cookieProvider())
        var lastError: Throwable? = null
        for (candidate in requestedQuality.playbackCandidates(availability)) {
            try {
                val payload = JSONObject()
                    .put("id", songId)
                    .put("level", candidate.apiLevel)
                if (candidate.requiresImmersiveType) payload.put("immerseType", "c51")
                val response = eapi(
                    uri = "/api/song/enhance/download/url/v1",
                    data = payload,
                    authenticated = loggedIn,
                    cookieHeaderOverride = cookieProvider().takeIf(String::isNotBlank),
                    clientOsOverride = "pc".takeIf { candidate == MusicQuality.Dolby },
                )
                val data = response.optJSONObject("data")
                    ?: response.optJSONArray("data")?.optJSONObject(0)
                    ?: throw IOException("download route returned no source")
                if (isPreviewSource(data)) throw IOException("网易云返回试听下载音源")
                val rawUrl = data.optString("url").takeIf(::isUsableHttpUrl)
                    ?: throw IOException("download route returned no URL")
                val actual = resolvedQuality(data, candidate)
                return NeteasePlaybackSource(
                    url = secureUrl(rawUrl),
                    bitrate = data.optInt("br").takeIf { it > 0 },
                    format = data.optString("type").takeIf(String::isNotBlank),
                    quality = actual,
                )
            } catch (error: Throwable) {
                lastError = error
            }
        }
        // Upstream DownloadStore falls back to the ordinary playback source when
        // the account-specific download route is unavailable.
        return runCatching { playbackSourceBlocking(songId, requestedQuality) }
            .getOrElse { throw IOException("无法取得下载音源", lastError ?: it) }
    }

    private fun eapi(
        uri: String,
        data: JSONObject,
        authenticated: Boolean? = null,
        cookieHeaderOverride: String? = null,
        clientOsOverride: String? = null,
    ): JSONObject {
        val timestampMillis = System.currentTimeMillis()
        val cookieHeader = cookieHeaderOverride ?: cookieProvider()
        val cookies = NeteaseSessionStore.parseCookie(cookieHeader)
        val useAuthenticatedSession = authenticated
            ?: NeteaseSessionStore.containsMusicU(cookieHeader)

        val header = if (useAuthenticatedSession) {
            authenticatedEapiHeader(cookies, timestampMillis)
        } else {
            JSONObject()
                .put("os", "ios")
                .put("appver", "9.0.90")
                .put("osver", "18.0")
                .put("buildver", (timestampMillis / 1_000L).toString())
                .put("channel", "distribution")
                .put("requestId", "${timestampMillis}_0000")
                .put("__csrf", "")
        }

        clientOsOverride?.let { header.put("os", it) }

        val requestData = JSONObject(data.toString())
            .put("header", header)
            .put("e_r", false)
        val json = requestData.toString()
        val digest = md5Hex("nobody${uri}use${json}md5forencrypt")
        val encryptedPayload = "$uri-36cd479b6b5-$json-36cd479b6b5-$digest"
        val params = aesEcbEncrypt(
            encryptedPayload.toByteArray(Charsets.UTF_8),
            "e82ckenh8dichen8".toByteArray(Charsets.UTF_8),
        ).toHexUppercase()

        val path = uri.replace("/api/", "/eapi/")
        val requestBuilder = Request.Builder()
            .url("https://interface.music.163.com$path")
            .header(
                "User-Agent",
                if (useAuthenticatedSession) {
                    "NeteaseMusic 9.0.90/5038 (iPhone; iOS 16.2; zh_CN)"
                } else {
                    "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148"
                },
            )
            .header("Accept", "*/*")

        if (useAuthenticatedSession || clientOsOverride != null) {
            requestBuilder.header("Cookie", encodedCookieHeader(header))
        }

        val request = requestBuilder
            .post(FormBody.Builder().add("params", params).build())
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                throw IOException("网易云请求失败：HTTP ${response.code}")
            }
            if (body.isBlank()) throw IOException("网易云返回了空响应")
            val result = JSONObject(body)
            val code = result.optInt("code", response.code)
            if (code !in 200..299) {
                val message = result.optString("message")
                    .ifBlank { result.optString("msg") }
                    .ifBlank { "请求失败" }
                throw IOException("网易云请求失败（$code）：$message")
            }
            return result
        }
    }

    private fun authenticatedEapiHeader(
        cookies: Map<String, String>,
        timestampMillis: Long,
    ): JSONObject {
        val header = JSONObject()
            .put("osver", cookies["osver"] ?: "16.2")
            .put("deviceId", cookies["deviceId"] ?: syntheticDeviceId)
            .put("os", cookies["os"] ?: "iPhone OS")
            .put("appver", cookies["appver"] ?: "9.0.90")
            .put("versioncode", cookies["versioncode"] ?: "140")
            .put("mobilename", cookies["mobilename"] ?: "")
            .put("buildver", cookies["buildver"] ?: (timestampMillis / 1_000L).toString())
            .put("resolution", cookies["resolution"] ?: "1170x2532")
            .put("__csrf", cookies["__csrf"] ?: "")
            .put("channel", cookies["channel"] ?: "distribution")
            .put("requestId", "${timestampMillis}_${randomDigits(4)}")
        cookies["MUSIC_U"]?.takeIf(String::isNotBlank)?.let { header.put("MUSIC_U", it) }
        return header
    }

    private fun encodedCookieHeader(values: JSONObject): String {
        val keys = buildList {
            val iterator = values.keys()
            while (iterator.hasNext()) add(iterator.next())
        }.sorted()
        return keys.joinToString("; ") { key ->
            "${encodeURIComponent(key)}=${encodeURIComponent(values.optString(key))}"
        }
    }

    private fun secureUrl(url: String): String =
        if (url.startsWith("http://", ignoreCase = true)) {
            "https://${url.substringAfter("://")}"
        } else {
            url
        }

    private fun isUsableHttpUrl(value: String): Boolean =
        value.isNotBlank() &&
            !value.equals("null", ignoreCase = true) &&
            (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true))

    private fun encodeURIComponent(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun randomDigits(length: Int): String = buildString(length) {
        repeat(length) { append(('0'.code + SecureRandom().nextInt(10)).toChar()) }
    }

    private fun md5Hex(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun aesEcbEncrypt(data: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data)
    }

    private fun ByteArray.toHexUppercase(): String =
        joinToString("") { "%02X".format(it) }
}
