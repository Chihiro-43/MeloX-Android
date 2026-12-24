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
import android.os.Process
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import com.lladlam.melox.lan.MeloXCastAudioTap
import java.nio.ByteBuffer
import java.util.ArrayDeque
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
 * see NERI_USB_NOTICE.md). PCM is handed off by ExoPlayer's tap into a decoupled feed queue, and a
 * dedicated high-priority writer thread keeps Neri's native ring at a healthy waterline so
 * ExoPlayer's own audio thread is never blocked and PCM samples are never dropped on backpressure.
 */
internal object MeloXUsbAudioSession {
    private const val TAG = "MeloXUsbAudio"

    /** Same perceptual curve NeriPlayer uses for its USB exclusive software volume. */
    private const val VOLUME_EXPONENT = 2.0

    /** Extra -50% amplitude scaling requested by user so minimum DAC volume is not too loud. */
    private const val VOLUME_GAIN_SCALE = 0.5

    /** Native PCM ring capacity. */
    private const val RING_BUFFER_MS = 600

    /** Target native ring waterline once streaming (mirrors Neri's bufferMs/2 target). */
    private const val RUNNING_QUEUE_TARGET_MS = 300

    /** Pre-buffered output frames before starting USB ISO transfers. */
    private const val PREROLL_MS = 350

    /** Hard cap of decoupled feed queue (~23s stereo 16-bit @44.1k); safety valve only. */
    private const val MAX_FEED_BUFFER_BYTES = 4L * 1024L * 1024L

    private const val WRITE_CHUNK_MAX_BYTES = 32 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val operations = Mutex()

    /** Guards feedQueue/headOffset/resetGeneration and lets writer thread sleep briefly. */
    private val feedLock = Object()
    private val feedQueue = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var queuedFeedBytes = 0L

    /** Incremented on seek/pause/resume so writer thread flushes native ring and re-prerolls. */
    private var resetGeneration = 0L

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
    @Volatile private var dacSampleRate = 48_000
    @Volatile private var gain = 1f
    @Volatile private var playing = false
    @Volatile private var feedFailed = false
    @Volatile private var writerRunning = false
    private var writerThread: Thread? = null
    private var monitor: Job? = null
    private var starting: Job? = null
    private var startingDevice: Int? = null

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun isSupportedInput(encoding: Int, channels: Int): Boolean =
        channels == 2 && bytesPerSample(encoding) > 0

    private fun clearFeedQueueLocked() {
        feedQueue.clear()
        headOffset = 0
        queuedFeedBytes = 0L
    }

    /**
     * Called on ExoPlayer's playback thread. Must be fast and non-blocking: only appends to the
     * decoupled feed queue and wakes the USB writer thread.
     */
    private val pcmListener: (ByteArray) -> Unit = pcm@{ bytes ->
        val current = handle
        if (current == 0L || device == null || !playing) return@pcm
        val channels = MeloXCastAudioTap.inputChannels
        val encoding = MeloXCastAudioTap.inputEncoding
        if (!isSupportedInput(encoding, channels)) {
            feedFailed = true
            return@pcm
        }
        val frameBytes = channels * bytesPerSample(encoding)
        if (bytes.isEmpty() || bytes.size % frameBytes != 0) return@pcm

        synchronized(feedLock) {
            if (!playing || handle != current) return@pcm
            feedQueue.addLast(bytes)
            queuedFeedBytes += bytes.size
            // Safety valve only (never reached in normal clock-drift bounds): drop oldest whole chunks.
            while (queuedFeedBytes > MAX_FEED_BUFFER_BYTES && feedQueue.isNotEmpty()) {
                val dropped = feedQueue.removeFirst()
                headOffset = 0
                queuedFeedBytes = (queuedFeedBytes - dropped.size).coerceAtLeast(0L)
            }
            feedLock.notifyAll()
        }
    }

    /** Dedicated writer thread loop: sole owner of native PCM write/prepare/play/pause/flush calls. */
    private fun runWriterLoop(nativeHandle: Long) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
            // Best effort; keep default priority if refused.
        }
        val writeBuffer = ByteBuffer.allocateDirect(WRITE_CHUNK_MAX_BYTES)
        var nativePlaying = false
        var pausedApplied = false
        var seenResetGeneration = synchronized(feedLock) { resetGeneration }

        while (writerRunning && handle == nativeHandle && device != null) {
            if (feedFailed) break

            // Handle pause state (native calls made outside feedLock).
            if (!playing) {
                if (!pausedApplied || feedQueue.isNotEmpty()) {
                    pausedApplied = true
                    nativePlaying = false
                    synchronized(feedLock) { clearFeedQueueLocked() }
                    try { UsbExclusiveNativeBridge.pausePlayerPcm(nativeHandle) } catch (_: Throwable) {}
                }
                synchronized(feedLock) {
                    if (!playing) {
                        try { feedLock.wait(15L) } catch (_: InterruptedException) {}
                    }
                }
                continue
            }
            pausedApplied = false

            // Handle seek/resume reset requests (native flush outside feedLock).
            val needFlush = synchronized(feedLock) {
                val changed = resetGeneration != seenResetGeneration
                if (changed) {
                    clearFeedQueueLocked()
                    seenResetGeneration = resetGeneration
                }
                changed
            }
            if (needFlush) {
                nativePlaying = false
                UsbExclusiveNativeBridge.flushPlayerPcm(nativeHandle)
            }

            val tapRate = MeloXCastAudioTap.format.sampleRate
            val tapEncoding = MeloXCastAudioTap.inputEncoding
            if (!isSupportedInput(tapEncoding, MeloXCastAudioTap.inputChannels)) {
                feedFailed = true
                break
            }

            // Format change: reconfigure native pipeline on this thread and drop pre-change chunks.
            if (tapRate != inputRate || tapEncoding != inputEncoding) {
                val prepared = UsbExclusiveNativeBridge.preparePlayerPcm(nativeHandle, tapRate, 2, tapEncoding)
                if (!prepared) {
                    feedFailed = true
                    break
                }
                UsbExclusiveNativeBridge.configurePlayerBufferDuration(nativeHandle, RING_BUFFER_MS)
                inputRate = tapRate
                inputEncoding = tapEncoding
                nativePlaying = false
                synchronized(feedLock) { clearFeedQueueLocked() }
            }

            val freeBytes = UsbExclusiveNativeBridge.playerPcmFreeBytes(nativeHandle) ?: -1L
            if (freeBytes < 0L) {
                synchronized(feedLock) { try { feedLock.wait(5L) } catch (_: InterruptedException) {} }
                continue
            }

            val bps = bytesPerSample(inputEncoding).coerceAtLeast(2)
            val frameBytes = 2 * bps
            val outRate = dacSampleRate.takeIf { it > 0 } ?: inputRate
            val prerollFrames = outRate.toLong() * PREROLL_MS.toLong() / 1000L
            val runningTargetFrames = outRate.toLong() * RUNNING_QUEUE_TARGET_MS.toLong() / 1000L
            val queuedFrames = UsbExclusiveNativeBridge.queuedPlayerFrames(nativeHandle)

            if (!nativePlaying) {
                // Preroll phase: fill native ring to preroll target, then start ISO transfers.
                val ringFullEnough = freeBytes < (frameBytes * 16).toLong()
                if (queuedFrames >= prerollFrames || ringFullEnough) {
                    UsbExclusiveNativeBridge.setPlayerVolume(nativeHandle, gain)
                    if (UsbExclusiveNativeBridge.playPlayerPcm(nativeHandle)) {
                        nativePlaying = true
                        continue
                    } else {
                        feedFailed = true
                        break
                    }
                }
            } else if (queuedFrames >= runningTargetFrames) {
                // Native ring already at target waterline; sleep briefly and let DAC drain.
                synchronized(feedLock) {
                    try { feedLock.wait(4L) } catch (_: InterruptedException) {}
                }
                continue
            }

            // Pull one chunk from decoupled feed queue into direct scratch buffer.
            var chunk: ByteArray? = null
            var copySize = 0
            synchronized(feedLock) {
                val head = feedQueue.firstOrNull()
                if (head != null) {
                    val remainingInHead = head.size - headOffset
                    var n = minOf(remainingInHead, WRITE_CHUNK_MAX_BYTES)
                    val maxByFree = (freeBytes.toInt()).coerceAtLeast(0) - frameBytes
                    if (maxByFree >= frameBytes && n > maxByFree) n = maxByFree
                    n = n - (n % frameBytes)
                    if (n >= frameBytes) {
                        copySize = n
                        writeBuffer.clear()
                        writeBuffer.put(head, headOffset, n)
                        writeBuffer.flip()
                    }
                }
            }

            val toWrite = copySize
            if (chunk == null || toWrite < frameBytes) {
                // Nothing writable right now (queue empty or native ring nearly full).
                synchronized(feedLock) {
                    try { feedLock.wait(4L) } catch (_: InterruptedException) {}
                }
                continue
            }

            val written = UsbExclusiveNativeBridge.writePlayerPcm(
                nativeHandle, writeBuffer, 0, toWrite, gain
            )
            if (written > 0) {
                synchronized(feedLock) {
                    headOffset += written
                    queuedFeedBytes = (queuedFeedBytes - written).coerceAtLeast(0L)
                    val first = feedQueue.firstOrNull()
                    if (first != null && headOffset >= first.size) {
                        feedQueue.removeFirst()
                        headOffset = 0
                    }
                }
            } else {
                // Native ring momentarily full; retry the SAME bytes after a short wait (no drop).
                synchronized(feedLock) {
                    try { feedLock.wait(3L) } catch (_: InterruptedException) {}
                }
            }
        }
    }

    private fun startWriterThread(nativeHandle: Long) {
        synchronized(feedLock) {
            clearFeedQueueLocked()
            resetGeneration++
        }
        writerRunning = true
        val t = Thread({ runWriterLoop(nativeHandle) }, "MeloX-UsbPcmWriter").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
        writerThread = t
        t.start()
    }

    private suspend fun stopWriterThread() {
        writerRunning = false
        synchronized(feedLock) {
            clearFeedQueueLocked()
            feedLock.notifyAll()
        }
        val t = writerThread
        writerThread = null
        if (t != null) {
            withContext(Dispatchers.IO) {
                try { t.join(1500L) } catch (_: InterruptedException) {}
            }
        }
    }

    private fun manager(context: Context) = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private fun audioManager(context: Context?) =
        context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun systemVolumeFraction(): Float? {
        val am = audioManager(app) ?: return null
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return null
        return (am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max).coerceIn(0f, 1f)
    }

    private fun computeGain(value: Float): Float =
        (value.coerceIn(0f, 1f).toDouble().pow(VOLUME_EXPONENT) * VOLUME_GAIN_SCALE)
            .toFloat().coerceIn(0f, 1f)

    private fun applyGainToEngine(current: Long) {
        gain = computeGain(volume)
        UsbExclusiveNativeBridge.setPlayerVolume(current, gain)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION") val target = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                permissionAction -> if (target?.deviceId == permissionTarget) {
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

    private fun openEngine(conn: UsbDeviceConnection, requestedRate: Int): Pair<Long, String> {
        check(UsbExclusiveNativeBridge.ensureLoaded()) { "USB 独占原生库（_neri）未能加载，请导出日志排查" }
        val rates = listOf(requestedRate, 48_000, 44_100).filter { it in 8_000..768_000 }.distinct()
        val formats = listOf(16 to 2, 24 to 3, 24 to 4, 32 to 4)
        var lastReason = ""
        for ((bits, subslot) in formats) {
            for (rate in rates) {
                val opened = UsbExclusiveNativeBridge.open(conn, rate, 2, bits, subslot)
                if (opened != 0L) {
                    return opened to "${rate}Hz · PCM16 → PCM${bits} · Neri独占 v3"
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
                var openedDacRate = tapRateSafe()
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
                    val report = UsbExclusiveNativeBridge.runtimeReport(native)
                    val parsedRate = Regex("sampleRate=(\\d+)").find(report)
                        ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (parsedRate != null && parsedRate > 0) openedDacRate = parsedRate
                    Log.i(TAG, "Neri engine opened: $openedDesc input=${tapRate}Hz dacRate=$openedDacRate")
                }
                com.lladlam.melox.dlna.DlnaSession.disconnect(resumeLocal = true)
                com.lladlam.melox.miplay.MiPlaySession.disconnect()
                com.lladlam.melox.lan.MeloXLanRuntime.stopCastSender()
                com.lladlam.melox.lan.MeloXLanRuntime.stopHostTogether()
                if (com.lladlam.melox.lan.MeloXLanRuntime.isGuestTogether()) com.lladlam.melox.lan.MeloXLanRuntime.stopGuestTogether()

                systemVolumeFraction()?.let { volume = it }
                gain = computeGain(volume)

                handle = native; native = 0
                connection = opened; opened = null
                inputRate = tapRate
                inputEncoding = tapEncoding
                dacSampleRate = openedDacRate
                feedFailed = false
                device = target; description = openedDesc
                applyGainToEngine(handle)
                startWriterThread(handle)
                MeloXCastAudioTap.attach(pcmListener)
                MeloXCastAudioTap.muteLocalOutput = true

                monitor = scope.launch {
                    while (active) {
                        delay(200)
                        systemVolumeFraction()?.let { sys ->
                            if (abs(sys - volume) > 0.004f) {
                                volume = sys
                                val currentForGain = handle
                                if (currentForGain != 0L) applyGainToEngine(currentForGain)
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

    private fun tapRateSafe(): Int =
        MeloXCastAudioTap.format.sampleRate.takeIf { it > 0 } ?: 48_000

    suspend fun stop() = withContext(Dispatchers.Main) {
        starting?.takeUnless { it == kotlin.coroutines.coroutineContext[Job] }?.cancel()
        operations.withLock { closeStream() }
    }

    private suspend fun stopInternal(detached: Boolean) {
        closeStream(nativeAlreadyDetached = detached)
    }

    private suspend fun closeStream(nativeAlreadyDetached: Boolean = false) {
        val previousMonitor = monitor; monitor = null
        if (previousMonitor != kotlin.coroutines.coroutineContext[Job]) previousMonitor?.cancel()
        val old = handle
        val wasActive = device != null
        device = null; description = ""
        handle = 0
        if (wasActive) { MeloXCastAudioTap.detach(pcmListener); MeloXCastAudioTap.muteLocalOutput = false }
        stopWriterThread()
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
        runCatching {
            val am = audioManager(app) ?: return@runCatching
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (volume * max).roundToInt().coerceIn(0, max), 0)
            }
        }
        gain = computeGain(volume)
        handle.takeIf { it != 0L }?.let { applyGainToEngine(it) }
    }

    fun onPlaybackChanged(isPlaying: Boolean) {
        playing = isPlaying
        if (handle == 0L) return
        synchronized(feedLock) {
            clearFeedQueueLocked()
            resetGeneration++
            feedLock.notifyAll()
        }
    }

    fun onSeek() {
        if (handle == 0L) return
        synchronized(feedLock) {
            clearFeedQueueLocked()
            resetGeneration++
            feedLock.notifyAll()
        }
    }

    fun release() { scope.launch { stop() } }
}
