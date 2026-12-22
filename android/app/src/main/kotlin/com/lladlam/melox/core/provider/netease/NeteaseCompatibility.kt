package com.lladlam.melox.core.provider.netease

import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.music.model.MusicSource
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
)
