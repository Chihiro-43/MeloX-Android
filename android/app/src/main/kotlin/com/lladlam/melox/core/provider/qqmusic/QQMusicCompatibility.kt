package com.lladlam.melox.core.provider.qqmusic

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.AccountSummary
import com.lladlam.melox.core.music.provider.SourceAccountLifecycle
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration
import com.lladlam.melox.core.music.provider.PlaybackAccountStore

/** Legacy construction and playback cache identity for this source. */
internal val qqMusicCompatibility = LegacyProviderRegistration(
    source = MusicSource.QQMusic,
    construct = {
        QQMusicProvider(
            sessionProvider = {
                if (forPlayback) PlaybackAccountStore.qqSession(context) else QQMusicSessionStore.read(context)
            },
            httpClient = httpClient,
            saveRefreshedSession = { old, next -> QQMusicSessionStore.replaceIfCurrent(context, old, next) },
            context = context,
        )
    },
    playbackScope = { context ->
        PlaybackAccountStore.qqSession(context).cookie
    },
    account = { context -> SourceAccountLifecycle(MusicSource.QQMusic,
        read = { QQMusicSessionStore.read(context).let { AccountSummary(it.isLoggedIn, it.uin.takeIf(String::isNotBlank)) } },
        clear = { QQMusicSessionStore.clear(context, clearWebCookies = true) }) },
)
