package com.lladlam.melox.core.network

import android.content.Context
import android.content.SharedPreferences

/**
 * 网易云收藏写库失败的「补写队列」。
 *
 * 背景：收藏点赞是一次 `POST /api/song/like` 的**非幂等**写库。以前一旦这条请求
 * 在网络抖动 / 限流 / 短暂未登录时失败，本地歌单照样乐观更新——用户以为收藏好了，
 * 第二天「我喜欢的音乐」服务端真值一刷新，这首歌就消失了。
 *
 * 队列设计原则：
 *  - 只记 `(songId, desired)`，不记时间戳；同首歌反复点按最后一次意图为准。
 *  - 一次成功或被服务端明确拒绝都会从队列里删掉。
 *  - 没登录 / cookie 过期不排进队列（那种失败重试多少次都不会成功）。
 *  - 顺序持久化（`SharedPreferences` 一个 JSON 数组），重启进程后仍在。
 */
object NeteaseFavoriteOutbox {
    private const val PREFS_NAME = "melox_netease_favorite_outbox"
    private const val KEY_QUEUE = "queue"
    private const val MAX_ENTRIES = 500

    private var prefs: SharedPreferences? = null

    /** 由 Application 启动时注入（与 [NeteaseFavoriteSync] 的 cookie supplier 同一处）。 */
    fun install(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun contains(songId: Long): Boolean = read().any { it.first == songId }

    fun enqueue(songId: Long, liked: Boolean) {
        if (songId <= 0L) return
        synchronized(this) {
            val current = read().filterNot { it.first == songId }
            val next = (current + (songId to liked)).takeLast(MAX_ENTRIES)
            write(next)
        }
    }

    fun clear(songId: Long) {
        synchronized(this) {
            val next = read().filterNot { it.first == songId }
            if (next.size != read().size) write(next)
        }
    }

    /** 弹出一条待补写项（用于重试驱动器）。 */
    fun peek(): Pair<Long, Boolean>? = synchronized(this) { read().firstOrNull() }

    /** 队列大小，仅供诊断日志 / 设置页显示。 */
    fun size(): Int = read().size

    private fun read(): List<Pair<Long, Boolean>> {
        val raw = prefs?.getString(KEY_QUEUE, null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optLong("id", 0L)
                    if (id > 0L) add(id to item.optBoolean("liked", false))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun write(queue: List<Pair<Long, Boolean>>) {
        val array = org.json.JSONArray()
        queue.forEach { (id, liked) -> array.put(org.json.JSONObject().put("id", id).put("liked", liked)) }
        prefs?.edit()?.putString(KEY_QUEUE, array.toString())?.apply()
    }
}
