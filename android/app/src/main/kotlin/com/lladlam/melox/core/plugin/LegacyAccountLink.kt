package com.lladlam.melox.core.plugin

import android.content.Context
import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.core.music.provider.ReviewedMigrationPackages
import com.lladlam.melox.core.provider.bilibili.BilibiliSessionStore
import com.lladlam.melox.core.provider.qishui.QishuiSessionStore
import com.lladlam.melox.core.provider.spotify.SpotifySessionStore
import com.lladlam.melox.core.provider.qqmusic.QQMusicSessionStore
import com.lladlam.melox.core.provider.kuwo.KuwoSessionStore
import com.lladlam.melox.core.provider.kugou.KugouSessionStore

/** Explicit host-side link, not a copy of a login. Never exposes cookie jars or refresh tokens to JS. */
internal object LegacyAccountLink {
    internal class Grant(val token: String, identity: String, val expiresAt: Long? = null,
        val fields: Map<String, String> = emptyMap(), val accountId: String? = null) {
        val fingerprint = PluginPackageTrust.sha256(identity.toByteArray(Charsets.UTF_8))
    }
    private val kugou = PluginAuthentication("session", "Cookie", "", setOf("gateway.kugou.com"),
        fields = listOf("userid", "token", "mid", "dfid"), cookieHeader = "userid={{userid}}; token={{token}}; mid={{mid}}; dfid={{dfid}}")
    internal fun policy(source: SourceId): Pair<MusicSource, PluginAuthentication>? = when (source.value) {
        "plugin:org.melox.kugou" -> MusicSource.Kugou to kugou
        "plugin:org.melox.kugou-lite" -> MusicSource.KugouLite to kugou.copy(domains = setOf("gateway.kugou.com", "kugouvip.kugou.com"))
        "plugin:org.melox.qqmusic" -> MusicSource.QQMusic to PluginAuthentication("session", "Cookie", "",
            setOf("u.y.qq.com", "c6.y.qq.com"), fields = listOf("uin", "qm_keyst"),
            cookieHeader = "uin={{uin}}; qqmusic_uin={{uin}}; qm_keyst={{qm_keyst}}")
        "plugin:org.melox.kuwo" -> MusicSource.Kuwo to PluginAuthentication("session", "Cookie", "",
            setOf("nplserver.kuwo.cn", "mobilist.kuwo.cn"), fields = listOf("uid", "loginSid"), cookieHeader = "uid={{uid}}")
        "plugin:org.melox.netease" -> MusicSource.Netease to PluginAuthentication("apiToken", "Cookie", "MUSIC_U=", setOf("music.163.com"))
        "plugin:org.melox.bilibili" -> MusicSource.Bilibili to PluginAuthentication("apiToken", "Cookie", "SESSDATA=", setOf("api.bilibili.com"))
        "plugin:org.melox.qishui" -> MusicSource.Qishui to PluginAuthentication("apiToken", "Cookie", "sessionid=", setOf("api.qishui.com"))
        "plugin:org.melox.spotify" -> MusicSource.Spotify to PluginAuthentication("apiToken", "Authorization", "Bearer ", setOf("api.spotify.com"))
        else -> null
    }
    // IDs are interpolated as numeric literals. Reject ambiguous or malformed imports too.
    fun validFields(source: SourceId, fields: Map<String, String>): Boolean {
        val key = when (source.value) {
            "plugin:org.melox.kugou", "plugin:org.melox.kugou-lite" -> "userid"
            "plugin:org.melox.qqmusic" -> "uin"
            "plugin:org.melox.kuwo" -> "uid"
            else -> return true
        }
        return fields[key]?.matches(Regex("[1-9][0-9]{0,18}")) == true && fields.values.all { field ->
            field.isNotEmpty() && field.all { it.code in 33..126 && it !in ";,\\\"{}" }
        }
    }
    fun approved(source: SourceId, archive: String, auth: PluginAuthentication): MusicSource? {
        val (legacy, exact) = policy(source) ?: return null
        return legacy.takeIf { auth == exact && archive in ReviewedMigrationPackages.approved(legacy) }
    }
    fun grant(app: Context, source: SourceId, archive: String, auth: PluginAuthentication): Grant? {
        val legacy = approved(source, archive, auth) ?: return null
        val grant = when (legacy) {
            MusicSource.QQMusic -> QQMusicSessionStore.read(app).let {
                if (!it.isLoggedIn) return null
                Grant("session", it.uin + ":" + it.musicKey, fields = mapOf("uin" to it.uin, "qm_keyst" to it.musicKey), accountId = it.uin)
            }
            MusicSource.Kuwo -> KuwoSessionStore.read(app).let {
                if (!it.isLoggedIn) return null
                Grant("session", it.userId + ":" + it.token, fields = mapOf("uid" to it.userId, "loginSid" to it.token), accountId = it.userId)
            }
            MusicSource.Kugou, MusicSource.KugouLite -> {
                val login = if (legacy == MusicSource.Kugou) KugouSessionStore.read(app) else KugouSessionStore.readLite(app)
                if (!login.isLoggedIn || login.platform.isLite != (legacy == MusicSource.KugouLite)) return null
                val user = login.userId.toString()
                Grant("session", "$user:${login.token}", fields = mapOf("userid" to user, "token" to login.token,
                    "mid" to login.mid, "dfid" to login.dfid.ifBlank { "-" }), accountId = user)
            }
            MusicSource.Netease -> {
                val cookie = NeteaseSessionStore.parseCookie(NeteaseSessionStore.readCookie(app))
                val token = cookie["MUSIC_U"] ?: return null
                Grant(token, token)
            }
            MusicSource.Bilibili -> BilibiliSessionStore.read(app).let { Grant(it.sessData, it.userId + ":" + it.sessData) }
            MusicSource.Qishui -> QishuiSessionStore.read(app).let {
                if (it.ticket.isNotBlank()) return null
                Grant(it.sessionId, it.userId + ":" + it.sessionId)
            }
            MusicSource.Spotify -> SpotifySessionStore.read(app).let {
                if (it.accountId.isBlank() || it.expiresAtEpochMs <= System.currentTimeMillis()) return null
                Grant(it.accessToken, it.accountId, it.expiresAtEpochMs)
            }
            else -> return null
        }
        if (!validFields(source, grant.fields) || grant.fields.keys != auth.fields.toSet() || grant.fields.values.any { field ->
                field.length !in 1..4096 || field.any { it.code !in 33..126 || it in ";,\\\"{}" }
            }) return null
        return grant.takeIf { it.token.length in 1..4096 && it.token.all { c -> c.code in 33..126 && c !in ";,\\\"" } }
    }
}
