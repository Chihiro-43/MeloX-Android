package com.lladlam.melox.ui.glass

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import io.github.neoruaa.glasmio.glass.render.Backdrop
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * 播放页**整窗像素快照**（源窗口内拍平），供 Popup 里的玻璃弹层采样。
 *
 * 🔴🔴 2026-12-15 真机实证（决定性）：
 *   播放页的整屏录制层（`LayerBackdrop`，Popup 里用 `drawLayer` 重放）**只带出矢量内容**
 *   —— 状态栏文字、歌名、进度条、按钮、音量条都在；而**封面图**与**背景流光/模糊层**
 *   完全是透明的（品红探针打底后那块区域整片露品红）。
 *   玻璃采到的就是这张「几乎全透明的空图层」⇒ 材质只能输出一块中性灰，
 *   与页面颜色完全无关（换封面、换背景色，面板灰值不动 118±3）。
 *
 *   成因：跨窗口重放 display list 时，图内嵌套的 GraphicsLayer / RenderEffect
 *   （封面圆角层、背景 blur 层）不跟着出来。库自己也认这件事——`SharedGlassBackdrop`
 *   的注释写着「instead of replaying the display list (including nested blur and
 *   navigation layers)」，而它真正的拍平手段 `rememberDetachedSharedGlassBackdrop`
 *   → `HardwareBufferRenderer` **要求 SDK ≥ 34**；本机是 33 ⇒ 库这条兜底直接 return。
 *
 *   ⇒ 自己拍平：在**源窗口**用 `PixelCopy` 取整窗像素（封面、模糊、渐变全在里面），
 *     再当背板 1:1 画进弹窗的玻璃局部坐标里。这样材质吃到的是真实页面，
 *     折射/通透才有东西可折。
 */
val LocalPlayerGlassSnapshot = staticCompositionLocalOf<State<ImageBitmap?>> {
    mutableStateOf(null)
}

/**
 * 把整窗快照画到玻璃的局部坐标里。
 *
 * 坐标：弹窗里玻璃节点 `positionInWindow()` + 弹窗自身在屏幕上的原点 = 屏幕像素坐标，
 * 而 `PixelCopy` 出来的位图就是屏幕像素（窗口铺满整屏、原点 (0,0)）⇒ 平移即 1:1 对齐。
 */
class MeloXSnapshotBackdrop(
    private val image: () -> ImageBitmap?,
    private val windowOrigin: () -> Offset,
) : Backdrop {

    override val isCoordinatesDependent: Boolean get() = true

    override fun observeSourceChanges(observer: () -> Unit): () -> Unit = {}

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        val bitmap = image() ?: return
        val glass = coordinates ?: return
        if (!glass.isAttached) return
        val inWindow = glass.positionInWindow()
        val origin = windowOrigin()
        drawImage(
            image = bitmap,
            topLeft = Offset(-(origin.x + inWindow.x), -(origin.y + inWindow.y)),
        )
    }
}

/** 弹窗里算「本窗口在屏幕上的原点」，供 [MeloXSnapshotBackdrop] 用。 */
@Composable
fun rememberGlassWindowOrigin(): () -> Offset {
    val view = LocalView.current
    return androidx.compose.runtime.remember(view) {
        val buffer = IntArray(2)
        return@remember {
            view.getLocationOnScreen(buffer)
            Offset(buffer[0].toFloat(), buffer[1].toFloat())
        }
    }
}

/**
 * 在**源窗口**把当前整窗像素拍平成位图（含封面、背景模糊等一切合成结果）。
 *
 * 只用于「菜单打开」这种页面静止的时刻：PixelCopy 是 GPU 回读，别每帧调。
 * 位图实例保持不变 ⇒ Skia 纹理只上传一次，后续采样是零拷贝。
 */
suspend fun capturePlayerGlassSnapshot(view: View): ImageBitmap? {
    val window = view.findWindow() ?: return null
    val width = view.width
    val height = view.height
    if (width <= 0 || height <= 0) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val ok = suspendCancellableCoroutine { cont ->
        PixelCopy.request(
            window,
            bitmap,
            { result -> if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS) },
            Handler(Looper.getMainLooper()),
        )
    }
    if (!ok) {
        bitmap.recycle()
        return null
    }
    return bitmap.asImageBitmap()
}

private fun View.findWindow(): Window? {
    var context: Context? = this.context
    while (context is ContextWrapper) {
        if (context is Activity) return context.window
        context = context.baseContext
    }
    return null
}
