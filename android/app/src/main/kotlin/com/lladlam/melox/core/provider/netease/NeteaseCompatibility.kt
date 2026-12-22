package com.lladlam.melox.core.provider.netease

import android.content.Context
import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.AccountSummary
import com.lladlam.melox.core.music.provider.SourceAccountLifecycle
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration
import com.lladlam.melox.core.music.provider.PlaybackAccountStore

/** Legacy construction and playback cache identity for this source. */
internal val neteaseCompatibility = LegacyProviderRegistration(
    source = MusicSource.Netease,
    construct = {
        NeteaseProvider(
            cookieProvider = {
                if (forPlayback) PlaybackAccountStore.neteaseCookie(context) else NeteaseSessionStore.readCookie(context)
            },
            httpClient = httpClient,
            context = context,
        )
    },
    playbackScope = { context ->
        PlaybackAccountStore.neteaseCookie(context)
    },
    account = { neteaseManagementAccount(it) },
)

/** Only the NetEase compatibility UI supplies a live profile store. Default diagnostics preserve
 * their historical cookie-only summary rather than opening a second profile/session. */
internal fun neteaseManagementAccount(context: Context, supplied: NeteaseSessionStore? = null): SourceAccountLifecycle {
    val app = context.applicationContext
    return SourceAccountLifecycle(MusicSource.Netease,
        read = { AccountSummary((supplied?.cookie ?: NeteaseSessionStore.readCookie(app)).isNotBlank(),
            supplied?.profile?.userId?.toString()) },
        clear = { (supplied ?: NeteaseSessionStore(app)).clear() })
}
