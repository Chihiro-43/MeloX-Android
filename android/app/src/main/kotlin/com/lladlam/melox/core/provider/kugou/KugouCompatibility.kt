package com.lladlam.melox.core.provider.kugou

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.AccountSummary
import com.lladlam.melox.core.music.provider.SourceAccountLifecycle
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration
import com.lladlam.melox.core.music.provider.PlaybackAccountStore

/** Legacy construction and playback cache identity for this source. */
internal val kugouCompatibility = LegacyProviderRegistration(
    source = MusicSource.Kugou,
    construct = {
        KugouProvider({ if (forPlayback) PlaybackAccountStore.kugouSession(context) else KugouSessionStore.read(context) },
            httpClient, context)
    },
    playbackScope = { context ->
        PlaybackAccountStore.kugouSession(context).let { session ->
            listOf(session.userId, session.token, session.vipToken, session.dfid).joinToString("|")
        }
    },
    account = { context -> SourceAccountLifecycle(MusicSource.Kugou,
        read = { KugouSessionStore.read(context).let { AccountSummary(it.isLoggedIn, it.userId.takeIf { id -> id > 0L }?.toString()) } },
        clear = { KugouSessionStore.clearLogin(context) }) },
)
