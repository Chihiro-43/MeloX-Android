package com.lladlam.melox.core.provider.kuwo

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val kuwoCompatibility = LegacyProviderRegistration(
    source = MusicSource.Kuwo,
    construct = {
        KuwoProviderRegistration.create(context, httpClient, forPlayback)
    },
    playbackScope = { context ->
        KuwoProviderRegistration.playbackSession(context).let {
            listOf(it.userId, it.token).joinToString("|")
        }
    },
)
