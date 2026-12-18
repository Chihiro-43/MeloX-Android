package com.lladlam.melox.core.network

import android.content.Context
import com.lladlam.melox.core.account.NeteaseSessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 待补写队列的重试驱动器：进程启动后 + 每次回前台，把失败过的收藏再写一次。
 *
 * 失败过的收藏（网络抖动 / 短暂未登录）以前就丢了，第二天网易云按服务端真值刷新
 * 时这首歌就「消失」。队列 + 这个驱动器让写库从「尽力而为」变成「最终一定落地」，
 * 但代价严格受控：最多 [MAX_TRIES_PER_WAKE] 次 × 每次至少 [MIN_GAP_MS] ms 间隔。
 */
object NeteaseFavoriteOutboxDriver {
    private const val MIN_GAP_MS = 400L      // 任意两条补写请求之间的最小间隔
    private const val MAX_TRIES_PER_WAKE = 6 // 一次唤醒最多补写 6 首，避免长时间占用网络
    private const val RETRY_DELAY_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context) {
        val app = context.applicationContext
        // 启动后小延迟再试：网络/账号往往还没准备好。
        scope.launch { runQueue(app) }
        // 每次回前台再试一次。
        scope.launch {
            com.lladlam.melox.MeloXAppVisibility.foregroundStateFlow.collect { foreground ->
                if (foreground) runQueue(app)
            }
        }
    }

    private suspend fun runQueue(app: Context) {
        var tries = 0
        while (tries < MAX_TRIES_PER_WAKE) {
            val item = NeteaseFavoriteOutbox.peek() ?: return
            if (!NeteaseSessionStore.containsMusicU(NeteaseSessionStore.readCookie(app))) return
            tries++
            val ok = runCatching {
                NeteaseMusicOperationsClient(cookieProvider = { NeteaseSessionStore.readCookie(app) })
                    .setSongLiked(item.first, item.second)
            }.isSuccess
            if (ok) {
                NeteaseFavoriteOutbox.clear(item.first)
                delay(MIN_GAP_MS)
            } else {
                delay(RETRY_DELAY_MS)
            }
        }
    }
}
