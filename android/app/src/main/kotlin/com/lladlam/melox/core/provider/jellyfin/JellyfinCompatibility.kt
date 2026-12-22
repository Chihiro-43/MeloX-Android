package com.lladlam.melox.core.provider.jellyfin

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val jellyfinCompatibility = LegacyProviderRegistration(
    source = MusicSource.Jellyfin,
    construct = {
        JellyfinProvider({ JellyfinSessionStore.read(context) }, httpClient, context)
    },
    playbackScope = { context ->
        JellyfinSessionStore.snapshot(context).orEmpty()
    },
)
