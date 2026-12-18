package com.lladlam.melox.core.network

import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.library.NeteaseLibraryClient
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 网易云「收藏」写库的唯一入口。
 *
 * ⚠⚠ 以前每个入口各自 `runCatching { ops.setSongLiked(...) }`、发完不问结果：
 *   ① `delay(350)` 挂在**界面协程**上，退到后台/关掉播放页/划走快照就被取消 ⇒
 *      点击只改了界面和本地歌单，网易云端一条记录都没有——第二天以服务端为准，
 *      歌就「消失了」（2026-11-29 用户再报）。
 *   ② `PyncmdApiStore` 这类连本地收藏都不写的入口，点完纯粹是「看起来喜欢」。
 *   ⇒ 这里用一个**应用级**协程（SupervisorJob + IO）串行化每个 songId 的写入：
 *     界面怎么切都不影响落地，同一首歌的连点只按最后意图发请求。
 *
 * ⚠ 这里**只负责写**，不做「逐首对账」。2026-12-14 删掉了 `reconcileWithServer` /
 *   `isLiked`：它们全仓 0 调用，且注释承诺的「补回本地歌单」从未实现（函数体只调
 *   `submit` 写服务端）。而且 `isLiked` 内部是 `likedSongIdsBlocking` 整库翻页，
 *   逐首调用等于请求炸弹。
 *   ⇒ 列表级对齐统一由 `LibraryScreen.refreshLibrary()` + `reconcileLikedSongs()`
 *     负责：整表读服务端快照，用服务端自报的 `trackCount` 当裁决器，只在「服务端
 *     认为还有更多」时才把缓存补回来。⛔ 不要再加逐首读+写的对账。
 */
object NeteaseFavoriteSync {
    /**
     * 同一首歌两次点击之间的合并窗口。
     *
     * ⚠ 只合并**同一首歌**：网易云的点赞/云盘上传等写接口按「次」计频，
     *   跨歌串行化会让批量收藏变成几十秒（用户实际体验过「点了要等很久」）。
     *   跨请求的频率由 [retryNeteaseFavorite] 的单次重试（不做长循环）兜底。
     */
    private const val DEBOUNCE_MS = 350L
    private const val MAX_ATTEMPTS = 3

    private class Entry(val mutex: Mutex = Mutex()) {
        @Volatile var revision: Long = 0L
        @Volatile var desired: Boolean = false
    }

    private val entries = ConcurrentHashMap<Long, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 排一次收藏写入。
     *
     * @param queueOffline true 表示网络终究不可用时把最终状态记进待补写队列
     *   （[NeteaseFavoriteOutbox]），由下次 `onSongListed` 续写。手动点「喜欢」传 true：
     *   那是用户的明确意图，宁可晚到也不能丢；播放页的自动对齐传 false（读到了就写，
     *   写不上说明网络大概率断了，下次对账会重来）。
     * @param onResult 最终结果（只在对账时回调）；对账请求应返回**读到的服务端真值**，
     *   这样界面才能显示事实而不是意图。
     */
    fun submit(
        cookie: String,
        songId: Long,
        liked: Boolean,
        queueOffline: Boolean = true,
        onResult: (Result<Unit>) -> Unit = {},
    ) {
        if (songId <= 0L) return
        val entry = entries.computeIfAbsent(songId) { Entry() }
        synchronized(entry) {
            entry.revision++
            entry.desired = liked
        }
        scope.launch {
            delay(DEBOUNCE_MS)
            // 每首歌一把锁：连点时后面的写入等前面的落库，最终状态一定最后写入。
            entry.mutex.withLock {
                val desired = synchronized(entry) { entry.desired }
                val result = write(cookie, songId, desired, queueOffline)
                val cancelledByNewerWrite = synchronized(entry) {
                    val newer = entry.desired != desired
                    if (!newer) entries.remove(songId, entry)
                    newer
                }
                if (!cancelledByNewerWrite) onResult(result)
            }
        }
    }

    /** 兼容重载（上游调用点）：挂起等待真实写入结果。 */
    suspend fun submitAndWait(
        app: android.content.Context,
        songId: Long,
        liked: Boolean,
        cookie: String,
    ): Result<Unit> {
        if (songId <= 0L) return Result.failure(IllegalArgumentException("Invalid song ID"))
        val current = currentCookie(cookie)
        if (current.isBlank()) return Result.failure(IllegalStateException("请先登录网易云音乐"))
        return write(current, songId, liked, queueOffline = true)
    }

    /**
     * 兼容重载（上游调用点）：`submit(context, songId, liked) { ... }`。
     * 内部取当前登录 cookie，走本地「去抖 + 每歌一锁 + 失败落盘」同一条路径。
     */
    fun submit(
        context: android.content.Context,
        songId: Long,
        liked: Boolean,
        onResult: (Result<Unit>) -> Unit = {},
    ) {
        submit(currentCookie(NeteaseSessionStore.readCookie(context)), songId, liked, queueOffline = true, onResult = onResult)
    }

    private suspend fun write(cookie: String, songId: Long, liked: Boolean, queueOffline: Boolean): Result<Unit> {
        val result = runCatching {
            retryNeteaseFavorite(maxAttempts = MAX_ATTEMPTS) {
                // ⚠ 每次重试都现读 cookie：网易云的 MUSIC_U 会刷新，用启动时的旧 cookie
                //   重试只会一直拿到 301/401，最后被当成「网易云没保存」。
                NeteaseMusicOperationsClient(cookieProvider = { currentCookie(cookie) })
                    .setSongLiked(songId, liked)
            }
        }
        // ★ 2026-11-29 双写：`/api/song/like` 只写 like 关系，「我喜欢的音乐」歌单的
        //   trackIds 由服务端后台任务**异步**同步。于是出现「MeloX 显示已收藏、网易云
        //   官方 App 刷新后一会儿才出现」的错位（用户实测：收藏不立刻出现，但也没消失）。
        //   ⇒ like 成功后立即把 trackIds 也写一遍（playlist/manipulate/tracks 带
        //   imme:true 是立即生效的），两个数据源同时更新，App 刷新就能立刻看到。
        //   这一步失败不影响主结果：like 关系已经落库，歌不会丢。
        if (result.isSuccess) {
            runCatching { syncLikedPlaylistTrack(cookie, songId, liked) }
        }
        val error = result.exceptionOrNull()
        // 401/403/301 ⇒ 没登录/登录失效：不是网络问题，排进待补写队列毫无意义。
        val authFailure = error is NeteaseRequestException && error.code in setOf(301, 400, 401, 403)
        if (result.isSuccess) {
            NeteaseFavoriteOutbox.clear(songId)
        } else if (error !is CancellationException && !authFailure && (queueOffline || NeteaseFavoriteOutbox.contains(songId))) {
            NeteaseFavoriteOutbox.enqueue(songId, liked)
        }
        return result
    }

    /** 运行期 cookie 优先于提交时快照；两者都为空才回落到快照。 */
    private var cookieSupplier: (() -> String)? = null

    /** 「我喜欢的音乐」歌单 id（specialType == 5）缓存；按 cookie 失效。 */
    private var cachedLikedPlaylistId = 0L
    private var cachedLikedPlaylistCookie = ""

    /**
     * 把 like 关系同步到「我喜欢的音乐」歌单的 trackIds。
     *
     * 为什么需要：[setSongLiked] 写的 like 关系与歌单 trackIds 在服务端是**两套数据**，
     * 后者由后台任务异步同步。官方 App 的歌单页读的是 trackIds ⇒ 只写 like 会出现
     * 「网易云里没立刻出现」。这里用 playlist/manipulate/tracks（imme:true）立即补齐。
     *
     * 失败（如歌单已含/未含该歌、限流）一律吞掉：like 关系才是收藏的权威记录，
     * 这一步只影响「立刻可见」的体验。
     */
    private suspend fun syncLikedPlaylistTrack(cookie: String, songId: Long, liked: Boolean) {
        val effectiveCookie = currentCookie(cookie)
        if (!NeteaseSessionStore.containsMusicU(effectiveCookie)) return
        val playlistId = resolveLikedPlaylistId(effectiveCookie)
        if (playlistId <= 0L) return
        val ops = NeteaseMusicOperationsClient(cookieProvider = { currentCookie(cookie) })
        runCatching {
            if (liked) {
                ops.addSongToPlaylist(songId, playlistId)
            } else {
                ops.removeSongFromPlaylist(songId, playlistId)
            }
        }.onFailure {
            // 歌单本来就含/不含这首歌时服务端会报错，属正常幂等结果，只记日志。
            android.util.Log.w("NeteaseFavoriteSync", "trackIds sync skipped song=$songId pid=$playlistId", it)
        }
    }

    /** 取「我喜欢的音乐」歌单 id（specialType == 5），按 cookie 缓存一次。 */
    private suspend fun resolveLikedPlaylistId(cookie: String): Long {
        if (cachedLikedPlaylistId > 0L && cachedLikedPlaylistCookie == cookie) return cachedLikedPlaylistId
        val library = NeteaseLibraryClient(cookieProvider = { cookie })
        val userId = NeteaseSearchClient(cookieProvider = { cookie }).accountProfile(cookie).userId
        if (userId <= 0L) return 0L
        val id = kotlinx.coroutines.withContext(Dispatchers.IO) {
            library.userPlaylistsBlocking(userId)
        }.firstOrNull { it.specialType == 5 }?.id ?: return 0L
        cachedLikedPlaylistId = id
        cachedLikedPlaylistCookie = cookie
        return id
    }
    /** 由 Application 注入「当前 cookie」读取器（登录后不需要重启进程）。 */
    fun installCookieSupplier(supplier: () -> String) {
        cookieSupplier = supplier
    }

    private fun currentCookie(snapshot: String): String =
        cookieSupplier?.invoke()?.takeIf(String::isNotBlank) ?: snapshot
}
