package com.lladlam.melox.platform.vivo

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.PlatformLyricsSessionAccess
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.lang.ref.WeakReference

/**
 * OriginOS Atomic Walkman capability metadata bridge.
 *
 * `com.vivo.musicwidgetmix` reads `vivomusicmix.media.metadata.support_event` from
 * player MediaMetadata extras to decide which parts of the card to enable. Without
 * it the card shows only the app label and a placeholder cover. Publishes the bit
 * mask and loop mode alongside MeloX's existing session metadata without touching
 * lyric extras.
 */
object VivoWalkmanMetadataBridge {
    const val KEY_SUPPORT_EVENT = "vivomusicmix.media.metadata.support_event"
    const val KEY_LOOP_MODE = "vivomusicmix.media.metadata.LOOP_MODE"
    const val ACTION_PLAY_MODE = "vivomusicmix.media.action.PLAY_MODE"

    private const val EVENT_PLAY_CONTROL = 1L
    private const val EVENT_MUSIC_INFO = 1L shl 1
    private const val EVENT_MUSIC_IMAGE = 1L shl 2
    private const val EVENT_LYRICS = 1L shl 3
    private const val EVENT_SEEK_POSITION = 1L shl 4
    private const val EVENT_FAVORITE = 1L shl 6
    private const val EVENT_LOOP_MODE = 1L shl 7

    private val SUPPORTED_EVENTS = EVENT_PLAY_CONTROL or EVENT_MUSIC_INFO or
        EVENT_MUSIC_IMAGE or EVENT_LYRICS or EVENT_SEEK_POSITION or
        EVENT_FAVORITE or EVENT_LOOP_MODE

    @Volatile
    var updating: Boolean = false
        private set

    private var playerRef: WeakReference<Player>? = null
    private var sessionRef: WeakReference<MediaSession>? = null
    private val handler = Handler(Looper.getMainLooper())

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (!updating) refreshMetadata(player)
        }
    }

    fun attach(player: Player, session: MediaSession?) {
        playerRef?.get()?.removeListener(listener)
        playerRef = WeakReference(player)
        sessionRef = session?.let { WeakReference(it) }
        player.addListener(listener)
        refreshMetadata(player)
        handler.postDelayed({
            playerRef?.get()?.let(::refreshMetadata)
        }, 800L)
    }

    fun refreshMetadata(player: Player) {
        if (updating) return
        runCatching {
            val session = sessionRef?.get()
            if (session != null) {
                val platform = PlatformLyricsSessionAccess.get(session)
                val sessionExtras = Bundle(platform.controller.extras ?: Bundle())
                sessionExtras.putLong(KEY_SUPPORT_EVENT, SUPPORTED_EVENTS)
                platform.setExtras(sessionExtras)
            }
        }

        val item = player.currentMediaItem ?: return
        val loopCode = loopModeCode(player)
        val meta = item.mediaMetadata
        val currentSupport = meta.extras?.getLong(KEY_SUPPORT_EVENT, 0L) ?: 0L
        val currentLoop = meta.extras?.getLong(KEY_LOOP_MODE, -1L) ?: -1L
        if (currentSupport != SUPPORTED_EVENTS || currentLoop != loopCode.toLong()) {
            val extras = Bundle(meta.extras ?: Bundle())
            extras.putLong(KEY_SUPPORT_EVENT, SUPPORTED_EVENTS)
            extras.putLong(KEY_LOOP_MODE, loopCode.toLong())
            updating = true
            try {
                player.replaceMediaItem(
                    player.currentMediaItemIndex,
                    item.buildUpon().setMediaMetadata(meta.buildUpon().setExtras(extras).build()).build(),
                )
            } catch (e: Exception) {
                Log.w("VivoWalkmanBridge", "metadata extras update failed", e)
            } finally {
                handler.post { updating = false }
            }
        }
    }

    fun setLoopMode(player: Player?, args: Bundle): ListenableFuture<SessionResult> {
        val p = player ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
        return when (args.getInt(KEY_LOOP_MODE, 1)) {
            2 -> {
                p.shuffleModeEnabled = false
                p.repeatMode = Player.REPEAT_MODE_ONE
                refreshMetadata(p)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            3 -> {
                p.shuffleModeEnabled = true
                p.repeatMode = Player.REPEAT_MODE_ALL
                refreshMetadata(p)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> {
                p.shuffleModeEnabled = false
                p.repeatMode = Player.REPEAT_MODE_ALL
                refreshMetadata(p)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
    }

    private fun loopModeCode(player: Player): Int = when {
        player.shuffleModeEnabled -> 3
        player.repeatMode == Player.REPEAT_MODE_ONE -> 2
        else -> 1
    }
}
