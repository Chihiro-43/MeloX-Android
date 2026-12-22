package com.lladlam.melox.core.provider.applemusic

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val appleMusicCompatibility = LegacyProviderRegistration(
    source = MusicSource.AppleMusic,
    construct = {
        AppleMusicApiClient({ AppleMusicSessionStore.read(context) }, httpClient)
    },
    playbackScope = { context ->
        AppleMusicSessionStore.read(context).let { session ->
            listOf(session.developerToken, session.musicUserToken, session.storefront).joinToString("|")
        }
    },
)
