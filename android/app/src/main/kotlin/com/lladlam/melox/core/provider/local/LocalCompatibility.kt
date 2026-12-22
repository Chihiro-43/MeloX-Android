package com.lladlam.melox.core.provider.local

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val localCompatibility = LegacyProviderRegistration(
    source = MusicSource.Local,
    construct = {
        LocalProvider(context)
    },
    playbackScope = { "local" },
)
