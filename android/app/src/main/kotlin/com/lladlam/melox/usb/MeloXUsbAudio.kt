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
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import com.lladlam.melox.lan.MeloXCastAudioTap
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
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

    /** Pre-buffered PCM duration before starting USB transfers (avoids cold-start underruns). */
    private const val PREROLL_MS = 250

    /** Native ring buffer target duration; bigger cushion against Android audio thread jitter. */
    private const val RING_BUFFER_MS = 400

    /**
     * Max time to wait for ring space inside one PCM callback when backpressured.
     * Far below the 6s playback-position watchdog, and with a 400ms ring buffer it is rarely hit.
     */
    private const val MAX_BACKPRESSURE_WAIT_MS = 80L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val operations = Mutex()

    /** Serializes native PCM writes / flush / play / pause between ExoPlayer's audio thread and main thread. */
    private val streamLock = Any()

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
    @Volatile private var inputEncoding = C.ENCODING_PCM_16BIT
    @Volatile private var gain = 1f
    @Volatile private var playing = false
    @Volatile private var nativePlaying = false
    @Volatile private var prerollBytes = 0L
    @Volatile private var feedFailed = false
    private var monitor: Job? = null
    private var starting: Job? = null
    private var startingDevice: Int? = null

    private val directBuffers = ThreadLocal<ByteBuffer>()

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun isSupportedInput(encoding: Int, channels: Int): Boolean =
        channels == 2 && bytesPerSample(encoding) > 0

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

    private fun prerollTargetBytes(rate: Int, encoding: Int): Long {
        val bps = bytesPerSample(encoding).coerceAtLeast(2)
        return (rate.toLong() * 2L * bps.toLong() * PREROLL_MS.toLong() / 1000L).coerceAtLeast(4096L)
    }

    /**
     * Called on ExoPlayer's playback thread for every PCM block the tap observes.
     * Never drops partial writes while playing: backpressures briefly until the USB ring has space.
     */
    private val pcmListener: (ByteArray) -> Unit = pcm@{ bytes ->
        synchronized(streamLock) {
            val current = handle
            if (current == 0L || device == null) return@pcm
            // While paused ExoPlayer should not be writing; never block or overwrite paused stream.
            if (!playing) return@pcm

            val channels = MeloXCastAudioTap.inputChannels
            val encoding = MeloXCastAudioTap.inputEncoding
            if (!isSupportedInput(encoding, channels)) {
                feedFailed = true
                return@pcm
            }
            val frameBytes = 2 * bytesPerSample(encoding)
            if (bytes.isEmpty() || bytes.size % frameBytes != 0) return@pcm

            val tapRate = MeloXCastAudioTap.format.sampleRate
            if (tapRate !in 8_000..768_000) return@pcm

            if (tapRate != inputRate || encoding != inputEncoding) {
                val prepared = UsbExclusiveNativeBridge.preparePlayerPcm(current, tapRate, 2, encoding)
                if (!prepared) {
                    feedFailed = true
                    return@pcm
                }
                UsbExclusiveNativeBridge.configurePlayerBufferDuration(current, RING_BUFFER_MS)
                UsbExclusiveNativeBridge.setPlayerVolume(current, gain)
                inputRate = tapRate
                inputEncoding = encoding
                nativePlaying = false
                prerollBytes = 0L
            }

            val buffer = directBuffer(bytes.size)
            buffer.put(bytes, 0, bytes.size)
            buffer.flip()

            var offset = 0
            var waitedMs = 0L
            while (offset < bytes.size) {
                val remaining = bytes.size - offset
                val written = UsbExclusiveNativeBridge.writePlayerPcm(current, buffer, offset, remaining, gain)
                if (written > 0) {
                    offset += written
                    prerollBytes += written.toLong()
                    continue
                }
                // Ring buffer full (or write momentarily rejected). Never spin forever on audio thread.
                if (!playing || handle != current || device == null) return@pcm
                if (waitedMs >= MAX_BACKPRESSURE_WAIT_MS) {
                    Log.w(TAG, "PCM ring still full after ${waitedMs}ms, dropping tail of block (${remaining}B)")
                    break
                }
                LockSupport.parkNanos(5_000_000L)
                waitedMs += 5L
            }

            if (!nativePlaying && playing && prerollBytes >= prerollTargetBytes(inputRate, inputEncoding)) {
                if (UsbExclusiveNativeBridge.playPlayerPcm(current)) {
                    nativePlaying = true
                } else {
                    feedFailed = true
                }
            }
        }
    }

    private fun manager(context: Context) = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private fun audioManager(context: Context?) =
        context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** Reads current STREAM_MUSIC volume as 0..1 so USB exclusive follows hardware volume keys. */
    private fun systemVolumeFraction(): Float? {
        val am = audioManager(app) ?: return null
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return null
        return (am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max).coerceIn(0f, 1f)
    }

    private fun computeGain(value: Float): Float =
        value.coerceIn(0f, 1f).toDouble().pow(VOLUME_EXPONENT).toFloat().coerceIn(0f, 1f)

    private fun applyGainToEngine(current: Long) {
        gain = computeGain(volume)
        UsbExclusiveNativeBridge.setPlayerVolume(current, gain)
    }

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
        if (!active) {
            systemVolumeFraction()?.let { volume = it }
            gain = computeGain(volume)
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
                    check(isSupportedInput(tapEncoding, tapChannels)) {
                        "当前解码输出格式（${tapChannels}声道 / 编码${tapEncoding}）暂不支持，请先播放普通立体声曲目"
                    }
                    opened = usb.openDevice(target) ?: error("无法打开 USB 设备")
                    val conn = checkNotNull(opened)
                    val (engine, desc) = openEngine(conn, tapRate)
                    native = engine
                    openedDesc = desc
                    UsbExclusiveNativeBridge.configurePlayerBufferDuration(native, RING_BUFFER_MS)
                    check(UsbExclusiveNativeBridge.preparePlayerPcm(native, tapRate, 2, tapEncoding)) {
                        "USB 音频管道初始化失败（${lastErrorOf(native).ifBlank { "unsupported_player_pcm_format" }}）"
                    }
                    UsbExclusiveNativeBridge.setPlayerBalance(native, 0f)
                    Log.i(TAG, "Neri engine opened: $openedDesc input=${tapRate}Hz")
                }
                com.lladlam.melox.dlna.DlnaSession.disconnect(resumeLocal = true)
                com.lladlam.melox.miplay.MiPlaySession.disconnect()
                com.lladlam.melox.lan.MeloXLanRuntime.stopCastSender()
                com.lladlam.melox.lan.MeloXLanRuntime.stopHostTogether()
                if (com.lladlam.melox.lan.MeloXLanRuntime.isGuestTogether()) com.lladlam.melox.lan.MeloXLanRuntime.stopGuestTogether()

                // Initialize volume from the phone's current media volume instead of max (1.0).
                systemVolumeFraction()?.let { volume = it }
                gain = computeGain(volume)

                handle = native; native = 0
                connection = opened; opened = null
                inputRate = tapRate
                inputEncoding = tapEncoding
                nativePlaying = false
                prerollBytes = 0L
                feedFailed = false
                device = target; description = openedDesc
                applyGainToEngine(handle)
                MeloXCastAudioTap.attach(pcmListener)
                MeloXCastAudioTap.muteLocalOutput = true

                monitor = scope.launch {
                    while (active) {
                        delay(200)
                        // Follow hardware volume keys (STREAM_MUSIC still drives them for the local AudioTrack).
                        systemVolumeFraction()?.let { sys ->
                            if (abs(sys - volume) > 0.004f) {
                                volume = sys
                                val currentForGain = handle
                                if (currentForGain != 0L) {
                                    synchronized(streamLock) { applyGainToEngine(currentForGain) }
                                }
                            }
                        }
                        val current = handle
                        if (current == 0L) break
                        val report = withContext(Dispatchers.IO) {
                            UsbExclusiveNativeBridge.runtimeReport(current)
                        }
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
                Log.i("MeloXUsbAudio", "Exclusive interface started: $description vol=$volume")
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
        val old = handle
        val wasActive = device != null
        // Mark inactive first so tap state-change listeners know local output is returning.
        device = null; description = ""
        synchronized(streamLock) {
            handle = 0
            nativePlaying = false
            prerollBytes = 0L
        }
        if (wasActive) { MeloXCastAudioTap.detach(pcmListener); MeloXCastAudioTap.muteLocalOutput = false }
        inputRate = 0; feedFailed = false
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
        // Keep STREAM_MUSIC in sync so the system volume panel and hardware keys match the slider.
        runCatching {
            val am = audioManager(app) ?: return@runCatching
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (volume * max).roundToInt().coerceIn(0, max), 0)
            }
        }
        gain = computeGain(volume)
        handle.takeIf { it != 0L }?.let { current ->
            synchronized(streamLock) { applyGainToEngine(current) }
        }
    }

    fun onPlaybackChanged(isPlaying: Boolean) {
        playing = isPlaying
        val current = handle.takeIf { it != 0L } ?: return
        synchronized(streamLock) {
            if (handle != current) return
            if (isPlaying) {
                // Clean resume without Neri replay-preserved frames overlapping ExoPlayer's AudioTrack buffer.
                UsbExclusiveNativeBridge.flushPlayerPcm(current)
                applyGainToEngine(current)
                nativePlaying = false
                prerollBytes = 0L
                // pcmListener starts playPlayerPcm once PREROLL_MS of fresh PCM is queued.
            } else {
                UsbExclusiveNativeBridge.pausePlayerPcm(current)
                nativePlaying = false
                prerollBytes = 0L
            }
        }
    }

    fun onSeek() {
        val current = handle.takeIf { it != 0L } ?: return
        synchronized(streamLock) {
            if (handle != current) return
            UsbExclusiveNativeBridge.flushPlayerPcm(current)
            nativePlaying = false
            prerollBytes = 0L
            // pcmListener refills and restarts with preroll when playing.
        }
    }

    fun release() { scope.launch { stop() } }
}
