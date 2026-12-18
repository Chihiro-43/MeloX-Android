package com.lladlam.melox.ui.player.meilox

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade

/**
 * 🔴 2026-11-25：meilox `LocalPlayerArtwork` 的数据桥接。
 *
 * meilox 定义（`ui/component/player/Player.kt:67`，已逐字搬到
 * `ui/player/sheet/PlayerSheetLocals.kt`）：
 * ```kotlin
 * internal val LocalPlayerArtwork = staticCompositionLocalOf<Pair<String, Painter>?> { null }
 * ```
 * 迷你栏用它画 28dp 封面，并用 `AnimatedContent` 在换歌时做
 * `fadeIn(tween(400)) + scaleIn(0.92f)` 的淡入放大（`MiniPlayer.kt:386-411`）。
 *
 * 上一版**没有提供这个 local** ⇒ `artwork == null` ⇒ 封面整个不画
 * （真机截图里迷你栏左侧空白就是这个原因）。本文件补上：
 * 把 melox 的 `artworkUrl` 用 coil3 加载成 `Painter`，连同 url 一起塞进
 * `Pair<String, Painter>`（第一个元素用于 `AnimatedContent` 的 key 判等）。
 */
@Composable
fun rememberMeiloxArtwork(artworkUrl: String?): Pair<String, Painter>? {
    if (artworkUrl.isNullOrBlank()) return null
    val context = LocalContext.current
    val painter = rememberAsyncImagePainter(
        model = ImageRequest.Builder(context)
            .data(artworkUrl)
            .crossfade(false) // 淡入由 meilox 的 AnimatedContent 自己做，避免双层动画
            .build(),
    )
    // 🔴 2026-11-27：`LocalPlayerArtwork` 是 `staticCompositionLocalOf`，其值变化会让
    //   整棵子树（播放页 + 迷你栏 + overlay）**无条件重组**。原实现每次组合都新建
    //   `Pair` ⇒ 即使 url 与 painter 完全没变，也被判为「local 变了」⇒ 每次重组都
    //   全树重组（而 `LocalPlayerArtwork` 现在已上移到 sheet 外层，代价更大）。
    //   ⇒ 用 remember 把实例固定到 (url, painter) 上，恢复 stable 语义。
    return remember(artworkUrl, painter) { artworkUrl to painter }
}
