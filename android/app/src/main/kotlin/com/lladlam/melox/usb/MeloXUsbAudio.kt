package com.lladlam.melox.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import com.lladlam.melox.lan.MeloXCastAudioTap
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge

/**
 * USB exclusive output session.
 *
 * The transport underneath is NeriPlayer's native UAC1/UAC2 PCM engine (vendored as lib `_neri`,
 * see NERI_USB_NOTICE.md); this object keeps MeloX's existing device list, permission flow, volume
 * and playback hookups, and is responsible for opening/pausing/flushing/closing the engine.
 */
internal object MeloXUsbAudioSession {
    private const val TAG = "MeloXUsbAudio"

    /** Same perceptual curve NeriPlayer uses for its USB exclusive software volume. */
    private const val VOLUME_EXPONENT = 2.0

    /** Consecutive rejected PCM writes while playing before we consider the output broken. */
    private const val STALLED_CHUNK_LIMIT = 250

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val operations = Mutex()
    var devices by mutableStateOf<List<UsbDevice>>(emptyList())
        private set
    var device by mutableStateOf<UsbDevice?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var volume by mutableStateOf(1f)
        private set
    var description by mutableStateOf("")
        private set
    val active: Boolean get() = device != null

    private var app: Context? = null
    private var permissionAction = ""
    private var permissionTarget: Int? = null
    private var permission: CompletableDeferred<Boolean>? = null
    private var connection: UsbDeviceConnection? = null
    @Volatile private var handle = 0L
    @Volatile private var inputRate = 0
    @Volatile private var gain = 1f
    @Volatile private var playing = false
    @Volatile private var feedFailed = false
    @Volatile private var stalledChunks = 0
    private var monitor: Job? = null
    private var starting: Job? = null
    private var startingDevice: Int? = null

    private val directBuffers = ThreadLocal<ByteBuffer>()

    private fun directBuffer(size: Int): ByteBuffer {
        val capacity = maxOf(size, 64 * 1024)
        var buffer = directBuffers.get()
        if (buffer == null || buffer.capacity() < capacity) {
            buffer = ByteBuffer.allocateDirect(capacity)
            directBuffers.set(buffer)
        }
        buffer.clear()
        return buffer
    }

    /** Called on ExoPlayer's playback thread for every PCM block the tap observes. */
    private val pcmListener: (ByteArray) -> Unit = { bytes ->
        val current = handle
        if (current == 0L) return@pcmListener
        if (bytes.isEmpty() || bytes.size % 4 != 0) return@pcmListener
        val tapRate = MeloXCastAudioTap.format.sampleRate
        if (MeloXCastAudioTap.inputChannels != 2 || MeloXCastAudioTap.inputEncoding != C.ENCODING_PCM_16BIT) {
            feedFailed = true
            return@pcmListener
        }
        if (tapRate != inputRate) {
            // Song sample-rate switch: reconfigure the native pipeline's input side and resume.
            val prepared = UsbExclusiveNativeBridge.preparePlayerPcm(current, tapRate, 2, C.ENCODING_PCM_16BIT)
            if (!prepared) {
                feedFailed = true
                return@pcmListener
            }
            UsbExclusiveNativeBridge.setPlayerVolume(current, gain)
            inputRate = tapRate
            stalledChunks = 0
            if (playing && !UsbExclusiveNativeBridge.playPlayerPcm(current)) {
                feedFailed = true
                return@pcmListener
            }
        }
        val buffer = directBuffer(bytes.size)
        buffer.put(bytes, 0, bytes.size)
        buffer.flip()
        val written = UsbExclusiveNativeBridge.writePlayerPcm(current, buffer, 0, bytes.size, gain)
        if (written >= bytes.size) {
            stalledChunks = 0
        } else if (written <= 0 && playing) {
            if (++stalledChunks > STALLED_CHUNK_LIMIT) feedFailed = true
        }
    }

    private fun manager(context: Context) = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION") val target = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                permissionAction -> if (target?.deviceId == permissionTarget) {
                    // Verify with UsbManager as well, rather than trusting an exported broadcast's extra.
                    permission?.complete(target != null && manager(context).hasPermission(target))
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refreshDevices(context)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (target?.deviceId == permissionTarget) permission?.complete(false)
                    if (target != null && (target.deviceId == device?.deviceId || target.deviceId == startingDevice)) scope.launch {
                        stop(); error = "USB 设备已拔出，已恢复本机输出"
                        UsbAudioDiagnostics.result(error.orEmpty())
                    }
                    refreshDevices(context)
                }
            }
        }
    }

    fun refreshDevices(context: Context) {
        if (app == null) {
            app = context.applicationContext
            permissionAction = "${context.packageName}.USB_AUDIO_PERMISSION"
            val filter = IntentFilter(permissionAction).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(checkNotNull(app), receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }
        devices = manager(context).deviceList.values.filter { target ->
            (0 until target.interfaceCount).any { index ->
                target.getInterface(index).let { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.interfaceSubclass == 2 }
            }
        }
    }

    /** Tries the current stream rate first, then common DAC rates, and common PCM slot formats. */
    private fun openEngine(conn: UsbDeviceConnection, requestedRate: Int): Pair<Long, String> {
        check(UsbExclusiveNativeBridge.ensureLoaded()) { "USB 独占原生库（_neri）未能加载，请导出日志排查" }
        val rates = listOf(requestedRate, 48_000, 44_100).filter { it in 8_000..768_000 }.distinct()
        val formats = listOf(16 to 2, 24 to 3, 24 to 4, 32 to 4)
        var lastReason = ""
        for ((bits, subslot) in formats) {
            for (rate in rates) {
                val opened = UsbExclusiveNativeBridge.open(conn, rate, 2, bits, subslot)
                if (opened != 0L) {
                    return opened to "${rate}Hz · PCM16 → PCM${bits} · Neri UAC 独占"
                }
                lastReason = UsbExclusiveNativeBridge.lastOpenError()
                Log.w(TAG, "open failed: rate=$rate fmt=PCM$bits/$subslot reason=$lastReason")
            }
        }
        error("未找到 DAC 支持的输出格式（${lastReason.ifBlank { "未知原因" }}）")
    }

    private fun lastErrorOf(handle: Long): String {
        val report = UsbExclusiveNativeBridge.runtimeReport(handle)
        return Regex("lastError=([^\\s]+)").find(report)?.groupValues?.getOrNull(1)
            ?.takeUnless { it == "none" || it == "null" }
            .orEmpty()
    }

    suspend fun start(context: Context, target: UsbDevice): Boolean = withContext(Dispatchers.Main) {
        operations.withLock {
            if (device?.deviceId == target.deviceId) return@withLock true
            busy = true; error = null
            starting = kotlin.coroutines.coroutineContext[Job]
            startingDevice = target.deviceId
            UsbAudioDiagnostics.begin(target.vendorId, target.productId)
            var opened: UsbDeviceConnection? = null
            var native = 0L
            try {
                refreshDevices(context)
                val usb = manager(context)
                if (!usb.hasPermission(target)) {
                    val result = CompletableDeferred<Boolean>()
                    permissionTarget = target.deviceId; permission = result
                    val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    val request = PendingIntent.getBroadcast(context, target.deviceId,
                        Intent(permissionAction).setPackage(context.packageName), PendingIntent.FLAG_UPDATE_CURRENT or mutable)
                    try {
                        usb.requestPermission(target, request)
                        check(withTimeoutOrNull(60_000) { result.await() } == true && usb.hasPermission(target)) { "未获得 USB 权限或等待授权超时" }
                    } finally { permission = null; permissionTarget = null; request.cancel() }
                }
                closeStream()
                var openedDesc = ""
                val tapRate = MeloXCastAudioTap.format.sampleRate
                val tapChannels = MeloXCastAudioTap.inputChannels
                val tapEncoding = MeloXCastAudioTap.inputEncoding
                withContext(Dispatchers.IO) {
                    check(tapRate in 8_000..768_000) { "当前没有可用的播放输出格式，请先开始播放再启用 USB 独占" }
                    check(tapChannels == 2 && tapEncoding == C.ENCODING_PCM_16BIT) {
                        "当前解码输出不是双声道 PCM16，暂不能启用 USB 独占"
                    }
                    opened = usb.openDevice(target) ?: error("无法打开 USB 设备")
                    val conn = checkNotNull(opened)
                    val (engine, desc) = openEngine(conn, tapRate)
                    native = engine
                    openedDesc = desc
                    check(UsbExclusiveNativeBridge.preparePlayerPcm(native, tapRate, 2, C.ENCODING_PCM_16BIT)) {
                        "USB 音频管道初始化失败（${lastErrorOf(native).ifBlank { "unsupported_player_pcm_format" }}）"
                    }
                    UsbExclusiveNativeBridge.setPlayerBalance(native, 0f)
                    UsbExclusiveNativeBridge.setPlayerVolume(native, gain)
                    Log.i(TAG, "Neri engine opened: $openedDesc input=${tapRate}Hz")
                }
                com.lladlam.melox.dlna.DlnaSession.disconnect(resumeLocal = true)
                com.lladlam.melox.miplay.MiPlaySession.disconnect()
                com.lladlam.melox.lan.MeloXLanRuntime.stopCastSender()
                com.lladlam.melox.lan.MeloXLanRuntime.stopHostTogether()
                if (com.lladlam.melox.lan.MeloXLanRuntime.isGuestTogether()) com.lladlam.melox.lan.MeloXLanRuntime.stopGuestTogether()
                handle = native; native = 0
                connection = opened; opened = null
                inputRate = tapRate
                feedFailed = false
                stalledChunks = 0
                device = target; description = openedDesc
                MeloXCastAudioTap.attach(pcmListener)
                MeloXCastAudioTap.muteLocalOutput = true
                if (playing) {
                    check(UsbExclusiveNativeBridge.playPlayerPcm(handle)) {
                        "USB 输出启动失败（${lastErrorOf(handle).ifBlank { "start_player_pcm_failed" }}）"
                    }
                }
                monitor = scope.launch {
                    while (active) {
                        delay(200)
                        val current = handle
                        if (current == 0L) break
                        val report = UsbExclusiveNativeBridge.runtimeReport(current)
                        val detached = report.contains("deviceOnline=false")
                        val broken = detached || report.contains("transportFailed=true")
                        if (feedFailed || broken) {
                            val reason = lastErrorOf(current)
                            monitor = null
                            stopInternal(detached = detached)
                            error = when {
                                detached -> "USB 设备已断开，已恢复本机输出"
                                reason.isNotBlank() -> "USB 输出中断（$reason），已恢复本机输出"
                                else -> "USB 输出中断或歌曲格式改变，已恢复本机输出"
                            }
                            UsbAudioDiagnostics.result(error.orEmpty())
                            break
                        }
                    }
                }
                Log.i("MeloXUsbAudio", "Exclusive interface started: $description")
                UsbAudioDiagnostics.result("started")
                true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                error = failure.message ?: "USB 独占启动失败"
                UsbAudioDiagnostics.result(error.orEmpty())
                Log.w("MeloXUsbAudio", "Exclusive output failed: $error", failure)
                false
            }
            catch (failure: LinkageError) {
                error = "USB 原生驱动未能加载：${failure.message.orEmpty()}"
                UsbAudioDiagnostics.result(error.orEmpty())
                false
            }
            finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    if (native != 0L) {
                        UsbExclusiveNativeBridge.stop(native)
                        UsbExclusiveNativeBridge.close(native)
                    }
                    opened?.close()
                }
                busy = false; starting = null; startingDevice = null
            }
        }
    }

    suspend fun stop() = withContext(Dispatchers.Main) {
        starting?.takeUnless { it == kotlin.coroutines.coroutineContext[Job] }?.cancel()
        operations.withLock { closeStream() }
    }

    /** Monitor/tap-triggered stop that is already running under [operations]. */
    private suspend fun stopInternal(detached: Boolean) {
        closeStream(nativeAlreadyDetached = detached)
    }

    private suspend fun closeStream(nativeAlreadyDetached: Boolean = false) {
        // A monitor-triggered stop must not cancel its own cleanup midway.
        val previousMonitor = monitor; monitor = null
        if (previousMonitor != kotlin.coroutines.coroutineContext[Job]) previousMonitor?.cancel()
        val old = handle; handle = 0
        val wasActive = device != null
        if (wasActive) { MeloXCastAudioTap.detach(pcmListener); MeloXCastAudioTap.muteLocalOutput = false }
        device = null; description = ""; inputRate = 0; feedFailed = false; stalledChunks = 0
        val conn = connection; connection = null
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            if (old != 0L) {
                if (nativeAlreadyDetached) UsbExclusiveNativeBridge.markDeviceDetached(old)
                UsbExclusiveNativeBridge.stop(old)
                UsbExclusiveNativeBridge.close(old)
            }
            conn?.close()
        }
    }

    fun changeVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        // NeriPlayer applies a perceptual (x^2) curve so low system volumes are not too loud.
        gain = volume.toDouble().pow(VOLUME_EXPONENT).toFloat().coerceIn(0f, 1f)
        handle.takeIf { it != 0L }?.let { UsbExclusiveNativeBridge.setPlayerVolume(it, gain) }
    }

    fun onPlaybackChanged(isPlaying: Boolean) {
        playing = isPlaying
        val current = handle.takeIf { it != 0L } ?: return
        if (isPlaying) {
            UsbExclusiveNativeBridge.setPlayerVolume(current, gain)
            UsbExclusiveNativeBridge.playPlayerPcm(current)
        } else {
            UsbExclusiveNativeBridge.pausePlayerPcm(current)
        }
    }

    fun onSeek() {
        val current = handle.takeIf { it != 0L } ?: return
        if (UsbExclusiveNativeBridge.flushPlayerPcm(current) && playing) {
            UsbExclusiveNativeBridge.playPlayerPcm(current)
        }
    }

    fun release() { scope.launch { stop() } }
}
