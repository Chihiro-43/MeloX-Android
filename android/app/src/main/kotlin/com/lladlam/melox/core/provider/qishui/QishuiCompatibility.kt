package com.lladlam.melox.core.provider.qishui

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.AccountSummary
import com.lladlam.melox.core.music.provider.SourceAccountLifecycle
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val qishuiCompatibility = LegacyProviderRegistration(
    source = MusicSource.Qishui,
    construct = {
        QishuiProvider({ QishuiSessionStore.read(context) }, httpClient, context)
    },
    playbackScope = { context ->
        QishuiSessionStore.read(context).let {
            listOf(it.userId, it.sessionId, it.ticket, it.cookie, it.carDeviceId).joinToString("|")
        }
    },
    account = { context -> SourceAccountLifecycle(MusicSource.Qishui,
        read = { QishuiSessionStore.read(context).let { AccountSummary(it.isLoggedIn, it.userId.takeIf(String::isNotBlank)) } },
        clear = { QishuiSessionStore.clear(context) }) },
)
