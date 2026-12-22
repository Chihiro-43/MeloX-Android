package com.lladlam.melox.core.provider.youtubemusic

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val youTubeMusicCompatibility = LegacyProviderRegistration(
    source = MusicSource.YouTubeMusic,
    construct = {
        YouTubeMusicProvider(context, httpClient)
    },
    playbackScope = { context ->
        YouTubeSessionStore.authFingerprint(context)
    },
)
